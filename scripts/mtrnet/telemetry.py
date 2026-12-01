"""Read CityWorld's MTR telemetry (logs/cityworld-mtr-telemetry*.jsonl, -Dcityworld.mtrTelemetry=<ticks>) into
per-element measurements. Every time is ± one sampling period (events are stamped at the first sample that shows them).

  platforms   occupation (arrive -> depart), headway and dwell-only call-rate ceilings per platform
  hops        running time per (route, from platform, to platform): depart -> next arrive of the same train
  turns       per turn-back rail: reverses a minute, gap between reverses, time from the last departure to the reverse
              and from the reverse to the next arrival (the pocket's share of a turnaround).
              An approach hold ending within 30 s of the waiter's own reversal, uninterrupted by a
              call or depot transition, is matched to other reversals taking place during that hold.
  holds       held seconds by the platform the train was heading for
  depots      depot_out / depot_in a minute per depot
"""
import bisect
import collections
import glob
import json
import os
import statistics


def _records(paths):
    """Stream records without keeping the per-train sample snapshots."""
    files = []
    for p in paths:
        files += sorted(glob.glob(os.path.join(p, 'cityworld-mtr-telemetry*.jsonl'))) if os.path.isdir(p) else [p]
    for f in dict.fromkeys(files):
        with open(f, encoding='utf8') as fh:
            for line in fh:
                if line.startswith('{"t":"sample","ms":'):
                    # The writer puts these fields first. Only the header is used in this report.
                    header, delimiter, _ = line.partition(',"trains":')
                    if delimiter:
                        if not line.rstrip().endswith(']}'):
                            continue
                        line = header + '}'
                try:
                    yield json.loads(line)
                except ValueError:
                    continue  # a line cut short by a crash or a rotation


def read(paths, window=None):
    """Read metadata and events within a half-open wall-clock window in milliseconds."""
    meta, events, samples = [], [], 0
    for r in _records(paths):
        t = r.get('t')
        if t == 'meta':
            meta.append(r)
        elif window is None or window[0] <= r['wall'] < window[1]:
            if t == 'sample':
                samples += 1
            else:
                events.append(r)
    events.sort(key=lambda e: (e.get('dim', ''), e['ms']))
    return meta, events, samples


def measure_steps(paths, steps, warmup=0, minutes=None):
    """Measure all ledger steps in one pass, optionally selecting a post-warmup interval."""
    if warmup < 0 or (minutes is not None and minutes <= 0) or not steps:
        raise ValueError('expected ledger steps, non-negative warmup and positive measurement minutes')
    windows = []
    for step in steps:
        start = step['start_wall_ms'] + round(warmup * 60000)
        end = step['end_wall_ms']
        if minutes is not None:
            end = min(end, start + round(minutes * 60000))
        if end <= start or (windows and start < windows[-1][1]):
            raise ValueError('measurement windows must be nonempty, ordered and disjoint')
        windows.append((start, end))
    starts = [w[0] for w in windows]
    metadata, events, samples = [], [[] for _ in windows], [0] * len(windows)
    sample_spans = [{} for _ in windows]
    for record in _records(paths):
        if record['t'] == 'meta':
            metadata.append(record)
            continue
        i = bisect.bisect_right(starts, record['wall']) - 1
        if i < 0 or record['wall'] >= windows[i][1]:
            continue
        if record['t'] == 'sample':
            samples[i] += 1
            dim = record.get('dim', '')
            wall = record['wall']
            spans = sample_spans[i]
            first, last = spans.get(dim, (wall, wall))
            spans[dim] = min(first, wall), max(last, wall)
        else:
            events[i].append(record)
    reports = []
    for step, window, records, count, spans in zip(steps, windows, events, samples, sample_spans):
        records.sort(key=lambda e: (e.get('dim', ''), e['ms']))
        reports.append({**step, 'window_start_wall_ms': window[0], 'window_end_wall_ms': window[1],
                        'samples': count, 'sample_wall_spans': spans, 'events': len(records),
                        **measure(metadata, records, window)})
    return reports


def _stats(xs):
    xs = sorted(xs)
    if not xs:
        return None
    return {'n': len(xs), 'median': round(statistics.median(xs), 1), 'p90': round(xs[int(0.9 * (len(xs) - 1))], 1),
            'min': round(xs[0], 1), 'max': round(xs[-1], 1),
            'sd': round(statistics.pstdev(xs), 1)}


def _rail(ends):
    a, b = tuple(ends[:3]), tuple(ends[3:])
    return min(a, b) + max(a, b)


def _platform(key, durations, names, headway, span):
    occupation = _stats(durations)
    return {'dimension': key[0], 'platform_id': key[1], 'platform': names.get(key, key[1]),
            'occupation_s': occupation, 'headway_s': _stats(headway.get(key, [])),
            'calls_per_min': round(len(durations) / span, 2) if span else None,
            **{f'{label}_dwell_ceiling_calls_per_min': round(60 / occupation[label], 2) if occupation[label] else None
               for label in ('median', 'p90')}}


