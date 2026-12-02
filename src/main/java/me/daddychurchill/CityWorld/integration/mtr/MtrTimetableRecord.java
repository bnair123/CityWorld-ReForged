// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.daddychurchill.CityWorld.integration.mtr.MtrTimetablePlan.Invalid;

/**
 * What a clock-face timetable did to the world's MTR depots, kept in {@code data/cityworld_mtr_timetable_applied.json}
 * so it can be undone: the plan's hash, the depots it manages, and each depot's own timetable fields from before
 * (frequency array, real-time flag and list, repeat flag). Written to a sibling file and moved over the old one.
 * <p>
 * {@code state}: {@code applying} (written before MTR is asked; a crash leaves this, and the next start reconciles from
 * the live depots and the saved originals), {@code verified} (MTR's own lists read back), {@code off} (an operator
 * restored frequency mode; the same plan is not applied again until {@code reload}).
 */
public record MtrTimetableRecord(String planSha256, String planFile, String dimension, String state, long wallMs,
        List<Depot> depots) {
    public static final int RECORD_VERSION = 1;
    public static final String FILE = "cityworld_mtr_timetable_applied.json";
    public static final String APPLYING = "applying", VERIFIED = "verified", OFF = "off";

    public MtrTimetableRecord {
        depots = List.copyOf(depots);
    }

    /** One managed depot: what it was before, and what the plan asked of it. */
    public record Depot(long depotId, String serviceId, int slots, int allocated, Original original) {}

    /** A depot's own timetable fields as MTR listed them before the plan touched it. */
    public record Original(boolean useRealTime, boolean repeatInfinitely, List<Long> frequencies,
            List<Long> realTimeDepartures) {
        public Original {
            frequencies = List.copyOf(frequencies);
            realTimeDepartures = List.copyOf(realTimeDepartures);
        }

        static Original of(JsonObject depot) {
            return new Original(depot.has("useRealTime") && depot.get("useRealTime").getAsBoolean(),
                    depot.has("repeatInfinitely") && depot.get("repeatInfinitely").getAsBoolean(),
                    longs(depot.getAsJsonArray("frequencies")), longs(depot.getAsJsonArray("realTimeDepartures")));
        }

        /** These fields written back over a listed depot (a copy). */
        JsonObject restore(JsonObject listed) {
            JsonObject out = listed.deepCopy();
            out.addProperty("useRealTime", useRealTime);
            out.addProperty("repeatInfinitely", repeatInfinitely);
            out.add("frequencies", array(frequencies));
            out.add("realTimeDepartures", array(realTimeDepartures));
            return out;
        }
    }

    public Depot depot(long id) {
        for (Depot d : depots)
            if (d.depotId() == id)
                return d;
        return null;
    }

    public MtrTimetableRecord withState(String newState, long wall) {
        return new MtrTimetableRecord(planSha256, planFile, dimension, newState, wall, depots);
    }

    public String toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("recordVersion", RECORD_VERSION);
        o.addProperty("planSha256", planSha256);
        o.addProperty("planFile", planFile);
        o.addProperty("dimension", dimension);
        o.addProperty("state", state);
        o.addProperty("wallMs", wallMs);
        JsonArray list = new JsonArray();
        for (Depot d : depots) {
            JsonObject j = new JsonObject();
            j.addProperty("depotId", MtrTimetablePlan.formatId(d.depotId()));
            j.addProperty("serviceId", d.serviceId());
            j.addProperty("slots", d.slots());
            j.addProperty("allocated", d.allocated());
            JsonObject orig = new JsonObject();
            orig.addProperty("useRealTime", d.original().useRealTime());
            orig.addProperty("repeatInfinitely", d.original().repeatInfinitely());
            orig.add("frequencies", array(d.original().frequencies()));
            orig.add("realTimeDepartures", array(d.original().realTimeDepartures()));
            j.add("original", orig);
            list.add(j);
        }
        o.add("depots", list);
        return new GsonBuilder().setPrettyPrinting().create().toJson(o) + "\n";
    }

    public static MtrTimetableRecord parse(byte[] bytes) throws Invalid {
        var root = MtrTimetablePlan.Json.read(new String(bytes, StandardCharsets.UTF_8)).asObject();
        root.only("recordVersion", "planSha256", "planFile", "dimension", "state", "wallMs", "depots");
        if (root.integer("recordVersion") != RECORD_VERSION)
            throw new Invalid("record.recordVersion is not " + RECORD_VERSION);
        String hash = root.string("planSha256");
        if (!hash.matches("[0-9a-f]{64}"))
            throw new Invalid("record.planSha256 is not a SHA-256");
        String state = root.string("state");
        if (!List.of(APPLYING, VERIFIED, OFF).contains(state))
            throw new Invalid("record.state '" + state + "' is not known");
        List<Depot> depots = new ArrayList<>();
        var list = root.array("depots");
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < list.items.size(); i++) {
            var d = list.object(i);
            d.only("depotId", "serviceId", "slots", "allocated", "original");
            long id = d.id("depotId");
            if (!seen.add(id))
                throw new Invalid(d.path + ".depotId " + id + " is repeated");
            var orig = d.object("original");
            orig.only("useRealTime", "repeatInfinitely", "frequencies", "realTimeDepartures");
            depots.add(new Depot(id, d.string("serviceId"), (int) d.integer("slots"), (int) d.integer("allocated"),
                    new Original(bool(orig, "useRealTime"), bool(orig, "repeatInfinitely"),
                            integers(orig.array("frequencies")), integers(orig.array("realTimeDepartures")))));
        }
        return new MtrTimetableRecord(hash, root.string("planFile"), root.string("dimension"), state,
                root.integer("wallMs"), depots);
    }

    /** Read the record, or null when there is none. */
    public static MtrTimetableRecord read(Path file) throws IOException, Invalid {
        if (!Files.exists(file))
            return null;
        return parse(Files.readAllBytes(file));
    }

    /** Write through a sibling temporary file and an atomic replace (a plain replace where the disk cannot). */
    public void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, toJson(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean bool(MtrTimetablePlan.Obj o, String key) throws Invalid {
        var n = o.get(key);
        if (n instanceof MtrTimetablePlan.Leaf l && l.value instanceof Boolean b)
            return b;
        throw new Invalid(n.path + " should be true or false");
    }

    private static List<Long> integers(MtrTimetablePlan.Arr a) throws Invalid {
        List<Long> out = new ArrayList<>();
        for (var n : a.items)
            out.add(MtrTimetablePlan.Leaf.integer(n));
        return out;
    }

    static List<Long> longs(JsonArray a) {
        List<Long> out = new ArrayList<>();
        if (a != null)
            for (var e : a)
                out.add(e.getAsLong());
        return out;
    }

    static JsonArray array(List<Long> values) {
        JsonArray a = new JsonArray();
        values.forEach(a::add);
        return a;
    }
}
