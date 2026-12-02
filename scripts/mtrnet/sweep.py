"""Classify an N1 production-policy sweep from collector snapshots and optional MTR telemetry."""
from collections import Counter, defaultdict
from datetime import datetime
import gzip
import json
import math
from pathlib import Path
import re
from statistics import linear_regression, median


MINUTE = 60_000
DAY_MINUTES = 1440


def jsonl(path):
    with path.open('rb') as stream:
        for number, line in enumerate(stream, 1):
            try:
                yield json.loads(line)
            except ValueError as error:
                if line.endswith(b'\n'):
                    raise ValueError(f'{path}:{number}: {error}') from error
                # A running collector can still be writing the final line.


def wall_ms(local_time):
    return int(datetime.fromisoformat(local_time).timestamp() * 1000)


def dump_time(row):
    day, _ = row['time'].split()
    stamp = row['dump'].get('time')
    # parse_dump supplies the dump's local time of day. The poll may straddle midnight.
    if not stamp:
        return row['wall_ms']
    time = wall_ms(f'{day} {stamp}')
    return min((time - 86400000, time, time + 86400000), key=lambda t: abs(t - row['wall_ms']))


def read_series(path):
    rows = list(jsonl(path))
    dumps = {}
    for row in rows:
        row['wall_ms'] = wall_ms(row['time'])
        dump = row.get('dump')
        if dump and 'held' in dump:
            dumps[dump_time(row)] = dump
    return sorted(rows, key=lambda row: row['wall_ms']), sorted(dumps.items())


def read_steps(path):
    steps = list(jsonl(path))
    if not steps:
        raise ValueError(f'{path} has no steps')
    previous_end = None
    for step in sorted(steps, key=lambda row: row['start_wall_ms']):
        if step.get('mode') == 'clock_face':
            raise ValueError(f'{path} is a clock-face run (one step, no headway): analyse it with --whole; '
                             'the slot-aware analyzer is not written yet')
        start, end = step['start_wall_ms'], step['end_wall_ms']
        frequency, headway = step['frequency'], step['headway']
        if not (start < end and frequency > 0 and math.isfinite(headway) and headway > 0):
            raise ValueError(f'invalid N1 step: {step}')
        if previous_end is not None and start < previous_end:
            raise ValueError(f'overlapping N1 steps at {start}')
        previous_end = end
    return steps


def longest_queue(dump):
    return max((q['held'] for q in dump.get('queues', [])), default=0)


def within(points, start, end):
    return [point for point in points if start <= point[0] < end]


def max_gap(times, start, end):
    if not times:
        return end - start
    return max(b - a for a, b in zip([start, *times], [*times, end]))


def slope(points, value):
    if len(points) < 2:
        return None
    t0 = points[0][0]
    return linear_regression([(stamp - t0) / MINUTE for stamp, _ in points],
                             [value(dump) for _, dump in points]).slope


def range_of(values):
    return {'min': min(values), 'median': median(values), 'max': max(values)} if values else None


def lateness(dumps, rows, start, middle, end):
    # Use one source for a route across both windows. Web departures can fill a sparse dump route.
    departures = [(row['wall_ms'], row['departures']) for row in rows
                  if start <= row['wall_ms'] < end and 'departures' in row]
    aliases = {route.replace(' ', '_'): route for _, by_route in departures for route in by_route}
    dump_values = [(stamp, {aliases.get(route, route): values['median_late_s']
                            for route, values in dump.get('routes', {}).items() if route != '?'})
                   for stamp, dump in dumps]
    departure_values = [(stamp, {route: values['median_s'] for route, values in by_route.items()})
                        for stamp, by_route in departures]
    by_source = []
    for source in (dump_values, departure_values):
        windows = defaultdict(lambda: [[], []])
        for stamp, values in source:
            for route, late in values.items():
                windows[route][stamp >= middle].append(late)
        by_source.append(windows)
    routes = {}
    missing = []
    for route in sorted(by_source[0].keys() | by_source[1].keys()):
        for label, source in zip(('dump', 'departures'), by_source):
            windows = source.get(route)
            if windows and all(len(window) >= 2 for window in windows):
                first, second = map(median, windows)
                routes[route] = {'source': label, 'first_s': first, 'second_s': second, 'change_s': second - first}
                break
        else:
            missing.append(route)
    return routes, missing


