package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import me.daddychurchill.CityWorld.CityWorldMod;
import net.minecraft.server.level.ServerLevel;

/**
 * Whether a train can get from one MTR platform or siding to another, read off MTR's own rails before a route is sent
 * (7.4 round 29). MTR works out a depot's path on the server thread, and where there is none it searches the whole
 * network, once a siding, before it gives up: minutes in which no train in the world moves. So a hop is checked here
 * first, with the rules MTR's siding path finder follows: from a node a train takes a rail whose leaving angle there is
 * its heading and whose speed that way is above 0, and arrives at the far node heading against the rail's angle there;
 * it reverses only on a platform or siding it stops at (MTR pads both ends of those). The search stays in a box round
 * the two ends and gives up (answering "don't know") past a bound, so it is cheap; a "don't know" sends the route as
 * before. Run on the server thread, where MTR's simulation runs (its own tick, so its maps are not changing under us).
 */
final class MtrPaths {
    private MtrPaths() {
    }

    /** How far past the two ends' box a path may wander, in blocks; and the most states looked at. */
    private static final int MARGIN = 3000, MOST_STATES = 400_000;

    private static boolean failed;
    private static Field main, simulators, dimension, positionsToRail, x, y, z;
    private static Method startAngle, speedFrom, canTurnBack;
    private static Constructor<?> position;

    private static synchronized boolean init() {
        if (failed)
            return false;
        if (position != null)
            return true;
        try {
            ClassLoader cl = MtrPaths.class.getClassLoader();
            Class<?> mtr = Class.forName("org.mtr.MTR", false, cl);
            Class<?> mainClass = Class.forName("org.mtr.core.Main", false, cl);
            Class<?> simulator = Class.forName("org.mtr.core.simulation.Simulator", false, cl);
            Class<?> data = Class.forName("org.mtr.core.data.Data", false, cl);
            Class<?> rail = Class.forName("org.mtr.core.data.Rail", false, cl);
            Class<?> pos = Class.forName("org.mtr.core.data.Position", false, cl);
            Class<?> posSchema = Class.forName("org.mtr.core.generated.data.PositionSchema", false, cl);
            main = mtr.getDeclaredField("main");
            main.setAccessible(true);
            simulators = mainClass.getDeclaredField("simulators");
            simulators.setAccessible(true);
            dimension = simulator.getField("dimension");
            positionsToRail = data.getField("positionsToRail");
            x = posSchema.getDeclaredField("x");
            y = posSchema.getDeclaredField("y");
            z = posSchema.getDeclaredField("z");
            x.setAccessible(true);
            y.setAccessible(true);
            z.setAccessible(true);
            startAngle = rail.getMethod("getStartAngle", pos);
            speedFrom = rail.getMethod("getSpeedLimitMetersPerMillisecond", pos);
            canTurnBack = rail.getMethod("canTurnBack");
            position = pos.getConstructor(long.class, long.class, long.class);
            return true;
        } catch (Throwable t) {
            failed = true;
            CityWorldMod.LOGGER.warn("CityWorld: can't read MTR's rails to check routes ({}); routes are sent unchecked",
                    t.toString());
            return false;
        }
    }

    /** MTR's rails in this level, node to (far node to rail); null when they can't be read. */
    static Map<?, ?> graph(ServerLevel level) {
        if (!init())
            return null;
        try {
            Object m = main.get(null);
            if (m == null)
                return null;
            String want = level.dimension().location().toString().replace(':', '/');
            for (Object s : (List<?>) simulators.get(m))
                if (want.equals(String.valueOf(dimension.get(s)).replace(':', '/')))
                    return (Map<?, ?>) positionsToRail.get(s);
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: can't read MTR's rails: {}", t.toString());
        }
        return null;
    }

    private record State(Object node, int heading) {
    }

    private static Object node(JsonObject p) throws Exception {
        return position.newInstance(p.get("x").getAsLong(), p.get("y").getAsLong(), p.get("z").getAsLong());
    }

    /**
     * Whether a train stopped at {@code from} (a platform or siding, MTR's JSON) can reach {@code to}: TRUE, FALSE, or
     * null when the search was cut off or failed (don't know).
     */
    static Boolean reaches(Map<?, ?> graph, JsonObject from, JsonObject to) {
        if (from == to)
            return Boolean.TRUE;
        try {
            Object a1 = node(from.getAsJsonObject("position1")), a2 = node(from.getAsJsonObject("position2"));
            Object b1 = node(to.getAsJsonObject("position1")), b2 = node(to.getAsJsonObject("position2"));
            long minX = Long.MAX_VALUE, maxX = Long.MIN_VALUE, minZ = Long.MAX_VALUE, maxZ = Long.MIN_VALUE;
            for (Object n : new Object[] { a1, a2, b1, b2 }) {
                long nx = x.getLong(n), nz = z.getLong(n);
                minX = Math.min(minX, nx);
                maxX = Math.max(maxX, nx);
                minZ = Math.min(minZ, nz);
                maxZ = Math.max(maxZ, nz);
            }
            minX -= MARGIN;
            maxX += MARGIN;
            minZ -= MARGIN;
            maxZ += MARGIN;
            Set<State> seen = new HashSet<>();
            ArrayDeque<State> queue = new ArrayDeque<>();
            // a stopped train may leave either end, either way along any rail from it
            for (Object a : new Object[] { a1, a2 }) {
                Map<?, ?> out = (Map<?, ?>) graph.get(a);
                if (out == null)
                    continue;
                for (Object r : out.values()) {
                    State s = new State(a, ((Enum<?>) startAngle.invoke(r, a)).ordinal());
                    if (seen.add(s))
                        queue.add(s);
                }
            }
            boolean cut = false;
            while (!queue.isEmpty()) {
                State s = queue.poll();
                if (s.node().equals(b1) || s.node().equals(b2))
                    return Boolean.TRUE;
                if (seen.size() > MOST_STATES) {
                    cut = true;
                    break;
                }
                Map<?, ?> out = (Map<?, ?>) graph.get(s.node());
                if (out == null)
                    continue;
                for (Map.Entry<?, ?> e : out.entrySet()) {
                    Object far = e.getKey(), r = e.getValue();
                    // on, or reversing onto, a turn-back rail (a bypass station's pocket): as MTR's siding path finder
                    if (((Enum<?>) startAngle.invoke(r, s.node())).ordinal() != s.heading()
                            && !(boolean) canTurnBack.invoke(r)
                            || (double) speedFrom.invoke(r, s.node()) <= 0)
                        continue;
                    long fx = x.getLong(far), fz = z.getLong(far);
                    if (fx < minX || fx > maxX || fz < minZ || fz > maxZ) {
                        cut = true; // left the box: a path round may exist, but not one worth a train
                        continue;
                    }
                    State next = new State(far, (((Enum<?>) startAngle.invoke(r, far)).ordinal() + 8) % 16);
                    if (seen.add(next))
                        queue.add(next);
                }
            }
            return cut && seen.size() > MOST_STATES ? null : Boolean.FALSE;
        } catch (Throwable t) {
            CityWorldMod.LOGGER.warn("CityWorld: route check failed: {}", t.toString());
            return null;
        }
    }
}
