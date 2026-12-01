"""MTR's rail network as a directed graph, with MTR's own move rules.

A rail joins two nodes; each end has an angle (one of 8) pointing into the rail. ``speedLimit1`` is the speed from
position1 to position2 and 0 means that way is closed. A train arriving at a node carries on along any rail whose angle
at that node is the opposite of the one it arrived by (straight on). It may reverse only at the end of a rail with
``canTurnBack`` (turn-back pockets, and some terminal platforms). This reproduces every live hop on BypassCity
(228 of 228) and, with the fitted time model, its published hop times to a median 4.6 s.
"""
import collections
import heapq
import math

ANGLES = ['N', 'NE', 'E', 'SE', 'S', 'SW', 'W', 'NW']
OPP = {a: ANGLES[(i + 4) % 8] for i, a in enumerate(ANGLES)}
VEC = {'N': (0, -1), 'NE': (1, -1), 'E': (1, 0), 'SE': (1, 1), 'S': (0, 1), 'SW': (-1, 1), 'W': (-1, 0), 'NW': (-1, -1)}


def pos(p):
    return (p['x'], p['y'], p['z'])


def rail_length(a, b, angle_a, angle_b):
    """Chord length, stretched to an arc where the rail turns (MTR's quadratic rails are near-circular)."""
    c = math.hypot(b[0] - a[0], b[2] - a[2])
    if c == 0:
        return 0.0
    v1, v2 = VEC[angle_a], VEC[OPP[angle_b]]
    turn = abs((math.atan2(v2[1], v2[0]) - math.atan2(v1[1], v1[0]) + math.pi) % (2 * math.pi) - math.pi)
    return c if turn < 1e-6 else c * (turn / 2) / math.sin(turn / 2)


class Edge(collections.namedtuple('Edge', 'u v angle_in heading_out metres speed rail')):
    """One rail, one way: from node u (entered at angle_in) to node v (leaving it heading heading_out)."""

    @property
    def seconds(self):
        return self.metres / (self.speed / 3.6)


class RailGraph:
    def __init__(self, db):
        self.E = []
        self.out = collections.defaultdict(list)
        for r in db['rails']:
            if r.get('transportMode') != 'TRAIN' or r.get('shape') == 'CABLE':
                continue
            a, b = pos(r['position1']), pos(r['position2'])
            length = rail_length(a, b, r['angle1'], r['angle2'])
            if r['speedLimit1'] > 0:
                self._add(Edge(a, b, r['angle1'], OPP[r['angle2']], length, r['speedLimit1'], r))
            if r['speedLimit2'] > 0:
                self._add(Edge(b, a, r['angle2'], OPP[r['angle1']], length, r['speedLimit2'], r))

    def _add(self, e):
        self.out[e.u].append(len(self.E))
        self.E.append(e)

    def nexts(self, i):
        """(next edge, is a reversal) for every move MTR allows after edge i."""
        e = self.E[i]
        for j in self.out[e.v]:
            f = self.E[j]
            if f.angle_in == e.heading_out:
                yield j, False
            elif f.angle_in == OPP[e.heading_out] and e.rail['canTurnBack']:
                yield j, True

    def shortest(self, sources, targets, max_turns=4, forbid=None):
        """Fastest move sequence from any source edge to any target edge (half of each end edge counted), as MTR's
        own search scores it: (seconds, [edges], reversals); None when there is none."""
        targets = set(targets)
        dist, prev, pq = {}, {}, []
        for i in sources:
            c = self.E[i].seconds / 2
            if c < dist.get((i, 0), 1e18):
                dist[(i, 0)] = c
                prev[(i, 0)] = None
                heapq.heappush(pq, (c, i, 0))
        while pq:
            c, i, k = heapq.heappop(pq)
            if c > dist.get((i, k), 1e18):
                continue
            if i in targets:
                path, key = [], (i, k)
                while key is not None:
                    path.append(key[0])
                    key = prev[key]
                return c - self.E[i].seconds / 2, path[::-1], k
            for j, turn in self.nexts(i):
                if forbid and j in forbid:
                    continue
                k2 = k + turn
                if k2 > max_turns:
                    continue
                nc = c + self.E[j].seconds
                if nc < dist.get((j, k2), 1e18):
                    dist[(j, k2)] = nc
                    prev[(j, k2)] = (i, k)
                    heapq.heappush(pq, (nc, j, k2))
        return None

    def profile(self, path):
        """(seconds on track of 300 km/h or more, seconds on slower track, metres) at the line speed"""
        fast = slow = metres = 0.0
        for i in path:
            e = self.E[i]
            metres += e.metres
            if e.speed >= 300:
                fast += e.seconds
            else:
                slow += e.seconds
        return fast, slow, metres

    def reversals(self, path):
        """The edges after which the path reverses."""
        return [a for a, b in zip(path, path[1:]) if self.E[b].angle_in != self.E[a].heading_out]


def rail_key(rail):
    return (rail['position1']['x'], rail['position1']['z'], rail['position2']['x'], rail['position2']['z'])
