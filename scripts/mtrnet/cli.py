"""mtrnet: measure a CityWorld MTR network. Read-only: it reads a save and MTR's map API, and never writes to a world.

  python cli.py baseline  --save <world>/mtr/minecraft/overworld --api http://localhost:8888 [--dump logs/cityworld-mtr-trains.txt]
  python cli.py scenarios --save ... --api ... --scenarios scenarios/bypasscity-2026-12-01.json
  python cli.py clockface --save ... --api ...
  python -I cli.py sweep <data>/<label> [--steps <data>/n1-steps.jsonl | --whole] [--telemetry <logs>]
  python cli.py collect   --api game=http://localhost:8888 --dump game=<logs>/cityworld-mtr-trains.txt --minutes 120

--api takes a base URL or a saved stations-and-routes JSON file. Reports go to --out (default ./mtrnet-out) as JSON,
with a short summary printed. See docs/NETWORK-MEASUREMENT.md on master.
"""
import argparse
import json
import os
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import clockface  # noqa: E402
import journeys  # noqa: E402
import model  # noqa: E402
import save  # noqa: E402
from net import Network  # noqa: E402


def _headways(s):
    out = {'L': 67, 'IC': 100, 'ICE': 100}
    for part in filter(None, (s or '').split(',')):
        k, v = part.split('=')
        out[k.strip()] = float(v)
    return out


def _api(src):
    if os.path.exists(src):
        with open(src, encoding='utf8') as f:
            return json.load(f)
    with urllib.request.urlopen(src.rstrip('/') + '/mtr/api/map/stations-and-routes?dimension=0', timeout=60) as r:
        return json.loads(r.read())


def _dump(path):
    if not path:
        return None
    with open(path, encoding='utf8', errors='replace') as f:
        return model.parse_dump(f.read())


def _write(out, name, data):
    os.makedirs(out, exist_ok=True)
    p = os.path.join(out, name)
    with open(p, 'w', encoding='utf8') as f:
        json.dump(data, f, indent=1, default=str)
    print('wrote', p)


class Ctx:
    """Everything the subcommands share, built once: the save, the network, calibration, movements and services."""

    def __init__(self, a):
        t0 = time.time()
        self.args = a
        self.db = save.load(a.save, a.out)
        self.net = Network(self.db, _api(a.api))
        self.hw = _headways(a.headways)
        self.coef = model.calibrate(self.net)
        self.caps = model.load_caps(a.caps)
        self.dump = _dump(a.dump)
        self.planned = model.planned_rates(self.hw)
        self.running = model.running_rates(self.net, self.dump) if self.dump else None
        self.moves = self.net.movements(self.planned)
        self.svcs = journeys.services(self.net, self.hw)
        local = {n for s in self.svcs if s['kind'] == 'L' for n in s['names']}
        self.scored = sorted(local)  # journeys are scored between stations with a Local service
        print('network: %d services, %d stations scored, %d movements, calibration median error %.1f s (%.1fs)' % (
            len({s['num'] for s in self.svcs}), len(self.scored), len(self.moves), self.coef['median_abs_error_s'],
            time.time() - t0))

    def moves_with(self, rate_of):
        return self.net.movements(rate_of)


def _capacity(c, moves, extra=None):
    loads = model.account(c.net, moves)
    util = model.utilisation(c.caps, loads)
    turns = journeys.turns_by_station(loads, extra)
    return loads, util, turns


def cmd_baseline(a):
    c = Ctx(a)
    best = journeys.plan(c.svcs, c.scored)
    mean, missing = journeys.score(best, c.scored)
    loads, util, turns = _capacity(c, c.moves)
    rep = {'calibration': c.coef, 'headways': c.hw,
           'journeys': {'mean_s': round(mean, 1), 'unreachable_pairs': missing, 'stations': c.scored},
           'planned': {'utilisation': util, 'turns_by_station': dict(turns.most_common()), 'loads': loads}}
    if c.running:
        rl, ru, rt = _capacity(c, c.moves_with(c.running))
        rep['running'] = {'dump_time': c.dump.get('time'), 'utilisation': ru, 'turns_by_station': dict(rt.most_common()),
                          'loads': rl}
    _write(a.out, 'baseline.json', rep)
    print('journeys: mean %.1f s over %d stations, %d pairs unreachable' % (mean, len(c.scored), missing))
    for label in ('planned', 'running'):
        if label in rep:
            print('%s turns a minute by station (top 8):' % label)
            for st, r in list(rep[label]['turns_by_station'].items())[:8]:
                print('  %-24s %.2f' % (st, r))
            print('  binding element:', rep[label]['utilisation']['binding'], ' system factor:',
                  rep[label]['utilisation']['system_factor'])


