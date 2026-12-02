# SPDX-License-Identifier: GPL-3.0-only
"""Write the T1 station-layout fixtures: one station end as each proposed turn-back layout draws it.

The station frame is the layout drawings' own (candidates.py, round 34's turn-back study): x along the tracks, the
platforms' middle at x = 0, z across (z = the drawings' c). Platforms are 96 blocks (x -48..48), arrivals run +x on the
west side (z < 0), departures run -x on the east side (z > 0), and the measured end is the east one (x > 48), except
the centre island, whose measured end is the west one (its turning trains come down the through track).

Support (outside every gate) is per lane: lane c has its own depot, a 680-block feeder at 80 km/h into arrival
platform z=-c, and from departure platform z=+c a 640-block sink at 80, a return platform and a loop home, so no
approach or platform is shared and the station end is what binds. The island has one approach (its turning trains
all come down one through track): four depots join it, as in t1-pocket-40.

Every rail is written in its running direction (a to b); two-way rails are pockets and centre tracks only.
Usage: python layouts.py [fixtures-dir]   (default: the fixtures directory next to this script)
"""

import json
from pathlib import Path
import sys

from topology import check

Y = 65
LOCAL, LINK, DEPOT = 80, 80, 40
POCKET_A, POCKET_B, NODE = 0xF9801D, 0xC8A000, 0xFFD200  # A is round 32's POCKET colour
EAST, SOUTH, WEST, NORTH = 0, 2, 4, 6
LANES = (10, 14, 22, 26)  # platform pairs z=-c (arrive) and z=+c (depart), as the drawings' 4 + 4 platforms
FEED_X, SINK_X, RET_X, LOOP_X = -728, -688, -784, -880
TIMING = dict(warmupMs=300_000, windowMs=300_000, fleetSpare=4)


class Track:
    def __init__(self):
        self.rails = []

    def rail(self, name, a, b, speed=LOCAL, back=0, **extra):
        self.rails.append(dict(name=name, a=[a[0], Y, a[1], a[2]], b=[b[0], Y, b[1], b[2]], speed=speed, back=back,
                               **extra))
        return name

    def line(self, prefix, x0, x1, z, speed=LOCAL):
        """A straight one-way line from x0 to x1 at z, in rails of at most 32 blocks."""
        step = 32 if x1 > x0 else -32
        heading = EAST if x1 > x0 else WEST
        names, x = [], x0
        while x != x1:
            nxt = x + step if abs(x1 - x) > 32 else x1
            names.append(self.rail(f"{prefix}{x}", (x, z, heading), (nxt, z, heading), speed))
            x = nxt
        return names


def colours(*blocks):
    return dict(signals=sorted(blocks)) if len(blocks) > 1 else dict(signal=blocks[0])


def closure(track, own):
    """The rails sharing a signal block with any of own: what can hold a train at this place's gate."""
    def blocks(rail):
        return set(rail.get("signals", [])) | ({rail["signal"]} if "signal" in rail else set())
    mine = set().union(*(blocks(rail) for rail in track.rails if rail["name"] in own))
    return sorted({rail["name"] for rail in track.rails if rail["name"] in own or blocks(rail) & mine})


def lanes(track, assign):
    """Per-lane support and side platforms; assign: c -> place name. Returns the lane records in depot order."""
    out = []
    for i, c in enumerate(assign):
        track.line(f"feed{c}-", FEED_X, -48, -c)
        track.rail(f"arr{c}", (-48, -c, EAST), (48, -c, EAST), platform=True)
        track.rail(f"dep{c}", (48, c, WEST), (-48, c, WEST), platform=True)
        track.line(f"sink{c}-", -48, SINK_X, c)
        track.rail(f"sink{c}-ret", (SINK_X, c, WEST), (RET_X, c, WEST), platform=True)
        track.line(f"sink{c}-back", RET_X, LOOP_X, c)
        track.rail(f"loop{c}-1", (LOOP_X, c, WEST), (LOOP_X - c, 0, NORTH), DEPOT)
        track.rail(f"loop{c}-2", (LOOP_X - c, 0, NORTH), (LOOP_X, -c, EAST), DEPOT)
        track.rail(f"yard{c}", (LOOP_X, -c, EAST), (LOOP_X + 32, -c, EAST))
        track.rail(f"siding{c}", (LOOP_X + 32, -c, EAST), (FEED_X, -c, EAST), DEPOT, siding=True)
        out.append(dict(c=c, place=assign[c], route=3201 + i, depot=2201 + i, calls=[f"arr{c}", f"dep{c}", f"sink{c}-ret"],
                        siding=f"siding{c}", bounds=[LOOP_X + 31, -c - 1, FEED_X + 1, -c + 1]))
    return out


