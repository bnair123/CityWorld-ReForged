// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr.bench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import me.daddychurchill.CityWorld.CityWorldMod;
import me.daddychurchill.CityWorld.integration.mtr.MtrFastPath;
import me.daddychurchill.CityWorld.integration.mtr.MtrRails;
import me.daddychurchill.CityWorld.integration.mtr.MtrStations.BenchBridge;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Driver for a marked, fresh flat world. All MTR writes use its existing message queue. */
public final class MtrBench {
    private static final long DAY = 86_400_000, LEAD = 45_000, PILOT_INTERVAL = 360_000;
    /** MTR's simulator (and telemetry) id for the overworld: a slash where the resource location has a colon. */
    private static final String DIMENSION = "minecraft/overworld";

    private final JsonObject report = new JsonObject();
    private final Map<String, MtrRails.Rail> rails = new LinkedHashMap<>();
    private final Map<Edge, String> railNames = new HashMap<>();
    /** Each rail's signal colours: a fixture rail may sit in several blocks (a crossing node's and its pocket's). */
    private final Map<String, Set<Integer>> colours = new HashMap<>();
    /** Where trains turn: the legacy gates' one place, or a layout fixture's "places" (pockets, centre tracks, a loop). */
    private final Map<String, Place> places = new LinkedHashMap<>();
    private final Map<String, JsonObject> platforms = new HashMap<>();
    private final List<Source> sources = new ArrayList<>();
    private final JsonArray results = new JsonArray();
    private JsonObject fixture;
    private MinecraftServer server;
    private Path reportFile;
    private BenchBridge bridge;
    private BenchView view;
    private Object sim;
    private long deadline, generationRequest;
    private int sweepIndex, ticks;
    private Stage stage;
    private Trial trial;

    private enum Stage { READY, CALLBACK, GENERATED, RUNNING, FINISHED }

    private record Edge(List<Integer> from, List<Integer> to) {
        Edge reverse() {
            return new Edge(to, from);
        }
    }

    /**
     * Where a train turns: it enters on {@code entry}, reverses on {@code reversal} (null: a loop, no reversal) and has
     * turned once its tail is past the end of {@code exit}. The legacy gates' exit rail runs against its travel.
     */
    private record Place(String name, String entry, String reversal, String exit, boolean exitForward) {}

    private static final class Source {
        final JsonObject spec;
        final long id, sidingId;
        final String name, siding;
        final List<String> calls;
        Object liveSiding;
        Place place;
        double entry, reverse, exit;
        long feederMs, dutyMs;

        Source(JsonObject spec, long sidingId, List<String> calls) {
            this.spec = spec;
            this.id = number(spec, "id");
            this.name = string(spec, "name");
            this.siding = string(spec, "siding");
            this.sidingId = sidingId;
            this.calls = calls;
        }
    }

    private static final class Slot {
        final JsonObject json = new JsonObject();
        final long scheduled, millisOfDay;
        Object vehicle;
        boolean reversed;
        int reversals;

        Slot(Source source, long scheduled, long due) {
            this.scheduled = scheduled;
            millisOfDay = Math.floorMod(scheduled, DAY);
            json.addProperty("depotId", source.id);
            json.addProperty("depot", source.name);
            json.addProperty("scheduledMs", scheduled);
            json.addProperty("millisOfDay", millisOfDay);
            json.addProperty("dueMs", due);
        }
    }

    private record Trial(JsonObject json, Map<Source, Map<Long, Slot>> slots, boolean pilot, long endMs) {}

    private MtrBench() {}

