package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import me.daddychurchill.CityWorld.CityWorldMod;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Ties each MTR departure board CityWorld drew to its own platform. A board with no platforms set shows every
 * platform of the station it stands in, so a board on platform 3 listed the trains for all of them. Once MTR has the
 * station's platforms, a board whose platform list is still empty gets the platforms whose track runs within
 * {@link #REACH} blocks of it (an island's board: both its tracks). A board further from the tracks (a concourse's)
 * keeps the whole station, and a board a player has set is left as it is. Only CityWorld's platforms (in a station it
 * offered) are ever given to a board, so a player's own station's boards are never touched.
 */
public final class MtrPids {
    private MtrPids() {
    }

    /** How near a board a platform's track must run to be the board's (blocks, across). */
    static final double REACH = 5.0;
    /** How far above or below the board the platform's rail may be (blocks). */
    static final int RISE = 8;
    /** How far round each player boards are looked for (chunks). */
    static final int RADIUS = 8;

    record Plat(long id, String name, double x1, double y1, double z1, double x2, double y2, double z2) {
    }

    /** MTR's platforms per dimension, as last listed. */
    static final Map<ResourceKey<Level>, List<Plat>> PLATFORMS = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Per dimension, the platforms a route leaves from (a stop before its last): the only ones MTR's line map draws
     * anything for. A big station has more platforms than services, so a map on one no route uses was blank.
     */
    static final Map<ResourceKey<Level>, Set<Long>> SERVED = new java.util.concurrent.ConcurrentHashMap<>();
    /** How far from a line map another platform of its station may be, to take when its own has no routes. */
    static final double STATION_REACH = 48.0;
    /** A line map is waiting for its station's routes: list the platforms again soon. */
    static volatile boolean waiting;
    /** Boards already settled (linked, or left to their player). */
    private static final Set<Long> settled = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static Class<?> signClass;
    private static Method getSign, setSign;
    private static Class<?> baseClass, setClass;
    private static Method getIds, setData, isEmpty, add;
    private static Field maxArrivals, canStore;
    static boolean broken;

    static void remember(ResourceKey<Level> dimension, List<JsonObject> platforms, List<JsonObject> routes) {
        Set<Long> served = new java.util.HashSet<>();
        for (JsonObject r : routes) {
            if (r.has("hidden") && r.get("hidden").getAsBoolean() || !r.has("routePlatformData"))
                continue;
            var stops = r.getAsJsonArray("routePlatformData");
            for (int i = 0; i < stops.size() - 1; i++) {
                var stop = stops.get(i).getAsJsonObject();
                if (stop.has("platformId"))
                    served.add(stop.get("platformId").getAsLong());
            }
        }
        SERVED.put(dimension, served);
        List<Plat> list = new ArrayList<>();
        for (JsonObject o : platforms) {
            if (!MtrStations.ours(o))
                continue;
            JsonObject p1 = o.getAsJsonObject("position1"), p2 = o.getAsJsonObject("position2");
            if (p1 == null || p2 == null || !o.has("id"))
                continue;
            list.add(new Plat(o.get("id").getAsLong(), o.has("name") ? o.get("name").getAsString() : "", p1.get("x").getAsDouble() + 0.5, p1.get("y").getAsDouble(),
                    p1.get("z").getAsDouble() + 0.5, p2.get("x").getAsDouble() + 0.5, p2.get("y").getAsDouble(),
                    p2.get("z").getAsDouble() + 0.5));
        }
        PLATFORMS.put(dimension, list);
    }

    static void clear() {
        PLATFORMS.clear();
        SERVED.clear();
        waiting = false;
        settled.clear();
        repaired.clear();
    }

