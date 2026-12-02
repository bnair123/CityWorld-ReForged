"""Run with python -I -B test_timetable.py. Checks the clock-face export against the Java contract fixture.

testdata/timetable-contract.json is what export() writes for the synthetic plan below; MtrTimetableChecks.java parses
the same file in Gradle's check task, so the two sides agree on field names, units and id encoding.
"""
import copy
import json
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import timetable  # noqa: E402
from net import Network, hex_id  # noqa: E402

FIXTURE = HERE / 'testdata' / 'timetable-contract.json'
SEED = -8455314940522461491


def hexed(v):
    return format(v & (2 ** 64 - 1), '016X')


def call(station, platform, arrival, departure):
    return {'station': f'S{station}', 'station_id': str(station), 'platform': '1', 'platform_id': str(platform),
            'arrival_s': arrival, 'departure_s': departure}


def variant():
    local = {'service': 'L1', 'tier': 'L', 'headway_s': 200 / 3, 'departures_per_direction_per_cycle': 3,
             'depot': {'name': 'Depot One', 'id': '-4951076816344335679', 'siding_ids': ['12', '-5'],
                       'estimated_launch_offsets_s': [55.093865673861615, 121.76053234052829, 188.42719900719496]},
             'directions': [
                 {'route_id': '-8286689962219426103', 'calls': [
                     call(7289336409891889361, 5670245260782924120, None, 8),
                     call(-539147463363488490, 528025971203527019, 104.818, 114.818),
                     call(-7320451944393276760, -6776632113348968693, 388.582, None)]},
                 {'route_id': '5501158830937117826', 'calls': [
                     call(-7320451944393276760, -6776632113348968693, None, 52),
                     call(7289336409891889361, 5670245260782924121, 301.5, None)]}]}
    fast = {'service': 'IC1', 'tier': 'IC', 'headway_s': 100.0, 'departures_per_direction_per_cycle': 2,
            'depot': {'name': 'Depot Two', 'id': '3625895808042791125',
                      'estimated_launch_offsets_s': [78.02329091710051, 178.0232909171005]},
            'directions': [
                {'route_id': '-5512973178620121579', 'calls': [
                    call(7289336409891889361, 6728328553095725686, None, 48),
                    call(-539147463363488490, 1614000820622118763, 132.81, None)]},
                {'route_id': '8274875614536422350', 'calls': [
                    call(-539147463363488490, 1614000820622118764, None, 8),
                    call(7289336409891889361, 6728328553095725687, 99.9996, None)]}]}
    hubs = {'S-539147463363488490': [
        {'service': 'L1', 'route_id': '-8286689962219426103', 'call': 1, 'arrival_offset_s': (104.818 + 200 / 3) % 200,
         'departure_offset_s': (114.818 + 200 / 3) % 200},
        {'service': 'IC1', 'route_id': '-5512973178620121579', 'call': 1, 'arrival_offset_s': 132.81,
         'departure_offset_s': None}]}
    return {'name': 'contract', 'cycle_s': 200, 'services': [local, fast], 'hubs': hubs}


def snapshot(v):
    routes = {}
    for duty in v['services']:
        for d in duty['directions']:
            rid = int(d['route_id'])
            routes[rid] = {'id': hexed(rid), 'number': duty['service'], 'depots': [duty['depot']['name']],
                           'stations': [{'id': hexed(int(c['station_id'])), 'dwellTime': 10000} for c in d['calls']]}
    return routes


def export(v=None, routes=None, **kw):
    v = v or variant()
    return timetable.export(v, routes if routes is not None else snapshot(v), seed=SEED,
                            source={'planner': 'test'}, **kw)


def expect_error(fragment, v=None, routes=None, **kw):
    try:
        export(v, routes, **kw)
    except ValueError as error:
        assert fragment in str(error), (fragment, str(error))
        return
    raise AssertionError(f'accepted, expected error with {fragment!r}')


