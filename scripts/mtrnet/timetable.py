"""Export one plan.py variant as the clock-face timetable CityWorld reads (MtrTimetablePlan.java, schema 1).

The plan's ids come from the save (decimal, signed 64-bit). The exporter checks them against a saved MTR web-map
stations-and-routes snapshot (the collector's routes/*.json.gz), whose ids are 16-digit hexadecimal: every route must
exist, carry the service's number, list the plan's depot, and call at the plan's stations in the plan's order. The
snapshot has no siding ids; a plan made from a save with sidings carries them, otherwise CityWorld checks the live
sidings itself.

Contract (all ids are decimal strings; times are integer ms):

    {"schemaVersion": 1, "kind": "cityworld-mtr-timetable", "name": str,
     "world": {"seed": str, "dimension": str, "mtrVersion": str},
     "cycleMs": int (divides 86400000), "anchorUtcMsOfDay": int in [0, 86400000),
     "source": {...provenance...},
     "services": [{"serviceId": str, "kind": str, "depotId": id, "depotName": str,
                   "routeIds": [id, ...] (MTR's order), "sidingIds": [id, ...] (ascending; optional),
                   "departuresPerCycle": n, "depotPhaseMs": int in [0, cycleMs),
                   "calls": [{"routeId": id, "callIndex": int, "platformId": id, "stationId": id,
                              "arrivalPhaseMs": int|null, "departurePhaseMs": int|null}, ...]}, ...],
     "hubs": [{"stationId": id, "name": str,
               "events": [{"serviceId", "routeId", "callIndex", "arrivalPhaseMs", "departurePhaseMs"}, ...]}, ...],
     "platformDwells": []}

Siding departures: floorMod(anchor + depotPhaseMs + j*cycleMs + floor(k*cycleMs/n), 86400000) for every cycle j of
the day and k in [0, n). Call and hub phases are cycle phases (mod cycleMs, before the anchor) of the k=0 train.
"""
import gzip
import hashlib
import json
import os

from net import hex_id

SCHEMA_VERSION = 1
KIND = 'cityworld-mtr-timetable'
DAY_MS = 86_400_000
PHASE_TOLERANCE_MS = 2


def load_snapshot(path):
    """Routes of a stations-and-routes snapshot (.json or .json.gz), by signed decimal id."""
    opener = gzip.open if path.endswith('.gz') else open
    with opener(path, 'rt', encoding='utf8') as f:
        data = json.load(f)
    data = data.get('data', data)
    routes = {}
    for r in data['routes']:
        rid = hex_id(r['id'])
        if rid in routes:
            raise ValueError(f'snapshot lists route {r["id"]} twice')
        routes[rid] = r
    return routes


def _ms(seconds):
    return int(round(seconds * 1000))


def _circular(a, b, cycle):
    d = (a - b) % cycle
    return min(d, cycle - d)


def _id(value):
    """A save id (int or decimal string) as the contract's decimal string, round-tripped through a 64-bit int."""
    v = int(value)
    if not -(1 << 63) <= v < (1 << 63) or v == 0:
        raise ValueError(f'id {value!r} is not a nonzero signed 64-bit integer')
    return str(v)


