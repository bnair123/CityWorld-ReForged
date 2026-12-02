# SPDX-License-Identifier: GPL-3.0-only
"""Static checks of a bench fixture's track: geometry, areas, references, and a path model of MTR's depot paths.

The path model follows MTR's rules as CityWorld's depot path search (MtrFastPath) applies them: a train leaves a node
only along its heading, runs a one-way rail only its way, and reverses only on a turn-back rail. Each hop (siding,
each route platform in turn, siding) takes the quickest way by length over speed limit, plus an hour for a rail its
route avoids (the bench's steering). Times are estimates (no acceleration); the bench verifies MTR's real path.
"""

from heapq import heappop, heappush
from itertools import count
import math

DIRS = [(1, 0), (1, 1), (0, 1), (-1, 1), (-1, 0), (-1, -1), (0, -1), (1, -1)]
STEER_PENALTY_S = 3600.0


class FixtureError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise FixtureError(message)


def unit(direction):
    x, z = DIRS[direction]
    norm = math.hypot(x, z)
    return x / norm, z / norm


def length(rail):
    """Approximate arc length: straight, MTR's two-arc S between parallel ends, or one arc between turned ends."""
    (x1, _, z1, d1), (x2, _, z2, d2) = rail["a"], rail["b"]
    dx, dz = x2 - x1, z2 - z1
    if d1 == d2:
        ux, uz = unit(d1)
        along, across = dx * ux + dz * uz, abs(dz * ux - dx * uz)
        if across < 1e-9:
            return abs(along)
        radius = (along * along + across * across) / (4 * across)
        return 2 * radius * math.asin(min(1.0, abs(along) / (2 * radius)))
    turn = math.radians(45 * min((d2 - d1) % 8, (d1 - d2) % 8))
    chord = math.hypot(dx, dz)
    return chord if turn == 0 else chord / (2 * math.sin(turn / 2)) * turn


def places(fixture):
    """Turn places: a layout fixture's "places", or the legacy gates as one place named ""."""
    if "places" in fixture:
        return {place["name"]: place for place in fixture["places"]}
    gates = fixture["gates"]
    return {"": dict(name="", entry=gates["entry"], reversal=gates["reversal"], exit=gates["exit"],
                     rails=[gates["entry"], gates["reversal"], gates["exit"]],
                     preEntry=[gates["preEntry"]] if gates.get("preEntry") else [])}


def inside(bounds, x, z):
    return bounds[0] <= x <= bounds[2] and bounds[1] <= z <= bounds[3]


def check(fixture):
    """Raise FixtureError on the first broken rule; return a list of human-readable findings and per-depot paths."""
    rails = {}
    edges = set()
    axes = {}
    for rail in fixture["rails"]:
        name = rail["name"]
        require(name not in rails, f"duplicate rail {name}")
        a, b = rail["a"], rail["b"]
        require(len(a) == 4 and len(b) == 4 and all(0 <= end[3] < 8 for end in (a, b)), f"bad ends on {name}")
        edge = tuple(sorted((tuple(a[:3]), tuple(b[:3]))))
        require(edge[0] != edge[1] and edge not in edges, f"degenerate or duplicate edge {name}")
        edges.add(edge)
        require(rail["speed"] >= 0 and rail["back"] >= 0 and rail["speed"] + rail["back"] > 0, f"no way along {name}")
        colours = ([rail["signal"]] if "signal" in rail else []) + rail.get("signals", [])
        require(all(0 < colour <= 0xFFFFFF for colour in colours), f"bad signal colour on {name}")
        for end in (a, b):
            axis = end[3] % 4
            require(axes.setdefault(tuple(end[:3]), axis) == axis, f"node {end[:3]} has rails on two axes ({name})")
        rails[name] = rail
    turn = places(fixture)
    require(turn, "no turn places")
    entries = [place["entry"] for place in turn.values()]
    require(len(set(entries)) == len(entries), "places share an entry rail")
    for place in turn.values():
        for key in ("entry", "reversal", "exit"):
            require(place.get(key) is None or place[key] in rails, f"place {place['name']} {key} is not a rail")
        require(place.get("reversal") is None or rails[place["reversal"]].get("turnBack"),
                f"place {place['name']} reverses where no train may turn back")
        for name in place.get("rails", []) + place.get("preEntry", []):
            require(name in rails, f"place {place['name']} lists unknown rail {name}")

    platforms = {spec["rail"]: spec for spec in fixture["platforms"]}
    for name, spec in platforms.items():
        require(name in rails and rails[name].get("platform"), f"platform {name} is not a platform rail")
        require(spec["dwellMs"] > 0, f"platform {name} has no dwell")
    areas = []
    for station in fixture["stations"]:
        areas.append((station["name"], station["bounds"]))
        for name in station["platforms"]:
            require(platforms.get(name, {}).get("stationId") == station["id"], f"platform {name} not of {station['name']}")
            rail = rails[name]
            require(all(inside(station["bounds"], end[0], end[2]) for end in (rail["a"], rail["b"])),
                    f"platform {name} outside {station['name']}")
    routes = {route["id"]: route for route in fixture["routes"]}
    for route in routes.values():
        require(all(name in platforms for name in route["platforms"]), f"route {route['name']} calls at a non-platform")
        require(all(name in rails for name in route.get("avoid", [])), f"route {route['name']} avoids an unknown rail")
    for depot in fixture["depots"]:
        areas.append((depot["name"], depot["bounds"]))
        siding = rails.get(depot["siding"])
        require(siding is not None and siding.get("siding"), f"depot {depot['name']} has no siding rail")
        require(all(inside(depot["bounds"], end[0], end[2]) for end in (siding["a"], siding["b"])),
                f"siding of {depot['name']} outside its bounds")
        require(depot["routeIds"] and all(i in routes for i in depot["routeIds"]), f"depot {depot['name']} route ids")
        require(depot.get("place") is None or depot["place"] in turn, f"depot {depot['name']} expects unknown place")
    for i, (name, box) in enumerate(areas):
        for other, box2 in areas[i + 1:]:
            require(box[2] < box2[0] or box2[2] < box[0] or box[3] < box2[1] or box2[3] < box[1],
                    f"areas {name} and {other} overlap")

    model = Paths(rails)
    findings = []
    for depot in fixture["depots"]:
        calls = []
        avoid = set()
        for route_id in depot["routeIds"]:
            for name in routes[route_id]["platforms"]:
                if not calls or calls[-1] != name:
                    calls.append(name)
            avoid |= set(routes[route_id].get("avoid", []))
        require(len(calls) >= 2, f"depot {depot['name']} needs two distinct platform calls")
        path, seconds = model.route(depot["siding"], calls, avoid)
        used = [place for place in turn.values() if place["entry"] in path]
        require(len(used) == 1, f"depot {depot['name']}: modelled path enters {len(used)} turn places")
        place = used[0]
        reversals = [path[i] for i in range(1, len(path)) if path[i] == path[i - 1]]
        expected = [place["reversal"]] if place.get("reversal") else []
        require(reversals == expected, f"depot {depot['name']}: modelled reversals {reversals}, place wants {expected}")
        i, j = path.index(place["entry"]), path.index(place["exit"])
        require(i < j, f"depot {depot['name']}: modelled path leaves {place['name']} before entering it")
        line = f"depot {depot['name']}: turns at {place['name'] or 'the pocket'}, modelled duty ~{seconds:.0f} s"
        if depot.get("place") not in (None, place["name"]):
            line += f" (fixture expects {depot['place']}: MTR's choice differs)"
        others = model.alternatives(depot["siding"], calls, avoid, place, turn)
        if others:
            line += "; also reachable: " + ", ".join(f"{name} (+{extra:.0f} s)" for name, extra in others)
        findings.append(dict(depot=depot["name"], place=place["name"], dutyS=round(seconds), text=line))
    return findings


