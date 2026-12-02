package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.daddychurchill.CityWorld.CityWorldMod;
import me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator;
import me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.TransitCapacity;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;

/**
 * CityWorld's railway stations as MTR (Minecraft Transit Railway) stations: each station CityWorld draws becomes a
 * named MTR station area over its yard, so a player lays platform rail along the tracks (the "Platform N" signs say
 * which number is which) and builds routes from stations that already have their names.
 * <p>
 * Optional and reflective: nothing here names an MTR class at compile time, so CityWorld builds and runs without MTR,
 * and an MTR beta that moves a class costs a log line, not a crash. The path is MTR's own public message queue
 * ({@code MTR.sendMessageC2S}) and its simulator work queue.
 * <p>
 * Worldgen only queues ({@link #offer}, any thread). The server thread flushes the queue once a second: it lists what
 * MTR already has in that dimension, leaves out any station whose id exists or whose middle a station (a player's)
 * already covers, and sends the rest in one update. Ids are a pure function of the station's yard, and every id sent
 * is written to {@code data/cityworld_mtr_offered.txt}, so a station the player renamed keeps its name and one they
 * deleted stays deleted.
 */
public final class MtrStations {
    private MtrStations() {
    }

    /** A station waiting for the server thread. */
    private record Offer(ResourceKey<Level> dimension, long id, String name, int minX, int minZ, int maxX, int maxZ,
            boolean depot, String mode) {
        Offer(ResourceKey<Level> dimension, long id, String name, int minX, int minZ, int maxX, int maxZ, boolean depot) {
            this(dimension, id, name, minX, minZ, maxX, maxZ, depot, "TRAIN");
        }

        int midX() {
            return Math.floorDiv(minX + maxX, 2);
        }

        int midZ() {
            return Math.floorDiv(minZ + maxZ, 2);
        }
    }

    private static final int BATCH = 32;
    private static final int TIMEOUT_TICKS = 200;
    private static final int[] COLOURS = { 0xE53935, 0x1E88E5, 0x43A047, 0xFB8C00, 0x8E24AA, 0x00897B, 0xFDD835,
            0x6D4C41, 0x3949AB, 0xD81B60 };

    private static final ConcurrentLinkedQueue<Offer> QUEUE = new ConcurrentLinkedQueue<>();
    /** Rails waiting for the server thread ({@link MtrRails}), and the ids queued (so a scan adds each once). */
    private record RailOffer(ResourceKey<Level> dimension, MtrRails.Rail rail) {
    }
    private static final ConcurrentLinkedQueue<RailOffer> RAILS = new ConcurrentLinkedQueue<>();
    private static final Set<Long> railsQueued = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int RAIL_BATCH = 256;
    /**
     * A depot waiting for its routes: the services it is home to (see {@link #homeDepot}), each with its stations'
     * names. Once MTR has platforms at every station a service calls at and sidings in the yard, each service gets a
     * route each way and its own share of the sidings.
     */
    private record RouteJob(ResourceKey<Level> dimension, long depotId, me.daddychurchill.CityWorld.worldgen.Railways.Depot depot, String city, List<Run> runs,
            int headway, me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains trains, Set<Long> rails,
            boolean capTrains) {
        long key() {
            return routeKey(depotId);
        }

        /** Marked once its routes are as {@link #ROUTES_REVISION} makes them. */
        long revised() {
            return revisedKey(depotId);
        }
    }

    /**
     * CityWorld's railway routes are sent again, once, where MTR has them from before this revision (7.4 round 28:
     * passing trains kept off the turn-back platforms, and the ICE expresses): the depot's routes and sidings are
     * replaced, a few depots at a time ({@link #MAX_REVISIONS}), since each one's paths are worked out again. Round 34:
     * an Intercity that turned back partway is no longer run, so its depot share is emptied and its routes hidden;
     * working depots whose platforms match keep running as they are.
     */
    private static final long ROUTES_REVISION = 34;
    private static final int MAX_REVISIONS = 3;
    /**
     * Whether this revision sends again the depots already on the one before whose paths MTR found. Round 29 only
     * mends routes MTR found no path for (a platform its rails don't reach), so those keep their trains running.
     */
    private static final boolean REVISE_WORKING = false;
    /**
     * The oldest revision whose working depots {@link #REVISE_WORKING} keeps (28: the ICE and lost stations; 29 checks
     * hops on MTR's rails, 30 hides the services left out for want of a path).
     */
    private static final long OLDEST_KEPT = 28;

    private static long revisedKey(long depotId) {
        return revisedKey(depotId, ROUTES_REVISION);
    }

    private static long revisedKey(long depotId, long revision) {
        long k = (routeKey(depotId) ^ revision * 0xC2B2AE3D27D4EB4FL) * 0x9E3779B97F4A7C15L;
        k ^= k >>> 29;
        return k == 0 ? 2 : k;
    }

