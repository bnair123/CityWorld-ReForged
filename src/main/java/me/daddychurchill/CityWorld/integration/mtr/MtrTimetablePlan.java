// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/**
 * A clock-face (periodic) timetable for CityWorld's MTR train depots, written by {@code scripts/mtrnet} and read from
 * the world's {@code data/} folder. Pure: parsing, validation and slot expansion only, no Minecraft or MTR class, so
 * {@code scripts/mtrnet/MtrTimetableChecks.java} runs it in Gradle's check task.
 * <p>
 * MTR's real-time departures are UTC milliseconds of the 86,400,000 ms day. For a service with {@code n} departures a
 * cycle of {@code T} ms, cycle {@code j} and departure {@code k} leave the siding at
 * {@code floorMod(anchor + depotPhase + j*T + floor(k*T/n), 86400000)}: a whole day, the same every day, independent
 * of when the server started.
 */
public final class MtrTimetablePlan {
    public static final int SCHEMA_VERSION = 1;
    public static final String KIND = "cityworld-mtr-timetable";
    public static final long DAY_MS = 86_400_000L;
    /** Largest plan file read (bytes). */
    public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    /** Closest two departures of one depot may be (ms): MTR's densest frequency is 48 a 200 s, about 4.2 s apart. */
    public static final long MIN_GAP_MS = 1_000;
    /**
     * Most departures a day for one depot (one every 4 s; MTR's densest frequency, 48 a 200 s, is 20,736), and for the
     * whole plan: bounds the lists before they are made.
     */
    public static final long MAX_DEPOT_SLOTS = 21_600, MAX_PLAN_SLOTS = 400_000;
    private static final int MAX_DEPTH = 16;
    private static final Pattern ID = Pattern.compile("-?[1-9][0-9]{0,18}");
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    public record World(long seed, String dimension, String mtrVersion) {}

    public record Call(long routeId, int callIndex, long platformId, long stationId, Long arrivalPhaseMs,
            Long departurePhaseMs) {}

    public record Service(String serviceId, String kind, long depotId, String depotName, List<Long> routeIds,
            List<Long> sidingIds, int departuresPerCycle, long depotPhaseMs, List<Call> calls) {
        public Service {
            routeIds = List.copyOf(routeIds);
            sidingIds = List.copyOf(sidingIds);
            calls = List.copyOf(calls);
        }
    }

    public record HubEvent(String serviceId, long routeId, int callIndex, Long arrivalPhaseMs, Long departurePhaseMs) {}

    public record Hub(long stationId, String name, List<HubEvent> events) {
        public Hub {
            events = List.copyOf(events);
        }
    }

    public record Plan(String sha256, String name, World world, long cycleMs, long anchorUtcMsOfDay,
            List<Service> services, List<Hub> hubs) {
        public Plan {
            services = List.copyOf(services);
            hubs = List.copyOf(hubs);
        }

        /** The service's whole day of siding departures, sorted (ms of the UTC day). */
        public long[] slots(Service service) throws Invalid {
            return MtrTimetablePlan.slots(cycleMs, anchorUtcMsOfDay, service.depotPhaseMs(),
                    service.departuresPerCycle());
        }

        public Service byDepot(long depotId) {
            for (Service service : services)
                if (service.depotId() == depotId)
                    return service;
            return null;
        }

        public String shortHash() {
            return sha256.substring(0, 12);
        }
    }

    /** A plan, or a part of one, that cannot be used; the message says where and why. */
    public static final class Invalid extends Exception {
        public Invalid(String message) {
            super(message);
        }
    }

    private MtrTimetablePlan() {
    }

    // --- slots -------------------------------------------------------------------------------------

