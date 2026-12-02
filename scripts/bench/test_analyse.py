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

