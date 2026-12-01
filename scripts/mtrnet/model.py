"""The system model: running-time calibration, train rates, and load against capacity for every element.

Elements and their load:
  pocket    turns a minute on one turn-back rail (service reversals, terminus turnarounds, depot moves)
  platform  calls a minute at one platform
  section   trains a minute one way between two neighbouring stations
  merge     trains a minute onto one rail from two or more rails (the joining flows listed)
  depot     depot runs a minute (out and back) from one depot
Capacities come from capacities.json; each is labelled measured or estimate, and null until measured. The system
capacity factor is how far every service could be scaled before the first element with a known capacity is full.
"""
import collections
import json
from pathlib import Path
import re
import statistics

DWELL = 10  # s, CityWorld's dwell at every call
POCKET_SIGNAL = 0xF9801D


# --- running-time model ---------------------------------------------------------------------------------------------

def calibrate(net):
    """Fit hop seconds = a * (s on >=300 km/h track) + b * (s on slower track) + c to MTR's published hop times."""
    xs, ys = [], []
    for r in net.routes:
        durations = net.api_route[r['id']]['durations']
        ids = [x['platformId'] for x in r['routePlatformData']]
        for k, (a, b) in enumerate(zip(ids, ids[1:])):
            h = net.hop(a, b)
            if not h or h[2] or k >= len(durations):
                continue
            f, s, _ = net.g.profile(h[1])
            xs.append((f, s, 1.0))
            ys.append(durations[k] / 1000)
    coef = _lsq(xs, ys)
    res = [y - sum(c * x for c, x in zip(coef, row)) for row, y in zip(xs, ys)]
    return {'coef': coef, 'hops': len(ys), 'median_abs_error_s': statistics.median(abs(r) for r in res),
            'median_rel_error': statistics.median(abs(r) / y for r, y in zip(res, ys))}


def _lsq(rows, ys):
    n = len(rows[0])
    m = [[sum(r[i] * r[j] for r in rows) for j in range(n)] for i in range(n)]
    v = [sum(r[i] * y for r, y in zip(rows, ys)) for i in range(n)]
    for i in range(n):
        for j in range(i + 1, n):
            q = m[j][i] / m[i][i]
            for k in range(n):
                m[j][k] -= q * m[i][k]
            v[j] -= q * v[i]
    x = [0.0] * n
    for i in reversed(range(n)):
        x[i] = (v[i] - sum(m[i][k] * x[k] for k in range(i + 1, n))) / m[i][i]
    return x


def estimate(net, coef, path):
    f, s, _ = net.g.profile(path)
    return coef[0] * f + coef[1] * s + coef[2]


# --- train rates ----------------------------------------------------------------------------------------------------

def planned_rates(headways):
    """departures a minute per service from planned headways, e.g. {'L': 67, 'IC': 100, 'ICE': 100}"""
    from net import kind_of
    return lambda number: 60 / headways[kind_of(number)]


def parse_dump(text):
    """CityWorld's train dump (logs/cityworld-mtr-trains.txt): time, totals, queues, per-service trains and lateness."""
    out = {'routes': {}, 'queues': [], 'held_trains': []}
    m = re.search(r'trains at (\d\d:\d\d:\d\d)', text)
    out['time'] = m.group(1) if m else None
    m = re.search(r'(\d+) trains, (\d+) on a route: (\d+) moving, (\d+) at a platform, (\d+) held between stops \((\d+) for over a minute\)', text)
    if m:
        out.update(zip(('trains', 'on_route', 'moving', 'at_platform', 'held', 'held_over_minute'), map(int, m.groups())))
    section = None
    for line in text.splitlines():
        if line.startswith('Queues'):
            section = 'queues'
        elif line.startswith('Held trains'):
            section = 'held'
        elif line.startswith('Lateness by route'):
            section = 'late'
        elif section == 'late':
            m = re.match(r'\s+(\S+)\s+(\d+)\s+(-?\d+)\s+(-?\d+)\s*$', line)
            if m:
                out['routes'][m.group(1)] = {'trains': int(m.group(2)), 'median_late_s': int(m.group(3)), 'max_late_s': int(m.group(4))}
        elif section == 'queues':
            m = re.match(r'\s+(.*?)\s+(\d+) held \{(.*)\}, longest (\d+) s', line)
            if m:
                out['queues'].append({'platform': m.group(1).strip(), 'held': int(m.group(2)), 'by': m.group(3), 'longest_s': int(m.group(4))})
        elif section == 'held':
            m = re.match(r'\s+(\S+)\s.*?held\s+(\d+) s at (-?\d+) (-?\d+) (-?\d+), (\d+) m before (.*?), ([+-]\d+) s late, depot (.+)$', line)
            if m:
                out['held_trains'].append({'service': m.group(1), 'held_s': int(m.group(2)), 'x': int(m.group(3)), 'z': int(m.group(5)),
                                    'before': m.group(7), 'late_s': int(m.group(8)), 'depot': m.group(9).strip()})
    return out