def cmd_scenarios(a):
    c = Ctx(a)
    with open(a.scenarios, encoding='utf8') as f:
        spec = json.load(f)
    base_best = journeys.plan(c.svcs, c.scored)
    base_mean, base_missing = journeys.score(base_best, c.scored)
    _, base_util, base_turns = _capacity(c, c.moves)
    rows = []
    for sc in spec['scenarios']:
        svcs, moves, extra, timed, wait = journeys.apply(c.net, c.coef['coef'], c.svcs, c.moves, sc, c.hw, c.planned)
        best = journeys.plan(svcs, c.scored, timed, wait)
        mean, missing = journeys.score(best, c.scored)
        _, util, turns = _capacity(c, moves, extra)
        changed = {st: [round(base_turns.get(st, 0), 2), round(turns.get(st, 0), 2)]
                   for st in set(base_turns) | set(turns) if abs(base_turns.get(st, 0) - turns.get(st, 0)) > 0.01}
        rows.append({'name': sc['name'], 'journeys_mean_s': round(mean, 1), 'delta_s': round(mean - base_mean, 1),
                     'unreachable_pairs': missing, 'turns_changed': dict(sorted(changed.items())),
                     'binding': util['binding'], 'system_factor': util['system_factor']})
    _write(a.out, 'scenarios.json', {'baseline': {'journeys_mean_s': round(base_mean, 1), 'unreachable_pairs': base_missing,
                                                  'binding': base_util['binding'], 'system_factor': base_util['system_factor']},
                                     'scenarios': rows})
    print('baseline: mean journey %.1f s, system factor %s' % (base_mean, base_util['system_factor']))
    for r in rows:
        print('%-48s %+6.1f s  missing %-4d factor %-6s turns %s' % (
            r['name'][:48], r['delta_s'], r['unreachable_pairs'], r['system_factor'],
            ', '.join('%s %.1f->%.1f' % (k, *v) for k, v in r['turns_changed'].items())))


def cmd_clockface(a):
    c = Ctx(a)
    ns = clockface.nodes(c.svcs, a.min_services)
    es = clockface.edges(c.svcs, ns)
    cycles = [int(x) for x in a.cycles.split(',')]
    res = clockface.fit(es, cycles)
    _write(a.out, 'clockface.json', {'nodes': sorted(ns), 'runs': [dict(frm=x, to=y, s=round(t, 1), service=n) for x, y, t, n in es],
                                     'fit': res})
    print('%d candidate nodes (>= %d services): %s' % (len(ns), a.min_services, ', '.join(sorted(ns))))
    for r in res:
        print('  cycle %4d s: %5.1f%% of %d node-to-node runs fit (chance %.0f%%), mean miss %.1f s' % (
            r['cycle_s'], 100 * (r['fit_share'] or 0), r['runs'], 100 * r['chance_share'], r['mean_miss_s'] or 0))


def cmd_series(a):
    """Summarise a collector run: held trains and lateness over time, and each route's deviation spread."""
    import statistics
    rows = []
    with open(os.path.join(a.run, 'series.jsonl'), encoding='utf8') as f:
        for line in f:
            rows.append(json.loads(line))
    dumps = [r['dump'] for r in rows if 'dump' in r]
    by_route = {}
    for r in rows:
        for num, d in r.get('departures', {}).items():
            by_route.setdefault(num, []).append(d['median_s'])
    rep = {'ticks': len(rows), 'errors': sum(1 for r in rows if 'error' in r), 'dumps': len(dumps),
           'held': [(d.get('time'), d.get('trains'), d.get('held'), d.get('held_over_minute')) for d in dumps],
           'routes': {n: {'median_of_medians_s': round(statistics.median(v), 1), 'worst_s': round(max(v), 1),
                          'ticks': len(v)} for n, v in sorted(by_route.items())}}
    _write(a.out, 'series-%s.json' % os.path.basename(os.path.normpath(a.run)), rep)
    print('%d ticks (%d errors), %d dumps' % (rep['ticks'], rep['errors'], rep['dumps']))
    if dumps:
        h = [d.get('held') or 0 for d in dumps]
        print('held between stops: median %s, max %s' % (statistics.median(h), max(h)))
    worst = sorted(rep['routes'].items(), key=lambda kv: -kv[1]['median_of_medians_s'])[:8]
    for n, v in worst:
        print('  %-7s median deviation %6.1f s, worst tick %6.1f s' % (n, v['median_of_medians_s'], v['worst_s']))


