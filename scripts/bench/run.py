# SPDX-License-Identifier: GPL-3.0-only
"""Launch one standalone NeoForge server with a private fixture world and console pipe."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import time
import uuid
import zipfile

from topology import FixtureError, check

ROOT = Path(__file__).resolve().parents[2]
FIXTURES = Path(__file__).with_name("fixtures")
REPORT = "cityworld-mtr-bench.json"
MTR_JAR = "MTR-neoforge-4.1.0-beta.2+1.21.1.jar"
SAMPLE_TICKS = 5
PILOT_S, LEAD_S, DRAIN_S = 360, 45, 60
GAME_PORT, WEB_PORT = 25621, 8891


def manifest(path):
    spec = json.loads(path.read_text(encoding="utf-8"))
    if "base" not in spec:
        return spec
    base = Path(spec.pop("base"))
    if base.name != str(base):
        raise ValueError("fixture base must be in the same directory")
    common = json.loads((path.parent / base).read_text(encoding="utf-8"))
    if "base" in common:
        raise ValueError("fixture base must be a complete manifest")
    result = common | spec
    pocket = next(rail for rail in result["rails"] if rail["name"] == result["gates"]["reversal"])
    pocket.update(speed=result["speedKmh"], back=result["speedKmh"],
                  platform=result["variant"] == "terminal")
    return result


def parse():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", help="fixture name in scripts/bench/fixtures, or path to a JSON manifest")
    parser.add_argument("--points", help="comma-separated point IDs")
    parser.add_argument("--rates", help="replace uniform points with comma-separated rates")
    parser.add_argument("--offset-seconds", type=float, default=0, help="shift first departure for a repeat trial")
    parser.add_argument("--fleet-spare", type=int, help="spare trains per siding for a sensitivity trial")
    parser.add_argument("--neoforge", type=Path, default=ROOT / "build/bench-neoforge",
                        help="standalone NeoForge 21.1 server installation with its libraries directory")
    parser.add_argument("--neoforge-version", default="21.1.267", help="NeoForge version installed in --neoforge")
    parser.add_argument("--mtr", type=Path, default=ROOT / "build/bench-deps" / MTR_JAR)
    parser.add_argument("--jar", type=Path, help="CityWorld jar (defaults to the unique jar in build/libs)")
    parser.add_argument("--java", default=os.environ.get("JAVA_HOME"), help="JDK path or Java executable")
    parser.add_argument("--runs", type=Path, default=ROOT / "build/bench-runs")
    parser.add_argument("--timeout", type=int, help="server deadline in seconds")
    parser.add_argument("--accept-eula", action="store_true", help="write eula=true in this run only")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--port-offset", type=int, default=0,
                        help="add this to the game and MTR ports, so several benches can run side by side")
    return parser.parse_args()


def selected_fixture(args):
    path = Path(args.fixture)
    if not path.is_file():
        path = FIXTURES / f"{args.fixture.removesuffix('.json')}.json"
    spec = manifest(path)
    if args.rates:
        if args.points or any("cycleMs" in point for point in spec["points"]):
            raise ValueError("--rates is for uniform trials and cannot be combined with --points")
        rates = [float(item) for item in args.rates.split(",")]
        if len(set(rates)) != len(rates) or any(not 0.25 <= rate <= 20 for rate in rates):
            raise ValueError("use distinct rates from 0.25 to 20")
        spec["points"] = [dict(id=f"uniform-{rate:g}", turnsPerMin=rate) for rate in rates]
    if args.points:
        names = args.points.split(",")
        by_id = {point["id"]: point for point in spec["points"]}
        spec["points"] = [by_id[name] for name in names]
    if not spec["points"]:
        raise ValueError("empty sweep")
    if not 0 <= args.offset_seconds < 600:
        raise ValueError("offset must be in [0, 600) seconds")
    if args.offset_seconds:
        for point in spec["points"]:
            point["offsetMs"] = round(args.offset_seconds * 1000)
    if args.fleet_spare is not None:
        if not 2 <= args.fleet_spare <= 100:
            raise ValueError("fleet spare must be from 2 through 100")
        spec["timing"]["fleetSpare"] = args.fleet_spare
    return spec


def estimate(spec, findings):
    """Wall time from the bench's schedule (MtrBench.sweep), with duty guessed from the modelled path plus calls."""
    calls = max(len(route["platforms"]) for route in spec["routes"])
    duty = max(item["dutyS"] for item in findings) + 10 * calls + 20
    timing = spec["timing"]
    warmup = max(300, timing["warmupMs"] / 1000, 2 * duty)
    window = max(300, timing["windowMs"] / 1000)
    point = LEAD_S + 40 + warmup + 2 * window + duty + DRAIN_S
    pilot = len(spec["depots"]) * PILOT_S
    return pilot, point, pilot + len(spec["points"]) * point


def check_port(port):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", port))


def link_or_copy(src, dst):
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def inputs(args):
    version = args.neoforge_version  # Arcadia's server version; the dev build's 21.1.251 has no cached installer
    platform = "win" if os.name == "nt" else "unix"
    argfile = Path(f"libraries/net/neoforged/neoforge/{version}/{platform}_args.txt")
    jars = ([args.jar] if args.jar else
            [p for p in (ROOT / "build/libs").glob("cityworld-*.jar")
             if not p.name.endswith(("-sources.jar", "-javadoc.jar"))])
    java = Path(args.java) if args.java else Path("java")
    if java.is_dir():
        java = (java / "bin" / ("java.exe" if os.name == "nt" else "java")).resolve()
    return version, argfile, jars, str(java)


