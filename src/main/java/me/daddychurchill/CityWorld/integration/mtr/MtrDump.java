package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongPredicate;

import me.daddychurchill.CityWorld.CityWorldMod;
import net.minecraft.server.MinecraftServer;

/**
 * What every MTR train is doing, written once a minute (7.4 round 31) to {@code logs/cityworld-mtr-trains.txt}
 * (replaced each time) with a one-line summary appended to {@code logs/cityworld-mtr-history.log}. Read straight from
 * MTR's simulation, on the server thread where it runs, so a jam shows where it is: which trains stand outside a
 * station (held by the train ahead or a signal), the platform each is waiting to reach, how long, and how late; the
 * lateness of each route; and every depot whose paths MTR has not worked out. It only reads; nothing in MTR changes.
 */
final class MtrDump {
    private MtrDump() {
    }

    /**
     * The last minute's figures for a dimension ({@code minecraft:overworld}): trains on a route, held over a minute,
     * and the lateness of all of them (seconds): median, 90th percentile, most. For {@link MtrStations}' sweep.
     */
    record Stats(long at, int trains, int heldLong, long median, long p90, long max) {
    }

    static final Map<String, Stats> LAST = new java.util.concurrent.ConcurrentHashMap<>();

    /** Whether a depot id is one of CityWorld's (set by {@link MtrStations}). */
    static volatile LongPredicate ours = id -> true;

    private static boolean failed;
    private static Field main, simulators, dimension, sidings, depots, platformIdMap, vehicleIdMap, extra, speed,
            railProgress, deviation, lastMovement, immutablePath;
    private static Method depotName, routeNumber, routeName, stationName, nextStationName, thisPlatform, onRoute,
            head, startDistance, endDistance, dwellTime, platformName, platformStation, depotNameOf, depotStatus,
            depotRouteIds, depotId, vecX, vecY, vecZ, headPosition;

    private static synchronized boolean init() {
        if (failed)
            return false;
        if (main != null)
            return true;
        try {
            ClassLoader cl = MtrDump.class.getClassLoader();
            Class<?> mtr = Class.forName("org.mtr.MTR", false, cl);
            Class<?> mainClass = Class.forName("org.mtr.core.Main", false, cl);
            Class<?> simulator = Class.forName("org.mtr.core.simulation.Simulator", false, cl);
            Class<?> data = Class.forName("org.mtr.core.data.Data", false, cl);
            Class<?> siding = Class.forName("org.mtr.core.data.Siding", false, cl);
            Class<?> vehicle = Class.forName("org.mtr.core.data.Vehicle", false, cl);
            Class<?> schema = Class.forName("org.mtr.core.generated.data.VehicleSchema", false, cl);
            Class<?> extraData = Class.forName("org.mtr.core.data.VehicleExtraData", false, cl);
            Class<?> pathData = Class.forName("org.mtr.core.data.PathData", false, cl);
            Class<?> platform = Class.forName("org.mtr.core.data.Platform", false, cl);
            Class<?> depot = Class.forName("org.mtr.core.data.Depot", false, cl);
            Class<?> named = Class.forName("org.mtr.core.data.NameColorDataBase", false, cl);
            Class<?> tilt = Class.forName("org.mtr.core.data.Vehicle$PositionAndTiltAngle", false, cl);
            Class<?> vector = Class.forName("org.mtr.core.tool.Vector", false, cl);
            main = open(mtr.getDeclaredField("main"));
            simulators = open(mainClass.getDeclaredField("simulators"));
            dimension = simulator.getField("dimension");
            sidings = data.getField("sidings");
            depots = data.getField("depots");
            platformIdMap = data.getField("platformIdMap");
            vehicleIdMap = open(siding.getDeclaredField("vehicleIdMap"));
            depotName = siding.getMethod("getDepotName");
            extra = vehicle.getField("vehicleExtraData");
            speed = open(schema.getDeclaredField("speed"));
            railProgress = open(schema.getDeclaredField("railProgress"));
            deviation = open(vehicle.getDeclaredField("deviation"));
            lastMovement = open(vehicle.getDeclaredField("lastMovementMillis"));
            onRoute = vehicle.getMethod("getIsOnRoute");
            head = vehicle.getMethod("getHeadPositionAndTiltAngle");
            headPosition = tilt.getMethod("position");
            vecX = vector.getMethod("x");
            vecY = vector.getMethod("y");
            vecZ = vector.getMethod("z");
            immutablePath = extraData.getField("immutablePath");
            routeNumber = extraData.getMethod("getThisRouteNumber");
            routeName = extraData.getMethod("getThisRouteName");
            stationName = extraData.getMethod("getThisStationName");
            nextStationName = extraData.getMethod("getNextStationName");
            thisPlatform = extraData.getMethod("getThisPlatformId");
            startDistance = pathData.getMethod("getStartDistance");
            endDistance = pathData.getMethod("getEndDistance");
            dwellTime = pathData.getMethod("getDwellTime");
            platformName = named.getMethod("getName");
            platformStation = platform.getMethod("getStationName");
            depotNameOf = named.getMethod("getName");
            depotId = named.getMethod("getId");
            depotStatus = depot.getMethod("getLastGeneratedStatus");
            depotRouteIds = depot.getMethod("getRouteIds");
            return true;
        } catch (Throwable t) {
            failed = true;
            main = null;
            CityWorldMod.LOGGER.warn("CityWorld: can't read MTR's trains for the train dump: {}", t.toString());
            return false;
        }
    }