def measure(meta, events, window=None):
    names = {}
    for m in meta:
        for p in m.get('platforms', []):
            names[(p.get('dim', ''), p['id'])] = '%s P%s' % (p.get('station'), p.get('name'))
    span = ((window[1] - window[0]) / 60000 if window else
            (max(e['ms'] for e in events) - min(e['ms'] for e in events)) / 60000 if events else 0)
    by_train = collections.defaultdict(list)
    for e in events:
        by_train[(e.get('dim', ''), e.get('depot'), e['train'])].append(e)

    occupation, headway, hops = collections.defaultdict(list), collections.defaultdict(list), collections.defaultdict(list)
    last_arrive = {}
    turn_after_depart, turn_before_arrive = collections.defaultdict(list), collections.defaultdict(list)
    reverse_times = collections.defaultdict(list)
    approach_holds = collections.defaultdict(list)
    holds = collections.defaultdict(list)
    depots = collections.Counter()
    for e in events:
        dim = e.get('dim', '')
        if e['t'] == 'arrive':
            k = (dim, e['platform'])
            if k in last_arrive:
                headway[k].append((e['ms'] - last_arrive[k]) / 1000)
            last_arrive[k] = e['ms']
        elif e['t'] == 'reverse' and e.get('rail'):
            reverse_times[(dim, _rail(e['rail']))].append((e['ms'], e['train']))
        elif e['t'] == 'hold_end':
            holds[(dim, e.get('next'))].append(e['seconds'])
        elif e['t'] in ('depot_out', 'depot_in'):
            depots[(dim, e['depot'], e['t'])] += 1
    for (dim, _, train), es in by_train.items():
        arrived = departed = hold = None
        pending_turns = []
        for e in es:
            if e['t'] == 'arrive':
                hold = None
                if arrived is None or arrived['platform'] != e['platform']:
                    arrived = e
                for key, ms in pending_turns:
                    turn_before_arrive[key].append((e['ms'] - ms) / 1000)
                pending_turns.clear()
                if departed:
                    hops[(departed.get('route'), (dim, departed['platform']),
                          (dim, e['platform']))].append((e['ms'] - departed['ms']) / 1000)
                    departed = None
            elif e['t'] == 'depart':
                if arrived and arrived['platform'] == e['platform']:
                    occupation[(dim, e['platform'])].append((e['ms'] - arrived['ms']) / 1000)
                arrived, departed, hold = None, e, None
            elif e['t'] == 'hold_end':
                hold = e if e['seconds'] >= 2 else None
            elif e['t'] == 'reverse' and e.get('rail'):
                key = (dim, _rail(e['rail']))
                if departed:
                    turn_after_depart[key].append((e['ms'] - departed['ms']) / 1000)
                pending_turns.append((key, e['ms']))
                if hold and e['ms'] - hold['ms'] <= 30000:
                    start = hold['ms'] - round(1000 * hold['seconds'])
                    if window:
                        start = max(start, window[0] - hold['wall'] + hold['ms'])
                    approach_holds[key].append((start, hold['ms'], train))
                hold = None
            elif e['t'] in ('depot_out', 'depot_in'):
                arrived = departed = hold = None
                pending_turns.clear()
    turns = []
    for key, reverses in reverse_times.items():
        dim, rail = key
        reverses.sort()
        ts = [ms for ms, _ in reverses]
        # A stopped train goes on to reverse here while another train reversed here during its wait.
        # This locates recurring contention, but only an isolated fixture can exclude spillback.
        blocked = set()
        waiting = []
        for start, end, train in approach_holds[key]:
            left, right = bisect.bisect_left(ts, start), bisect.bisect_right(ts, end)
            others = {i for i in range(left, right) if reverses[i][1] != train}
            if others:
                waiting.append((end - start) / 1000)
                blocked.update(others)
        turns.append({'dimension': dim, 'rail': list(rail), 'reverses': len(ts),
                      'per_min': round(len(ts) / span, 2) if span else None,
                      'reverses_with_waiter': len(blocked), 'approach_queue_s': _stats(waiting),
                      'gap_s': _stats([(b - a) / 1000 for a, b in zip(ts, ts[1:])]),
                      'from_last_departure_s': _stats(turn_after_depart[key]),
                      'to_next_arrival_s': _stats(turn_before_arrive[key])})
    turns.sort(key=lambda t: -t['reverses'])
    return {
        'minutes': round(span, 1),
        'platforms': sorted((_platform(k, v, names, headway, span) for k, v in occupation.items()),
                            key=lambda r: -r['occupation_s']['n']),
        'hops': sorted(({'route': r, 'frm': names.get(a, a[1]), 'to': names.get(b, b[1]), 'run_s': _stats(v),
                         'dimension': a[0], 'from_platform_id': a[1], 'to_platform_id': b[1],
                         'per_min': round(len(v) / span, 2) if span else None} for (r, a, b), v in hops.items()),
                       key=lambda r: -(r['run_s']['sd'] or 0)),
        'turns': turns,
        'holds': sorted(({'dimension': k[0], 'before': names.get(k, k[1]), 'held_s': _stats(v),
                          'total_s': round(sum(v))} for k, v in holds.items()),
                        key=lambda r: -r['total_s']),
        'depots': [{'dimension': dim, 'depot': d, 'event': t, 'n': n, 'per_min': round(n / span, 2) if span else None}
                   for (dim, d, t), n in depots.most_common()],
    }
