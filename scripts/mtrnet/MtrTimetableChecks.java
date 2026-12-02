// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;

import me.daddychurchill.CityWorld.integration.mtr.MtrTimetablePlan.Invalid;

/** Dependency-free checks of the clock-face plan contract, run by Gradle's check task (no Minecraft, no MTR). */
public final class MtrTimetableChecks {
    private static final long DAY = MtrTimetablePlan.DAY_MS;
    private static int checks;

    public static void run() throws Exception {
        run(null);
    }

    /** {@code fixture}: scripts/mtrnet/testdata/timetable-contract.json, written by test_timetable.py's export. */
    public static void run(String fixture) throws Exception {
        slots();
        ids();
        parsing();
        record();
        if (fixture != null)
            contract(Path.of(fixture));
        System.out.println("MtrTimetableChecks: " + checks + " checks passed");
    }

    private static void slots() throws Invalid {
        // n=3 at T=200 s: gaps 66,666 / 66,667 / 66,667 ms, 1,296 a day
        long[] local = MtrTimetablePlan.slots(200_000, 0, 55_094, 3);
        require(local.length == 1296, "Local day has 1296 departures");
        require(local[0] == 55_094 && local[1] == 121_760 && local[2] == 188_427 && local[3] == 255_094,
                "Local offsets are phase + floor(k*T/n)");
        for (int i = 1; i < local.length; i++) {
            long gap = local[i] - local[i - 1];
            require(gap == 66_666 || gap == 66_667, "Local gaps are 66,666 or 66,667 ms (got " + gap + ")");
        }
        require(DAY - local[local.length - 1] + local[0] == 66_667, "the gap across midnight is 66,667 ms");
        // n=2: 100,000 ms, 864 a day
        long[] fast = MtrTimetablePlan.slots(200_000, 0, 78_023, 2);
        require(fast.length == 864 && fast[1] - fast[0] == 100_000, "IC day has 864 departures 100 s apart");
        // UTC midnight wrap: an anchor near the end of the day puts the first departures just after midnight
        long[] wrap = MtrTimetablePlan.slots(200_000, DAY - 50_000, 30_000, 3);
        require(wrap.length == 1296, "wrapped day keeps every departure");
        require(wrap[0] == 46_666 && wrap[1] == 113_333 && wrap[wrap.length - 1] == DAY - 20_000,
                "slots wrap modulo the UTC day (first " + wrap[0] + ", last " + wrap[wrap.length - 1] + ")");
        for (int i = 1; i < wrap.length; i++)
            require(wrap[i] > wrap[i - 1], "wrapped slots sorted and distinct");
        require(DAY - wrap[wrap.length - 1] + wrap[0] == 66_666, "the gap across midnight follows the pattern");
        // every slot set is the same whatever the anchor's whole cycles
        long[] shifted = MtrTimetablePlan.slots(200_000, 200_000 * 7, 55_094, 3);
        require(java.util.Arrays.equals(local, shifted), "a whole-cycle anchor shift changes nothing");
        refuses(() -> MtrTimetablePlan.slots(7_000_000, 0, 0, 1), "cycle that does not divide the day");
        refuses(() -> MtrTimetablePlan.slots(200_000, DAY, 0, 1), "anchor outside the day");
        refuses(() -> MtrTimetablePlan.slots(200_000, 0, 200_000, 1), "phase outside the cycle");
        refuses(() -> MtrTimetablePlan.slots(200_000, 0, 0, 0), "no departures");
        refuses(() -> MtrTimetablePlan.slots(200_000, 0, 0, 201), "departures under a second apart");
        refuses(() -> MtrTimetablePlan.slots(2_000, 0, 0, 1), "more departures a day than the bound");
    }

    private static void ids() throws Invalid {
        for (long id : new long[] { Long.MIN_VALUE, Long.MAX_VALUE, -8455314940522461491L, 4353091772030637076L, 1, -1 })
            require(MtrTimetablePlan.parseId(MtrTimetablePlan.formatId(id)) == id, "id " + id + " round-trips");
        for (String bad : new String[] { "0", "-0", "007", "+5", "1.0", "1e3", "9223372036854775808",
                "-9223372036854775809", "", " 5", "0x10" })
            refuses(() -> MtrTimetablePlan.parseId(bad), "id '" + bad + "'");
    }

