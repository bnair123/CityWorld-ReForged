"""Run with python -I test_plan.py."""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

from plan import periodic_journeys, platform_overlaps


def service(name, start, end, departure, arrival, start_platform, end_platform):
    return {'service': name, 'headway_s': 100, 'departures_per_direction_per_cycle': 1,
            'directions': [{'calls': [
                {'station': start, 'arrival_s': None, 'departure_s': departure,
                 'platform_id': start_platform, 'platform': start_platform},
                {'station': end, 'arrival_s': arrival, 'departure_s': None,
                 'platform_id': end_platform, 'platform': end_platform},
            ]}]}


def test():
    a = service('A1', 'A', 'X', 0, 88, 'A1', 'X1')
    b = service('B1', 'X', 'B', 15, 35, 'X1', 'B1')
    rep = periodic_journeys([a, b], 100, ['A', 'B'], {'X'}, 15)
    assert rep['unreachable_pairs'] == 1
    assert rep['pairs_with_timed_connection_share'] == 0.5
    assert rep['waiting']['mean_first_boarding_s'] == 50
    assert rep['waiting']['change_wait']['worst_s'] == 7
    assert rep['waiting']['mean_total_wait_s'] == 57
    assert not platform_overlaps([a, b], 100)

    c = service('C1', 'X', 'C', 5, 40, 'X2', 'C1')
    d = service('D1', 'D', 'X', 10, 99, 'D1', 'X2')
    assert len(platform_overlaps([c, d], 100)) == 1


if __name__ == '__main__':
    test()