def cmd_sweep(a):
    import sweep

    report = sweep.analyse(a)
    for step in report['steps']:
        label = f"{step['headway']:g} s Local" if step['headway'] is not None else 'whole run'
        held, queue = step['held']['slope_per_min'], step['longest_queue']['slope_per_min']
        print(f"{label}: {step['verdict']} ({'/'.join(map(str, step['dumps_by_window']))} dumps by window)")
        if held is not None and queue is not None:
            print(f'  held slope {held:+.2f}, longest queue slope {queue:+.2f} trains/min')
        for reason in step['reasons']:
            print(f'  {reason}')
        if step['binding_station']:
            print(f"  binding station: {step['binding_station']} ({step['binding_source']})")
    system = report['system']
    shortest = system['shortest_stable_headway_s']
    if shortest is not None:
        print(f'shortest stable Local headway: {shortest:g} s')
        bracket = system['next_unstable_at_higher_load_s']
        if bracket is not None:
            print(f'  first unstable headway at higher load: {bracket:g} s')
        else:
            print('  no unstable point at a higher load')
    elif not a.whole:
        print('no stable Local headway observed')
    if system['non_monotone']:
        print('non-monotone result: an unstable step had a longer headway than a stable step')
    if system['mixed_verdict_headways_s']:
        print('mixed verdicts at the same headway:', ', '.join(map(str, system['mixed_verdict_headways_s'])))
    _write(a.out, 'sweep.json', report)


def cmd_telemetry(a):
    import telemetry
    if a.steps:
        with open(a.steps, encoding='utf8') as f:
            steps = [json.loads(line) for line in f if line.strip()]
        reports = telemetry.measure_steps(a.files, steps, a.warmup, a.minutes)
        _write(a.out, 'telemetry-steps.json', {'steps': reports})
        return
    if a.warmup or a.minutes is not None:
        raise ValueError('--warmup and --minutes require --steps')
    meta, events, samples = telemetry.read(a.files)
    rep = telemetry.measure(meta, events)
    rep['samples'] = samples
    _write(a.out, 'telemetry.json', rep)
    print('%d samples, %d events over %.1f min' % (samples, len(events), rep['minutes']))
    for t in rep['turns'][:8]:
        print('  turn-back %s: %d reverses (%.2f/min), gap median %s s' % (
            t['rail'][:3], t['reverses'], t['per_min'] or 0, (t['gap_s'] or {}).get('median')))
    for h in rep['hops'][:8]:
        print('  hop %s %s -> %s: run %s' % (h['route'], h['frm'], h['to'], h['run_s']))


