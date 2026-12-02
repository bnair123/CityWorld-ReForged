# SPDX-License-Identifier: GPL-3.0-only
"""Score bench reports and all telemetry segments. Print JSON, including any proposed capacity patch."""

import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
from statistics import median

from topology import places as turn_places

TOLERANCE_MS = 1000
MINUTE = 60_000
LAYOUTS = ("single", "twin", "tandem", "island", "loop")  # station-layout fixtures (layouts.py): bounds, no patch


def stats(values):
    if not values:
        return None
    values = sorted(values)
    return dict(n=len(values), p50=round(median(values), 3),
                p90=round(values[int(0.9 * (len(values) - 1))], 3), max=round(values[-1], 3))


def normal_rail(ends):
    return tuple(sorted((tuple(ends[:3]), tuple(ends[3:])))) if ends and len(ends) == 6 else None


def valid_turn(slot, reverses=True):
    """A complete ledger turn: in order launch, entry, (reverse,) exit and rear clear; one reversal, or none on a loop."""
    fields = (("launchMs", "entryMs", "reverseMs", "exitMs", "rearClearMs") if reverses
              else ("launchMs", "entryMs", "exitMs", "rearClearMs"))
    return (slot.get("reversals", 0) == int(reverses) and all(key in slot for key in fields)
            and [slot[key] for key in fields] == sorted(slot[key] for key in fields))


