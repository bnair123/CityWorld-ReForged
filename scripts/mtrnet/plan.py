"""Build and score version 1 periodic timetables from scenario JSON and a save snapshot.

Input scenarios use drop/skip/headways/timed plus cycle_s and offsets_s.
Each offsets_s entry is [first-call departure, return first-call departure],
in the saved depot's route order. The cycle is in real seconds.
"""
import collections
import heapq
import itertools
import json
import math

import clockface
import journeys
import model
from rails import rail_key


def path_seconds(net, coef, path):
    """Approximate time between midpoints of two rails, also on non-passenger legs."""
    edges = [net.g.E[i] for i in path]
    raw = sum(e.seconds for e in edges) - (edges[0].seconds + edges[-1].seconds) / 2
    return max(raw, model.estimate(net, coef, path))


def timetable(net, coef, services, moves, cycle, offsets, hubs):
    if not isinstance(cycle, int) or cycle <= 0:
        raise ValueError('cycle_s must be a positive integer')
    by_number = collections.defaultdict(dict)
    for s in services:
        by_number[s['num']][s['route_id']] = s
    if set(by_number) != set(offsets):
        raise ValueError('offsets_s must list every active service once')

    duties = []
    if hubs - {name for s in services for name in s['names']}:
        raise ValueError('timed station must have a call in the plan')
    pattern = {name: [] for name in sorted(hubs)}
    for depot, routes, sidings in net.depots():
        num = net.number[routes[0]['id']]
        if num not in by_number:
            continue
        selected = by_number.pop(num)
        if len(routes) != 2 or set(selected) != {r['id'] for r in routes}:
            raise ValueError(f'{num}: expected a single depot with two directions')
        hw = selected[routes[0]['id']]['hw']
        count = round(cycle / hw)
        if count < 1 or not math.isclose(count * hw, cycle, abs_tol=1e-8):
            raise ValueError(f'{num}: headway must divide the cycle')
        phases = offsets[num]
        if len(phases) != 2 or any(not 0 <= phase < hw for phase in phases):
            raise ValueError(f'{num}: give two first-call offsets in [0, headway_s)')
        service_moves = [m for m in moves if m.number == num]
        deadheads = [m for m in service_moves if m.kind == 'depot']
        turnbacks = [m for m in service_moves if m.kind == 'terminus']
        if len(deadheads) != 2 or len(turnbacks) != 1:
            raise ValueError(f'{num}: expected depot out, far-end turn and depot return paths')

        directions = []
        for route, phase in zip(routes, phases):
            rid = route['id']
            s = selected[rid]
            pids = s.get('platform_ids') or [p['platformId'] for p in route['routePlatformData']]
            if len(pids) != len(s['names']) or s['hw'] != hw:
                raise ValueError(f'{num}: inconsistent platforms or headway across routes')
            calls = []
            for i, (name, pid, ride) in enumerate(zip(s['names'], pids, s['t'])):
                if net.platform_name(pid)[0] != name:
                    raise ValueError(f'{num}: platform {pid} does not serve {name}')
                arrival = ride + phase if i else None
                departure = phase if i == 0 else (arrival + model.DWELL if i < len(pids) - 1 else None)
                call = {'station': name, 'station_id': str(net.plat_station[pid]),
                        'platform': net.platform_name(pid)[1], 'platform_id': str(pid),
                        'arrival_s': arrival, 'departure_s': departure}
                calls.append(call)
                if name in hubs:
                    for k in range(count):
                        pattern[name].append({
                            'service': num, 'route_id': str(rid), 'call': i,
                            'platform_id': str(pid), 'platform': call['platform'],
                            'arrival_offset_s': (arrival + k * hw) % cycle if arrival is not None else None,
                            'departure_offset_s': (departure + k * hw) % cycle if departure is not None else None,
                        })
            directions.append({'route_id': str(rid), 'first_departure_offset_s': phase, 'calls': calls})

        travel_out, travel_back = [path_seconds(net, coef, m.path) for m in deadheads]
        turn = path_seconds(net, coef, turnbacks[0].path) + 2 * model.DWELL
        earliest_return = directions[0]['calls'][-1]['arrival_s'] + turn
        return_wait = (phases[1] - earliest_return) % hw
        return_start = earliest_return + return_wait
        reverse_duty = directions[1]['calls'][-1]['arrival_s'] - phases[1]
        launch_offset = (phases[0] - travel_out - model.DWELL) % hw
        pockets = [{'station': m.frm, 'next_station': m.to,
                    'movement': m.kind, 'pocket_station': station, 'rail_key': key,
                    'speed_kmh': speed, 'on_platform': platform}
                   for m in service_moves for station, key, speed, platform in net.turns(m.path)]
        duties.append({
            'service': num, 'tier': selected[routes[0]['id']]['kind'], 'headway_s': hw,
            'departures_per_direction_per_cycle': count, 'directions': directions,
            'depot': {'name': depot['name'], 'id': str(depot['id']),
                      'saved_siding_rails': len({rail_key(net.g.E[i].rail) for i in sidings}),
                      'siding_ids': [str(i) for i in net.depot_siding_ids(depot)],
                      'estimated_launch_offsets_s': [launch_offset + k * hw for k in range(count)]},
            'turn_backs': pockets,
            'far_end_turn_minimum_s_estimate': turn,
            'far_end_hold_s': return_wait,
            'minimum_active_trains_estimate': math.ceil(
                (return_start - phases[0] + reverse_duty + travel_out + travel_back + 2 * model.DWELL) / hw),
        })
    if by_number:
        raise ValueError(f'no unique saved depot for {", ".join(sorted(by_number))}')
    for events in pattern.values():
        events.sort(key=lambda e: (min(x for x in (e['arrival_offset_s'], e['departure_offset_s']) if x is not None),
                                   e['service'], e['route_id'], e['call']))
    return sorted(duties, key=lambda d: d['service']), pattern


