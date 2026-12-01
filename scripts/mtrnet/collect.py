"""Read-only data collector: polls MTR's web map API and CityWorld's train dump into a run folder.

It never sends anything to a server but GET requests to MTR's own map API, and only reads the dump file.

  <out>/<label>/departures/HHMMSS.json.gz      MTR departures by route (each with measured deviations), every tick
  <out>/<label>/routes/HHMMSS.json.gz          stations and routes (published hop times), every routes_every s
  <out>/<label>/dumps/HHMMSS.txt               CityWorld's train dump, whenever it changed
  <out>/<label>/series.jsonl                   one line a tick: per-route deviation summary and the parsed dump
"""
import gzip
import json
import os
import shutil
import statistics
import time
import urllib.request

from model import parse_dump


def _get(url, timeout=30):
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return r.read()


def summarise_departures(raw, routes):
    """{route number: {deviation_s: [one per train group, not counting the on-time group], departures_per_day}}"""
    data = json.loads(raw)['data']['departures']
    names = {r['id']: (r.get('number') or r['name']) for r in routes} if routes else {}
    out = {}
    for e in data:
        key = names.get(e['id'], e['id'])
        devs = [g['deviation'] / 1000 for g in e['departures'] if g['deviation'] != 0]
        per_day = sum(len(g['departures']) for g in e['departures'])
        s = out.setdefault(key, {'deviation_s': [], 'departures_per_day': 0})
        s['deviation_s'] += devs
        s['departures_per_day'] += per_day
    for s in out.values():
        d = s['deviation_s']
        s['median_s'] = statistics.median(d) if d else 0
        s['max_s'] = max(d) if d else 0
        s['deviation_s'] = sorted(round(x, 1) for x in d)
    return out


def run(sources, dumps, out, minutes, every=60, routes_every=600):
    """sources: {label: base URL}; dumps: {label: path to cityworld-mtr-trains.txt}"""
    end = time.time() + minutes * 60
    last_routes = {}
    routes = {}
    last_dump = {}
    while time.time() < end:
        tick = time.strftime('%H%M%S')
        line = {'time': time.strftime('%Y-%m-%d %H:%M:%S')}
        for label, base in sources.items():
            d = os.path.join(out, label)
            try:
                if time.time() - last_routes.get(label, 0) >= routes_every:
                    raw = _get(base.rstrip('/') + '/mtr/api/map/stations-and-routes?dimension=0')
                    os.makedirs(os.path.join(d, 'routes'), exist_ok=True)
                    with gzip.open(os.path.join(d, 'routes', tick + '.json.gz'), 'wb') as f:
                        f.write(raw)
                    routes[label] = json.loads(raw)['data']['routes']
                    last_routes[label] = time.time()
                raw = _get(base.rstrip('/') + '/mtr/api/map/departures?dimension=0')
                os.makedirs(os.path.join(d, 'departures'), exist_ok=True)
                with gzip.open(os.path.join(d, 'departures', tick + '.json.gz'), 'wb') as f:
                    f.write(raw)
                line.setdefault(label, {})['departures'] = summarise_departures(raw, routes.get(label))
            except Exception as e:  # a server that is down or restarting: note it and carry on
                line.setdefault(label, {})['error'] = str(e)
        for label, path in dumps.items():
            try:
                m = os.path.getmtime(path)
                if last_dump.get(label) != m:
                    last_dump[label] = m
                    dd = os.path.join(out, label, 'dumps')
                    os.makedirs(dd, exist_ok=True)
                    shutil.copyfile(path, os.path.join(dd, tick + '.txt'))
                    with open(path, encoding='utf8', errors='replace') as f:
                        line.setdefault(label, {})['dump'] = parse_dump(f.read())
            except Exception as e:
                line.setdefault(label, {})['dump_error'] = str(e)
        for label in set(sources) | set(dumps):
            os.makedirs(os.path.join(out, label), exist_ok=True)
            with open(os.path.join(out, label, 'series.jsonl'), 'a', encoding='utf8') as f:
                f.write(json.dumps({'time': line['time'], **line.get(label, {})}) + '\n')
        time.sleep(max(1.0, every - (time.time() % every)))