class Paths:
    """Quickest-time paths over rail moves: (node, heading, last rail) states."""

    def __init__(self, rails):
        self.rails = rails
        self.leaving = {}
        for name, rail in rails.items():
            a, b = tuple(rail["a"][:3]), tuple(rail["b"][:3])
            if rail["speed"] > 0:
                self.leaving.setdefault((a, rail["a"][3]), []).append((name, b, rail["b"][3], rail["speed"]))
            if rail["back"] > 0:
                self.leaving.setdefault((b, (rail["b"][3] + 4) % 8), []).append(
                    (name, a, (rail["a"][3] + 4) % 8, rail["back"]))

    def moves(self, state):
        node, heading, last = state
        for name, to, arrive, speed in self.leaving.get((node, heading), ()):
            yield name, (to, arrive, name), speed
        rail = self.rails.get(last)
        if rail and rail.get("turnBack"):
            # MTR's turn-back: run back along the rail just run, if it may be run that way
            a, b = tuple(rail["a"][:3]), tuple(rail["b"][:3])
            if node == b and rail["back"] > 0:
                yield last, (a, (rail["a"][3] + 4) % 8, last), rail["back"]
            elif node == a and rail["speed"] > 0:
                yield last, (b, rail["b"][3], last), rail["speed"]

    def after(self, name):
        """States having just run a rail, each way it may be run."""
        rail = self.rails[name]
        states = []
        if rail["speed"] > 0:
            states.append((tuple(rail["b"][:3]), rail["b"][3], name))
        if rail["back"] > 0:
            states.append((tuple(rail["a"][:3]), (rail["a"][3] + 4) % 8, name))
        return states

    def hop(self, starts, goal, avoid, banned=()):
        tie = count()
        queue = [(0.0, next(tie), state, ()) for state in starts]
        best = {}
        while queue:
            cost, _, state, path = heappop(queue)
            if state in best and best[state] <= cost:
                continue
            best[state] = cost
            if path and path[-1] == goal:
                return cost, state, path
            for name, nxt, speed in self.moves(state):
                if name in banned:
                    continue
                step = length(self.rails[name]) / (speed / 3.6)
                if name in avoid:
                    step += STEER_PENALTY_S
                heappush(queue, (cost + step, next(tie), nxt, path + (name,)))
        return None

    def route(self, siding, calls, avoid, banned=()):
        states = self.after(siding)
        path, total = [siding], 0.0
        for goal in [*calls, siding]:
            found = self.hop(states, goal, avoid, banned)
            if found is None:
                raise FixtureError(f"no path from {path[-1]} to {goal}" + (f" without {sorted(banned)}" if banned else ""))
            cost, state, steps = found
            total += cost
            path.extend(steps)
            states = [state]
        return path, total

    def alternatives(self, siding, calls, avoid, chosen, turn):
        """Other places this depot's path could take, and how much longer (steering penalty excluded)."""
        _, base = self.route(siding, calls, set())
        others = []
        for place in turn.values():
            if place is chosen:
                continue
            banned = {other["entry"] for other in turn.values() if other is not place}
            try:
                path, seconds = self.route(siding, calls, set(), banned)
            except FixtureError:
                continue
            if place["entry"] in path:
                others.append((place["name"], seconds - base))
        return others