def wait_summary(paths):
    """Waiting on selected journeys. Walking time is accounted for in journey time."""
    first = []
    totals = []
    by_station = collections.defaultdict(list)
    for path in paths:
        first.append(path[0][1])
        totals.append(sum(wait for _, wait in path))
        for station, wait in path[1:]:
            by_station[station].append(wait)

    def changes(waits):
        return {'changes': len(waits), 'mean_s': round(sum(waits) / len(waits), 3) if waits else None,
                'worst_s': round(max(waits), 3) if waits else None}

    all_changes = list(itertools.chain.from_iterable(by_station.values()))
    return {'mean_first_boarding_s': round(sum(first) / len(first), 3) if first else None,
            'mean_total_wait_s': round(sum(totals) / len(totals), 3) if totals else None,
            'change_wait': changes(all_changes),
            'by_station': {station: changes(waits) for station, waits in sorted(by_station.items())}}


def periodic_journeys(duties, cycle, stations, timed, wait, samples=97):
    """Earliest arrival for uniform entry phases. Track short transfers on the chosen journey."""
    edges = collections.defaultdict(list)
    for duty in duties:
        hw = duty['headway_s']
        for direction in duty['directions']:
            calls = direction['calls']
            for i, a in enumerate(calls[:-1]):
                dep = a['departure_s']
                for b in calls[i + 1:]:
                    if a['station'] != b['station']:
                        edges[a['station']].append((b['station'], dep, b['arrival_s'] - dep, hw))
    pair_counts = collections.Counter()
    reachable = collections.Counter()
    totals = collections.Counter()
    paths = []
    for origin in stations:
        for i in range(samples):
            at = (i + 0.5) * cycle / samples
            best = {origin: (at, True)}
            waits = {origin: ()}
            todo = [(at, True, origin)]
            while todo:
                now, no_timing, station = heapq.heappop(todo)
                if best[station] != (now, no_timing):
                    continue
                ready = now + (journeys.WALK if station != origin else 0)
                for end, phase, ride, hw in edges[station]:
                    remaining = (phase - ready) % hw
                    if math.isclose(remaining, hw, abs_tol=1e-7):
                        remaining = 0.0
                    connected = not no_timing or (
                        station != origin and station in timed and remaining <= wait)
                    arrival = ready + remaining + ride
                    key = (arrival, not connected)
                    if key < best.get(end, (math.inf, True)):
                        best[end] = key
                        waits[end] = waits[station] + ((station, hw / 2 if station == origin else remaining),)
                        heapq.heappush(todo, (*key, end))
            for destination in stations:
                if destination == origin or destination not in best:
                    continue
                now, no_timing = best[destination]
                pair = (origin, destination)
                totals[pair] += now - at
                reachable[pair] += 1
                pair_counts[pair] += not no_timing
                paths.append(waits[destination])

    pairs = len(stations) * (len(stations) - 1)
    return {
        'mean_s': round(sum(totals.values()) / sum(reachable.values()), 2) if reachable else None,
        'unreachable_pairs': pairs - len(reachable),
        'pairs_with_timed_connection_share': round(sum(v > 0 for v in pair_counts.values()) / pairs, 4) if pairs else None,
        'journey_samples_with_timed_connection_share': round(sum(pair_counts.values()) / (pairs * samples), 4) if pairs else None,
        'departure_phases_sampled': samples, 'waiting': wait_summary(paths),
    }



def platform_overlaps(duties, cycle):
    """Screen scheduled dwell windows, using one ordinary dwell at each endpoint."""
    windows = collections.defaultdict(list)
    for duty in duties:
        for direction in duty['directions']:
            for call in direction['calls']:
                a, d = call['arrival_s'], call['departure_s']
                start = d - model.DWELL if a is None else a
                finish = a + model.DWELL if d is None else d
                for i in range(duty['departures_per_direction_per_cycle']):
                    offset = (start + i * duty['headway_s']) % cycle
                    windows[call['platform_id']].append((offset, finish - start, duty['service'], call))
    conflicts = []
    for rows in windows.values():
        for (start, dwell, first, call), (other, other_dwell, second, _) in itertools.combinations(rows, 2):
            gap = (other - start) % cycle
            if gap < dwell - 1e-7 or cycle - gap < other_dwell - 1e-7:
                conflicts.append({'station': call['station'], 'platform': call['platform'],
                                  'platform_id': call['platform_id'], 'services': [first, second],
                                  'start_offsets_s': [start, other]})
    return conflicts