def platform_loops(track, merge_x, arrive_z, depart_z, cs=LANES):
    """The drawings' platform loops at the east end: each arrival platform's end to (merge_x, arrive_z(c)), and from
    (merge_x, depart_z(c)) to each departure platform's end."""
    for c in cs:
        track.rail(f"in{c}", (48, -c, EAST), (merge_x, arrive_z(c), EAST), LINK)
        track.rail(f"out{c}", (merge_x, depart_z(c), WEST), (48, c, WEST), LINK)


def lane_manifest(fid, variant, speed, track, lane_list, place_list, points, notes, avoid=None):
    stations = [dict(id=1201, name="Bench Station", bounds=[-49, -27, 49, 27],
                     platforms=[n for lane in lane_list for n in (f"arr{lane['c']}", f"dep{lane['c']}")]),
                dict(id=1202, name="Bench Return", bounds=[RET_X - 1, 9, SINK_X + 1, 27],
                     platforms=[f"sink{lane['c']}-ret" for lane in lane_list])]
    platforms = [dict(rail=n, stationId=1201 if not n.startswith("sink") else 1202, dwellMs=10_000)
                 for station in stations for n in station["platforms"]]
    routes = [dict(id=lane["route"], name=f"Bench {lane['place']} {lane['c']}", colour=0x4060C0 + 0x101010 * i,
                   platforms=lane["calls"], **({"avoid": avoid[lane["place"]]} if avoid else {}))
              for i, lane in enumerate(lane_list)]
    depots = [dict(id=lane["depot"], name=f"Bench Source {lane['c']}", bounds=lane["bounds"], siding=lane["siding"],
                   routeIds=[lane["route"]], realTimeDepartures=[], place=lane["place"]) for lane in lane_list]
    return manifest(fid, variant, speed, track, place_list, stations, platforms, depots, routes, points, notes)


def manifest(fid, variant, speed, track, place_list, stations, platforms, depots, routes, points, notes):
    return dict(id=fid, variant=variant, profile="CityWorld Local", speedKmh=speed, notes=notes, rails=track.rails,
                gates=dict(sinkPrefix="sink"), places=place_list, stations=stations, platforms=platforms,
                depots=depots, routes=routes, timing=dict(TIMING),
                points=[dict(id=f"uniform-{rate:g}", turnsPerMin=rate) for rate in points])


def place(track, name, entry, exit, reversal=None, own=(), pre=()):
    spec = dict(name=name, entry=entry, exit=exit)
    if reversal:
        spec["reversal"] = reversal
    spec["rails"] = closure(track, set(own) | {entry, exit} | ({reversal} if reversal else set()))
    spec["preEntry"] = list(pre)
    return spec


# --- 00: today's single pocket (round 34, 80 km/h), the same frame and lanes: the baseline -------------------------

def single(speed=80):
    t = Track()
    lane_list = lanes(t, {c: "pocket" for c in LANES})
    platform_loops(t, 128, lambda c: -4, lambda c: 4)
    t.rail("pocket-in", (128, -4, EAST), (144, 0, EAST), LINK, signal=POCKET_A)
    t.rail("pocket", (144, 0, EAST), (240, 0, EAST), speed, speed, signal=POCKET_A, turnBack=True)
    t.rail("pocket-out", (144, 0, WEST), (128, 4, WEST), LINK, signal=POCKET_A)
    places = [place(t, "pocket", "pocket-in", "pocket-out", "pocket", pre=[f"in{c}" for c in LANES])]
    return lane_manifest(f"t1-single-{speed}", "single", speed, t, lane_list, places, [2, 3, 4, 5],
                         "00 today: one pocket at the east end, four arrival and four departure platforms")


