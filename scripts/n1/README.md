# N1 BypassCity headway sweep

Save and quit Arcadia, then run this in Git Bash once there is at least **6–8 GiB of free RAM** and **20 GiB of free disk**. The first run can need network access for Gradle and the NeoForge installer. The command assumes you accept the [Minecraft EULA](https://aka.ms/MinecraftEULA).

```bash
cd ~/Documents/CityWorld-ReForged-worktrees/netmeasure
bash scripts/n1/run.sh --accept-eula
```

This builds the branch's CityWorld jar with the specified JDK 21 and Gradle wrapper, installs NeoForge **21.1.267** using Prism's cached installer, clones the save, then runs the sweep. Gradle exits before Java starts the measurement server. Git Bash and Windows Python **3.11+** are required. Setup and output live under the checkout's ignored `run/n1/`. Leave Arcadia closed during copying. Setup checks the source lock read-only, checks the level metadata before and after the copy, and excludes `session.lock`.

```bash
# Read-only preview of the copy and launch plan
bash scripts/n1/setup.sh --dry-run
bash scripts/n1/run.sh --dry-run

# Optional split between preparing and starting
bash scripts/n1/setup.sh --accept-eula
bash scripts/n1/run.sh

# Fresh clone with a single short smoke point
bash scripts/n1/run.sh --accept-eula --run-id n1-smoke --headways 67 --minutes 2
```

Each run ID gets one launch, so a failed or completed run retains its evidence. Use a new `--run-id n1-<name>` to retry. For an orderly abort, run `bash scripts/n1/run.sh --stop` from a second Git Bash in this checkout. Include the same `--run-id` if you set one. This requests a console `stop` from the owning process. Ctrl+C also requests cleanup when the terminal delivers it to Python. During the build or copy before a server PID exists, Ctrl+C cancels setup. If the console fails to stop within three minutes, the runner terminates only the Java process it started.

## Timing and ports

The defaults are **67, 50, 40, 33, and 29 seconds**, with Local frequencies **3, 4, 5, 6, and 7**. CityWorld clamps the rounded value of `200 / headway` to 1–48. Both 67 and 60 round to 3. Each point holds for **25 minutes** by default. Use the first 10 minutes for warm-up, the next two 5-minute windows for comparison, and the final 5 minutes as extra observation. The five holds take **2 h 5 min** plus build, install, copy, startup, and resets. Increase `--minutes` when the measured duties need longer warm-up or observation.

The game binds to **127.0.0.1:25611** with an empty whitelist, offline mode, and RCON and query disabled. MTR serves **8890** via `config/mtr.json` → `server.webserverPort`. The pinned MTR version binds its web map to all interfaces, so keep that port off any forwarded or publicly accessible interface. Arcadia uses 8888 and the other dev server uses 25599 and 8889. The copied configuration disables Create Track Map, which uses port 3876 in Arcadia. Create Railways Navigator's separate web API is already disabled in the source config.

The save measured **12,809,453,275 bytes (11.93 GiB, 43,297 files)** on 2026-12-01, including 11.03 GiB of overworld region files and about 25 MiB of MTR data. Only loaded chunks, mod registries, and active simulation need heap. Start at `-Xms1G -Xmx4G` for the Arcadia server mod set and the full MTR network. The available-RAM estimate leaves space for JVM-native allocations, filesystem cache, and the collector. Use `--heap 6G` on a fresh run ID if the GC log or an out-of-memory error calls for a larger heap and the host has enough free RAM. The on-disk size does not establish a measured heap requirement.

## Compatibility

[arcadia-mods.tsv](arcadia-mods.tsv) lists every Arcadia mod filename and its action as of the inspection. The Git worktree's `build.gradle` supplies NeoForge **21.1.251** and a compile-only JourneyMap API. Its `localRuntime` configuration has no dependencies, including MTR. The standalone server uses Arcadia's loader and fresh CityWorld build so it can pipe directly to the Java console. Both `level.dat` and `level.dat_old` record MTR **4.1.0-beta.2** and NeoForge **21.1.267**. Setup checks the copied `MTR-neoforge-4.1.0-beta.2+1.21.1.jar` against the inspected SHA-256.

- The save has an empty `datapacks/` and enables `create:dynamic_data`, `tacz_resources`, `vanilla`, `mod_data`, `fabric`, and `create_dragons_plus:runtime`. The standalone setup keeps content and dependency mods, including Create and its addons, Sable/Aeronautics, the Macaw's set, CityWorld's palette and zoo addons, and Forgeified Fabric API with Connector. It copies Arcadia's configs, TaCZ data and the two MTR visual resource packs. MTR stores each siding's vehicle IDs and physical car dimensions in the cloned network. The resource packs are retained as reference for those IDs, including the custom ICNG consist.
- `level.dat` contains the vanilla dimension keys plus `cityworld:city`, using CityWorld's generator in all four and its `cityworld:ruined_nether` dimension type in the Nether. The saved world generation settings govern the clone. The `level-type` property matches the saved CityWorld generator family.
- `--setting PATH=VALUE` is repeatable on a fresh clone, for `cities.transit.capacity.pocketTurnsPerMinute`,
  `cities.transit.capacity.fleetLimit` and `cities.transit.capacity.metroHeadway`. Setup patches the verified
  clone's inline overworld settings in `level.dat` and records its new hash. Later `run` invocations use the
  same `--run-id` without passing `--setting` again.
- `--timetable-plan PATH` (fresh clone only) runs a clock-face plan from `scripts/mtrnet` (`cli.py timetable`)
  instead of headway steps. Setup checks that the plan is schema 1 for BypassCity's seed, the overworld and MTR
  4.1.0-beta.2. It copies the plan to the clone's `data/cityworld_mtr_timetable.json` and sets
  `cities.transit.timetable.mode=clock_face` the way `--setting` does. The run then waits for readiness and any
  `--build`, and sends `cityworld trains timetable reload`. It waits up to `--timetable-timeout` seconds (default
  1500) for `CityWorld: clock-face timetable <sha12> verified` and for a fully allocated
  `data/cityworld_mtr_timetable_applied.json`. Then it holds one step of `--minutes`. A failed or mismatched apply
  stops the run. `--headways` cannot be combined with it.

  ```bash
  bash scripts/n1/run.sh --accept-eula --run-id n1-clockface-200 --build 1500 --minutes 40 \
    --timetable-plan ~/Documents/CityWorld-mtrnet-data/2026-12-01/plan/timetable-retain-200.json
  ```
- NeoForge 1.21.1's save mod-list mismatch check warns about missing mods. Separately, missing block, entity and item identifiers can leave chunks with air, skipped entities or lost items when they load. Missing referenced worldgen registry entries can prevent startup. Missing enabled packs can warn and be skipped if the remaining data still decodes. Required mod dependencies are checked at loader startup. A bare dev server could therefore lose content even if it reaches `Done`. [NeoForge 1.21.1 mismatch check](https://raw.githubusercontent.com/neoforged/NeoForge/1.21.1/src/main/java/net/neoforged/neoforge/common/CommonHooks.java)
- The omitted jars are rendering, UI, input and client audio mods, plus Distant Horizons' optional LOD service. Its database remains in the clone. Inspection found no required dependency from retained top-level manifests on those omissions. The disabled Arcadia jars stay out. The retained set is a dedicated-server candidate based on static inspection. Dedicated-side mixins, embedded dependencies and mod-specific startup behavior still need the smoke run.

## Outputs and interpretation

- `.n1-clone.json` records the source snapshot and SHA-256 of every installed mod. `server.pid` identifies the active server and is removed after shutdown.
- `logs/n1-console.log`, `logs/n1-collector.log`, and `logs/n1-gc.log` capture startup, the reset messages, sampling and GC.
- `n1-steps.jsonl` holds one row per entered point with `mode` (`frequency`), `headway`, nominal Local `frequency`, `start_wall_ms`, and `end_wall_ms`. A clock-face run writes one row with `mode` `clock_face`, `plan_sha256`, `plan_name`, `cycle_ms`, `applied` (`already applied` or how many depots changed) and `depots` (each depot's `slots` a day and the `allocated` MTR confirmed). `cli.py sweep --steps` refuses that row until the slot-aware analyzer exists. Use `--whole` for now. The runner waits for Minecraft `Done`, the MTR map to report stations and routes, and the first telemetry file. Each point sends `cityworld trains headway <seconds> reset`. It starts the hold once CityWorld has verified the timetable in MTR and confirmed the full depot clear, and the persisted headway matches. Verify realized frequencies and dispatches in the logs and measurements. A shortened final row after abort is partial.
- `collector/n1/` contains the MTR web-map snapshots, CityWorld train dumps and `series.jsonl`. The runner also retains `logs/cityworld-mtr-telemetry*.jsonl`, including rotations. Telemetry runs every 10 ticks, about 0.5 seconds at 20 TPS.

This is a stepped production-policy run on one snapshot. CityWorld clears the trains at each point and also changes the IC/ICE and applicable metro schedules. Use fresh clones with `--headways <one value>` to confirm a boundary on independent starts, and evaluate with telemetry and the two analysis windows. The built-in `cityworld trains sweep` heuristic does not determine acceptance.
