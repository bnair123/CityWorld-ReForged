// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import static me.daddychurchill.CityWorld.integration.mtr.MtrDump.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import me.daddychurchill.CityWorld.CityWorldMod;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Read-only MTR sampling on the server thread. Events use the first sample showing a change
 * (timing error ± one sampling period). Transitions wholly between samples can be missed.
 *
 * <p>Off unless {@code -Dcityworld.mtrTelemetry=<period in ticks>} is set; it then writes
 * {@code logs/cityworld-mtr-telemetry.jsonl} and moves a file over 64 MiB aside as
 * {@code cityworld-mtr-telemetry-<epoch ms>.jsonl}, keeping all of them. About 150 bytes a train a sample: a 370-train
 * network at a 10-tick period writes roughly 400 MB an hour. Read by {@code scripts/mtrnet}; see
 * docs/NETWORK-MEASUREMENT.md on master.
 * <p>
 * A train of a depot under a verified clock-face timetable ({@link MtrTimetables}) has its events tagged with
 * {@code plan} (the plan's SHA-256), {@code siding}, {@code departureIndex} and {@code slot}: the siding departure it
 * is working, as UTC ms of the day, read from the siding's own list in the same sample.
 */
final class MtrTelemetry {
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final String FILE = "cityworld-mtr-telemetry.jsonl";

    private final int period;
    private int elapsed;
    private boolean failed, needsMeta = true;
    private MinecraftServer server;
    private Map<String, Map<Long, Train>> previous = new HashMap<>();
    private Method clock, reversed, extraDepotId, thisRouteId, nextPlatformId, savedRailId,
            pathStart, pathEnd, platformDwell, px, py, pz;
    private Field platformStart, platformEnd, repeat, sidingDepartures;
    private Method departureIndex, sidingId;

    private record Train(long id, String depot, long depotId, String route, long dev, double speed,
            List<Double> pos, List<Long> rail, Long platform, Long next,
            boolean held, boolean active, boolean reversed, long heldSince, Scheduled scheduled) {
        Map<String, Object> json() {
            return object("id", id, "depot", depot, "depotId", depotId, "route", route, "dev", dev,
                    "speed", speed, "pos", pos, "rail", rail, "platform", platform, "next", next, "held", held);
        }
    }

    /** The clock-face departure a train is working: plan hash, siding, index into its list, the slot (ms of day). */
    private record Scheduled(String plan, long siding, long index, Long slot) {}

    private MtrTelemetry(int period) {
        this.period = period;
    }

    static void register() {
        try {
            String value = System.getProperty("cityworld.mtrTelemetry");
            if (value == null)
                return;
            int period = Integer.parseInt(value);
            if (period <= 0)
                throw new IllegalArgumentException("sampling period must be positive");
            NeoForge.EVENT_BUS.addListener(new MtrTelemetry(period)::tick);
        } catch (Exception | LinkageError e) {
            warn(e);
        }
    }

    private void tick(ServerTickEvent.Post event) {
        if (failed || ++elapsed < period)
            return;
        elapsed = 0;
        try {
            if (clock == null && !MtrDump.init()) {
                failed = true; // shared reflection initialization reports its own failure
                return;
            }
            if (clock == null)
                bind();
            if (server != event.getServer()) {
                server = event.getServer();
                previous.clear();
                needsMeta = true;
            }
            Object mtr = main.get(null);
            if (mtr != null)
                write((List<?>) simulators.get(mtr));
        } catch (Exception | LinkageError e) {
            failed = true;
            warn(e);
        }
    }

    private static void warn(Throwable error) {
        CityWorldMod.LOGGER.warn("CityWorld: MTR telemetry is off until restart: {}", error.toString());
    }

    private void bind() throws ReflectiveOperationException {
        clock = sidings.getDeclaringClass().getMethod("getCurrentMillis");
        reversed = onRoute.getDeclaringClass().getMethod("getReversed");
        Class<?> extraType = extra.getType();
        extraDepotId = extraType.getMethod("getDepotId");
        thisRouteId = extraType.getMethod("getThisRouteId");
        nextPlatformId = extraType.getMethod("getNextPlatformId");
        Class<?> pathType = endDistance.getDeclaringClass();
        savedRailId = pathType.getMethod("getSavedRailBaseId");
        pathStart = pathType.getMethod("getOrderedPosition1");
        pathEnd = pathType.getMethod("getOrderedPosition2");
        Class<?> position = pathStart.getReturnType();
        px = position.getMethod("getX");
        py = position.getMethod("getY");
        pz = position.getMethod("getZ");
        Class<?> platformType = platformStation.getDeclaringClass();
        platformDwell = platformType.getMethod("getDwellTime");
        Class<?> savedRailSchema = platformType.getSuperclass().getSuperclass().getSuperclass();
        platformStart = open(savedRailSchema.getDeclaredField("position1"));
        platformEnd = open(savedRailSchema.getDeclaredField("position2"));
        repeat = open(depotRouteIds.getDeclaringClass().getSuperclass().getDeclaredField("repeatInfinitely"));
    }

    private void write(List<?> sims) throws Exception {
        if (sims.isEmpty())
            return;
        Path logs = server.getServerDirectory().resolve("logs");
        Path file = logs.resolve(FILE);
        long wall = System.currentTimeMillis();
        StringBuilder batch = new StringBuilder();
        Map<String, Map<Long, Train>> current = new HashMap<>();
        for (Object sim : sims) {
            String dim = (String) dimension.get(sim);
            long ms = (Long) clock.invoke(sim);
            Map<?, ?> platforms = (Map<?, ?>) platformIdMap.get(sim);
            Map<Long, Train> before = previous.getOrDefault(dim, Map.of());
            Map<Long, Train> after = new HashMap<>();
            List<Map<String, Object>> samples = new ArrayList<>();
            StringBuilder events = new StringBuilder();
            for (Object siding : (Collection<?>) sidings.get(sim)) {
                String depot = (String) depotName.invoke(siding);
                for (var entry : ((Map<?, ?>) vehicleIdMap.get(siding)).entrySet()) {
                    long id = (Long) entry.getKey();
                    Train old = before.get(id);
                    Train train = sample(id, entry.getValue(), siding, depot, platforms, old, ms);
                    samples.add(train.json());
                    after.put(id, train);
                    changes(events, dim, ms, wall, platforms, old, train);
                }
            }
            line(batch, object("t", "sample", "ms", ms, "wall", wall, "dim", dim, "trains", samples));
            batch.append(events);
            current.put(dim, after);
        }

        byte[] data = batch.toString().getBytes(StandardCharsets.UTF_8);
        Files.createDirectories(logs);
        long size = Files.exists(file) ? Files.size(file) : 0;
        String meta = needsMeta ? metadata(sims, wall) : "";
        if (size > 0 && size + data.length + meta.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            // keep every full file (a run is measured from all of them): cityworld-mtr-telemetry-<wall ms>.jsonl
            Files.move(file, logs.resolve(FILE.replace(".jsonl", "-" + wall + ".jsonl")), StandardCopyOption.REPLACE_EXISTING);
            if (!needsMeta)
                meta = metadata(sims, wall);
        }
        if (!meta.isEmpty())
            Files.writeString(file, meta, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Files.write(file, data, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        needsMeta = false;
        previous = current;
    }

    private Train sample(long id, Object vehicle, Object siding, String depot, Map<?, ?> platforms, Train old, long ms)
            throws Exception {
        Object data = extra.get(vehicle);
        boolean active = (Boolean) onRoute.invoke(vehicle);
        double sp = speed.getDouble(vehicle);
        double progress = railProgress.getDouble(vehicle);
        Object segment = null, stop = null;
        for (Object path : (List<?>) immutablePath.get(data)) {
            double end = (Double) endDistance.invoke(path);
            if (segment == null && progress >= (Double) startDistance.invoke(path) && progress <= end)
                segment = path;
            if (stop == null && end + 0.5 >= progress && (Long) dwellTime.invoke(path) > 0)
                stop = path;
            if (segment != null && stop != null)
                break;
        }
        boolean atStop = stop != null && (Double) endDistance.invoke(stop) - progress < 1.5;
        boolean held = active && sp == 0 && !atStop;
        Long target = stop == null ? null : platformId(platforms, savedRailId.invoke(stop));
        Long platform = active && sp == 0 && atStop ? target : null;
        Long next = platform == null ? target : platformId(platforms, nextPlatformId.invoke(data));
        if (next == null && platform == null)
            next = platformId(platforms, thisPlatform.invoke(data));
        String route = null;
        if (active && (Long) thisRouteId.invoke(data) != 0) {
            route = (String) routeNumber.invoke(data);
            if (route == null || route.isEmpty())
                route = (String) routeName.invoke(data);
        }
        Object headAndTilt = segment == null ? null : head.invoke(vehicle);
        Object pos = headAndTilt == null ? null : headPosition.invoke(headAndTilt);
        long heldSince = held && old != null && old.held ? old.heldSince : ms;
        long depotId = (Long) extraDepotId.invoke(data);
        return new Train(id, depot, depotId, route, deviation.getLong(vehicle), sp * 1000,
                pos == null ? null : List.of((Double) vecX.invoke(pos), (Double) vecY.invoke(pos), (Double) vecZ.invoke(pos)),
                segment == null ? null : ends(pathStart.invoke(segment), pathEnd.invoke(segment)),
                platform, next, held, active, (Boolean) reversed.invoke(vehicle), heldSince,
                scheduled(vehicle, siding, depotId));
    }

    private Scheduled scheduled(Object vehicle, Object siding, long depotId) throws ReflectiveOperationException {
        MtrTimetables.Tag tag = MtrTimetables.tag;
        if (tag == null || !tag.depots().contains(depotId))
            return null;
        if (departureIndex == null) {
            departureIndex = vehicle.getClass().getMethod("getDepartureIndex");
            sidingId = siding.getClass().getMethod("getId");
            sidingDepartures = open(siding.getClass().getDeclaredField("departures"));
        }
        long index = ((Number) departureIndex.invoke(vehicle)).longValue();
        List<?> departures = (List<?>) sidingDepartures.get(siding);
        Long slot = index >= 0 && index < departures.size() ? ((Number) departures.get((int) index)).longValue() : null;
        return new Scheduled(tag.hash(), (Long) sidingId.invoke(siding), index, slot);
    }

    private static Long platformId(Map<?, ?> platforms, Object id) {
        return platforms.containsKey(id) ? (Long) id : null;
    }

    private void changes(StringBuilder out, String dim, long ms, long wall, Map<?, ?> platforms,
            Train old, Train train) throws Exception {
        if (old == null)
            return;
        boolean platformChanged = !java.util.Objects.equals(old.platform, train.platform);
        if (!old.active && train.active)
            line(out, event("depot_out", dim, ms, wall, train));
        if (platformChanged && train.platform != null)
            platformEvent(out, event("arrive", dim, ms, wall, train), platforms, train.platform, train.route, train.dev);
        if (old.active && train.active && old.reversed != train.reversed) {
            Map<String, Object> event = event("reverse", dim, ms, wall, train);
            event.put("rail", train.rail == null ? old.rail : train.rail);
            line(out, event);
        }
        if (platformChanged && old.platform != null)
            platformEvent(out, event("depart", dim, ms, wall, train), platforms, old.platform, old.route, train.dev);
        if (old.held != train.held) {
            Map<String, Object> event = event(train.held ? "hold_start" : "hold_end", dim, ms, wall, train);
            event.put("seconds", train.held ? 0 : Math.max(0, ms - old.heldSince) / 1000.0);
            event.put("next", train.held ? train.next : old.next);
            line(out, event);
        }
        if (old.active && !train.active)
            line(out, event("depot_in", dim, ms, wall, train));
    }

    private static Map<String, Object> event(String type, String dim, long ms, long wall, Train train) {
        Map<String, Object> event = object("t", type, "dim", dim, "ms", ms, "wall", wall, "train", train.id,
                "depot", train.depot);
        if (train.scheduled != null) {
            event.put("depotId", train.depotId);
            event.put("plan", train.scheduled.plan());
            event.put("siding", train.scheduled.siding());
            event.put("departureIndex", train.scheduled.index());
            event.put("slot", train.scheduled.slot());
        }
        return event;
    }

    private static void platformEvent(StringBuilder out, Map<String, Object> event, Map<?, ?> platforms,
            long id, String route, long dev) throws Exception {
        Object platform = platforms.get(id);
        event.put("platform", id);
        event.put("platformName", platform == null ? null : platformName.invoke(platform));
        event.put("station", platform == null ? null : platformStation.invoke(platform));
        event.put("route", route);
        event.put("dev", dev);
        line(out, event);
    }

    private String metadata(List<?> sims, long wall) throws Exception {
        List<String> dimensions = new ArrayList<>();
        List<Map<String, Object>> platforms = new ArrayList<>(), depots = new ArrayList<>();
        for (Object sim : sims) {
            String dim = (String) dimension.get(sim);
            dimensions.add(dim);
            for (var entry : ((Map<?, ?>) platformIdMap.get(sim)).entrySet()) {
                Object p = entry.getValue();
                platforms.add(object("dim", dim, "id", entry.getKey(), "name", platformName.invoke(p),
                        "station", platformStation.invoke(p), "ends", ends(platformStart.get(p), platformEnd.get(p)),
                        "dwell", platformDwell.invoke(p)));
            }
            for (Object d : (Collection<?>) MtrDump.depots.get(sim))
                depots.add(object("dim", dim, "id", depotId.invoke(d), "name", depotNameOf.invoke(d),
                        "routeIds", depotRouteIds.invoke(d), "repeatInfinitely", repeat.getBoolean(d)));
        }
        String version = ModList.get().getModContainerById("mtr")
                .map(container -> container.getModInfo().getVersion().toString()).orElse(null);
        StringBuilder out = new StringBuilder();
        line(out, object("t", "meta", "wall", wall, "period", period, "mtrVersion", version,
                "dimensions", dimensions, "platforms", platforms, "depots", depots));
        return out.toString();
    }

    private List<Long> ends(Object a, Object b) throws ReflectiveOperationException {
        if (a == null || b == null)
            return null;
        return List.of((Long) px.invoke(a), (Long) py.invoke(a), (Long) pz.invoke(a),
                (Long) px.invoke(b), (Long) py.invoke(b), (Long) pz.invoke(b));
    }

    private static Map<String, Object> object(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2)
            result.put((String) entries[i], entries[i + 1]);
        return result;
    }

    private static void line(StringBuilder out, Map<String, Object> record) {
        json(out, record);
        out.append('\n');
    }

    private static void json(StringBuilder out, Object value) {
        if (value instanceof Map<?, ?> map) {
            out.append('{');
            String separator = "";
            for (var entry : map.entrySet()) {
                out.append(separator);
                quote(out, (String) entry.getKey());
                out.append(':');
                json(out, entry.getValue());
                separator = ",";
            }
            out.append('}');
        } else if (value instanceof Collection<?> list) {
            out.append('[');
            String separator = "";
            for (Object item : list) {
                out.append(separator);
                json(out, item);
                separator = ",";
            }
            out.append(']');
        } else if (value instanceof String string) {
            quote(out, string);
        } else if (value instanceof Double number && !Double.isFinite(number)) {
            out.append("null");
        } else {
            out.append(value);
        }
    }

    private static void quote(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20 || Character.isSurrogate(c))
                        out.append("\\u").append(Integer.toHexString(c | 0x10000).substring(1));
                    else
                        out.append(c);
                }
            }
        }
        out.append('"');
    }
}