def platform_label(station, name):
    return f'{station} P{name}' if station and name is not None else station


def route_topology(run):
    # N1 changes frequency on a fixed topology. Any complete snapshot identifies the calls.
    for path in sorted((run / 'routes').glob('*.json.gz')):
        try:
            with gzip.open(path, 'rt', encoding='utf8') as stream:
                data = json.load(stream)['data']
        except (EOFError, OSError, ValueError):
            continue  # a snapshot may be in flight
        stations = {station['id']: station['name'] for station in data['stations']}
        return data['routes'], stations, next(iter(data.get('dimensions', [])), None)
    return [], {}, None


def read_timetables(run, rows):
    by_id, by_name = defaultdict(list), defaultdict(list)
    for row in rows:
        for name, data in row.get('departures', {}).items():
            by_name[name].append(data['departures_per_day'])
        tick = row['time'].split()[1].replace(':', '')
        try:
            with gzip.open(run / 'departures' / f'{tick}.json.gz', 'rt', encoding='utf8') as stream:
                records = json.load(stream)['data']['departures']
        except (EOFError, OSError, ValueError):
            continue  # Raw timetable unavailable; use the collector's summary.
        for entry in records:
            by_id[entry['id']].append(sum(len(group['departures']) for group in entry['departures']))
    return ({key: median(counts) for key, counts in by_id.items()},
            {key: median(counts) for key, counts in by_name.items()})


def read_telemetry(paths, dimension):
    files = set()
    for path in map(Path, paths):
        files.update(path.glob('cityworld-mtr-telemetry*.jsonl') if path.is_dir() else [path])
    if not files:
        raise ValueError('no cityworld-mtr-telemetry*.jsonl files found')

    platforms = {}
    depots = {}
    samples = set()
    events = []
    period = 0
    for path in sorted(files):
        for record in jsonl(path):
            kind = record['t']
            if kind == 'meta':
                period = max(period, record.get('period', 0))
                for p in record.get('platforms', []):
                    platforms[p.get('dim'), p['id']] = (p.get('station'), p.get('name'), p.get('ends'))
                for depot in record.get('depots', []):
                    if dimension is None or depot.get('dim') == dimension:
                        depots[depot.get('dim'), depot['id']] = depot
            elif dimension is None or record.get('dim') == dimension:
                if kind == 'sample':
                    samples.add(record['wall'])
                elif kind in ('arrive', 'reverse', 'hold_start', 'hold_end'):
                    events.append(record)
                    if kind == 'arrive' and record.get('station'):
                        platforms.setdefault((record.get('dim'), record['platform']),
                                             (record['station'], record.get('platformName'), None))
    events.sort(key=lambda event: event['wall'])
    return platforms, depots, sorted(samples), events, max(5000, period * 200)


def telemetry_elements(platforms, events, start, end):
    arrivals, turns, holds = [], Counter(), Counter()
    open_holds = {}
    for event in events:
        wall = event['wall']
        kind = event['t']
        dim = event.get('dim')
        if kind in ('hold_start', 'hold_end'):
            train = dim, event.get('depot'), event['train']
            platform = dim, event.get('next')
            if kind == 'hold_start':
                open_holds[train] = (wall, platform)
            else:
                began, _ = open_holds.pop(train, (wall - event['seconds'] * 1000, platform))
                overlap = max(0, min(wall, end) - max(began, start))
                if overlap and wall > began:
                    holds[platform] += event['seconds'] * overlap / (wall - began)
        elif start <= wall < end:
            if kind == 'arrive':
                arrivals.append(event)
            elif event.get('rail'):
                turns[(dim, tuple(event['rail']))] += 1
    for began, platform in open_holds.values():
        overlap = end - max(began, start)
        if overlap > 0:
            holds[platform] += overlap / 1000
    minutes = (end - start) / MINUTE
    return arrivals, [
        {'dimension': key[0], 'platform': label_for_key(platforms, key),
         'station': platforms.get(key, (None, None))[0], 'total_s': round(seconds, 1)}
        for key, seconds in holds.most_common()
    ], [
        {'dimension': dim, 'rail': list(rail), 'reverses': n, 'per_min': round(n / minutes, 3)}
        for (dim, rail), n in turns.most_common()
    ]