def test_contract_fixture():
    doc = export()
    text = timetable.dumps(doc)
    if '--write' in sys.argv:
        FIXTURE.parent.mkdir(exist_ok=True)
        FIXTURE.write_text(text, encoding='utf8', newline='\n')
    assert text == FIXTURE.read_text(encoding='utf8'), 'export differs from testdata/timetable-contract.json'
    assert list(doc) == ['schemaVersion', 'kind', 'name', 'world', 'cycleMs', 'anchorUtcMsOfDay', 'source',
                         'services', 'hubs', 'platformDwells']
    local, fast = doc['services'][1], doc['services'][0]
    assert (fast['serviceId'], local['serviceId']) == ('IC1', 'L1')
    assert local['depotPhaseMs'] == 55094 and fast['depotPhaseMs'] == 78023
    assert local['sidingIds'] == ['-5', '12'] and 'sidingIds' not in fast
    assert local['routeIds'] == ['-8286689962219426103', '5501158830937117826']
    assert local['calls'][2] == {'routeId': '-8286689962219426103', 'callIndex': 2,
                                 'platformId': '-6776632113348968693', 'stationId': '-7320451944393276760',
                                 'arrivalPhaseMs': 188582, 'departurePhaseMs': None}
    assert fast['calls'][3]['arrivalPhaseMs'] == 100000  # 99.9996 s rounds to the whole ms, then mod the 200 s cycle
    hub = doc['hubs'][0]
    assert hub['stationId'] == '-539147463363488490' and len(hub['events']) == 2
    l_event = [e for e in hub['events'] if e['serviceId'] == 'L1'][0]
    assert l_event['arrivalPhaseMs'] == 104818 + 66666 and l_event['departurePhaseMs'] == 114818 + 66666
    for s in doc['services']:
        for key in ('depotId', *s['routeIds']):
            value = s.get(key, key)
            assert isinstance(value, str) and str(int(value)) == value


def test_slots():
    doc = export()
    local = timetable.slots(doc, doc['services'][1])
    assert len(local) == 1296 and local[:3] == [55094, 121760, 188427]
    gaps = {b - a for a, b in zip(local, local[1:])} | {timetable.DAY_MS - local[-1] + local[0]}
    assert gaps == {66666, 66667}
    assert len(timetable.slots(doc, doc['services'][0])) == 864
    wrapped = export(anchor_ms=timetable.DAY_MS - 60_000)
    w = timetable.slots(wrapped, wrapped['services'][1])
    assert len(w) == 1296 and w[0] < 66_667 and w[-1] < timetable.DAY_MS


def test_ids():
    for v in (-(1 << 63), (1 << 63) - 1, -1, 1, SEED):
        assert timetable._id(v) == str(v) and timetable._id(str(v)) == str(v)
        assert hex_id(hexed(v)) == v
    for bad in (0, 1 << 63, -(1 << 63) - 1):
        try:
            timetable._id(bad)
        except ValueError:
            continue
        raise AssertionError(bad)


def test_rejections():
    v = variant()
    routes = snapshot(v)
    del routes[int(v['services'][0]['directions'][1]['route_id'])]
    expect_error('not in the snapshot', v, routes)
    v = variant()
    routes = snapshot(v)
    routes[int(v['services'][1]['directions'][0]['route_id'])]['number'] = 'IC2'
    expect_error('numbered', v, routes)
    v = variant()
    routes = snapshot(v)
    routes[int(v['services'][1]['directions'][0]['route_id'])]['depots'] = ['Elsewhere']
    expect_error('not run from', v, routes)
    v = variant()
    routes = snapshot(v)
    routes[int(v['services'][0]['directions'][0]['route_id'])]['stations'].reverse()
    expect_error('calls at', v, routes)
    v = variant()
    v['cycle_s'] = 7000
    expect_error('dividing the day', v, snapshot(v))
    v = variant()
    v['services'][0]['depot']['estimated_launch_offsets_s'][1] += 0.5
    expect_error('not phase + k*cycle/n', v, snapshot(v))
    v = variant()
    v['services'][0]['headway_s'] = 60
    expect_error('do not make headway', v, snapshot(v))
    v = variant()
    v['hubs']['S-539147463363488490'][0]['arrival_offset_s'] += 10
    expect_error('does not follow', v, snapshot(v))
    expect_error('anchor', anchor_ms=timetable.DAY_MS)


def test_depot_sidings():
    fake = type('Net', (), {})()
    fake.db = {'sidings': [
        {'id': 9, 'position1': {'x': 0, 'z': 0}, 'position2': {'x': 10, 'z': 0}},
        {'id': -3, 'position1': {'x': 0, 'z': 4}, 'position2': {'x': 10, 'z': 4}},
        {'id': 5, 'position1': {'x': 30, 'z': 0}, 'position2': {'x': 40, 'z': 0}}]}
    depot = {'position1': {'x': 12, 'z': 5}, 'position2': {'x': -2, 'z': -1}}
    assert Network.depot_siding_ids(fake, depot) == [-3, 9]


def test():
    test_contract_fixture()
    test_slots()
    test_ids()
    test_rejections()
    test_depot_sidings()
    assert copy.deepcopy(variant()) == variant()


if __name__ == '__main__':
    test()
    print('test_timetable: ok')
