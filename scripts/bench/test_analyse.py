# SPDX-License-Identifier: GPL-3.0-only
"""Exercise the observer and patch suggestion on small generated bench traces."""

import json
from pathlib import Path
from tempfile import TemporaryDirectory

from analyse import analyse_run, capacity_patch

DIM = "minecraft/overworld"
SPEED = "4.1.0-beta.2"
RAILS = ["preEntry", "entry", "pocket", "exit", "sink"]
EDGES = {name: [i, 65, 0, i + 1, 65, 0] for i, name in enumerate(RAILS)}


def slot(train, time, initial_wait=0):
    entry = time + initial_wait
    return dict(depot="Source", effective=True, trainId=train, scheduledMs=time - 20_000, dueMs=time,
                launchMs=time - 20_000, entryMs=entry, reverseMs=entry + 2_000,
                exitMs=entry + 5_000, rearClearMs=entry + 6_000, returnMs=entry + 15_000, reversals=1)


def run(directory, phase, spare):
    directory.mkdir()
    origin = 1_000_000
    pilot = slot(0, origin)
    points = []
    records = []

    def emit(slots, start, end, gap=False):
        events = {}
        for row in slots:
            def event(kind, time, **values):
                events.setdefault(time, []).append(dict(t=kind, train=row["trainId"], depot="Source", **values))
            event("depot_out", row["launchMs"])
            event("reverse", row["reverseMs"], rail=EDGES["pocket"])
            event("depot_in", row["returnMs"])
            event("arrive", row["launchMs"] + 1000, platform=11)
            event("depart", row["launchMs"] + 11000, platform=11)

        for now in range(start, end + 1, 1000):
            if gap and start + 500_000 <= now < start + 510_000:
                continue
            trains = []
            for row in slots:
                if row["launchMs"] <= now <= row["returnMs"]:
                    held = row["dueMs"] <= now < row["entryMs"]
                    rail = ("preEntry" if now < row["entryMs"] else
                            "entry" if now < row["reverseMs"] else
                            "pocket" if now < row["exitMs"] - 1000 else
                            "exit" if now < row["exitMs"] else "sink")
                    trains.append(dict(id=row["trainId"], depot="Source", held=held, rail=EDGES[rail]))
            for record in [dict(t="sample", trains=trains), *events.get(now, [])]:
                records.append(dict(record, ms=now, wall=now, dim=DIM))

    emit([pilot], origin - 20_000, origin + 15_000)
    for i, (pid, rate) in enumerate((("stable", 1), ("unstable", 2), ("inconclusive", 3))):
        first = origin + (i + 1) * 2_000_000
        rows = [slot(100 * i + j + 1, due, j * 30_000 if pid == "unstable" else 0)
                for j, due in enumerate(range(first, first + 900_000, 60_000 // rate))]
        end = first + 950_000
        points.append(dict(id=pid, offsetMs=phase, turnsPerMin=rate, slots=rows, finishedMs=end,
                           window1StartMs=first + 300_000, window2StartMs=first + 600_000,
                           windowEndMs=first + 900_000))
        emit(rows, first - 20_000, end, gap=pid == "inconclusive")
        for row in rows:
            for key in ("entryMs", "reverseMs", "exitMs", "rearClearMs", "returnMs"):
                if row[key] > end:
                    row.pop(key)
                    if key == "reverseMs":
                        row["reversals"] = 0
    first, cycle = 9_000_000, 200_000
    burst = [slot(500 + 3 * group + i, first + group * cycle + i * 20_000)
             for group in range(8) for i in range(3)]
    stop = first + 8 * cycle
    points.append(dict(id="burst-200-spread-3", offsetMs=phase, cycleMs=cycle, burst=3,
                       spacingMs=20_000, slots=burst, finishedMs=stop + 50_000,
                       window1StartMs=first + 2 * cycle, window2StartMs=first + 5 * cycle, windowEndMs=stop))
    emit(burst, first - 20_000, stop + 50_000)
    fixture = dict(id="t1-pocket-40", variant="pocket", profile="CityWorld Local", speedKmh=40,
                   timing=dict(fleetSpare=spare), routes=[dict(platforms=["inbound"])],
                   rails=[dict(name=name, a=ends[:3], b=ends[3:]) for name, ends in EDGES.items()],
                   gates=dict(entry="entry", reversal="pocket", exit="exit", preEntry="preEntry", sinkPrefix="sink"))
    report = dict(fixture=fixture, runId=f"synthetic-{phase}", dimension=DIM, mtrVersion=SPEED,
                  status="done", pilot=dict(slots=[pilot], verified=True, finishedMs=pilot["returnMs"]),
                  savedRailIds=dict(inbound=11), points=points)
    (directory / "cityworld-mtr-bench.json").write_text(json.dumps(report), encoding="utf-8")
    # Include a rotation, which must be consumed before the current file.
    meta = dict(t="meta", period=5, mtrVersion=SPEED)
    midpoint = len(records) // 2
    for name, rows in (("cityworld-mtr-telemetry-1.jsonl", records[:midpoint]),
                       ("cityworld-mtr-telemetry.jsonl", records[midpoint:])):
        (directory / name).write_text("\n".join(map(json.dumps, [meta, *rows])) + "\n", encoding="utf-8")
    return analyse_run(directory)


def layout_run(directory, loop=False, mismatch=False):
    """A layout fixture: two pockets A and B fed by their own depots (or one loop, no reversal), each slot tagged
    with the place MTR's path took, as MtrBench writes it."""
    directory.mkdir()
    names = ["loop"] if loop else ["A", "B"]
    edges, places = {}, []
    for row, name in enumerate(names):
        rails = (["pre", "in", "mid", "out"] if loop else ["pre", "in", "pocket", "out"])
        for i, rail in enumerate(rails):
            edges[f"{rail}{name}"] = [i, 65, 10 * row, i + 1, 65, 10 * row]
        place = dict(name=name, entry=f"in{name}", exit=f"out{name}", preEntry=[f"pre{name}"],
                     rails=[f"in{name}", f"mid{name}" if loop else f"pocket{name}", f"out{name}"])
        if not loop:
            place["reversal"] = f"pocket{name}"
        places.append(place)
    edges["sink"] = [10, 65, 50, 11, 65, 50]
    depots = {name: f"Source{name}" for name in names}
    origin = 1_000_000
    records = []

    def turn(place, train, due, wait=0):
        entry = due + wait
        row = dict(depot=depots[place], place=place, effective=True, trainId=train, scheduledMs=due - 20_000,
                   dueMs=due, launchMs=due - 20_000, entryMs=entry, exitMs=entry + 5_000, rearClearMs=entry + 6_000,
                   returnMs=entry + 15_000)
        if not loop:
            row.update(reverseMs=entry + 2_000, reversals=1)
        return row

    def emit(slots, start, end):
        events = {}
        for row in slots:
            def event(kind, time, **values):
                events.setdefault(time, []).append(dict(t=kind, train=row["trainId"], depot=row["depot"], **values))
            event("depot_out", row["launchMs"])
            if "reverseMs" in row:
                event("reverse", row["reverseMs"])
            event("depot_in", row["returnMs"])
            event("arrive", row["launchMs"] + 1000, platform=11)
            event("depart", row["launchMs"] + 11000, platform=11)
        for now in range(start, end + 1, 1000):
            trains = []
            for row in slots:
                if row["launchMs"] <= now <= row["returnMs"]:
                    name = row["place"]
                    middle = "mid" if loop else "pocket"
                    turned = row.get("reverseMs", row["entryMs"] + 2_000)
                    rail = (f"pre{name}" if now < row["entryMs"] else f"in{name}" if now < turned else
                            f"{middle}{name}" if now < row["exitMs"] - 1000 else
                            f"out{name}" if now < row["exitMs"] else "sink")
                    held = row["dueMs"] <= now < row["entryMs"]
                    trains.append(dict(id=row["trainId"], depot=row["depot"], held=held, rail=edges[rail]))
            for record in [dict(t="sample", trains=trains), *events.get(now, [])]:
                records.append(dict(record, ms=now, wall=now, dim=DIM))

    pilot = [turn(name, k, origin + 100_000 * k) for k, name in enumerate(names)]
    emit(pilot, origin - 20_000, origin + 100_000 * len(names))
    points = []
    for i, (pid, rate, slow) in enumerate((("stable", 2, None), ("unstable", 4, names[0]))):
        first = origin + (i + 1) * 2_000_000
        rows = []
        for j, due in enumerate(range(first, first + 900_000, 60_000 // rate)):
            name = names[j % len(names)]
            k = j // len(names)
            rows.append(turn(name, 100 * (i + 1) + j, due, k * 30_000 if name == slow else 0))
        end = first + 950_000
        emit(rows, first - 20_000, end)
        for row in rows:
            for key in ("entryMs", "reverseMs", "exitMs", "rearClearMs", "returnMs"):
                if key in row and row[key] > end:
                    row.pop(key)
                    if key == "reverseMs":
                        row["reversals"] = 0
        points.append(dict(id=pid, offsetMs=0, turnsPerMin=rate, slots=rows, finishedMs=end,
                           window1StartMs=first + 300_000, window2StartMs=first + 600_000, windowEndMs=first + 900_000))
    readback = {depots[name]: dict(place=name, expectedPlace=name) for name in names}
    if mismatch:
        readback[depots[names[-1]]]["place"] = names[0]
    fixture = dict(id="t1-loop-60" if loop else "t1-twin-80", variant="loop" if loop else "twin",
                   profile="CityWorld Local", speedKmh=60 if loop else 80, timing=dict(fleetSpare=4),
                   routes=[dict(platforms=["inbound"])], places=places, gates=dict(sinkPrefix="sink"),
                   rails=[dict(name=name, a=ends[:3], b=ends[3:]) for name, ends in edges.items()])
    report = dict(fixture=fixture, runId=f"layout-{fixture['variant']}", dimension=DIM, mtrVersion=SPEED, status="done",
                  pilot=dict(slots=pilot, verified=True, finishedMs=pilot[-1]["returnMs"], readback=readback),
                  savedRailIds=dict(inbound=11), points=points)
    (directory / "cityworld-mtr-bench.json").write_text(json.dumps(report), encoding="utf-8")
    meta = dict(t="meta", period=5, mtrVersion=SPEED)
    lines = [json.dumps(row) for row in (meta, *records)]
    (directory / "cityworld-mtr-telemetry.jsonl").write_text(chr(10).join(lines) + chr(10), encoding="utf-8")
    return analyse_run(directory)


if __name__ == "__main__":
    with TemporaryDirectory() as work:
        base = Path(work)
        runs = [run(base / "first", 0, 4), run(base / "repeat", 17000, 8)]
        for result in runs:
            actual = [point["status"] for point in result["points"]]
            assert actual == ["stable", "unstable", "inconclusive", "stable"], [(p["status"], p["reasons"]) for p in result["points"]]
            burst = result["points"][-1]
            assert len(burst["cycles"]) == 6 and all(cycle["clear"] == 3 for cycle in burst["cycles"])
            print(f"{result['runId']}: uniform {', '.join(actual[:3])}; burst stable, 6 of 6 cycles clear")
        assert capacity_patch(runs[:1])[0] == {}, "unreplicated bracket produced a patch"
        patch, bounds = capacity_patch(runs)
        assert patch["pocket"]["40"]["value"] == 1.0, (patch, bounds)
        print(f"Synthetic patch suggestion: {json.dumps(patch, ensure_ascii=False)}")

        twin = layout_run(base / "twin", mismatch=True)
        assert [p["status"] for p in twin["points"]] == ["stable", "unstable"], [(p["status"], p["reasons"]) for p in twin["points"]]
        stable, unstable = twin["points"]
        assert {key: row["share"] for key, row in stable["byPlace"].items()} == {"A": 0.5, "B": 0.5}, stable["byPlace"]
        assert all(row["deliveredPerMin"] == 1.0 for row in stable["byPlace"].values()), stable["byPlace"]
        assert unstable["byPlace"]["A"]["gateBlockedSamples"] >= 12 and unstable["byPlace"]["B"]["gateBlockedSamples"] == 0
        assert unstable["byPlace"]["B"]["deliveredPerMin"] == 2.0, unstable["byPlace"]["B"]
        assert twin["placeSplit"]["SourceB"] == dict(place="A", expected="B"), twin["placeSplit"]
        assert any("SourceB to A" in note for note in twin["placeFindings"]) and any(
            "every service through A" in note for note in twin["placeFindings"]), twin["placeFindings"]
        print(f"Synthetic twin: stable 2/min split A/B 0.5/0.5; at 4/min A blocks, B delivers 2.0/min; "
              f"findings {twin['placeFindings']}")
        loop = layout_run(base / "loop", loop=True)
        assert [p["status"] for p in loop["points"]] == ["stable", "unstable"], [(p["status"], p["reasons"]) for p in loop["points"]]
        assert loop["points"][0]["deliveredPerMin"] == 2.0 and loop["points"][0]["entryToReverseS"] is None
        assert loop["placeFindings"] == [], loop["placeFindings"]
        patch, bounds = capacity_patch([twin, loop])
        assert patch == {} and {b["fixture"]: b["stableOffered"] for b in bounds} == {"t1-twin-80": 2, "t1-loop-60": 2}, bounds
        print("Synthetic loop: no reversal, stable at 2/min, unstable at 4/min; layout bounds kept out of the patch")