def cmd_collect(a):
    import collect
    sources = dict(x.split('=', 1) for x in a.api)
    dumps = dict(x.split('=', 1) for x in (a.dump or []))
    print('collecting from %s, dumps %s, every %d s for %d min into %s' % (sources, dumps, a.every, a.minutes, a.out))
    collect.run(sources, dumps, a.out, a.minutes, a.every, a.routes_every)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd', required=True)

    def common(sp):
        sp.add_argument('--save', required=True, help='<world>/mtr/minecraft/overworld')
        sp.add_argument('--api', required=True, help='MTR web map base URL (http://localhost:8888) or a saved stations-and-routes JSON')
        sp.add_argument('--dump', help="CityWorld's logs/cityworld-mtr-trains.txt (adds running rates)")
        sp.add_argument('--caps', default=os.path.join(HERE, 'capacities.json'))
        sp.add_argument('--headways', help='planned headways, e.g. L=67,IC=100,ICE=100 (the defaults)')
        sp.add_argument('--out', default='mtrnet-out')

    common(sub.add_parser('baseline', help='calibration, journey score, element loads and utilisation'))
    sp = sub.add_parser('scenarios', help='evaluate service changes from a scenario file against the baseline')
    common(sp)
    sp.add_argument('--scenarios', required=True)
    sp = sub.add_parser('clockface', help='how well node-to-node running times suit a clock-face timetable')
    common(sp)
    sp.add_argument('--min-services', type=int, default=3)
    sp.add_argument('--cycles', default='120,150,180,200,240,300,360,480,600')
    sp = sub.add_parser('plan', help='export and score a periodic service plan')
    common(sp)
    sp.add_argument('--scenarios', required=True, nargs='+', help='periodic plan scenario JSON files')
    sp = sub.add_parser('timetable', help="export a plan variant as CityWorld's clock-face timetable JSON")
    sp.add_argument('--plan', required=True, help="plan.json written by the plan command")
    sp.add_argument('--variant', required=True, help='scenario name in plan.json, e.g. retain-200')
    sp.add_argument('--routes', required=True,
                    help="saved MTR web-map stations-and-routes snapshot (collector routes/*.json.gz) to check ids against")
    sp.add_argument('--seed', required=True, help="the world's seed (decimal)")
    sp.add_argument('--dimension', default='minecraft:overworld')
    sp.add_argument('--mtr-version', default='4.1.0-beta.2')
    sp.add_argument('--anchor-ms', type=int, default=0, help='UTC ms of the day where cycle phase 0 falls (default 0)')
    sp.add_argument('--out', required=True, help='output file, e.g. <world>/data/cityworld_mtr_timetable.json')
    sp = sub.add_parser('series', help='summarise a collector run folder (<data dir>/<label>)')
    sp.add_argument('run')
    sp.add_argument('--out', default='mtrnet-out')
    sp = sub.add_parser('sweep', help='classify N1 headway steps from a collector run and optional telemetry')
    sp.add_argument('run', help='collector run folder (<data dir>/<label>)')
    mode = sp.add_mutually_exclusive_group()
    mode.add_argument('--steps', help='step ledger (default <data dir>/n1-steps.jsonl)')
    mode.add_argument('--whole', action='store_true', help='treat the collector span as one step with unknown headway')
    sp.add_argument('--telemetry', nargs='+', metavar='PATH', help='telemetry JSONL files or logs directories')
    sp.add_argument('--warmup', type=float, default=10, metavar='MIN', help='minutes to skip per step (default 10)')
    sp.add_argument('--window', type=float, default=5, metavar='MIN', help='minutes per window (default 5)')
    sp.add_argument('--slope', type=float, default=0.1, help='growth tolerance in trains/min (default 0.1)')
    sp.add_argument('--lateness', type=float, default=10, metavar='SEC', help='lateness growth tolerance (default 10 s)')
    sp.add_argument('--min-dumps', type=int, default=3, help='minimum dumps per window (default 3)')
    sp.add_argument('--max-gap', type=float, default=150, metavar='SEC', help='largest allowed dump gap (default 150 s)')
    sp.add_argument('--out', default='mtrnet-out')
    sp = sub.add_parser('telemetry', help='per-element measurements from cityworld-mtr-telemetry*.jsonl files or a logs folder')
    sp.add_argument('files', nargs='+')
    sp.add_argument('--steps', help='JSONL ledger with start_wall_ms and end_wall_ms per step')
    sp.add_argument('--warmup', type=float, default=0, metavar='MIN', help='skip this much of each ledger step')
    sp.add_argument('--minutes', type=float, metavar='MIN', help='limit each post-warmup ledger window')
    sp.add_argument('--out', default='mtrnet-out')
    sp = sub.add_parser('collect', help='poll MTR departures and the CityWorld dump into a run folder (read-only)')
    sp.add_argument('--api', action='append', required=True, help='label=base URL, repeatable')
    sp.add_argument('--dump', action='append', help='label=path to cityworld-mtr-trains.txt, repeatable')
    sp.add_argument('--out', default='mtrnet-collect')
    sp.add_argument('--minutes', type=float, default=120)
    sp.add_argument('--every', type=int, default=60)
    sp.add_argument('--routes-every', type=int, default=600)
    a = p.parse_args(argv)
    if a.cmd == 'plan':
        import plan
        try:
            plan.run(Ctx(a), _write)
        except (OSError, ValueError, KeyError, TypeError) as error:
            sub.choices['plan'].error(str(error))
        return
    if a.cmd == 'timetable':
        import timetable
        try:
            timetable.run(a)
        except (OSError, ValueError, KeyError, TypeError) as error:
            sub.choices['timetable'].error(str(error))
        return
    if a.cmd in ('sweep', 'telemetry'):
        try:
            (cmd_sweep if a.cmd == 'sweep' else cmd_telemetry)(a)
        except (OSError, ValueError, KeyError, TypeError) as error:
            sp = sub.choices[a.cmd]
            sp.error(str(error))
        return
    {'baseline': cmd_baseline, 'scenarios': cmd_scenarios, 'clockface': cmd_clockface, 'series': cmd_series,
     'collect': cmd_collect}[a.cmd](a)


if __name__ == '__main__':
    main()