class Trace:
    def __init__(self, fixture, slots, window_start, window_end=float("inf")):
        self.window_start = window_start
        self.rail_names = {normal_rail(rail["a"][:3] + rail["b"][:3]): rail["name"] for rail in fixture["rails"]}
        # each place's gates and conflict rails; the legacy gates are one place "" whose conflict is entry, reversal, exit
        self.places = {name: dict(place, conflict=set(place["rails"]), pre=set(place.get("preEntry", [])))
                       for name, place in turn_places(fixture).items()}
        self.conflict = set().union(*(place["conflict"] for place in self.places.values()))
        self.gates = fixture["gates"]
        self.place_bins = defaultdict(Counter)
        self.layout = "places" in fixture
        self.window_end = window_end
        self.by_train = defaultdict(list)
        for i, slot in enumerate(slots):
            if "trainId" in slot:
                self.by_train[slot["depot"], slot["trainId"]].append((slot["launchMs"] - TOLERANCE_MS, i))
        for values in self.by_train.values():
            values.sort()
        self.slots = slots
        self.crossing = defaultdict(dict)
        self.arrive = {}
        self.dwells = defaultdict(dict)
        self.bins = defaultdict(Counter)
        self.first = self.last = self.last_wall = None
        self.gaps = self.max_gap = 0

    def epoch(self, train, depot, time):
        epochs = self.by_train.get((depot, train), ())
        i = bisect_right(epochs, (time, len(self.slots))) - 1
        if i >= 0:
            index = epochs[i][1]
            if time <= self.slots[index].get("returnMs", float("inf")) + TOLERANCE_MS:
                return index
        return None

    def place(self, index):
        return self.places[self.slots[index].get("place", "")]

    def reverses(self, index):
        return self.place(index).get("reversal") is not None

    def add(self, row):
        time = row["ms"]
        kind = row["t"]
        if kind != "sample":
            index = self.epoch(row.get("train"), row.get("depot"), time)
            if index is None:
                return
            platform = row.get("platform")
            if kind == "arrive":
                self.arrive.setdefault((index, platform), time)
                self.crossing[index].setdefault(("arrive", platform), time)
            elif kind == "depart" and (index, platform) in self.arrive:
                self.dwells[index][platform] = time - self.arrive.pop((index, platform))
            elif kind in ("reverse", "depot_out", "depot_in"):
                self.crossing[index].setdefault(kind, time)
            return
        wall = row.get("wall", time)
        if self.last is None:
            self.first = time
        else:
            gap = max(time - self.last, wall - self.last_wall)
            self.max_gap = max(self.max_gap, gap)
            if gap > TOLERANCE_MS or time < self.last or wall < self.last_wall:
                self.gaps += 1
        self.last, self.last_wall = time, wall
        positions = []
        for train in row["trains"]:
            index = self.epoch(train.get("id"), train.get("depot"), time)
            if index is None:
                continue
            name = self.rail_names.get(normal_rail(train.get("rail")))
            if not name:
                continue
            positions.append((name, train))
            crossing = self.crossing[index]
            place = self.place(index)
            if name == place["entry"]:
                crossing.setdefault("entry", time)
            if name == place["exit"]:
                crossing.setdefault("exit", time)
            elif "exit" in crossing and name not in place["conflict"]:
                crossing.setdefault("pastExit", time)
        busy = {key: any(name in place["conflict"] for name, _ in positions) for key, place in self.places.items()}
        occupied = any(busy.values())
        held = Counter()
        by_place = defaultdict(Counter)
        for name, train in positions:
            if train.get("held") and train.get("platform") is None:
                held["held"] += 1
                gate = next((key for key, place in self.places.items() if name in place["pre"]), None)
                if gate is not None:
                    key = "gateHeld" if busy[gate] else "gateFreeHeld"
                    held[key] += 1
                    by_place[gate][key] += 1
                elif name.startswith(self.gates.get("sinkPrefix", "return")) or name.startswith("sink-"):
                    held["sinkHeld"] += 1
                elif name not in self.conflict:
                    held["upstreamHeld"] += 1
        bucket = self.bins[(time - self.window_start) // MINUTE]
        for key, count in held.items():
            bucket[key] = max(bucket[key], count)
        bucket["gateBlockedSamples"] += int(held["gateHeld"] > 0)
        bucket["gateFreeHeldSamples"] += int(held["gateFreeHeld"] > 0)
        bucket["upstreamHeldSamples"] += int(held["upstreamHeld"] > 0 and not occupied)
        bucket["sinkHeldSamples"] += int(held["sinkHeld"] > 0)
        if self.layout and self.window_start <= time < self.window_end:
            for key in self.places:
                self.place_bins[key]["samples"] += 1
                self.place_bins[key]["busySamples"] += int(busy[key])
                self.place_bins[key]["gateBlockedSamples"] += int(by_place[key]["gateHeld"] > 0)
                self.place_bins[key]["gateFreeHeldSamples"] += int(by_place[key]["gateFreeHeld"] > 0)

    def verified_turn(self, index):
        slot = self.slots[index]
        events = self.crossing[index]
        if not self.reverses(index):
            # a loop: the turn is the run round it, entry to the tail past its last rail, with no reversal at all
            return (valid_turn(slot, False) and all(key in events for key in ("entry", "exit", "pastExit"))
                    and "reverse" not in events
                    and abs(events["entry"] - slot["entryMs"]) <= TOLERANCE_MS
                    and abs(events["pastExit"] - slot["exitMs"]) <= TOLERANCE_MS)
        return (valid_turn(slot) and all(key in events for key in ("entry", "exit", "pastExit", "reverse"))
                and abs(events["entry"] - slot["entryMs"]) <= TOLERANCE_MS
                and abs(events["pastExit"] - slot["exitMs"]) <= TOLERANCE_MS
                and abs(events["reverse"] - slot["reverseMs"]) <= TOLERANCE_MS)


def read_traces(report, paths):
    fixture = report["fixture"]
    pilot = report.get("pilot", {})
    points = [point for point in report["points"] if "finishedMs" in point]
    trials = [pilot, *points] if pilot.get("slots") else points
    ranges = []
    pilot_trace = None
    traces = {}
    for trial in trials:
        trace = Trace(fixture, trial["slots"], trial.get("window1StartMs", 0), trial.get("windowEndMs", float("inf")))
        starts = [slot["scheduledMs"] for slot in trial["slots"]]
        if not starts:
            continue
        ranges.append((min(starts) - TOLERANCE_MS,
                       trial.get("finishedMs", trial.get("endMs", max(starts))) + TOLERANCE_MS, trace))
        if trial is pilot:
            pilot_trace = trace
        else:
            traces[trial["id"]] = trace

    meta = set()
    bad_lines = 0
    ranges.sort(key=lambda item: item[0])
    cursor = 0
    files = sorted(paths, key=lambda path: (path.name == "cityworld-mtr-telemetry.jsonl", path.name))
    for path in files:
        with path.open(encoding="utf-8") as stream:
            for line in stream:
                try:
                    row = json.loads(line)
                except ValueError:
                    bad_lines += 1
                    continue
                if row["t"] == "meta":
                    if row.get("period") == 5:
                        meta.add(row.get("mtrVersion"))
                    continue
                if row.get("dim") != report["dimension"]:
                    continue
                time = row["ms"]
                while cursor < len(ranges) and ranges[cursor][1] < time:
                    cursor += 1
                if cursor < len(ranges) and ranges[cursor][0] <= time <= ranges[cursor][1]:
                    ranges[cursor][2].add(row)
    return pilot_trace, traces, bad_lines, report.get("mtrVersion") in meta


def pilot_evidence(report, trace):
    if trace is None or not report.get("pilot", {}).get("verified"):
        return {}, ["pilot incomplete"]
    errors = []
    calls = {}
    ids = report.get("savedRailIds", {})
    for route in report["fixture"]["routes"]:
        for name in route["platforms"]:
            calls[ids.get(name)] = name
    pilot = {}
    reversal_rails = {place.get("reversal") for place in turn_places(report["fixture"]).values()}
    for i, slot in enumerate(trace.slots):
        if not trace.verified_turn(i):
            errors.append(f"pilot gate transitions unverified for {slot['depot']}")
            continue
        pilot[slot["depot"]] = slot
        for platform, name in calls.items():
            dwell = trace.dwells[i].get(platform)
            if name in reversal_rails:
                # MTR flips the path midway through the stop, which can end the telemetry platform event.
                if ("arrive", platform) in trace.crossing[i]:
                    dwell = slot.get("terminalDwellMs", dwell)
            if dwell is None or abs(dwell - 10_000) > TOLERANCE_MS:
                errors.append(f"10 s pilot dwell unverified at {name} for {slot['depot']}")
    if trace.gaps:
        errors.append("pilot sampling gap")
    return pilot, errors


def minutes(start, stop, step=MINUTE):
    return range(start, stop, step)


def count(times, start, stop):
    return sum(start <= time < stop for time in times)


def trend(values):
    if len(values) < 2:
        return 0
    average = (len(values) - 1) / 2
    return sum((i - average) * value for i, value in enumerate(values)) / sum(
        (i - average) ** 2 for i in range(len(values)))


def score(point, trace, pilot, errors):
    start, middle, stop = (point[key] for key in ("window1StartMs", "window2StartMs", "windowEndMs"))
    slots = point["slots"]
    reasons = list(errors)
    if trace is None or trace.first is None or trace.first > start + TOLERANCE_MS or trace.last < stop - TOLERANCE_MS:
        return dict(id=point["id"], status="inconclusive", reasons=[*reasons, "incomplete telemetry coverage"])
    if trace.gaps:
        reasons.append(f"{trace.gaps} telemetry gaps over {TOLERANCE_MS} ms or backward clock steps")
    if any(slot.get("vanishedMs") or slot.get("reversals", 0) > int(trace.reverses(i)) for i, slot in enumerate(slots)):
        reasons.append("vehicle vanished or reversed unexpectedly")
    verified = {i for i, slot in enumerate(slots) if trace.verified_turn(i)}
    if any(valid_turn(slot, trace.reverses(i)) and i not in verified for i, slot in enumerate(slots)):
        reasons.append("pocket crossings disagree with the slot ledger")
    expected_exit = [slot["dueMs"] + (pilot[slot["depot"]]["rearClearMs"] - pilot[slot["depot"]]["entryMs"]
                     if slot["depot"] in pilot else 0) for slot in slots]
    due = [slot["dueMs"] for slot in slots]
    cleared = [slot["rearClearMs"] for i, slot in enumerate(slots) if i in verified]
    def pending(time):
        backlog = sum(expected < time for expected in expected_exit) - sum(clear < time for clear in cleared)
        queue = sum(slot["dueMs"] < time <= slot.get("entryMs", float("inf")) for slot in slots)
        return backlog, queue

    series = []
    for minute, time in enumerate(minutes(start, stop)):
        end = min(time + MINUTE, stop)
        backlog, queue = pending(end)
        held = trace.bins[minute]
        series.append(dict(ms=end, backlog=backlog, queue=queue, held=held["held"],
                           gateHeld=held["gateHeld"], sinkHeld=held["sinkHeld"]))
    step = point.get("cycleMs", MINUTE)
    like_phases = [pending(time) for time in range(start, stop + 1, step)]
    rise = max(trend(values) for values in zip(*like_phases)) * MINUTE / step

    def output_flow(indices):
        due_counts = [count([expected_exit[i] for i in indices], a, b) for a, b in ((start, middle), (middle, stop))]
        clears = [slots[i]["rearClearMs"] for i in indices if i in verified]
        actual = [count(clears, a, b) for a, b in ((start, middle), (middle, stop))]
        cohort = [slots[i] for i in indices if start <= due[i] < stop]
        return dict(due=due_counts, delivered=actual,
                    omitted=[slot["scheduledMs"] for slot in cohort if not slot.get("effective")],
                    unlaunched=[slot["scheduledMs"] for slot in cohort if slot.get("effective") and "launchMs" not in slot],
                    notReturned=sum("returnMs" not in slot for slot in cohort if "launchMs" in slot),
                    dispatchDelayS=stats([(slot["launchMs"] - slot["scheduledMs"]) / 1000 for slot in cohort
                                          if "launchMs" in slot]))

    flow = {depot: output_flow([i for i, slot in enumerate(slots) if slot["depot"] == depot])
            for depot in sorted({slot["depot"] for slot in slots})}
    total = output_flow(range(len(slots)))
    missed = any(group["unlaunched"] for group in flow.values())
    omitted = any(group["omitted"] for group in flow.values())
    deficit = any(abs(expected - seen) > 1 for group in (*flow.values(), total)
                  for expected, seen in zip(group["due"], group["delivered"]))
    cohort = [i for i, slot in enumerate(slots) if start <= due[i] < stop]
    completed = [slots[i] for i in cohort if i in verified]
    delays = [slot["entryMs"] - slot["dueMs"] for slot in completed]
    bin_keys = range(len(series))
    samples = Counter()
    for key in bin_keys:
        samples.update(trace.bins[key])
    blocking = samples["gateBlockedSamples"] >= 12
    support = max(samples["upstreamHeldSamples"], samples["gateFreeHeldSamples"], samples["sinkHeldSamples"]) >= 12
    if omitted:
        reasons.append("MTR dropped requested slots during timetable allocation")
    if samples["sinkHeldSamples"] >= 12 or (support and not blocking):
        reasons.append("support or approach may limit the observed throughput")
    if missed and not blocking:
        reasons.append("missed launches without confirmed DUT spillback")
    if not blocking and (deficit or rise > 0.1):
        reasons.append("delivery deficit or growing queue without confirmed DUT blockage")
    if not blocking and any("returnMs" in slots[i] and i not in verified for i in cohort):
        reasons.append("a returned train did not complete a verified turn")
    if not blocking and any(group["notReturned"] for group in flow.values()):
        reasons.append("fleet did not replenish by the end of the drain")
    late = [slot["launchMs"] - slot["scheduledMs"] for slot in slots
            if start <= slot["dueMs"] < stop and "launchMs" in slot]
    if late and median(late) > TOLERANCE_MS and not blocking:
        reasons.append("launch cohort ran late")
    cycles = []
    if "cycleMs" in point:
        cycle = point["cycleMs"]
        for phase in minutes(start, stop, cycle):
            selected = [i for i in cohort if phase <= due[i] < phase + cycle]
            exits = [slots[i]["rearClearMs"] - phase for i in selected if i in verified]
            cycles.append(dict(startMs=phase, offered=len(selected), clear=sum(ms < cycle for ms in exits),
                               lastClearOffsetMs=max(exits, default=None),
                               peakQueue=max((sum(due[j] <= due[i] < slots[j].get("entryMs", float("inf"))
                                                  for j in selected) for i in selected), default=0)))
        burst_deficit = any(row["clear"] != row["offered"] for row in cycles)
        if len(cycles) < 5:
            reasons.append("fewer than five scored burst cycles")
        if burst_deficit and not blocking:
            reasons.append("burst did not clear before next cycle without confirmed DUT blockage")
    else:
        burst_deficit = False

    unstable = blocking and (deficit or missed or rise > 0.1 or burst_deficit)
    status = "inconclusive" if reasons else "unstable" if unstable else "stable"
    if unstable:
        reasons.append("DUT blockage with delivery deficit, spillback, or growing queue")
    extra = {}
    if trace.layout:
        extra["byPlace"] = by_place(trace, slots, cohort, verified, completed, start, stop, output_flow)
    reverse_stats = [s for s in completed if "reverseMs" in s]
    return dict(**extra,id=point["id"], status=status, reasons=reasons, offsetMs=point.get("offsetMs", 0),
                offered=point.get("turnsPerMin"), cycleMs=point.get("cycleMs"), burst=point.get("burst"),
                spacingMs=point.get("spacingMs"), cycles=cycles, flow=flow, totals=total, queueSeries=series,
                queueOrBacklogSlope=round(rise, 3), maxSampleGapMs=trace.max_gap,
                deliveredPerMin=round(count(cleared, start, stop) * MINUTE / (stop - start), 4),
                waitingS=stats([delay / 1000 for delay in delays]),
                entryToReverseS=stats([(s["reverseMs"] - s["entryMs"]) / 1000 for s in reverse_stats]),
                reverseToHeadExitS=stats([(s["exitMs"] - s["reverseMs"]) / 1000 for s in reverse_stats]),
                reverseToRearClearS=stats([(s["rearClearMs"] - s["reverseMs"]) / 1000 for s in reverse_stats]),
                conflictOccupancyS=stats([(s["rearClearMs"] - s["entryMs"]) / 1000 for s in completed]),
                isolation=dict(dutGateBlocked=blocking, supportHeld=support, omittedSlots=omitted))


def by_place(trace, slots, cohort, verified, completed, start, stop, output_flow):
    """Per place: its share of the offered turns, what it delivered, and how busy and blocked its gate was."""
    rows = {}
    window = [i for i in cohort]
    for key, place in trace.places.items():
        mine = [i for i, slot in enumerate(slots) if slot.get("place") == key]
        done = [slot for slot in completed if slot.get("place") == key]
        clears = [slots[i]["rearClearMs"] for i in mine if i in verified]
        bins = trace.place_bins[key]
        rows[key] = dict(offeredTurns=sum(1 for i in window if slots[i].get("place") == key),
                         deliveredPerMin=round(count(clears, start, stop) * MINUTE / (stop - start), 4),
                         flow=output_flow(mine),
                         waitingS=stats([(s["entryMs"] - s["dueMs"]) / 1000 for s in done]),
                         conflictOccupancyS=stats([(s["rearClearMs"] - s["entryMs"]) / 1000 for s in done]),
                         busyShare=round(bins["busySamples"] / bins["samples"], 3) if bins["samples"] else None,
                         gateBlockedSamples=bins["gateBlockedSamples"],
                         gateFreeHeldSamples=bins["gateFreeHeldSamples"])
    total = sum(row["offeredTurns"] for row in rows.values())
    for row in rows.values():
        row["share"] = round(row["offeredTurns"] / total, 3) if total else None
    return rows


def place_findings(report):
    """Which place MTR's generated path sent each depot to, against the fixture's intent (layout fixtures only)."""
    fixture = report["fixture"]
    if "places" not in fixture:
        return {}, []
    trials = [report.get("pilot", {}), *report["points"]]
    readback = next((trial["readback"] for trial in trials if trial.get("readback")), {})
    split = {depot: dict(place=data.get("place"), expected=data.get("expectedPlace")) for depot, data in readback.items()}
    notes = [f"MTR sent {depot} to {row['place']}, the fixture meant {row['expected']}"
             for depot, row in split.items() if row["expected"] and row["place"] != row["expected"]]
    used = {row["place"] for row in split.values()}
    if split and len(fixture["places"]) > 1 and len(used) == 1:
        notes.append(f"MTR sends every service through {used.pop()}: the other place adds no capacity")
    return split, notes


def analyse_run(directory):
    logs = directory / "logs" if (directory / "logs").is_dir() else directory
    report = json.loads((logs / "cityworld-mtr-bench.json").read_text(encoding="utf-8"))
    fixture = report["fixture"]
    pilot_trace, traces, malformed, version_ok = read_traces(report, logs.glob("cityworld-mtr-telemetry*.jsonl"))
    pilot, reasons = pilot_evidence(report, pilot_trace)
    if malformed:
        reasons.append(f"{malformed} malformed JSONL records")
    if not version_ok:
        reasons.append("no matching MTR telemetry metadata at 5 ticks")
    points = [score(point, traces.get(point["id"]), pilot, reasons)
              if "finishedMs" in point else dict(id=point["id"], status="inconclusive", reasons=["point unfinished"])
              for point in report["points"]]
    envelopes = defaultdict(list)
    for point in points:
        if point.get("cycleMs") and point["status"] == "stable":
            style = point["id"].split("-")[-2]
            envelopes[f"{point['cycleMs']}ms-{style}"].append(point["burst"])
    geometry = {key: value for key, value in fixture.items() if key not in ("points", "timing")}
    fingerprint = hashlib.sha256(json.dumps([report["mtrVersion"], geometry], sort_keys=True).encode()).hexdigest()
    extra = {}
    split, notes = place_findings(report)
    if "places" in fixture:
        extra = dict(placeSplit=split, placeFindings=notes)
    return dict(runId=report["runId"], fixture=fixture["id"], variant=fixture["variant"], topologySha256=fingerprint,
                speedKmh=fixture["speedKmh"], profile=fixture["profile"], benchStatus=report["status"],
                fleetSpare=fixture["timing"]["fleetSpare"], points=points, pilotIssues=reasons,
                burstEnvelope={group: max(values) for group, values in envelopes.items()}, **extra)


def capacity_patch(runs):
    observations = defaultdict(list)
    for run in runs:
        if run["variant"] not in ("pocket", *LAYOUTS) or run["benchStatus"] != "done":
            continue
        for point in run["points"]:
            if point.get("offered") is not None:
                observations[run["fixture"], run["speedKmh"], run["profile"], run["topologySha256"],
                             run["variant"]].append((run, point))
    patch, bounds, conflicts = {}, [], set()
    for (fixture, speed, profile, _, variant), trials in observations.items():
        stable = [point["offered"] for _, point in trials if point["status"] == "stable"]
        unstable = [point["offered"] for _, point in trials if point["status"] == "unstable"]
        if not stable:
            continue
        low, high = max(stable), min(unstable, default=None)
        bound = dict(fixture=fixture, speedKmh=speed, stableOffered=low, firstUnstableOffered=high)
        bounds.append(bound)
        if high is None or high <= low:
            bound["status"] = "lower bound" if high is None else "inconclusive bracket"
            continue
        accepted = [pair for pair in trials if pair[1]["offered"] == low and pair[1]["status"] == "stable"]
        failed = [pair for pair in trials if pair[1]["offered"] == high and pair[1]["status"] == "unstable"]
        for cohort in (accepted, failed):
            if (len({point["offsetMs"] for _, point in cohort}) < 2
                    or len({run["fleetSpare"] for run, _ in cohort}) < 2):
                break
        else:
            value = min(min(point["deliveredPerMin"], low) for _, point in accepted)
            ids = ", ".join(sorted({run["runId"] for run, _ in accepted + failed}))
            if variant == "pocket" and speed in (40, 80) and profile == "CityWorld Local":
                key = str(speed)
                if key in patch:
                    conflicts.add(key)
                patch[key] = dict(value=value, unit="turns/min", status="measured",
                                  source=f"T1 {fixture}, {speed} km/h, {profile}, bracket {low:g}–{high:g} turns/min, runs {ids}")
                bound["status"] = "measured"
                continue
        bound["status"] = "provisional bracket"
    for key in conflicts:
        del patch[key]
    return ({"pocket": patch} if patch else {}), bounds


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path, help="run directories or their logs directories")
    args = parser.parse_args()
    runs = [analyse_run(directory) for directory in args.runs]
    patch, bounds = capacity_patch(runs)
    print(json.dumps(dict(runs=runs, bounds=bounds, capacitiesPatch=patch), indent=2))


if __name__ == "__main__":
    main()