    private static String plan() {
        return """
                {"schemaVersion": 1, "kind": "cityworld-mtr-timetable", "name": "t",
                 "world": {"seed": "-8455314940522461491", "dimension": "minecraft:overworld", "mtrVersion": "4.1.0-beta.2"},
                 "cycleMs": 200000, "anchorUtcMsOfDay": 0,
                 "services": [
                  {"serviceId": "L21", "kind": "L", "depotId": "4353091772030637076", "depotName": "Clearvale Depot",
                   "routeIds": ["7019228194052621906", "2360332913499614219"], "sidingIds": ["-5", "12"],
                   "departuresPerCycle": 3, "depotPhaseMs": 55094,
                   "calls": [
                    {"routeId": "7019228194052621906", "callIndex": 0, "platformId": "5670245260782924120",
                     "stationId": "7289336409891889361", "arrivalPhaseMs": null, "departurePhaseMs": 8000},
                    {"routeId": "7019228194052621906", "callIndex": 1, "platformId": "528025971203527019",
                     "stationId": "-539147463363488490", "arrivalPhaseMs": 104818, "departurePhaseMs": 114818}]},
                  {"serviceId": "IC15", "kind": "IC", "depotId": "3625895808042791125",
                   "routeIds": ["-5512973178620121579", "8274875614536422350"],
                   "departuresPerCycle": 2, "depotPhaseMs": 78023}],
                 "hubs": [{"stationId": "-539147463363488490", "name": "Foxhurst", "events": [
                   {"serviceId": "L21", "routeId": "7019228194052621906", "callIndex": 1,
                    "arrivalPhaseMs": 171484, "departurePhaseMs": 181484}]}],
                 "platformDwells": []}
                """;
    }