def label_for_key(platforms, key):
    return platform_label(*platforms.get(key, (None, None, None))[:2]) or key[1]


def route_name(entry):
    return entry.get('number') or entry['name']


def route_circuits(routes, depots):
    # One depot dispatch runs all of its route IDs in order, at the same rate.
    by_id = {int(entry['id'], 16): entry for entry in routes}
    circuits = defaultdict(list)
    for depot in depots.values():
        unsigned_ids = (route_id % (1 << 64) for route_id in depot.get('routeIds', []))
        route_ids = tuple(route_id for route_id in unsigned_ids if route_id in by_id)
        if route_ids:
            circuits[route_ids].append(depot)
    # Older telemetry has no depot order. Keep each map entry independent.
    if not depots:
        for entry in routes:
            circuits[int(entry['id'], 16),].extend(
                {'name': name} for name in set(entry.get('depots', [])))
    return [(assigned, [by_id[route_id] for route_id in route_ids])
            for route_ids, assigned in circuits.items() if assigned]


def call_path(entries, platforms, stations, dimension):
    by_name = defaultdict(list)
    for key, (station, name, _) in platforms.items():
        if dimension is None or key[0] == dimension:
            by_name[station, name].append(key)

    path = []
    unresolved = set()
    elapsed = 0
    previous_key = None
    for entry in entries:
        durations = iter(entry.get('durations', []))
        for stop in entry['stations']:
            arrival_offset = elapsed
            # Do not assume time for dwell or for the connection between route entries.
            elapsed += max(0, next(durations, 0) or 0)
            if stop.get('dwellTime', 1) <= 0:
                previous_key = None
                continue
            station, name = stations.get(stop['id'], stop['id']), stop.get('name')
            candidates = by_name[station, name]
            duplicate_name = len(candidates) > 1
            if len(candidates) > 1 and all(axis in stop for axis in 'xyz'):
                position = [stop[axis] for axis in 'xyz']
                candidates = [key for key in candidates if platforms[key][2] is not None
                              and all(abs(2 * x - a - b) <= 1 for x, a, b in
                                      zip(position, platforms[key][2][:3], platforms[key][2][3:]))]
            key = candidates[0] if len(candidates) == 1 else (
                dimension, platform_label(station, name))
            call = route_name(entry), key
            if duplicate_name and len(candidates) != 1:
                unresolved.add(call)
            # Adjacent entries using the same physical platform share one dwell.
            # MTR's route label on that dwell is the onward service.
            if previous_key == key:
                path[-1] = (*call, path[-1][2])
            else:
                path.append((*call, arrival_offset))
            previous_key = key
    return path, unresolved