# --- 01: twin pockets side by side, one shared crossing node X, steered per route -----------------------------------

def twin(speed=80):
    t = Track()
    # P-26 -> A and P-14 -> B as drawn; P-10 -> A and P-22 -> B so each pocket has an inner and an outer platform
    assign = {26: "A", 14: "B", 10: "A", 22: "B"}
    lane_list = lanes(t, assign)
    platform_loops(t, 128, lambda c: -6, lambda c: 6)
    t.rail("A-in", (128, -6, EAST), (160, -2, EAST), LINK, signal=POCKET_A)
    t.rail("A", (160, -2, EAST), (256, -2, EAST), speed, speed, signal=POCKET_A, turnBack=True)
    t.rail("A-x", (160, -2, WEST), (144, 0, WEST), LINK, **colours(POCKET_A, NODE))
    t.rail("A-out", (144, 0, WEST), (128, 6, WEST), LINK, **colours(POCKET_A, NODE))
    t.rail("B-in", (128, -6, EAST), (144, 0, EAST), LINK, **colours(POCKET_B, NODE))
    t.rail("B-x", (144, 0, EAST), (160, 2, EAST), LINK, **colours(POCKET_B, NODE))
    t.rail("B", (160, 2, EAST), (256, 2, EAST), speed, speed, signal=POCKET_B, turnBack=True)
    t.rail("B-out", (160, 2, WEST), (128, 6, WEST), LINK, signal=POCKET_B)
    places = [place(t, "A", "A-in", "A-out", "A", own=["A-x"], pre=[f"in{c}" for c, p in assign.items() if p == "A"]),
              place(t, "B", "B-in", "B-out", "B", own=["B-x"], pre=[f"in{c}" for c, p in assign.items() if p == "B"])]
    return lane_manifest(f"t1-twin-{speed}", "twin", speed, t, lane_list, places, [3, 4, 5, 6, 7],
                         "01 twin pockets side by side; the way into B and out of A cross at node X (144,0), whose "
                         "four rails share a third block; each route avoids the other pocket's entry (MtrFastPath "
                         "steering), as the design needs", avoid={"A": ["B-in"], "B": ["A-in"]})


# --- 02: tandem pockets, chosen by platform ---------------------------------------------------------------------------

def tandem(speed=80):
    t = Track()
    assign = {14: "B", 26: "A", 10: "B", 22: "A"}  # inner platforms join before the near pocket B, outer ones after
    lane_list = lanes(t, assign)
    inner, outer = (10, 14), (22, 26)
    platform_loops(t, 128, lambda c: -4 if c in inner else -10, lambda c: 4 if c in inner else 10)
    t.rail("feeder-w1", (128, -10, EAST), (248, -10, EAST), LINK)
    t.rail("feeder-w2", (248, -10, EAST), (264, -4, EAST), LINK)
    t.rail("through-w", (128, -4, EAST), (264, -4, EAST), LINK)  # the through track: inner platforms could reach A
    t.rail("B-in", (128, -4, EAST), (144, 0, EAST), LINK, signal=POCKET_A)
    t.rail("B", (144, 0, EAST), (240, 0, EAST), speed, speed, signal=POCKET_A, turnBack=True)
    t.rail("B-out", (144, 0, WEST), (128, 4, WEST), LINK, signal=POCKET_A)
    t.rail("A-in", (264, -4, EAST), (280, 0, EAST), LINK, signal=POCKET_B)
    t.rail("A", (280, 0, EAST), (376, 0, EAST), speed, speed, signal=POCKET_B, turnBack=True)
    t.rail("A-out", (280, 0, WEST), (264, 4, WEST), LINK, signal=POCKET_B)
    t.rail("through-e", (264, 4, WEST), (128, 4, WEST), LINK)
    t.rail("feeder-e2", (264, 4, WEST), (248, 10, WEST), LINK)
    t.rail("feeder-e1", (248, 10, WEST), (128, 10, WEST), LINK)
    places = [place(t, "B", "B-in", "B-out", "B", pre=[f"in{c}" for c in inner]),
              place(t, "A", "A-in", "A-out", "A", pre=[f"in{c}" for c in outer] + ["feeder-w1", "feeder-w2",
                                                                                     "through-w"])]
    return lane_manifest(f"t1-tandem-{speed}", "tandem", speed, t, lane_list, places, [4, 5, 6, 7, 8],
                         "02 tandem pockets: inner platforms (z=-10,-14) join before the near pocket B, outer ones "
                         "(-22,-26) by a feeder after it, to the far pocket A; no steering (inner trains could reach A "
                         "along the through track, MTR's quickest is B)")