def round_trip(net, number):
    """Scheduled seconds for one train round trip on a service: published hop times plus a dwell at every call."""
    total = 0.0
    for rid, a in net.api_route.items():
        if net.number[rid] == number:
            n = len(a['stations'])
            total += sum(a['durations'][:n - 1]) / 1000 + DWELL * (n - 1)
    return total


def running_rates(net, dump):
    """departures a minute per service from the trains a dump finds on each route (Little's law: trains on route over
    the time one spends on it, the round trip plus its median lateness). Services absent from the dump get 0."""
    rates = {}
    for num, r in dump['routes'].items():
        rt = round_trip(net, num)
        if rt > 0 and r['trains'] > 0:
            rates[num] = 60 * r['trains'] / (rt + max(0, r['median_late_s']))
    return lambda number: rates.get(number, 0.0)


# --- loads and capacity ---------------------------------------------------------------------------------------------

def account(net, moves):
    """Load on every element from a list of movements."""
    pockets = {}
    sections = collections.defaultdict(collections.Counter)
    platforms = collections.defaultdict(collections.Counter)
    depots = collections.Counter()
    into = collections.defaultdict(lambda: collections.defaultdict(float))  # edge -> previous edge -> rate
    plat_of_edge = {i: pid for pid, es in net.plat_edges.items() for i in es}
    terminal_platforms = set()
    for m in moves:
        for edge, (station, key, speed, on_platform) in zip(net.g.reversals(m.path), net.turns(m.path)):
            rail = net.g.E[edge].rail
            dedicated = POCKET_SIGNAL in rail.get('signalColors', ()) and not (on_platform or rail['isSiding'])
            if edge in plat_of_edge:
                terminal_platforms.add(plat_of_edge[edge])
            p = pockets.setdefault(key, {'station': station, 'speed': speed, 'platform': on_platform,
                                         'siding': rail['isSiding'], 'dedicated': dedicated,
                                         'by': collections.Counter()})
            p['by']['%s %s' % (m.kind, m.number)] += m.rate
        depot_out = m.kind == 'depot' and net.g.E[m.path[0]].rail['isSiding']
        if depot_out:
            depots[m.depot] += m.rate
        if m.kind in ('service', 'depot'):
            v = net.via(m.path)
            for a, b in zip(v, v[1:]):
                sections[(a, b)][m.number] += m.rate
        if m.kind in ('service', 'terminus') or depot_out:
            pid = plat_of_edge.get(m.path[-1])
            if pid:
                platforms[pid][m.number] += m.rate
        for a, b in zip([None] + m.path, m.path):
            into[b][a] += m.rate
    merges = collections.defaultdict(lambda: {'flows': collections.Counter()})
    for j, prev in into.items():
        branches = {a: r for a, r in prev.items() if a is not None and r > 0}
        if len(branches) >= 2:
            node = net.g.E[j].u
            m = merges[node]
            m['at'] = net.where(j)
            m['speed'] = net.g.E[j].speed
            for a, r in branches.items():
                m['flows'][a] += r
    out = {
        'pockets': [dict(key=list(k), station=v['station'], speed=v['speed'], on_platform=v['platform'],
                         siding=v['siding'], dedicated=v['dedicated'],
                         load=round(sum(v['by'].values()), 3), by={a: round(b, 3) for a, b in v['by'].items()})
                    for k, v in pockets.items()],
        'sections': [dict(frm=a, to=b, load=round(sum(c.values()), 3), by={k: round(v, 3) for k, v in c.items()})
                     for (a, b), c in sections.items()],
        'platforms': [dict(station=net.platform_name(pid)[0], platform=net.platform_name(pid)[1], platform_id=pid,
                           reverses_on_platform=pid in terminal_platforms, load=round(sum(c.values()), 3),
                           by={k: round(v, 3) for k, v in c.items()}) for pid, c in platforms.items()],
        'merges': [dict(at=m['at'], node=list(node), speed=m['speed'], load=round(sum(m['flows'].values()), 3),
                        joining=round(sum(m['flows'].values()) - max(m['flows'].values()), 3),
                        branches=len(m['flows'])) for node, m in merges.items()],
        'depots': [dict(depot=d, load=round(r, 3)) for d, r in depots.items()],
    }
    for k in out:
        out[k].sort(key=lambda e: -e['load'])
    return out


