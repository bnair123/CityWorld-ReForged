import sweep
import gzip
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from sweep import DAY_MINUTES, MINUTE, analyse_step, delivery, delivery_summary, policy_rate, read_timetables


DIM = 'minecraft/overworld'
STEP = {'frequency': 7}
WINDOW = 10 * MINUTE
PLATFORMS = {
    (DIM, 1): ('A', '1', [0, 0, 0, 3, 0, 0]),
    (DIM, 2): ('B', '1', [10, 0, 0, 13, 0, 0]),
    (DIM, 3): ('B', '1', [20, 0, 0, 23, 0, 0]),
    (DIM, 4): ('C', '1', [30, 0, 0, 33, 0, 0]),
    (DIM, 5): ('D', '1', [40, 0, 0, 43, 0, 0]),
    (DIM, 6): ('Siding', '1', [50, 0, 0, 53, 0, 0]),
}
STATIONS = {name: name for name, _, _ in PLATFORMS.values()}


def stop(station, x, dwell=10000):
    return {'id': station, 'name': '1', 'x': x, 'y': 0, 'z': 0, 'dwellTime': dwell}


def route(id, name, stops, depot='Yard', kind='train_normal'):
    return {'id': id, 'name': name, 'stations': stops, 'depots': [depot] if depot else [], 'type': kind}


def arrival(platform, label=None, depot='Yard'):
    return {'dim': DIM, 'platform': platform, 'route': label, 'depot': depot}


def compare(routes, depots, arrivals=(), raw=None, summary=None, step=STEP):
    return {(row['route'], row['platform_id']): row
            for row in delivery((raw or {}, summary or {}), step, (routes, STATIONS, DIM),
                                PLATFORMS, depots, arrivals, 0, WINDOW)}