def policy_rate(step, entry):
    # Legacy collector fallback when a numbered CityWorld route has no published count.
    route = route_name(entry)
    if not step.get('right_sized') and step['frequency'] and re.fullmatch(r'(L|IC|ICE)\d+', route):
        frequency = step['frequency']
        if route.startswith('I'):
            # Match MtrStations: round to a headway in seconds, then back to a frequency.
            intercity_headway = math.floor(200 / ((frequency + 1) // 2) + 0.5)
            frequency = math.floor(200 / intercity_headway + 0.5)
        return 60 * frequency / 200
    return None


def delivery(timetables, step, topology, telemetry_platforms, depots, arrivals, start, end):
    routes, stations, dimension = topology
    daily_by_id, daily_by_name = timetables
    minutes = (end - start) / MINUTE
    reset = step.get('start_wall_ms') if step['frequency'] else None
    expected = defaultdict(list)
    candidates, final_at_yard = defaultdict(set), defaultdict(set)
    unresolved = set()
    circuits = route_circuits(routes, depots)
    active_ids = {entry['id'] for _, entries in circuits for entry in entries}
    entry_counts = Counter(route_name(entry) for entry in routes if entry['id'] in active_ids)
    circuit_counts = Counter(route_id for _, entries in circuits
                             for route_id in {entry['id'] for entry in entries})
    for assigned, entries in circuits:
        # Continuous movement modes do not have a map departure timetable.
        if entries[0].get('type', '').startswith('cable_car'):
            continue
        path, ambiguous = call_path(entries, telemetry_platforms, stations, dimension)
        unresolved.update(ambiguous)
        if not path:
            continue
        published = [daily_by_id[entry['id']] for entry in entries
                     if entry['id'] in daily_by_id and circuit_counts[entry['id']] == 1]
        summary = [daily_by_name[route_name(entry)] / entry_counts[route_name(entry)]
                   for entry in entries
                   if route_name(entry) in daily_by_name and circuit_counts[entry['id']] == 1]
        if published:
            # Each direction exports the same dispatches at its last stop. The
            # endpoint projections can differ near the edges of the 24-hour export.
            rate, source = max(published) / DAY_MINUTES, 'published timetable'
        elif summary:
            rate, source = max(summary) / DAY_MINUTES, 'collector summary'
        else:
            rate, source = policy_rate(step, entries[0]), 'headway policy'
            if rate is not None:
                rate *= len(assigned)
        for route, key, offset in path:
            available = minutes if reset is None else max(0, end - max(start, reset + offset)) / MINUTE
            expected[route, key].append((rate, source, available))
            for depot in assigned:
                candidates[depot['name'], key].add(route)
        if path[0][1] == path[-1][1]:
            # Finite runs can stop on the same platform both leaving and returning to
            # the yard. The return can have no route label as there is no onward stop.
            route, key, _ = path[-1]
            for depot in assigned:
                if not depot.get('repeatInfinitely'):
                    final_at_yard[depot['name'], key].add(route)

    counts, unmatched = Counter(), Counter()
    for event in arrivals:
        key = event.get('dim'), event['platform']
        route = event.get('route')
        depot_key = event.get('depot'), key
        options = candidates.get(depot_key, set())
        if not route:
            inferred = final_at_yard.get(depot_key, options)
            if len(inferred) == 1:
                route = next(iter(inferred))
        if routes and route not in options:
            unmatched[route, key] += 1
        else:
            counts[route, key] += 1

    if not routes:
        observed = defaultdict(set)
        for route, key in counts:
            if route:
                observed[route].add(key)
        for route in observed.keys() | daily_by_name.keys():
            if route in daily_by_name:
                rate, source = daily_by_name[route] / DAY_MINUTES, 'collector summary'
            else:
                rate, source = policy_rate(step, {'name': route}), 'headway policy'
            for key in observed[route] or [(dimension, None)]:
                expected[route, key].append((rate, source, minutes))

    delivered = []
    for route, key in expected.keys() | counts.keys() | unmatched.keys():
        rates = expected.get((route, key), [])
        missing = any(rate is None for rate, _, _ in rates)
        known = bool(rates) and not missing and (route, key) not in unresolved
        outside_path = unmatched[route, key]
        observed = counts[route, key] if rates else counts[route, key] + outside_path
        scheduled = sum(rate * available for rate, _, available in rates) if known else None
        full_window = sum(rate * minutes for rate, _, _ in rates) if known else None
        matches = scheduled - observed <= 1 + 1e-9 and observed - full_window <= 1 + 1e-9 if known else None
        delivered.append({
            'route': route, 'dimension': key[0], 'platform_id': key[1] if isinstance(key[1], int) else None,
            'platform': label_for_key(telemetry_platforms, key), 'calls': observed,
            'calls_per_min': round(observed / minutes, 3),
            'scheduled_calls': round(scheduled, 3) if known else None,
            'scheduled_per_min': round(scheduled / minutes, 3) if known else None,
            'steady_state_scheduled_calls': round(full_window, 3) if known else None,
            'schedule_sources': sorted({source for _, source, _ in rates}) if known else [],
            'within_one_train': matches,
            'schedule_missing': missing,
            'platform_ambiguous': (route, key) in unresolved,
            'calls_outside_topology': outside_path,
        })
    return sorted(delivered, key=lambda row: (str(row['route']), str(row['platform']), str(row['platform_id'])))


def delivery_summary(calls):
    by_route = defaultdict(list)
    for call in calls:
        if call['scheduled_calls'] is not None:
            by_route[call['route']].append(call)

    def totals(rows):
        return {
            'delivered': sum(row['calls'] for row in rows),
            'scheduled': round(sum(row['scheduled_calls'] for row in rows), 3),
            'steady_state_scheduled': round(sum(row['steady_state_scheduled_calls'] for row in rows), 3),
            'platforms_short': sum(row['within_one_train'] is False and row['calls'] < row['scheduled_calls']
                                   for row in rows),
        }

    routes = {route: totals(rows) for route, rows in sorted(by_route.items())}
    overall = totals([row for rows in by_route.values() for row in rows])
    return overall, {route: counts for route, counts in routes.items() if counts['platforms_short']}


def dump_binding(dumps):
    held = Counter()
    for _, dump in dumps:
        for queue in dump.get('queues', []):
            if queue['platform']:
                station = queue['platform'].rsplit(' P', 1)[0]
                held[station] += queue['held']
    return held.most_common(1)[0][0] if held else None


def analyse_step(step, rows, dumps, topology, telemetry, run, a):
    start = step['start_wall_ms'] + round(a.warmup * MINUTE)
    middle = start + round(a.window * MINUTE)
    end = middle + round(a.window * MINUTE)
    stop = min(end, step['end_wall_ms'])
    samples = within(dumps, start, stop)
    window_counts = [len(within(samples, start, middle)), len(within(samples, middle, end))]
    sample_gap = max_gap([time for time, _ in samples], start, end)
    quality, failures, notes = [], [], []
    if stop < end:
        quality.append('step ended before both analysis windows were complete')
    if min(window_counts) < a.min_dumps:
        quality.append(f'too few dumps in the two windows ({window_counts[0]}/{window_counts[1]}, '
                       f'need {a.min_dumps} each)')
    if sample_gap > a.max_gap * 1000:
        quality.append(f'dump gap of {sample_gap / 1000:g} s exceeds {a.max_gap:g} s')

    stats = {}
    for key, measure in (('held', lambda d: d['held']), ('longest_queue', longest_queue)):
        estimate = slope(samples, measure)
        stats[key] = {'trains': range_of([measure(d) for _, d in samples]),
                      'slope_per_min': round(estimate, 4) if estimate is not None else None}
        if estimate is not None and estimate > a.slope:
            failures.append(f'{key.replace("_", " ")} grew {estimate:+.2f} trains/min (limit {a.slope:g})')

    late, missing = lateness(samples, rows, start, middle, stop)
    if not late:
        quality.append('no route has two lateness samples in each window')
    if missing:
        quality.append(f'insufficient lateness samples for {len(missing)} route(s), including '
                       + ', '.join(missing[:5]))
    growing = sorted((route for route in late if late[route]['change_s'] > a.lateness),
                     key=lambda route: -late[route]['change_s'])
    if growing:
        examples = ', '.join(f"{route} {late[route]['change_s']:+g} s" for route in growing[:5])
        failures.append(f'median lateness grew more than {a.lateness:g} s on {len(growing)} route(s): {examples}')

    calls, holds, turns = [], [], []
    station_holds = Counter()
    if telemetry is None:
        notes.append('telemetry absent, so scheduled call delivery is unverified')
    else:
        platforms, depots, times, events, gap_limit = telemetry
        sample_times = [time for time in times if start <= time < stop]
        gap = max_gap(sample_times, start, end)
        if not sample_times or gap > gap_limit:
            quality.append(f'telemetry does not cover both windows (largest sample gap {gap / 1000:g} s)')
        if stop > start:
            arrivals, holds, turns = telemetry_elements(platforms, events, start, stop)
            step_rows = [row for row in rows if start <= row['wall_ms'] < stop]
            calls = delivery(read_timetables(run, step_rows), step, topology, platforms,
                             depots, arrivals, start, stop)
            known = [call for call in calls if call['within_one_train'] is not None]
            if not known:
                quality.append('no scheduled platform calls could be checked')
            unscheduled = sorted({call['route'] for call in calls if call['schedule_missing']})
            if unscheduled:
                quality.append('scheduled rates unavailable for ' + ', '.join(unscheduled))
            ambiguous = [call for call in calls if call['platform_ambiguous']]
            if ambiguous:
                quality.append(f'platform IDs ambiguous for {len(ambiguous)} scheduled route/platform count(s)')
            missed = [call for call in known if not call['within_one_train']]
            if missed:
                def difference(call):
                    observed = call['calls']
                    return max(call['scheduled_calls'] - observed, observed - call['steady_state_scheduled_calls'])

                worst = max(missed, key=difference)
                scheduled = (worst['scheduled_calls'] if worst['calls'] < worst['scheduled_calls']
                             else worst['steady_state_scheduled_calls'])
                failures.append(f"{len(missed)} route/platform count(s) differed by more than one train. "
                                f"{worst['route']} at {worst['platform']}: {worst['calls']} delivered, "
                                f"{scheduled:g} scheduled")
            for hold in holds:
                if hold['station']:
                    station_holds[hold['station']] += hold['total_s']

    if not quality and not failures:
        notes.insert(0, 'held, queue and lateness screens passed' if telemetry is None
                     else 'held, queue, lateness and delivery screens passed')

    delivery_totals, under_delivered = delivery_summary(calls) if telemetry is not None else (None, {})
    all_dumps = within(dumps, step['start_wall_ms'], step['end_wall_ms'])
    binding = (station_holds.most_common(1)[0][0] if station_holds else dump_binding(samples or all_dumps))
    return {
        **step, 'realized_local_headway_s': round(200 / step['frequency'], 3) if step['frequency'] else None,
        'verdict': 'inconclusive' if quality else 'unstable' if failures else 'stable',
        'reasons': quality + failures + notes,
        'analysis_start_wall_ms': start, 'analysis_end_wall_ms': end,
        'dumps_by_window': window_counts, 'max_dump_gap_s': sample_gap / 1000,
        'step_dump_count': len(all_dumps),
        'step_held': range_of([dump['held'] for _, dump in all_dumps]),
        'step_longest_queue': range_of([longest_queue(dump) for _, dump in all_dumps]),
        **stats, 'lateness_by_route': late, 'routes_with_insufficient_lateness': missing,
        'calls_by_route_platform': calls,
        'delivery_totals': delivery_totals,
        'under_delivered_routes': under_delivered,
        'worst_holds': holds[:8], 'worst_turnbacks': turns[:8], 'binding_station': binding,
        'binding_source': ('telemetry hold seconds' if station_holds else
                           'analysis dump queues' if samples else 'step dump queues') if binding else None,
    }


def system_metric(results):
    stable = [step['headway'] for step in results if step['headway'] and step['verdict'] == 'stable']
    unstable = [step['headway'] for step in results if step['headway'] and step['verdict'] == 'unstable']
    shortest = min(stable, default=None)
    return {
        'shortest_stable_headway_s': shortest,
        'next_unstable_at_higher_load_s': max((h for h in unstable if shortest and h < shortest), default=None),
        'non_monotone': any(bad > good for bad in unstable for good in stable),
        'mixed_verdict_headways_s': sorted(set(stable) & set(unstable)),
    }


def analyse(a):
    for label in ('warmup', 'window', 'slope', 'lateness', 'max_gap'):
        value = getattr(a, label)
        if not math.isfinite(value) or value < 0 or (label in ('window', 'max_gap') and value == 0):
            raise ValueError(f'invalid --{label.replace("_", "-")}: {value}')
    if a.min_dumps < 2 or round(a.window * MINUTE) < 1:
        raise ValueError('need at least two dumps per window and a window of at least one millisecond')
    run = Path(a.run)
    rows, dumps = read_series(run / 'series.jsonl')
    if not rows:
        raise ValueError(f'{run / "series.jsonl"} has no collector rows')
    if a.whole:
        steps = [{
            'headway': None, 'frequency': None,
            'start_wall_ms': min(rows[0]['wall_ms'], dumps[0][0]) if dumps else rows[0]['wall_ms'],
            'end_wall_ms': max(rows[-1]['wall_ms'], dumps[-1][0]) + 1 if dumps else rows[-1]['wall_ms'] + 1,
        }]
    else:
        steps = read_steps(Path(a.steps) if a.steps else run.parent / 'n1-steps.jsonl')
    topology = route_topology(run) if a.telemetry else ([], {}, None)
    telemetry = read_telemetry(a.telemetry, topology[2]) if a.telemetry else None
    results = [analyse_step(step, rows, dumps, topology, telemetry, run, a) for step in steps]
    return {
        'policy': 'whole collector run' if a.whole else 'CityWorld production headway sweep',
        'settings': {'warmup_min': a.warmup, 'window_min': a.window, 'slope_limit_per_min': a.slope,
                     'lateness_tolerance_s': a.lateness, 'min_dumps_per_window': a.min_dumps,
                     'max_dump_gap_s': a.max_gap},
        'steps': results, 'system': system_metric(results),
    }

