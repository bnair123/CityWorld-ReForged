"""CityWorld's railway services on MTR's rails: stations, traced hops, and every train movement.

Stations are matched to platforms by position (a platform belongs to the station whose area contains it), never by
name: MTR can hold two stations with one name (BypassCity has two "Shorewick"). A station used by a service whose name
repeats gets " @x,z" added.

Movements are what a depot's trains actually run, per train: each depot runs its route list once and returns
(CityWorld sends ``repeatInfinitely: false``), so a train makes a run out of the depot to the first stop, every hop of
every route, a turnaround from each route's last stop to the next route's first stop, and a run back to the depot.
"""
import collections

from rails import RailGraph, rail_key


def hex_id(h):
    v = int(h, 16)
    return v - (1 << 64) if v >= (1 << 63) else v


def kind_of(number):
    return 'ICE' if number.startswith('ICE') else 'IC' if number.startswith('IC') else 'L'


Movement = collections.namedtuple('Movement', 'kind number depot rate path frm to')  # rate: trains/min; frm/to stations


class Network:
    def __init__(self, db, api, graph=None):
        self.db = db
        self.g = graph or RailGraph(db)
        self.api = api
        api_routes = {r['name']: r for r in api['data']['routes']}
        self.plat = {p['id']: p for p in db['platforms']}
        self.station_by_id = {s['id']: s for s in db['stations']}
        self.routes = [r for r in db['routes'] if not r['hidden'] and api_routes.get(r['name'], {}).get('number')]
        self.number = {r['id']: api_routes[r['name']]['number'] for r in self.routes}
        self.api_route = {r['id']: api_routes[r['name']] for r in self.routes}
        # platform -> station, by position
        self.plat_station = {}
        for p in db['platforms']:
            s = self._containing(p)
            if s:
                self.plat_station[p['id']] = s['id']
        used = {self.plat_station.get(x['platformId']) for r in self.routes for x in r['routePlatformData']} - {None}
        count = collections.Counter(self.station_by_id[i]['name'] for i in used)
        self.name = {}
        for i in used:
            s = self.station_by_id[i]
            self.name[i] = s['name'] if count[s['name']] == 1 else '%s @%d,%d' % (s['name'], *self.centre(s))
        self.by_name = {v: k for k, v in self.name.items()}
        # platform rails
        by_ends = collections.defaultdict(list)
        for i, e in enumerate(self.g.E):
            if e.rail['isPlatform']:
                by_ends[frozenset([e.u, e.v])].append(i)
        self.plat_edges = {}
        for pid, p in self.plat.items():
            a, b = p['position1'], p['position2']
            self.plat_edges[pid] = by_ends.get(frozenset([(a['x'], a['y'], a['z']), (b['x'], b['y'], b['z'])]), [])
        self.station_edges = collections.defaultdict(list)
        for pid, sid in self.plat_station.items():
            if sid in self.name:
                self.station_edges[self.name[sid]] += self.plat_edges[pid]
        self._through = {}

    # --- stations
    @staticmethod
    def centre(s):
        a, b = s['position1'], s['position2']
        return ((a['x'] + b['x']) // 2, (a['z'] + b['z']) // 2)

    def _containing(self, p):
        x = (p['position1']['x'] + p['position2']['x']) / 2
        z = (p['position1']['z'] + p['position2']['z']) / 2
        for s in self.db['stations']:
            a, b = s['position1'], s['position2']
            if min(a['x'], b['x']) <= x <= max(a['x'], b['x']) and min(a['z'], b['z']) <= z <= max(a['z'], b['z']):
                return s
        return None

    def station_at(self, node, pad=0):
        """The used station whose area (grown by pad blocks) contains this node, or None."""
        x, z = node[0], node[2]
        for i, nm in self.name.items():
            s = self.station_by_id[i]
            a, b = s['position1'], s['position2']
            if min(a['x'], b['x']) - pad <= x <= max(a['x'], b['x']) + pad and \
                    min(a['z'], b['z']) - pad <= z <= max(a['z'], b['z']) + pad:
                return nm
        return None

    def platform_name(self, pid):
        return self.name.get(self.plat_station.get(pid)), self.plat[pid]['name']

    def via(self, path, pad=0):
        """Stations a path runs through, in order (pad 0: inside the station's own area)."""
        out = []
        for i in path:
            nm = self.station_at(self.g.E[i].u, pad)
            if nm and (not out or out[-1] != nm):
                out.append(nm)
        return out

    def where(self, i):
        e = self.g.E[i]
        return self.station_at(e.v, 0) or self.station_at(e.v, 200) or '%d,%d' % (e.v[0], e.v[2])

    # --- paths
    def hop(self, pid_from, pid_to):
        return self.g.shortest(self.plat_edges[pid_from], self.plat_edges[pid_to])

    def through(self, a, b):
        """Fastest reversal-free path between two stations' platforms (cached): (seconds, path) or None."""
        key = (a, b)
        if key not in self._through:
            r = self.g.shortest(self.station_edges[a], self.station_edges[b], max_turns=0)
            self._through[key] = (r[0], r[1]) if r else None
        return self._through[key]

    def turns(self, path):
        """(station, turn-back rail key, rail speed, on a platform) for every reversal on a path."""
        out = []
        for i in self.g.reversals(path):
            e = self.g.E[i]
            out.append((self.where(i), rail_key(e.rail), e.speed, e.rail['isPlatform']))
        return out

    # --- movements
    def depots(self):
        """(depot record, its service routes in order, its siding edges)"""
        rid = {r['id']: r for r in self.routes}
        sid = [i for i, e in enumerate(self.g.E) if e.rail['isSiding']]
        out = []
        for d in self.db['depots']:
            rs = [rid[x] for x in d.get('routeIds', []) if x in rid]
            if not rs:
                continue
            a, b = d['position1'], d['position2']
            box = (min(a['x'], b['x']) - 2, max(a['x'], b['x']) + 2, min(a['z'], b['z']) - 2, max(a['z'], b['z']) + 2)
            sidings = [i for i in sid if box[0] <= self.g.E[i].u[0] <= box[1] and box[2] <= self.g.E[i].u[2] <= box[3]]
            out.append((d, rs, sidings))
        return out

    def depot_siding_ids(self, depot):
        """The saved sidings whose middle lies in a depot's area (how MTR gives a depot its sidings), ascending."""
        a, b = depot['position1'], depot['position2']
        x0, x1, z0, z1 = min(a['x'], b['x']), max(a['x'], b['x']), min(a['z'], b['z']), max(a['z'], b['z'])
        out = []
        for s in self.db.get('sidings', []):
            p, q = s['position1'], s['position2']
            x, z = (p['x'] + q['x']) / 2, (p['z'] + q['z']) / 2
            if x0 <= x <= x1 and z0 <= z <= z1:
                out.append(s['id'])
        return sorted(out)

    def movements(self, rate_of):
        """Every train movement with its rate. rate_of(number) gives departures a minute for a service."""
        moves = []
        for d, rs, sidings in self.depots():
            num = self.number[rs[0]['id']]
            rate = rate_of(num)
            if not rate:
                continue
            for r in rs:
                ids = [x['platformId'] for x in r['routePlatformData']]
                for a, b in zip(ids, ids[1:]):
                    h = self.hop(a, b)
                    if h:
                        moves.append(Movement('service', num, d['name'], rate, h[1], self.platform_name(a)[0], self.platform_name(b)[0]))
            for r1, r2 in zip(rs, rs[1:]):
                a, b = r1['routePlatformData'][-1]['platformId'], r2['routePlatformData'][0]['platformId']
                h = self.hop(a, b) if a != b else None
                if h:
                    st = self.platform_name(a)[0]
                    moves.append(Movement('terminus', num, d['name'], rate, h[1], st, st))
            first, last = rs[0]['routePlatformData'][0]['platformId'], rs[-1]['routePlatformData'][-1]['platformId']
            for h, st in ((self.g.shortest(sidings, self.plat_edges[first]), self.platform_name(first)[0]),
                          (self.g.shortest(self.plat_edges[last], sidings), self.platform_name(last)[0])):
                if h:
                    moves.append(Movement('depot', num, d['name'], rate, h[1], st, st))
        return moves