    /**
     * Every siding departure of one day, sorted. Integer arithmetic throughout (multiplication before division); the
     * list size is checked before it is allocated, and a repeated value is refused rather than merged.
     */
    public static long[] slots(long cycleMs, long anchor, long phase, int perCycle) throws Invalid {
        if (cycleMs <= 0 || DAY_MS % cycleMs != 0)
            throw new Invalid("cycleMs " + cycleMs + " does not divide the day (" + DAY_MS + " ms)");
        if (anchor < 0 || anchor >= DAY_MS)
            throw new Invalid("anchorUtcMsOfDay " + anchor + " is outside [0, " + DAY_MS + ")");
        if (phase < 0 || phase >= cycleMs)
            throw new Invalid("depotPhaseMs " + phase + " is outside [0, " + cycleMs + ")");
        if (perCycle < 1 || perCycle > cycleMs)
            throw new Invalid("departuresPerCycle " + perCycle + " is outside [1, " + cycleMs + "]");
        if (cycleMs / perCycle < MIN_GAP_MS)
            throw new Invalid("departuresPerCycle " + perCycle + " puts departures under " + MIN_GAP_MS + " ms apart");
        long cycles = DAY_MS / cycleMs;
        long count = Math.multiplyExact(cycles, (long) perCycle);
        if (count > MAX_DEPOT_SLOTS)
            throw new Invalid(count + " departures a day is more than " + MAX_DEPOT_SLOTS);
        long[] out = new long[(int) count];
        int i = 0;
        for (long j = 0; j < cycles; j++)
            for (int k = 0; k < perCycle; k++) {
                long within = Math.multiplyExact((long) k, cycleMs) / perCycle;
                long raw = Math.addExact(Math.addExact(anchor, phase), Math.addExact(Math.multiplyExact(j, cycleMs), within));
                out[i++] = Math.floorMod(raw, DAY_MS);
            }
        Arrays.sort(out);
        for (int n = 1; n < out.length; n++)
            if (out[n] == out[n - 1])
                throw new Invalid("departure " + out[n] + " ms occurs twice");
        return out;
    }

    /** Distance round the cycle between two phases (ms). */
    static long circular(long a, long b, long cycle) {
        long d = Math.floorMod(a - b, cycle);
        return Math.min(d, cycle - d);
    }

    // --- ids -----------------------------------------------------------------------------------------

    /** An MTR id as written in a plan: a decimal string that round-trips exactly through a Java long, never 0. */
    public static long parseId(String text) throws Invalid {
        if (text == null || !ID.matcher(text).matches())
            throw new Invalid("id '" + text + "' is not a nonzero decimal string");
        long value;
        try {
            value = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new Invalid("id '" + text + "' is outside the 64-bit range");
        }
        if (!Long.toString(value).equals(text))
            throw new Invalid("id '" + text + "' does not round-trip");
        return value;
    }