def edge_targets(services, hubs, cycle):
    """Signed changes for a symmetric half-cycle pulse, including one hub dwell."""
    half = cycle / 2
    for start, end, seconds, service in clockface.edges(services, hubs, node_dwell=model.DWELL):
        target = half * max(1, round(seconds / half))
        yield {'from': start, 'to': end, 'service': service, 'current_s': round(seconds, 2),
               'target_s': target, 'change_s': round(target - seconds, 2)}


def run(c, write):
    scenarios = []
    for path in c.args.scenarios:
        with open(path, encoding='utf8') as f:
            scenarios.extend(json.load(f)['scenarios'])
    if not scenarios or len({s['name'] for s in scenarios}) != len(scenarios):
        raise ValueError('give one or more uniquely named scenarios')
    stations = sorted(c.net.by_name)
    groups = {'all_stations': stations, 'local_stations': c.scored}
    base_waits = {}
    base_best = journeys.plan(c.svcs, stations, wait_details=base_waits)
    baseline = {}
    for label, group in groups.items():
        mean, missing = journeys.score(base_best, group)
        baseline[label] = {'mean_s': round(mean, 2), 'unreachable_pairs': missing,
                           'waiting': wait_summary(path for a in group for b, path in base_waits[a].items()
                                                   if b in group)}
    base_capacity = model.utilisation(c.caps, model.account(c.net, c.moves))
    results = []
    for scenario in scenarios:
        if any(op['op'] not in ('drop', 'skip', 'headways', 'timed') for op in scenario['ops']):
            raise ValueError('plan requires save-backed services; supported ops are drop, skip, headways and timed')
        svcs, moves, _, hubs, wait = journeys.apply(c.net, c.coef['coef'], c.svcs, c.moves, scenario, c.hw, c.planned)
        cycle = scenario['cycle_s']
        duties, events = timetable(c.net, c.coef['coef'], svcs, moves, cycle, scenario['offsets_s'], hubs)
        loads = model.account(c.net, moves)
        utilisation = model.utilisation(c.caps, loads)
        assumed = journeys.plan(svcs, stations, hubs, wait)
        scores = {}
        if wait < 0:
            raise ValueError('timed wait must be nonnegative')
        for label, group in groups.items():
            mean, missing = journeys.score(assumed, group)
            scores[label] = {
                'fixed_transfer_model': {'mean_s': round(mean, 2) if mean is not None else None,
                                         'delta_vs_baseline_s': round(mean - baseline[label]['mean_s'], 2)
                                         if mean is not None else None, 'unreachable_pairs': missing},
                'scheduled': periodic_journeys(duties, cycle, group, hubs, wait),
            }
        frequencies = {s['service']: s['headway_s'] for s in duties}
        baseline_services = {s['num']: s['hw'] for s in c.svcs}
        slower = {num: frequencies.get(num) for num, hw in baseline_services.items()
                  if num not in frequencies or frequencies[num] > hw + 1e-8}
        wait_base = baseline['all_stations']['waiting']['change_wait']
        wait_plan = scores['all_stations']['scheduled']['waiting']['change_wait']
        change_wait_regressions = [key for key in ('mean_s', 'worst_s')
                                   if wait_plan[key] is not None and
                                   (wait_base[key] is None or wait_plan[key] > wait_base[key])]
        conflicts = platform_overlaps(duties, cycle)
        over_limit = {kind: [e for e in elements if e.get('utilisation', 0) >= .8]
                      for kind, elements in loads.items()}
        unrated = {k: sum('utilisation' not in e for e in v) for k, v in loads.items()}
        result = {'name': scenario['name'], 'cycle_s': cycle, 'walk_s': journeys.WALK, 'timed_wait_s': wait,
                  'services': duties, 'hubs': events, 'scores': scores, 'utilisation': utilisation,
                  'unrated_elements': unrated,
                  'loads': loads, 'platform_dwell_overlaps': conflicts,
                  'constraints': {'passes': not any((slower, change_wait_regressions, conflicts,
                                                     any(over_limit.values()), any(unrated.values()),
                                                     scores['all_stations']['scheduled']['unreachable_pairs'])),
                                  'slower_or_missing_services': slower, 'change_wait_regressions': change_wait_regressions,
                                  'elements_at_or_above_80_percent': over_limit},

                  'half_cycle_edge_targets': list(edge_targets(svcs, hubs, cycle))}
        results.append(result)
        all_score = scores['all_stations']
        print(f"{scenario['name']}: {all_score['scheduled']['mean_s']} s scheduled, "
              f"{all_score['scheduled']['unreachable_pairs']} unreachable, "
              f"system factor {utilisation['system_factor']}")
    write(c.args.out, 'plan.json', {'schema_version': 1,
                                  'baseline': {'scores': baseline, 'utilisation': base_capacity}, 'plans': results})

