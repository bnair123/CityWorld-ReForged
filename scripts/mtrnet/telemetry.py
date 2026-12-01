"""Read CityWorld's MTR telemetry (logs/cityworld-mtr-telemetry*.jsonl, -Dcityworld.mtrTelemetry=<ticks>) into
per-element measurements. Every time is ± one sampling period (events are stamped at the first sample that shows them).

  platforms   occupation (arrive -> depart) and headway (arrive -> next arrive) per platform
  hops        running time per (route, from platform, to platform): depart -> next arrive of the same train
  turns       per turn-back rail: reverses a minute, gap between reverses, time from the last departure to the reverse
              and from the reverse to the next arrival (the pocket's share of a turnaround)
  holds       held seconds by the platform the train was heading for
  depots      depot_out / depot_in a minute per depot
"""
import collections
import glob
import json
import os
import statistics


def read(paths):
    """meta records, and events/samples in time order, from one or more telemetry files (rotated ones included)."""
    files = []
    for p in paths:
        files += sorted(glob.glob(os.path.join(p, 'cityworld-mtr-telemetry*.jsonl'))) if os.path.isdir(p) else [p]
    meta, events, samples = [], [], 0
    for f in files:
        with open(f, encoding='utf8') as fh:
            for line in fh:
                try:
                    r = json.loads(line)
                except ValueError:
                    continue  # a line cut short by a crash or a rotation
                t = r.get('t')
                if t == 'meta':
                    meta.append(r)
                elif t == 'sample':
                    samples += 1
                else:
                    events.append(r)
    events.sort(key=lambda e: (e.get('dim', ''), e['ms']))
    return meta, events, samples


def _stats(xs):
    xs = sorted(xs)
    if not xs:
        return None
    return {'n': len(xs), 'median': round(statistics.median(xs), 1), 'p90': round(xs[int(0.9 * (len(xs) - 1))], 1),
            'min': round(xs[0], 1), 'max': round(xs[-1], 1),
            'sd': round(statistics.pstdev(xs), 1)}


def measure(meta, events):
    names = {}
    for m in meta:
        for p in m.get('platforms', []):
            names[p['id']] = '%s P%s' % (p.get('station'), p.get('name'))
    span = (max(e['ms'] for e in events) - min(e['ms'] for e in events)) / 60000 if events else 0
    by_train = collections.defaultdict(list)
    for e in events:
        by_train[e['train']].append(e)

    occupation, headway, hops = collections.defaultdict(list), collections.defaultdict(list), collections.defaultdict(list)
    last_arrive = {}
    turn_after_depart, turn_before_arrive = collections.defaultdict(list), collections.defaultdict(list)
    reverse_times = collections.defaultdict(list)
    holds = collections.defaultdict(list)
    depots = collections.Counter()
    for e in events:
        if e['t'] == 'arrive':
            k = names.get(e['platform'], e['platform'])
            if k in last_arrive:
                headway[k].append((e['ms'] - last_arrive[k]) / 1000)
            last_arrive[k] = e['ms']
        elif e['t'] == 'reverse' and e.get('rail'):
            reverse_times[tuple(e['rail'])].append(e['ms'])
        elif e['t'] == 'hold_end':
            holds[names.get(e.get('next'), e.get('next'))].append(e['seconds'])
        elif e['t'] in ('depot_out', 'depot_in'):
            depots[(e['depot'], e['t'])] += 1
    for tr, es in by_train.items():
        arrived = departed = None
        for e in es:
            if e['t'] == 'arrive':
                if arrived is None or arrived['platform'] != e['platform']:
                    arrived = e
                if departed:
                    hops[(departed.get('route'), names.get(departed['platform'], departed['platform']),
                          names.get(e['platform'], e['platform']))].append((e['ms'] - departed['ms']) / 1000)
                    departed = None
            elif e['t'] == 'depart':
                if arrived and arrived['platform'] == e['platform']:
                    occupation[names.get(e['platform'], e['platform'])].append((e['ms'] - arrived['ms']) / 1000)
                arrived, departed = None, e
            elif e['t'] == 'reverse' and e.get('rail'):
                key = tuple(e['rail'])
                if departed:
                    turn_after_depart[key].append((e['ms'] - departed['ms']) / 1000)
                nxt = next((x for x in es if x['ms'] > e['ms'] and x['t'] == 'arrive'), None)
                if nxt:
                    turn_before_arrive[key].append((nxt['ms'] - e['ms']) / 1000)
    turns = []
    for key, ts in reverse_times.items():
        ts.sort()
        turns.append({'rail': list(key), 'reverses': len(ts), 'per_min': round(len(ts) / span, 2) if span else None,
                      'gap_s': _stats([(b - a) / 1000 for a, b in zip(ts, ts[1:])]),
                      'from_last_departure_s': _stats(turn_after_depart[key]),
                      'to_next_arrival_s': _stats(turn_before_arrive[key])})
    turns.sort(key=lambda t: -t['reverses'])
    return {
        'minutes': round(span, 1),
        'platforms': sorted(({'platform': k, 'occupation_s': _stats(v), 'headway_s': _stats(headway.get(k, [])),
                              'calls_per_min': round(len(v) / span, 2) if span else None}
                             for k, v in occupation.items()), key=lambda r: -r['occupation_s']['n']),
        'hops': sorted(({'route': r, 'frm': a, 'to': b, 'run_s': _stats(v)} for (r, a, b), v in hops.items()),
                       key=lambda r: -(r['run_s']['sd'] or 0)),
        'turns': turns,
        'holds': sorted(({'before': k, 'held_s': _stats(v), 'total_s': round(sum(v))} for k, v in holds.items()),
                        key=lambda r: -r['total_s']),
        'depots': [{'depot': d, 'event': t, 'per_min': round(n / span, 2) if span else None}
                   for (d, t), n in depots.most_common()],
    }