    public static String formatId(long id) {
        return Long.toString(id);
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- parsing -------------------------------------------------------------------------------------

    /** Parse and check a plan file's bytes (UTF-8 JSON); nothing about the live world is checked here. */
    public static Plan parse(byte[] bytes) throws Invalid {
        if (bytes.length > MAX_FILE_BYTES)
            throw new Invalid("plan file is larger than " + MAX_FILE_BYTES + " bytes");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new Invalid("plan file is not UTF-8");
        }
        if (text.startsWith("﻿"))
            text = text.substring(1);
        Node root = Json.read(text);
        Obj top = root.asObject();
        top.only("schemaVersion", "kind", "name", "world", "cycleMs", "anchorUtcMsOfDay", "services", "hubs",
                "platformDwells", "source");
        long version = top.integer("schemaVersion");
        if (version != SCHEMA_VERSION)
            throw new Invalid("plan.schemaVersion " + version + " is not supported (want " + SCHEMA_VERSION + ")");
        if (!KIND.equals(top.string("kind")))
            throw new Invalid("plan.kind is not '" + KIND + "'");
        String name = top.optionalString("name", "");
        Obj w = top.object("world");
        w.only("seed", "dimension", "mtrVersion");
        long seed = parseSeed(w.string("seed"), w.path + ".seed");
        String dimension = w.string("dimension");
        if (!DIMENSION.matcher(dimension).matches())
            throw new Invalid(w.path + ".dimension '" + dimension + "' is not a dimension id");
        String mtrVersion = w.string("mtrVersion");
        if (mtrVersion.isBlank())
            throw new Invalid(w.path + ".mtrVersion is empty");
        World world = new World(seed, dimension, mtrVersion);
        long cycle = top.integer("cycleMs");
        if (cycle <= 0 || DAY_MS % cycle != 0)
            throw new Invalid("plan.cycleMs " + cycle + " is not a positive divisor of " + DAY_MS);
        long anchor = top.integer("anchorUtcMsOfDay");
        if (anchor < 0 || anchor >= DAY_MS)
            throw new Invalid("plan.anchorUtcMsOfDay " + anchor + " is outside [0, " + DAY_MS + ")");
        if (top.has("platformDwells") && !top.array("platformDwells").items.isEmpty())
            throw new Invalid("plan.platformDwells: dwell changes are not supported by this version (dispatch only)");
        if (top.has("source"))
            top.object("source"); // provenance, kept by the planner; only its shape is checked

        Arr list = top.array("services");
        if (list.items.isEmpty())
            throw new Invalid("plan.services is empty");
        List<Service> services = new ArrayList<>();
        Set<String> serviceIds = new HashSet<>();
        Set<Long> depots = new HashSet<>(), routes = new HashSet<>(), sidings = new HashSet<>();
        long total = 0;
        for (int i = 0; i < list.items.size(); i++) {
            Service service = service(list.object(i), cycle, anchor);
            if (!serviceIds.add(service.serviceId()))
                throw new Invalid(list.path + "[" + i + "].serviceId '" + service.serviceId() + "' is repeated");
            if (!depots.add(service.depotId()))
                throw new Invalid(list.path + "[" + i + "].depotId " + service.depotId() + " is in two services");
            for (long route : service.routeIds())
                if (!routes.add(route))
                    throw new Invalid(list.path + "[" + i + "].routeIds: route " + route + " is in two services");
            for (long siding : service.sidingIds())
                if (!sidings.add(siding))
                    throw new Invalid(list.path + "[" + i + "].sidingIds: siding " + siding + " is in two services");
            total += (DAY_MS / cycle) * service.departuresPerCycle();
            if (total > MAX_PLAN_SLOTS)
                throw new Invalid("plan has more than " + MAX_PLAN_SLOTS + " departures a day");
            services.add(service);
        }
        List<Hub> hubs = new ArrayList<>();
        if (top.has("hubs")) {
            Arr hubList = top.array("hubs");
            Set<Long> stations = new HashSet<>();
            for (int i = 0; i < hubList.items.size(); i++) {
                Hub hub = hub(hubList.object(i), cycle, services);
                if (!stations.add(hub.stationId()))
                    throw new Invalid(hubList.path + "[" + i + "].stationId " + hub.stationId() + " is repeated");
                hubs.add(hub);
            }
        }
        Plan plan = new Plan(sha256(bytes), name, world, cycle, anchor, services, hubs);
        for (Service service : services)
            plan.slots(service); // every list must expand
        return plan;
    }

    private static long parseSeed(String text, String path) throws Invalid {
        if (text == null || !text.matches("-?(0|[1-9][0-9]{0,18})"))
            throw new Invalid(path + " '" + text + "' is not a decimal string");
        try {
            long value = Long.parseLong(text);
            if (!Long.toString(value).equals(text))
                throw new Invalid(path + " '" + text + "' does not round-trip");
            return value;
        } catch (NumberFormatException e) {
            throw new Invalid(path + " '" + text + "' is outside the 64-bit range");
        }
    }

