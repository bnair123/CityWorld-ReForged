# Network measurement — measuring the MTR transit network as one system

Started 2026-12-01, after the BypassCity corridor review. This is the plan for making the transit network measurable,
then plannable, then buildable to a target. Only **layer 1 (Measure)** is being built now; layers 2 and 3 are written
down so later work starts from the same goals and numbers.

Code: `scripts/mtrnet/` on branch `t3/network-measurement` (from `mc1.21.1` 32e17d6e), in the worktree
`../CityWorld-ReForged-worktrees/netmeasure`. Collected data: `C:\Users\bnair\Documents\CityWorld-mtrnet-data\`
(outside git).

## Goals

1. **System capacity.** One number for the whole network: **the shortest Local headway the network holds without
   queues growing** (BypassCity today: 67 s holds, 50 s jammed). A model version of it is the *system factor*: how
   far every service could be scaled before the first element whose capacity is known is full (1 / the highest
   utilisation). Every change to the planner or to station layouts should be judged on this number.
2. **Passenger time.** The mean door-to-door time between every pair of stations with a Local service (39 in
   BypassCity). It counts half a headway of wait for the first train, published running times, 10 s for every call,
   and 20 s walk plus half a headway for every change. All pairs count the same until demand weights are decided
   (see *Decisions*).
3. **Short waits anywhere: a Swiss-style clock face.** In a Taktfahrplan every line runs on a fixed cycle *T*, and at
   *node* stations every line arrives just before the same moment and leaves just after it. The aim is that any
   station reaches any other with short, predictable changes. Today CityWorld runs headways only (Local 67 s, IC and
   ICE 100 s, each depot's own clock). A clock face is a layer-3 change, but layer 1 has to measure what it needs (see
   *Clock face*).

## The three layers

| Layer | What | State |
|---|---|---|
| **1 Measure** | A system model (rails → services → movements → element loads → capacity, plus passenger journeys), a collector of live data, in-game per-train telemetry, and element tests that turn capacity estimates into measurements. | Model and collector built and checked against the review. Telemetry written but not compiled; element tests specified. |
| **2 Plan** | Rewrite the **planning layer** of `MtrServices` (not the MTR integration): plan the network as a whole against layer 1's model. Corridors and through-routing, so ICs run through bypass stations instead of inheriting Local strokes; line breaks only where a pocket has capacity left; depot placement that keeps depot runs off busy pockets; every candidate plan scored on capacity and passenger time. Prototype it offline in Python against layer 1's model first, then port. | Not started. Candidate moves from the corridor review are in `scripts/mtrnet/scenarios/`. |
| **3 Build** | Change what is built so the plan fits: station throats and turn-backs (80 km/h pockets, a second pocket where one is binding, through tracks at bypass stations), and a clock-face timetable through MTR's `realTimeDepartures`. | Not started. Station turn-back layouts are already improving round by round in `NAVIGATION-PLAN.md`. |

Why not tweak the current planner? The corridor review found that its binding problems come from the structure:
`pairing()` greedily pairs a station's ends by straightness, ICs inherit Local strokes, and the ICE second-loop branch
reuse sends all three ICEs to Mill Town. Small fixes (guards, cuts) each move a few turns from one pocket to another.
Layer 2 is where that is fixed; layer 1 is what makes it measurable.

## Layer 1 — instruments

### 1. System model (`scripts/mtrnet`, built)

It reads an MTR 4 save and MTR's map API. It is read-only and never writes to a world.

| Module | Does |
|---|---|
| `save.py` | Reads the save's rails, platforms, sidings, stations, depots and routes (MessagePack) and caches them as `mtr-save.pkl` next to the output. BypassCity's 36k rails take about a minute the first time. |
| `rails.py` | The rail graph: 8-angle nodes, edges with length and speed, and reversals only at the end of a turn-back rail. `shortest(…, max_turns)` is a Dijkstra search over that graph. |
| `net.py` | Stations matched to platforms **by position** (BypassCity has two stations named Shorewick; a repeated name gets ` @x,z`), traced hops, and **movements**: every train's service hops, terminus turnarounds, and depot runs out and back (`repeatInfinitely: false`). |
| `model.py` | Running-time calibration against MTR's published hop times. Train rates, either planned (from headways) or running (Little's law on the CityWorld dump: trains on a route ÷ (round trip + median lateness)). Load on every **pocket, platform, section, merge and depot**. Utilisation against `capacities.json`, the binding element and the system factor. |
| `journeys.py` | Services as stop lists with times, the all-pairs journey planner, and **scenarios**. Scenario ops: `drop`, `cut` (a service keeps one end and turns at a new station), `add` (a new service whose hop times come from the calibrated model over reversal-free rails) and `timed` (timed changes at chosen stations). |
| `clockface.py` | Candidate node stations (≥ 3 services), node-to-node running times, and how well they suit each cycle *T*. |
| `collect.py` | The collector (below). |
| `cli.py` | `baseline`, `scenarios`, `clockface` and `collect`. |
| `capacities.json` | The capacity of each element kind, each labelled `estimate` or `measured` with its source. The element tests replace the estimates. |

Running-time model: hop s ≈ 1.107 × (s on track ≥ 300 km/h) + 2.518 × (s on slower track) − 15.7. It is fitted to
188 live hops with a median error of 4.6 s. Slow track costs about 2.5 times its free-running time, because of
acceleration, braking and approach limits.

### 2. Collector (built, running)

`cli.py collect` polls one or more MTR map APIs and CityWorld dumps. It only sends GETs to MTR's own map API and only
reads the dump file.

- Every minute it saves `/mtr/api/map/departures` gzipped. Each route's entry lists one group per train with its
  measured deviation in ms, and that group's departures.
- Every 10 minutes it saves `/mtr/api/map/stations-and-routes`, which has the published hop times.
- Each time CityWorld's dump changes, it keeps a copy of `logs/cityworld-mtr-trains.txt` and parses it: totals, the
  held count, queues by platform, held trains, and per-route trains and lateness.
- It appends one line per tick to `series.jsonl`, with each route's deviation summary and the parsed dump.

The first run started 2026-12-01 20:42, collecting from the game (BypassCity, port 8888) and the dev server
(port 8889, another session's round-34 work), under `CityWorld-mtrnet-data\2026-12-01\{game,dev}`. A background
command is stopped after 2 h, so restart it for longer runs. Each train appears once per direction it serves, so its
deviation shows twice in a route's list.

### 3. In-game telemetry (written, not yet compiled or run)

The once-a-minute dump is too coarse to time a pocket turn or a platform occupation. `MtrTelemetry` (next to
`MtrDump`, reusing its reflection handles; written 2026-12-01 against the MTR 4.1.0-beta.2 jar, still to be compiled
and smoke-tested):

- **Off by default.** `-Dcityworld.mtrTelemetry=<period in ticks>` turns it on, for example 10. With the flag absent
  there is no tick cost. Like `MtrDump`, it only reads MTR, catches every exception and disables itself on failure,
  and has nothing that can stop a server.
- **Output.** It appends to `logs/cityworld-mtr-telemetry.jsonl`; at 64 MB the file is moved aside as
  `cityworld-mtr-telemetry-<epoch ms>.jsonl` and every file is kept. That is about 400 MB an hour for BypassCity's 370
  trains at a 10-tick period. For a dev run, add `systemProperty 'cityworld.mtrTelemetry', '10'` to
  `neoForge.runs.server` in `build.gradle`. The records are:
  - `meta` (once): every platform with its id, name, station, ends and dwell; every depot with its id, name, route ids
    and `repeatInfinitely`.
  - `sample` (every period): per train its id, depot, route number, deviation in ms, speed, head position, current rail
    ends, platform, next platform and held flag.
  - events from consecutive samples: `arrive`, `depart`, `reverse` (with the rail ends), `hold_start` and `hold_end`,
    and `depot_out` and `depot_in`. Every event has the MTR simulation ms, wall ms, train and depot. Timestamps are
    those of the first sample that shows the change, so they are accurate to ± one period.
- **What it gives.** Pocket occupation (arrive → reverse → depart at a turn-back), platform occupation, section
  headways (successive `depart`s and `arrive`s along a section), depot exit rate, and run-time variance per hop.
  Run-time variance is what a clock face needs.

### 4. Element tests (designed in `docs/ELEMENT-TESTS.md`, not built)

Each test raises the offered load on one element until queues grow, and records the last steady load as that
element's capacity. Run each at 40 and 80 km/h where a speed applies.

| Test | Element | Sweep | Replaces |
|---|---|---|---|
| T1 | Pocket beyond a through station, and a terminal-platform turn-back for comparison | turns/min | pocket 2.7 (40 km/h) and 3.1 (80) — estimates |
| T2 | Section: plain line between two stations at main-line, metro and approach speeds | trains/min one way | section ≥ 3.3 (lower bound) |
| T3 | Platform calls with the 10 s dwell: through and terminal | calls/min | unknown |
| T4 | Merge: two flows onto one rail at the angles station throats are built with | trains/min through | unknown |
| T5 | Depot exit through its siding | depot runs/min | unknown |
| N1 | Network sweep: a copy of a real world, Local planned headway stepped down from 67 s | headway | the system number (goal 1) |

**Steady state:** the held count and the longest queue stop growing over 10 minutes. The capacity is the highest
steady load. The test bench should run headless like `scripts/selftest.sh`: a system property, a fixed seed and a JSON
report.

The full design is in [`ELEMENT-TESTS.md`](ELEMENT-TESTS.md): geometry for every fixture, sweeps, steady-state rules,
the harness and the analysis. Its main decisions:

- **T1–T5 use synthetic fixtures** in a flat world (seed 8675309), built through the `MtrRails` and `MtrStations`
  server-thread bridge. What is missing: a fixture manifest, sequenced callbacks, and checking MTR's generated paths.
  Generated layouts (Mill Town, Ravenridge, a busy depot) are used only as cross-checks.
- **Load comes from explicit `realTimeDepartures`** with `repeatInfinitely: false`, plus a slot ledger that catches
  departures MTR skips.
- **MTR runs on wall time.** There is no speed-up, so each test point takes 15–30 min and each sweep 2–5 h.
- **Harness.** `-Dcityworld.mtrBench=<manifest>` plus telemetry at 5 ticks. `scripts/bench.sh` owns the process and
  stops it from the console; the jar never stops a server. The server needs 2 GB of heap and 3–4 GB of free RAM.
- **N1 needs no new code.** `/cityworld trains headway <s>` and `/cityworld trains sweep` already exist
  (`MtrStations.setHeadway`, persisted in `data/cityworld_mtr_headway.txt`). They resync depot frequencies, and IC/ICE
  follow at about half the Local frequency, so it is a *production-policy* sweep. Acceptance comes from telemetry and
  the collector, not the sweep's own 5-minute heuristic.

**Running them needs a free JVM.** On 2026-12-01 about 0.6–1.5 GB of RAM was free, with the game and another session's
dev server (PID 31888) both running. Nothing was stopped for this.

## Baseline — BypassCity, 2026-12-01

Seed −8455314940522461491. MTR save `Arcadia\minecraft\saves\BypassCity\mtr\minecraft\overworld`. Command: `cli.py
baseline` with the game's `stations-and-routes` and the 20:16 dump. It has 24 services, 39 scored stations and 300
movements.

| Measure | Planned (L 67 s, IC/ICE 100 s) | Running (dump) |
|---|---|---|
| Mean journey, 39 stations | 632.9 s | — |
| Busiest turn stations (turns/min) | Mill Town 5.4, Shorewick 4.8, Foxhurst 3.6, Oakbridge 3.6 | Shorewick 4.2, Mill Town 3.5, Foxhurst 3.4, Oakbridge 2.9 |
| Binding element | pocket at Mill Town, utilisation 2.0 | pocket at Shorewick, 1.57 |
| System factor (pocket capacity estimated) | 0.50 | 0.64 |

Other loads:

- Busiest section: Downtown–Wolfbridge, 4.2 trains/min each way.
- Busiest platform: Rosevale P3, 3.0 calls/min.
- Busiest depots: Clearvale and Oakham, 3.6 runs/min each.
- Busiest merges: Ravenridge's throats, 7.8 trains/min over up to 5 branches. These have no capacity yet, which is
  why T4 matters.

Scenarios (`scenarios/bypasscity-2026-12-01.json`), at planned headways. The figure is the change in mean journey
time, then the turns that move (turns/min, before → after):

| Scenario | Δ journey | Turns that move | System factor |
|---|---|---|---|
| A: guard drops the six reversing ICs | +16.8 s | many stations −1.2 | 0.50 |
| 1a: IC32 through Westley, non-stop | −0.7 s | Shorewick 4.8 → 3.6, Downtown 3.0 → 1.8 | 0.50 |
| 1b: the same, calling at Westley | −0.2 s | the same | 0.50 |
| R3: L25 ends at Shorewick | +0.2 s | Shorewick 4.8 → 3.9 | 0.50 |
| 1a + R3 | −0.5 s | Shorewick 4.8 → 2.7 | 0.50 |
| R1: ICE36 and ICE64 end at Stoneport | ±0.0 s | Mill Town 5.4 → 3.0, Stoneport 3.0 → 4.2 | 0.57 |
| Package 1a + R3 + R1 | −0.5 s | Mill Town 3.0, Shorewick 2.7, Stoneport 4.2 | **0.90** |
| Timed changes at Ravenridge (15 s) | −4.8 s | — | 0.50 |

These match the corridor review. The package nearly doubles the modelled headroom by moving the binding turns onto
Stoneport, but that only holds while 2.7 turns/min is the right pocket number. T1 decides it.

## Clock face

**What the network looks like today** (`cli.py clockface`). There are 18 candidate nodes and 102 node-to-node runs.
A run fits when it is within 15% of *T*/2 of a multiple of *T*/2; at random, about 30% would fit.

| Cycle *T* | Runs that fit | Mean miss |
|---|---|---|
| 120 s | 31% (chance) | 14 s |
| 200 s | 48% | 20 s |
| **240 s** | **59%** | 22 s |
| 300 s | 18% | 43 s |

**200 s** fits today's headways exactly: Local 67 s is *T*/3 and IC/ICE 100 s is *T*/2. **240 s** fits today's
running times best (Local 60 or 80 s, IC 120 s). Either could be a starting cycle. The misses are what speeds or calls
would have to change by.

**What MTR offers.** MTR 4.1's depot has `useRealTime`, `frequencies`, `realTimeDepartures` (a list of ms) and
`repeatInfinitely`. There is no offset field, so a clock face means writing each depot's departures as an explicit
`realTimeDepartures` list, with each line's offset chosen so its trains meet at the nodes. The departures API lists
each train group's departures 2,400,000 ms (40 min) apart, 36 over 24 h. That is MTR's repeat interval for
non-infinite service: the longest siding duty rounded up to whole game days, which is two 20-minute days for that depot
(from `Siding`/`Depot` in the beta.2 jar; to be checked per depot). The depot's `frequencies` give a slot spacing of
14,400,000 game ms / f, which is **200/f s of real time**. Every CityWorld headway is therefore already an integer
fraction of 200 s: frequency 3 is 66.7 s and frequency 2 is 100 s. That is the strongest argument for a 200 s cycle.

**What layer 1 must measure for it:**

- run-time spread per hop (telemetry `depart` → `arrive`), because a clock face only works if trains keep time;
- departure punctuality from depots (deviation at the first call);
- whether `realTimeDepartures` are honoured to the second, and how the 40-min group spacing relates to them;
- turnaround and dwell spread at the planned node stations;
- whether pocket capacity allows the bunching a clock face creates. All lines arrive together at a node, so a node's
  turn-backs see bursts rather than an even flow. T1 should also measure burst capacity: n turns arriving within one
  minute.

## Decisions needed from bnair (with recommendations)

1. **Demand weights.** Recommended: keep every station pair equal as the main score, because it is simple and
   matches "reach anywhere easily". Add a second score weighted by station size (platform count) once layer 2 starts
   comparing plans, so a plan that helps only small stations does not win by accident.
2. **Region.** Recommended: score the whole network (every station with a Local service). Report a core you name
   alongside it once you have one. Bypass stations and outer branches are where the planner's problems are, so
   leaving them out would hide them.
3. **Test world.** Recommended: run N1 on a **copy** of BypassCity, which is the real network and needs no new code.
   Run T1–T5 on a small fixed-seed world or synthetic layouts, as the bench design chooses. Never use the live save.
4. **JVM time.** Recommended order once the game is closed:
   - N1 on a BypassCity copy, a few hours, with the collector and telemetry on. It is driven by the existing
     `/cityworld trains headway` and `/cityworld trains sweep` commands.
   - The telemetry smoke test.
   - T1 (pocket), the number everything else hangs on.
   The other session's dev server can keep running if RAM allows. Only one test JVM runs at a time.
5. **Clock-face cycle** (for later). Recommended: start from 200 s, which matches today's headways exactly (Local
   T/3, IC/ICE T/2). Try 240 s if the measured run times fit it better.

## Running it

From `scripts/mtrnet` in the netmeasure worktree, with Python 3.10 or newer and no extra packages:

```bash
SAVE=".../Arcadia/minecraft/saves/BypassCity/mtr/minecraft/overworld"
python -I cli.py baseline  --save "$SAVE" --api http://localhost:8888 --dump .../logs/cityworld-mtr-trains.txt --out out
python -I cli.py scenarios --save "$SAVE" --api http://localhost:8888 --scenarios scenarios/bypasscity-2026-12-01.json --out out
python -I cli.py clockface --save "$SAVE" --api http://localhost:8888 --out out
python -I cli.py collect --api game=http://localhost:8888 --dump game=.../logs/cityworld-mtr-trains.txt --minutes 120 --out <data dir>
```

`--api` also takes a saved `stations-and-routes` JSON, so a world can be studied with the game closed. Each command
writes JSON (`baseline.json`, `scenarios.json`, `clockface.json`) and prints a summary.