def await_report(process, report, run_id, timeout):
    deadline = time.monotonic() + timeout
    previous = None
    while True:
        if report.exists():
            state = json.loads(report.read_text(encoding="utf-8"))
            if state["runId"] != run_id:
                raise ValueError("unexpected report run ID")
            current = state["status"], len(state["points"])
            if current != previous:
                print(f"Bench {current[0]}, {current[1]} points started", flush=True)
                previous = current
            if state["status"] in ("done", "failed"):
                if state["status"] == "failed":
                    print(state.get("failure", "fixture failed"), flush=True)
                return int(state["status"] == "failed")
        if process.poll() is not None:
            print(f"Server exited before the final bench report (code {process.returncode})", flush=True)
            return 1
        if time.monotonic() >= deadline:
            print(f"Timed out after {timeout}s", flush=True)
            return 124
        time.sleep(2)


def stop(process):
    if process.poll() is None:
        try:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
        except OSError:
            pass
        try:
            process.wait(timeout=60)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
    process.stdin.close()


def archive(run):
    with zipfile.ZipFile(run / "bench-results.zip", "w", zipfile.ZIP_DEFLATED, allowZip64=True) as output:
        evidence = [run / "manifest.json", run / "bench-artifacts.json", run / "console.log",
                    run / "logs" / REPORT, *sorted((run / "logs").glob("cityworld-mtr-telemetry*.jsonl"))]
        for path in evidence:
            if path.is_file():
                output.write(path, path.relative_to(run))


def main():
    global GAME_PORT, WEB_PORT
    args = parse()
    if not 0 <= args.port_offset <= 50:
        raise ValueError("--port-offset must be 0-50")
    GAME_PORT, WEB_PORT = GAME_PORT + args.port_offset, WEB_PORT + args.port_offset
    spec = selected_fixture(args)
    version, argfile, jars, java = inputs(args)
    findings = check(spec)
    for finding in findings:
        print(f"Check: {finding['text']}")
    pilot, point, total = estimate(spec, findings)
    print(f"Estimated wall time ~{total / 3600:.1f} h: pilot {pilot / 60:.0f} min, then ~{point / 60:.0f} min a point")
    timeout = args.timeout if args.timeout is not None else 3600 + len(spec["points"]) * 3600
    if timeout <= 0:
        raise ValueError("timeout must be positive")
    print(f"Fixture {spec['id']} ({len(spec['points'])} points, {len(spec['depots'])} sources)")
    print(f"World minecraft:flat, seed 8675309, fresh marker and run directory under {args.runs}")
    print(f"Ports game 127.0.0.1:{GAME_PORT}, MTR server.webserverPort={WEB_PORT}")
    print(f"Standalone NeoForge {version}, Java heap 512m–2g, timeout {timeout}s")
    print(f"JVM properties cityworld.mtrBench=<run>/manifest.json and cityworld.mtrTelemetry={SAMPLE_TICKS}")
    if args.dry_run:
        print(f"Dry run. Would launch {java} @{argfile} --nogui, send console stop, and archive report and telemetry.")
        return 0
    if not args.accept_eula:
        raise ValueError("pass --accept-eula if you accept Mojang's Minecraft server EULA")
    if len(jars) != 1 or not jars[0].is_file():
        raise ValueError("build the CityWorld jar first or pass --jar explicitly")
    if not args.mtr.is_file():
        raise ValueError(f"pass --mtr with the pinned {MTR_JAR}")
    if not (args.neoforge / argfile).is_file():
        raise ValueError(f"install NeoForge {version} with --installServer, or pass --neoforge")
    check_port(GAME_PORT)
    check_port(WEB_PORT)
    run_id = uuid.uuid4().hex
    run = (args.runs / f"{spec['id']}-{run_id[:12]}").resolve()
    run.mkdir(parents=True)
    print(f"Run directory {run}", flush=True)
    for name in ("config", "mods", "world"):
        (run / name).mkdir()
    shutil.copytree(args.neoforge / "libraries", run / "libraries", copy_function=link_or_copy)
    for jar in (jars[0], args.mtr):
        shutil.copy2(jar, run / "mods")
    (run / "bench-artifacts.json").write_text(json.dumps({
        "neoForge": version, "minecraft": "1.21.1",
        "jars": {jar.name: sha256(run / "mods" / jar.name) for jar in (jars[0], args.mtr)},
    }, indent=2), encoding="utf-8")
    (run / "world/cityworld-mtr-bench.marker").write_text(run_id, encoding="utf-8")
    (run / "manifest.json").write_text(json.dumps(spec, indent=2), encoding="utf-8")
    (run / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (run / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={GAME_PORT}\nlevel-name=world\n"
        "level-type=minecraft:flat\nlevel-seed=8675309\ngenerate-structures=false\n"
        "view-distance=4\nsimulation-distance=4\n", encoding="utf-8")
    (run / "config/mtr.json").write_text(json.dumps({
        "server": {"webserverPort": WEB_PORT, "useThreadedSimulation": False, "useThreadedFileLoading": False,
                   "forceShutDownStrayThreads": False}}, indent=2), encoding="utf-8")

    command = [java, "-Xms512m", "-Xmx2g", "-Dcityworld.mtrBench=manifest.json",
               f"-Dcityworld.mtrBenchRunId={run_id}", f"-Dcityworld.mtrTelemetry={SAMPLE_TICKS}",
               f"@{argfile.as_posix()}", "--nogui"]
    try:
        with (run / "console.log").open("wb") as log:
            process = subprocess.Popen(command, cwd=run, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT)
            try:
                (run / "server.pid").write_text(str(process.pid), encoding="utf-8")
                return await_report(process, run / "logs" / REPORT, run_id, timeout)
            finally:
                stop(process)
    finally:
        archive(run)
        print(f"Archive {run / 'bench-results.zip'}", flush=True)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, ValueError, KeyError, FixtureError) as error:
        raise SystemExit(f"bench: {error}") from error

