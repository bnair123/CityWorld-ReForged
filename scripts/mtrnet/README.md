# mtrnet — measure a CityWorld MTR network

Layer 1 ("Measure") of `docs/NETWORK-MEASUREMENT.md` on master. That doc covers the goals, the three layers, the
element tests, the clock-face notes and the 2026-12-01 BypassCity baseline. This file only covers how to use the tools.

Requirements: Python 3.10 or newer, standard library only. Everything is read-only: the tools read an MTR save and
MTR's web map API (`GET`s only), and never write to a world.

```bash
SAVE=".../saves/BypassCity/mtr/minecraft/overworld"
python -I cli.py baseline  --save "$SAVE" --api http://localhost:8888 [--dump .../logs/cityworld-mtr-trains.txt] --out out
python -I cli.py scenarios --save "$SAVE" --api http://localhost:8888 --scenarios scenarios/bypasscity-2026-12-01.json --out out
python -I cli.py clockface --save "$SAVE" --api http://localhost:8888 --out out [--cycles 120,200,240]
python -I cli.py series    <data dir>/game --out out           # summarise a collector run
python -I cli.py telemetry .../logs --out out                  # per-element numbers from MtrTelemetry's JSONL
python -I cli.py collect   --api game=http://localhost:8888 --dump game=.../cityworld-mtr-trains.txt --minutes 120 --out <data dir>
```

- `--api` takes a base URL or a saved `stations-and-routes` JSON, so a world can be studied with the game closed.
- `--headways L=67,IC=100,ICE=100` sets the planned headways (these are the defaults).
- `--caps` points at a capacities file (default `capacities.json`).
- The first run on a save reads about 36k rails, which takes about a minute. The rails are then cached as
  `<out>/mtr-save.pkl` and the cache is refreshed when the save changes.

## Outputs

| File | Holds |
|---|---|
| `baseline.json` | Calibration (coefficients, median error). Journey mean over the stations with a Local service. For planned rates (and running rates when `--dump` is given): turns per minute by station, utilisation, binding element, system factor, and loads on every pocket, section, platform, merge and depot, with the share each service contributes. |
| `scenarios.json` | One row per scenario: journey mean and change, unreachable pairs, turns by station that changed, binding element, system factor. |
| `clockface.json` | Candidate nodes, node-to-node runs, and for each cycle *T* the fit share, chance share and mean miss. |
| `<data dir>/<label>/` | Collector output: `departures/*.json.gz` (every tick), `routes/*.json.gz` (every 10 min), `dumps/*.txt` (when the dump changed), and `series.jsonl` (one line per tick). |

## Scenario ops

A scenario file holds `{"scenarios": [{"name", "ops": [...]}]}`. The ops are applied in order:

- `{"op": "drop", "services": ["IC32", ...]}` removes those services and their movements.
- `{"op": "cut", "service": "L25", "keep": "Downtown", "at": "Shorewick"}` keeps the end that starts at `keep` and
  turns at `at`. It adds one turnaround per train at `at`.
- `{"op": "add", "number": "IC32w", "kind": "IC", "calls": ["Downtown", "Springmouth"], "depot_turns_at": []}` adds a
  new service. Hop times come from the calibrated model over the fastest reversal-free rails between calls, and the
  add fails if no such path exists. It adds one turnaround per train at the far end.
- `{"op": "timed", "stations": ["Ravenridge"], "wait": 15}` gives changes at those stations a fixed wait instead of
  half a headway.

## Modules

| Module | Contents |
|---|---|
| `save.py` | Reads and caches the save. |
| `rails.py` | Rail graph and Dijkstra search with a reversal limit. |
| `net.py` | Stations by position, traced hops, movements. |
| `model.py` | Calibration, rates, element loads, utilisation, parsing of the dump. |
| `journeys.py` | Journey planner and scenarios. |
| `clockface.py` | Clock-face fit. |
| `collect.py` | Collector. |
| `telemetry.py` | Reads `cityworld-mtr-telemetry*.jsonl` (`-Dcityworld.mtrTelemetry=<ticks>`). It gives platform occupation and headway, hop run-time spread, turn-back rails (reverses a minute, gaps, time either side of the reverse), holds by next platform, and depot runs a minute. |
| `msgpack_lite.py` | Minimal MessagePack decoder. |

## Known limits

- The capacities in `capacities.json` are estimates until the element tests (T1–T5) measure them. Merge, platform and
  depot capacities are unknown, so the system factor only counts pockets so far.
- Planned rates assume every depot sends trains at the planned headway. Running rates come from one dump, applying
  Little's law to the trains each route has.
- Journey times use published running times and half-headway waits. There is no timetable yet and no demand weighting.
- A depot run that starts or ends at a station cut by a scenario is taken as turn-free.
