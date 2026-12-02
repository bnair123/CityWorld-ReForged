"""Prepare and drive an isolated BypassCity sweep on Windows."""

import argparse
import gzip
import hashlib
import io
import json
import math
import os
from pathlib import Path
import re
import runpy
import shutil
import socket
import struct
import subprocess
import sys
import time
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PRISM = Path(os.environ["APPDATA"]) / "PrismLauncher"
ARCADIA = PRISM / "instances" / "Arcadia" / "minecraft"
WORLD = ARCADIA / "saves" / "BypassCity"
JAVA = Path("C:/Program Files/Eclipse Adoptium/jdk-21.0.11.10-hotspot/bin/java.exe")
NEO = "21.1.267"
NEO_PATH = Path("libraries/net/neoforged/neoforge") / NEO
INSTALLER = PRISM / NEO_PATH / f"neoforge-{NEO}-installer.jar"
WIN_ARGS = NEO_PATH / "win_args.txt"
MTR = "MTR-neoforge-4.1.0-beta.2+1.21.1.jar"
MTR_SHA = "ff2b753d03f2bcc000d053a9014e4250c8ba720daa9b69b6899fe7dc26be1efa"
GAME_PORT, WEB_PORT = 25611, 8890
API = f"http://localhost:{WEB_PORT}"
COLLECTOR = ROOT / "scripts/mtrnet/cli.py"
TREES = ("config", "defaultconfigs", "tacz", "resourcepacks")
DEFAULT_HEADWAYS = (67, 50, 40, 33, 29)
WORLD_SEED = -8455314940522461491
CAPACITY = "cities.transit.capacity."
TIMETABLE_MODE = "cities.transit.timetable.mode"
TIMETABLE_MODES = ("frequency", "clock_face")
SETTING_TAGS = {
    CAPACITY + "pocketTurnsPerMinute": (6, ">d"),
    CAPACITY + "fleetLimit": (1, ">b"),
    CAPACITY + "metroHeadway": (3, ">i"),
    TIMETABLE_MODE: (8, None),
}
# The clock-face plan: CityWorld reads cities.transit.timetable.planFile (default below) from the world's data/
# and writes its application record next to it (MtrTimetablePlan / MtrTimetableRecord).
TIMETABLE_FILE = "cityworld_mtr_timetable.json"
TIMETABLE_RECORD = "cityworld_mtr_timetable_applied.json"
TIMETABLE_KIND = "cityworld-mtr-timetable"
MTR_VERSION = "4.1.0-beta.2"
DAY_MS = 86_400_000
OVERWORLD_SETTINGS = ("Data", "WorldGenSettings", "dimensions", "minecraft:overworld", "generator", "settings")
SERVER_PROPERTIES = f"""level-name=BypassCity
level-type=cityworld:city
online-mode=false
server-ip=127.0.0.1
server-port={GAME_PORT}
enable-rcon=false
enable-query=false
white-list=true
enforce-whitelist=true
pause-when-empty-seconds=-1
max-tick-time=-1
"""