# --- 03: centre island, two two-way turn-back platforms; the measured end is the west one -------------------------

def island():
    t = Track()
    # approach down the west through track (z=-8) and away along the east one (z=+8), shared by all turning trains
    t.line("app", -728, -88, -8)
    t.rail("C1-in", (-88, -8, EAST), (-48, -4, EAST), LINK, signal=POCKET_A)
    t.rail("C1", (-48, -4, EAST), (48, -4, EAST), LOCAL, LOCAL, signal=POCKET_A, platform=True, turnBack=True)
    t.rail("C1-x", (-48, -4, WEST), (-68, 0, WEST), LINK, **colours(POCKET_A, NODE))
    t.rail("C1-out", (-68, 0, WEST), (-88, 8, WEST), LINK, **colours(POCKET_A, NODE))
    t.rail("C2-in", (-88, -8, EAST), (-68, 0, EAST), LINK, **colours(POCKET_B, NODE))
    t.rail("C2-x", (-68, 0, EAST), (-48, 4, EAST), LINK, **colours(POCKET_B, NODE))
    t.rail("C2", (-48, 4, EAST), (48, 4, EAST), LOCAL, LOCAL, signal=POCKET_B, platform=True, turnBack=True)
    t.rail("C2-out", (-48, 4, WEST), (-88, 8, WEST), LINK, signal=POCKET_B)
    t.line("sink-", -88, -728, 8)
    t.rail("sink-ret", (-728, 8, WEST), (-824, 8, WEST), platform=True)
    x_loop, x_fan, x_join = -984, -952, -792
    depots, routes = [], []
    for k in range(4):
        zy, zr = -8 - 16 * k, 24 + 48 * k  # yard (feeder) and return lines; loops nest round (x_loop, 8 + 16k)
        r = (zr - zy) // 2
        t.rail(f"sink-fan{k}", (-824, 8, WEST), (x_fan, zr, WEST))
        t.line(f"sink-back{k}-", x_fan, x_loop, zr)
        t.rail(f"loop{k}-1", (x_loop, zr, WEST), (x_loop - r, zy + r, NORTH), DEPOT)
        t.rail(f"loop{k}-2", (x_loop - r, zy + r, NORTH), (x_loop, zy, EAST), DEPOT)
        t.rail(f"yard{k}", (x_loop, zy, EAST), (x_loop + 32, zy, EAST))
        t.rail(f"siding{k}", (x_loop + 32, zy, EAST), (x_loop + 152, zy, EAST), DEPOT, siding=True)
        t.line(f"feed{k}-", x_loop + 152, x_join, zy)
        t.rail(f"join{k}", (x_join, zy, EAST), (-728, -8, EAST))
        centre = f"C{k % 2 + 1}"
        depots.append(dict(id=2301 + k, name=f"Bench Source {k + 1}", bounds=[x_loop + 31, zy - 1, x_loop + 153, zy + 1],
                           siding=f"siding{k}", routeIds=[3301 + k % 2], realTimeDepartures=[], place=centre))
    routes = [dict(id=3301, name="Bench C1", colour=POCKET_A, platforms=["C1", "sink-ret"]),
              dict(id=3302, name="Bench C2", colour=POCKET_B, platforms=["C2", "sink-ret"])]
    stations = [dict(id=1301, name="Bench Island", bounds=[-49, -5, 49, 5], platforms=["C1", "C2"]),
                dict(id=1302, name="Bench Return", bounds=[-825, 7, -727, 9], platforms=["sink-ret"])]
    platforms = [dict(rail=n, stationId=s["id"], dwellMs=10_000) for s in stations for n in s["platforms"]]
    places = [place(t, "C1", "C1-in", "C1-out", "C1", own=["C1-x"], pre=["app-120"]),
              place(t, "C2", "C2-in", "C2-out", "C2", own=["C2-x"], pre=["app-120"])]
    return manifest("t1-island-80", "island", LOCAL, t, places, stations, platforms, depots, routes, [2, 3, 4, 5, 6],
                    "03 centre island: two two-way turn-back platforms reached from the west through track, the far "
                    "one over a crossing node X (-68,0) whose four rails share a third block; a turning train calls "
                    "once (10 s) and reverses there; routes pick the centre track (steering by platform)")