    public static void register() {
        String manifest = System.getProperty("cityworld.mtrBench");
        if (manifest != null)
            NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> new MtrBench().start(event.getServer(), manifest));
    }

    private void start(MinecraftServer server, String manifest) {
        this.server = server;
        reportFile = server.getServerDirectory().resolve("logs/cityworld-mtr-bench.json");
        report.addProperty("schema", 1);
        report.addProperty("runId", System.getProperty("cityworld.mtrBenchRunId", UUID.randomUUID().toString()));
        report.addProperty("status", "starting");
        report.addProperty("dimension", DIMENSION);
        report.add("points", results);
        try {
            String version = ModList.get().getModContainerById("mtr")
                    .map(mod -> mod.getModInfo().getVersion().toString()).orElse("");
            report.addProperty("mtrVersion", version);
            require(version.equals("4.1.0-beta.2"), "requires MTR 4.1.0-beta.2+1.21.1");
            require(server.isDedicatedServer() && server.overworld().getSeed() == 8675309
                    && server.overworld().getChunkSource().getGenerator() instanceof FlatLevelSource,
                    "requires a dedicated flat world with seed 8675309");
            Path world = server.getWorldPath(LevelResource.ROOT);
            Path marker = world.resolve("cityworld-mtr-bench.marker");
            require(Files.isRegularFile(marker) && Files.readString(marker).strip().equals(string(report, "runId")),
                    "missing bench-world marker for this run");
            require("5".equals(System.getProperty("cityworld.mtrTelemetry")), "requires telemetry at 5 ticks");
            JsonObject config = read(server.getServerDirectory().resolve("config/mtr.json"));
            require(!config.getAsJsonObject("server").get("useThreadedSimulation").getAsBoolean(),
                    "requires MTR simulation on the server thread");
            Path path = Path.of(manifest);
            fixture = read(path);
            report.add("fixture", fixture);
            report.addProperty("manifestSha256", HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))));
            Path provenance = server.getServerDirectory().resolve("bench-artifacts.json");
            if (Files.isRegularFile(provenance))
                report.add("artifacts", read(provenance));
            loadRails();
            require(!fixture.getAsJsonArray("points").isEmpty(), "empty sweep");
            Files.move(marker, world.resolve("cityworld-mtr-bench.started"));
            bridge = new BenchBridge(server, server.overworld());
            view = new BenchView();
            waitFor(Stage.READY);
            write();
            NeoForge.EVENT_BUS.addListener(this::tick);
        } catch (Exception | LinkageError e) {
            fail(e);
        }
    }

    private void tick(ServerTickEvent.Post event) {
        if (stage == Stage.FINISHED || event.getServer() != server || ++ticks % 5 != 0)
            return;
        try {
            require(stage == Stage.RUNNING || System.currentTimeMillis() < deadline,
                    "MTR timed out in " + stage + " (" + report.get("status") + ")");
            switch (stage) {
                case READY -> {
                    if (bridge.ready() && (sim = view.simulator(DIMENSION)) != null)
                        publishRails();
                }
                case GENERATED -> generated();
                case RUNNING -> observe();
                default -> { }
            }
        } catch (Exception | LinkageError e) {
            fail(e);
        }
    }

    private void loadRails() {
        for (var el : fixture.getAsJsonArray("rails")) {
            JsonObject spec = el.getAsJsonObject();
            String name = string(spec, "name");
            var a = node(spec.getAsJsonArray("a"));
            var b = node(spec.getAsJsonArray("b"));
            Set<Integer> blocks = new TreeSet<>();
            if (spec.has("signal"))
                blocks.add(integer(spec, "signal"));
            if (spec.has("signals"))
                spec.getAsJsonArray("signals").forEach(colour -> blocks.add(colour.getAsInt()));
            require(blocks.stream().allMatch(colour -> colour > 0 && colour <= 0xFFFFFF), "invalid signal colour on " + name);
            var rail = new MtrRails.Rail(a, a.dir(), b, b.dir(), flag(spec, "platform"), flag(spec, "siding"),
                    integer(spec, "speed"), integer(spec, "back"), flag(spec, "turnBack"), false,
                    blocks.isEmpty() ? 0 : blocks.iterator().next());
            colours.put(name, Set.copyOf(blocks));
            Edge edge = new Edge(position(a), position(b));
            require(!edge.from.equals(edge.to) && a.dir() >= 0 && a.dir() < 8 && b.dir() >= 0 && b.dir() < 8
                    && rail.speed() >= 0 && rail.back() >= 0 && rail.speed() + rail.back() > 0, "invalid rail " + name);
            require(rails.putIfAbsent(name, rail) == null && railNames.putIfAbsent(edge, name) == null
                    && railNames.putIfAbsent(edge.reverse(), name) == null, "duplicate rail " + name);
        }
        if (!fixture.has("places")) {
            for (String name : List.of("entry", "reversal", "exit"))
                require(rails.containsKey(gate(name)), "unknown gate " + name);
            places.put("", new Place("", gate("entry"), gate("reversal"), gate("exit"), false));
            return;
        }
        for (var el : fixture.getAsJsonArray("places")) {
            JsonObject spec = el.getAsJsonObject();
            String reversal = spec.has("reversal") ? string(spec, "reversal") : null;
            Place place = new Place(string(spec, "name"), string(spec, "entry"), reversal, string(spec, "exit"), true);
            require(!place.name().isEmpty() && places.putIfAbsent(place.name(), place) == null, "duplicate place " + place.name());
            for (String rail : java.util.Arrays.asList(place.entry(), place.reversal(), place.exit()))
                require(rail == null || rails.containsKey(rail), "unknown rail in place " + place.name());
            require(reversal == null || rails.get(reversal).turnBack(), "reversal rail of " + place.name() + " cannot turn back");
        }
        require(!places.isEmpty() && places.values().stream().map(Place::entry).distinct().count() == places.size(),
                "no places, or places sharing an entry rail");
    }

    /** The rail as MTR's update takes it, in every one of its blocks. */
    private JsonObject railJson(String name) {
        JsonObject json = rails.get(name).json();
        JsonArray list = new JsonArray();
        colours.get(name).forEach(list::add);
        json.add("signalColors", list);
        return json;
    }

    private JsonObject signalJson(String name) {
        JsonObject json = rails.get(name).signalJson();
        JsonArray list = new JsonArray();
        colours.get(name).forEach(list::add);
        json.add("signalColorsAdd", list);
        json.add("signalColorsRemove", new JsonArray());
        return json;
    }

    private void publishRails() throws Exception {
        for (String key : List.of("rails", "stations", "depots", "routes", "platforms", "sidings"))
            require(((Collection<?>) view.get(sim, key)).isEmpty(), "fixture world already has MTR " + key);
        report.addProperty("mtrOriginMs", now());
        report.addProperty("wallOriginMs", System.currentTimeMillis());
        report.addProperty("tickOrigin", server.getTickCount());
        report.addProperty("status", "publishing");
        write();
        JsonArray track = new JsonArray(), signals = new JsonArray();
        for (String name : rails.keySet()) {
            track.add(railJson(name));
            if (!colours.get(name).isEmpty())
                signals.add(signalJson(name));
        }
        update(request("rails", track), ignored ->
                update(request("signalModifications", signals), acknowledged -> {
                    verifyRails();
                    publishAreas();
                }));
    }

    private void verifyRails() throws Exception {
        JsonObject lengths = new JsonObject();
        for (Object actual : (Collection<?>) view.get(sim, "rails")) {
            Edge edge = new Edge(view.position(view.get(actual, "position1")), view.position(view.get(actual, "position2")));
            String name = railNames.get(edge);
            require(name != null && !lengths.has(name), "unexpected rail " + edge);
            var rail = rails.get(name);
            boolean forward = forward(name, edge);
            require(((Number) view.get(actual, forward ? "speedLimit1" : "speedLimit2")).intValue() == rail.speed()
                    && ((Number) view.get(actual, forward ? "speedLimit2" : "speedLimit1")).intValue() == rail.back()
                    && view.call(actual, "isPlatform").equals(rail.platform())
                    && view.call(actual, "isSiding").equals(rail.siding())
                    && view.call(actual, "canTurnBack").equals(rail.turnBack()), "rail flags or speeds changed for " + name);
            Set<?> colours = (Set<?>) view.call(actual, "getSignalColors");
            require(colours.size() == this.colours.get(name).size() && colours.containsAll(this.colours.get(name)),
                    "signal group changed for " + name);
            double length = view.number(view.get(actual, "railMath"), "getLength").doubleValue();
            require(Double.isFinite(length) && length > 0, "invalid MTR arc length for " + name);
            lengths.addProperty(name, length);
        }
        require(lengths.size() == rails.size(), "MTR did not index all fixture rails");
        report.add("railLengths", lengths);
    }

    private void publishAreas() throws Exception {
        JsonArray stations = new JsonArray(), depots = new JsonArray();
        for (var item : fixture.getAsJsonArray("stations"))
            stations.add(area(item.getAsJsonObject(), false));
        for (var item : fixture.getAsJsonArray("depots")) {
            JsonObject spec = item.getAsJsonObject(), depot = area(spec, true);
            depot.addProperty("useRealTime", true);
            depot.add("realTimeDepartures", spec.getAsJsonArray("realTimeDepartures").deepCopy());
            require(depot.getAsJsonArray("realTimeDepartures").isEmpty(), "initial depot timetable must be empty");
            depots.add(depot);
        }
        JsonObject request = request("stations", stations);
        request.add("depots", depots);
        update(request, ignored -> list(this::publishRoutes));
    }

    private void publishRoutes(JsonObject listed) throws Exception {
        JsonArray platformUpdates = new JsonArray(), routeUpdates = new JsonArray();
        JsonArray sidingUpdates = new JsonArray(), depotUpdates = new JsonArray();
        JsonObject resolved = new JsonObject();
        for (var el : fixture.getAsJsonArray("platforms")) {
            JsonObject spec = el.getAsJsonObject();
            String name = string(spec, "rail");
            JsonObject p = savedRail(listed, "platforms", name);
            verifyOwner("platforms", number(p, "id"), number(spec, "stationId"));
            p.addProperty("name", name);
            p.addProperty("dwellTime", integer(spec, "dwellMs"));
            platformUpdates.add(p);
            platforms.put(name, p);
            resolved.addProperty(name, number(p, "id"));
        }
        Map<Long, List<String>> calls = new HashMap<>();
        for (var el : fixture.getAsJsonArray("routes")) {
            JsonObject spec = el.getAsJsonObject();
            long id = number(spec, "id");
            List<String> names = strings(spec.getAsJsonArray("platforms"));
            calls.put(id, names);
            List<JsonObject> stops = names.stream().map(platforms::get).toList();
            require(stops.stream().noneMatch(java.util.Objects::isNull), "unknown route platform");
            routeUpdates.add(bridge.route(id, string(spec, "name"), integer(spec, "colour"), stops));
        }
        for (var item : fixture.getAsJsonArray("depots")) {
            JsonObject spec = item.getAsJsonObject();
            long id = number(spec, "id");
            String siding = string(spec, "siding");
            JsonObject depot = byId(listed, "depots", id);
            JsonObject saved = savedRail(listed, "sidings", siding);
            long sidingId = number(saved, "id");
            Object owner = verifyOwner("sidings", sidingId, id);
            require(((Collection<?>) view.get(owner, "savedRails")).size() == 1, "expected one siding for depot " + id);
            JsonArray ids = spec.getAsJsonArray("routeIds");
            List<String> expected = new ArrayList<>();
            for (var el : ids)
                for (String name : calls.get(el.getAsLong()))
                    if (expected.isEmpty() || !expected.getLast().equals(name))
                        expected.add(name);
            require(expected.size() >= 2, "each depot needs at least two distinct platform calls");
            sources.add(new Source(spec, sidingId, expected));
            depot.add("routeIds", ids.deepCopy());
            depotUpdates.add(depot);
            saved.add("vehicleCars", bridge.localCars(Math.min(96, saved.get("railLength").getAsDouble())));
            saved.addProperty("maxVehicles", 2);
            saved.addProperty("delayedVehicleSpeedIncreasePercentage", 0);
            saved.addProperty("delayedVehicleReduceDwellTimePercentage", 0);
            saved.addProperty("earlyVehicleIncreaseDwellTime", false);
            sidingUpdates.add(saved);
            resolved.addProperty(siding, sidingId);
        }
        require(!sources.isEmpty(), "no source depots");
        steer(calls);
        report.add("savedRailIds", resolved);
        JsonObject request = request("routes", routeUpdates);
        request.add("depots", depotUpdates);
        request.add("platforms", platformUpdates);
        request.add("sidings", sidingUpdates);
        update(request, ignored -> install(pilot()));
    }

    /**
     * A route's "avoid" rails cost its hops an hour each in CityWorld's depot path search (MtrFastPath), as the twin
     * pockets' design steers each service to its pocket. A fixture without "avoid" sets none: steering stays empty.
     */
    private void steer(Map<Long, List<String>> calls) {
        Map<Long, Set<String>> rules = new HashMap<>();
        JsonObject record = new JsonObject();
        for (var el : fixture.getAsJsonArray("routes")) {
            JsonObject spec = el.getAsJsonObject();
            if (!spec.has("avoid"))
                continue;
            Set<String> keys = new HashSet<>();
            for (String name : strings(spec.getAsJsonArray("avoid"))) {
                MtrRails.Rail rail = rails.get(name);
                require(rail != null, "unknown avoided rail " + name);
                keys.add(MtrFastPath.steerKey(rail.a().x(), rail.a().y(), rail.a().z(), rail.b().x(), rail.b().y(),
                        rail.b().z()));
            }
            for (String platform : calls.get(number(spec, "id"))) {
                require(rules.putIfAbsent(number(platforms.get(platform), "id"), keys) == null,
                        "platform " + platform + " is steered by two routes");
                record.add(platform, spec.getAsJsonArray("avoid").deepCopy());
            }
        }
        require(rules.isEmpty() || MtrFastPath.on(), "steering needs CityWorld's depot path search (cityworld.mtrFastPath)");
        MtrFastPath.steer(rules);
        if (!rules.isEmpty())
            report.add("steering", record);
    }

    private Object verifyOwner(String type, long rail, long expected) throws Exception {
        Object owner = view.get(view.byId(sim, type, rail), "area");
        require(owner != null && view.number(owner, "getId").longValue() == expected, "wrong area for " + type + " " + rail);
        return owner;
    }


    private Trial pilot() throws Exception {
        JsonObject details = new JsonObject();
        report.add("pilot", details);
        long start = sameDay(now() + LEAD, sources.size() * PILOT_INTERVAL);
        Trial result = newTrial(details, true, start + sources.size() * PILOT_INTERVAL);
        for (int i = 0; i < sources.size(); i++) {
            long time = start + PILOT_INTERVAL * i;
            addSlot(result, sources.get(i), time, time);
        }
        return result;
    }

    private Trial sweep(JsonObject spec) throws Exception {
        JsonObject details = spec.deepCopy();
        JsonObject timing = fixture.getAsJsonObject("timing");
        long duty = sources.stream().mapToLong(source -> source.dutyMs).max().orElseThrow();
        long feeder = sources.stream().mapToLong(source -> source.feederMs).max().orElseThrow();
        long warmup = Math.max(Math.max(300_000, integer(timing, "warmupMs")), 2 * duty);
        long window = Math.max(300_000, integer(timing, "windowMs"));
        int cycle = spec.has("cycleMs") ? integer(spec, "cycleMs") : 0;
        double rate = cycle == 0 ? spec.get("turnsPerMin").getAsDouble() : 0;
        int burst = cycle == 0 ? 0 : integer(spec, "burst");
        int spacing = cycle == 0 ? 0 : integer(spec, "spacingMs");
        require(cycle == 0 ? rate >= 0.25 && rate <= 20
                : cycle >= 60_000 && burst > 0 && spacing > 0 && (burst - 1L) * spacing < 60_000, "invalid offered load");
        if (cycle > 0) {
            warmup = ((warmup + cycle - 1) / cycle) * cycle;
            window = Math.max(3, (window + cycle - 1) / cycle) * cycle;
        }
        long duration = warmup + 2 * window;
        long offset = spec.has("offsetMs") ? integer(spec, "offsetMs") : 0;
        require(offset >= 0 && offset < 600_000, "offset outside 0–599999 ms");
        long origin = sameDay(now() + LEAD + offset, feeder + duration + duty + 60_000) + feeder;
        long firstWindow = origin + warmup;
        long end = origin + duration + duty + 60_000;
        details.addProperty("warmupStartMs", origin);
        details.addProperty("window1StartMs", firstWindow);
        details.addProperty("window2StartMs", firstWindow + window);
        details.addProperty("windowEndMs", origin + duration);
        details.addProperty("endMs", end);
        results.add(details);
        Trial result = newTrial(details, false, end);
        for (int i = 0; ; i++) {
            long phase = cycle > 0 ? (long) (i / burst) * cycle + (i % burst) * (long) spacing
                    : Math.round(i * 60_000.0 / rate);
            if (phase >= duration)
                return result;
            Source source = sources.get(i % sources.size());
            long due = origin + phase;
            addSlot(result, source, due - source.feederMs, due);
        }
    }

    private Trial newTrial(JsonObject details, boolean pilot, long end) {
        details.add("slots", new JsonArray());
        Map<Source, Map<Long, Slot>> slots = new LinkedHashMap<>();
        sources.forEach(source -> slots.put(source, new LinkedHashMap<>()));
        return new Trial(details, slots, pilot, end);
    }

    private static void addSlot(Trial trial, Source source, long schedule, long due) {
        Slot slot = new Slot(source, schedule, due);
        require(trial.slots.get(source).putIfAbsent(slot.millisOfDay, slot) == null, "duplicate departure");
        trial.json.getAsJsonArray("slots").add(slot.json);
    }

    private void install(Trial next) throws Exception {
        trial = next;
        report.addProperty("status", next.pilot ? "pilot" : "sweep");
        write();
        list(listed -> {
            JsonArray depots = new JsonArray(), sidings = new JsonArray();
            for (Source source : sources) {
                JsonObject depot = byId(listed, "depots", source.id);
                JsonObject siding = byId(listed, "sidings", source.sidingId);
                List<Long> departures = trial.slots.get(source).keySet().stream().sorted().toList();
                JsonArray times = new JsonArray();
                departures.forEach(value -> times.add(value));
                depot.add("realTimeDepartures", times);
                depot.addProperty("useRealTime", true);
                depot.addProperty("repeatInfinitely", false);
                depots.add(depot);
                int spare = integer(fixture.getAsJsonObject("timing"), "fleetSpare");
                require(spare >= 2 && spare <= 100, "invalid fleet spare");
                int fleet = next.pilot ? 2 : rollingLoad(departures, source.dutyMs) + spare;
                siding.addProperty("maxVehicles", fleet);
                sidings.add(siding);
            }
            JsonObject request = request("depots", depots);
            request.add("sidings", sidings);
            update(request, ignored -> {
                generationRequest = now();
                bridge.generate(sources.stream().mapToLong(source -> source.id).toArray());
                waitFor(Stage.GENERATED);
            });
        });
    }

    private void generated() throws Exception {
        for (Source source : sources) {
            Object depot = view.byId(sim, "depots", source.id);
            if (view.number(depot, "getLastGeneratedMillis").longValue() < generationRequest)
                return;
            String status = view.call(depot, "getLastGeneratedStatus").toString();
            require(status.equals("SUCCESSFUL"), "MTR path generation for " + source.name + ": " + status);
        }
        list(listed -> {
            long first = trial.slots.values().stream().flatMap(slots -> slots.values().stream())
                    .mapToLong(slot -> slot.scheduled).min().orElseThrow();
            require(now() + 1000 < first, "generation/readback missed first departure");
            JsonObject readback = new JsonObject();
            trial.json.add("readback", readback);
            for (Source source : sources) {
                JsonObject depot = byId(listed, "depots", source.id);
                JsonObject siding = byId(listed, "sidings", source.sidingId);
                require(depot.get("useRealTime").getAsBoolean() && !depot.get("repeatInfinitely").getAsBoolean()
                        && depot.getAsJsonArray("routeIds").equals(source.spec.getAsJsonArray("routeIds")), "depot config changed");
                Map<Long, Slot> ledger = trial.slots.get(source);
                List<Long> requested = ledger.keySet().stream().sorted().toList();
                List<Long> listedSlots = new ArrayList<>();
                depot.getAsJsonArray("realTimeDepartures").forEach(value -> listedSlots.add(value.getAsLong()));
                require(listedSlots.equals(requested), "slot readback mismatch for " + source.name);
                source.liveSiding = view.byId(sim, "sidings", source.sidingId);
                JsonObject data = verifyPath(source, siding);
                readback.add(source.name, data);
                List<?> actual = BenchView.list(view.get(source.liveSiding, "departures"));
                JsonArray realized = new JsonArray();
                for (Object departure : actual) {
                    long time = ((Number) departure).longValue();
                    require(ledger.containsKey(time), "MTR allocated an unknown departure for " + source.name);
                    realized.add(time);
                }
                data.add("effectiveDepartures", realized);
                ledger.forEach((time, slot) -> slot.json.addProperty("effective", actual.contains(time)));
                if (fixture.has("places"))
                    ledger.values().forEach(slot -> slot.json.addProperty("place", source.place.name()));
            }
            trial.json.addProperty("installedMs", now());
            trial.json.addProperty("installedTick", server.getTickCount());
            stage = Stage.RUNNING;
            write();
        });
    }

    private JsonObject verifyPath(Source source, JsonObject siding) throws Exception {
        JsonObject data = new JsonObject();
        JsonArray path = new JsonArray();
        List<Edge> edges = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        Map<Long, String> platformNames = new HashMap<>();
        platforms.forEach((name, json) -> platformNames.put(number(json, "id"), name));
        List<String> names = new ArrayList<>();
        List<Boolean> directions = new ArrayList<>();
        List<double[]> distances = new ArrayList<>();
        for (String leg : List.of("pathSidingToMainRoute", "pathMainRoute", "pathMainRouteToSiding")) {
            List<?> segments = BenchView.list(view.get(source.liveSiding, leg));
            require(!segments.isEmpty(), "missing generated " + leg + " for " + source.name);
            for (Object segment : segments) {
                // MTR also exposes endpoint getters in canonical block order. The path fields preserve travel order.
                Edge edge = new Edge(view.position(view.get(segment, "startPosition")),
                        view.position(view.get(segment, "endPosition")));
                String name = railNames.get(edge);
                require(name != null, "generated path contains unfamiliar rail " + edge);
                double start = view.number(segment, "getStartDistance").doubleValue();
                double end = view.number(segment, "getEndDistance").doubleValue();
                require(Double.isFinite(start) && Double.isFinite(end) && end > start, "invalid distance on " + name);
                if (!edges.isEmpty())
                    require(edges.getLast().to.equals(edge.from), "disconnected generated path at " + name);
                boolean forward = forward(name, edge);
                int speed = forward ? rails.get(name).speed() : rails.get(name).back();
                require(speed > 0 && speed == view.number(segment, "getSpeedLimitKilometersPerHour").intValue(),
                        "wrong path speed on " + name);
                long dwell = view.number(segment, "getDwellTime").longValue();
                String platform = platformNames.get(view.number(segment, "getSavedRailBaseId").longValue());
                if (platform != null && dwell > 0) {
                    require(dwell == number(platforms.get(platform), "dwellTime"), "wrong dwell on " + platform);
                    // a turn-back platform may carry its dwell on both sides of the reversal: one call
                    if (calls.isEmpty() || !calls.getLast().equals(platform) || !names.getLast().equals(name))
                        calls.add(platform);
                }
                JsonObject resolved = new JsonObject();
                resolved.addProperty("rail", name);
                resolved.addProperty("leg", leg);
                resolved.addProperty("start", start);
                resolved.addProperty("end", end);
                resolved.addProperty("forward", forward);
                resolved.addProperty("dwellMs", dwell);
                path.add(resolved);
                edges.add(edge);
                names.add(name);
                directions.add(forward);
                distances.add(new double[] { start, end });
            }
        }
        require(source.siding.equals(names.getFirst()) && source.siding.equals(names.getLast()),
                "path does not leave and return to " + source.siding);
        require(calls.equals(source.calls), "wrong path platforms for " + source.name + ": " + calls);
        // the place this path turns at: the one whose entry rail it runs (MTR chose it; the report shows the split)
        List<Place> entered = places.values().stream().filter(place -> names.contains(place.entry())).toList();
        require(entered.size() == 1, "path of " + source.name + " enters " + entered.size() + " turn places");
        Place place = entered.getFirst();
        source.place = place;
        int entryIndex = -1, reversalIndex = -1, exitIndex = -1;
        for (int index = 0; index < names.size(); index++) {
            String name = names.get(index);
            boolean forward = directions.get(index);
            if (index > 0 && edges.get(index - 1).reverse().equals(edges.get(index))) {
                require(reversalIndex < 0 && name.equals(place.reversal()) && directions.get(index - 1),
                        "unexpected reversal on " + name);
                reversalIndex = index;
                source.reverse = distances.get(index)[0];
            }
            if (name.equals(place.entry())) {
                require(entryIndex < 0 && forward, "wrong entry direction or repeated entry");
                entryIndex = index;
                source.entry = distances.get(index)[0];
            }
            if (name.equals(place.exit())) {
                require(exitIndex < 0 && forward == place.exitForward(), "wrong exit direction or repeated exit");
                exitIndex = index;
                source.exit = distances.get(index)[1];
            }
        }
        require(entryIndex >= 0 && (place.reversal() == null ? reversalIndex < 0 && entryIndex < exitIndex
                : entryIndex < reversalIndex && reversalIndex < exitIndex), "missing pocket movement for " + source.name);
        if (fixture.has("places")) {
            data.addProperty("place", place.name());
            if (source.spec.has("place"))
                data.addProperty("expectedPlace", string(source.spec, "place"));
        }
        data.add("path", path);
        data.add("vehicleCars", siding.getAsJsonArray("vehicleCars"));
        require(!siding.getAsJsonArray("vehicleCars").isEmpty(), "missing Local consist");
        data.addProperty("maxVehicles", integer(siding, "maxVehicles"));
        data.addProperty("acceleration", view.number(source.liveSiding, "getAcceleration"));
        data.addProperty("deceleration", view.number(source.liveSiding, "getDeceleration"));
        data.addProperty("sidingId", source.sidingId);
        return data;
    }

    private void observe() throws Exception {
        long time = now();
        boolean allReturned = true;
        for (Source source : sources) {
            Map<Long, Slot> ledger = trial.slots.get(source);
            Map<?, ?> vehicles = (Map<?, ?>) view.get(source.liveSiding, "vehicleIdMap");
            List<?> departures = BenchView.list(view.get(source.liveSiding, "departures"));
            for (var e : vehicles.entrySet()) {
                Object vehicle = e.getValue();
                if (!(Boolean) view.call(vehicle, "getIsOnRoute"))
                    continue;
                int index = view.number(vehicle, "getDepartureIndex").intValue();
                require(index >= 0 && index < departures.size(), "unmapped MTR departure index for " + source.name);
                Slot slot = ledger.get(((Number) departures.get(index)).longValue());
                require(slot != null && time >= slot.scheduled - 1000, "MTR launched outside the planned day");
                sampleVehicle(source, slot, vehicle, (Number) e.getKey(), time, vehicles.size());
            }
            for (Slot slot : ledger.values()) {
                if (slot.vehicle != null && !slot.json.has("returnMs") && !slot.json.has("vanishedMs")) {
                    if (!vehicles.containsValue(slot.vehicle)) {
                        // a short depot path can end the duty between two samples: MTR removes the train before it
                        // is ever seen off its route. Once its rear has cleared the turn place, that is a return.
                        if (slot.json.has("rearClearMs"))
                            slot.json.addProperty("returnedUnseen", true);
                        slot.json.addProperty(slot.json.has("rearClearMs") ? "returnMs" : "vanishedMs", time);
                    }
                    else if (!(Boolean) view.call(slot.vehicle, "getIsOnRoute"))
                        slot.json.addProperty("returnMs", time);
                }
                allReturned &= slot.json.has("returnMs");
            }
        }
        if (time < trial.endMs && !(trial.pilot && allReturned))
            return;
        trial.json.addProperty("finishedMs", time);
        trial.json.addProperty("finishedTick", server.getTickCount());
        if (trial.pilot)
            acceptPilot();
        if (sweepIndex < fixture.getAsJsonArray("points").size())
            install(sweep(fixture.getAsJsonArray("points").get(sweepIndex++).getAsJsonObject()));
        else {
            report.addProperty("status", "done");
            stage = Stage.FINISHED;
            write();
        }
    }

    private void sampleVehicle(Source source, Slot slot, Object vehicle, Number trainId, long time, int fleet)
            throws Exception {
        JsonObject tracked = slot.json;
        boolean reversed = (Boolean) view.call(vehicle, "getReversed");
        if (slot.vehicle == null) {
            slot.vehicle = vehicle;
            slot.reversed = reversed;
            tracked.addProperty("launchMs", time);
            tracked.addProperty("trainId", trainId);
            tracked.addProperty("fleetAtLaunch", fleet);
            tracked.addProperty("consistLength", view.number(view.get(vehicle, "vehicleExtraData"), "getTotalVehicleLength"));
        } else {
            require(slot.vehicle == vehicle && !tracked.has("returnMs"), "multiple trains for one fixture departure");
        }
        double progress = ((Number) view.get(vehicle, "railProgress")).doubleValue();
        String reversal = source.place.reversal();
        if (trial.pilot && reversal != null && rails.get(reversal).platform()) {
            double speed = ((Number) view.get(vehicle, "speed")).doubleValue();
            if (!tracked.has("terminalDwellStartMs") && speed == 0 && Math.abs(progress - source.reverse) <= 1.5)
                tracked.addProperty("terminalDwellStartMs", time);
            if (tracked.has("terminalDwellStartMs") && !tracked.has("terminalDwellMs") && speed > 0)
                tracked.addProperty("terminalDwellMs", time - number(tracked, "terminalDwellStartMs"));
        }
        if (progress >= source.entry && !tracked.has("entryMs"))
            tracked.addProperty("entryMs", time);
        if (slot.reversed != reversed) {
            slot.reversed = reversed;
            tracked.addProperty("reversals", ++slot.reversals);
            if (reversal != null && progress >= source.reverse && progress < source.exit && !tracked.has("reverseMs"))
                tracked.addProperty("reverseMs", time);
        }
        if (progress >= source.exit && !tracked.has("exitMs"))
            tracked.addProperty("exitMs", time);
        if (progress >= source.exit + tracked.get("consistLength").getAsDouble() && !tracked.has("rearClearMs"))
            tracked.addProperty("rearClearMs", time);
    }

    private void acceptPilot() {
        long previousReturn = Long.MIN_VALUE;
        for (Source source : sources) {
            JsonObject slot = trial.slots.get(source).values().iterator().next().json;
            boolean reverses = source.place.reversal() != null;
            int reversals = slot.has("reversals") ? integer(slot, "reversals") : 0;
            require(slot.has("launchMs") && slot.has("entryMs") && slot.has("reverseMs") == reverses
                    && slot.has("rearClearMs") && slot.has("returnMs") && reversals == (reverses ? 1 : 0),
                    "incomplete pilot cycle for " + source.name);
            long launch = number(slot, "launchMs");
            long returned = number(slot, "returnMs");
            require(launch >= previousReturn && Math.abs(launch - number(slot, "scheduledMs")) <= 1000,
                    "pilot overlapped or launch missed its phase for " + source.name);
            previousReturn = returned;
            source.feederMs = number(slot, "entryMs") - launch;
            source.dutyMs = returned - launch;
            require(source.feederMs > 0 && source.dutyMs < PILOT_INTERVAL, "unexpected pilot travel or duty time");
            slot.addProperty("feederMs", source.feederMs);
            slot.addProperty("dutyMs", source.dutyMs);
        }
        trial.json.addProperty("verified", true);
    }

    private static int rollingLoad(List<Long> slots, long duty) {
        int peak = 0, left = 0;
        for (int right = 0; right < slots.size(); right++) {
            while (slots.get(right) - slots.get(left) > duty)
                left++;
            peak = Math.max(peak, right - left + 1);
        }
        return peak;
    }

    private long now() throws ReflectiveOperationException {
        return view.number(sim, "getCurrentMillis").longValue();
    }

    private static long sameDay(long earliest, long span) {
        require(span < DAY - LEAD, "trial is too long for one timetable day");
        long inDay = Math.floorMod(earliest, DAY);
        return inDay + span < DAY ? earliest : earliest - inDay + DAY + LEAD;
    }

    private JsonObject area(JsonObject spec, boolean depot) {
        JsonArray bounds = spec.getAsJsonArray("bounds");
        int[] coordinates = new int[4];
        for (int i = 0; i < coordinates.length; i++)
            coordinates[i] = bounds.get(i).getAsInt();
        return bridge.area(number(spec, "id"), string(spec, "name"), coordinates, depot);
    }

    private JsonObject savedRail(JsonObject listed, String type, String name) {
        MtrRails.Rail rail = rails.get(name);
        Edge expected = new Edge(position(rail.a()), position(rail.b()));
        for (var el : listed.getAsJsonArray(type)) {
            JsonObject saved = el.getAsJsonObject();
            Edge actual = new Edge(position(saved.getAsJsonObject("position1")), position(saved.getAsJsonObject("position2")));
            if (expected.equals(actual) || expected.equals(actual.reverse()))
                return saved.deepCopy();
        }
        throw new IllegalStateException("MTR did not create " + type + " rail " + name);
    }

    private boolean forward(String name, Edge edge) {
        return position(rails.get(name).a()).equals(edge.from);
    }

    private String gate(String key) {
        return string(fixture.getAsJsonObject("gates"), key);
    }

    private static JsonObject byId(JsonObject listed, String type, long id) {
        for (var el : listed.getAsJsonArray(type))
            if (number(el.getAsJsonObject(), "id") == id)
                return el.getAsJsonObject().deepCopy();
        throw new IllegalStateException("MTR did not list " + type + " id " + id);
    }

    @FunctionalInterface
    private interface Checked {
        void accept(JsonObject value) throws Exception;
    }

    private void list(Checked next) throws Exception {
        waitFor(Stage.CALLBACK);
        bridge.list(response -> acknowledged(response, next));
    }

    private void update(JsonObject request, Checked next) throws Exception {
        waitFor(Stage.CALLBACK);
        bridge.update(request, response -> acknowledged(response, next));
    }

    private void waitFor(Stage stage) {
        this.stage = stage;
        deadline = System.currentTimeMillis() + 120_000;
    }

    private void acknowledged(JsonObject response, Checked next) {
        if (stage == Stage.FINISHED)
            return;
        try {
            require(!response.has("benchBridgeError"), "MTR acknowledgement: " + response.get("benchBridgeError"));
            next.accept(response);
        } catch (Exception | LinkageError e) {
            fail(e);
        }
    }

    private void write() throws Exception {
        Files.createDirectories(reportFile.getParent());
        Path temporary = reportFile.resolveSibling("cityworld-mtr-bench.json.tmp");
        Files.writeString(temporary, new GsonBuilder().setPrettyPrinting().create().toJson(report));
        Files.move(temporary, reportFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void fail(Throwable error) {
        stage = Stage.FINISHED;
        report.addProperty("status", "failed");
        report.addProperty("failure", error.toString());
        CityWorldMod.LOGGER.error("CityWorld: MTR bench failed", error);
        try {
            write();
        } catch (Exception e) {
            CityWorldMod.LOGGER.error("CityWorld: could not write MTR bench report", e);
        }
    }

    private static JsonObject read(Path path) throws Exception {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static List<Integer> position(MtrRails.Node n) {
        return List.of(n.x(), n.y(), n.z());
    }

    private static List<Integer> position(JsonObject value) {
        return List.of(integer(value, "x"), integer(value, "y"), integer(value, "z"));
    }

    private static MtrRails.Node node(JsonArray value) {
        return new MtrRails.Node(value.get(0).getAsInt(), value.get(1).getAsInt(), value.get(2).getAsInt(), value.get(3).getAsInt());
    }

    private static List<String> strings(JsonArray value) {
        List<String> names = new ArrayList<>();
        value.forEach(item -> names.add(item.getAsString()));
        return names;
    }

    private static String string(JsonObject value, String key) {
        return value.get(key).getAsString();
    }

    private static boolean flag(JsonObject value, String key) {
        return value.has(key) && value.get(key).getAsBoolean();
    }

    private static int integer(JsonObject value, String key) {
        return value.get(key).getAsInt();
    }

    private static long number(JsonObject value, String key) {
        return value.get(key).getAsLong();
    }

    private static JsonObject request(String key, JsonArray items) {
        JsonObject value = new JsonObject();
        value.add(key, items);
        return value;
    }

    private static void require(boolean condition, String description) {
        if (!condition)
            throw new IllegalStateException(description);
    }
}

