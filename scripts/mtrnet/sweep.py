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


def read_telemetry(paths, dimension):
    files = set()
    for path in map(Path, paths):
        files.update(path.glob('cityworld-mtr-telemetry*.jsonl') if path.is_dir() else [path])
    if not files:
        raise ValueError('no cityworld-mtr-telemetry*.jsonl files found')

    platforms = {}
    samples = set()
    events = []
    period = 0
    for path in sorted(files):
        for record in jsonl(path):
            kind = record['t']
            if kind == 'meta':
                period = max(period, record.get('period', 0))
                for p in record.get('platforms', []):
                    platforms[(p.get('dim'), p['id'])] = (p.get('station'), p.get('name'))
            elif dimension is None or record.get('dim') == dimension:
                if kind == 'sample':
                    samples.add(record['wall'])
                elif kind in ('arrive', 'reverse', 'hold_start', 'hold_end'):
                    events.append(record)
                    if kind == 'arrive' and record.get('station'):
                        platforms.setdefault((record.get('dim'), record['platform']),
                                             (record['station'], record.get('platformName')))
    events.sort(key=lambda event: event['wall'])
    return platforms, sorted(samples), events, max(5000, period * 200)


def telemetry_elements(platforms, events, start, end):
    calls, turns, holds = Counter(), Counter(), Counter()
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
                key = dim, event['platform']
                calls[(event.get('route'), key)] += 1
            elif event.get('rail'):
                turns[(dim, tuple(event['rail']))] += 1
    for began, platform in open_holds.values():
        overlap = end - max(began, start)
        if overlap > 0:
            holds[platform] += overlap / 1000
    minutes = (end - start) / MINUTE
    return calls, [
        {'dimension': key[0], 'platform': platform_label(*platforms.get(key, (None, None))) or key[1],
         'station': platforms.get(key, (None, None))[0], 'total_s': round(seconds, 1)}
        for key, seconds in holds.most_common()
    ], [
        {'dimension': dim, 'rail': list(rail), 'reverses': n, 'per_min': round(n / minutes, 3)}
        for (dim, rail), n in turns.most_common()
    ]


def delivery(rows, step, topology, platforms, calls, start, end):
    routes, stations, dimension = topology
    daily = defaultdict(list)
    for row in rows:
        for route, data in row.get('departures', {}).items():
            daily[route].append(data['departures_per_day'])

    directions = defaultdict(list)
    for route in routes:
        if route.get('depots'):
            directions[route.get('number') or route['name']].append(route)
    platform_keys = {platform_label(*names): key for key, names in platforms.items()
                     if dimension is None or key[0] == dimension}
    expected_rates = Counter()
    frequency = step['frequency']
    for route in sorted(daily.keys() | directions.keys() | {r for r, _ in calls if r}):
        entries = directions[route]
        n_directions = len(entries) or 1
        if frequency and re.fullmatch(r'(L|IC|ICE)\d+', route):
            rate = 60 * (frequency if route.startswith('L') else (frequency + 1) // 2) / 200
        elif daily[route]:
            rate = median(daily[route]) / DAY_MINUTES / n_directions
        else:
            continue

        if entries:
            for entry in entries:
                for stop in entry['stations']:
                    name = platform_label(stations.get(stop['id'], stop['id']), stop.get('name'))
                    key = platform_keys.get(name, (dimension, name))
                    expected_rates[route, key] += rate
        else:
            observed = [key for r, key in calls if r == route]
            # If a scheduled route is absent, its rate gives a minimum expected call count.
            for key in observed or [(dimension, None)]:
                expected_rates[route, key] = rate

    minutes = (end - start) / MINUTE
    delivered = []
    for (route, key), rate in expected_rates.items():
        observed = calls[route, key]
        scheduled = rate * minutes
        delivered.append({
            'route': route, 'dimension': key[0],
            'platform': platform_label(*platforms.get(key, (None, None))) or key[1],
            'calls': observed, 'scheduled_calls': round(scheduled, 3),
            'calls_per_min': round(observed / minutes, 3), 'scheduled_per_min': round(rate, 3),
            'within_one_train': abs(observed - scheduled) <= 1 + 1e-9,
        })
    # Expose unscheduled observed calls too. Unknown schedules do not count as a mismatch.
    for (route, key), observed in calls.items():
        if (route, key) not in expected_rates:
            delivered.append({
                'route': route, 'dimension': key[0],
                'platform': platform_label(*platforms.get(key, (None, None))) or key[1],
                'calls': observed, 'calls_per_min': round(observed / minutes, 3),
                'scheduled_calls': None, 'scheduled_per_min': None, 'within_one_train': None,
            })
    delivered.sort(key=lambda row: (str(row['route']), str(row['platform'])))
    return delivered


def dump_binding(dumps):
    held = Counter()
    for _, dump in dumps:
        for queue in dump.get('queues', []):
            if queue['platform']:
                station = queue['platform'].rsplit(' P', 1)[0]
                held[station] += queue['held']
    return held.most_common(1)[0][0] if held else None


def analyse_step(step, rows, dumps, topology, telemetry, a):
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
        platforms, times, events, gap_limit = telemetry
        sample_times = [time for time in times if start <= time < stop]
        gap = max_gap(sample_times, start, end)
        if not sample_times or gap > gap_limit:
            quality.append(f'telemetry does not cover both windows (largest sample gap {gap / 1000:g} s)')
        if stop > start:
            counts, holds, turns = telemetry_elements(platforms, events, start, stop)
            calls = delivery([row for row in rows if start <= row['wall_ms'] < stop],
                             step, topology, platforms, counts, start, stop)
            known = [call for call in calls if call['within_one_train'] is not None]
            if not known:
                quality.append('no scheduled platform calls could be checked')
            unscheduled = sorted({call['route'] for call in calls
                                  if call['route'] and call['within_one_train'] is None})
            if unscheduled:
                quality.append('scheduled rates unavailable for ' + ', '.join(unscheduled))
            missed = [call for call in known if not call['within_one_train']]
            if missed:
                worst = max(missed, key=lambda call: abs(call['calls'] - call['scheduled_calls']))
                failures.append(f"{len(missed)} route/platform count(s) differed by more than one train. "
                                f"{worst['route']} at {worst['platform']}: {worst['calls']} delivered, "
                                f"{worst['scheduled_calls']:g} scheduled")
            for hold in holds:
                if hold['station']:
                    station_holds[hold['station']] += hold['total_s']

    if not quality and not failures:
        notes.insert(0, 'held, queue and lateness screens passed' if telemetry is None
                     else 'held, queue, lateness and delivery screens passed')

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
    results = [analyse_step(step, rows, dumps, topology, telemetry, a) for step in steps]
    return {
        'policy': 'whole collector run' if a.whole else 'CityWorld production headway sweep',
        'settings': {'warmup_min': a.warmup, 'window_min': a.window, 'slope_limit_per_min': a.slope,
                     'lateness_tolerance_s': a.lateness, 'min_dumps_per_window': a.min_dumps,
                     'max_dump_gap_s': a.max_gap},
        'steps': results, 'system': system_metric(results),
    }