# --- 04: a balloon loop at the east end, 60 km/h, no reversal ------------------------------------------------------

def loop(speed=60):
    t = Track()
    lane_list = lanes(t, {c: "loop" for c in LANES})
    platform_loops(t, 128, lambda c: -2, lambda c: 2)
    t.rail("through-w", (128, -2, EAST), (160, -2, EAST), LINK)
    t.rail("loop-div", (160, -2, EAST), (184, 2, EAST), speed, signal=NODE)
    t.rail("loop-q", (184, 2, EAST), (208, 10, EAST), speed, signal=NODE)
    t.rail("loop-run", (208, 10, EAST), (230, 10, EAST), speed)
    t.rail("loop-arc1", (230, 10, EAST), (260, 40, SOUTH), speed)
    t.rail("loop-arc2", (260, 40, SOUTH), (230, 70, WEST), speed)
    t.rail("loop-back", (230, 70, WEST), (140, 2, WEST), speed)
    t.rail("through-e", (140, 2, WEST), (128, 2, WEST), LINK)
    # node Q is on the northbound through track: its two rails there share Q's block (no traffic here)
    t.rail("through-e-q", (184, 2, WEST), (140, 2, WEST), LINK, signal=NODE)
    t.rail("through-e-south", (248, 2, WEST), (184, 2, WEST), LINK, signal=NODE)
    loop_rails = ["loop-div", "loop-q", "loop-run", "loop-arc1", "loop-arc2", "loop-back"]
    places = [place(t, "loop", "loop-div", "loop-back", own=loop_rails, pre=["through-w"] + [f"in{c}" for c in LANES])]
    return lane_manifest(f"t1-loop-{speed}", "loop", speed, t, lane_list, places, [5, 6, 7, 8, 9],
                         "04 balloon loop at 60 km/h: past the platforms the southbound track swings round "
                         "(radius 30) and returns as the northbound one, touching it at node Q (184,2); a turn is a "
                         "train completing the loop (no reversal)")


def write(directory):
    specs = [single(), twin(), tandem(), island(), loop()]
    for spec in specs:
        findings = check(spec)
        path = directory / f"{spec['id']}.json"
        rails = ",\n".join("    " + json.dumps(rail) for rail in spec["rails"])
        body = json.dumps({**spec, "rails": "@RAILS@"}, indent=2)
        path.write_text(body.replace('"@RAILS@"', "[\n" + rails + "\n  ]") + "\n", encoding="utf-8")
        print(f"{path.name}: {len(spec['rails'])} rails, {len(spec['depots'])} depots, "
              f"points {[p['turnsPerMin'] for p in spec['points']]}")
        for finding in findings:
            print("  " + finding["text"])


if __name__ == "__main__":
    write(Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("fixtures"))