def frequency(seconds):
    # Java Math.round(200f / seconds), clamped as in MtrStations.frequencyFor.
    return max(1, min(48, (400 + seconds) // (2 * seconds)))


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def read_nbt():
    return runpy.run_path(str(ROOT / "scripts/region_dump.py"))["read_nbt"]


def setting(arg):
    key, sep, value = arg.partition("=")
    try:
        if not sep or key not in SETTING_TAGS:
            raise ValueError("unsupported setting")
        tag, _ = SETTING_TAGS[key]
        if tag == 8:
            value = json.loads(value) if value.startswith('"') else value
            if value not in TIMETABLE_MODES:
                raise ValueError(f"expected one of {', '.join(TIMETABLE_MODES)}")
            return key, value
        value = json.loads(value)
        valid = (type(value) is bool if tag == 1
                 else type(value) is int and 0 <= value <= 2_147_483_647 if tag == 3
                 else type(value) in (int, float) and 0 <= value and math.isfinite(value))
        if not valid:
            raise ValueError("value is outside the setting's range")
        return key, value
    except (ValueError, OverflowError) as error:
        raise argparse.ArgumentTypeError(f"{arg}: {error}") from error


def patch_settings(raw, settings):
    """Splice only the requested named tags, preserving every other NBT byte."""
    decode = read_nbt()
    for key, value in settings.items():
        spans = {}
        decode(io.BytesIO(raw), lambda path, tag, start, end: spans.__setitem__(path, (tag, start, end)))
        if spans.get(OVERWORLD_SETTINGS, (0,))[0] != 10:
            raise RuntimeError("BypassCity overworld has no inline CityWorld generator settings")
        path = OVERWORLD_SETTINGS + tuple(key.split("."))
        tag, fmt = SETTING_TAGS[key]

        def named(kind, name, payload):
            name = name.encode("ascii")
            return struct.pack(">BH", kind, len(name)) + name + payload

        if tag == 8:
            text = value.encode("ascii")
            payload = named(tag, path[-1], struct.pack(">H", len(text)) + text)
        else:
            payload = named(tag, path[-1], struct.pack(fmt, value))
        if path in spans:
            old_tag, start, end = spans[path]
            if old_tag == 10:
                raise RuntimeError(f"Expected a scalar NBT tag at {key}")
        else:
            parent = path[:-1]
            while parent not in spans:
                payload = named(10, parent[-1], payload + b"\0")
                parent = parent[:-1]
            parent_tag, _, parent_end = spans[parent]
            if parent_tag != 10:
                raise RuntimeError(f"Expected an NBT compound at {'.'.join(parent)}")
            start = end = parent_end - 1  # insert immediately before TAG_End
        raw = raw[:start] + payload + raw[end:]
    return raw


def load_plan(name):
    """A clock-face plan from scripts/mtrnet's timetable export, checked against the BypassCity clone it is for.

    CityWorld validates the plan fully against the live MTR world; this only refuses a plan for another world,
    MTR version or schema before it is copied.
    """
    path = Path(name).resolve()
    raw = path.read_bytes()
    if len(raw) > 8 << 20:
        raise RuntimeError(f"Timetable plan {path} is larger than CityWorld's 8 MiB limit")
    try:
        doc = json.loads(raw.decode("utf-8-sig"))
        world = doc["world"]
        cycle = doc["cycleMs"]
        valid = (doc["kind"] == TIMETABLE_KIND and doc["schemaVersion"] == 1
                 and world["seed"] == str(WORLD_SEED) and world["dimension"] == "minecraft:overworld"
                 and world["mtrVersion"] == MTR_VERSION and type(cycle) is int and 0 < cycle and DAY_MS % cycle == 0
                 and type(doc["services"]) is list and doc["services"] and doc.get("platformDwells", []) == [])
    except (UnicodeDecodeError, ValueError, KeyError, TypeError) as error:
        raise RuntimeError(f"Timetable plan {path} is not a CityWorld clock-face plan: {error}") from error
    if not valid:
        raise RuntimeError(f"Timetable plan {path} is not a schema 1 plan for BypassCity (seed {WORLD_SEED}, "
                           f"overworld, MTR {MTR_VERSION}) with a cycle dividing the day")
    return path, raw, doc


def snapshot_stamp():
    try:
        lock = (WORLD / "session.lock").read_bytes()
    except PermissionError as error:
        raise RuntimeError("BypassCity is locked. Save and quit Arcadia before copying.") from error
    except FileNotFoundError:
        lock = None
    level = (WORLD / "level.dat").read_bytes()
    nbt = read_nbt()(io.BytesIO(gzip.decompress(level)))
    data = nbt["Data"]
    if data["LevelName"] != "BypassCity" or data["WorldGenSettings"]["seed"] != WORLD_SEED:
        raise RuntimeError("Source save does not match the BypassCity name and seed")
    versions = {row["ModId"]: row["ModVersion"] for row in nbt["fml"]["LoadingModList"]}
    for mod, version in (("mtr", "4.1.0-beta.2"), ("neoforge", NEO)):
        if versions.get(mod) != version:
            raise RuntimeError(f"BypassCity lacks the expected saved {mod} version {version}")
    return lock, hashlib.sha256(level).hexdigest()


def inventory():
    entries = {}
    for line in (HERE / "arcadia-mods.tsv").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            action, name = line.split("\t")
            entries[name] = action
    return entries


def copy_tree(source, dest, *options):
    result = subprocess.run(["robocopy.exe", str(source), str(dest), "/E", "/XJ",
                             "/R:1", "/W:1", "/NP", "/NFL", "/NDL", *options])
    # First copy into an empty directory: 0 (empty input), 1 (copied).
    if result.returncode not in (0, 1):
        raise RuntimeError(f"Robocopy exit {result.returncode} for {source}")


def setup(run, args):
    entries = inventory()
    print(f"Setup {'dry run' if args.dry_run else 'plan'}\n  Destination: {run}")
    print(f"  World: {WORLD} -> BypassCity/ (whole tree except session.lock and junctions)")
    for tree in TREES:
        print(f"  Tree: {ARCADIA / tree} -> {tree}/")
    print(f"  Mod source: {ARCADIA / 'mods'}")
    for name, action in entries.items():
        print(f"    {action:8} {name}")
    if args.jar:
        print(f"  CityWorld jar: {Path(args.jar).resolve()} -> mods/")
    else:
        print(f"  Build: {ROOT / 'gradlew'} --no-daemon --max-workers=2 build; copy CityWorld jar -> mods/")
    for key, value in args.setting.items():
        print(f"  Clone level.dat: {key}={json.dumps(value)}")
    plan = None
    if args.timetable_plan:
        plan = load_plan(args.timetable_plan)
        print(f"  Timetable plan: {plan[0]} ({plan[2].get('name', '')}, cycle {plan[2]['cycleMs']} ms, "
              f"{len(plan[2]['services'])} services, sha256 {hashlib.sha256(plan[1]).hexdigest()}) "
              f"-> BypassCity/data/{TIMETABLE_FILE}")
    print(f"  Install: {INSTALLER} --installServer -> {run}")
    print(f"  Write server.properties (BypassCity, cityworld:city, offline, 127.0.0.1:{GAME_PORT}, no RCON)")
    print(f"  Set config/mtr.json server.webserverPort={WEB_PORT}; disable Create Track Map")
    print(f"  Write user_jvm_args.txt (-Xms1G -Xmx{args.heap} -Dcityworld.mtrTelemetry=10), eula.txt and .n1-clone.json")
    for path in (JAVA, INSTALLER, ROOT / "gradlew", COLLECTOR, WORLD / "level.dat", *(ARCADIA / tree for tree in TREES)):
        if not path.exists():
            raise RuntimeError(f"Required input is missing: {path}")
    source_mods = ARCADIA / "mods"
    actual = {p.name for p in source_mods.iterdir() if p.is_file() and p.name.endswith((".jar", ".jar.disabled"))}
    if actual != entries.keys():
        raise RuntimeError(f"Arcadia's mod filenames changed. Added: {sorted(actual - entries.keys())}. "
                           f"Missing: {sorted(entries.keys() - actual)}. Review arcadia-mods.tsv.")
    if digest(source_mods / MTR) != MTR_SHA:
        raise RuntimeError("Arcadia's MTR jar differs from the pinned beta.2 jar")
    print("  Preflight: source paths, Arcadia jar inventory and pinned MTR hash verified")
    if args.dry_run:
        return

    if not args.accept_eula:
        raise RuntimeError("Run with --accept-eula if you accept https://aka.ms/MinecraftEULA")
    snapshot_stamp()  # Fail before build/install if the game still has the source open.
    run.mkdir(parents=True)
    if args.jar:  # a jar built elsewhere (e.g. a clean worktree at a commit), so no build here
        jar = Path(args.jar).resolve()
    else:
        env = dict(os.environ, JAVA_HOME=JAVA.parent.parent.as_posix())
        subprocess.run([os.environ["N1_BASH"], "./gradlew", "--no-daemon", "--max-workers=2",
                        "build"], cwd=ROOT, env=env, check=True)
        props = dict(line.split("=", 1) for line in (ROOT / "gradle.properties").read_text().splitlines()
                     if "=" in line and not line.lstrip().startswith("#"))
        jar = ROOT / "build/libs" / f"cityworld-{props['mod_version']}+mc{props['minecraft_version']}.jar"
    if not jar.is_file():
        raise RuntimeError(f"Build did not produce {jar}")
    subprocess.run([str(JAVA), "-jar", str(INSTALLER), "--installServer"], cwd=run, check=True)
    if not (run / WIN_ARGS).is_file():
        raise RuntimeError(f"NeoForge installer did not produce {WIN_ARGS}")

    stamp = snapshot_stamp()
    copy_tree(WORLD, run / "BypassCity", "/XF", "session.lock")
    for tree in TREES:
        copy_tree(ARCADIA / tree, run / tree)
    if snapshot_stamp() != stamp or digest(run / "BypassCity/level.dat") != stamp[1]:
        raise RuntimeError("Source save changed during copying. Use a fresh --run-id with Arcadia closed.")
    level_dat = run / "BypassCity/level.dat"
    timetable = None
    if plan:
        data = run / "BypassCity/data"
        if data.resolve() != data:
            raise RuntimeError("Clone data/ resolves outside the expected path")
        for name in (TIMETABLE_FILE, TIMETABLE_RECORD):
            if (data / name).exists():
                raise RuntimeError(f"The source save already has data/{name}; clone a save without a timetable")
        data.mkdir(exist_ok=True)
        with (data / TIMETABLE_FILE).open("xb") as file:
            file.write(plan[1])
        sha = hashlib.sha256(plan[1]).hexdigest()
        if digest(data / TIMETABLE_FILE) != sha:
            raise RuntimeError("Copied timetable plan differs from its source")
        timetable = {"source": str(plan[0]), "sha256": sha, "name": plan[2].get("name", ""),
                     "cycle_ms": plan[2]["cycleMs"], "services": len(plan[2]["services"])}
    if args.setting:
        if level_dat.resolve() != level_dat:
            raise RuntimeError("Clone level.dat resolves outside the expected path")
        patched = patch_settings(gzip.decompress(level_dat.read_bytes()), args.setting)
        temporary = level_dat.with_suffix(".dat.n1-new")
        with temporary.open("xb") as file:
            file.write(gzip.compress(patched))
        temporary.replace(level_dat)
    (run / "mods").mkdir(exist_ok=True)
    for name, action in entries.items():
        if action == "copy":
            shutil.copy2(source_mods / name, run / "mods")
    shutil.copy2(jar, run / "mods")
    if digest(run / "mods" / MTR) != MTR_SHA:
        raise RuntimeError("Copied MTR jar differs from the pinned beta.2 jar")
    mtr_config = run / "config/mtr.json"
    config = json.loads(mtr_config.read_text(encoding="utf-8"))
    config["server"]["webserverPort"] = WEB_PORT
    mtr_config.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
    track_map = run / "config/create-track-map.json"
    config = json.loads(track_map.read_text(encoding="utf-8"))
    config["enable"] = False
    track_map.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")

    (run / "server.properties").write_text(SERVER_PROPERTIES, encoding="ascii")
    (run / "user_jvm_args.txt").write_text(
        f"-Xms1G\n-Xmx{args.heap}\n-Dcityworld.mtrTelemetry=10\n"
        "-Xlog:gc*:file=logs/n1-gc.log:time,uptime,level,tags:filecount=4,filesize=16M\n", encoding="ascii")
    (run / "eula.txt").write_text("eula=true\n", encoding="ascii")
    manifest = {"world_source": str(WORLD), "level_dat_sha256": digest(level_dat),
                "source_level_dat_sha256": stamp[1], "settings": args.setting, "neoforge": NEO, "mods": {p.name: digest(p) for p in sorted((run / "mods").glob("*.jar"))}}
    if timetable:
        manifest["timetable"] = timetable
    (run / ".n1-clone.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


def ensure_ports_free():
    for port in (GAME_PORT, WEB_PORT):
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                sock.bind(("0.0.0.0", port))
            except OSError as error:
                raise RuntimeError(f"TCP port {port} is already in use") from error


def map_ready():
    try:
        request = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with request.open(API + "/mtr/api/map/stations-and-routes?dimension=0", timeout=5) as res:
            data = json.load(res)["data"]
            return bool(data["stations"] and data["routes"])
    except (OSError, ValueError, KeyError, TypeError):
        return False


def send(server, command):
    server.stdin.write((command + "\n").encode("ascii"))
    server.stdin.flush()


def shutdown(server):
    if server.poll() is not None:
        return
    print(f"Sending stop to PID {server.pid}")
    try:
        send(server, "stop")
        server.wait(timeout=180)
    except (OSError, subprocess.TimeoutExpired, KeyboardInterrupt):
        print(f"Console shutdown failed or was interrupted. Terminating owned PID {server.pid}.", file=sys.stderr)
        if server.poll() is None:
            server.kill()
        server.wait()


def reset_headway(server, reader, log_until, override, headway, timeout, console):
    reader.seek(0, os.SEEK_END)
    send(server, f"cityworld trains headway {headway} reset")
    result = log_until(re.compile(rf"CityWorld: headway reset complete at {headway} s; (\d+) depot\(s\) cleared"
                                  r"|CityWorld: setting the headway failed|Could not set the headway"), timeout)
    if not result.group(1) or int(result.group(1)) == 0 or override.read_text().strip() != str(headway):
        raise RuntimeError(f"Headway command did not complete a full reset at {headway} s. See {console}")


def apply_timetable(server, reader, log_until, record_path, sha, timeout, console):
    """Ask CityWorld to (re)apply the cloned plan and wait until it reports the plan verified in MTR.

    CityWorld applies a clock_face plan by itself about 20 s after startup; the reload makes the runner's wait start
    after any --build (whose route updates reapply the plan) and gives a fresh verified or failed line to wait for.
    """
    reader.seek(0, os.SEEK_END)
    send(server, "cityworld trains timetable reload")
    result = log_until(re.compile(
        r"CityWorld: clock-face timetable (?P<hash>[0-9a-f]{12}) verified: (?P<depots>\d+) depot\(s\), "
        r"(?P<slots>\d+) departure\(s\) a day allocated \((?P<how>.*)\)"
        r"|CityWorld: clock-face timetable(?: not applied| [0-9a-f]{12} failed readback| readback failed| undone"
        r"|: MTR did not answer)|CityWorld: the clock-face timetable is off|Could not reload the timetable"),
        timeout)
    if result.group("hash") != sha[:12]:
        raise RuntimeError(f"Clock-face plan {sha[:12]} was not verified: {result.group(0).strip()}. See {console}")
    record = json.loads(record_path.read_text(encoding="utf-8"))
    depots = [dict(depot_id=d["depotId"], service=d["serviceId"], slots=d["slots"], allocated=d["allocated"])
              for d in record["depots"]]
    if (record["state"] != "verified" or record["planSha256"] != sha or len(depots) != int(result.group("depots"))
            or sum(d["slots"] for d in depots) != int(result.group("slots"))
            or any(not 0 <= d["allocated"] <= d["slots"] for d in depots)):
        raise RuntimeError(f"{record_path.name} does not record plan {sha[:12]} as verified. See {console}")
    # Departures no siding took are ones the fleet cannot cover: kept in the steps log, not an error.
    planned = int(result.group("slots"))
    allocated = sum(d["allocated"] for d in depots)
    print(f"Clock-face plan {sha[:12]} verified: {len(depots)} depots, {planned} departures a day, "
          f"{allocated} with a train ({result.group('how')})")
    return dict(applied=result.group("how"), depots=depots, planned=planned, allocated=allocated)


def sweep(run, args, steps):
    world = run / "BypassCity"
    logs = run / "logs"
    console = logs / "n1-console.log"
    telemetry = logs / "cityworld-mtr-telemetry.jsonl"
    override = world / "data/cityworld_mtr_headway.txt"
    stop = run / "stop.request"
    pid_file = run / "server.pid"
    clock_face = not steps
    count = 1 if clock_face else len(steps)
    minutes = count * args.minutes + count * args.command_timeout / 60 + 2
    if clock_face:
        minutes += args.timetable_timeout / 60
    collect = [sys.executable, "-I", "-u", str(COLLECTOR), "collect", "--api", f"n1={API}",
               "--dump", f"n1={logs / 'cityworld-mtr-trains.txt'}", "--minutes", str(minutes),
               "--every", str(args.every), "--out", str(run / "collector")]
    command = [str(JAVA), "@user_jvm_args.txt", f"@{WIN_ARGS.as_posix()}", "--nogui"]
    print(f"Run {'dry run' if args.dry_run else 'plan'}\n  Launch: {subprocess.list2cmdline(command)}")
    print(f"  PID: {pid_file}\n  Wait for Done, MTR routes, and telemetry")
    print(f"  Collector: {subprocess.list2cmdline(collect)}")
    for headway, rate in steps:
        print(f"  cityworld trains headway {headway} reset -> Local frequency {rate}, hold {args.minutes:g} min")
    if clock_face:
        print(f"  cityworld trains timetable reload -> wait for the cloned plan's 'clock-face timetable <sha12> "
              f"verified' line and {TIMETABLE_RECORD}, then hold {args.minutes:g} min (one step, no headway command)")
    print(f"  Steps: {run / 'n1-steps.jsonl'}\n  Shutdown: send stop to owned console")
    if args.dry_run:
        return

    manifest = json.loads((run / ".n1-clone.json").read_text(encoding="utf-8"))
    settings = manifest.get("settings", {})
    right_sized = any(settings.get(CAPACITY + key) for key in ("fleetLimit", "pocketTurnsPerMinute", "metroHeadway"))
    timetable = manifest.get("timetable")
    plan_file = world / "data" / TIMETABLE_FILE
    record_file = world / "data" / TIMETABLE_RECORD
    if clock_face != bool(timetable) or (timetable and (
            settings.get(TIMETABLE_MODE) != "clock_face" or not plan_file.is_file() or record_file.exists()
            or digest(plan_file) != timetable["sha256"])):
        raise RuntimeError("The clone's timetable plan, mode or record is not as setup left it. Use a fresh --run-id.")
    safe_world = world.resolve() == world and (world / "level.dat").resolve() == world / "level.dat"
    if (not safe_world or not (world / "mtr/minecraft/overworld/depots").is_dir()
            or digest(world / "level.dat") != manifest["level_dat_sha256"]):
        raise RuntimeError("Run directory does not contain the untouched N1 clone")
    if ({p.name: digest(p) for p in (run / "mods").glob("*.jar")} != manifest["mods"]
            or manifest["mods"].get(MTR) != MTR_SHA or manifest["neoforge"] != NEO
            or (run / "server.properties").read_text() != SERVER_PROPERTIES
            or json.loads((run / "config/mtr.json").read_text(encoding="utf-8"))["server"]["webserverPort"] != WEB_PORT):
        raise RuntimeError("Prepared mods or server configuration changed. Use a fresh --run-id.")
    ensure_ports_free()
    # Exclusive create protects the snapshot and its log filenames against concurrent/repeated starts.
    with (run / ".started").open("x"):
        pass
    logs.mkdir(exist_ok=True)
    print(f"Waiting for startup. Follow {console}")

    with console.open("xb") as output, console.open("rb") as reader:
        server = subprocess.Popen(command, cwd=run, stdin=subprocess.PIPE, stdout=output,
                                  stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NEW_PROCESS_GROUP)
        collector = None

        def check():
            if stop.exists():
                raise KeyboardInterrupt
            if server.poll() is not None:
                raise RuntimeError(f"Server exited {server.returncode}. See {console}")
            if collector is not None and collector.poll() is not None:
                raise RuntimeError(f"Collector exited {collector.returncode}. See {logs / 'n1-collector.log'}")

        def log_until(pattern, timeout):
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                check()
                offset = reader.tell()
                line = reader.readline()
                if not line.endswith(b"\n"):
                    reader.seek(offset)
                    time.sleep(0.25)
                    continue
                match = pattern.search(line.decode("utf-8", errors="replace"))
                if match:
                    return match
            raise RuntimeError(f"Timed out waiting for {pattern.pattern}. See {console}")

        try:
            pid_file.write_text(f"{server.pid}\n", encoding="ascii")
            log_until(re.compile(r"Done \([\d.]+s\)! For help"), args.startup_timeout)
            deadline = time.monotonic() + args.command_timeout
            while True:
                check()
                if telemetry.is_file() and map_ready():
                    break
                if time.monotonic() >= deadline:
                    raise RuntimeError(f"MTR map/CityWorld telemetry did not become ready. See {console}")
                time.sleep(1)
            if args.build:
                # A headless clone has no player, so CityWorld never revisits its depots: a new build's route
                # revision (e.g. round 34's) reaches the world only through an explicit build of the area.
                reader.seek(0, os.SEEK_END)
                started = time.time_ns() // 1_000_000
                at = f"execute positioned {args.build_at[0]} 0 {args.build_at[1]} run " if args.build_at else ""
                send(server, f"{at}cityworld trains build {args.build}")
                planned = log_until(re.compile(r"CityWorld: building trains within .*?: (\d+) station\(s\), (\d+) depot\(s\) planned"
                                               r"|Could not start the build"), args.build_timeout)
                if not planned.group(1):
                    raise RuntimeError(f"Build command failed. See {console}")
                print(f"Building trains within {args.build}: {planned.group(1)} stations, {planned.group(2)} depots planned")
                finished = True
                try:
                    log_until(re.compile(r"CityWorld: Finished building trains"), args.build_timeout)
                except RuntimeError as error:
                    if not str(error).startswith("Timed out"):
                        raise
                    finished = False  # measure what was built; n1-build.json records the shortfall
                    print(f"Build still waiting after {args.build_timeout} s; continuing (see the build status lines)")
                (run / "n1-build.json").write_text(json.dumps(dict(
                    radius=args.build, at=args.build_at, finished=finished,
                    stations=int(planned.group(1)), depots=int(planned.group(2)),
                    start_wall_ms=started, end_wall_ms=time.time_ns() // 1_000_000)) + "\n", encoding="utf-8")
                print(f"Build finished after {(time.time_ns() // 1_000_000 - started) / 60000:.1f} min")
            if args.replan:
                # A build gives some platforms new ids, so a plan exported from another build never verifies.
                # Re-plan against this clone's own saved MTR data and swap the plan in before the reload.
                reader.seek(0, os.SEEK_END)
                send(server, "save-all flush")
                log_until(re.compile(r"Saved the game"), args.command_timeout)
                out = run / "replan"
                out.mkdir(exist_ok=True)
                request = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                with request.open(API + "/mtr/api/map/stations-and-routes?dimension=0", timeout=60) as res:
                    (out / "routes.json").write_bytes(res.read())
                python = [sys.executable, "-I", str(COLLECTOR)]
                subprocess.run(python + ["plan", "--save", str(world / "mtr/minecraft/overworld"),
                                         "--api", str(out / "routes.json"), "--scenarios", args.replan[0],
                                         "--out", str(out)], check=True, cwd=COLLECTOR.parent)
                subprocess.run(python + ["timetable", "--plan", str(out / "plan.json"), "--variant", args.replan[1],
                                         "--routes", str(out / "routes.json"), "--seed", str(WORLD_SEED),
                                         "--out", str(out / "timetable.json")], check=True, cwd=COLLECTOR.parent)
                fresh = load_plan(str(out / "timetable.json"))
                plan_file.write_bytes(fresh[1])
                timetable = dict(timetable, source=str(out / "timetable.json"),
                                 sha256=hashlib.sha256(fresh[1]).hexdigest(), name=fresh[2].get("name", ""),
                                 cycle_ms=fresh[2]["cycleMs"], services=len(fresh[2]["services"]))
                (run / "n1-replan.json").write_text(json.dumps(timetable) + "\n", encoding="utf-8")
                print(f"Re-planned against this build: plan {timetable['sha256'][:12]}, "
                      f"{timetable['services']} services")
            with (logs / "n1-collector.log").open("x") as output_collect:
                env = dict(os.environ, no_proxy="localhost,127.0.0.1")
                collector = subprocess.Popen(collect, cwd=run, stdout=output_collect, stderr=subprocess.STDOUT,
                                             creationflags=subprocess.CREATE_NEW_PROCESS_GROUP, env=env)
            with (run / "n1-steps.jsonl").open("x", encoding="utf-8") as step_log:
                if clock_face:
                    check()
                    applied = apply_timetable(server, reader, log_until, record_file, timetable["sha256"],
                                              args.timetable_timeout, console)
                    start = time.time_ns() // 1_000_000
                    print(f"Holding the clock-face plan for {args.minutes:g} min")
                    deadline = time.monotonic() + args.minutes * 60
                    try:
                        while time.monotonic() < deadline:
                            check()
                            time.sleep(max(0, min(1, deadline - time.monotonic())))
                        check()
                    finally:
                        step_log.write(json.dumps(dict(
                            mode="clock_face", plan_sha256=timetable["sha256"], plan_name=timetable["name"],
                            cycle_ms=timetable["cycle_ms"], headway=None, frequency=None, right_sized=right_sized,
                            **applied, start_wall_ms=start, end_wall_ms=time.time_ns() // 1_000_000)) + "\n")
                        step_log.flush()
                for headway, rate in steps:
                    check()
                    reset_headway(server, reader, log_until, override, headway, args.command_timeout, console)
                    start = time.time_ns() // 1_000_000
                    print(f"Holding {headway} s (frequency {rate}) for {args.minutes:g} min")
                    deadline = time.monotonic() + args.minutes * 60
                    try:
                        while time.monotonic() < deadline:
                            check()
                            time.sleep(max(0, min(1, deadline - time.monotonic())))
                        check()
                    finally:
                        step_log.write(json.dumps(dict(mode="frequency", headway=headway, frequency=rate,
                                                       right_sized=right_sized,
                                                       start_wall_ms=start, end_wall_ms=time.time_ns() // 1_000_000)) + "\n")
                        step_log.flush()
            print("The clock-face step finished" if clock_face else "All headway steps finished")
        finally:
            try:
                if collector is not None and collector.poll() is None:
                    collector.terminate()
                    collector.wait()
            finally:
                shutdown(server)
                server.stdin.close()
                pid_file.unlink(missing_ok=True)
    if server.returncode != 0:
        raise RuntimeError(f"Server shutdown exited {server.returncode}. See {console}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("setup", "run"))
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--accept-eula", action="store_true", help="accept the Minecraft EULA on first setup")
    parser.add_argument("--run-id", default="n1", help="single directory name under the checkout's ignored run/")
    parser.add_argument("--heap", default="4G", help="server max heap at setup, e.g. 4G")
    parser.add_argument("--headways", type=int, nargs="+",
                        help=f"Local headway steps in seconds (default {' '.join(map(str, DEFAULT_HEADWAYS))})")
    parser.add_argument("--minutes", type=float, default=25, help="hold minutes per step")
    parser.add_argument("--startup-timeout", type=int, default=1200, help="seconds to Minecraft Done")
    parser.add_argument("--command-timeout", type=int, default=180, help="seconds for MTR readiness or reset")
    parser.add_argument("--jar", help="use this CityWorld jar instead of building the checkout")
    parser.add_argument("--setting", action="append", default=[], type=setting,
                        metavar="PATH=VALUE", help="set a cities.transit.capacity value on a fresh clone (repeatable)")
    parser.add_argument("--every", type=int, default=30, help="collector poll seconds")
    parser.add_argument("--build", type=int, metavar="RADIUS",
                        help="first run /cityworld trains build RADIUS round spawn and wait until it finishes, so the jar's "
                             "route revision reaches the headless clone")
    parser.add_argument("--build-timeout", type=int, default=5400, help="seconds for --build to finish")
    parser.add_argument("--timetable-plan", metavar="PATH",
                        help="fresh clone only: copy this clock-face plan (scripts/mtrnet timetable) into the clone's "
                             f"data/{TIMETABLE_FILE}, set {TIMETABLE_MODE}=clock_face, and run one step of --minutes "
                             "instead of headway steps")
    parser.add_argument("--replan", nargs=2, metavar=("SCENARIOS", "VARIANT"),
                        help="with --timetable-plan and --build: after the build, re-plan this scripts/mtrnet scenario "
                             "variant against the clone's own MTR save and apply that plan instead")
    parser.add_argument("--timetable-timeout", type=int, default=1500,
                        help="seconds for CityWorld to verify the clock-face plan in MTR")
    parser.add_argument("--build-at", type=int, nargs=2, metavar=("X", "Z"),
                        help="centre of the --build square (default: world spawn)")
    parser.add_argument("--stop", action="store_true", help="request graceful shutdown of this run from another shell")
    args = parser.parse_args()
    args.setting = dict(args.setting)
    if not re.fullmatch(r"n1(?:-[a-zA-Z0-9_-]+)?", args.run_id):
        parser.error("--run-id must be n1 or start with n1- and contain only letters, digits, underscores and hyphens")
    if not re.fullmatch(r"[1-9]\d*G", args.heap):
        parser.error("--heap must be a positive whole number of GiB, e.g. 4G")
    run = ROOT / "run" / args.run_id
    if run.resolve() != run:
        parser.error(f"run directory must stay inside the checkout: {run}")
    cloned = (run / ".n1-clone.json").is_file()
    if args.timetable_plan:
        if cloned or args.stop:
            parser.error("--timetable-plan requires a fresh clone and cannot be combined with --stop")
        if TIMETABLE_MODE in args.setting:
            parser.error(f"--timetable-plan sets {TIMETABLE_MODE} itself")
        args.setting[TIMETABLE_MODE] = "clock_face"
    clock_face = bool(args.timetable_plan or args.setting.get(TIMETABLE_MODE) == "clock_face"
                      or cloned and json.loads((run / ".n1-clone.json").read_text(encoding="utf-8")).get("timetable"))
    if args.replan and not (args.timetable_plan and args.build):
        parser.error("--replan needs --timetable-plan (the clone's initial plan) and --build")
    if args.setting.get(TIMETABLE_MODE) == "clock_face" and not args.timetable_plan:
        parser.error(f"{TIMETABLE_MODE}=clock_face needs a plan: use --timetable-plan PATH")
    if clock_face and args.headways:
        parser.error("a clock-face run has one step of --minutes; drop --headways")
    headways = [] if clock_face else args.headways or list(DEFAULT_HEADWAYS)
    if (not math.isfinite(args.minutes)
            or min(args.minutes, args.startup_timeout, args.command_timeout, args.timetable_timeout, *headways) <= 0):
        parser.error("headways, duration, and timeouts must be positive")
    steps = [(h, frequency(h)) for h in headways]
    if len({rate for _, rate in steps}) != len(steps):
        parser.error(f"use headways that map to distinct frequencies, got {steps}")
    if args.setting and (cloned or args.stop):
        parser.error("--setting requires a fresh clone and cannot be combined with --stop")
    if args.stop:
        if args.action != "run" or args.dry_run or not (run / "server.pid").is_file():
            parser.error("--stop requires a running N1 server with the same --run-id")
        (run / "stop.request").touch()
        print(f"Requested shutdown via {run / 'stop.request'}")
        return
    if args.action == "setup" or not (run / ".n1-clone.json").is_file():
        setup(run, args)
    if args.action == "run":
        sweep(run, args, steps)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("N1 interrupted. See the run directory for partial data.")
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"N1: {error}")