def export(variant, routes, *, seed, dimension='minecraft:overworld', mtr_version='4.1.0-beta.2', anchor_ms=0,
           source=None):
    """The timetable document for one plan.json variant, checked against the snapshot's routes."""
    cycle_s = variant['cycle_s']
    if not isinstance(cycle_s, int) or cycle_s <= 0 or DAY_MS % (cycle_s * 1000):
        raise ValueError(f'cycle_s {cycle_s!r} must be a whole number of seconds dividing the day')
    cycle = cycle_s * 1000
    if not isinstance(anchor_ms, int) or not 0 <= anchor_ms < DAY_MS:
        raise ValueError('anchor must be an integer in [0, 86400000)')
    services = []
    calls_by = {}
    for duty in sorted(variant['services'], key=lambda d: d['service']):
        num = duty['service']
        n = duty['departures_per_direction_per_cycle']
        if not isinstance(n, int) or not 1 <= n <= cycle or abs(n * duty['headway_s'] * 1000 - cycle) > 1e-3:
            raise ValueError(f'{num}: {n} departures a cycle do not make headway {duty["headway_s"]} s')
        depot = duty['depot']
        offsets = depot['estimated_launch_offsets_s']
        if len(offsets) != n:
            raise ValueError(f'{num}: {len(offsets)} launch offsets for {n} departures a cycle')
        phase = _ms(offsets[0]) % cycle
        for k, offset in enumerate(offsets):
            expected = (phase + k * cycle // n) % cycle
            if _circular(_ms(offset) % cycle, expected, cycle) > PHASE_TOLERANCE_MS:
                raise ValueError(f'{num}: launch offset {offset} s is not phase + k*cycle/n')
        route_ids, calls = [], []
        for direction in duty['directions']:
            rid = int(direction['route_id'])
            route = routes.get(rid)
            if route is None:
                raise ValueError(f'{num}: route {rid} is not in the snapshot')
            if route.get('number') != num:
                raise ValueError(f'{num}: snapshot route {rid} is numbered {route.get("number")!r}')
            if depot['name'] not in route.get('depots', []):
                raise ValueError(f'{num}: snapshot route {rid} is not run from {depot["name"]!r}')
            snapshot_stations = [hex_id(s['id']) for s in route['stations']]
            plan_stations = [int(c['station_id']) for c in direction['calls']]
            if snapshot_stations != plan_stations:
                raise ValueError(f'{num}: route {rid} calls at {snapshot_stations} in the snapshot, '
                                 f'{plan_stations} in the plan')
            route_ids.append(_id(rid))
            for i, c in enumerate(direction['calls']):
                call = {'routeId': _id(rid), 'callIndex': i, 'platformId': _id(c['platform_id']),
                        'stationId': _id(c['station_id']),
                        'arrivalPhaseMs': None if c['arrival_s'] is None else _ms(c['arrival_s']) % cycle,
                        'departurePhaseMs': None if c['departure_s'] is None else _ms(c['departure_s']) % cycle}
                calls.append(call)
                calls_by[(num, rid, i)] = (call, n)
        if len(set(route_ids)) != len(route_ids):
            raise ValueError(f'{num}: a route repeats')
        service = {'serviceId': num, 'kind': duty['tier'], 'depotId': _id(depot['id']), 'depotName': depot['name'],
                   'routeIds': route_ids}
        sidings = depot.get('siding_ids')
        if sidings:
            service['sidingIds'] = [_id(s) for s in sorted(int(s) for s in sidings)]
        service.update({'departuresPerCycle': n, 'depotPhaseMs': phase, 'calls': calls})
        services.append(service)

    hubs = {}
    for name, events in sorted(variant.get('hubs', {}).items()):
        for e in events:
            key = (e['service'], int(e['route_id']), e['call'])
            if key not in calls_by:
                raise ValueError(f'hub {name}: {key} is not a planned call')
            call, n = calls_by[key]
            ordinal = None
            for k in range(n):
                ok = True
                for field, base in (('arrival_offset_s', call['arrivalPhaseMs']),
                                    ('departure_offset_s', call['departurePhaseMs'])):
                    if (e[field] is None) != (base is None):
                        ok = False
                    elif base is not None and _circular(_ms(e[field]) % cycle, (base + k * cycle // n) % cycle,
                                                        cycle) > PHASE_TOLERANCE_MS:
                        ok = False
                if ok:
                    ordinal = k
                    break
            if ordinal is None:
                raise ValueError(f'hub {name}: {key} phase does not follow from its call')
            hub = hubs.setdefault(call['stationId'], {'stationId': call['stationId'], 'name': name, 'events': {}})
            shift = ordinal * cycle // n
            hub['events'][(e['service'], call['routeId'], call['callIndex'], ordinal)] = {
                'serviceId': e['service'], 'routeId': call['routeId'], 'callIndex': call['callIndex'],
                'arrivalPhaseMs': None if call['arrivalPhaseMs'] is None else (call['arrivalPhaseMs'] + shift) % cycle,
                'departurePhaseMs': None if call['departurePhaseMs'] is None
                else (call['departurePhaseMs'] + shift) % cycle}
    hub_list = []
    for station in sorted(hubs, key=int):
        hub = hubs[station]
        hub_list.append({'stationId': hub['stationId'], 'name': hub['name'],
                         'events': [hub['events'][k] for k in sorted(hub['events'])]})

    doc = {'schemaVersion': SCHEMA_VERSION, 'kind': KIND, 'name': variant['name'],
           'world': {'seed': _seed(seed), 'dimension': dimension, 'mtrVersion': mtr_version},
           'cycleMs': cycle, 'anchorUtcMsOfDay': anchor_ms}
    if source:
        doc['source'] = source
    doc.update({'services': services, 'hubs': hub_list, 'platformDwells': []})
    return doc


def _seed(seed):
    v = int(seed)
    if not -(1 << 63) <= v < (1 << 63):
        raise ValueError('seed is outside the signed 64-bit range')
    return str(v)


def slots(doc, service):
    """The day's sorted siding departures for one exported service, as CityWorld expands them."""
    cycle, n = doc['cycleMs'], service['departuresPerCycle']
    out = sorted((doc['anchorUtcMsOfDay'] + service['depotPhaseMs'] + j * cycle + k * cycle // n) % DAY_MS
                 for j in range(DAY_MS // cycle) for k in range(n))
    if len(set(out)) != len(out):
        raise ValueError(f'{service["serviceId"]}: a departure repeats')
    return out


def digest(path):
    with open(path, 'rb') as f:
        return hashlib.sha256(f.read()).hexdigest()


def dumps(doc):
    return json.dumps(doc, indent=1, ensure_ascii=False) + '\n'


def run(args):
    with open(args.plan, encoding='utf8') as f:
        plans = json.load(f)['plans']
    variants = [p for p in plans if p['name'] == args.variant]
    if len(variants) != 1:
        raise ValueError(f'plan file has {len(variants)} variants named {args.variant!r}')
    routes = load_snapshot(args.routes)
    source = {'planner': 'scripts/mtrnet plan.py', 'plan': os.path.basename(args.plan),
              'planSha256': digest(args.plan), 'variant': args.variant,
              'routesSnapshot': os.path.basename(args.routes), 'routesSha256': digest(args.routes)}
    doc = export(variants[0], routes, seed=args.seed, dimension=args.dimension, mtr_version=args.mtr_version,
                 anchor_ms=args.anchor_ms, source=source)
    text = dumps(doc)
    if json.loads(text) != doc:
        raise ValueError('exported JSON does not round-trip')
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    temporary = args.out + '.tmp'
    with open(temporary, 'w', encoding='utf8', newline='\n') as f:
        f.write(text)
    os.replace(temporary, args.out)
    total = sum(len(slots(doc, s)) for s in doc['services'])
    print(f'wrote {args.out}: {len(doc["services"])} services, {total} departures a day, '
          f'cycle {doc["cycleMs"]} ms, sha256 {digest(args.out)}')
    return doc