class DeliveryTests(unittest.TestCase):
    def test_right_sized_steps_require_a_published_timetable(self):
        entry = {"name": "L25"}
        self.assertEqual(sweep.policy_rate({"frequency": 3}, entry), 0.9)
        self.assertIsNone(sweep.policy_rate({"frequency": 3, "right_sized": True}, entry))

    def test_timetable_counts_slots_by_route_id_with_summary_fallback(self):
        rows = [
            {'time': '2026-12-01 21:00:00', 'departures': {'L1': {'departures_per_day': 800}}},
            {'time': '2026-12-01 21:00:30', 'departures': {'L1': {'departures_per_day': 820}}},
        ]
        with TemporaryDirectory() as temp:
            run = Path(temp)
            (run / 'departures').mkdir()
            with gzip.open(run / 'departures' / '210000.json.gz', 'wt') as stream:
                json.dump({'data': {'departures': [
                    {'id': '01', 'departures': [{'departures': [1, 3]}, {'departures': [3, 5]}]},
                    {'id': '02', 'departures': [{'departures': [2, 4]}]},
                ]}}, stream)
            self.assertEqual(read_timetables(run, rows), ({'01': 4, '02': 2}, {'L1': 810}))

    def test_published_timetable_rate_used_for_each_direction_of_one_dispatch(self):
        routes = [route('02', 'L1', [stop('C', 31), stop('B', 21)]),
                  route('FFFFFFFFFFFFFFFF', 'L1', [stop('A', 1), stop('B', 11)])]
        depots = {1: {'name': 'Yard', 'routeIds': [-1, 2]}}
        daily = {'FFFFFFFFFFFFFFFF': DAY_MINUTES, '02': DAY_MINUTES - 1}
        rows = compare(routes, depots, [arrival(2, 'L1')], raw=daily)
        self.assertEqual(set(rows), {('L1', i) for i in (1, 2, 3, 4)})
        self.assertTrue(all(row['scheduled_calls'] == 10 for row in rows.values()))
        self.assertEqual(rows['L1', 2]['calls'], 1)
        self.assertEqual(rows['L1', 3]['calls'], 0)
        self.assertFalse(rows['L1', 3]['within_one_train'])

    def test_shared_turn_counts_once_and_blank_yard_terminal_is_attributed(self):
        routes = [route('01', 'Blue outbound', [stop('A', 1), stop('B', 11), stop('C', 31)]),
                  route('02', 'Blue inbound', [stop('C', 31), stop('B', 21), stop('A', 1)])]
        depots = {1: {'name': 'Yard', 'routeIds': [1, 2]}}
        events = [arrival(1, 'Blue outbound'), arrival(1), arrival(4, 'Blue inbound')]
        rows = compare(routes, depots, events, raw={'01': 144, '02': 144})
        self.assertNotIn(('Blue outbound', 4), rows)
        self.assertEqual(rows['Blue inbound', 4]['scheduled_calls'], 1)
        self.assertEqual(rows['Blue inbound', 1]['calls'], 1)
        self.assertEqual(rows['Blue outbound', 1]['calls'], 1)

    def test_inactive_routes_pass_throughs_and_depot_movements_do_not_enter_the_check(self):
        routes = [route('01', 'L1', [stop('A', 1), stop('B', 11, 0), stop('C', 31)]),
                  route('02', 'L2', [stop('D', 41)], depot=None),
                  route('03', 'Cable', [stop('D', 41)], depot='Cable Yard', kind='cable_car_normal')]
        depots = {1: {'name': 'Yard', 'routeIds': [1]}, 2: {'name': 'Empty', 'routeIds': []},
                  3: {'name': 'Cable Yard', 'routeIds': [3]}}
        events = [arrival(1), arrival(1, 'L1', 'Other Yard'), arrival(6)]
        rows = compare(routes, depots, events, raw={'01': 144, '02': 144})
        self.assertEqual(set(rows), {('L1', 1), ('L1', 4), (None, 6)})
        self.assertEqual(rows['L1', 1]['calls'], 1)
        self.assertEqual(rows['L1', 1]['calls_outside_topology'], 1)
        self.assertIsNone(rows[None, 6]['scheduled_calls'])

    def test_a_pass_through_can_separate_two_calls_at_the_same_platform(self):
        routes = [route('01', 'L1', [stop('A', 1), stop('B', 11, 0), stop('A', 1)])]
        depots = {1: {'name': 'Yard', 'routeIds': [1]}}
        rows = compare(routes, depots, raw={'01': 144})
        self.assertEqual(set(rows), {('L1', 1)})
        self.assertEqual(rows['L1', 1]['scheduled_calls'], 2)

    def test_identically_routed_depots_share_the_published_route_count(self):
        routes = [route('01', 'L1', [stop('A', 1), stop('C', 31)])]
        depots = {1: {'name': 'Yard', 'routeIds': [1]}, 2: {'name': 'Other', 'routeIds': [1]}}
        rows = compare(routes, depots, [arrival(1, depot='Other')], raw={'01': 144})
        self.assertEqual(rows['L1', 1]['scheduled_calls'], 1)
        self.assertEqual(rows['L1', 1]['calls'], 1)

    def test_summary_divides_combined_directions_but_keeps_one_entry_whole(self):
        routes = [route('01', 'L1', [stop('A', 1), stop('B', 11)]),
                  route('02', 'L1', [stop('B', 21), stop('A', 1)]),
                  route('03', 'L2', [stop('C', 31), stop('D', 41)], depot='Other'),
                  route('04', 'L1', [stop('D', 41)], depot=None)]
        depots = {1: {'name': 'Yard', 'routeIds': [1, 2]}, 2: {'name': 'Other', 'routeIds': [3]}}
        rows = compare(routes, depots, summary={'L1': 576, 'L2': 576})
        self.assertEqual(rows['L1', 2]['scheduled_calls'], 2)
        self.assertEqual(rows['L1', 1]['scheduled_calls'], 4)
        self.assertEqual(rows['L2', 4]['scheduled_calls'], 4)

    def test_legacy_topology_and_policy_fallback_keep_zero_delivery_visible(self):
        routes = [route('01', 'IC1', [stop('A', 1), stop('C', 31)])]
        rows = compare(routes, {})
        self.assertEqual(rows['IC1', 4]['scheduled_calls'], 12)
        self.assertEqual(rows['IC1', 4]['calls'], 0)
        self.assertEqual(policy_rate({'frequency': 48}, routes[0]), 7.5)
        rows = compare([], {}, summary={'Blue': 432})
        self.assertEqual(rows['Blue', None]['scheduled_calls'], 3)
        self.assertFalse(rows['Blue', None]['within_one_train'])

    def test_known_timetable_for_silent_route_and_ambiguous_platform_report_separately(self):
        routes = [route('01', 'Blue', [stop('A', 1), stop('B', 15)])]
        depots = {1: {'name': 'Yard', 'routeIds': [1]}}
        rows = compare(routes, depots, raw={'01': 432})
        self.assertTrue(rows['Blue', None]['platform_ambiguous'])
        self.assertIsNone(rows['Blue', None]['scheduled_calls'])
        overall, under = delivery_summary(rows.values())
        self.assertEqual(overall, {'delivered': 0, 'scheduled': 3, 'steady_state_scheduled': 3, 'platforms_short': 1})
        self.assertEqual(under, {'Blue': overall})
        rows = compare(routes, depots)
        self.assertTrue(rows['Blue', 1]['schedule_missing'])

    def test_reset_exposure_uses_earlier_hops_across_both_directions(self):
        outbound = route('01', 'L1', [stop('A', 1), stop('B', 11)])
        outbound['durations'] = [6 * MINUTE]
        inbound = route('02', 'L1', [stop('B', 11), stop('C', 31), stop('D', 41)])
        inbound['durations'] = [2 * MINUTE, 3 * MINUTE]
        depots = {1: {'name': 'Yard', 'routeIds': [1, 2]}}
        routes = [outbound, inbound]
        daily = {'01': DAY_MINUTES, '02': DAY_MINUTES}
        step = dict(STEP, start_wall_ms=0)
        rows = compare(routes, depots, raw=daily, step=step)
        self.assertEqual(rows['L1', 1]['scheduled_calls'], 10)
        self.assertEqual(rows['L1', 2]['scheduled_calls'], 4)
        self.assertEqual(rows['L1', 4]['scheduled_calls'], 2)
        self.assertEqual(rows['L1', 5]['scheduled_calls'], 0)
        self.assertEqual(rows['L1', 5]['steady_state_scheduled_calls'], 10)
        self.assertTrue(rows['L1', 5]['within_one_train'])
        self.assertFalse(rows['L1', 4]['within_one_train'])

        rows = compare(routes, depots, [arrival(5)] * 2, raw=daily, step=step)
        self.assertTrue(rows['L1', 5]['within_one_train'])
        rows = compare(routes, depots, raw=daily, step={'frequency': None})
        self.assertEqual(rows['L1', 5]['scheduled_calls'], 10)

    def test_shortfall_fails_step_even_with_flat_holding_and_lateness(self):
        routes = [route('01', 'Blue', [stop('A', 1), stop('C', 31)])]
        depots = {1: {'name': 'Yard', 'routeIds': [1]}}
        sample_times = list(range(0, WINDOW, 5000))
        dump = {'held': 0, 'routes': {'Blue': {'median_late_s': 0}}}
        dumps = [(stamp, dump) for stamp in (0, MINUTE, 2 * MINUTE, 5 * MINUTE, 6 * MINUTE, 7 * MINUTE)]
        rows = [{'time': '2026-12-01 21:00:00', 'wall_ms': 0,
                 'departures': {'Blue': {'departures_per_day': 432, 'median_s': 0}}}]
        step = {'headway': 29, 'frequency': 7, 'start_wall_ms': 0, 'end_wall_ms': WINDOW}
        settings = SimpleNamespace(warmup=0, window=5, min_dumps=3, max_gap=180, slope=0.1, lateness=10)
        events = [dict(arrival(1, 'Blue'), t='arrive', wall=stamp)
                  for stamp in (MINUTE, 2 * MINUTE)]
        telemetry = PLATFORMS, depots, sample_times, events, 5000
        with TemporaryDirectory() as temp:
            result = analyse_step(step, rows, dumps, (routes, STATIONS, DIM), telemetry, Path(temp), settings)
        self.assertEqual(result['verdict'], 'unstable')
        self.assertEqual(result['under_delivered_routes'],
                         {'Blue': {'delivered': 2, 'scheduled': 6, 'steady_state_scheduled': 6, 'platforms_short': 1}})


if __name__ == '__main__':
    unittest.main()