    private static Field open(Field f) {
        f.setAccessible(true);
        return f;
    }

    /** One train, as the dump sees it. */
    private record Train(String route, String name, String depot, boolean onRoute, boolean moving, boolean atStop,
            long standing, long deviation, String heading, double toStop, int x, int y, int z) {
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** Read every train and write the dump; quietly does nothing where MTR can't be read. */
    static void write(MinecraftServer server) {
        if (!init())
            return;
        try {
            Object m = main.get(null);
            if (m == null)
                return;
            long now = System.currentTimeMillis();
            StringBuilder out = new StringBuilder(), history = new StringBuilder();
            String time = LocalTime.now().format(TIME);
            for (Object sim : (List<?>) simulators.get(m)) {
                String dim = String.valueOf(dimension.get(sim));
                List<Train> trains = new ArrayList<>();
                Map<?, ?> platforms = (Map<?, ?>) platformIdMap.get(sim);
                for (Object siding : (Collection<?>) sidings.get(sim)) {
                    String depot = String.valueOf(depotName.invoke(siding));
                    for (Object v : ((Map<?, ?>) vehicleIdMap.get(siding)).values())
                        trains.add(train(v, depot, platforms, now));
                }
                List<String> depotLines = depotLines(sim);
                if (trains.isEmpty() && depotLines.isEmpty())
                    continue;
                summarise(out, history, time, dim, trains, depotLines);
            }
            if (out.length() == 0)
                return;
            Path logs = server.getServerDirectory().resolve("logs");
            Files.createDirectories(logs);
            Files.writeString(logs.resolve("cityworld-mtr-trains.txt"), out.toString(), StandardCharsets.UTF_8);
            Files.writeString(logs.resolve("cityworld-mtr-history.log"), history.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable t) {
            failed = true;
            CityWorldMod.LOGGER.warn("CityWorld: the MTR train dump failed and is off until restart: {}", t.toString());
        }
    }

    private static Train train(Object v, String depot, Map<?, ?> platforms, long now) throws Exception {
        Object x = extra.get(v);
        String number = String.valueOf(routeNumber.invoke(x)), name = String.valueOf(routeName.invoke(x));
        if (number.isEmpty() || "null".equals(number))
            // a metro line has no route number: its name, short ("Red Line" of "Lakefield Red Line")
            number = name.isEmpty() ? "?" : name.replaceAll("^.* (\\w+ Line)$", "$1").replace(' ', '_');
        boolean route = (Boolean) onRoute.invoke(v);
        double sp = speed.getDouble(v), progress = railProgress.getDouble(v);
        // the stop ahead: the first stretch with a dwell that ends at or past where the train is
        boolean atStop = false;
        double toStop = -1;
        for (Object p : (List<?>) immutablePath.get(x)) {
            double end = (Double) endDistance.invoke(p);
            if (end + 0.5 < progress || (Long) dwellTime.invoke(p) <= 0)
                continue;
            toStop = Math.max(0, end - progress);
            atStop = toStop < 1.5;
            break;
        }
        String heading = String.valueOf(stationName.invoke(x));
        Object platform = platforms.get(thisPlatform.invoke(x));
        if (platform != null)
            heading = platformStation.invoke(platform) + " P" + platformName.invoke(platform);
        String next = String.valueOf(nextStationName.invoke(x));
        if (!next.isEmpty() && !"null".equals(next))
            heading += " (then " + next + ")";
        int hx = 0, hy = 0, hz = 0;
        try {
            Object pos = headPosition.invoke(head.invoke(v));
            hx = (int) Math.floor((Double) vecX.invoke(pos));
            hy = (int) Math.floor((Double) vecY.invoke(pos));
            hz = (int) Math.floor((Double) vecZ.invoke(pos));
        } catch (Throwable ignored) {
            // no position yet (a train still in its siding)
        }
        long last = lastMovement.getLong(v);
        long standing = sp != 0 || last <= 0 ? 0 : Math.max(0, now - last);
        return new Train(number, name, depot, route, sp != 0, atStop, standing, deviation.getLong(v), heading, toStop,
                hx, hy, hz);
    }

    /** Depots of CityWorld's whose paths MTR has not worked out (anything but SUCCESSFUL), by name. */
    private static List<String> depotLines(Object sim) throws Exception {
        List<String> lines = new ArrayList<>();
        for (Object d : (Collection<?>) depots.get(sim)) {
            if (!ours.test((Long) depotId.invoke(d)) || ((Collection<?>) depotRouteIds.invoke(d)).isEmpty())
                continue;
            String status = String.valueOf(depotStatus.invoke(d));
            if (!"SUCCESSFUL".equals(status))
                lines.add(depotNameOf.invoke(d) + ": " + status);
        }
        lines.sort(null);
        return lines;
    }

    private static void summarise(StringBuilder out, StringBuilder history, String time, String dim, List<Train> all,
            List<String> depotLines) {
        List<Train> route = new ArrayList<>(), held = new ArrayList<>();
        int moving = 0, dwelling = 0;
        for (Train t : all) {
            if (!t.onRoute())
                continue;
            route.add(t);
            if (t.moving())
                moving++;
            else if (t.atStop())
                dwelling++;
            else
                held.add(t);
        }
        held.sort(Comparator.comparingLong(Train::standing).reversed());
        long heldLong = held.stream().filter(t -> t.standing() >= 60_000).count();
        out.append("CityWorld MTR trains at ").append(time).append(" in ").append(dim).append('\n');
        out.append(String.format("%d trains, %d on a route: %d moving, %d at a platform, %d held between stops "
                + "(%d for over a minute)%n", all.size(), route.size(), moving, dwelling, held.size(), heldLong));
        // queues: the trains held, by the platform each is waiting to reach
        Map<String, List<Train>> queues = new TreeMap<>();
        for (Train t : held)
            queues.computeIfAbsent(t.heading().replaceAll(" \\(then .*\\)$", ""), k -> new ArrayList<>()).add(t);
        List<Map.Entry<String, List<Train>>> worst = new ArrayList<>(queues.entrySet());
        worst.sort(Comparator.comparingInt((Map.Entry<String, List<Train>> e) -> e.getValue().size()).reversed());
        out.append("\nQueues (held trains, by the platform they are heading for):\n");
        for (var e : worst) {
            Map<String, Integer> byRoute = new TreeMap<>();
            long longest = 0;
            for (Train t : e.getValue()) {
                byRoute.merge(t.route(), 1, Integer::sum);
                longest = Math.max(longest, t.standing());
            }
            out.append(String.format("  %-40s %2d held %s, longest %d s%n", e.getKey(), e.getValue().size(), byRoute,
                    longest / 1000));
        }
        out.append("\nHeld trains, longest first:\n");
        for (Train t : held)
            out.append(String.format("  %-6s %-40s held %4d s at %d %d %d, %.0f m before %s, %+d s late, depot %s%n",
                    t.route(), t.name(), t.standing() / 1000, t.x(), t.y(), t.z(), t.toStop(), t.heading(),
                    t.deviation() / 1000, t.depot()));
        // lateness by route
        Map<String, List<Long>> late = new TreeMap<>();
        for (Train t : route)
            late.computeIfAbsent(t.route(), k -> new ArrayList<>()).add(t.deviation() / 1000);
        out.append("\nLateness by route (s): trains, median, max\n");
        List<Long> locals = new ArrayList<>(), fast = new ArrayList<>();
        for (var e : late.entrySet()) {
            List<Long> v = e.getValue();
            v.sort(null);
            out.append(String.format("  %-6s %3d %6d %6d%n", e.getKey(), v.size(), v.get(v.size() / 2), v.get(v.size() - 1)));
            (e.getKey().startsWith("IC") ? fast : locals).addAll(v);
        }
        if (!depotLines.isEmpty()) {
            out.append("\nCityWorld depots without paths:\n");
            for (String line : depotLines)
                out.append("  ").append(line).append('\n');
        }
        out.append('\n');
        List<Long> every = new ArrayList<>(locals);
        every.addAll(fast);
        every.sort(null);
        if (!every.isEmpty())
            LAST.put(dim, new Stats(System.currentTimeMillis(), route.size(), (int) heldLong, every.get(every.size() / 2),
                    every.get(Math.min(every.size() - 1, (int) Math.floor(every.size() * 0.9))), every.get(every.size() - 1)));
        String worstQueue = worst.isEmpty() ? "-" : worst.get(0).getKey() + " x" + worst.get(0).getValue().size();
        history.append(String.format("%s %s trains %d moving %d platform %d held %d (>60s %d) | L median %s max %s | "
                + "IC/ICE median %s max %s | worst queue %s | depots without paths %d%n", time, dim, route.size(), moving,
                dwelling, held.size(), heldLong, median(locals), max(locals), median(fast), max(fast), worstQueue,
                depotLines.size()));
    }

    private static String median(List<Long> v) {
        if (v.isEmpty())
            return "-";
        v.sort(null);
        return Long.toString(v.get(v.size() / 2));
    }

    private static String max(List<Long> v) {
        return v.isEmpty() ? "-" : Long.toString(v.get(v.size() - 1));
    }
}
