# Station layouts with more room to turn back (design study, 2026-12-01)

Design and drawings only: no code, no game and no commit was touched. This folder is untracked.

| File | What |
|---|---|
| `00-current.png` | Shorewick today, drawn from BypassCity's saved MTR rails, with its real traffic traced over them |
| `01-twin-pockets.png` | two pockets side by side at each end, one shared crossing node |
| `02-tandem-pockets.png` | two pockets one behind the other, chosen by platform |
| `03-centre-island.png` | a centre island of two two-way platforms where trains reverse in place |
| `04-turning-loop.png` | a balloon loop past the far end: no reversal at all |

Every diagram uses Shorewick's size (5 pairs of tracks, 96-block platforms) and its orientation: **north is left**.
Tracks below the centre line run left to right (southbound), tracks above run right to left (northbound). The
across axis is stretched so the tracks show apart. Each kind of movement is a coloured dashed path: teal passes
without stopping, purple calls and carries on, red and dark red turn back from the north (Shorewick's traffic),
magenta turns back from the south.

## 1. The problem, measured (00-current.png)

From BypassCity's MTR save and its route and departure data:

| Service | Shorewick platforms | Trains a minute |
|---|---|---|
| L25 Springmouth - Downtown, both ways | 8, then pocket, then 1 | 0.82 + 0.82 |
| L47 Eastbridge - Shorewick (ends), Shorewick - Eastbridge (starts) | 8, then pocket, then 1 | 0.89 |
| IC32 Downtown - Springmouth, both ways | 6, then pocket, then 3 | 0.60 + 0.60 |

- All of them come in from the north and go back north (Shorewick is where the NE line from Maplehaven and the E
  line from Westley meet). Each train crosses the whole station to the **south** pocket and comes back. That is
  **3.73 turns a minute**, one every 16 s. The north pocket, the through tracks and the south line carry nothing.
- The pocket holds its block about 26 s a turn (measured), so it can take about **2.3 turns a minute**. It is
  asked for 162 % of that.
- **A second bottleneck:** platforms 8 and 1 take L25 *and* L47, 2.53 trains a minute each. A side platform
  manages about 2.3 a minute (10 s dwell, about 6 s for the leaving train to clear it, about 10 s for the next to
  run in). Platforms 2, 4, 5 and 7 stand empty. The likely cause is in `MtrShares.plan`: it lists services
  through `MtrServices.servicesAt`, which finds one service per line and kind, so L47 (a second Local on the
  Shorewick - Maplehaven line) is missing from the plan. It then falls back to the hashed outer platform, the same
  one L25 has. This needs checking in the code. It is cheap to fix and matters for every layout below.
- MTR's own timetable gives the 8 to 1 hop (through the pocket) 31.7 s; the model below makes it about 39 s at
  40 km/h.

## 2. What MTR and the code allow (limits on every design)

1. **MTR fixes one path per route and takes the quickest.** A depot's path is worked out once
   (`SidingPathFinder`, answered by CityWorld's Dijkstra since round 33). Two identical pockets are not shared out:
   every route takes the same one. A second reversing place only helps if something CityWorld controls sends each
   route to its own place. Either the route's **platforms** decide (CityWorld already picks them, `MtrShares`), or
   CityWorld's path search is told which pocket to use (`MtrFastPath`). That path search hands anything unexpected
   back to MTR's own search, and then the choice is lost.
2. **Under right-hand one-way running, only one reversing track per end can avoid crossing anything.** A train
   turning back arrives on one running track and leaves on the other, so the reversing track has to lie between
   them (today's pocket). Put two such tracks side by side and the way into the far one must cross the way out of
   the near one. That follows from the geometry; no track design avoids it. The ways out are: one crossing per
   pair (01, 03), the tracks one behind the other (02), or no reversing at all (04). A grade-separated crossing
   (flyover) would also do, at a much higher building cost.
3. **MTR has no diamond crossing.** Rails that cross without sharing a node do not see each other: the trains pass
   through each other. A signal block joins only rails that touch. A node has a single direction, so two paths can
   only share a node where both run along the station's axis. The crossing is therefore a **touching node**: the
   two S-curves meet at it tangentially and swap sides. Its four rails get one more signal colour of their own.
   From the bytecode, MTR handles a rail with several colours: `Rail.isBlocked` and `Rail.reserveRail` reserve each
   colour's connected block. CityWorld's `MtrRails.Rail` holds **one** `signal` int today, so it would need a list,
   and `Rail.id()` hashes it.
4. **A rail with no colour never blocks by signal** (`isBlocked` returns false). Trains avoid each other there only
   by seeing a vehicle on their own path. A place that trains enter from two directions (a pocket, a platform used
   to reverse) has to be one coloured block, the round 23 deadlock lesson. Two pockets need two colours: two links
   of the same colour leaving the same node would join into one block.
5. **Reversing happens only on a `canTurnBack` rail or at a platform the train stops at.** Marking a side
   platform's end rails `canTurnBack` does not help. A west (southbound) platform's rails lead only onto the
   southbound track, so a train reversing there still needs a new rail across the southbound track to reach the
   northbound one. The same goes for "a pocket per side": a pocket outside a platform group can only hand the
   train back to that side, the wrong direction. Both come back to the crossing in point 2.
6. **A bypass station has lines at both ends** (`Railways`: `count[0] > 0 && count[1] > 0`). A loop at a bypass
   station therefore always touches the far line's other track once (04). A loop crosses nothing only at a line's
   end (a terminus).
7. **Worldgen is per world.** These layouts change `Railways.Hub` geometry, the trackbed and the station's
   footprint, so they need a new world stamp or an opt-in setting. Chunks already generated keep today's bed. In
   BypassCity, Shorewick (z about 11 000) lies outside the 8500-square pregeneration, so it may not be generated
   yet. The MTR-only changes (pocket speed, platform shares, path steering) reach existing worlds.
8. **Round 34 is in progress** in the `mc1.21.1` worktree (uncommitted): pockets at 80 km/h
   (`transit.pocketSpeed`) and no Intercity turning back partway (`transit.intercityTurnBack`, which drops IC32 at
   Shorewick). The designs assume 80 km/h pockets.

## 3. Timing model and assumptions

Train movements are simulated over each layout's rail lengths with these assumptions:

- Acceleration and braking 4 blocks/s². This is the siding acceleration in BypassCity's save, `4e-6`
  blocks/ms², on 143 of 144 sidings.
- Trains of 70 blocks (4 cars).
- Platforms and links 80 km/h; pockets 40 km/h today, 80 with round 34; the loop 60; through tracks 160 in the
  throats and 300 on the lines.
- The speed limit is the lowest rail under any part of the train, and the train brakes in time for lower limits
  ahead.
- Reversing takes 2 s. This is calibrated so that a queued turn in today's 40 km/h pocket holds the block 26 s,
  as measured.
- Dwell 10 s.
- **Hold** is from a train standing at the block's edge (it was queued) until its tail clears the block.
  **Capacity** is 60 / hold for each reversing place.
- **Wait** is the mean of an M/D/1 queue, ρT / 2(1 − ρ).
- Demand is Shorewick's **3.73** turns a minute, or **2.53** once round 34 drops IC32.
- **Through capacity** is set by the line: at 300 km/h the braking distance is about 870 blocks, so about 5
  non-stopping trains a minute in each direction. A design only lowers that where turning trains share or cross a
  through track.

The model overstates today's overload. ρ = 1.62 predicts lines about 6 min later every 10 min, against 2 to 4
measured. Likely reasons are that each siding has at most 5 trains (late trains mean fewer departures) and that
MTR cuts a late train's dwell (`delayedVehicleReduceDwellTimePercentage` 100). Read the figures as relative; the
ranking does not depend on them.

## 4. The candidates

### 01 Twin pockets side by side (`01-twin-pockets.png`)

Two pockets between the through tracks at each end; the through tracks spread to 6 either side (today 4). The way
into B (from the arrival track) and the way out of A (to the departure track) touch at one node X, as in point 2.3
above.

- **Movements:** through (through tracks only); call and carry on (platform loops, as today); turn back from
  either end (two stops, as today).
- **Conflicts:** only X, used once per turn (into B, or out of A) for about 7 s: about 45 % busy at 3.73 turns a
  minute. Turning trains only touch switch nodes on the through tracks.
- **Capacity:** each pocket holds about 21.5 s, so **about 5.2 turns a minute an end**. At Shorewick the routes
  split 2.02 / 1.71 a minute: the busier pocket is 72 % busy, mean wait about 28 s. After round 34: 61 %, about
  17 s.
- **Steering:** needed. Without it every route takes the quicker pocket. `MtrFastPath` would put a cost on the
  pocket that is not the route's (pockets told apart by colour). Its fallback to MTR's own search loses the
  steering. A dependency, not a guarantee.
- **Space:** fan +16 blocks an end (the crossing's S-curves); fan bed 2 wider each side round the pockets. Body
  unchanged.
- **MTR rules:** fit, given rails with two colours.
- **Build: medium.**
  - `MtrRails.planBypass`: a second pocket, node X, two pocket colours.
  - `Rail`: a colour list, and its `id()`.
  - `MtrFastPath`: steering by route.
  - `Railways`: the pocket constants.
  - `CityWorldChunkGenerator`: the pocket bed (the `hub.pockets()` widths and the buffer stop).

### 02 Tandem pockets, chosen by platform (`02-tandem-pockets.png`)

Two pockets in line on the centre line at an end, the far one (A) starting past the near one's (B) buffer. The two
inner platforms each side (3 to 6) join the through track where today's do, at B's switch. The two outer ones (1,
2, 7, 8) run on as one feeder outside the through track and join it at A's switch. An outer platform can reach only
A. An inner one reaches B first, and B is the quicker. Each turning route goes inner to inner or outer to outer.
The platforms CityWorld already gives a route decide the pocket, and nothing crosses.

- **Movements:** as today. Call and carry on from an outer platform joins the through track 136 blocks later.
- **Conflicts:** none. A train waiting for A stands on its feeder; one waiting for B stands on its platform loop.
  Neither waits on the through track.
- **Capacity:** each pocket holds about 20.4 s, so **about 5.9 turns a minute an end**.
  - Shorewick: inner L25 1.64 a minute (56 % busy), outer L47 + IC32 2.09 (71 %), mean wait about 25 s.
  - After round 34: 56 % and 30 %, wait at most about 13 s.
  - A third pocket (a middle group) would give about 8.8 a minute.
- **Space:** fan +136 blocks at an end that has it (+120 with 80-block pockets: the train is 70). Fan bed 6
  wider each side over those blocks, for the feeders. Build it only at an end where the plan has turns.
  Shorewick needs it at the south end only; its north pocket stands idle.
- **MTR rules:** fit as they are: the same moves as round 32's pocket, with two colours.
- **Build: medium.**
  - `Railways.Hub`: a second merge point and pocket, and the fan length (`want`).
  - `MtrRails.planBypass`: the outer loops merge into a feeder; the second pocket.
  - `MtrStations.pocketPlatforms` and `MtrShares`: pair the groups and share them out by load. Today they assume
    every platform reaches the pocket.
  - Worldgen: the longer bed, the feeders, a second buffer stop.
  - Placement: `placeThrough` and `clearOfHighways` see a longer reach, so big stations will fit less often.

### 03 Centre island, reverse at the platform (`03-centre-island.png`)

The through pair is replaced by a centre group: through track, centre track 1, an island, centre track 2, through
track. The centre tracks are two-way platforms with links to both through tracks at both ends. A turning train
calls there **once** and leaves the way it came. At each end the way into the far centre track crosses the way
out of the near one at a touching node. There are no pockets.

- **Movements:** through (through tracks); call and carry on (side platforms, or a centre track);
  turn back from either end, on either centre track.
- **Conflicts:** the crossing node at each end, about 7 s per use. A train waiting for a centre track stands **on
  the through track** at its switch and holds up the trains behind it, through trains included.
- **Capacity:** each centre track holds 28 to 31 s, because the dwell happens inside the block. That gives about
  **3.6 to 4.0 turns a minute for the whole station**, both ends together.
  - Shorewick: about 100 % busy, so not enough.
  - After round 34: about 70 %, wait about 30 s.
  - An end and a start at the same platform may cost MTR two dwells (unchecked), which would make it worse.
- **Passenger time:** a turning train spends about **45 s less** at the station: one dwell instead of dwell, hop
  and dwell. That also means fewer trains needed.
- **Space:** body +12 blocks wide. The fans lose their pockets: 88 blocks shorter an end, the station 176
  shorter.
- **MTR rules:** fit. A train may reverse at a platform it stops at; the crossing needs two-colour rails.
- **Build: high.**
  - A new kind of centre pair in `Railways`, `MtrRails`, `MtrStations` and `MtrShares`.
  - Worldgen: a centre island with two edges, platform numbers, the building and footbridge spans.

### 04 Turning loop at the far end (`04-turning-loop.png`)

Past the platforms the southbound track leaves the through track and touches the northbound track at node Q. It
swings out round a loop (radius 30, 60 km/h) and comes back into the northbound track at J, nearer the station.
The other end keeps a pocket for turns the other way.

- **Movements:** through; call and carry on; turn back from the loop's end with **no reversal** (two stops, as
  today); turn back from the other end in its pocket.
- **Conflicts:** Q. Every loop train holds it about 8 s, and northbound trains coming off the far line wait for
  it. Shorewick has none; at 3.73 loops a minute Q is about half busy. At a line's end there is nothing to cross.
- **Capacity:** the loop is ordinary track that trains follow round about 8 s apart, so **about 7 turns a
  minute**. Shorewick: 51 % busy, wait about 4 s; after round 34, 35 %. Platform to platform about 37 s.
- **Space:** fan length as today, but a bulge about 75 blocks out to one side over about 140 blocks (the inside
  of the loop is left to the land). A bigger radius looks better and needs more land.
- **MTR rules:** fit. There is no reversal; Q is a node of the northbound track with its four rails in one more
  colour.
- **Build: high.**
  - Station placement must keep the bulge clear of the city and highways: `placeThrough`, `clearOfHighways` and
    the reach.
  - A curved trackbed or viaduct off the station's straight frame.
  - `MtrRails`: the loop's arcs on MTR's 45° lattice, and Q.

### Also considered and set aside

- **Three or more pockets side by side:** each extra pocket adds crossings, n(n−1)/2 of them. Use 02's groups
  instead.
- **Side bays with a crossover over the through tracks** (the pre-round-32 turn-back platform): every turn crosses
  the other direction's track. That is what round 32 removed.
- **A flying (grade-separated) terminus beside the station:** conflict-free at any capacity, but a flyover needs
  about 8 blocks of climb (about 130 blocks of ramp each side), and its bays still cross each other in their own
  throat. Kept as the upper bound for a capital station.
- **A chord between Shorewick's NE and E lines:** it would remove most turns, but services would skip Shorewick.
  That is a network planning change, not a layout.

## 5. Comparison

| Layout | Reversing places an end | Hold per turn | Turns/min an end | Shorewick 3.73/min | After round 34, 2.53/min | Stops per turn | Crossings | Extra space | Build |
|---|---|---|---|---|---|---|---|---|---|
| 00 today, pocket 40 | 1 | 26.1 s | 2.3 | 162 %, grows | 110 %, grows | 2 | 0 | (544 long, 63 wide) | |
| 00+ round 34, pocket 80 | 1 | 20.4 s | 2.9 | 127 %, grows | 86 %, ~63 s | 2 | 0 | none | done (uncommitted) |
| **02 tandem pockets** | 2 (by platform) | 20.4 s | **5.9** | 71 % worst, ~25 s | ≤ 56 %, ≤ 13 s | 2 | **0** | +136 long at an end | medium |
| 04 turning loop | loop | 8.2 s headway | **7.3** | 51 %, ~4 s | 35 %, ~2 s | 2 | 1 (far line) | bulge ~75 × 140 | high |
| 01 twin pockets | 2 (by path search) | 21.5 s | 5.2 | 72 % worst, ~28 s | ≤ 61 %, ~17 s | 2 | 1 an end | +16 long an end | medium |
| 03 centre island | 2, shared by both ends | 28–31 s | 3.6–4.0 a station | ~100 % | ~70 %, ~30 s | **1** | 1 an end | +12 wide, 176 shorter | high |

Through trains (about 5 a minute each way, set by the line) are untouched in 00 to 02. 03 slows them whenever a
turning train waits on the through track. 04 slows only northbound trains from the far line, at Q.

## 6. Ranking and recommendation

1. **02 Tandem pockets, chosen by platform. Recommended.** It doubles the turns where they are needed with
   nothing crossing. Queues stay off the through tracks, and the steering comes from the platform choice CityWorld
   already makes, not from a path-search trick. The moves are the same as round 32's pocket, which the offline
   path check and the round 32 sweep have already proved. Build it only at ends where the plan has turns, with
   80-block pockets.
2. **04 Turning loop.** Most capacity, no reversing, simplest operation. The cost is land and worldgen work, and
   at a bypass station a crossing with the far line. Best for a line's end or where the land is open.
3. **01 Twin pockets.** The same capacity as 02 in a short fan. It depends on `MtrFastPath` steering (lost if it
   falls back to MTR's search) and on rails with two colours.
4. **03 Centre island.** The best for passengers (one stop, about 45 s saved per turn) and the shortest station,
   but the dwell sits inside the reversing block. It is not enough for Shorewick and holds up through trains while
   a train waits.

**Do these first, whatever the layout:**

- Finish round 34 (80 km/h pockets, no partway Intercity turns).
- Fix the platform share, so L47 does not share 8 and 1 with L25.

Even with both, Shorewick's single pocket is 86 % busy (mean wait about a minute), so the layout change is still
needed there.

## 7. Test plan for the finalists (02, 04, 01)

The same for each, on a headless dev server in the `mc1.21.1` worktree:

1. **Setup.**
   - A fresh world from a copy of BypassCity's `level.dat` (as rounds 32 and 33: `scratchpad/traintest.sh`
     with `LEVEL` set to the copy).
   - The candidate behind a setting or system property, so one jar runs all cases.
   - Kill the previous `runServer` by PID; never compile while it runs.
2. **Build.** `execute positioned 5700 0 6800 run cityworld trains build 6500` covers Shorewick and every station
   and depot its services use (Maplehaven, Springmouth, Westley, Silverham, Downtown, Eastbridge). Wait for
   `Finished building` and `depots without paths 0`.
3. **Run.** The world's headway (Locals about 67 s), then **20 minutes** from the first train at Shorewick.
4. **Measure.**
   - A dev-only tick listener, stripped before any real jar, logs every 2 s each MTR vehicle inside Shorewick's
     box (x 150–700, z 10400–11900) with its rail and speed. From it, per reversing place: entries a minute, block
     hold (entry to tail clear), and the queue at the block's edge. Also calls a minute per platform.
   - Every minute, from MTR's departures (`/mtr/api/map/departures`, as `mtrapi/dep.json`): the `deviation` of
     each Shorewick route.
   - CityWorld's train dump: held over 60 s, worst queue.
5. **Pass.**
   - Turns a minute through Shorewick keep up with demand.
   - The Shorewick routes' deviation grows by at most 30 s over the 20 minutes (today: 2 to 4 minutes every 10).
   - The 90th-percentile hold is under 30 s.
   - No train stands over 120 s in the station (deadlock).
   - No `FAILED` in the log; self-test PASS; `scripts/scan_jar.sh` proved on a positive first.
6. **Controls.**
   - **Today's layout (round 33):** lateness must grow, or the test is not measuring anything.
   - **Round 34 alone plus the platform-share fix:** shows how much the layout itself adds.

Per finalist:

- **02:**
  - Each Shorewick route's platforms are the planned pair (inner to inner, outer to outer).
  - Both pockets are used, and no inner route goes through A.
  - A second run with Shorewick's north end built single-pocket, to check that only ends with turns need the
    second pocket.
- **04:**
  - Loop entries a minute and the gap between loop trains.
  - Q's hold, and the wait of northbound trains from the south line. Give one service a path from the south to
    test it, because Shorewick has none.
  - The bulge's ground: clear of city and highways, bed drawn.
- **01:**
  - Both pockets used about half each with `MtrFastPath` on.
  - Then the same run with `-Dcityworld.mtrFastPath=false`. Every route should fall into one pocket, which
    documents the dependency.
  - X never holds two trains (the tick log shows no two vehicles on its four rails at once).

## How the drawings and numbers were made

These are scratch scripts, not kept in the repo. They are in the session scratchpad's `layouts/` folder:

- `current.py` draws 00 from Shorewick's saved rails. They were read with `dgraph_lib.py`/`mpk.py` (x 150–700, z
  10400–11900) and traced the way MTR runs them: a train leaves a node along its heading and reverses only on a
  turn-back rail.
- `candidates.py` draws 01 to 04 from generated geometry.
- `kin.py` and `capacity.py` hold the timing model and the table above.
- The traffic figures come from the scratchpad's `mtrapi/sr2.json` and `dep2.json` (MTR's route and departure
  data for BypassCity).