    private static void parsing() throws Invalid {
        var p = MtrTimetablePlan.parse(plan().getBytes(StandardCharsets.UTF_8));
        require(p.services().size() == 2 && p.cycleMs() == 200_000 && p.world().seed() == -8455314940522461491L,
                "a good plan parses");
        var l21 = p.byDepot(4353091772030637076L);
        require(l21.routeIds().equals(List.of(7019228194052621906L, 2360332913499614219L)), "route ids exact");
        require(l21.sidingIds().equals(List.of(-5L, 12L)) && l21.calls().size() == 2, "sidings and calls kept");
        require(p.slots(l21).length == 1296 && p.slots(p.byDepot(3625895808042791125L)).length == 864, "plan slots");
        require(p.hubs().size() == 1 && p.sha256().length() == 64, "hub and hash");
        require(MtrTimetablePlan.parse(("﻿" + plan()).getBytes(StandardCharsets.UTF_8)).sha256().length() == 64,
                "a UTF-8 byte-order mark is allowed");

        bad(s -> s.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"), "schemaVersion");
        bad(s -> s.replace("cityworld-mtr-timetable", "plan"), "kind");
        bad(s -> s.replace("\"cycleMs\": 200000", "\"cycleMs\": 7000000"), "divisor");
        bad(s -> s.replace("\"cycleMs\": 200000", "\"cycleMs\": 200000.0"), "integer");
        bad(s -> s.replace("\"cycleMs\": 200000", "\"cycleMs\": 2e5"), "integer");
        bad(s -> s.replace("\"anchorUtcMsOfDay\": 0", "\"anchorUtcMsOfDay\": 86400000"), "outside");
        bad(s -> s.replace("\"anchorUtcMsOfDay\": 0", "\"anchorUtcMsOfDay\": -1"), "outside");
        bad(s -> s.replace("\"depotPhaseMs\": 55094", "\"depotPhaseMs\": 200000"), "depotPhaseMs");
        bad(s -> s.replace("\"departuresPerCycle\": 3", "\"departuresPerCycle\": 0"), "departuresPerCycle");
        bad(s -> s.replace("\"depotId\": \"3625895808042791125\"", "\"depotId\": \"4353091772030637076\""), "two services");
        bad(s -> s.replace("\"serviceId\": \"IC15\"", "\"serviceId\": \"L21\""), "repeated");
        bad(s -> s.replace("\"-5512973178620121579\"", "\"7019228194052621906\""), "two services");
        bad(s -> s.replace("\"sidingIds\": [\"-5\", \"12\"]", "\"sidingIds\": [\"12\", \"-5\"]"), "ascending");
        bad(s -> s.replace("\"sidingIds\": [\"-5\", \"12\"]", "\"sidingIds\": []"), "empty");
        bad(s -> s.replace("\"sidingIds\": [\"-5\", \"12\"]", "\"sidingIds\": [\"12\", \"12\"]"), "repeated");
        bad(s -> s.replace("\"depotId\": \"4353091772030637076\"", "\"depotId\": 4353091772030637076"), "string");
        bad(s -> s.replace("\"depotId\": \"4353091772030637076\"", "\"depotId\": \"04353091772030637076\""), "decimal");
        bad(s -> s.replace("\"seed\": \"-8455314940522461491\"", "\"seed\": \"-8455314940522461491.0\""), "seed");
        bad(s -> s.replace("\"routeIds\": [\"-5512973178620121579\", \"8274875614536422350\"]", "\"routeIds\": []"), "empty");
        bad(s -> s.replace("\"services\": [", "\"services\": [], \"x\": ["), "known field");
        bad(s -> s.replace("\"kind\": \"L\",", "\"kind\": \"L\", \"kind\": \"IC\","), "twice");
        bad(s -> s.replace("\"platformDwells\": []", "\"platformDwells\": [{\"platformId\": \"1\"}]"), "dwell");
        bad(s -> s.replace("\"callIndex\": 0", "\"callIndex\": 1"), "repeated");
        bad(s -> s.replace("\"arrivalPhaseMs\": 171484", "\"arrivalPhaseMs\": 150000"), "phase does not follow");
        bad(s -> s.replace("\"name\": \"Foxhurst\"", "\"name\": \"Foxhurst\"").replace("\"stationId\": \"-539147463363488490\", \"name\"",
                "\"stationId\": \"7289336409891889361\", \"name\""), "not at station");
        bad(s -> s.replace("\"dimension\": \"minecraft:overworld\"", "\"dimension\": \"../x\""), "dimension");
        bad(s -> s + "{}", "JSON");
        bad(s -> s.replace("\"services\": [", "\"services\": [ ,"), "valid JSON");
        refuses(() -> MtrTimetablePlan.parse(new byte[] { (byte) 0xC3, (byte) 0x28 }), "invalid UTF-8");
        bad(s -> s.substring(0, s.indexOf("\"services\"")) + "\"services\": []}", "empty");
    }

    private static void record() throws Exception {
        var original = new MtrTimetableRecord.Original(false, false, java.util.Collections.nCopies(24, 3L), List.of());
        var r = new MtrTimetableRecord("ab".repeat(32), "cityworld_mtr_timetable.json", "minecraft:overworld",
                MtrTimetableRecord.APPLYING, 1234,
                List.of(new MtrTimetableRecord.Depot(-4951076816344335679L, "L99", 1296, 0, original),
                        new MtrTimetableRecord.Depot(Long.MAX_VALUE, "IC1", 864, 864,
                                new MtrTimetableRecord.Original(true, false, List.of(), List.of(5L, 7L)))));
        var back = MtrTimetableRecord.parse(r.toJson().getBytes(StandardCharsets.UTF_8));
        require(back.equals(r), "application record round-trips exactly");
        require(back.depot(-4951076816344335679L).original().frequencies().size() == 24, "saved frequency array kept");
        Path dir = Files.createTempDirectory("cityworld-timetable-check");
        try {
            Path file = dir.resolve("data").resolve(MtrTimetableRecord.FILE);
            r.write(file);
            r.withState(MtrTimetableRecord.VERIFIED, 99).write(file);
            var read = MtrTimetableRecord.read(file);
            require(read.state().equals(MtrTimetableRecord.VERIFIED) && read.wallMs() == 99, "write replaces");
            require(!Files.exists(file.resolveSibling(MtrTimetableRecord.FILE + ".tmp")), "no temporary file left");
            require(MtrTimetableRecord.read(dir.resolve("missing.json")) == null, "a missing record is null");
            String json = r.toJson();
            refuses(() -> MtrTimetableRecord.parse(json.replace("\"applying\"", "\"maybe\"").getBytes(StandardCharsets.UTF_8)),
                    "unknown record state");
            refuses(() -> MtrTimetableRecord.parse(json.replace("abab", "zzzz").getBytes(StandardCharsets.UTF_8)),
                    "record hash");
            refuses(() -> MtrTimetableRecord.parse(json.replace("\"-4951076816344335679\"", "\"" + Long.MAX_VALUE + "\"")
                    .getBytes(StandardCharsets.UTF_8)), "repeated record depot");
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** The Python exporter's output parses here, with the same ids, phases and slots test_timetable.py asserts. */
    private static void contract(Path fixture) throws Exception {
        byte[] bytes = Files.readAllBytes(fixture);
        var plan = MtrTimetablePlan.parse(bytes);
        require(plan.sha256().equals(MtrTimetablePlan.sha256(bytes)), "contract: hash is of the file bytes");
        require(plan.world().seed() == -8455314940522461491L && plan.cycleMs() == 200_000
                && plan.anchorUtcMsOfDay() == 0, "contract: world, cycle, anchor");
        require(plan.services().size() == 2 && plan.hubs().size() == 1, "contract: two services, one hub");
        var fast = plan.services().get(0);
        var local = plan.services().get(1);
        require(fast.serviceId().equals("IC1") && local.serviceId().equals("L1"), "contract: service order");
        require(local.depotId() == -4951076816344335679L && fast.depotId() == 3625895808042791125L,
                "contract: signed decimal depot ids");
        require(local.routeIds().equals(List.of(-8286689962219426103L, 5501158830937117826L)),
                "contract: route ids in MTR order");
        require(local.sidingIds().equals(List.of(-5L, 12L)) && fast.sidingIds().isEmpty(),
                "contract: optional ascending siding ids");
        require(local.depotPhaseMs() == 55_094 && fast.depotPhaseMs() == 78_023, "contract: depot phases");
        var call = local.calls().get(2);
        require(call.routeId() == -8286689962219426103L && call.callIndex() == 2
                && call.platformId() == -6776632113348968693L && call.stationId() == -7320451944393276760L
                && call.arrivalPhaseMs() == 188_582L && call.departurePhaseMs() == null, "contract: a terminating call");
        require(fast.calls().get(3).arrivalPhaseMs() == 100_000L, "contract: phases are mod the cycle");
        long[] l = plan.slots(local);
        long[] f = plan.slots(fast);
        require(l.length == 1296 && l[0] == 55_094 && l[1] == 121_760 && l[2] == 188_427, "contract: Local slots");
        require(f.length == 864 && f[0] == 78_023 && f[1] == 178_023, "contract: IC slots");
        var hub = plan.hubs().get(0);
        require(hub.stationId() == -539147463363488490L && hub.events().size() == 2, "contract: hub events");
        require(plan.byDepot(local.depotId()) == local && plan.byDepot(1) == null, "contract: by depot");
    }

    private static void bad(UnaryOperator<String> edit, String expect) {
        String text = edit.apply(plan());
        require(!text.equals(plan()), "the edit for '" + expect + "' changed the plan");
        try {
            MtrTimetablePlan.parse(text.getBytes(StandardCharsets.UTF_8));
        } catch (Invalid e) {
            require(e.getMessage().contains(expect), "rejection mentions '" + expect + "': " + e.getMessage());
            return;
        }
        throw new AssertionError("plan accepted, expected rejection: " + expect);
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    private static void refuses(Action action, String what) {
        try {
            action.run();
        } catch (Invalid e) {
            checks++;
            return;
        } catch (Exception e) {
            throw new AssertionError(what + ": wrong exception " + e, e);
        }
        throw new AssertionError("accepted, expected rejection: " + what);
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
        checks++;
    }
}