    /** Depots (split ones too) whose service MTR's rails give no path: left without routes (round 29). */
    private static final Set<Long> NO_PATH = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Whether a depot of ours is on a recent revision ({@link #OLDEST_KEPT} on) and MTR found the paths of every one of its shares
     * (the job's services each from a depot of their own).
     */
    private static boolean pathsFound(List<JsonObject> depots, RouteJob job) {
        boolean recent = false;
        for (long v = OLDEST_KEPT; v < ROUTES_REVISION; v++)
            recent |= offered.contains(revisedKey(job.depotId(), v));
        if (!recent)
            return false;
        for (int r = 0; r < job.runs().size(); r++) {
            JsonObject d = byId(depots, splitDepot(job.depotId(), r));
            if (d == null || !d.has("lastGeneratedStatus")
                    || !d.get("lastGeneratedStatus").getAsString().equals("SUCCESSFUL"))
                return false;
        }
        return true;
    }

    /**
     * The station a platform of a run belongs to: the call whose station's box holds it (a call turning back at a
     * bypass station gives two platforms each way, so the index alone no longer says), else the call at {@code k}.
     */
    private static me.daddychurchill.CityWorld.worldgen.Railways.Hub hubOf(List<MtrServices.Call> calls, JsonObject platform,
            int k) {
        double[] m = mid(platform);
        for (MtrServices.Call c : calls) {
            var h = c.hub();
            if (m[0] >= h.minX() && m[0] <= h.maxX() && m[1] >= h.minZ() && m[1] <= h.maxZ())
                return h;
        }
        return calls.get(Math.max(0, Math.min(calls.size() - 1, k))).hub();
    }

    /**
     * Mends a service's platforms on MTR's own rails: the train's whole round (yard, each stop out, each stop back,
     * yard) is walked hop by hop, and a platform the previous one doesn't reach is swapped for another platform of that
     * station that it does (and that reaches the next stop, where one does). TRUE when every hop has a path, FALSE when
     * one has none whatever the platform, null when it couldn't tell. The lists are changed in place.
     */
    private static Boolean repair(Map<?, ?> graph, List<JsonObject> platforms, Run run, List<JsonObject> out,
            List<JsonObject> back, JsonObject siding) {
        List<MtrServices.Call> calls = run.service().stops();
        int n = out.size();
        List<JsonObject> chain = new ArrayList<>(out);
        chain.addAll(back);
        List<JsonObject> was = new ArrayList<>(chain);
        boolean unsure = false;
        JsonObject prev = siding;
        for (int k = 0; k < chain.size(); k++) {
            if (k > 0 && was.get(k) == was.get(k - 1)) {
                chain.set(k, chain.get(k - 1)); // the same platform both ways (it ends or turns back here)
                continue;
            }
            int next = k + 1;
            while (next < chain.size() && was.get(next) == was.get(k))
                next++;
            JsonObject after = next < chain.size() ? was.get(next) : siding;
            Boolean ok = MtrPaths.reaches(graph, prev, chain.get(k));
            if (ok == null)
                unsure = true;
            if (!Boolean.FALSE.equals(ok)) {
                prev = chain.get(k);
                continue;
            }
            var hub = hubOf(calls, was.get(k), k < n ? k : n - 1 - (k - n));
            List<JsonObject> others = inBox(platforms, new int[] { hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ() });
            double[] m = mid(was.get(k));
            others.sort(java.util.Comparator.comparingDouble(p -> Math.abs(mid(p)[0] - m[0]) + Math.abs(mid(p)[1] - m[1])));
            JsonObject pick = null, fallback = null;
            for (JsonObject p : others) {
                if (p == was.get(k) || !Boolean.TRUE.equals(MtrPaths.reaches(graph, prev, p)))
                    continue;
                if (fallback == null)
                    fallback = p;
                if (Boolean.TRUE.equals(MtrPaths.reaches(graph, p, after))) {
                    pick = p;
                    break;
                }
            }
            if (pick == null)
                pick = fallback;
            if (pick == null)
                return Boolean.FALSE;
            CityWorldMod.LOGGER.info("CityWorld: {}: platform {} at the station by {},{} swapped for {} (MTR's rails "
                    + "don't reach it)", run.label(), name(was.get(k)), hub.site().centreX(), hub.site().centreZ(), name(pick));
            chain.set(k, pick);
            prev = pick;
        }
        Boolean home = MtrPaths.reaches(graph, prev, siding);
        if (Boolean.FALSE.equals(home))
            return Boolean.FALSE;
        for (int k = 0; k < n; k++)
            out.set(k, chain.get(k));
        for (int k = 0; k < back.size(); k++)
            back.set(k, chain.get(n + k));
        return unsure || home == null ? null : Boolean.TRUE;
    }

    /**
     * Whether a depot's routes as MTR has them have a path from its yard round every stop and back (TRUE, FALSE, or
     * null: can't tell).
     */
    private static Boolean possible(Map<?, ?> graph, JsonObject depot, List<JsonObject> routes,
            List<JsonObject> platforms, List<JsonObject> sidings) {
        JsonObject p1 = depot.getAsJsonObject("position1"), p2 = depot.getAsJsonObject("position2");
        if (p1 == null || p2 == null)
            return null;
        List<JsonObject> yard = inBox(sidings, new int[] { (int) Math.min(p1.get("x").getAsLong(), p2.get("x").getAsLong()),
                (int) Math.min(p1.get("z").getAsLong(), p2.get("z").getAsLong()),
                (int) Math.max(p1.get("x").getAsLong(), p2.get("x").getAsLong()),
                (int) Math.max(p1.get("z").getAsLong(), p2.get("z").getAsLong()) });
        if (yard.isEmpty())
            return null;
        List<JsonObject> chain = new ArrayList<>();
        chain.add(yard.get(0));
        for (var rid : depot.getAsJsonArray("routeIds")) {
            JsonObject route = byId(routes, rid.getAsLong());
            if (route == null || !route.has("routePlatformData"))
                return null;
            for (var e : route.getAsJsonArray("routePlatformData")) {
                JsonObject platform = byId(platforms, e.getAsJsonObject().get("platformId").getAsLong());
                if (platform == null)
                    return null;
                chain.add(platform);
            }
        }
        chain.add(yard.get(0));
        boolean unsure = false;
        for (int k = 1; k < chain.size(); k++) {
            Boolean ok = MtrPaths.reaches(graph, chain.get(k - 1), chain.get(k));
            if (Boolean.FALSE.equals(ok))
                return Boolean.FALSE;
            unsure |= ok == null;
        }
        return unsure ? null : Boolean.TRUE;
    }

    /** When a depot's route was first found to have no path on MTR's rails (this session). */
    private static final Map<Long, Long> FAILING_SINCE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long FAILING_FOR = 60_000;

    /** Whether a depot's path has been missing a while (marking it missing now if it wasn't). */
    private static boolean failingAwhile(long depotId) {
        long now = System.currentTimeMillis();
        return now - FAILING_SINCE.computeIfAbsent(depotId, k -> now) >= FAILING_FOR;
    }

    /** Why each depot's routes were last held back (each reason logged once). */
    private static final Map<Long, String> WAITS = new java.util.concurrent.ConcurrentHashMap<>();

    private static void waits(RouteJob job, String why) {
        if (!why.equals(WAITS.put(job.depotId(), why)))
            CityWorldMod.LOGGER.info("CityWorld: {} Depot's services wait: {}", job.city(), why);
    }

    private static String name(JsonObject platform) {
        return platform.has("name") ? platform.get("name").getAsString() : "?";
    }

    /** A service, its calls' station names (in call order) and its length along the track (blocks, one way). */
    private record Run(MtrServices.Service service, List<String> names, double length) {
        String first() {
            return names.get(0);
        }

        String last() {
            return names.get(names.size() - 1);
        }

        String label() {
            return (service.kind() == MtrServices.Kind.LOCAL ? "Local" : service.kind() == MtrServices.Kind.EXPRESS ? "ICE" : "Intercity") + ": " + first() + " - " + last();
        }
    }

    /** The MTR depot of share {@code share} of a yard (the yard is split between its services); 0 is the yard's own. */
    private static long splitDepot(long depotId, int share) {
        if (share == 0)
            return depotId;
        long k = (depotId ^ 0x53_50_4C_49_54L ^ share * 0x9E3779B97F4A7C15L) * 0xD6E8FEB86659FD93L;
        k ^= k >>> 32;
        return k == 0 ? share + 1 : k;
    }

    /** The id under which "this depot's routes were made" is remembered (never a station's, depot's or rail's). */
    private static long routeKey(long depotId) {
        long k = depotId * 0x9E3779B97F4A7C15L ^ 0x52_4F_55_54_45L;
        return k == 0 ? 1 : k;
    }

    /** The id of a depot's route {@code n} (1 there, 2 back): a pure function of the depot, so CityWorld knows its own. */
    private static long routeId(long depotId, int n) {
        long k = (routeKey(depotId) + n) * 0xBF58476D1CE4E5B9L;
        return k == 0 ? n : k;
    }

    // --- the cable cars --------------------------------------------------------------------------------

    /** A cable car waiting for MTR: its two platforms and its depot's siding. */
    private record CableJob(ResourceKey<Level> dimension, me.daddychurchill.CityWorld.worldgen.CableCars.Car car, long depotId, String base, String summit,
            String city) {
        long key() {
            return routeKey(depotId);
        }
    }

    private static final Map<Long, CableJob> CABLE_JOBS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<Long> cablePlanned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * MTR's Ngong Ping 360 cabin: one two-block car. A cable car is MTR's "continuous movement": its siding must have
     * unlimited vehicles (0; MTR's own screen forces it) and then sends a cabin every 8 s whatever the frequency; with a
     * cap MTR makes it a single departure, one cabin on the whole line (measured, 2026-11-28).
     */
    private static final String CABLE_CABIN = "ngong_ping_360_normal_red_rht";
    private static final int CABLE_FREQUENCY = 10, CABLE_CABINS = 0, CABLE_COLOUR = 0xC0392B;

    /** A box {minX, minZ, maxX, maxZ} over a cable car's frame, u0..u1 along the line, v0..v1 across. */
    private static int[] cableBox(me.daddychurchill.CityWorld.worldgen.CableCars.Car car, int u0, int u1, int v0, int v1) {
        int xa = car.x(u0, v0), xb = car.x(u1, v1), za = car.z(u0, v0), zb = car.z(u1, v1);
        return new int[] { Math.min(xa, xb), Math.min(za, zb), Math.max(xa, xb), Math.max(za, zb) };
    }

    private static int[] cableStation(me.daddychurchill.CityWorld.worldgen.CableCars.Car car, boolean base) {
        return base ? cableBox(car, -me.daddychurchill.CityWorld.worldgen.CableCars.STATION_BACK - 1, 2, -7, 7)
                : cableBox(car, car.length() - 2, car.length() + 14, -7, 7);
    }

    /** The base station's siding, the cable car's depot. */
    private static int[] cableDepot(me.daddychurchill.CityWorld.worldgen.CableCars.Car car) {
        return cableBox(car, me.daddychurchill.CityWorld.worldgen.CableCarDrawing.SIDING_W - 1, me.daddychurchill.CityWorld.worldgen.CableCarDrawing.LOOP_W + 1, -2, 2);
    }

    /** A city's cable car, from a chunk of it as it is drawn (once per car): stations, depot, cables; its route queued. */
    public static void offerCableCar(WorldGenLevel level, me.daddychurchill.CityWorld.CityWorldGenerator context,
            me.daddychurchill.CityWorld.worldgen.CableCars.Car car) {
        if (!enabled())
            return;
        ResourceKey<Level> dimension = level.getLevel().dimension();
        if (!cablePlanned.add(car.id() ^ dimension.location().hashCode()))
            return;
        String city = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, car.site());
        city = city == null ? "City" : city.replace('|', '/');
        String base = city + " Cable Car", summit = city + " Summit";
        int[] b = cableStation(car, true), t = cableStation(car, false), d = cableDepot(car);
        offer(dimension, base, b[0], b[1], b[2], b[3], false, "CABLE_CAR");
        offer(dimension, summit, t[0], t[1], t[2], t[3], false, "CABLE_CAR");
        offer(dimension, base + " Depot", d[0], d[1], d[2], d[3], true, "CABLE_CAR");
        long depotId = asDepot(idOf(dimension, d[0], d[1], d[2], d[3]));
        offerRails(dimension, MtrRails.cableRails(car));
        CableJob job = new CableJob(dimension, car, depotId, base, summit, city);
        CABLE_JOBS.putIfAbsent(car.id(), job); // one already made is dropped by routes(), on the server thread
        CityWorldMod.LOGGER.info("CityWorld: cable car {} to {} offered to MTR", base, summit);
    }

    // --- the metro -------------------------------------------------------------------------------------

    /**
     * A metro line waiting for MTR: its stations' platforms and its depots' sidings. A line that loops has one depot
     * whose trains run to the negative terminal on the low track and back on the high one, every {@code headway}
     * seconds; otherwise each track is a shuttle, one train from its own depot (A the low track, B the high).
     */
    private record MetroJob(ResourceKey<Level> dimension, me.daddychurchill.CityWorld.Support.Metro.Line line, long[] depotIds, List<String> names, String city,
            int headway, me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains trains) {
        long key() {
            return routeKey(depotIds[0]);
        }
    }

    private static final Map<Long, MetroJob> METRO_JOBS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<Long> metroPlanned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** MTR's London Underground 1996 stock, its compressed cars: three fit a metro platform. */
    private static final String METRO_TRAIN = "london_underground_1996";
    private static final double METRO_CAR = 19.5, METRO_BOGIE = 5.75;
    /** The most trains a service may have out at once: a metro line, a Local, an Intercity. */
    private static final int METRO_TRAINS = 12, LOCAL_TRAINS = 20, INTERCITY_TRAINS = 16;

    /**
     * MTR's depot frequency for a train every {@code seconds}: its departures come 4 game hours / frequency apart, 200
     * real seconds / frequency in a 20-minute day. 0 seconds: the old one-train timetable.
     */
    static int frequencyFor(int seconds) {
        return seconds <= 0 ? ROUTE_FREQUENCY : Math.max(1, Math.min(48, Math.round(200f / seconds)));
    }

    /** Trains per siding for {@code trains} over {@code sidings} (1 when the headway is 0). */
    static int perSiding(int headway, int trains, int sidings) {
        return headway <= 0 ? 1 : Math.max(1, (trains + Math.max(1, sidings) - 1) / Math.max(1, sidings));
    }

    /**
     * A city's metro, from any chunk of the city as it is drawn (once per line): its stations, its two depots and its
     * rails offered to MTR, and its services queued for when MTR has them. {@code shift}: the city's lift.
     */
    public static void offerMetro(WorldGenLevel level, me.daddychurchill.CityWorld.CityWorldGenerator context,
            me.daddychurchill.CityWorld.worldgen.CitySites.Site site, int shift, int headway,
            me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains trains) {
        if (!enabled())
            return;
        ResourceKey<Level> dimension = level.getLevel().dimension();
        me.daddychurchill.CityWorld.Support.Metro.Lines lines = me.daddychurchill.CityWorld.Support.Metro.linesOf(context, site);
        for (me.daddychurchill.CityWorld.Support.Metro.Line line : new me.daddychurchill.CityWorld.Support.Metro.Line[] { lines.ew(), lines.ns() })
            if (line != null && metroPlanned.add(line.id() ^ dimension.location().hashCode()))
                plan(() -> {
                    try {
                        String city = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, site);
                        city = city == null ? "City" : city.replace('|', '/');
                        List<String> names = new ArrayList<>();
                        for (me.daddychurchill.CityWorld.Support.Metro.Station s : line.stations()) {
                            String name = me.daddychurchill.CityWorld.Support.Metro.stationName(context, line, s);
                            names.add(name);
                            int[] box = me.daddychurchill.CityWorld.Support.Metro.stationBox(line, s);
                            // the station the walk from the railway station reaches: its area grown along the walk
                            // to meet the railway station's (MTR's interchange), its id still its own box's
                            int[] reach = me.daddychurchill.CityWorld.Support.MetroWalk.reach(context, site, line.name(), name);
                            if (lines.interchange() && s == line.stations().get(line.centre())) {
                                // the two lines' central stations: their areas grown a chunk each way so they overlap
                                // (MTR's interchange); otherwise they only touch at a corner
                                int g = 16;
                                reach = reach == null ? new int[] { box[0] - g, box[1] - g, box[2] + g, box[3] + g }
                                        : new int[] { Math.min(reach[0], box[0] - g), Math.min(reach[1], box[1] - g),
                                                Math.max(reach[2], box[2] + g), Math.max(reach[3], box[3] + g) };
                            }
                            if (reach != null && !stale() && QUEUE.add(new Offer(dimension, nonZero(idOf(dimension, box[0], box[1], box[2], box[3])),
                                    name.replace('|', '/'), Math.min(box[0], reach[0]), Math.min(box[1], reach[1]),
                                    Math.max(box[2], reach[2]), Math.max(box[3], reach[3]), false))) {
                                AREAS.put(nonZero(idOf(dimension, box[0], box[1], box[2], box[3])), box);
                                CityWorldMod.LOGGER.info("CityWorld: metro station {} reaches its interchange (area {},{} to {},{})", name,
                                        Math.min(box[0], reach[0]), Math.min(box[1], reach[1]), Math.max(box[2], reach[2]), Math.max(box[3], reach[3]));
                                continue;
                            }
                            offer(dimension, name, box[0], box[1], box[2], box[3], false);
                        }
                        long[] depotIds = new long[line.loops() ? 1 : 2];
                        for (int t = 0; t < depotIds.length; t++) {
                            int[] box = me.daddychurchill.CityWorld.Support.Metro.depotBox(line, t == 0);
                            String suffix = depotIds.length == 1 ? "" : t == 0 ? " A" : " B";
                            offer(dimension, city + " " + line.name() + " Depot" + suffix, box[0], box[1], box[2], box[3], true);
                            depotIds[t] = asDepot(idOf(dimension, box[0], box[1], box[2], box[3]));
                        }
                        offerRails(dimension, line.rails(line.floor(context) + 1 + shift));
                        MetroJob job = new MetroJob(dimension, line, depotIds, List.copyOf(names), city, headway, trains);
                        if (!stale())
                            METRO_JOBS.putIfAbsent(line.id(), job); // one already made is dropped by routes()
                    } catch (Throwable t) {
                        CityWorldMod.LOGGER.warn("CityWorld: offering a metro line to MTR failed: {}", t.toString());
                    }
                });
    }

    /** The platform whose middle is at {@code at} (within a block and a half): a metro track's platform at a station. */
    private static JsonObject platformAt(List<JsonObject> platforms, double[] at) {
        for (JsonObject p : platforms) {
            double[] m = mid(p);
            if (Math.abs(m[0] - at[0]) <= 1.5 && Math.abs(m[1] - at[1]) <= 1.5)
                return p;
        }
        return null;
    }

    /**
     * A depot's path asked for again. MTR works out a depot's path once, when asked, and one asked while its line's
     * rails were still waiting to be sent fails with PATH_NOT_FOUND. But MTR searches on the server thread and while it
     * searches (minutes, for a line 13 000 blocks long, and longest when there is no path) no train in the world moves.
     * So a failing depot is asked again only when it could help: rails have gone to MTR since it was last asked and
     * none are waiting; at most {@link #MAX_RETRIES} times, after which it is given up for good (kept with the offers:
     * {@link #gaveUpKey}). A player can still press MTR's "Refresh path" on the depot.
     */
    private static final Map<Long, Integer> RETRIES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_RETRIES = 3;
    /** Rail batches sent this session, per dimension; and per depot, that count when its path was last asked for. */
    private static final Map<ResourceKey<Level>, Integer> railsSent = new HashMap<>();
    private static final Map<Long, Integer> askedAt = new HashMap<>();

    /** The offer key saying a depot's path is no longer asked for. */
    private static long gaveUpKey(long depotId) {
        long k = depotId * 0xD6E8FEB86659FD93L ^ 0x47_41_56_45_55_50L;
        return k == 0 ? 1 : k;
    }

    /** Dimensions that have had rails sent since their depots were last looked at (a failed path may now be found). */
    private static final Set<ResourceKey<Level>> railsSince = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Map<Long, RouteJob> ROUTE_JOBS = new java.util.concurrent.ConcurrentHashMap<>();
    /** MTR's depot frequency for every hour: trains = this / 4 per (game) hour. */
    private static final int ROUTE_FREQUENCY = 8;
    /** Stations whose platforms are still to be numbered (by station id), from the scan round players. */
    private static final Map<Long, NumberJob> NUMBER_JOBS = new java.util.concurrent.ConcurrentHashMap<>();

    private record NumberJob(ResourceKey<Level> dimension, me.daddychurchill.CityWorld.worldgen.Railways.Hub hub) {
    }

    /** The trains: a Local is Class 377 (four or eight 17-block cars), an Intercity Class 802 (five or nine 25-block cars). */
    private static final String LOCAL_TRAIN = "class_377_southern", INTERCITY_TRAIN = "class_802_gwr";
    private static final double LOCAL_CAR = 17, INTERCITY_CAR = 25;
    private static final int INTERCITY_COLOUR = 0xC62828, EXPRESS_COLOUR = 0xB8860B;
    private static volatile Boolean loaded;

    // server thread only
    private static final Map<ResourceKey<Level>, Long> inFlight = new HashMap<>();
    private static Set<Long> offered;
    private static Path offeredFile;
    private static Api api;
    private static boolean broken;
    private static int ticks;

    /** True when MTR is installed (asked once). */
    public static boolean enabled() {
        Boolean l = loaded;
        if (l == null) {
            var mods = net.neoforged.fml.ModList.get();
            loaded = l = mods != null && mods.isLoaded("mtr");
        }
        return l;
    }

    /** Called by the mod constructor: the tick and stop listeners, only when MTR is installed. */
    public static void register() {
        me.daddychurchill.CityWorld.integration.mtr.bench.MtrBench.register();
        if (!enabled())
            return;
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(MtrStations::onTick);
        MtrTelemetry.register();
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(MtrStations::onStopped);
    }

    /**
     * A station CityWorld has drawn (any thread; called once per station, from the chunk that holds its name board).
     * The yard's block bounds become the station's area, every height.
     */
    public static void offer(WorldGenLevel level, String name, int minX, int minZ, int maxX, int maxZ) {
        offer(level.getLevel().dimension(), name, minX, minZ, maxX, maxZ);
    }

    private static void offer(ResourceKey<Level> dimension, String name, int minX, int minZ, int maxX, int maxZ) {
        RAILWAY_STATIONS.add(idOf(dimension, minX, minZ, maxX, maxZ));
        offer(dimension, name, minX, minZ, maxX, maxZ, false);
    }

    /**
     * Railway stations' ids (every offer of one goes through the method above), and those looked at again this
     * session: a railway station marked {@link #offered} without being made (before round 28, one lost under a metro
     * station's zone) is offered once more each session, and made if MTR lacks it.
     */
    private static final Set<Long> RAILWAY_STATIONS = java.util.concurrent.ConcurrentHashMap.newKeySet(),
            rechecked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * A station's depot (its stabling yard) as an MTR depot named "{@code <city>} Depot", and its line's routes queued
     * for when both stations have platforms in MTR; any thread.
     */
    public static void offerDepot(WorldGenLevel level, me.daddychurchill.CityWorld.CityWorldGenerator context, me.daddychurchill.CityWorld.worldgen.Railways railways, me.daddychurchill.CityWorld.worldgen.Railways.Depot depot) {
        if (!enabled())
            return;
        String name = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, depot.city());
        int[] box = depot.box();
        if (name == null)
            return;
        offer(level.getLevel().dimension(), name + " Depot", box[0], box[1], box[2], box[3], true);
        queueRoutes(level.getLevel().dimension(), context, railways, depot);
    }

    /**
     * Queue a depot for the services it is home to (once per depot), on a planner thread: a service's stations reach
     * far past what is generated, so their stations and every rail of the service are offered now, and the routes are
     * made when MTR has them all.
     */
    private static void queueRoutes(ResourceKey<Level> dimension, me.daddychurchill.CityWorld.CityWorldGenerator context, me.daddychurchill.CityWorld.worldgen.Railways railways, me.daddychurchill.CityWorld.worldgen.Railways.Depot depot) {
        int[] box = depot.box();
        long id = asDepot(idOf(dimension, box[0], box[1], box[2], box[3]));
        fareZone = railways.settings().fareZone();
        if (ROUTE_JOBS.containsKey(id) || !planned.add(id))
            return;
        plan(() -> {
            try {
                String city = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, depot.city());
                var line = depot.line();
                List<MtrServices.Service> home = new ArrayList<>();
                Set<Long> seen = new HashSet<>();
                List<me.daddychurchill.CityWorld.worldgen.CitySites.Site[]> near = new ArrayList<>();
                near.add(new me.daddychurchill.CityWorld.worldgen.CitySites.Site[] { line.link().a(), line.link().b() });
                for (var end : new me.daddychurchill.CityWorld.worldgen.CitySites.Site[] { line.link().a(), line.link().b() })
                    for (var partner : railways.partnersOf(end))
                        near.add(new me.daddychurchill.CityWorld.worldgen.CitySites.Site[] { end, partner });
                for (MtrServices.Kind kind : MtrServices.Kind.values())
                    for (var pair : near) {
                        MtrServices.Service service = MtrServices.serviceOn(railways, pair[0], pair[1], kind);
                        if (service == null || !seen.add(service.id()))
                            continue;
                        // from its other end where only that has a depot, or a nearer one (oriented)
                        MtrServices.Service run = oriented(railways, service);
                        var homeOf = homeDepot(railways, run);
                        if (homeOf == depot)
                            home.add(run);
                        else if (homeOf == null && unhomed.add(service.id()) && !stale())
                            CityWorldMod.LOGGER.warn("CityWorld: no depot for the {} service {} - {} (every depot on it "
                                    + "lies past a turn back from both ends): it gets no trains",
                                    service.kind() == MtrServices.Kind.LOCAL ? "Local" : "Intercity",
                                    me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, service.first().site()),
                                    me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, service.last().site()));
                    }
                // the ICE expresses this depot is home to (7.4 round 28)
                for (MtrServices.Service service : MtrServices.expresses(railways)) {
                    if (!seen.add(service.id()))
                        continue;
                    MtrServices.Service run = oriented(railways, service);
                    var homeOf = homeDepot(railways, run);
                    if (homeOf == depot)
                        home.add(run);
                    else if (homeOf == null && unhomed.add(service.id()) && !stale())
                        CityWorldMod.LOGGER.warn("CityWorld: no depot for the ICE {} - {}: it gets no trains",
                                me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, service.first().site()),
                                me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, service.last().site()));
                }
                List<Run> runs = new ArrayList<>();
                // every rail these services and the way to the yard need: the routes are made once MTR has them all
                // (a depot's path asked for before its track is in fails, and asking again stops every train)
                Set<Long> needed = new HashSet<>();
                java.util.function.Consumer<java.util.Collection<MtrRails.Rail>> offerRails = rails -> {
                    for (MtrRails.Rail rail : rails)
                        needed.add(rail.id());
                    offerRails(dimension, rails);
                };
                for (MtrServices.Service service : home) {
                    List<String> names = new ArrayList<>();
                    double length = 0;
                    for (MtrServices.Call call : service.calls()) {
                        var hub = call.hub();
                        String name = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, hub.site());
                        names.add(name == null ? "?" : name.replace('|', '/'));
                        offer(dimension, name, hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ());
                        numberLater(dimension, hub);
                        offerRails.accept(MtrRails.of(railways, hub));
                        // every line at the station, not just the service's: two lines leaving the same end share
                        // their first stretch, which belongs to one of them
                        for (var partner : railways.partnersOf(hub.site())) {
                            var l = railways.lineBetween(hub.site(), partner);
                            if (l != null)
                                offerRails.accept(MtrRails.of(railways, l));
                        }
                    }
                    for (int i = 0; i + 1 < service.calls().size(); i++) {
                        var l = railways.lineBetween(service.calls().get(i).hub().site(), service.calls().get(i + 1).hub().site());
                        if (l != null)
                            offerRails.accept(MtrRails.of(railways, l));
                        length += lengthOf(l, service.calls().get(i).hub().site(), service.calls().get(i + 1).hub().site());
                    }
                    runs.add(new Run(service, List.copyOf(names), length));
                    int shares = railways.services2() ? MAX_SHARES_2 : MAX_SHARES;
                    if (runs.size() >= shares) {
                        if (home.size() > shares && !stale())
                            CityWorldMod.LOGGER.warn("CityWorld: {} Depot is home to {} services and runs {}: the rest "
                                    + "get no trains", city, home.size(), shares);
                        break;
                    }
                }
                offerRails.accept(MtrRails.of(railways, depot));
                if (!runs.isEmpty()) {
                    // the depot's own line and the stations at its ends, with their lines: a depot one line beyond a
                    // service's first stop is reached through a station the service never calls at
                    offerRails.accept(MtrRails.of(railways, line));
                    for (var end : new me.daddychurchill.CityWorld.worldgen.CitySites.Site[] { line.link().a(), line.link().b() }) {
                        var hub = railways.hubOf(end);
                        if (hub != null)
                            offerRails.accept(MtrRails.of(railways, hub));
                        for (var partner : railways.partnersOf(end)) {
                            var l = railways.lineBetween(end, partner);
                            if (l != null)
                                offerRails.accept(MtrRails.of(railways, l));
                        }
                    }
                }
                if (!runs.isEmpty() && city != null && !stale()
                        && ROUTE_JOBS.putIfAbsent(id, new RouteJob(dimension, id, depot, city.replace('|', '/'), List.copyOf(runs),
                                railways.settings().headway(), railways.settings().trains(), Set.copyOf(needed),
                                railways.settings().capTrains())) == null && !offered.contains(revisedKey(id)))
                    CityWorldMod.LOGGER.info("CityWorld: {} Depot's {} service(s) queued for MTR", city, runs.size());
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: planning MTR services failed: {}", t.toString());
            }
        });
    }

    /** A line's length along its route (its corners), or straight between its cities where it has none. */
    private static double lengthOf(me.daddychurchill.CityWorld.worldgen.Railways.Line line,
            me.daddychurchill.CityWorld.worldgen.CitySites.Site a, me.daddychurchill.CityWorld.worldgen.CitySites.Site b) {
        double length = 0;
        if (line != null && line.corners() != null)
            for (int i = 0; i + 1 < line.corners().size(); i++)
                length += Math.hypot(line.corners().get(i + 1)[0] - line.corners().get(i)[0],
                        line.corners().get(i + 1)[1] - line.corners().get(i)[1]);
        return length > 0 ? length : Math.hypot(a.centreX() - b.centreX(), a.centreZ() - b.centreZ());
    }

    /**
     * The trains a railway service needs out to keep its headway: its round trip (the track at {@link #RUN_SPEED}
     * blocks a second, {@link #STOP_SECONDS} a call, each way) over the headway, half as many again for trains
     * running late, and one; never more than {@code most}. MTR sends another train out whenever one is late, so
     * without this a service on busy track puts out all {@code most}.
     */
    static int trainsFor(double length, int stops, int headway, int most) {
        if (headway <= 0)
            return 1;
        double round = 2 * (length / RUN_SPEED + stops * STOP_SECONDS);
        return Math.max(2, Math.min(most, (int) Math.ceil(1.5 * round / headway) + 1));
    }

    private static final double RUN_SPEED = 40, STOP_SECONDS = 40;

    /** Depots whose services have been worked out this session. */
    private static final Set<Long> planned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Services found to have no depot (said once a session each). */
    private static final Set<Long> unhomed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** A yard is split between at most this many services (it has seven sidings). */
    private static final int MAX_SHARES = 4;
    /**
     * From 7.4's round 24 ({@code Railways.services2}): a depot one line beyond a service's first stop brings a yard
     * more services (two yards were home to five or six, 12 000 blocks round R23Fix's spawn), a siding each at least.
     */
    private static final int MAX_SHARES_2 = 6;

    /**
     * The depot a service runs from: the depot of the first of its lines (in call order) that has one; else, at the
     * first of its stops that has one, a depot on another line from there (its lines in key order); null if none.
     * Only as far as the service's first turn back: MTR finds a train's way from its siding to the first platform
     * (and back) without reversing on the way, so a depot past a turn back never gets a path (and searching for one
     * stops every train in the world for minutes). For the same reason a depot on another line at a later stop must
     * be on a line the train can leave by toward the first stop (the stop's {@code in} end, from the far side).
     * Failing those (7.4 round 24 on): a depot one line beyond the first stop, through a neighbouring station.
     * A service with none this way round is run from its other end ({@link MtrServices#reversed}; queueRoutes).
     */
    public static me.daddychurchill.CityWorld.worldgen.Railways.Depot homeDepot(me.daddychurchill.CityWorld.worldgen.Railways railways, MtrServices.Service service) {
        Home home = home(railways, service);
        return home == null ? null : home.depot();
    }

    /** Whether a service has a depot, so trains (for the Navigator's journeys). */
    public static boolean runs(me.daddychurchill.CityWorld.worldgen.Railways railways, MtrServices.Service service) {
        return home(railways, oriented(railways, service)) != null;
    }

    /** For the probe: a service's depot (its box's corner) and how far it lies, run from the better end; "none". */
    public static String hasHome(me.daddychurchill.CityWorld.worldgen.Railways railways, MtrServices.Service service) {
        Home home = home(railways, oriented(railways, service));
        return home == null ? "none" : home.depot().box()[0] + "," + home.depot().box()[1] + ":" + home.far();
    }

    /** A service's depot and how many calls from the service's first it lies (its trains' empty run). */
    private record Home(me.daddychurchill.CityWorld.worldgen.Railways.Depot depot, int far) {
    }

    private static Home home(me.daddychurchill.CityWorld.worldgen.Railways railways, MtrServices.Service service) {
        var calls = service.calls();
        int reach = calls.size() - 1; // the last call a train from the depot reaches without reversing
        for (int i = 1; i < calls.size() - 1; i++)
            if (calls.get(i).turnsBack()) {
                reach = i;
                break;
            }
        for (int i = 0; i < reach; i++) {
            var l = railways.lineBetween(calls.get(i).hub().site(), calls.get(i + 1).hub().site());
            var d = l == null ? null : railways.depotOf(l);
            if (d != null)
                return new Home(d, i);
        }
        for (int i = 0; i <= reach; i++) {
            MtrServices.Call call = calls.get(i);
            if (!call.stops())
                continue;
            var site = call.hub().site();
            List<me.daddychurchill.CityWorld.worldgen.CitySites.Site> partners = new ArrayList<>(railways.partnersOf(site));
            partners.sort(java.util.Comparator.comparingLong(me.daddychurchill.CityWorld.worldgen.Railways::key));
            for (var partner : partners) {
                if (i > 0) {
                    // into the station by this line's end and out by the far one, which must be the end toward the
                    // first stop
                    var at = call.hub().attach().get(me.daddychurchill.CityWorld.worldgen.Railways.key(partner));
                    if (at == null || at.end() != -call.in())
                        continue;
                }
                var l = railways.lineBetween(site, partner);
                var d = l == null ? null : railways.depotOf(l);
                if (d != null)
                    return new Home(d, i);
            }
        }
        if (!railways.services2())
            return null;
        // one line beyond the first stop: on a line that runs straight on through a neighbouring station to the
        // line from there to the first stop (no reversing on the way; see depotBehind for the platform it comes into)
        var first = calls.get(0).hub().site();
        List<me.daddychurchill.CityWorld.worldgen.CitySites.Site> near = new ArrayList<>(railways.partnersOf(first));
        near.sort(java.util.Comparator.comparingLong(me.daddychurchill.CityWorld.worldgen.Railways::key));
        for (var via : near) {
            var hub = railways.hubOf(via);
            var back = hub == null ? null : hub.attach().get(me.daddychurchill.CityWorld.worldgen.Railways.key(first));
            if (back == null || railways.lineBetween(first, via) == null)
                continue;
            List<me.daddychurchill.CityWorld.worldgen.CitySites.Site> beyond = new ArrayList<>(railways.partnersOf(via));
            beyond.sort(java.util.Comparator.comparingLong(me.daddychurchill.CityWorld.worldgen.Railways::key));
            for (var far : beyond) {
                var at = hub.attach().get(me.daddychurchill.CityWorld.worldgen.Railways.key(far));
                if (at == null || at.end() != -back.end()
                        || me.daddychurchill.CityWorld.worldgen.Railways.key(far) == me.daddychurchill.CityWorld.worldgen.Railways.key(first))
                    continue;
                var l = railways.lineBetween(via, far);
                var d = l == null ? null : railways.depotOf(l);
                if (d != null)
                    return new Home(d, calls.size());
            }
        }
        return null;
    }

    /**
     * The way round a service is run: its own, unless it has no depot that way (they lie past a turn back) or, in a
     * world of 7.4's round 24 on, its other end is nearer one (a shorter empty run from the yard; a depot beyond the
     * first stop counts as furthest).
     */
    private static MtrServices.Service oriented(me.daddychurchill.CityWorld.worldgen.Railways railways, MtrServices.Service service) {
        Home own = home(railways, service);
        if (own != null && !railways.services2())
            return service;
        MtrServices.Service other = MtrServices.reversed(service);
        Home far = home(railways, other);
        return far != null && (own == null || far.far() < own.far()) ? other : service;
    }

    private static void offerRails(ResourceKey<Level> dimension, java.util.Collection<MtrRails.Rail> rails) {
        if (stale())
            return;
        for (MtrRails.Rail rail : rails)
            if (railsQueued.add(rail.id()))
                RAILS.add(new RailOffer(dimension, rail));
    }

    /** Rails CityWorld has laid nodes for (any thread; from each chunk as it is drawn). */
    public static void offerRails(WorldGenLevel level, java.util.Collection<MtrRails.Rail> rails) {
        if (!enabled())
            return;
        ResourceKey<Level> dimension = level.getLevel().dimension();
        for (MtrRails.Rail rail : rails)
            if (railsQueued.add(rail.id()))
                RAILS.add(new RailOffer(dimension, rail));
    }

    private static void offer(ResourceKey<Level> dimension, String name, int minX, int minZ, int maxX, int maxZ,
            boolean depot) {
        offer(dimension, name, minX, minZ, maxX, maxZ, depot, "TRAIN");
    }

    private static void offer(ResourceKey<Level> dimension, String name, int minX, int minZ, int maxX, int maxZ,
            boolean depot, String mode) {
        if (!enabled() || name == null || name.isBlank() || stale())
            return;
        long id = idOf(dimension, minX, minZ, maxX, maxZ);
        if (depot)
            id = asDepot(id);
        else
            AREAS.put(id, new int[] { minX, minZ, maxX, maxZ });
        QUEUE.add(new Offer(dimension, id == 0 ? 1 : id, name.replace('|', '/'), minX, minZ, maxX, maxZ, depot, mode));
    }

    private static long nonZero(long id) {
        return id == 0 ? 1 : id;
    }

    /** A depot's id from {@link #idOf} its box: never a station's. */
    private static long asDepot(long id) {
        long d = id * 0x9E3779B97F4A7C15L ^ 0x44_45_50_4FL;
        return d == 0 ? 1 : d;
    }

    /** A station's id: a mix of its yard and dimension, never 0. */
    static long idOf(ResourceKey<Level> dimension, int minX, int minZ, int maxX, int maxZ) {
        long h = 0x43_57_4D_54_52_00_00_00L ^ dimension.location().toString().hashCode();
        for (int v : new int[] { minX, minZ, maxX, maxZ }) {
            h ^= v;
            h *= 0x9E3779B97F4A7C15L;
            h ^= h >>> 31;
        }
        return h == 0 ? 1 : h;
    }

    /**
     * The server's session: bumped when it stops, so a planner task still running from the last world (singleplayer:
     * quit, then open another) drops what it finds instead of offering it to the next world's MTR.
     */
    private static volatile int session;
    private static final ThreadLocal<Integer> TASK_SESSION = new ThreadLocal<>();

    /** Runs a planning task on a planner thread, tagged with this session. */
    private static void plan(Runnable task) {
        int s = session;
        me.daddychurchill.CityWorld.Support.Planners.run(() -> {
            if (s != session)
                return;
            TASK_SESSION.set(s);
            try {
                task.run();
            } finally {
                TASK_SESSION.remove();
            }
        });
    }

    /** Whether this thread is a planner task from a session that has since stopped (its finds are dropped). */
    private static boolean stale() {
        Integer s = TASK_SESSION.get();
        return s != null && s != session;
    }

    /** A station's platforms to be numbered, unless they were already this session. */
    private static void numberLater(ResourceKey<Level> dimension, me.daddychurchill.CityWorld.worldgen.Railways.Hub hub) {
        long id = idOf(dimension, hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ());
        if (!stale() && !numbered.contains(id))
            NUMBER_JOBS.putIfAbsent(id, new NumberJob(dimension, hub));
    }

    /** The areas of the stations CityWorld offered this session, by id: whose boards are CityWorld's to link. */
    private static final Map<Long, int[]> AREAS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Whether a platform (MTR's JSON) lies in a station CityWorld offered this session. */
    static boolean ours(JsonObject platform) {
        double[] m = mid(platform);
        if (m == null)
            return false;
        for (int[] b : AREAS.values())
            if (m[0] >= b[0] && m[0] <= b[2] + 1 && m[1] >= b[1] && m[1] <= b[3] + 1)
                return true;
        return false;
    }

    /** The stations whose platforms were numbered this session (not asked for again every half minute). */
    private static final Set<Long> numbered = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void onStopped(net.neoforged.neoforge.event.server.ServerStoppedEvent event) {
        session++;
        broken = false;
        MtrPids.broken = false;
        ticks = 0;
        numbered.clear();
        rechecked.clear();
        AREAS.clear();
        QUEUE.clear();
        RAILS.clear();
        railsQueued.clear();
        ROUTE_JOBS.clear();
        NUMBER_JOBS.clear();
        METRO_JOBS.clear();
        CABLE_JOBS.clear();
        cablePlanned.clear();
        metroPlanned.clear();
        RETRIES.clear();
        railsSent.clear();
        askedAt.clear();
        planned.clear();
        unhomed.clear();
        quickLists = 0;
        railsSince.clear();
        inFlight.clear();
        MtrPids.clear();
        standing.clear();
        cleared.clear();
        linesSignalled.clear();
        TRAIN_CAPS.clear();
        plannedDuties.clear();
        capacityRetry.clear();
        headwayPending.clear();
        capReports.clear();
        MtrTimetables.reset();
        offered = null;
        offeredFile = null;
    }

    /** How far round a player the stations of land generated before this build are found (blocks). */
    private static final int NEAR = 768;
    private static final java.util.concurrent.atomic.AtomicBoolean scanning = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The stations round each player, offered from a planner thread: a world explored before MTR (or before this
     * build) drew its boards already, so the board's offer never came. Planning is a pure function of the seed, so
     * this finds the same stations, with the same ids, as the boards would.
     */
    private static void nearPlayers(MinecraftServer server) {
        record Spot(ServerLevel level, me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen, int x, int z, int reach) {
        }
        List<Spot> spots = new ArrayList<>();
        for (var player : server.getPlayerList().getPlayers())
            if (player.serverLevel().getChunkSource().getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen)
                spots.add(new Spot(player.serverLevel(), gen, player.getBlockX(), player.getBlockZ(), NEAR));
        Build b = build;
        if (b != null) {
            ServerLevel level = server.getLevel(b.dimension());
            if (level != null && level.getChunkSource().getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen)
                spots.add(new Spot(level, gen, b.x(), b.z(), b.radius()));
        }
        if (spots.isEmpty() || !scanning.compareAndSet(false, true))
            return;
        plan(() -> {
            try {
                for (Spot spot : spots) {
                    var railways = spot.gen().railways();
                    if (railways == null)
                        continue;
                    var context = spot.gen().getContext(spot.level());
                    fareZone = railways.settings().fareZone();
                    int near = spot.reach();
                    for (var hub : railways.hubsTouching(spot.x() - near, spot.z() - near, spot.x() + near, spot.z() + near)) {
                        String name = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, hub.site());
                        offer(spot.level().dimension(), name, hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ());
                        numberLater(spot.level().dimension(), hub);
                    }
                    for (var depot : railways.depotsTouching(spot.x() - near, spot.z() - near, spot.x() + near, spot.z() + near)) {
                        String name = me.daddychurchill.CityWorld.Support.PlaceNames.ofCity(context, depot.city());
                        int[] box = depot.box();
                        if (name != null)
                            offer(spot.level().dimension(), name + " Depot", box[0], box[1], box[2], box[3], true);
                        queueRoutes(spot.level().dimension(), context, railways, depot);
                    }
                    // the track: every rail round the player, once
                    for (var rail : MtrRails.railsTouching(railways, spot.x() - near, spot.z() - near, spot.x() + near,
                            spot.z() + near))
                        if (!stale() && railsQueued.add(rail.id()))
                            RAILS.add(new RailOffer(spot.level().dimension(), rail));
                }
                // the metro lines round the player: their track again, so a line drawn before 7.4's round 23 gets the
                // signal blocks at its terminals (only rails MTR lacks are sent)
                for (Spot spot : spots) {
                    var context = spot.gen().getContext(spot.level());
                    var sites = spot.gen().citySites();
                    if (sites == null || !context.metro)
                        continue;
                    java.util.Set<me.daddychurchill.CityWorld.worldgen.CitySites.Site> near = new java.util.HashSet<>();
                    for (int x = spot.x() - spot.reach(); x <= spot.x() + spot.reach(); x += 64)
                        for (int z = spot.z() - spot.reach(); z <= spot.z() + spot.reach(); z += 64) {
                            var site = sites.influencing(x >> 4, z >> 4);
                            if (site != null)
                                near.add(site);
                        }
                    for (var site : near) {
                        var lines = me.daddychurchill.CityWorld.Support.Metro.linesOf(context, site);
                        for (var line : new me.daddychurchill.CityWorld.Support.Metro.Line[] { lines.ew(), lines.ns() })
                            if (line != null && line.loops())
                                offerRails(spot.level().dimension(), line.rails(line.floor(context) + 1 + sites.shift(site)));
                    }
                }
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: finding stations for MTR failed: {}", t.toString());
            } finally {
                scanning.set(false);
            }
        });
    }

    private static void onTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (broken || ++ticks % 20 != 0)
            return;
        MinecraftServer server = event.getServer();
        try {
            MtrTimetables.tick(server, ticks);
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable tick failed: {}", t.toString());
        }
        if (ticks % 600 == 20 || ticks == 100)
            nearPlayers(server);
        if (ticks % 200 == 140)
            MtrPids.link(server);
        if (ticks % 1200 == 600) {
            MtrDump.ours = id -> offered != null && ourDepot(id);
            MtrDump.write(server);
        }
        if (ticks % 1200 == 620)
            sweepTick(server);
        if (ticks % 6000 == 1000 && build != null) {
            String status = buildStatus();
            CityWorldMod.LOGGER.info("CityWorld: {}", status.replace("\n", ";"));
            // done: every depot of the area sent and no track left to send, so the area is no longer scanned (round
            // 31's build went on rescanning 12000 blocks every 30 s after it had finished)
            if (status.contains(": 0 depot(s) still waiting") && RAILS.isEmpty())
                CityWorldMod.LOGGER.info("CityWorld: {}", stopBuild().replace("Stopped building", "Finished building"));
        }
        boolean routesDue = ticks % 600 == 320 && (!ROUTE_JOBS.isEmpty() || !railsSince.isEmpty() || !NUMBER_JOBS.isEmpty()
                || !METRO_JOBS.isEmpty() || !CABLE_JOBS.isEmpty());
        // the platforms for linking departure boards: listed while routes are made, so after a reload (every route
        // made) a board in a chunk first visited later was never linked; list them where a player is
        boolean platformsDue = ticks % 600 == 440;
        if (QUEUE.isEmpty() && RAILS.isEmpty() && !routesDue && !platformsDue)
            return;
        try {
            if (api == null)
                api = new Api();
            if (!api.ready())
                return; // MTR builds its simulators on ServerStarted; a message before that is dropped
            loadOffered(server);
            // what is waiting, by dimension (an offer for a dimension already in flight waits its turn)
            Map<ResourceKey<Level>, List<Offer>> byDimension = new HashMap<>();
            List<Offer> later = new ArrayList<>();
            Offer o;
            while ((o = QUEUE.poll()) != null) {
                if (offered.contains(o.id()) && !(RAILWAY_STATIONS.contains(o.id()) && rechecked.add(o.id())))
                    continue;
                Long since = inFlight.get(o.dimension());
                if (since != null && ticks - since < TIMEOUT_TICKS) {
                    later.add(o);
                    continue;
                }
                List<Offer> list = byDimension.computeIfAbsent(o.dimension(), k -> new ArrayList<>());
                if (list.size() < BATCH)
                    list.add(o);
                else
                    later.add(o);
            }
            QUEUE.addAll(later);
            for (var entry : byDimension.entrySet()) {
                ServerLevel level = server.getLevel(entry.getKey());
                if (level == null)
                    continue;
                inFlight.put(entry.getKey(), (long) ticks);
                send(server, level, dedupe(entry.getValue()));
            }
            // then the rails, a batch per dimension not busy with stations
            Map<ResourceKey<Level>, List<MtrRails.Rail>> rails = new HashMap<>();
            List<RailOffer> railsLater = new ArrayList<>();
            RailOffer r;
            while ((r = RAILS.poll()) != null) {
                if (offered.contains(r.rail().id()))
                    continue;
                Long since = inFlight.get(r.dimension());
                List<MtrRails.Rail> list = rails.computeIfAbsent(r.dimension(), k -> new ArrayList<>());
                if (since != null && ticks - since < TIMEOUT_TICKS || list.size() >= RAIL_BATCH)
                    railsLater.add(r);
                else
                    list.add(r.rail());
            }
            RAILS.addAll(railsLater);
            for (var entry : rails.entrySet()) {
                ServerLevel level = server.getLevel(entry.getKey());
                if (level == null || entry.getValue().isEmpty())
                    continue;
                inFlight.put(entry.getKey(), (long) ticks);
                sendRails(server, level, entry.getValue());
            }
            if (routesDue)
                routes(server);
            if (platformsDue)
                listPlatforms(server);
        } catch (Throwable t) {
            broken = true;
            CityWorldMod.LOGGER.warn("CityWorld: MTR stations are off for this session: {}", t.toString());
        }
    }

    /**
     * MTR's platforms for {@link MtrPids}, in each dimension a player is in: when there is no list yet (a world just
     * loaded), and every five minutes after (a station MTR has since been given).
     */
    private static void listPlatforms(MinecraftServer server) throws Exception {
        java.util.Set<ResourceKey<Level>> dims = new java.util.HashSet<>();
        for (var player : server.getPlayerList().getPlayers())
            dims.add(player.serverLevel().dimension());
        // Apply saved limits once after startup even on a measurement server with nobody logged in.
        Set<ResourceKey<Level>> initialCaps = new HashSet<>();
        for (ServerLevel level : server.getAllLevels())
            if ((!capReports.containsKey(level.dimension()) || capacityRetry.contains(level.dimension()))
                    && level.getChunkSource().getGenerator() instanceof CityWorldChunkGenerator gen
                    && gen.transitCapacity().enabled())
                initialCaps.add(level.dimension());
        dims.addAll(initialCaps);
        // again every five minutes, or every 30 s while a line map waits for its station's routes: but only
        // QUICK_LISTS times running (a station that never gets routes would have MTR listed every 30 s for ever);
        // counted afresh whenever routes are made
        boolean five = ticks % 6000 == 440, quick = !five && MtrPids.waiting && quickLists < QUICK_LISTS;
        if (quick)
            quickLists++;
        for (ResourceKey<Level> dim : dims) {
            if (MtrPids.PLATFORMS.containsKey(dim) && !five && !quick && !initialCaps.contains(dim))
                continue;
            Long since = inFlight.get(dim);
            if (since != null && ticks - since < TIMEOUT_TICKS)
                continue;
            ServerLevel level = server.getLevel(dim);
            if (level == null)
                continue;
            MtrPids.waiting = false;
            listForCapacity(server, level, capacity(level), (have, live) -> {
                if (have == null)
                    return;
                try {
                    MtrPids.remember(dim, objects(have, "platforms"), objects(have, "routes"));
                    signalLines(level, objects(have, "depots"));
                    capSidings(server, level, objects(have, "sidings"));
                    watchStanding(server, level, objects(have, "depots"), objects(have, "routes"));
                    syncFrequencies(server, level, have, live);
                    clearAllOnce(server, level, objects(have, "depots"));
                } catch (Throwable t) {
                    CityWorldMod.LOGGER.warn("CityWorld: listing MTR platforms failed: {}", t.toString());
                }
            });
        }
    }

    /** How many 30 s listings in a row a waiting line map gets ({@link #listPlatforms}); server thread only. */
    private static final int QUICK_LISTS = 6;
    private static int quickLists;

    /** Per metro siding (by its ends, {@link #sidingKey}): the most trains its line can run ({@code Line.maxTrains}). */
    private static final Map<String, Integer> TRAIN_CAPS = new java.util.concurrent.ConcurrentHashMap<>();

    private static String sidingKey(int[] ends) {
        boolean swap = ends[0] > ends[2] || ends[0] == ends[2] && ends[1] > ends[3];
        return swap ? ends[2] + "," + ends[3] + "," + ends[0] + "," + ends[1]
                : ends[0] + "," + ends[1] + "," + ends[2] + "," + ends[3];
    }

    /**
     * A metro siding allowed more trains than its line can run ({@link #TRAIN_CAPS}): a line offered before 7.4's
     * round 23 was allowed twelve, and MTR sends more out whenever trains fall behind, until the line locks solid.
     * Lowered to the line's limit; a departure with no train free is skipped (the frequency stays).
     */
    private static void capSidings(MinecraftServer server, ServerLevel level, List<JsonObject> sidings) {
        if (TRAIN_CAPS.isEmpty())
            return;
        JsonArray out = new JsonArray();
        for (JsonObject s : sidings) {
            if (!s.has("position1") || !s.has("position2") || !s.has("maxVehicles"))
                continue;
            JsonObject a = s.getAsJsonObject("position1"), b = s.getAsJsonObject("position2");
            Integer cap = TRAIN_CAPS.get(sidingKey(new int[] { a.get("x").getAsInt(), a.get("z").getAsInt(),
                    b.get("x").getAsInt(), b.get("z").getAsInt() }));
            if (cap == null || s.get("maxVehicles").getAsInt() <= cap)
                continue;
            s.addProperty("maxVehicles", cap);
            out.add(s);
        }
        if (out.isEmpty())
            return;
        try {
            JsonObject request = new JsonObject();
            request.add("sidings", out);
            for (String k : new String[] { "stations", "depots", "platforms", "routes", "lifts", "rails",
                    "signalModifications", "homes", "landmarks" })
                request.add(k, new JsonArray());
            int count = out.size();
            api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()),
                    updated -> CityWorldMod.LOGGER.info("CityWorld: {} metro siding(s) limited to the trains their "
                            + "lines can run", count));
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: could not limit metro sidings: {}", t.toString());
        }
    }

    /** CityWorld's depots whose city's metro lines were offered again this session. */
    private static final Set<Long> linesSignalled = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The metro lines of the city of each of CityWorld's depots MTR has, offered again once a session: a line drawn
     * before 7.4's round 23 lacks the signal blocks at its terminals, and {@link #nearPlayers} only reaches the cities
     * round a player. Only the signalled rails are new to MTR (they are different offers), so this sends a few dozen
     * rails a line, once.
     */
    private static void signalLines(ServerLevel level, List<JsonObject> depots) {
        if (offered == null || !(level.getChunkSource()
                .getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen))
            return;
        List<int[]> spots = new ArrayList<>();
        for (JsonObject d : depots) {
            if (!d.has("id") || !d.has("position1") || !d.has("position2"))
                continue;
            long id = d.get("id").getAsLong();
            if (!ourDepot(id) || !linesSignalled.add(id))
                continue;
            JsonObject a = d.getAsJsonObject("position1"), b = d.getAsJsonObject("position2");
            spots.add(new int[] { (a.get("x").getAsInt() + b.get("x").getAsInt()) / 2,
                    (a.get("z").getAsInt() + b.get("z").getAsInt()) / 2 });
        }
        if (spots.isEmpty())
            return;
        ResourceKey<Level> dimension = level.dimension();
        plan(() -> {
            try {
                var context = gen.getContext(level);
                var sites = gen.citySites();
                if (sites == null || !context.metro)
                    return;
                Set<me.daddychurchill.CityWorld.worldgen.CitySites.Site> seen = new HashSet<>();
                for (int[] spot : spots) {
                    var site = sites.influencing(spot[0] >> 4, spot[1] >> 4);
                    if (site == null || !seen.add(site))
                        continue;
                    var lines = me.daddychurchill.CityWorld.Support.Metro.linesOf(context, site);
                    for (var line : new me.daddychurchill.CityWorld.Support.Metro.Line[] { lines.ew(), lines.ns() })
                        if (line != null && line.loops()) {
                            offerRails(dimension, line.rails(line.floor(context) + 1 + sites.shift(site)));
                            TRAIN_CAPS.put(sidingKey(line.sidingEnds()), line.maxTrains());
                        }
                }
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: offering the metro lines of MTR depots failed: {}", t.toString());
            }
        });
    }

    /**
     * Per train seen arriving (platform, route, departure index): its time to arrival at the last look (ms), and since
     * when (server ticks: a paused or frozen server is not a train standing) that time has not changed. A moving train's time counts down and one held early at a
     * platform leaves at a fixed time; only a train that cannot move keeps the same time to arrival, look after look.
     */
    private static final Map<String, long[]> standing = new HashMap<>();
    /** When each depot was last cleared this session (server ticks). */
    private static final Map<Long, Long> cleared = new HashMap<>();
    /**
     * How long a train may stand with an unchanging time to arrival before its depot is cleared, and how long after
     * a clear before the same depot may be cleared again (server ticks). Longer than MTR's longest measured freeze
     * while it searches a depot's path (about 9 minutes), during which every train in the world stands.
     */
    private static final long STANDING_TICKS = 15 * 60 * 20L, CLEARED_TICKS = 30 * 60 * 20L;

    /**
     * Two trains that meet nose to nose on a single track (a metro terminal's stub, before round 23's signal blocks)
     * wait for each other for ever, and MTR keeps them so across saves. Every listing, the arrivals at the platforms
     * of CityWorld's depots' routes are asked for; a route with a train whose time to arrival has not changed for
     * {@link #STANDING_TICKS} has its depots cleared (MTR's "clear trains": the trains are removed and the timetable's
     * next departures leave the siding as usual). No path search: clearing does not freeze the world.
     */
    private static void watchStanding(MinecraftServer server, ServerLevel level, List<JsonObject> depots,
            List<JsonObject> routes) {
        if (offered == null)
            return;
        Map<Long, List<Long>> depotsByRoute = new HashMap<>();
        for (JsonObject d : depots) {
            if (!d.has("id") || !d.has("routeIds") || !"SUCCESSFUL".equals(
                    d.has("lastGeneratedStatus") ? d.get("lastGeneratedStatus").getAsString() : ""))
                continue;
            long id = d.get("id").getAsLong();
            if (!ourDepot(id))
                continue;
            for (var r : d.getAsJsonArray("routeIds"))
                depotsByRoute.computeIfAbsent(r.getAsLong(), k -> new ArrayList<>()).add(id);
        }
        Set<Long> platforms = new HashSet<>();
        for (JsonObject r : routes) {
            if (!r.has("id") || !depotsByRoute.containsKey(r.get("id").getAsLong()) || !r.has("routePlatformData"))
                continue;
            for (var stop : r.getAsJsonArray("routePlatformData"))
                if (stop.getAsJsonObject().has("platformId"))
                    platforms.add(stop.getAsJsonObject().get("platformId").getAsLong());
        }
        if (platforms.isEmpty())
            return;
        JsonObject request = new JsonObject();
        JsonArray ids = new JsonArray();
        platforms.forEach(ids::add);
        request.add("platformIds", ids);
        request.addProperty("maxCountPerPlatform", 3);
        request.addProperty("maxCountTotal", platforms.size() * 3);
        try {
            api.send(api.arrivals, server, level, api.newArrivals(request.toString()), answered -> {
                try {
                    stillStanding(server, level, JsonParser.parseString(api.json(answered)).getAsJsonObject(),
                            depotsByRoute);
                } catch (Throwable t) {
                    CityWorldMod.LOGGER.warn("CityWorld: reading MTR arrivals failed: {}", t.toString());
                }
            });
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR for arrivals: {}", t.toString());
        }
    }

    private static void stillStanding(MinecraftServer server, ServerLevel level, JsonObject answer,
            Map<Long, List<Long>> depotsByRoute) {
        if (!answer.has("arrivals"))
            return;
        long now = System.currentTimeMillis(), tick = ticks;
        Map<String, long[]> next = new HashMap<>();
        Set<Long> stuckRoutes = new HashSet<>();
        for (var e : answer.getAsJsonArray("arrivals")) {
            JsonObject a = e.getAsJsonObject();
            if (!a.has("realtime") || !a.get("realtime").getAsBoolean() || !a.has("arrival") || !a.has("routeId"))
                continue;
            long eta = a.get("arrival").getAsLong() - now, route = a.get("routeId").getAsLong();
            String key = (a.has("platformId") ? a.get("platformId").getAsLong() : 0) + ":" + route + ":"
                    + (a.has("departureIndex") ? a.get("departureIndex").getAsLong() : 0);
            long[] was = standing.get(key);
            long since = was != null && Math.abs(was[0] - eta) < 1500 ? was[1] : tick;
            next.put(key, new long[] { eta, since });
            if (tick - since >= STANDING_TICKS)
                stuckRoutes.add(route);
        }
        standing.clear();
        standing.putAll(next);
        Set<Long> clear = new HashSet<>();
        for (long route : stuckRoutes)
            for (long depot : depotsByRoute.getOrDefault(route, List.of())) {
                Long last = cleared.get(depot);
                if (last == null || tick - last >= CLEARED_TICKS)
                    clear.add(depot);
            }
        if (clear.isEmpty())
            return;
        clear.forEach(d -> cleared.put(d, tick));
        standing.keySet().removeIf(k -> stuckRoutes.contains(Long.parseLong(k.split(":")[1])));
        CityWorldMod.LOGGER.info("CityWorld: {} route(s) with trains standing for {} minutes; clearing the trains of "
                + "{} depot(s) so the timetable starts them again", stuckRoutes.size(), STANDING_TICKS / 1200,
                clear.size());
        try {
            long[] ids = clear.stream().mapToLong(Long::longValue).toArray();
            api.send(api.clearByDepotIds, server, level, api.newDepotIds(ids), done -> {
            });
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to clear depots: {}", t.toString());
        }
    }

    /** Whether a depot id is one CityWorld offered, or a share of one (see {@link #splitDepot}). */
    /**
     * Each of CityWorld's train depots kept to the world's headway (7.4 round 31): a depot's departures are set when
     * its routes are sent, so a changed headway (a new default, or a datapack's) reached only depots sent after it.
     * Every listing, a depot whose frequencies differ from what its routes' kind now asks for (a Local the headway, an
     * Intercity or ICE half as often, as {@link #sendRoutes} sets them) is sent again, its routes and sidings as they
     * are. An update asks MTR for no path; the trains already out run on, and the new timetable takes the next
     * departures. A cable car keeps its own; a depot of the player's is left alone.
     */
    private static void syncFrequencies(MinecraftServer server, ServerLevel level, JsonObject listed,
            MtrCapacity.Read live) {
        if (live == null || headwayPending.contains(level.dimension()))
            return;
        try {
            JsonArray out = frequencyUpdates(level, listed, live, headwayOverride);
            if (!out.isEmpty()) {
                int headway = policyHeadway((CityWorldChunkGenerator) level.getChunkSource().getGenerator(),
                        headwayOverride);
                int local = frequencyFor(headway), intercity = headway > 0 ? intercityFrequency(local) : local;
                sendFrequencies(server, level, out, updated -> CityWorldMod.LOGGER.info(
                        "CityWorld: {} depot(s) set to the headway ({} s: a Local every {} s, an Intercity or ICE every {} s)",
                        out.size(), headway, Math.round(200f / local), Math.round(200f / intercity)));
            }
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not set depots to the headway: {}", e.toString());
        }
    }

    private static JsonArray frequencyUpdates(ServerLevel level, JsonObject listed, MtrCapacity.Read live, int override) {
        JsonArray out = new JsonArray();
        if (offered == null || !(level.getChunkSource().getGenerator() instanceof CityWorldChunkGenerator gen))
            return out;
        TransitCapacity capacity = gen.transitCapacity();
        var railways = gen.railways();
        if (railways == null && !capacity.enabled())
            return out;
        int headway = policyHeadway(gen, override);
        if (headway <= 0 && !capacity.enabled())
            return out;
        int local = frequencyFor(headway);
        int intercity = headway > 0 ? intercityFrequency(local) : local;
        Map<Long, Integer> limits = capacity.enabled()
                ? rightSize(level, capacity, listed, out, new JsonArray(), Map.of(), live, local, intercity)
                : Map.of();
        List<JsonObject> routes = objects(listed, "routes");
        for (JsonObject d : objects(listed, "depots")) {
            if (!d.has("id") || !d.has("routeIds") || d.getAsJsonArray("routeIds").isEmpty()
                    || "CABLE_CAR".equals(d.has("transportMode") ? d.get("transportMode").getAsString() : "TRAIN")
                    || !ourDepot(d.get("id").getAsLong()))
                continue;
            JsonObject route = byId(routes, d.getAsJsonArray("routeIds").get(0).getAsLong());
            if (route == null || "CABLE_CAR".equals(route.has("transportMode") ? route.get("transportMode").getAsString() : ""))
                continue;
            boolean fast = "HIGH_SPEED".equals(route.has("routeType") ? route.get("routeType").getAsString() : "");
            long id = d.get("id").getAsLong();
            if (MtrTimetables.managed(id))
                continue; // its departures are the clock-face timetable's
            if (capacity.enabled() && !limits.containsKey(id))
                continue;
            int want = limits.getOrDefault(id, fast ? intercity : local);
            if (!hasFrequency(d, want)) {
                JsonObject dep = d.deepCopy();
                writeFrequency(dep, want);
                out.add(dep);
            }
        }
        return out;
    }

    private static void sendFrequencies(MinecraftServer server, ServerLevel level, JsonArray depots,
            Consumer<Object> applied) throws Exception {
        JsonObject request = new JsonObject();
        request.add("depots", depots);
        for (String key : new String[] { "stations", "platforms", "sidings", "routes", "lifts", "rails",
                "signalModifications", "homes", "landmarks" })
            request.add(key, new JsonArray());
        api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()), applied);
    }

    private static final class PlannedDuty {
        final MtrCapacity.Duty duty;
        final List<Long> sidings;
        final long firstPlatform, lastPlatform;
        Long previousGeneration;
        boolean generationQueued;

        PlannedDuty(MtrCapacity.Duty duty, List<JsonObject> yard, List<JsonObject> first, List<JsonObject> last) {
            this.duty = duty;
            sidings = yard.stream().filter(MtrStations::scheduled).map(siding -> siding.get("id").getAsLong()).toList();
            firstPlatform = first.getFirst().get("id").getAsLong();
            lastPlatform = last.getLast().get("id").getAsLong();
        }

        boolean answered(MtrCapacity.Generation generation) {
            return generation != null && !generationQueued && previousGeneration != null && !generation.running()
                    && generation.millis() > previousGeneration;
        }

        MtrCapacity.Duty withKnownYardTurns(MtrCapacity.Read live) {
            Map<MtrCapacity.Turn, Integer> yard = new HashMap<>();
            for (long siding : sidings) {
                Map<MtrCapacity.Turn, Integer> turns = new HashMap<>();
                addYardTurns(turns, live.outboundYards().get(siding), firstPlatform);
                addYardTurns(turns, live.inboundYards().get(siding), lastPlatform);
                turns.forEach((turn, count) -> yard.merge(turn, count, Math::max));
            }
            duty.turns().forEach((turn, count) -> yard.merge(turn, count, Integer::sum));
            return new MtrCapacity.Duty(duty.seconds(), duty.trains(), yard);
        }

        private static void addYardTurns(Map<MtrCapacity.Turn, Integer> turns, MtrCapacity.YardLeg leg, long platform) {
            if (leg != null && leg.platform() == platform)
                leg.turns().forEach((turn, count) -> turns.merge(turn, count, Integer::sum));
        }
    }

    private static final Map<Long, PlannedDuty> plannedDuties = new HashMap<>();
    private static final Set<ResourceKey<Level>> capacityRetry = new HashSet<>();
    private static final Set<ResourceKey<Level>> headwayPending = new HashSet<>();

    private static TransitCapacity capacity(ServerLevel level) {
        return level.getChunkSource().getGenerator() instanceof CityWorldChunkGenerator gen
                ? gen.transitCapacity() : TransitCapacity.DEFAULT;
    }

    private static boolean needsDuty(TransitCapacity capacity) {
        return capacity.pocketTurnsPerMinute() > 0 || capacity.fleetLimit();
    }

    private static void listForCapacity(MinecraftServer server, ServerLevel level, TransitCapacity capacity,
            BiConsumer<JsonObject, MtrCapacity.Read> callback) throws Exception {
        if (!needsDuty(capacity)) {
            api.send(api.listData, server, level, api.newListRequest(), listed -> {
                JsonObject have;
                try {
                    have = JsonParser.parseString(api.json(listed)).getAsJsonObject();
                } catch (Exception e) {
                    CityWorldMod.LOGGER.warn("CityWorld: could not read MTR listing: {}", e.toString());
                    have = null;
                }
                callback.accept(have, MtrCapacity.Read.EMPTY);
            });
            return;
        }
        Consumer<Exception> failed = e -> server.execute(() -> {
            capacityRetry.add(level.dimension());
            CityWorldMod.LOGGER.warn("CityWorld: could not read MTR's generated duties; will retry: {}", e.toString());
            callback.accept(null, null);
        });
        try {
            MtrCapacity.onSimulator(level, sim -> {
                JsonObject have = api.list(sim);
                MtrCapacity.Read live = MtrCapacity.Read.capture(sim, capacity.pocketTurnsPerMinute() > 0);
                server.execute(() -> {
                    capacityRetry.remove(level.dimension());
                    callback.accept(have, live);
                });
            }, failed);
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed.accept(e);
        }
    }

    private static final Map<ResourceKey<Level>, List<String>> capReports = new HashMap<>();

    public static String capacityReport(ServerLevel level) {
        var lines = capReports.get(level.dimension());
        if (lines == null)
            return "No capacity calculation has run in this dimension.";
        return lines.isEmpty() ? "No timetable frequencies capped." : String.join("\n", lines);
    }

    private static int policyHeadway(CityWorldChunkGenerator gen, int override) {
        var railways = gen.railways();
        return override > 0 ? override : railways == null
                ? gen.resolvedSettings().cities().railways().headway() : railways.settings().headway();
    }

    private static int intercityFrequency(int local) {
        return frequencyFor(Math.round(200f / Math.max(1, (local + 1) / 2)));
    }

    private static boolean hasFrequency(JsonObject depot, int frequency) {
        JsonArray have = depot.getAsJsonArray("frequencies");
        if (have == null || have.size() != 24)
            return false;
        for (var hour : have)
            if (hour.getAsInt() != frequency)
                return false;
        return true;
    }

    private static void writeFrequency(JsonObject depot, int frequency) {
        JsonArray hours = new JsonArray();
        for (int h = 0; h < 24; h++)
            hours.add(frequency);
        depot.add("frequencies", hours);
    }

    private static Map<Long, JsonObject> indexById(List<JsonObject> listed, JsonArray updates) {
        Map<Long, JsonObject> result = new java.util.TreeMap<>();
        for (JsonObject object : listed)
            result.put(object.get("id").getAsLong(), object);
        for (var update : updates) {
            JsonObject object = update.getAsJsonObject();
            result.put(object.get("id").getAsLong(), object);
        }
        return result;
    }

    private static final MtrCapacity.Duty UNKNOWN_DUTY = new MtrCapacity.Duty(0, 0, Map.of());

    private static Map<Long, Integer> rightSize(ServerLevel level, TransitCapacity capacity, JsonObject listed,
            JsonArray depotUpdates, JsonArray routeUpdates, Map<Long, PlannedDuty> pending,
            MtrCapacity.Read live, int local, int intercity) {
        boolean pocket = capacity.pocketTurnsPerMinute() > 0;
        boolean fleet = capacity.fleetLimit();
        var depots = indexById(objects(listed, "depots"), depotUpdates);
        var routes = indexById(objects(listed, "routes"), routeUpdates);
        var platforms = indexById(objects(listed, "platforms"), new JsonArray());
        var sidings = objects(listed, "sidings");
        List<MtrCapacity.Service> services = new ArrayList<>();
        Set<Long> provisionalServices = new HashSet<>();
        for (var entry : depots.entrySet()) {
            long id = entry.getKey();
            JsonObject depot = entry.getValue();
            JsonArray ids = depot.getAsJsonArray("routeIds");
            if (ids == null || ids.isEmpty() || "CABLE_CAR".equals(string(depot, "transportMode"))
                    || !pending.containsKey(id) && !ourDepot(id))
                continue;
            List<JsonObject> runs = new ArrayList<>();
            for (var routeId : ids) {
                JsonObject route = routes.get(routeId.getAsLong());
                if (route != null && !"CABLE_CAR".equals(string(route, "transportMode"))
                        && !Boolean.parseBoolean(string(route, "hidden")))
                    runs.add(route);
            }
            if (runs.isEmpty())
                continue;
            JsonObject first = runs.getFirst();
            boolean fast = "HIGH_SPEED".equals(string(first, "routeType"));
            boolean metro = !fast && string(first, "routeNumber").isEmpty()
                    && ids.get(0).getAsLong() == routeId(id, 1)
                    && !string(first, "name").startsWith("Local:");
            JsonArray hours = depot.getAsJsonArray("frequencies");
            int requested = pending.containsKey(id) && hours != null && !hours.isEmpty()
                    ? hours.get(0).getAsInt() : fast ? intercity : local;
            int want = metro && capacity.metroHeadway() > 0 ? frequencyFor(capacity.metroHeadway()) : requested;
            PlannedDuty estimate = pending.get(id);
            if (estimate == null)
                estimate = plannedDuties.get(id);
            MtrCapacity.Generation generation = live.generations().get(id);
            if (estimate != null && estimate.answered(generation) && "SUCCESSFUL".equals(generation.status()))
                estimate = null;
            boolean abandoned = !pending.containsKey(id) && offered.contains(gaveUpKey(id))
                    && (generation == null || !"SUCCESSFUL".equals(generation.status()));
            boolean failed = abandoned || estimate != null && estimate.answered(generation);
            MtrCapacity.Duty duty = failed ? UNKNOWN_DUTY
                    : estimate != null ? estimate.withKnownYardTurns(live) : live.duty(id);
            boolean provisional = !failed && (estimate != null || duty == null && fleet);
            if (duty == null)
                duty = fleet ? fallbackDuty(depot, runs, platforms, sidings, live.published()) : UNKNOWN_DUTY;
            String number = string(first, "routeNumber");
            String label = string(depot, "name") + " [" + id + "] " + (number.isEmpty() ? string(first, "name") : number);
            if (MtrTimetables.managed(id)) {
                // a clock-face depot: its departures are fixed load on the pockets, never trimmed or resent
                int rate = MtrTimetables.ratePer200(id);
                if (rate <= 0)
                    rate = requested;
                var fixed = new MtrCapacity.Service(id, label + " (clock-face)", fast, rate, rate, duty);
                fixed.fixed = true;
                services.add(fixed);
                continue;
            }
            var service = new MtrCapacity.Service(id, label, fast, Math.max(requested, want), want, duty);
            if (provisional)
                provisionalServices.add(id);
            if (want < requested)
                service.metro = "metro " + capacity.metroHeadway() + " s (f " + want + ")";
            if (fleet)
                service.limitFleet();
            services.add(service);
        }
        var loads = MtrCapacity.limitTurns(services, capacity.pocketTurnsPerMinute());
        Map<Long, Integer> result = new HashMap<>();
        List<String> report = new ArrayList<>();
        for (var service : services) {
            if (service.fixed)
                continue;
            result.put(service.id, service.applied);
            String basis = provisionalServices.contains(service.id) ? " (provisional duty)" : "";
            if (!service.fleetShortfall.isEmpty())
                report.add(service.name + " " + service.fleetShortfall + basis);
            if (service.applied >= service.requested)
                continue;
            List<String> reasons = new ArrayList<>();
            if (!service.metro.isEmpty())
                reasons.add(service.metro);
            if (!service.fleet.isEmpty())
                reasons.add(service.fleet);
            for (var turn : service.bindingTurns)
                reasons.add(String.format(java.util.Locale.ROOT, "pocket %s %.1f -> %.1f turns/min (budget %s, %d turns/duty)",
                        turn, perMinute(loads.requested().get(turn)), perMinute(loads.applied().get(turn)),
                        capacity.pocketTurnsPerMinute(), service.duty.turns().get(turn)));
            report.add(service.name + " requested f=" + service.requested + " applied f=" + service.applied
                    + " (" + String.join("; ", reasons) + ")" + basis);
        }
        if (pocket)
            loads.applied().forEach((turn, rate) -> {
                if (perMinute(rate) > capacity.pocketTurnsPerMinute() + 1e-9)
                    report.add("pocket " + turn + " still needs " + perMinute(rate) + " turns/min at f=1"
                            + " (budget " + capacity.pocketTurnsPerMinute() + ")");
            });
        var previous = capReports.put(level.dimension(), List.copyOf(report));
        for (String line : report)
            if (previous == null || !previous.contains(line))
                CityWorldMod.LOGGER.info("CityWorld: timetable cap {}", line);
        for (var update : depotUpdates) {
            JsonObject depot = update.getAsJsonObject();
            Integer frequency = result.get(depot.get("id").getAsLong());
            if (frequency != null)
                writeFrequency(depot, frequency);
        }
        return result;
    }

    private static double perMinute(int turns) {
        return 60.0 * turns / MtrCapacity.CYCLE_SECONDS;
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) ? object.get(key).getAsString() : "";
    }

    private static boolean scheduled(JsonObject siding) {
        return siding.has("maxVehicles") && siding.get("maxVehicles").getAsLong() >= 0;
    }

    private static long fleetSize(List<JsonObject> sidings) {
        long trains = 0;
        for (JsonObject siding : sidings) {
            if (!scheduled(siding))
                continue;
            long size = siding.get("maxVehicles").getAsLong();
            if (size == 0)
                return 0; // unlimited
            trains += size;
        }
        return trains == 0 ? -1 : trains; // no scheduled sidings
    }

    private static MtrCapacity.Duty fallbackDuty(JsonObject depot, List<JsonObject> runs,
            Map<Long, JsonObject> platforms, List<JsonObject> sidings, Map<Long, List<Long>> published) {
        JsonObject p = depot.getAsJsonObject("position1"), q = depot.getAsJsonObject("position2");
        List<JsonObject> yard = p == null || q == null ? List.of() : inBox(sidings, new int[] {
                Math.min(p.get("x").getAsInt(), q.get("x").getAsInt()), Math.min(p.get("z").getAsInt(), q.get("z").getAsInt()),
                Math.max(p.get("x").getAsInt(), q.get("x").getAsInt()), Math.max(p.get("z").getAsInt(), q.get("z").getAsInt())
        });
        List<List<JsonObject>> stops = new ArrayList<>();
        double correction = 0;
        for (JsonObject route : runs) {
            List<JsonObject> calls = new ArrayList<>();
            for (var call : route.getAsJsonArray("routePlatformData")) {
                var platform = platforms.get(call.getAsJsonObject().get("platformId").getAsLong());
                if (platform != null)
                    calls.add(platform);
            }
            stops.add(calls);
            List<Long> times = published.getOrDefault(route.get("id").getAsLong(), List.of());
            if (calls.size() != route.getAsJsonArray("routePlatformData").size())
                continue;
            for (int i = 1; i < calls.size() && i <= times.size(); i++) {
                long duration = times.get(i - 1);
                if (duration > 0) {
                    // The published hop already includes braking and acceleration, so add the platform dwell.
                    JsonObject platform = calls.get(i);
                    double dwell = platform.has("dwellTime") ? platform.get("dwellTime").getAsLong() / 1000.0 : STOP_SECONDS;
                    correction += duration / 1000.0 - travel(calls.get(i - 1), platform) + dwell - STOP_SECONDS;
                }
            }
        }
        return new MtrCapacity.Duty(estimatedDuty(stops, yard, 0) + correction, fleetSize(yard), Map.of());
    }

    private static double estimatedDuty(List<List<JsonObject>> runs, List<JsonObject> yard, double plannedDistance) {
        List<JsonObject> calls = runs.stream().flatMap(List::stream).toList();
        if (calls.isEmpty())
            return 0;
        double running = 0;
        for (int i = 1; i < calls.size(); i++)
            running += travel(calls.get(i - 1), calls.get(i));
        double deadhead = 0;
        for (JsonObject siding : yard)
            if (scheduled(siding))
                deadhead = Math.max(deadhead, travel(siding, calls.getFirst()) + travel(calls.getLast(), siding));
        // Existing STOP_SECONDS allowance includes dwell, braking and turns. Include both yard legs.
        return Math.max(running, plannedDistance / RUN_SPEED) + deadhead + (calls.size() + 2) * STOP_SECONDS;
    }

    private static double travel(JsonObject from, JsonObject to) {
        double[] a = mid(from), b = mid(to);
        return a == null || b == null ? 0 : Math.hypot(a[0] - b[0], a[1] - b[1]) / RUN_SPEED;
    }

    private static Map<MtrCapacity.Turn, Integer> plannedTurns(Run run, List<JsonObject> out, List<JsonObject> back) {
        Map<MtrCapacity.Turn, Integer> turns = new HashMap<>();
        for (var call : run.service().stops()) {
            if (call.hub().pockets() && call.in() != 0 && (call.turnsBack() || call.out() == 0)) {
                // Entering by in means the train runs through the platform toward the opposite end.
                var a = MtrRails.pocketStart(call.hub(), -call.in());
                var b = MtrRails.pocketEnd(call.hub(), -call.in());
                var key = new MtrCapacity.Turn(new MtrCapacity.Point(a.x(), a.y(), a.z()),
                        new MtrCapacity.Point(b.x(), b.y(), b.z()));
                turns.merge(key, call.turnsBack() ? 2 : 1, Integer::sum);
            }
        }
        if (!out.isEmpty() && !back.isEmpty() && out.getLast().get("id").equals(back.getFirst().get("id"))) {
            turns.merge(turnOn(out.getLast()), 1, Integer::sum);
        }
        return turns;
    }

    private static MtrCapacity.Turn turnOn(JsonObject platform) {
        return new MtrCapacity.Turn(turnPoint(platform.getAsJsonObject("position1")),
                turnPoint(platform.getAsJsonObject("position2")));
    }

    private static MtrCapacity.Point turnPoint(JsonObject position) {
        return new MtrCapacity.Point(position.get("x").getAsLong(), position.get("y").getAsLong(),
                position.get("z").getAsLong());
    }

    /**
     * Every train of CityWorld's depots taken off once, for revision {@link #CLEARED_AT} (7.4 round 30): after round
     * 28's 45 minutes of lag every train ran 15 to 30 minutes late, MTR sends another out for each late one, and half
     * the network stood in queues. The timetable then starts again from the yards. A clear asks MTR for no path.
     */
    private static final long CLEARED_AT = 33;

    private static void clearAllOnce(MinecraftServer server, ServerLevel level, List<JsonObject> depots) {
        long key = revisedKey(0x434C_4541_524CL, CLEARED_AT);
        if (offered == null || offered.contains(key))
            return;
        List<Long> ids = new ArrayList<>();
        for (JsonObject d : depots)
            if (d.has("id") && ourDepot(d.get("id").getAsLong()) && d.has("routeIds") && d.getAsJsonArray("routeIds").size() > 0)
                ids.add(d.get("id").getAsLong());
        offered.add(key);
        saveOffered();
        if (ids.isEmpty())
            return;
        try {
            api.send(api.clearByDepotIds, server, level, api.newDepotIds(ids.stream().mapToLong(Long::longValue).toArray()),
                    cleared -> {
                    });
            CityWorldMod.LOGGER.info("CityWorld: the trains of {} depot(s) taken off once; the timetable starts again "
                    + "from the yards", ids.size());
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to clear depots: {}", t.toString());
        }
    }

    private static boolean ourDepot(long id) {
        if (offered.contains(id))
            return true;
        for (long o : offered)
            for (int share = 1; share < 8; share++)
                if (splitDepot(o, share) == id)
                    return true;
        return false;
    }

    private static List<Offer> dedupe(List<Offer> offers) {
        Map<Long, Offer> byId = new HashMap<>();
        for (Offer o : offers)
            byId.putIfAbsent(o.id(), o);
        return new ArrayList<>(byId.values());
    }

    /** Ask MTR what this dimension has, then add what it lacks (both callbacks on the server thread). */
    private static void send(MinecraftServer server, ServerLevel level, List<Offer> offers) throws Exception {
        ResourceKey<Level> dimension = level.dimension();
        api.send(api.listData, server, level, api.newListRequest(), listed -> {
            try {
                JsonObject have = JsonParser.parseString(api.json(listed)).getAsJsonObject();
                Set<Long> ids = new HashSet<>();
                List<long[]> areas = new ArrayList<>(), depotAreas = new ArrayList<>();
                for (String kind : new String[] { "stations", "depots" })
                    if (have.has(kind))
                    for (var e : have.getAsJsonArray(kind)) {
                        JsonObject s = e.getAsJsonObject();
                        ids.add(s.get("id").getAsLong());
                        JsonObject p1 = s.getAsJsonObject("position1"), p2 = s.getAsJsonObject("position2");
                        if (p1 != null && p2 != null)
                            (kind.equals("depots") ? depotAreas : areas).add(new long[] { Math.min(p1.get("x").getAsLong(), p2.get("x").getAsLong()),
                                    Math.min(p1.get("z").getAsLong(), p2.get("z").getAsLong()),
                                    Math.max(p1.get("x").getAsLong(), p2.get("x").getAsLong()),
                                    Math.max(p1.get("z").getAsLong(), p2.get("z").getAsLong()),
                                    s.get("id").getAsLong() });
                    }
                JsonArray stations = new JsonArray(), depots = new JsonArray();
                List<Offer> sent = new ArrayList<>();
                for (Offer o : offers) {
                    // a station inside one of ours (a railway station over a metro station's zone) is sent all the
                    // same; one inside a player's own station is left to the player (7.4 round 28: nine of 34
                    // railway stations were lost under metro and street stations)
                    if (ids.contains(o.id()) || (o.depot() ? covered(depotAreas, o.midX(), o.midZ())
                            : coveredByPlayers(areas, o.midX(), o.midZ()))) {
                        offered.add(o.id()); // there already: never ours to send again
                        continue;
                    }
                    (o.depot() ? depots : stations).add(o.depot() ? depotJson(o) : stationJson(o));
                    sent.add(o);
                }
                if (stations.isEmpty() && depots.isEmpty()) {
                    inFlight.remove(dimension);
                    saveOffered();
                    return;
                }
                JsonObject request = new JsonObject();
                request.add("stations", stations);
                request.add("depots", depots);
                for (String k : new String[] { "platforms", "sidings", "routes", "lifts", "rails",
                        "signalModifications", "homes", "landmarks" })
                    request.add(k, new JsonArray());
                api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()), updated -> {
                    inFlight.remove(dimension);
                    StringBuilder names = new StringBuilder();
                    for (Offer o : sent) {
                        offered.add(o.id());
                        names.append(names.length() == 0 ? "" : ", ").append(o.name());
                    }
                    saveOffered();
                    CityWorldMod.LOGGER.info("CityWorld: {} MTR station(s)/depot(s) in {}: {}", sent.size(),
                            dimension.location(), names);
                });
            } catch (Throwable t) {
                inFlight.remove(dimension);
                broken = true;
                CityWorldMod.LOGGER.warn("CityWorld: MTR stations are off for this session: {}", t.toString());
            }
        });
    }

    /** Add a batch of rails (MTR replaces a rail between the same two nodes, so a resend is harmless). */
    private static void sendRails(MinecraftServer server, ServerLevel level, List<MtrRails.Rail> rails) throws Exception {
        ResourceKey<Level> dimension = level.dimension();
        JsonObject request = new JsonObject();
        JsonArray list = new JsonArray();
        for (MtrRails.Rail rail : rails)
            list.add(rail.json());
        request.add("rails", list);
        for (String k : new String[] { "stations", "depots", "platforms", "sidings", "routes", "lifts",
                "signalModifications", "homes", "landmarks" })
            request.add(k, new JsonArray());
        api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()), updated -> {
            inFlight.remove(dimension);
            // MTR keeps a rail's signal colours out of a rail update: they come as a modification of a rail it already
            // has (it finds the rail in an index built after the update), so in a second request once these are in
            signal(server, level, rails);
            for (MtrRails.Rail rail : rails)
                offered.add(rail.id());
            saveOffered();
            railsSince.add(dimension);
            railsSent.merge(dimension, 1, Integer::sum);
            CityWorldMod.LOGGER.info("CityWorld: {} MTR rail(s) in {}", rails.size(), dimension.location());
        });
    }

    /** Put the signalled ones of these rails, just given to MTR, in their signal blocks. */
    private static void signal(MinecraftServer server, ServerLevel level, List<MtrRails.Rail> rails) {
        JsonArray signals = new JsonArray();
        for (MtrRails.Rail rail : rails)
            if (rail.signal() != 0)
                signals.add(rail.signalJson());
        if (signals.isEmpty())
            return;
        JsonObject request = new JsonObject();
        request.add("signalModifications", signals);
        for (String k : new String[] { "stations", "depots", "platforms", "sidings", "routes", "lifts", "rails",
                "homes", "landmarks" })
            request.add(k, new JsonArray());
        try {
            api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()),
                    updated -> CityWorldMod.LOGGER.info("CityWorld: {} MTR signalled rail(s) in {}", signals.size(),
                            level.dimension().location()));
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: MTR signals failed: {}", t.toString());
        }
    }

    // --- routes ---------------------------------------------------------------------------------------

    /** Each dimension's waiting depots, a list request for each dimension not busy. */
    private static void routes(MinecraftServer server) throws Exception {
        Map<ResourceKey<Level>, List<RouteJob>> byDimension = new HashMap<>();
        for (RouteJob job : ROUTE_JOBS.values())
            if (offered.contains(job.revised()))
                ROUTE_JOBS.remove(job.depotId());
            else
                byDimension.computeIfAbsent(job.dimension(), k -> new ArrayList<>()).add(job);
        for (var dimension : railsSince)
            byDimension.computeIfAbsent(dimension, k -> new ArrayList<>());
        for (NumberJob job : NUMBER_JOBS.values())
            byDimension.computeIfAbsent(job.dimension(), k -> new ArrayList<>());
        for (MetroJob job : METRO_JOBS.values())
            if (offered.contains(job.key()))
                METRO_JOBS.remove(job.line().id());
            else
                byDimension.computeIfAbsent(job.dimension(), k -> new ArrayList<>());
        for (CableJob job : CABLE_JOBS.values())
            if (offered.contains(job.key()))
                CABLE_JOBS.remove(job.car().id());
            else
                byDimension.computeIfAbsent(job.dimension(), k -> new ArrayList<>());
        for (var entry : byDimension.entrySet()) {
            Long since = inFlight.get(entry.getKey());
            ServerLevel level = server.getLevel(entry.getKey());
            if (level == null || since != null && ticks - since < TIMEOUT_TICKS)
                continue;
            inFlight.put(entry.getKey(), (long) ticks);
            railsSince.remove(entry.getKey());
            sendRoutes(server, level, entry.getValue());
        }
    }

    /**
     * Lists what MTR has; numbers the platforms of the stations waiting for it; then for each depot whose services have
     * platforms at every stop and whose yard has sidings: each service a route each way, the yard split between its
     * services (a second service runs from a second MTR depot over its share of the sidings), a train in each siding;
     * then asks MTR to work out the depots' paths. A depot that already has routes (the player's) is left alone, and
     * each is done once.
     */
    private static void sendRoutes(MinecraftServer server, ServerLevel level, List<RouteJob> jobs) throws Exception {
        ResourceKey<Level> dimension = level.dimension();
        TransitCapacity capacity = capacity(level);
        listForCapacity(server, level, capacity, (have, live) -> {
            if (have == null) {
                inFlight.remove(dimension);
                railsSince.add(dimension);
                return;
            }
            try {
                List<JsonObject> platforms = objects(have, "platforms"), sidings = objects(have, "sidings"),
                        depots = objects(have, "depots"), mtrRoutes = objects(have, "routes");
                MtrPids.remember(dimension, platforms, mtrRoutes);
                var rw = level.getChunkSource().getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator g
                        ? g.railways() : null;
                Map<Long, PlannedDuty> pendingDuties = new HashMap<>();
                JsonArray routes = new JsonArray(), depotOut = new JsonArray(), sidingOut = new JsonArray(),
                        platformOut = new JsonArray();
                List<RouteJob> done = new ArrayList<>(), sent = new ArrayList<>();
                // platform numbers: 1 on the city side, counting across
                for (var entry : NUMBER_JOBS.entrySet()) {
                    NumberJob job = entry.getValue();
                    if (job.dimension() != dimension)
                        continue;
                    var hub = job.hub();
                    List<JsonObject> mine = inBox(platforms, new int[] { hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ() });
                    if (mine.isEmpty())
                        continue; // not in MTR yet
                    mine.sort(java.util.Comparator.comparingDouble(p -> hub.across(mid(p)[0], mid(p)[1])));
                    for (int i = 0; i < mine.size(); i++) {
                        JsonObject p = mine.get(i);
                        String name = p.has("name") ? p.get("name").getAsString() : "";
                        String number = Integer.toString(i + 1);
                        if ((name.isEmpty() || name.equals("1")) && !name.equals(number)) {
                            p.addProperty("name", number); // MTR's default; a player's own name stays
                            platformOut.add(p);
                        }
                    }
                    NUMBER_JOBS.remove(entry.getKey());
                    numbered.add(entry.getKey());
                }
                int revisions = 0;
                Set<Long> revising = new HashSet<>();
                for (RouteJob job : jobs) {
                    boolean working = false;
                    int[] jb = job.depot().box();
                    if (!playerNear(level, (jb[0] + jb[2]) / 2, (jb[1] + jb[3]) / 2))
                        { waits(job, "no player within " + PATH_REACH + " blocks"); continue; }
                    JsonObject depot = byId(depots, job.depotId());
                    if (depot == null)
                        { waits(job, "its depot is not in MTR yet"); continue; }
                    if (depot.has("routeIds") && depot.getAsJsonArray("routeIds").size() > 0) {
                        // CityWorld's own from an earlier revision: sent again (a few a time); else the player's own
                        boolean ours = offered.contains(job.key());
                        if (ours) {
                            long mine = routeId(job.depotId(), 1);
                            ours = false;
                            for (var r : depot.getAsJsonArray("routeIds"))
                                ours |= r.getAsLong() == mine;
                        }
                        if (!ours) {
                            done.add(job); // routes of the player's own: kept
                            continue;
                        }
                        // ours, whose paths MTR found: kept unless this revision's platforms differ (checked below)
                        working = !REVISE_WORKING && pathsFound(depots, job);
                        if (!working) {
                            if (revisions >= MAX_REVISIONS)
                                { waits(job, "other depots are being revised first"); continue; }
                            revisions++;
                            revising.add(job.depotId());
                        }
                    }
                    if (!offered.containsAll(job.rails()))
                        { waits(job, "some of its track is not offered to MTR yet"); continue; }
                    List<JsonObject> yard = inBox(sidings, job.depot().box());
                    if (yard.size() < job.runs().size())
                        { waits(job, "its yard's sidings are not in MTR yet"); continue; }
                    // every stop's platform, both ways
                    List<List<JsonObject>> outStops = new ArrayList<>(), backStops = new ArrayList<>();
                    boolean ready = true;
                    for (Run run : job.runs()) {
                        List<JsonObject> out = new ArrayList<>(), back = new ArrayList<>();
                        for (MtrServices.Call call : run.service().stops()) {
                            JsonObject[] pair = stopPlatforms(rw, platforms, call, run.service().id(), job.depot());
                            if (pair == null) {
                                ready = false;
                                break;
                            }
                            out.add(pair[0]);
                            if (pair.length == 4) {
                                // turning back at a bypass station's pocket: in at one platform, out from another
                                out.add(pair[2]);
                                back.add(0, pair[3]);
                            }
                            back.add(0, pair[1]);
                        }
                        outStops.add(out);
                        backStops.add(back);
                    }
                    if (!ready)
                        { waits(job, "a station it calls at has no platforms in MTR yet"); continue; }
                    var d = job.depot();
                    // sidings ordered along the world axis across the yard; share r takes the r-th even slice
                    int n = job.runs().size();
                    int[] box = d.box();
                    boolean acrossX = Math.abs(d.nx()) > 0.5;
                    yard.sort(java.util.Comparator.comparingDouble(o -> acrossX ? mid(o)[0] : mid(o)[1]));
                    int[] from = new int[n + 1];
                    for (int r = 0; r <= n; r++)
                        from[r] = Math.round(r * yard.size() / (float) n);
                    // shares of this depot MTR has with routes that it no longer has a service for (one dropped: 7.4
                    // round 34's Intercities that turned back partway)
                    List<JsonObject> spares = new ArrayList<>();
                    for (int r = n; r < 8; r++) {
                        JsonObject spare = byId(depots, splitDepot(job.depotId(), r));
                        if (spare != null && spare.has("routeIds") && !spare.getAsJsonArray("routeIds").isEmpty())
                            spares.add(spare);
                    }
                    // every hop checked on MTR's own rails first (7.4 round 29), a platform MTR can't reach swapped for
                    // one it can; a service with no path at all is left out rather than have MTR search for one
                    boolean[] noPath = new boolean[n];
                    Map<?, ?> graph = MtrPaths.graph(level);
                    boolean later = false;
                    if (graph != null)
                        for (int r = 0; r < n; r++) {
                            List<JsonObject> share = yard.subList(from[r], from[r + 1]);
                            if (share.isEmpty())
                                continue;
                            Boolean ok = repair(graph, platforms, job.runs().get(r), outStops.get(r), backStops.get(r),
                                    share.get(0));
                            if (Boolean.FALSE.equals(ok)) {
                                // track may still be on its way to MTR: only a hop missing a minute on is given up
                                if (!RAILS.isEmpty() || !failingAwhile(splitDepot(job.depotId(), r)))
                                    later = true;
                                noPath[r] = true;
                            } else {
                                FAILING_SINCE.remove(splitDepot(job.depotId(), r));
                                if (ok == null)
                                    // the check gave up on a big network; MTR's own search may then run for hours
                                    // (round 31: 21 depots of a build kept the server at 4 ticks a second)
                                    CityWorldMod.LOGGER.info("CityWorld: {} Depot's service {}: too big to check its hops "
                                            + "on MTR's rails; sent unchecked", job.city(), r + 1);
                            }
                        }
                    if (later)
                        { waits(job, RAILS.isEmpty() ? "a hop has no path on MTR's rails (left out after a minute)" : "track is still being sent to MTR"); continue; }
                    if (working) {
                        // a working depot is sent again (and its paths worked out again) only where a stop's platform
                        // changed: round 31 shares a busy station's platforms out by load
                        boolean same = true;
                        for (int r = 0; same && r < n; r++) {
                            long id = splitDepot(job.depotId(), r);
                            same = !noPath[r] && samePlatforms(byId(mtrRoutes, routeId(id, 1)), outStops.get(r))
                                    && samePlatforms(byId(mtrRoutes, routeId(id, 2)), backStops.get(r));
                        }
                        if (same && spares.isEmpty()) {
                            done.add(job);
                            continue;
                        }
                        if (revisions >= MAX_REVISIONS)
                            { waits(job, "other depots are being revised first"); continue; }
                        revisions++;
                        revising.add(job.depotId());
                        CityWorldMod.LOGGER.info("CityWorld: {} Depot's platforms changed; its routes are sent again", job.city());
                    }
                    for (int r = 0; r < n; r++) {
                        Run run = job.runs().get(r);
                        List<JsonObject> share = yard.subList(from[r], from[r + 1]);
                        long depotId = splitDepot(job.depotId(), r);
                        JsonObject dep = r == 0 ? depot : depot.deepCopy();
                        if (r > 0) {
                            dep.addProperty("id", depotId);
                            dep.addProperty("name", job.city() + " Depot " + (r + 1));
                            dep.addProperty("color", run.service().kind() == MtrServices.Kind.LOCAL ? COLOURS[r % COLOURS.length] : INTERCITY_COLOUR);
                        }
                        if (n > 1 || !spares.isEmpty()) {
                            // this share's slice of the yard (the whole yard for one share that had others): cut halfway between neighbouring shares' sidings
                            int lo = acrossX ? box[0] : box[1], hi = acrossX ? box[2] : box[3];
                            if (r > 0)
                                lo = (int) Math.floor((axis(yard.get(from[r] - 1), acrossX) + axis(yard.get(from[r]), acrossX)) / 2) + 1;
                            if (r < n - 1)
                                hi = (int) Math.floor((axis(yard.get(from[r + 1] - 1), acrossX) + axis(yard.get(from[r + 1]), acrossX)) / 2);
                            int x0 = acrossX ? lo : box[0], x1 = acrossX ? hi : box[2];
                            int z0 = acrossX ? box[1] : lo, z1 = acrossX ? box[3] : hi;
                            dep.add("position1", position(x0, Long.MIN_VALUE, z0));
                            dep.add("position2", position(x1, Long.MAX_VALUE, z1));
                        }
                        if (noPath[r]) {
                            dep.add("routeIds", new JsonArray());
                            depotOut.add(dep);
                            NO_PATH.add(depotId);
                            // its routes from before kept off the map and boards (a line no train runs on misleads)
                            String kind = run.service().kind() == MtrServices.Kind.LOCAL ? "Local"
                                    : run.service().kind() == MtrServices.Kind.EXPRESS ? "ICE" : "Intercity";
                            for (int w = 1; w <= 2; w++) {
                                JsonObject gone = routeJson(routeId(depotId, w), kind + ": " + (w == 1
                                        ? run.first() + " - " + run.last() : run.last() + " - " + run.first()),
                                        0x808080, "NORMAL", w == 1 ? outStops.get(r) : backStops.get(r));
                                gone.addProperty("hidden", true);
                                routes.add(gone);
                            }
                            CityWorldMod.LOGGER.warn("CityWorld: no path on MTR's rails for {}; left out (hidden)", run.label());
                            continue;
                        }
                        NO_PATH.remove(depotId);
                        boolean local = run.service().kind() == MtrServices.Kind.LOCAL;
                        boolean express = run.service().kind() == MtrServices.Kind.EXPRESS;
                        // from 7.4 round 28 an Intercity in a colour of its own too (MTR draws it hollow, by its
                        // type); the ICE all in one
                        int colour = local ? COLOURS[(int) Math.floorMod(run.service().id(), (long) COLOURS.length)]
                                : express ? EXPRESS_COLOUR
                                : COLOURS[(int) Math.floorMod(run.service().id() >>> 11, (long) COLOURS.length)];
                        long there = routeId(depotId, 1), back = routeId(depotId, 2);
                        String type = local ? "NORMAL" : "HIGH_SPEED";
                        String kind = local ? "Local" : express ? "ICE" : "Intercity";
                        // a number for boards and maps: L or IC and two digits from the service (the same both ways)
                        String number = MtrServices.routeNumber(run.service());
                        JsonObject thereRoute = routeJson(there, kind + ": " + run.first() + " - " + run.last(), colour, type, outStops.get(r));
                        JsonObject backRoute = routeJson(back, kind + ": " + run.last() + " - " + run.first(), colour, type, backStops.get(r));
                        thereRoute.addProperty("routeNumber", number);
                        backRoute.addProperty("routeNumber", number);
                        routes.add(thereRoute);
                        routes.add(backRoute);
                        JsonArray ids = new JsonArray();
                        ids.add(there);
                        ids.add(back);
                        dep.add("routeIds", ids);
                        // a Local every headway, an Intercity or ICE half as often (in MTR's steps, 200 s over a
                        // whole number: half the Local's, rounded up, so a Local every 67 s gives an Intercity every
                        // 100 s rather than 200)
                        int headway = headwayOf(job) <= 0 ? 0 : local ? headwayOf(job)
                                : Math.round(200f / Math.max(1, (frequencyFor(headwayOf(job)) + 1) / 2));
                        JsonArray frequencies = new JsonArray();
                        for (int h = 0; h < 24; h++)
                            frequencies.add(frequencyFor(headway));
                        dep.add("frequencies", frequencies);
                        dep.addProperty("useRealTime", false);
                        depotOut.add(dep);
                        // the train: as long as the shortest platform it calls at holds
                        int platform = Integer.MAX_VALUE;
                        for (MtrServices.Call call : run.service().stops())
                            platform = Math.min(platform, call.hub().length());
                        for (JsonObject siding : share) {
                            double length = siding.has("railLength") ? siding.get("railLength").getAsDouble() : platform;
                            siding.add("vehicleCars", train(local ? job.trains().local() : intercity(job.trains()),
                                    Math.min(platform, length), 4));
                            int most = local ? LOCAL_TRAINS : INTERCITY_TRAINS;
                            siding.addProperty("maxVehicles", perSiding(headway, job.capTrains()
                                    ? trainsFor(run.length(), run.service().stops().size(), headway, most) : most,
                                    share.size()));
                            sidingOut.add(siding);
                        }
                        if (capacity.enabled()) {
                            List<JsonObject> thereStops = outStops.get(r), returnStops = backStops.get(r);
                            var turns = capacity.pocketTurnsPerMinute() > 0
                                    ? plannedTurns(run, thereStops, returnStops) : Map.<MtrCapacity.Turn, Integer>of();
                            pendingDuties.put(depotId, new PlannedDuty(new MtrCapacity.Duty(
                                    estimatedDuty(List.of(thereStops, returnStops), share, 2 * run.length()),
                                    fleetSize(share), turns), share, thereStops, returnStops));
                        }
                    }
                    for (JsonObject spare : spares) {
                        // no routes, its old ones hidden, its area a block beside the yard so its sidings go to the
                        // shares that run (its trains are taken off with the depot's, as it is being revised)
                        long spareId = spare.get("id").getAsLong();
                        spare.add("routeIds", new JsonArray());
                        spare.add("position1", position(box[0] - 8, Long.MIN_VALUE, box[1] - 8));
                        spare.add("position2", position(box[0] - 8, Long.MAX_VALUE, box[1] - 8));
                        depotOut.add(spare);
                        for (int w = 1; w <= 2; w++) {
                            JsonObject gone = routeJson(routeId(spareId, w), "(no longer run)", 0x808080, "NORMAL", List.of());
                            gone.addProperty("hidden", true);
                            routes.add(gone);
                        }
                        CityWorldMod.LOGGER.info("CityWorld: \"{}\" no longer runs a service; its routes are hidden",
                                spare.has("name") ? spare.get("name").getAsString() : spareId);
                    }
                    sent.add(job);
                }
                for (RouteJob job : done) {
                    offered.add(job.key());
                    offered.add(job.revised());
                }
                // the metro: a loop from one depot, or each track a shuttle from its own
                List<MetroJob> metroSent = new ArrayList<>();
                for (MetroJob job : METRO_JOBS.values()) {
                    if (job.dimension() != dimension)
                        continue;
                    int[] mb = me.daddychurchill.CityWorld.Support.Metro.depotBox(job.line(), true);
                    if (!playerNear(level, (mb[0] + mb[2]) / 2, (mb[1] + mb[3]) / 2))
                        continue; // its paths are worked out once a player comes near
                    var line = job.line();
                    int nd = job.depotIds().length, n = line.stations().size();
                    boolean ready = true, theirs = false;
                    JsonObject[] deps = new JsonObject[nd];
                    List<List<JsonObject>> yards = new ArrayList<>();
                    for (int t = 0; t < nd && ready; t++) {
                        deps[t] = byId(depots, job.depotIds()[t]);
                        if (deps[t] == null) {
                            ready = false;
                            break;
                        }
                        theirs |= deps[t].has("routeIds") && deps[t].getAsJsonArray("routeIds").size() > 0;
                        List<JsonObject> yard = inBox(sidings, me.daddychurchill.CityWorld.Support.Metro.depotBox(line, t == 0));
                        if (yard.isEmpty())
                            ready = false;
                        yards.add(yard);
                    }
                    // each track's platforms, from the positive terminal to the negative one
                    List<List<JsonObject>> stopsDown = new ArrayList<>();
                    for (int c : new int[] { me.daddychurchill.CityWorld.Support.Metro.LOW_TRACK, me.daddychurchill.CityWorld.Support.Metro.HIGH_TRACK }) {
                        List<JsonObject> down = new ArrayList<>();
                        for (int i = n - 1; i >= 0 && ready; i--) {
                            JsonObject p = platformAt(platforms, line.platformMiddle(line.stations().get(i), c));
                            if (p == null)
                                ready = false;
                            down.add(p);
                        }
                        stopsDown.add(down);
                    }
                    if (theirs) {
                        offered.add(job.key()); // a player's own routes: left alone
                        METRO_JOBS.remove(line.id());
                        continue;
                    }
                    if (!ready)
                        continue; // not all in MTR yet: next time
                    String first = job.names().get(n - 1), last = job.names().get(0);
                    int metroHeadway = (headwayOverride > 0 ? headwayOverride : job.headway()) <= 0 ? 0 : (headwayOverride > 0 ? headwayOverride : job.headway()); // as often as a Local (round 28: 50 s, as before)
                    for (int t = 0; t < nd; t++) {
                        JsonObject dep = deps[t];
                        long depotId = job.depotIds()[t];
                        List<JsonObject> there, back;
                        String track;
                        if (nd == 1) {
                            // the loop: down the low track to the negative terminal's high platform, back up the high
                            // track to the positive terminal's low platform (by the depot)
                            List<JsonObject> low = stopsDown.get(0), high = stopsDown.get(1);
                            there = new ArrayList<>(low.subList(0, n - 1));
                            there.add(high.get(n - 1));
                            List<JsonObject> up = new ArrayList<>(high);
                            java.util.Collections.reverse(up);
                            back = new ArrayList<>(up.subList(0, n - 1));
                            back.add(low.get(0));
                            track = "";
                        } else {
                            there = stopsDown.get(t);
                            back = new ArrayList<>(there);
                            java.util.Collections.reverse(back);
                            track = t == 0 ? " (A)" : " (B)";
                        }
                        long thereId = routeId(depotId, 1), backId = routeId(depotId, 2);
                        routes.add(routeJson(thereId, line.name() + track + ": " + first + " - " + last, line.colour(), "NORMAL", there));
                        routes.add(routeJson(backId, line.name() + track + ": " + last + " - " + first, line.colour(), "NORMAL", back));
                        JsonArray ids = new JsonArray();
                        ids.add(thereId);
                        ids.add(backId);
                        dep.add("routeIds", ids);
                        int frequency = nd == 1 ? frequencyFor(metroHeadway) : ROUTE_FREQUENCY;
                        JsonArray frequencies = new JsonArray();
                        for (int h = 0; h < 24; h++)
                            frequencies.add(frequency);
                        dep.add("frequencies", frequencies);
                        dep.addProperty("useRealTime", false);
                        dep.addProperty("color", line.colour());
                        depotOut.add(dep);
                        for (JsonObject siding : yards.get(t)) {
                            double length = siding.has("railLength") ? siding.get("railLength").getAsDouble() : 62;
                            siding.add("vehicleCars", train(job.trains().metro(), Math.min(62, length), 2));
                            siding.addProperty("maxVehicles", nd == 1
                                    ? Math.min(job.line().maxTrains(), perSiding(metroHeadway, METRO_TRAINS, yards.get(t).size()))
                                    : 1);
                            sidingOut.add(siding);
                        }
                        if (capacity.enabled())
                            pendingDuties.put(depotId, new PlannedDuty(new MtrCapacity.Duty(
                                    estimatedDuty(List.of(there, back), yards.get(t), 0),
                                    fleetSize(yards.get(t)), nd == 2 && capacity.pocketTurnsPerMinute() > 0
                                            ? Map.of(turnOn(there.getLast()), 1) : Map.of()), yards.get(t), there, back));
                    }
                    // platform numbers on the island: 1 the low track, 2 the high (a player's own name stays)
                    for (int t = 0; t < 2; t++) {
                        String number = t == 0 ? "1" : "2";
                        for (JsonObject p : stopsDown.get(t)) {
                            String name = p.has("name") ? p.get("name").getAsString() : "";
                            if ((name.isEmpty() || name.equals("1")) && !name.equals(number)) {
                                p.addProperty("name", number);
                                platformOut.add(p);
                            }
                        }
                    }
                    metroSent.add(job);
                }
                // the cable cars: one route up and round, cabins from the base's siding
                List<CableJob> cableSent = new ArrayList<>();
                for (CableJob job : CABLE_JOBS.values()) {
                    if (job.dimension() != dimension)
                        continue;
                    JsonObject dep = byId(depots, job.depotId());
                    List<JsonObject> yard = inBox(sidings, cableDepot(job.car()));
                    JsonObject up = null, down = null;
                    for (MtrRails.Rail r : MtrRails.cableRails(job.car()))
                        if (r.platform()) {
                            JsonObject p = platformAt(platforms, new double[] { (r.a().x() + r.b().x()) / 2.0 + 0.5,
                                    (r.a().z() + r.b().z()) / 2.0 + 0.5 });
                            if (up == null)
                                up = p;
                            else
                                down = p;
                        }
                    if (dep == null || yard.isEmpty() || up == null || down == null)
                        continue; // not all in MTR yet
                    if (dep.has("routeIds") && dep.getAsJsonArray("routeIds").size() > 0) {
                        offered.add(job.key()); // a player's own: left alone
                        CABLE_JOBS.remove(job.car().id());
                        continue;
                    }
                    long routeId = routeId(job.depotId(), 1);
                    // up and back down again: a cabin carries riders both ways round the loop
                    routes.add(routeJson(routeId, "Cable Car: " + job.city() + " - " + job.summit(), CABLE_COLOUR, "NORMAL",
                            List.of(up, down, up), "CABLE_CAR"));
                    JsonArray ids = new JsonArray();
                    ids.add(routeId);
                    dep.add("routeIds", ids);
                    JsonArray frequencies = new JsonArray();
                    for (int h = 0; h < 24; h++)
                        frequencies.add(CABLE_FREQUENCY);
                    dep.add("frequencies", frequencies);
                    dep.addProperty("useRealTime", false);
                    dep.addProperty("color", CABLE_COLOUR);
                    depotOut.add(dep);
                    for (JsonObject siding : yard) {
                        JsonArray cars = new JsonArray();
                        JsonObject cabin = new JsonObject();
                        cabin.addProperty("vehicleId", CABLE_CABIN);
                        cabin.addProperty("length", 2.0);
                        cabin.addProperty("width", 2.0);
                        cabin.addProperty("bogie1Position", 0.0);
                        cabin.addProperty("bogie2Position", 0.0);
                        cabin.addProperty("couplingPadding1", 0.0);
                        cabin.addProperty("couplingPadding2", 0.0);
                        cars.add(cabin);
                        siding.add("vehicleCars", cars);
                        siding.addProperty("maxVehicles", CABLE_CABINS);
                        sidingOut.add(siding);
                    }
                    for (JsonObject p : new JsonObject[] { up, down })
                        if (!p.has("name") || p.get("name").getAsString().isEmpty()) {
                            p.addProperty("name", "1");
                            platformOut.add(p);
                        }
                    cableSent.add(job);
                }
                // CityWorld's own depots whose paths were not found: asked again once more track is in (see RETRIES)
                List<Long> retry = new ArrayList<>();
                boolean hasNewDuties = false;
                int railsNow = railsSent.getOrDefault(dimension, 0);
                Map<?, ?> retryGraph = null;
                List<JsonObject> allRoutes = objects(have, "routes");
                for (JsonObject depot : depots) {
                    long id = depot.get("id").getAsLong();
                    if (depot.has("name"))
                        DEPOT_NAMES.put(id, depot.get("name").getAsString() + " ("
                                + (depot.has("lastGeneratedStatus") ? depot.get("lastGeneratedStatus").getAsString() : "?") + ")");
                    JsonArray routeIds = depot.has("routeIds") ? depot.getAsJsonArray("routeIds") : null;
                    String status = depot.has("lastGeneratedStatus") ? depot.get("lastGeneratedStatus").getAsString() : "";
                    if (pendingDuties.containsKey(id))
                        continue;
                    PlannedDuty estimate = plannedDuties.get(id);
                    if (estimate != null) {
                        MtrCapacity.Generation generation = live.generations().get(id);
                        if (estimate.answered(generation)) {
                            status = generation.status();
                            hasNewDuties = true;
                            if (status.equals("SUCCESSFUL")) {
                                plannedDuties.remove(id);
                            }
                        } else {
                            railsSince.add(dimension);
                            if (!estimate.generationQueued && estimate.previousGeneration == null)
                                retry.add(id);
                            continue;
                        }
                    }
                    // NONE: never worked out. Asked this session, MTR is still at it; otherwise its search was lost
                    // (the game stopped mid-search: BypassCity, 7.4 round 32c) and it is asked once more now
                    boolean neverRun = status.equals("NONE") && !askedAt.containsKey(id);
                    // a depot never answered was never found wanting: round 32d gave some up unasked (Silverham)
                    if (neverRun && offered.remove(gaveUpKey(id)))
                        CityWorldMod.LOGGER.info("CityWorld: depot \"{}\" was given up on before its path was ever "
                                + "worked out; asked again", depot.has("name") ? depot.get("name").getAsString() : id);
                    if (routeIds == null || routeIds.size() == 0 || routeIds.get(0).getAsLong() != routeId(id, 1)
                            || status.equals("SUCCESSFUL") || status.equals("NONE") && !neverRun
                            || offered.contains(gaveUpKey(id)))
                        continue;
                    if (!RAILS.isEmpty()) {
                        railsSince.add(dimension); // track still waiting to go: look again once it is in
                        continue;
                    }
                    // asked this session and not yet again: once more whatever (MTR may have been asked before it
                    // had the routes); otherwise only with new track, or the same search fails the same way
                    boolean second = askedAt.containsKey(id) && !RETRIES.containsKey(id);
                    if (!neverRun && !second && askedAt.getOrDefault(id, 0) == railsNow)
                        continue;
                    JsonObject q1 = depot.getAsJsonObject("position1"), q2 = depot.getAsJsonObject("position2");
                    if (q1 == null || q2 == null || !playerNear(level,
                            (int) ((q1.get("x").getAsLong() + q2.get("x").getAsLong()) / 2),
                            (int) ((q1.get("z").getAsLong() + q2.get("z").getAsLong()) / 2)))
                        continue; // asked again once a player comes near
                    // counted only when it is really asked, and only once MTR has answered: a depot no player is
                    // near isn't asked, and one never worked out has failed nothing (7.4 round 32d gave up on such
                    // depots without asking them once)
                    if (!neverRun && RETRIES.merge(id, 1, Integer::sum) > MAX_RETRIES) {
                        offered.add(gaveUpKey(id));
                        hasNewDuties |= plannedDuties.remove(id) != null;
                        CityWorldMod.LOGGER.warn("CityWorld: MTR finds no path for depot \"{}\" ({}); not asked again "
                                + "(MTR's \"Refresh path\" on the depot still works)",
                                depot.has("name") ? depot.get("name").getAsString() : id, status);
                        continue;
                    }
                    if (retryGraph == null)
                        retryGraph = MtrPaths.graph(level);
                    if (retryGraph != null && Boolean.FALSE.equals(possible(retryGraph, depot, allRoutes, platforms, sidings))
                            && failingAwhile(id)) {
                        // its routes ask for a hop MTR's rails don't have: asking would only search the world again
                        offered.add(gaveUpKey(id));
                        hasNewDuties |= plannedDuties.remove(id) != null;
                        CityWorldMod.LOGGER.warn("CityWorld: depot \"{}\" has a stop its track doesn't reach; its path "
                                + "is not asked for again", depot.has("name") ? depot.get("name").getAsString() : id);
                        continue;
                    }
                    askedAt.put(id, railsNow);
                    retry.add(id);
                }
                if (sent.isEmpty() && platformOut.isEmpty() && metroSent.isEmpty() && cableSent.isEmpty()) {
                    inFlight.remove(dimension);
                    saveOffered();
                    if (!retry.isEmpty())
                        generate(server, level, retry);
                    if (hasNewDuties || railsSince.contains(dimension) && needsDuty(capacity))
                        syncFrequencies(server, level, have, live);
                    return;
                }
                JsonObject request = new JsonObject();
                if (capacity.enabled()) {
                    int headway = policyHeadway((CityWorldChunkGenerator) level.getChunkSource().getGenerator(),
                            headwayOverride);
                    int local = frequencyFor(headway);
                    Map<Long, Integer> limits = rightSize(level, capacity, have, depotOut, routes, pendingDuties,
                            live, local, headway > 0 ? intercityFrequency(local) : local);
                    for (JsonObject depot : depots) {
                        long id = depot.get("id").getAsLong();
                        if (!pendingDuties.containsKey(id) && limits.containsKey(id) && !hasFrequency(depot, limits.get(id))) {
                            JsonObject update = depot.deepCopy();
                            writeFrequency(update, limits.get(id));
                            depotOut.add(update);
                        }
                    }
                }
                request.add("routes", routes);
                request.add("depots", depotOut);
                request.add("sidings", sidingOut);
                request.add("platforms", platformOut);
                for (String k : new String[] { "stations", "lifts", "rails", "signalModifications", "homes", "landmarks" })
                    request.add(k, new JsonArray());
                int numbered = platformOut.size();
                api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()), updated -> {
                    inFlight.remove(dimension);
                    MtrTimetables.resent(depotOut);
                    if (needsDuty(capacity)) {
                        for (var entry : pendingDuties.entrySet()) {
                            offered.remove(gaveUpKey(entry.getKey()));
                            RETRIES.remove(entry.getKey());
                        }
                        for (var update : depotOut) {
                            JsonObject depot = update.getAsJsonObject();
                            if (depot.getAsJsonArray("routeIds").isEmpty())
                                plannedDuties.remove(depot.get("id").getAsLong());
                        }
                        plannedDuties.putAll(pendingDuties);
                    }
                    railsSince.add(dimension); // a path worked out before MTR has the routes fails: look again
                    StringBuilder names = new StringBuilder();
                    for (RouteJob job : sent) {
                        offered.add(job.key());
                        offered.add(job.revised());
                        for (int r = 0; r < job.runs().size(); r++)
                            if (!NO_PATH.contains(splitDepot(job.depotId(), r)))
                                retry.add(splitDepot(job.depotId(), r));
                        for (Run run : job.runs())
                            names.append(names.length() == 0 ? "" : ", ").append(run.label());
                    }
                    for (MetroJob job : metroSent) {
                        offered.add(job.key());
                        METRO_JOBS.remove(job.line().id());
                        for (long id : job.depotIds())
                            retry.add(id);
                        names.append(names.length() == 0 ? "" : ", ").append(job.city()).append(' ').append(job.line().name());
                    }
                    for (CableJob job : cableSent) {
                        offered.add(job.key());
                        CABLE_JOBS.remove(job.car().id());
                        retry.add(job.depotId());
                        names.append(names.length() == 0 ? "" : ", ").append(job.base());
                    }
                    for (long id : retry)
                        askedAt.put(id, railsSent.getOrDefault(dimension, 0));
                    saveOffered();
                    if (numbered > 0)
                        CityWorldMod.LOGGER.info("CityWorld: {} MTR platform(s) numbered in {}", numbered, dimension.location());
                    if (!sent.isEmpty() || !metroSent.isEmpty() || !cableSent.isEmpty())
                        quickLists = 0;
                    if (!sent.isEmpty() || !metroSent.isEmpty() || !cableSent.isEmpty())
                        CityWorldMod.LOGGER.info("CityWorld: MTR services from {} depot(s) in {}: {}", sent.size(),
                                dimension.location(), names);
                    // a depot sent again: its trains taken off first, so the new timetable starts them from the yard
                    List<Long> clear = new ArrayList<>();
                    for (RouteJob job : sent)
                        if (revising.contains(job.depotId()))
                            for (int r = 0; r < 8; r++)
                                clear.add(splitDepot(job.depotId(), r));
                    if (!clear.isEmpty())
                        try {
                            CityWorldMod.LOGGER.info("CityWorld: {} depot(s) given this version's routes; their trains "
                                    + "start again from the yard", revising.size());
                            api.send(api.clearByDepotIds, server, level,
                                    api.newDepotIds(clear.stream().mapToLong(Long::longValue).toArray()), cleared -> {
                                    });
                        } catch (Throwable t) {
                            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to clear depots: {}", t.toString());
                        }
                    if (!retry.isEmpty())
                        generate(server, level, retry);
                });
            } catch (Throwable t) {
                inFlight.remove(dimension);
                CityWorldMod.LOGGER.warn("CityWorld: MTR routes failed: {}", t.toString());
            }
        });
    }

    /**
     * A stop's platform going out (the service's own direction) and coming back: through a station, the platform on the
     * side the train leaves by (right-hand running: across x end x side > 0 leaving by that end); where it starts, ends
     * or turns back, the platform it arrives at, both ways (it leaves again from where it came in). Null while the
     * station has no platforms in MTR. A train that starts, ends or turns back here uses the innermost platform on its
     * side (only those reach the other track: MtrRails' throat); one passing through takes any platform on its side,
     * chosen from the service's id, so the services at a big station spread over its platforms.
     */
    private static JsonObject[] stopPlatforms(me.daddychurchill.CityWorld.worldgen.Railways rw,
            List<JsonObject> platforms, MtrServices.Call call, long service,
            me.daddychurchill.CityWorld.worldgen.Railways.Depot depot) {
        var hub = call.hub();
        int s = hub.side();
        if (hub.pockets())
            return pocketPlatforms(rw, platforms, call, service);
        double outSide, backSide;
        boolean through = false;
        if (call.in() == 0) {
            outSide = backSide = -call.out() * s; // the first stop: where the train coming back arrives
            if (depotBehind(hub, call.out(), depot))
                outSide = call.out() * s; // out of a yard behind the station: in on the side it leaves by
        } else if (call.out() == 0 || call.turnsBack())
            outSide = backSide = -call.in() * s;
        else {
            outSide = call.out() * s;
            backSide = call.in() * s;
            through = true;
        }
        // passing through: a platform on its side shared out by load (MtrShares, 7.4 round 31); starting, ending or
        // turning back: the innermost, the only one with a rail onto the other track (MtrRails' throat: the owner's
        // side split, 7.4 round 27)
        JsonObject out, back;
        if (through) {
            int os = outSide > 0 ? 1 : -1, bs = backSide > 0 ? 1 : -1;
            out = pickPlatform(platforms, hub, outSide, n -> MtrShares.slot(rw, hub, service, os, n));
            back = pickPlatform(platforms, hub, backSide, n -> MtrShares.slot(rw, hub, service, bs, n));
        } else {
            out = pickPlatform(platforms, hub, outSide, null);
            back = pickPlatform(platforms, hub, backSide, null);
        }
        return out == null || back == null ? null : new JsonObject[] { out, back };
    }

    /**
     * A stop's platforms at a bypass station with turn-back pockets (7.4 round 32): every platform is reached from
     * either end, so each train stops on the side of the way it is running, shared out by load (MtrShares) whether it
     * passes through, starts, ends or turns back. A train that ends or turns back here arrives on one side, reverses
     * in the pocket past the platforms and leaves from the other side: where it turns back on its way, two platforms
     * each way ({arriving out, arriving back, leaving out, leaving back}).
     */
    private static JsonObject[] pocketPlatforms(me.daddychurchill.CityWorld.worldgen.Railways rw,
            List<JsonObject> platforms, MtrServices.Call call, long service) {
        var hub = call.hub();
        int s = hub.side();
        java.util.function.IntFunction<JsonObject> on = side -> pickPlatform(platforms, hub, side,
                n -> MtrShares.slot(rw, hub, service, side, n));
        if (call.turnsBack()) {
            // both ways in by end in (on its arriving side) and out by the same end (on the other side)
            int arrive = -call.in() * s > 0 ? 1 : -1;
            JsonObject in = on.apply(arrive), out = on.apply(-arrive);
            return in == null || out == null ? null : new JsonObject[] { in, in, out, out };
        }
        // out: leaving by end out (on side out * s); in: arriving by end in (on side -in * s); a train coming back runs
        // the other way
        int outSide = call.out() != 0 ? (call.out() * s > 0 ? 1 : -1) : (-call.in() * s > 0 ? 1 : -1);
        int backSide = call.in() != 0 ? (call.in() * s > 0 ? 1 : -1) : (-call.out() * s > 0 ? 1 : -1);
        JsonObject out = on.apply(outSide), back = on.apply(backSide);
        return out == null || back == null ? null : new JsonObject[] { out, back };
    }

    /**
     * Whether a train from this depot comes into the station heading the way a service starting here leaves it (end
     * {@code out}): the depot is on a line from this station, and that line leaves by the other end. Its first platform is then on the
     * side it leaves by, as through a station: the side where trains coming back arrive (see {@link #stopPlatforms})
     * is only reached from the end it leaves by, so MTR finds no path from the yard to it.
     */
    static boolean depotBehind(me.daddychurchill.CityWorld.worldgen.Railways.Hub hub, int out,
            me.daddychurchill.CityWorld.worldgen.Railways.Depot depot) {
        if (depot == null || out == 0)
            return false;
        long here = me.daddychurchill.CityWorld.worldgen.Railways.key(hub.site());
        var link = depot.line().link();
        long a = me.daddychurchill.CityWorld.worldgen.Railways.key(link.a()),
                b = me.daddychurchill.CityWorld.worldgen.Railways.key(link.b());
        if (here != a && here != b) {
            // the depot's line is elsewhere: the train comes in from the neighbour that line ends at (one line beyond
            // the first stop, or back along the service's own way, which is end {@code out})
            var viaA = hub.attach().get(a);
            var via = viaA != null ? viaA : hub.attach().get(b);
            return via != null && via.end() == -out;
        }
        var at = hub.attach().get(here == a ? b : a);
        return at != null && at.end() == -out;
    }

    private static double axis(JsonObject o, boolean x) {
        return mid(o)[x ? 0 : 1];
    }

    /**
     * How near a player a depot must be before MTR is asked for its paths (7.4 round 31). Every train in the world
     * stands while MTR works out a depot's paths (minutes for a long line), and Distant Horizons generates cities
     * thousands of blocks out, each with its depots: asked for at once, they froze the network every few minutes. A
     * depot further out waits until a player travels towards it.
     */
    static final int PATH_REACH = 2048;

    private static boolean playerNear(ServerLevel level, int x, int z) {
        Build b = build;
        if (b != null && b.dimension() == level.dimension() && Math.abs(b.x() - x) <= b.radius()
                && Math.abs(b.z() - z) <= b.radius())
            return true;
        for (var player : level.players())
            if (Math.abs(player.getBlockX() - x) <= PATH_REACH && Math.abs(player.getBlockZ() - z) <= PATH_REACH)
                return true;
        return false;
    }

    // --- the headway, set live and swept (7.4 round 31) ---------------------------------------------------------

    /**
     * A headway (seconds) in place of the world's own {@code railways.headway}, 0 for the world's: set by
     * {@code /cityworld trains headway} or by a sweep, kept in the world's {@code data/cityworld_mtr_headway.txt}.
     * {@link #syncFrequencies} puts every depot of CityWorld's on it at the next listing.
     */
    private static volatile int headwayOverride;

    private static Path headwayFile(MinecraftServer server) {
        return server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("data")
                .resolve("cityworld_mtr_headway.txt");
    }

    private static void loadHeadway(MinecraftServer server) {
        try {
            Path f = headwayFile(server);
            headwayOverride = Files.exists(f) ? Integer.parseInt(Files.readString(f, StandardCharsets.UTF_8).trim()) : 0;
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not read the headway: {}", e.toString());
        }
    }

    private static int headwayOf(RouteJob job) {
        return headwayOverride > 0 ? headwayOverride : job.headway();
    }

    public static int headwayOverride() {
        return headwayOverride;
    }

    /** Apply the timetable before clearing trains. Calibration runs always clear every routed CityWorld depot. */
    public static void setHeadway(MinecraftServer server, ServerLevel level, int headway, boolean reset) throws Exception {
        if (!apiLoaded())
            throw new IllegalStateException("MTR is not loaded");
        if (!headwayPending.isEmpty())
            throw new IllegalStateException("a headway change is already in progress");
        loadOffered(server);
        headwayOverride = Math.max(0, headway);
        Path f = headwayFile(server);
        Files.createDirectories(f.getParent());
        Files.writeString(f, Integer.toString(headwayOverride), StandardCharsets.UTF_8);
        TransitCapacity capacity = capacity(level);
        boolean fullReset = reset || !capacity.enabled();
        headwayPending.add(level.dimension());
        try {
            listForCapacity(server, level, capacity, (have, live) -> {
                try {
                    if (have == null)
                        throw new IllegalStateException("MTR listing is unavailable");
                    JsonArray changes = frequencyUpdates(level, have, live, headway);
                    List<Long> ids = new ArrayList<>();
                    if (fullReset) {
                        for (JsonObject depot : objects(have, "depots"))
                            if (depot.has("id") && ourDepot(depot.get("id").getAsLong()) && depot.has("routeIds")
                                    && !depot.getAsJsonArray("routeIds").isEmpty()
                                    && !MtrTimetables.managed(depot.get("id").getAsLong()))
                                ids.add(depot.get("id").getAsLong());
                    } else {
                        for (var change : changes)
                            ids.add(change.getAsJsonObject().get("id").getAsLong());
                    }
                    if (changes.isEmpty())
                        finishHeadway(server, level, headway, fullReset, ids, changes);
                    else
                        sendFrequencies(server, level, changes,
                                applied -> finishHeadway(server, level, headway, fullReset, ids, changes));
                } catch (Exception e) {
                    headwayFailed(level, e);
                }
            });
        } catch (Exception e) {
            headwayPending.remove(level.dimension());
            throw e;
        }
    }

    private static void finishHeadway(MinecraftServer server, ServerLevel level, int headway, boolean fullReset,
            List<Long> ids, JsonArray changes) {
        Runnable completed = () -> {
            headwayPending.remove(level.dimension());
            CityWorldMod.LOGGER.info("CityWorld: headway {} complete at {} s; {} depot(s) cleared",
                    fullReset ? "reset" : "change", headway, ids.size());
            if (MtrTimetables.anyManaged())
                CityWorldMod.LOGGER.info("CityWorld: the clock-face timetable's depots kept their timetable and trains "
                        + "(/cityworld trains timetable)");
        };
        if (ids.isEmpty()) {
            completed.run();
            return;
        }
        try {
            Object request = api.newDepotIds(ids.stream().mapToLong(Long::longValue).toArray());
            MtrCapacity.onSimulator(level, sim -> {
                var listed = indexById(objects(api.list(sim), "depots"), new JsonArray());
                for (var change : changes) {
                    JsonObject wanted = change.getAsJsonObject();
                    long id = wanted.get("id").getAsLong();
                    if (listed.get(id) == null || !wanted.get("frequencies").equals(listed.get(id).get("frequencies")))
                        throw new IllegalStateException("MTR did not apply the timetable for depot " + id);
                }
                if (!listed.keySet().containsAll(ids))
                    throw new IllegalStateException("an MTR depot disappeared before the clear");
                // The clear API has no response. A simulator action can acknowledge after it returns.
                api.depotOperation(request, "clear", sim);
                server.execute(completed);
            }, e -> server.execute(() -> headwayFailed(level, e)));
        } catch (Exception e) {
            headwayFailed(level, e);
        }
    }

    private static void headwayFailed(ServerLevel level, Exception e) {
        headwayPending.remove(level.dimension());
        CityWorldMod.LOGGER.warn("CityWorld: setting the headway failed: {}", e.toString());
    }

    /**
     * A sweep: each headway in turn, densest last or in the order given, run from a clean start for {@code window}
     * minutes while MtrDump's figures are kept each minute; a headway holds where, over the window's last five
     * minutes, nine trains in ten run no more than {@link #SWEEP_P90} s late and that figure rose by no more than
     * {@link #SWEEP_RISE} s across them. At the end the densest that held is kept (else the sparsest tried).
     */
    private static final class Sweep {
        final ResourceKey<Level> dimension;
        final List<Integer> headways;
        final int window;
        int index;
        final List<MtrDump.Stats> samples = new ArrayList<>();
        final List<String> results = new ArrayList<>();
        final List<Integer> held = new ArrayList<>();

        Sweep(ResourceKey<Level> dimension, List<Integer> headways, int window) {
            this.dimension = dimension;
            this.headways = headways;
            this.window = window;
        }
    }

    static final int SWEEP_P90 = 120, SWEEP_RISE = 30;
    private static volatile Sweep sweep;
    private static volatile String lastSweep = "";

    public static String startSweep(MinecraftServer server, ServerLevel level, List<Integer> headways, int window)
            throws Exception {
        if (headways.isEmpty())
            throw new IllegalArgumentException("give the headways to try, in seconds");
        Sweep sw = new Sweep(level.dimension(), List.copyOf(headways), Math.max(6, window));
        sweep = sw;
        setHeadway(server, level, headways.get(0), true);
        CityWorldMod.LOGGER.info("CityWorld: sweeping headways {} s, {} min each", headways, sw.window);
        return "Sweeping headways " + headways + " s, " + sw.window + " minutes each (about "
                + headways.size() * sw.window + " minutes). Progress: /cityworld trains sweep, and the log.";
    }

    public static String sweepStatus() {
        Sweep sw = sweep;
        if (sw == null)
            return lastSweep.isEmpty() ? "No sweep has run (start one with /cityworld trains sweep <seconds...>)" : lastSweep;
        StringBuilder out = new StringBuilder("Sweeping: " + sw.headways.get(sw.index) + " s, minute "
                + sw.samples.size() + " of " + sw.window);
        for (String r : sw.results)
            out.append("\n  ").append(r);
        return out.toString();
    }

    public static String stopSweep() {
        Sweep sw = sweep;
        sweep = null;
        return sw == null ? "No sweep was running" : "Sweep stopped; the headway stays at " + headwayOverride + " s";
    }

    private static void sweepTick(MinecraftServer server) {
        Sweep sw = sweep;
        if (sw == null)
            return;
        ServerLevel level = server.getLevel(sw.dimension);
        String dim = sw.dimension.location().toString();
        MtrDump.Stats st = MtrDump.LAST.get(dim);
        if (st == null)
            st = MtrDump.LAST.get(dim.replace(':', '/'));
        if (level == null || st == null || System.currentTimeMillis() - st.at() > 90_000)
            return;
        sw.samples.add(st);
        int h = sw.headways.get(sw.index);
        CityWorldMod.LOGGER.info("CityWorld: sweep {} s minute {}: {} trains, {} held over a minute, late median {} s, "
                + "p90 {} s, most {} s", h, sw.samples.size(), st.trains(), st.heldLong(), st.median(), st.p90(), st.max());
        if (sw.samples.size() < sw.window)
            return;
        List<MtrDump.Stats> tail = sw.samples.subList(sw.samples.size() - 5, sw.samples.size());
        long worst = 0;
        for (MtrDump.Stats t : tail)
            worst = Math.max(worst, t.p90());
        long rise = tail.get(tail.size() - 1).p90() - tail.get(0).p90();
        boolean holds = worst <= SWEEP_P90 && rise <= SWEEP_RISE;
        String result = h + " s: " + (holds ? "holds" : "jams") + " (last 5 min: p90 up to " + worst + " s, rising "
                + rise + " s; most late " + tail.get(tail.size() - 1).max() + " s, held over a minute "
                + tail.get(tail.size() - 1).heldLong() + ")";
        sw.results.add(result);
        if (holds)
            sw.held.add(h);
        CityWorldMod.LOGGER.info("CityWorld: sweep result {}", result);
        try {
            if (sw.index + 1 < sw.headways.size()) {
                sw.index++;
                sw.samples.clear();
                setHeadway(server, level, sw.headways.get(sw.index), true);
                return;
            }
            int best = sw.held.isEmpty() ? java.util.Collections.max(sw.headways) : java.util.Collections.min(sw.held);
            sweep = null;
            setHeadway(server, level, best, true);
            lastSweep = "Last sweep: " + String.join("; ", sw.results) + ". Kept " + best + " s"
                    + (sw.held.isEmpty() ? " (none held: the sparsest tried)" : " (the densest that held)");
            CityWorldMod.LOGGER.info("CityWorld: {}", lastSweep);
            server.getPlayerList().broadcastSystemMessage(net.minecraft.network.chat.Component.literal(
                    "[CityWorld] " + lastSweep), false);
        } catch (Throwable t) {
            sweep = null;
            CityWorldMod.LOGGER.warn("CityWorld: the sweep failed: {}", t.toString());
        }
    }

    // --- building every planned service in an area, with no player there (7.4 round 31) ----------------------

    /**
     * An area whose stations, depots, track and services are sent to MTR from the plan alone, as if a player stood in
     * it ({@code /cityworld trains build <radius>}): set, the area is scanned with the players' surroundings every
     * 30 s, and its depots' paths are asked for whatever the players' distance. Not kept over a restart.
     */
    private record Build(ResourceKey<Level> dimension, int x, int z, int radius, long started) {
    }

    private static volatile Build build;

    /** Start building every service within {@code radius} (a square) of x, z; what was started. */
    public static String startBuild(ServerLevel level, int x, int z, int radius) {
        if (!apiLoaded())
            throw new IllegalStateException("MTR is not loaded");
        if (!(level.getChunkSource().getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen)
                || gen.railways() == null)
            throw new IllegalStateException("this level has no CityWorld railways");
        var rw = gen.railways();
        int hubs = rw.hubsTouching(x - radius, z - radius, x + radius, z + radius).size();
        int depots = rw.depotsTouching(x - radius, z - radius, x + radius, z + radius).size();
        build = new Build(level.dimension(), x, z, radius, System.currentTimeMillis());
        CityWorldMod.LOGGER.info("CityWorld: building trains within {} blocks of {} {}: {} station(s), {} depot(s) planned",
                radius, x, z, hubs, depots);
        return "Building the trains within " + radius + " blocks of " + x + " " + z + ": " + hubs + " station(s), "
                + depots + " depot(s) in the plan. Progress: /cityworld trains build, and the log; the game may stand "
                + "still while MTR works out each depot's paths.";
    }

    public static String stopBuild() {
        Build b = build;
        build = null;
        return b == null ? "No build was running" : "Stopped building trains round " + b.x() + " " + b.z();
    }

    /** How the build stands: the depots still waiting, by why. */
    public static String buildStatus() {
        Build b = build;
        if (b == null)
            return "No build is running (start one with /cityworld trains build <radius>)";
        Map<String, Integer> why = new java.util.TreeMap<>();
        int waiting = 0;
        for (RouteJob job : ROUTE_JOBS.values()) {
            int[] box = job.depot().box();
            if (job.dimension() != b.dimension() || Math.abs((box[0] + box[2]) / 2 - b.x()) > b.radius()
                    || Math.abs((box[1] + box[3]) / 2 - b.z()) > b.radius())
                continue;
            waiting++;
            why.merge(WAITS.getOrDefault(job.depotId(), "not looked at yet"), 1, Integer::sum);
        }
        long minutes = (System.currentTimeMillis() - b.started()) / 60000;
        StringBuilder out = new StringBuilder("Building trains within " + b.radius() + " of " + b.x() + " " + b.z()
                + " for " + minutes + " min: " + waiting + " depot(s) still waiting");
        for (var e : why.entrySet())
            out.append("\n  ").append(e.getValue()).append(": ").append(e.getKey());
        if (!RAILS.isEmpty())
            out.append("\n  ").append(RAILS.size()).append(" rail(s) still to send");
        return out.toString();
    }

    /** Depot names (and their last path status) as MTR last listed them, for the log. */
    private static final Map<Long, String> DEPOT_NAMES = new java.util.concurrent.ConcurrentHashMap<>();

    /** Ask MTR to work out these depots' paths (and so their departures). */
    private static void generate(MinecraftServer server, ServerLevel level, List<Long> depotIds) {
        try {
            long[] ids = new long[depotIds.size()];
            for (int i = 0; i < ids.length; i++)
                ids[i] = depotIds.get(i);
            Map<Long, PlannedDuty> tracked = new HashMap<>();
            for (long id : ids) {
                PlannedDuty estimate = plannedDuties.get(id);
                if (estimate != null)
                    tracked.put(id, estimate);
            }
            Object request = api.newDepotIds(ids);
            if (tracked.isEmpty()) {
                api.send(api.generateByDepotIds, server, level, request, generated -> {});
            } else {
                generateTracked(server, level, request, tracked);
            }
            // every train in the world stands while MTR works these out: say which, so a freeze can be traced
            StringBuilder which = new StringBuilder();
            for (long id : ids)
                which.append(which.length() == 0 ? "" : ", ").append(DEPOT_NAMES.getOrDefault(id, Long.toHexString(id)));
            CityWorldMod.LOGGER.info("CityWorld: MTR asked for the paths of {} depot(s): {}", ids.length, which);
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to generate depot paths: {}", t.toString());
        }
    }

    /** Record the previous result on the simulator in the same action as the new request. */
    private static void generateTracked(MinecraftServer server, ServerLevel level, Object request,
            Map<Long, PlannedDuty> tracked) {
        tracked.values().forEach(estimate -> estimate.generationQueued = true);
        Consumer<Exception> failed = e -> server.execute(() -> {
            tracked.values().forEach(estimate -> {
                estimate.generationQueued = false;
                estimate.previousGeneration = null;
            });
            railsSince.add(level.dimension());
            CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to generate depot paths; will retry: {}", e.toString());
        });
        try {
            MtrCapacity.onSimulator(level, sim -> {
                Map<Long, Object> targets = new HashMap<>();
                Map<Long, Long> previous = new HashMap<>();
                for (Object depot : (java.util.Collection<?>) MtrDump.depots.get(sim)) {
                    long id = (long) MtrDump.depotId.invoke(depot);
                    if (tracked.containsKey(id)) {
                        targets.put(id, depot);
                        previous.put(id, MtrCapacity.Read.generation(depot).millis());
                    }
                }
                api.depotOperation(request, "generate", sim);
                for (var target : targets.entrySet())
                    if (!MtrCapacity.Read.generation(target.getValue()).running())
                        previous.put(target.getKey(), Long.MIN_VALUE); // MTR can answer synchronously
                server.execute(() -> {
                    tracked.forEach((id, estimate) -> {
                        estimate.generationQueued = false;
                        estimate.previousGeneration = previous.get(id);
                    });
                    railsSince.add(level.dimension());
                });
            }, failed);
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed.accept(e);
        }
    }

    private static List<JsonObject> objects(JsonObject have, String key) {
        List<JsonObject> list = new ArrayList<>();
        if (have.has(key))
            for (var e : have.getAsJsonArray(key))
                list.add(e.getAsJsonObject());
        return list;
    }

    private static JsonObject byId(List<JsonObject> list, long id) {
        for (JsonObject o : list)
            if (o.has("id") && o.get("id").getAsLong() == id)
                return o;
        return null;
    }

    /** The middle of a platform or siding (between its two rail nodes), or null. */
    private static double[] mid(JsonObject o) {
        JsonObject p1 = o.getAsJsonObject("position1"), p2 = o.getAsJsonObject("position2");
        if (p1 == null || p2 == null)
            return null;
        return new double[] { (p1.get("x").getAsDouble() + p2.get("x").getAsDouble()) / 2 + 0.5,
                (p1.get("z").getAsDouble() + p2.get("z").getAsDouble()) / 2 + 0.5 };
    }

    private static List<JsonObject> inBox(List<JsonObject> list, int[] box) {
        List<JsonObject> in = new ArrayList<>();
        for (JsonObject o : list) {
            double[] m = mid(o);
            if (m != null && m[0] >= box[0] && m[0] <= box[2] + 1 && m[1] >= box[1] && m[1] <= box[3] + 1)
                in.add(o);
        }
        return in;
    }

    /**
     * The station's platform nearest its middle on the wanted side ({@code side} > 0: the positive side of the
     * station's across axis; < 0 the other; 0 either), any platform of the station when that side has none.
     */
    private static JsonObject pickPlatform(List<JsonObject> platforms, me.daddychurchill.CityWorld.worldgen.Railways.Hub hub, double side,
            java.util.function.IntUnaryOperator slot) {
        if (side != 0 && slot != null) {
            // the platforms on that side, innermost first; the slot picks one
            List<JsonObject> onSide = new ArrayList<>();
            for (JsonObject p : inBox(platforms, new int[] { hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ() })) {
                double[] m = mid(p);
                if (hub.across(m[0], m[1]) * side > 0)
                    onSide.add(p);
            }
            if (!onSide.isEmpty()) {
                onSide.sort(java.util.Comparator.comparingDouble(p -> Math.abs(hub.across(mid(p)[0], mid(p)[1]))));
                // the innermost (slot 0) is the turn back, where trains ending here wait to reverse: MtrShares counts
                // them heavier, so a train passing through gets it only where it is the least busy
                return onSide.get(Math.max(0, Math.min(onSide.size() - 1, slot.applyAsInt(onSide.size()))));
            }
        }
        JsonObject best = null;
        double bestScore = Double.MAX_VALUE;
        for (JsonObject p : inBox(platforms, new int[] { hub.minX(), hub.minZ(), hub.maxX(), hub.maxZ() })) {
            double[] m = mid(p);
            double c = hub.across(m[0], m[1]);
            double score = Math.abs(c) + (side != 0 && c * side <= 0 ? 1000 : 0);
            if (score < bestScore) {
                best = p;
                bestScore = score;
            }
        }
        return best;
    }

    private static JsonObject routeJson(long id, String name, int colour, String type, List<JsonObject> stops) {
        return routeJson(id, name, colour, type, stops, "TRAIN");
    }

    private static JsonObject routeJson(long id, String name, int colour, String type, List<JsonObject> stops, String mode) {
        JsonObject r = new JsonObject();
        r.addProperty("id", id);
        r.addProperty("transportMode", mode);
        r.addProperty("name", name);
        r.addProperty("color", colour);
        r.addProperty("routeType", type);
        r.addProperty("routeNumber", "");
        r.addProperty("hidden", false);
        r.addProperty("circularState", "NONE");
        JsonArray list = new JsonArray();
        for (JsonObject platform : stops) {
            JsonObject stop = new JsonObject();
            stop.addProperty("platformId", platform.get("id").getAsLong());
            stop.addProperty("customDestination", "");
            list.add(stop);
        }
        r.add("routePlatformData", list);
        return r;
    }

    /**
     * A train of {@code family}'s cars for a platform this long: {@code small} cars, or {@code big} where it fits (cab,
     * trailers, cab), fewer where even {@code small} does not.
     */
    private static JsonArray train(me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train t, double platform, int margin) {
        var consist = t.consistFor(platform - margin);
        if (consist != null) {
            JsonArray list = new JsonArray();
            for (var k : consist) {
                JsonObject car = new JsonObject();
                car.addProperty("vehicleId", k.id());
                car.addProperty("length", k.length());
                car.addProperty("width", 2.0);
                car.addProperty("capacity", 80);
                car.addProperty("bogie1Position", k.bogie1());
                car.addProperty("bogie2Position", k.bogie2());
                car.addProperty("couplingPadding1", k.padding1());
                car.addProperty("couplingPadding2", k.padding2());
                list.add(car);
            }
            return list;
        }
        int fits = (int) Math.floor((platform - margin) / t.length());
        int small = Math.min(t.count(), t.most()), big = t.most();
        int cars = Math.max(1, fits >= big ? big : Math.min(fits, small));
        JsonArray list = new JsonArray();
        for (int i = 0; i < cars; i++) {
            JsonObject car = new JsonObject();
            car.addProperty("vehicleId", t.carId(i, cars));
            car.addProperty("length", t.length());
            car.addProperty("width", 2.0);
            car.addProperty("capacity", 80);
            car.addProperty("bogie1Position", -t.bogie());
            car.addProperty("bogie2Position", t.bogie());
            // a cab that keeps a gap at its coupled end (MTR's Class 377 cab_1/cab_3 keep a block)
            car.addProperty("couplingPadding1", i == 0 ? t.frontPadding() : 0.0);
            car.addProperty("couplingPadding2", 0.0);
            list.add(car);
        }
        return list;
    }

    /** Whether a station's middle lies in a station CityWorld did not make (its id is none of {@link #offered}). */
    private static boolean coveredByPlayers(List<long[]> areas, int x, int z) {
        for (long[] a : areas)
            if (x >= a[0] && x <= a[2] && z >= a[1] && z <= a[3] && !offered.contains(a[4]))
                return true;
        return false;
    }

    private static boolean covered(List<long[]> areas, int x, int z) {
        for (long[] a : areas)
            if (x >= a[0] && x <= a[2] && z >= a[1] && z <= a[3])
                return true;
        return false;
    }

    /** The world's {@code cities.railways.fareZone}, from the last railway settings seen (one CityWorld world a server). */
    private static volatile int fareZone = me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Railways.DEFAULT.fareZone();

    /** One station in MTR's own JSON (keys read from a serialized MTR 4.1 station). */
    private static JsonObject stationJson(Offer o) {
        JsonObject s = new JsonObject();
        s.addProperty("id", o.id());
        s.addProperty("transportMode", o.mode());
        s.addProperty("name", o.name());
        s.addProperty("color", COLOURS[Math.floorMod(o.name().hashCode(), COLOURS.length)]);
        s.add("position1", position(o.minX(), Long.MIN_VALUE, o.minZ()));
        s.add("position2", position(o.maxX(), Long.MAX_VALUE, o.maxZ()));
        // fare zones: rings round the world's origin (cities.railways.fareZone blocks wide; 0 for none)
        int ring = fareZone;
        s.addProperty("zone1", ring <= 0 ? 0 : 1 + (long) (Math.hypot((o.minX() + o.maxX()) / 2.0,
                (o.minZ() + o.maxZ()) / 2.0) / ring));
        s.addProperty("zone2", 0);
        s.addProperty("zone3", 0);
        s.add("exits", new JsonArray());
        return s;
    }

    /** One depot in MTR's own JSON (its schema's keys; MTR fills in the rest: no routes, no departures yet). */
    private static JsonObject depotJson(Offer o) {
        JsonObject s = new JsonObject();
        s.addProperty("id", o.id());
        s.addProperty("transportMode", o.mode());
        s.addProperty("name", o.name());
        s.addProperty("color", COLOURS[Math.floorMod(o.name().hashCode(), COLOURS.length)]);
        s.add("position1", position(o.minX(), Long.MIN_VALUE, o.minZ()));
        s.add("position2", position(o.maxX(), Long.MAX_VALUE, o.maxZ()));
        s.add("routeIds", new JsonArray());
        s.addProperty("useRealTime", false);
        s.addProperty("repeatInfinitely", false);
        s.addProperty("cruisingAltitude", 256);
        return s;
    }

    private static JsonObject position(long x, long y, long z) {
        JsonObject p = new JsonObject();
        p.addProperty("x", x);
        p.addProperty("y", y);
        p.addProperty("z", z);
        return p;
    }

    // --- the Intercity's cars, switched by command (7.4 round 31) ---------------------------------------------

    /**
     * The cars IC and ICE trains run with in place of the world's own {@code railways.trains.intercity} (fixed when
     * the world was made): null keeps the world's. Set by {@code /cityworld trains intercity}, kept in the world's
     * {@code data/cityworld_mtr_intercity.txt}.
     */
    private static volatile me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train intercityOverride;
    private static volatile String intercityChoice = "world";

    private static me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train intercity(
            me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains trains) {
        var o = intercityOverride;
        return o != null ? o : trains.intercity();
    }

    private static Path intercityFile(MinecraftServer server) {
        return server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("data")
                .resolve("cityworld_mtr_intercity.txt");
    }

    private static void loadIntercity(MinecraftServer server) {
        try {
            Path f = intercityFile(server);
            String choice = Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8).trim() : "world";
            intercityOverride = intercityTrain(choice);
            intercityChoice = choice;
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not read the Intercity cars choice: {}", e.toString());
        }
    }

    /**
     * The train a choice names: {@code uk} the Class 802 (CityWorld's default), {@code world} null (the world's own),
     * anything else a preset in {@code config/cityworld/presets} ({@code icng}: {@code arcadia-icng.json}), its
     * {@code settings.cities.railways.trains.intercity}.
     */
    private static me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train intercityTrain(String choice)
            throws Exception {
        if ("world".equals(choice))
            return null;
        if ("uk".equals(choice))
            return me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains.INTERCITY;
        if (!choice.matches("[a-z0-9_.-]+"))
            throw new IllegalArgumentException("a preset name is letters, digits, '-', '_' or '.'");
        Path presets = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("cityworld").resolve("presets");
        Path file = presets.resolve(choice + ".json");
        if (!Files.exists(file) && "icng".equals(choice))
            file = presets.resolve("arcadia-icng.json");
        if (!Files.exists(file))
            throw new IllegalArgumentException("no preset " + file.getFileName() + " in config/cityworld/presets");
        com.google.gson.JsonElement e = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
        for (String key : new String[] { "settings", "cities", "railways", "trains", "intercity" }) {
            if (!e.isJsonObject() || !e.getAsJsonObject().has(key))
                throw new IllegalArgumentException(file.getFileName() + " has no settings.cities.railways.trains.intercity");
            e = e.getAsJsonObject().get(key);
        }
        return me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train.CODEC
                .parse(com.mojang.serialization.JsonOps.INSTANCE, e).getOrThrow(IllegalArgumentException::new);
    }

    /** The current choice, for the command. */
    public static String intercityChoice() {
        return intercityChoice;
    }

    /**
     * Switch the IC and ICE cars: remembered for this world, and every IC or ICE siding of CityWorld's in this level
     * given the new cars; their depots' trains are then taken off (no path search), so the next departures run with
     * them. Returns what was done, or throws with why not.
     */
    public static String switchIntercity(MinecraftServer server, ServerLevel level, String choice) throws Exception {
        if (!apiLoaded())
            throw new IllegalStateException("MTR is not loaded");
        loadOffered(server);
        var train = intercityTrain(choice);
        Path f = intercityFile(server);
        Files.createDirectories(f.getParent());
        Files.writeString(f, choice, StandardCharsets.UTF_8);
        intercityOverride = train;
        intercityChoice = choice;
        var trains = level.getChunkSource().getGenerator() instanceof me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator gen
                && gen.railways() != null ? gen.railways().settings().trains()
                        : me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains.DEFAULT;
        var use = intercity(trains);
        api.send(api.listData, server, level, api.newListRequest(), listed -> {
            try {
                JsonObject have = JsonParser.parseString(api.json(listed)).getAsJsonObject();
                restockIntercity(server, level, use, objects(have, "depots"), objects(have, "routes"),
                        objects(have, "platforms"), objects(have, "sidings"));
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: switching the Intercity cars failed: {}", t.toString());
            }
        });
        return "IC and ICE trains now run with " + ("world".equals(choice) ? "the world's own cars" : choice + " cars")
                + "; their sidings are being updated and their trains sent out again from the yards";
    }

    private static void restockIntercity(MinecraftServer server, ServerLevel level,
            me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Train use, List<JsonObject> depots,
            List<JsonObject> routes, List<JsonObject> platforms, List<JsonObject> sidings) throws Exception {
        JsonArray out = new JsonArray();
        List<Long> clear = new ArrayList<>();
        for (JsonObject d : depots) {
            if (!d.has("id") || !d.has("routeIds") || d.getAsJsonArray("routeIds").isEmpty()
                    || !ourDepot(d.get("id").getAsLong()) || !d.has("position1") || !d.has("position2"))
                continue;
            JsonObject route = byId(routes, d.getAsJsonArray("routeIds").get(0).getAsLong());
            if (route == null || !"HIGH_SPEED".equals(route.has("routeType") ? route.get("routeType").getAsString() : ""))
                continue;
            // the shortest platform the service calls at holds the train
            double space = Double.MAX_VALUE;
            for (var stop : route.has("routePlatformData") ? route.getAsJsonArray("routePlatformData") : new JsonArray()) {
                JsonObject p = byId(platforms, stop.getAsJsonObject().get("platformId").getAsLong());
                if (p != null)
                    space = Math.min(space, length(p));
            }
            JsonObject a = d.getAsJsonObject("position1"), b = d.getAsJsonObject("position2");
            int[] box = { Math.min(a.get("x").getAsInt(), b.get("x").getAsInt()), Math.min(a.get("z").getAsInt(), b.get("z").getAsInt()),
                    Math.max(a.get("x").getAsInt(), b.get("x").getAsInt()), Math.max(a.get("z").getAsInt(), b.get("z").getAsInt()) };
            boolean any = false;
            for (JsonObject s : inBox(sidings, box)) {
                double length = s.has("railLength") ? s.get("railLength").getAsDouble() : length(s);
                s.add("vehicleCars", train(use, Math.min(space, length), 4));
                out.add(s);
                any = true;
            }
            if (any)
                clear.add(d.get("id").getAsLong());
        }
        if (out.isEmpty()) {
            CityWorldMod.LOGGER.info("CityWorld: no IC or ICE sidings of CityWorld's in {} to give new cars",
                    level.dimension().location());
            return;
        }
        JsonObject request = new JsonObject();
        request.add("sidings", out);
        for (String k : new String[] { "stations", "depots", "platforms", "routes", "lifts", "rails",
                "signalModifications", "homes", "landmarks" })
            request.add(k, new JsonArray());
        int count = out.size();
        long[] ids = clear.stream().mapToLong(Long::longValue).toArray();
        api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()), updated -> {
            try {
                api.send(api.clearByDepotIds, server, level, api.newDepotIds(ids), cleared -> {
                });
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: could not ask MTR to clear depots: {}", t.toString());
            }
            CityWorldMod.LOGGER.info("CityWorld: {} IC/ICE siding(s) of {} depot(s) given {} cars; their trains taken off "
                    + "to run again from the yards", count, ids.length, intercityChoice);
        });
    }

    /** Whether an MTR route (null: none) calls at exactly these platforms, in order. */
    private static boolean samePlatforms(JsonObject route, List<JsonObject> stops) {
        if (route == null || !route.has("routePlatformData"))
            return false;
        JsonArray have = route.getAsJsonArray("routePlatformData");
        if (have.size() != stops.size())
            return false;
        for (int i = 0; i < stops.size(); i++)
            if (have.get(i).getAsJsonObject().get("platformId").getAsLong() != stops.get(i).get("id").getAsLong())
                return false;
        return true;
    }

    /** A platform's or siding's length: the distance between its two rail nodes, plus one. */
    private static double length(JsonObject o) {
        JsonObject p1 = o.getAsJsonObject("position1"), p2 = o.getAsJsonObject("position2");
        if (p1 == null || p2 == null)
            return Double.MAX_VALUE;
        double dx = p1.get("x").getAsDouble() - p2.get("x").getAsDouble(), dz = p1.get("z").getAsDouble() - p2.get("z").getAsDouble();
        return Math.sqrt(dx * dx + dz * dz) + 1;
    }

    // --- the offered set ---------------------------------------------------------------------------

    private static void loadOffered(MinecraftServer server) {
        if (offered != null)
            return;
        offered = new HashSet<>();
        loadIntercity(server);
        loadHeadway(server);
        offeredFile = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("data")
                .resolve("cityworld_mtr_offered.txt");
        try {
            if (Files.exists(offeredFile))
                for (String line : Files.readAllLines(offeredFile, StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (!line.isEmpty())
                        offered.add(Long.parseLong(line));
                }
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not read {}: {}", offeredFile, e.toString());
        }
    }

    private static void saveOffered() {
        if (offeredFile == null)
            return;
        try {
            Files.createDirectories(offeredFile.getParent());
            StringBuilder b = new StringBuilder();
            for (long id : offered)
                b.append(id).append('\n');
            Files.writeString(offeredFile, b.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not write {}: {}", offeredFile, e.toString());
        }
    }

    // --- MTR, by reflection --------------------------------------------------------------------------

    /**
     * Whether MTR's API can be reached, made on first use: a command in a world where nothing has been offered to MTR
     * yet (a new world, nobody near a station) found none, and the build refused to start ("MTR is not loaded").
     */
    private static boolean apiLoaded() {
        if (broken)
            return false;
        if (api == null)
            try {
                api = new Api();
            } catch (Throwable t) {
                CityWorldMod.LOGGER.warn("CityWorld: MTR's API is not there: {}", t.toString());
                return false;
            }
        return true;
    }

    // --- for MtrTimetables ---------------------------------------------------------------------------------

    /** MTR is up and CityWorld's ownership list is read (the timetable only touches CityWorld's own depots). */
    static boolean timetableReady(MinecraftServer server) throws Exception {
        if (!apiLoaded() || !api.ready())
            return false;
        loadOffered(server);
        return offered != null;
    }

    static boolean timetableOwned(long depotId) {
        return offered != null && ourDepot(depotId);
    }

    /** MTR's listing of a dimension, on its simulator. */
    static JsonObject timetableList(Object simulator) throws ReflectiveOperationException {
        return api.list(simulator);
    }

    /** Take these depots' trains off, on the simulator (no simulation runs between this and the caller's readback). */
    static void timetableClear(Object simulator, long[] depotIds) throws ReflectiveOperationException {
        Object request;
        try {
            request = api.newDepotIds(depotIds);
        } catch (ReflectiveOperationException e) {
            throw e;
        } catch (Exception e) {
            throw new ReflectiveOperationException(e);
        }
        api.depotOperation(request, "clear", simulator);
    }

    /** A depots-only update; {@code acknowledged} runs on the server thread once MTR has it. */
    static void timetableUpdate(MinecraftServer server, ServerLevel level, JsonArray depots,
            Consumer<Object> acknowledged) throws Exception {
        sendFrequencies(server, level, depots, acknowledged);
    }

    /** The fixture bench uses the same request builders, without the worldgen offer queue. */
    public static final class BenchBridge {
        private final MinecraftServer server;
        private final ServerLevel level;

        public BenchBridge(MinecraftServer server, ServerLevel level) {
            this.server = server;
            this.level = level;
        }

        public boolean ready() throws Exception {
            return enabled() && apiLoaded() && api.ready();
        }

        public void list(Consumer<JsonObject> acknowledged) throws Exception {
            api.send(api.listData, server, level, api.newListRequest(),
                    response -> readResponse(response, acknowledged));
        }

        public void update(JsonObject request, Consumer<JsonObject> acknowledged) throws Exception {
            for (String key : new String[] { "stations", "depots", "platforms", "sidings", "routes", "lifts",
                    "rails", "signalModifications", "homes", "landmarks" })
                if (!request.has(key))
                    request.add(key, new JsonArray());
            api.send(api.updateData, server, level, api.newUpdateRequest(request.toString()),
                    response -> readResponse(response, acknowledged));
        }

        private static void readResponse(Object response, Consumer<JsonObject> acknowledged) {
            JsonObject data;
            try {
                data = JsonParser.parseString(api.json(response)).getAsJsonObject();
            } catch (Exception e) {
                data = new JsonObject();
                data.addProperty("benchBridgeError", e.toString());
            }
            acknowledged.accept(data);
        }

        public void generate(long[] depotIds) throws Exception {
            api.send(api.generateByDepotIds, server, level, api.newDepotIds(depotIds), response -> {});
        }

        public JsonObject area(long id, String name, int[] bounds, boolean depot) {
            Offer offer = new Offer(level.dimension(), id, name, bounds[0], bounds[1], bounds[2], bounds[3], depot);
            return depot ? depotJson(offer) : stationJson(offer);
        }

        public JsonObject route(long id, String name, int colour, List<JsonObject> stops) {
            return routeJson(id, name, colour, "NORMAL", stops);
        }

        public JsonArray localCars(double length) {
            return train(me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Trains.LOCAL, length, 4);
        }
    }

    /** The few MTR members used, found once. */
    private static final class Api {
        final Field main;
        final Method sendMessage, parseJson, toJson;
        final Constructor<?> clientData, jsonReader, updateRequest, listRequest, depotIds, arrivalsRequest;
        final Class<?> serialized;
        final String updateData, listData, generateByDepotIds, clearByDepotIds, arrivals;

        Api() throws Exception {
            ClassLoader cl = MtrStations.class.getClassLoader();
            Class<?> mtr = Class.forName("org.mtr.MTR", false, cl);
            Class<?> utilities = Class.forName("org.mtr.core.tool.Utilities", false, cl);
            Class<?> processor = Class.forName("org.mtr.core.servlet.OperationProcessor", false, cl);
            Class<?> data = Class.forName("org.mtr.core.data.Data", false, cl);
            Class<?> reader = Class.forName("org.mtr.core.serializer.ReaderBase", false, cl);
            Class<?> element = Class.forName("org.mtr.libraries.com.google.gson.JsonElement", false, cl);
            serialized = Class.forName("org.mtr.core.serializer.SerializedDataBase", false, cl);
            main = mtr.getDeclaredField("main");
            main.setAccessible(true);
            sendMessage = mtr.getMethod("sendMessageC2S", String.class, MinecraftServer.class, Level.class, serialized,
                    Consumer.class, Class.class);
            parseJson = utilities.getMethod("parseJson", String.class);
            toJson = utilities.getMethod("getJsonObjectFromData", serialized);
            clientData = Class.forName("org.mtr.core.data.ClientData", false, cl).getConstructor();
            jsonReader = Class.forName("org.mtr.core.serializer.JsonReader", false, cl).getConstructor(element);
            updateRequest = Class.forName("org.mtr.core.operation.UpdateDataRequest", false, cl).getConstructor(reader,
                    data);
            listRequest = Class.forName("org.mtr.core.operation.ListDataResponse", false, cl).getConstructor(data);
            updateData = (String) processor.getField("UPDATE_DATA").get(null);
            listData = (String) processor.getField("LIST_DATA").get(null);
            generateByDepotIds = (String) processor.getField("GENERATE_BY_DEPOT_IDS").get(null);
            depotIds = Class.forName("org.mtr.core.operation.DepotOperationByIds", false, cl).getConstructor(reader);
            clearByDepotIds = (String) processor.getField("CLEAR_BY_DEPOT_IDS").get(null);
            arrivals = (String) processor.getField("ARRIVALS").get(null);
            arrivalsRequest = Class.forName("org.mtr.core.operation.ArrivalsRequest", false, cl).getConstructor(reader);
        }

        Object newArrivals(String json) throws Exception {
            return arrivalsRequest.newInstance(jsonReader.newInstance(parseJson.invoke(null, json)));
        }

        boolean ready() throws Exception {
            return main.get(null) != null;
        }

        Object newListRequest() throws Exception {
            return listRequest.newInstance(clientData.newInstance());
        }

        Object newUpdateRequest(String json) throws Exception {
            return updateRequest.newInstance(jsonReader.newInstance(parseJson.invoke(null, json)),
                    clientData.newInstance());
        }

        Object newDepotIds(long[] ids) throws Exception {
            JsonObject o = new JsonObject();
            JsonArray list = new JsonArray();
            for (long id : ids)
                list.add(id);
            o.add("depotIds", list);
            return depotIds.newInstance(jsonReader.newInstance(parseJson.invoke(null, o.toString())));
        }

        String json(Object serializedData) throws Exception {
            return toJson.invoke(null, serializedData).toString();
        }

        JsonObject list(Object simulator) throws ReflectiveOperationException {
            Object response = listRequest.newInstance(simulator);
            response.getClass().getMethod("list").invoke(response);
            return JsonParser.parseString(toJson.invoke(null, response).toString()).getAsJsonObject();
        }

        void depotOperation(Object request, String operation, Object simulator) throws ReflectiveOperationException {
            request.getClass().getMethod(operation, simulator.getClass()).invoke(request, simulator);
        }

        void send(String key, MinecraftServer server, ServerLevel level, Object request, Consumer<Object> callback)
                throws Exception {
            sendMessage.invoke(null, key, server, level, request, callback, serialized);
        }
    }
}
