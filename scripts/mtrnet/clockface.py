"""Clock-face (Taktfahrplan) fit: how well running times between interchange stations suit a symmetric clock face.

In a Swiss-style clock-face timetable every line runs at a fixed cycle T, and at "node" stations all lines arrive just
before the same moment and leave just after it, so every change there is short. That works when the time from one
node to the next (riding plus calls) is close to a multiple of T/2. This reports, for each cycle T, how close each
node-to-node run is to such a multiple: the data a later timetable layer chooses its cycle and nodes from.

Read fit_share against chance_share: runs scattered at random land within the tolerance of a multiple of T/2 about
2 * tolerance of the time once they are longer than T/2, so only a share well above chance says a cycle suits the
network. Running times can also be changed (speeds, calls) to fit a cycle; mean_miss_s is the time that would take.
"""
import collections


def nodes(svcs, min_services=3):
    """Stations where at least min_services different services call (candidate nodes)."""
    calls = collections.defaultdict(set)
    for s in svcs:
        for n in s['names']:
            calls[n].add(s['num'])
    return {n for n, c in calls.items() if len(c) >= min_services}


def edges(svcs, node_set, node_dwell=10):
    """Node-to-node runs along each service: (from, to, seconds incl. calls between, number)."""
    out = {}
    for s in svcs:
        idx = [i for i, n in enumerate(s['names']) if n in node_set]
        for i, j in zip(idx, idx[1:]):
            a, b = s['names'][i], s['names'][j]
            if a == b:
                continue
            key = (a, b, s['num'])
            out[key] = s['t'][j] - s['t'][i] + node_dwell
    return [(a, b, t, num) for (a, b, num), t in out.items()]


def fit(edge_list, cycles, tolerance=0.15):
    """For each cycle T: share of node-to-node runs within tolerance*T/2 of a multiple of T/2, and the mean miss."""
    res = []
    for T in cycles:
        half = T / 2
        miss = []
        for _, _, t, _ in edge_list:
            k = max(1, round(t / half))
            miss.append(abs(t - k * half))
        ok = sum(1 for m in miss if m <= tolerance * half)
        res.append({'cycle_s': T, 'runs': len(miss), 'fit_share': round(ok / len(miss), 3) if miss else None,
                    'chance_share': round(min(1.0, 2 * tolerance), 3),
                    'mean_miss_s': round(sum(miss) / len(miss), 1) if miss else None})
    return res
