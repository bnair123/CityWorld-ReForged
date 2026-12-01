"""Passenger side: services as stop lists with times, a journey planner, and scenarios.

A journey waits half a headway for its first train, rides, and at each change walks WALK s and waits half the next
train's headway (or a fixed wait at a station with timed connections). Every pair of scored stations counts the same
unless weights are given. Times come from MTR's published hop times; a service a scenario adds gets its hop times from
the calibrated running-time model over the fastest reversal-free rails between its calls.
"""
import collections
import heapq

from model import DWELL, estimate
from net import Movement, hex_id, kind_of

WALK = 20


def services(net, headways):
    """[{num, kind, names, t, hw}] one per MTR route (each direction), from the API's routes and durations."""
    out = []
    for rid, a in net.api_route.items():
        num = net.number[rid]
        names = [net.name.get(hex_id(s['id']), s['id']) for s in a['stations']]
        t = [0.0]
        for k in range(len(names) - 1):
            t.append(t[-1] + a['durations'][k] / 1000 + (DWELL if k > 0 else 0))
        out.append(dict(num=num, kind=kind_of(num), names=names, t=t, hw=headways[kind_of(num)]))
    return out


def plan(svcs, stations, timed=None, timed_wait=15):
    """Best journey time and services used between every ordered pair of stations."""
    timed = timed or set()
    edges = collections.defaultdict(list)
    for s in svcs:
        for i, a in enumerate(s['names']):
            for j in range(i + 1, len(s['names'])):
                if s['names'][j] != a:
                    edges[a].append((s['names'][j], s['hw'] / 2, s['t'][j] - s['t'][i], s['num']))
    best = {}
    for o in stations:
        dist, how, pq = {o: 0.0}, {o: ()}, [(0.0, o)]
        while pq:
            c, u = heapq.heappop(pq)
            if c > dist[u]:
                continue
            for v, half, ride, num in edges[u]:
                wait = half if u == o else (timed_wait if u in timed else half) + WALK
                nc = c + wait + ride
                if nc < dist.get(v, 1e18):
                    dist[v] = nc
                    how[v] = how[u] + (num,)
                    heapq.heappush(pq, (nc, v))
        best[o] = {d: (dist[d], how[d]) for d in dist if d != o}
    return best


def score(best, stations, weights=None):
    """Mean journey seconds over ordered pairs of the scored stations (weighted if weights given), and unreachable pairs."""
    tot = wsum = 0.0
    missing = 0
    for a in stations:
        for b in stations:
            if a == b:
                continue
            w = weights.get(a, 1) * weights.get(b, 1) if weights else 1
            if b in best.get(a, {}):
                tot += w * best[a][b][0]
                wsum += w
            else:
                missing += 1
    return tot / wsum if wsum else None, missing


# --- scenarios ------------------------------------------------------------------------------------------------------

def apply(net, coef, svcs, moves, scenario, headways, rate_of):
    """A scenario's services, movements, extra turns by station (turns no traced path carries) and timed stations."""
    svcs = [dict(s) for s in svcs]
    moves = list(moves)
    extra = collections.Counter()
    timed, wait = set(), 15
    for op in scenario['ops']:
        kind = op['op']
        if kind == 'drop':
            svcs = [s for s in svcs if s['num'] not in op['services']]
            moves = [m for m in moves if m.number not in op['services']]
        elif kind == 'cut':
            num, keep, at = op['service'], op['keep'], op['at']
            kept = set()
            new = []
            for s in svcs:
                if s['num'] != num:
                    new.append(s)
                    continue
                n, t = s['names'], s['t']
                if n[0] == keep:
                    j = n.index(at)
                    s = dict(s, names=n[:j + 1], t=t[:j + 1])
                else:
                    j = len(n) - 1 - n[::-1].index(at)
                    s = dict(s, names=n[j:], t=[x - t[j] for x in t[j:]])
                kept |= set(s['names'])
                new.append(s)
            svcs = new
            out = []
            for m in moves:
                if m.number != num:
                    out.append(m)
                elif m.kind == 'service' and m.frm in kept and m.to in kept and not (m.frm == m.to == at):
                    out.append(m)
                elif m.kind == 'depot' and m.frm in kept and m.frm != at:
                    out.append(m)
                # a terminus turnaround outside the kept part goes; depot runs at a cut end are taken as turn-free
            moves = out
            extra[at] += rate_of(num)  # one turnaround a train at the new end
        elif kind == 'add':
            num, calls = op['number'], op['calls']
            k = op.get('kind', kind_of(num))
            rate = 60 / headways[k]
            for seq in (calls, calls[::-1]):
                t = [0.0]
                for p, q in zip(seq, seq[1:]):
                    th = net.through(p, q)
                    if th is None:
                        raise ValueError('no reversal-free path %s -> %s for %s' % (p, q, num))
                    t.append(t[-1] + estimate(net, coef, th[1]) + (DWELL if p != seq[0] else 0))
                    moves.append(Movement('service', num, 'new', rate, th[1], p, q))
                svcs.append(dict(num=num, kind=k, names=list(seq), t=t, hw=headways[k]))
            extra[calls[-1]] += rate  # one turnaround a train at the far end; depot runs taken as turn-free
            for st in op.get('depot_turns_at', []):
                extra[st] += 2 * rate
        elif kind == 'timed':
            timed |= set(op['stations'])
            wait = op.get('wait', 15)
        else:
            raise ValueError('unknown op %s' % kind)
    return svcs, moves, extra, timed, wait


def turns_by_station(loads, extra=None):
    c = collections.Counter()
    for p in loads['pockets']:
        c[p['station']] += p['load']
    for st, r in (extra or {}).items():
        c[st] += r
    return c