    private static boolean bind() {
        if (baseClass != null)
            return true;
        if (broken)
            return false;
        try {
            baseClass = Class.forName("org.mtr.block.BlockPIDSBase$BlockEntityBase");
            setClass = Class.forName("org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongAVLTreeSet");
            getIds = baseClass.getMethod("getPlatformIds");
            setData = baseClass.getMethod("setData", String[].class, boolean[].class, setClass, int.class);
            maxArrivals = baseClass.getField("maxArrivals");
            canStore = baseClass.getField("canStoreData");
            isEmpty = setClass.getMethod("isEmpty");
            add = setClass.getMethod("add", long.class);
            try {
                signClass = Class.forName("org.mtr.block.BlockRouteSignBase$BlockEntityBase");
                getSign = signClass.getMethod("getPlatformId");
                setSign = signClass.getMethod("setPlatformId", long.class);
            } catch (Throwable t) {
                signClass = null;
            }
            return true;
        } catch (Throwable t) {
            broken = true;
            baseClass = null;
            CityWorldMod.LOGGER.warn("CityWorld: MTR departure boards can't be linked: {}", t.toString());
            return false;
        }
    }

    /** On the server thread: link the boards round each player. */
    @SuppressWarnings("unchecked")
    static void link(MinecraftServer server) {
        if (PLATFORMS.isEmpty() || !bind())
            return;
        int linked = 0;
        for (var player : server.getPlayerList().getPlayers()) {
            ServerLevel level = player.serverLevel();
            List<Plat> plats = PLATFORMS.get(level.dimension());
            if (plats == null || plats.isEmpty())
                continue;
            int pcx = player.getBlockX() >> 4, pcz = player.getBlockZ() >> 4;
            for (Plat p : plats)
                if (distance(player.getX(), player.getZ(), p) < RADIUS * 16 && !repaired.contains(p.id()))
                    repair(level, p);
            for (int cx = pcx - RADIUS; cx <= pcx + RADIUS; cx++)
                for (int cz = pcz - RADIUS; cz <= pcz + RADIUS; cz++) {
                    var chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk == null)
                        continue;
                    for (BlockEntity be : List.copyOf(chunk.getBlockEntities().values())) {
                        if (signClass != null && signClass.isInstance(be)) {
                            if (linkSign(level, be, plats, SERVED.getOrDefault(level.dimension(), Set.of())))
                                linked++;
                            continue;
                        }
                        if (!baseClass.isInstance(be))
                            continue;
                        BlockPos pos = be.getBlockPos();
                        long key = pos.asLong() ^ ((long) level.dimension().location().hashCode() << 1);
                        if (settled.contains(key))
                            continue;
                        try {
                            var store = (java.util.function.BiPredicate<Level, BlockPos>) canStore.get(be);
                            if (!store.test(level, pos)) {
                                settled.add(key);
                                continue;
                            }
                            Set<Long> served = SERVED.getOrDefault(level.dimension(), Set.of());
                            java.util.Collection<?> had = (java.util.Collection<?>) getIds.invoke(be);
                            if (!had.isEmpty() && !stale(had, pos, plats, served)) {
                                settled.add(key); // a player's choice, or already on a platform trains leave from
                                continue;
                            }
                            Object ids = setClass.getConstructor().newInstance();
                            int found = 0;
                            boolean anyServed = false;
                            double bx = pos.getX() + 0.5, bz = pos.getZ() + 0.5;
                            for (Plat p : plats) {
                                if (Math.abs(p.y1() - pos.getY()) > RISE)
                                    continue;
                                if (distance(bx, bz, p) <= REACH) {
                                    add.invoke(ids, p.id());
                                    found++;
                                    anyServed |= served.contains(p.id());
                                }
                            }
                            if (found == 0)
                                continue; // a concourse's board, or MTR has not got the platform yet: look again later
                            int n = maxArrivals.getInt(be);
                            String[] messages = new String[n];
                            java.util.Arrays.fill(messages, "");
                            if (!anyServed) {
                                // a platform no service uses (a big station has more platforms than services): MTR's
                                // board shows no platform numbers, so rather than other platforms' trains it says
                                // where the trains are, in its own message rows
                                java.util.TreeSet<String> names = new java.util.TreeSet<>(MtrPids::byNumber);
                                for (Plat p : plats)
                                    if (served.contains(p.id()) && !p.name().isEmpty()
                                            && Math.abs(p.y1() - pos.getY()) <= RISE && distance(bx, bz, p) <= STATION_REACH)
                                        names.add(p.name());
                                if (names.isEmpty()) {
                                    waiting = true; // the station has no routes yet: look again once it has
                                    continue;
                                }
                                String where = (names.size() == 1 ? "Trains: platform " : "Trains: platforms ")
                                        + String.join(", ", names);
                                if (n == 1)
                                    messages[0] = where;
                                else {
                                    messages[0] = "No trains from this platform";
                                    messages[1] = where;
                                }
                            }
                            setData.invoke(be, messages, new boolean[n], ids, 0);
                            be.setChanged();
                            var state = level.getBlockState(pos);
                            level.sendBlockUpdated(pos, state, state, 3);
                            settled.add(key);
                            linked++;
                        } catch (Throwable t) {
                            settled.add(key);
                            failed(t);
                        }
                    }
                }
        }
        if (linked > 0)
            CityWorldMod.LOGGER.info("CityWorld: {} MTR departure board(s) and line map(s) linked to their platforms", linked);
    }

    /**
     * A line map (MTR's route sign) with no platform: the platform on the side it shows to, the one nearest a point a
     * few blocks out in front of it; where no route leaves from that one, the nearest of its station's platforms one
     * does (MTR draws nothing for a platform without routes). A map already on one of CityWorld's platforms that no
     * route uses is moved the same way; one on any other platform is a player's and is left. Until the station has
     * routes the map waits.
     */
    private static boolean linkSign(ServerLevel level, BlockEntity be, List<Plat> plats, Set<Long> served) {
        BlockPos pos = be.getBlockPos();
        long key = pos.asLong() ^ ((long) level.dimension().location().hashCode() << 1);
        if (settled.contains(key))
            return false;
        try {
            long have = (long) getSign.invoke(be);
            if (have != 0 && (served.contains(have) || plats.stream().noneMatch(p -> p.id() == have))) {
                settled.add(key);
                return false;
            }
            var state = level.getBlockState(pos);
            if (!state.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING)) {
                settled.add(key);
                return false;
            }
            var shows = state.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING)
                    .getOpposite();
            double fx = pos.getX() + 0.5 + shows.getStepX() * 4, fz = pos.getZ() + 0.5 + shows.getStepZ() * 4;
            Plat best = null, bestServed = null;
            double bestD = REACH + 4, bestServedD = STATION_REACH;
            for (Plat p : plats) {
                if (Math.abs(p.y1() - pos.getY()) > RISE)
                    continue;
                double d = distance(fx, fz, p);
                if (d < bestD) {
                    bestD = d;
                    best = p;
                }
                if (served.contains(p.id()) && d < bestServedD) {
                    bestServedD = d;
                    bestServed = p;
                }
            }
            if (best == null && have == 0)
                return false;
            Plat chosen = best != null && served.contains(best.id()) ? best : bestServed;
            if (chosen == null) {
                waiting = true; // no route at this station yet: look again once there is
                return false;
            }
            if (chosen.id() != have) {
                setSign.invoke(be, chosen.id());
                be.setChanged();
                level.sendBlockUpdated(pos, state, state, 3);
            }
            settled.add(key);
            return chosen.id() != have;
        } catch (Throwable t) {
            settled.add(key);
            failed(t);
            return false;
        }
    }

    /** Platform names in number order ("2" before "10"), then as text. */
    private static int byNumber(String a, String b) {
        try {
            return Integer.compare(Integer.parseInt(a.trim()), Integer.parseInt(b.trim()));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    /**
     * Whether a board CityWorld linked needs linking again: its platforms are all CityWorld's, and either no route
     * leaves from any of them (it was blank) or none runs by the board (a test build of round 22 pointed boards on
     * unused platforms at the station's others). Anything else, a player's choice included, is left as it is.
     */
    private static boolean stale(java.util.Collection<?> ids, BlockPos pos, List<Plat> plats, Set<Long> served) {
        if (served.isEmpty())
            return false;
        boolean anyServed = false, anyNear = false;
        for (Object o : ids) {
            long id = ((Number) o).longValue();
            Plat plat = null;
            for (Plat p : plats)
                if (p.id() == id)
                    plat = p;
            if (plat == null)
                return false;
            anyServed |= served.contains(id);
            anyNear |= distance(pos.getX() + 0.5, pos.getZ() + 0.5, plat) <= REACH;
        }
        return !anyServed || !anyNear;
    }

    private static boolean warned;

    /** A board that could not be linked: said once (MTR changed under us, most likely), then quietly settled. */
    private static void failed(Throwable t) {
        if (!warned) {
            warned = true;
            CityWorldMod.LOGGER.warn("CityWorld: linking an MTR departure board or line map failed: {}", t.toString());
        }
    }

    /** Horizontal distance from a point to a platform's rail (a segment). */
    /** Platforms whose surroundings have been given their missing block entities. */
    private static final Set<Long> repaired = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Give the MTR blocks round a platform the block entities a world from before CityWorld 7.4 round 21 left them
     * without (its station drawing set the blocks only, so a board or line map had no entity to link and the client
     * drew it empty). Asking the level for a block's entity makes one where the block should have it. Once a platform,
     * when every chunk round it is loaded.
     */
    private static void repair(ServerLevel level, Plat p) {
        int r = (int) Math.ceil(REACH + 4);
        int x0 = (int) Math.floor(Math.min(p.x1(), p.x2())) - r, x1 = (int) Math.ceil(Math.max(p.x1(), p.x2())) + r;
        int z0 = (int) Math.floor(Math.min(p.z1(), p.z2())) - r, z1 = (int) Math.ceil(Math.max(p.z1(), p.z2())) + r;
        int y0 = (int) p.y1() - RISE, y1 = (int) p.y1() + RISE;
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++)
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++)
                if (level.getChunkSource().getChunkNow(cx, cz) == null)
                    return; // look again once they are all in
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        int upgraded = 0;
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++) {
                if (distance(x + 0.5, z + 0.5, p) > r)
                    continue;
                for (int y = y0; y <= y1; y++) {
                    var state = level.getBlockState(cur.set(x, y, z));
                    var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
                    if (!state.hasBlockEntity() || !"mtr".equals(id.getNamespace()))
                        continue;
                    // a station drawn before 7.4's round 22 has MTR's one-row board on CityWorld's pole: the
                    // three-row one new stations get (same footprint and pole), linked afresh below
                    if ("pids_1".equals(id.getPath()) && "pids_pole".equals(net.minecraft.core.registries.BuiltInRegistries
                            .BLOCK.getKey(level.getBlockState(cur.below()).getBlock()).getPath())
                            && state.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING)) {
                        var board = MtrBlocks.pids(state.getValue(
                                net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING));
                        if (board != null && !board.is(state.getBlock())) {
                            level.setBlock(cur, board, net.minecraft.world.level.block.Block.UPDATE_CLIENTS
                                    | net.minecraft.world.level.block.Block.UPDATE_KNOWN_SHAPE);
                            settled.remove(cur.asLong() ^ ((long) level.dimension().location().hashCode() << 1));
                            upgraded++;
                        }
                    }
                    level.getBlockEntity(cur);
                }
            }
        repaired.add(p.id());
        if (upgraded > 0)
            CityWorldMod.LOGGER.info("CityWorld: {} MTR departure board(s) upgraded to the three-row board", upgraded);
    }

    static double distance(double x, double z, Plat p) {
        double dx = p.x2() - p.x1(), dz = p.z2() - p.z1();
        double len2 = dx * dx + dz * dz;
        double t = len2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((x - p.x1()) * dx + (z - p.z1()) * dz) / len2));
        double ex = p.x1() + t * dx - x, ez = p.z1() + t * dz - z;
        return Math.sqrt(ex * ex + ez * ez);
    }
}