def _capacity_record(caps, kind, element):
    c = caps.get(kind, {})
    if kind == 'pocket':
        if element.get('on_platform') and 'terminal' in c:
            return c['terminal']
        if element.get('siding') and 'siding' in c:
            return c['siding']
        return c.get(str(_pocket_capacity_speed(caps, element)), c.get('default', {}))
    if kind == 'platform' and element.get('reverses_on_platform') and 'terminal' in c:
        return c['terminal']
    return c


def capacity_of(caps, kind, element):
    return _capacity_record(caps, kind, element).get('value')


def _pocket_capacity_speed(caps, element):
    if element.get('dedicated') and 'pocket_speed' in caps:
        return caps['pocket_speed']
    return element.get('speed')


def utilisation(caps, loads):
    """Each element's load over its capacity where the capacity is known; the binding element; the system factor."""
    ranked = []
    known = set()
    for kind, unit in (('pockets', 'pocket'), ('sections', 'section'), ('platforms', 'platform'), ('merges', 'merge'),
                       ('depots', 'depot')):
        for e in loads[kind]:
            record = _capacity_record(caps, unit, e)
            cap = record.get('value')
            if cap:
                known.add(unit)
                e['capacity'] = cap
                ratio = e['load'] / cap
                e['capacity_status'] = record.get('status')
                e['utilisation'] = round(ratio, 3)
                if unit == 'pocket':
                    e['capacity_speed'] = _pocket_capacity_speed(caps, e)
                identity = ('key', 'station', 'speed', 'capacity_speed', 'frm', 'to', 'at', 'platform', 'platform_id', 'depot')
                ranked.append((ratio, {'kind': unit, **{k: e[k] for k in identity if k in e},
                                       'load': e['load'], 'capacity': cap, 'capacity_status': e['capacity_status'],
                                       'utilisation': e['utilisation']}))
    ranked.sort(key=lambda row: -row[0])
    worst = ranked[0][0] if ranked else 0
    return {'capacities_known_for': sorted(known),
            'system_factor': round(1 / worst, 3) if worst > 0 else None,
            'binding': ranked[0][1] if ranked else None,
            'top_utilisation': [e for _, e in ranked[:10]]}


def capacity_summary(util, local_headway_s):
    """Summarise the proportional-scaling limit at the planned service mix."""
    binding = util['binding']
    return {'binding': binding, 'system_factor': util['system_factor'], 'top_utilisation': util['top_utilisation'],
            'implied_local_headway_s': round(local_headway_s * binding['load'] / binding['capacity'], 1)
            if util['system_factor'] else None}


def load_caps(path):
    path = Path(path)
    with path.open(encoding='utf8') as f:
        caps = json.load(f)
    if 'capacity_profile' in caps:
        profile = caps['capacity_profile']
        with (path.parent / profile['base']).open(encoding='utf8') as f:
            caps = json.load(f)
        caps['pocket_speed'] = profile['pocket_speed']
    return caps
