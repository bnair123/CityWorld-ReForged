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
python -I cli.py sweep     <data dir>/game --out out           # classify the N1 headway steps
python -I cli.py telemetry .../logs --out out                  # per-element numbers from MtrTelemetry's JSONL
python -I cli.py collect   --api game=http://localhost:8888 --dump game=.../cityworld-mtr-trains.txt --minutes 120 --out <data dir>
python -I cli.py timetable --plan <data dir>/plan/plan.json --variant retain-200 --routes <collector>/routes/<snapshot>.json.gz --out timetable.json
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
| `sweep.json` | N1 verdicts and evidence per step, with the shortest stable Local headway and the next observed failure at higher load. |
| `<data dir>/<label>/` | Collector output: `departures/*.json.gz` (every tick), `routes/*.json.gz` (every 10 min), `dumps/*.txt` (when the dump changed), and `series.jsonl` (one line per tick). |

## N1 sweep acceptance

Run from `scripts/mtrnet` with the collector and the step ledger from the same run. The ledger defaults to
`<data dir>/n1-steps.jsonl` and contains one JSON object per step with `headway` (nominal Local seconds), `frequency`,
`start_wall_ms` and `end_wall_ms` (Unix epoch milliseconds). Interpret the collector's local timestamps in the time
zone where it ran. Supply a logs directory or all rotated telemetry files from the same run to check delivered calls.

```bash
python -I cli.py sweep <data dir>/game --steps <data dir>/n1-steps.jsonl --telemetry <logs> --out out
python -I cli.py sweep <data dir>/game --whole --warmup 0 --out out
```

The defaults skip 10 minutes of warm-up and analyse the following two five-minute windows. Each window needs
three dumps, at most a 150-second dump gap including the analysis boundaries, and two lateness readings per
route. Adjust with `--warmup`, `--window`, `--min-dumps` and `--max-gap`. The held count and biggest queue by train
count are fitted over both windows. Growth above `--slope` (0.1 trains/min) or a rise in a route's window median
lateness above `--lateness` (10 s) fails the screen. Dump lateness takes priority, with the collector's departure
deviations as a fallback for sparse routes.

With telemetry, the report compares train arrivals with scheduled calls at each route and physical
platform over both windows, with a one-train tolerance. The route snapshot supplies planned stops,
including those with zero arrivals. Depot metadata supplies the order of the route entries in one
dispatch. Adjacent entries that share a platform count as one call there. A stop on the way out
of or back to the yard counts if it is on the route. Depot-only movements and pass-throughs do not
count. The report uses telemetry platform IDs and matches duplicate names by position. It can
attribute an unlabeled arrival when its depot and platform identify the service.

The rate comes from the median 24-hour published departure count in the analysis windows.
Those departures already reflect the slots MTR's timetable can assign to a siding. The requested
headway can be higher than that timetable can support. The web map publishes each entry's
departures at its endpoint. The largest directional count for a shared depot run is used because
endpoint projections can differ near the edges of the export. Where raw departures are absent,
the sweep uses the collector summary, splitting counts that were combined under one route number.
The production headway is a final fallback for numbered Local and IC/ICE routes. Routes with no
depot assignment and continuous-movement cable cars have no comparable timetable in this check.
With no topology snapshot, the sweep checks observed platforms and can still flag a scheduled
route with no calls.

Each headway step starts with trains cleared to the yards. For the shortfall check, the scheduled
rate at a stop only applies after the published running time from the first stop has elapsed.
The estimate excludes dwell, yard access and travel between separate route entries. This uses
the earliest start implied by the available hop times. The steady-state schedule is also reported
and sets the upper bound when checking excess calls. `--whole` makes no reset adjustment.
The schedule is an average over the published day, so the comparison can reflect departures
bunched within the window. The report gives comparable call totals and the routes with at least
one platform more than one train short. It also reports the longest total holds by next platform, the busiest turn-back rails
and the station with the most cumulative holding time. If station holds are unavailable, the
station with the largest sum of dump queue counts across samples is the binding-station estimate.

Thin or gapped evidence makes a step inconclusive. Without telemetry a step can pass the dump and lateness
screens with call delivery unverified. The bracket gives the closest observed unstable headway shorter than
the shortest stable one, since shortening headway increases load. The report also flags reversals in that
order and conflicting runs at the same headway. `--whole` checks a collector run with unknown nominal and
realized headway, so it contributes no result to the system metric.

## Clock-face timetable export

`cli.py timetable` turns one `plan.json` variant into the plan CityWorld reads in `clock_face` mode
(`cities.transit.timetable`; `MtrTimetablePlan.java` on the code branch). The contract is in `timetable.py`'s
docstring. All ids are signed 64-bit decimal strings and all times are integer milliseconds. Each service names its
depot, its routes in MTR's order, `departuresPerCycle` *n* and `depotPhaseMs`. CityWorld gives each siding the departures
`floorMod(anchor + depotPhaseMs + j*cycleMs + floor(k*cycleMs/n), 86400000)` for every cycle *j* of the day and every *k*
from 0 to *n*-1.

The exporter step resolves and checks the plan's ids against a web-map snapshot that the collector saved
(`routes/*.json.gz`, read only). Each route must exist and carry the service's number. It must list the depot's name
and call at the plan's stations in the plan's order. The snapshot's hexadecimal ids are converted to the save's
decimal ids. The snapshot has no siding ids. A `plan.json` made from a save carries `siding_ids` for each depot, and
then CityWorld checks them exactly. Without them, CityWorld checks the live sidings itself.

The exporter also refuses a cycle that does not divide the day, launch offsets that are not phase + k·cycle/n, and hub
times that do not follow from their calls. `--seed`, `--dimension`, `--mtr-version` and `--anchor-ms` default to
BypassCity, the overworld, MTR 4.1.0-beta.2 and midnight UTC. `testdata/timetable-contract.json` is the shared
fixture: `test_timetable.py` writes and checks it, and Gradle's `mtrTimetableChecks` parses it in Java. To run a plan on
an N1 clone, use `scripts/n1` `--timetable-plan`.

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
| `sweep.py` | N1 step acceptance, delivery and bottleneck diagnostics, and the system headway metric. |
| `timetable.py` | Clock-face plan export for CityWorld (`cli.py timetable`), checked against a collector snapshot. |
| `telemetry.py` | Reads `cityworld-mtr-telemetry*.jsonl` (`-Dcityworld.mtrTelemetry=<ticks>`). It gives platform occupation and headway, hop run-time spread, turn-back rails (reverses a minute, gaps, time either side of the reverse), holds by next platform, and depot runs a minute. |
| `msgpack_lite.py` | Minimal MessagePack decoder. |

## Known limits

- The capacities in `capacities.json` are estimates until the element tests (T1–T5) measure them. Merge, platform and
  depot capacities are unknown, so the system factor only counts pockets so far.
- Planned rates assume every depot sends trains at the planned headway. Running rates come from one dump, applying
  Little's law to the trains each route has.
- Journey times use published running times and half-headway waits. There is no timetable yet and no demand weighting.
- A depot run that starts or ends at a station cut by a scenario is taken as turn-free.