    private static Service service(Obj o, long cycle, long anchor) throws Invalid {
        o.only("serviceId", "kind", "depotId", "depotName", "routeIds", "sidingIds", "departuresPerCycle",
                "depotPhaseMs", "calls");
        String serviceId = o.string("serviceId");
        if (serviceId.isBlank())
            throw new Invalid(o.path + ".serviceId is empty");
        String kind = o.string("kind");
        if (kind.isBlank())
            throw new Invalid(o.path + ".kind is empty");
        long depotId = o.id("depotId");
        String depotName = o.optionalString("depotName", "");
        List<Long> routeIds = o.ids("routeIds", false);
        List<Long> sidingIds = o.has("sidingIds") ? o.ids("sidingIds", true) : List.of();
        long perCycle = o.integer("departuresPerCycle");
        if (perCycle < 1 || perCycle > cycle)
            throw new Invalid(o.path + ".departuresPerCycle " + perCycle + " is outside [1, " + cycle + "]");
        long phase = o.integer("depotPhaseMs");
        if (phase < 0 || phase >= cycle)
            throw new Invalid(o.path + ".depotPhaseMs " + phase + " is outside [0, " + cycle + ")");
        try {
            slots(cycle, anchor, phase, (int) perCycle);
        } catch (Invalid e) {
            throw new Invalid(o.path + ": " + e.getMessage());
        }
        List<Call> calls = new ArrayList<>();
        if (o.has("calls")) {
            Arr list = o.array("calls");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < list.items.size(); i++) {
                Obj c = list.object(i);
                c.only("routeId", "callIndex", "platformId", "stationId", "arrivalPhaseMs", "departurePhaseMs");
                long route = c.id("routeId");
                if (!routeIds.contains(route))
                    throw new Invalid(c.path + ".routeId " + route + " is not one of the service's routes");
                long index = c.integer("callIndex");
                if (index < 0 || index > 4096)
                    throw new Invalid(c.path + ".callIndex " + index + " is out of range");
                if (!seen.add(route + "/" + index))
                    throw new Invalid(c.path + ": call " + index + " of route " + route + " is repeated");
                Long arrival = c.optionalPhase("arrivalPhaseMs", cycle), departure = c.optionalPhase("departurePhaseMs", cycle);
                if (arrival == null && departure == null)
                    throw new Invalid(c.path + " has neither an arrival nor a departure phase");
                calls.add(new Call(route, (int) index, c.id("platformId"), c.id("stationId"), arrival, departure));
            }
        }
        return new Service(serviceId, kind, depotId, depotName, routeIds, sidingIds, (int) perCycle, phase, calls);
    }

    private static Hub hub(Obj o, long cycle, List<Service> services) throws Invalid {
        o.only("stationId", "name", "events");
        long station = o.id("stationId");
        String name = o.optionalString("name", "");
        Arr list = o.array("events");
        if (list.items.isEmpty())
            throw new Invalid(list.path + " is empty");
        Map<String, Service> byId = new HashMap<>();
        for (Service s : services)
            byId.put(s.serviceId(), s);
        List<HubEvent> events = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < list.items.size(); i++) {
            Obj e = list.object(i);
            e.only("serviceId", "routeId", "callIndex", "arrivalPhaseMs", "departurePhaseMs");
            Service service = byId.get(e.string("serviceId"));
            if (service == null)
                throw new Invalid(e.path + ".serviceId '" + e.string("serviceId") + "' is not a planned service");
            long route = e.id("routeId");
            long index = e.integer("callIndex");
            Call call = null;
            for (Call c : service.calls())
                if (c.routeId() == route && c.callIndex() == index)
                    call = c;
            if (call == null)
                throw new Invalid(e.path + ": call " + index + " of route " + route + " is not in the service's calls");
            if (call.stationId() != station)
                throw new Invalid(e.path + ": call " + index + " of route " + route + " is not at station " + station);
            Long arrival = e.optionalPhase("arrivalPhaseMs", cycle), departure = e.optionalPhase("departurePhaseMs", cycle);
            if (arrival == null && departure == null)
                throw new Invalid(e.path + " has neither an arrival nor a departure phase");
            // a pulse event is one of the call's n departures a cycle: the call's phase plus floor(k*T/n), to 1 ms
            int k = ordinal(call.arrivalPhaseMs(), arrival, cycle, service.departuresPerCycle());
            int kd = ordinal(call.departurePhaseMs(), departure, cycle, service.departuresPerCycle());
            if (k < 0 && arrival != null || kd < 0 && departure != null || arrival != null && departure != null && k != kd)
                throw new Invalid(e.path + ": phase does not follow from the call's phase and the service's frequency");
            if (!seen.add(service.serviceId() + "/" + route + "/" + index + "/" + Math.max(k, kd)))
                throw new Invalid(e.path + " is repeated");
            events.add(new HubEvent(service.serviceId(), route, (int) index, arrival, departure));
        }
        return new Hub(station, name, events);
    }

    /** Which of the n departures a cycle an event phase is (to 1 ms), or -1. */
    private static int ordinal(Long base, Long event, long cycle, int perCycle) {
        if (base == null || event == null)
            return -1;
        for (int k = 0; k < perCycle; k++)
            if (circular(event, base + (long) k * cycle / perCycle, cycle) <= 1)
                return k;
        return -1;
    }

    // --- a strict JSON tree: duplicate keys, trailing data and non-integral numbers are errors -------------

    static sealed class Node permits Obj, Arr, Leaf {
        final String path;

        Node(String path) {
            this.path = path;
        }

        Obj asObject() throws Invalid {
            if (this instanceof Obj o)
                return o;
            throw new Invalid(path + " should be an object");
        }
    }

    static final class Obj extends Node {
        final Map<String, Node> fields = new LinkedHashMap<>();

        Obj(String path) {
            super(path);
        }

        void only(String... keys) throws Invalid {
            List<String> allowed = Arrays.asList(keys);
            for (String key : fields.keySet())
                if (!allowed.contains(key))
                    throw new Invalid(path + "." + key + " is not a known field");
        }

        boolean has(String key) {
            return fields.containsKey(key);
        }

        Node get(String key) throws Invalid {
            Node n = fields.get(key);
            if (n == null)
                throw new Invalid(path + "." + key + " is missing");
            return n;
        }

        Obj object(String key) throws Invalid {
            Node n = get(key);
            if (n instanceof Obj o)
                return o;
            throw new Invalid(n.path + " should be an object");
        }

        Arr array(String key) throws Invalid {
            Node n = get(key);
            if (n instanceof Arr a)
                return a;
            throw new Invalid(n.path + " should be an array");
        }

        String string(String key) throws Invalid {
            Node n = get(key);
            if (n instanceof Leaf l && l.value instanceof String s)
                return s;
            throw new Invalid(n.path + " should be a string");
        }

        String optionalString(String key, String otherwise) throws Invalid {
            return has(key) ? string(key) : otherwise;
        }

        long integer(String key) throws Invalid {
            return Leaf.integer(get(key));
        }

        Long optionalPhase(String key, long cycle) throws Invalid {
            if (!has(key) || get(key) instanceof Leaf l && l.value == Leaf.NULL)
                return null;
            long v = integer(key);
            if (v < 0 || v >= cycle)
                throw new Invalid(path + "." + key + " " + v + " is outside [0, " + cycle + ")");
            return v;
        }

        long id(String key) throws Invalid {
            try {
                return parseId(string(key));
            } catch (Invalid e) {
                throw new Invalid(path + "." + key + ": " + e.getMessage());
            }
        }

        /** A non-empty list of distinct ids; {@code sorted}: also in ascending order. */
        List<Long> ids(String key, boolean sorted) throws Invalid {
            Arr a = array(key);
            if (a.items.isEmpty())
                throw new Invalid(a.path + " is empty");
            List<Long> out = new ArrayList<>();
            for (int i = 0; i < a.items.size(); i++) {
                Node n = a.items.get(i);
                if (!(n instanceof Leaf l && l.value instanceof String s))
                    throw new Invalid(n.path + " should be a string id");
                long id;
                try {
                    id = parseId(s);
                } catch (Invalid e) {
                    throw new Invalid(n.path + ": " + e.getMessage());
                }
                if (out.contains(id))
                    throw new Invalid(n.path + ": id " + id + " is repeated");
                if (sorted && !out.isEmpty() && out.getLast() > id)
                    throw new Invalid(n.path + ": ids are not in ascending order");
                out.add(id);
            }
            return Collections.unmodifiableList(out);
        }
    }

    static final class Arr extends Node {
        final List<Node> items = new ArrayList<>();

        Arr(String path) {
            super(path);
        }

        Obj object(int i) throws Invalid {
            Node n = items.get(i);
            if (n instanceof Obj o)
                return o;
            throw new Invalid(n.path + " should be an object");
        }
    }

    static final class Leaf extends Node {
        static final Object NULL = new Object();
        final Object value; // String, BigDecimal, Boolean or NULL

        Leaf(String path, Object value) {
            super(path);
            this.value = value;
        }

        static long integer(Node n) throws Invalid {
            if (n instanceof Leaf l && l.value instanceof BigDecimal d) {
                try {
                    return d.longValueExact();
                } catch (ArithmeticException e) {
                    throw new Invalid(n.path + " " + d + " is not a 64-bit integer");
                }
            }
            throw new Invalid(n.path + " should be an integer");
        }
    }

    static final class Json {
        private Json() {
        }

        static Node read(String text) throws Invalid {
            try (JsonReader reader = new JsonReader(new StringReader(text))) {
                reader.setLenient(false);
                Node root = value(reader, "plan", 0);
                if (reader.peek() != JsonToken.END_DOCUMENT)
                    throw new Invalid("plan file has data after its JSON value");
                return root;
            } catch (IOException | IllegalStateException | NumberFormatException e) {
                throw new Invalid("plan file is not valid JSON: " + e.getMessage());
            }
        }

        private static Node value(JsonReader r, String path, int depth) throws IOException, Invalid {
            if (depth > MAX_DEPTH)
                throw new Invalid(path + " is nested too deeply");
            switch (r.peek()) {
                case BEGIN_OBJECT -> {
                    Obj o = new Obj(path);
                    r.beginObject();
                    while (r.hasNext()) {
                        String key = r.nextName();
                        if (o.fields.containsKey(key))
                            throw new Invalid(path + "." + key + " appears twice");
                        o.fields.put(key, value(r, path + "." + key, depth + 1));
                    }
                    r.endObject();
                    return o;
                }
                case BEGIN_ARRAY -> {
                    Arr a = new Arr(path);
                    r.beginArray();
                    while (r.hasNext())
                        a.items.add(value(r, path + "[" + a.items.size() + "]", depth + 1));
                    r.endArray();
                    return a;
                }
                case STRING -> {
                    return new Leaf(path, r.nextString());
                }
                case NUMBER -> {
                    String literal = r.nextString();
                    BigDecimal d = new BigDecimal(literal);
                    if (d.scale() > 0 && d.stripTrailingZeros().scale() > 0 || literal.contains(".") || literal.contains("e")
                            || literal.contains("E"))
                        throw new Invalid(path + " " + literal + " is not written as an integer");
                    return new Leaf(path, d);
                }
                case BOOLEAN -> {
                    return new Leaf(path, r.nextBoolean());
                }
                case NULL -> {
                    r.nextNull();
                    return new Leaf(path, Leaf.NULL);
                }
                default -> throw new Invalid(path + " is not a JSON value");
            }
        }
    }
}
