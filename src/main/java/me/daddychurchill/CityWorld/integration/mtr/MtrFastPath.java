package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import me.daddychurchill.CityWorld.CityWorldMod;

/**
 * A depot's path for MTR, found by a shortest-time search instead of MTR's own (7.4 round 33).
 * <p>
 * MTR 4.1 works out where a depot's trains run (siding, each platform of its routes, siding) with
 * {@code org.mtr.core.path.PathFinder}: a depth-first search meant to head for the goal, but its "towards the goal" score
 * is a whole-number division of blocks gained by milliseconds taken, which is 0 for every rail (trains cover well under a
 * block a millisecond). So it is a blind depth-first search in hash order, and it adds up the whole path so far at every
 * step. Where trains may turn back at most stations (round 32's bypass stations: 630 turn-back points on BypassCity) it
 * wanders the whole network thousands of rails deep. BypassCity's depots found no path in over an hour of play, with the
 * server about 20 s behind every 35 s. A replay of MTR's search on that save found none of Ravenridge Depot's nine hops
 * in 300,000 steps; without the turn-back rails most finish in under 120,000.
 * <p>
 * This answers a {@code SidingPathFinder}'s {@code findPath()} in one call with Dijkstra over the same moves
 * ({@code getConnections}: the same rail rules, turn-backs and speeds), each costing {@code duration + waitingTime} as in
 * MTR's search, ties going to the fewer moves as MTR's search keeps them. Its answer is the path MTR's search would end
 * with, had it finished. Anything unexpected (another MTR, a reflection failure, a search past {@link #MOST_STATES})
 * hands the call back to MTR's own search. Off with {@code -Dcityworld.mtrFastPath=false}. Runs inside MTR's tick, on
 * whichever thread MTR runs its simulation.
 */
public final class MtrFastPath {
    private MtrFastPath() {
    }

    private static final String SIDING_PATH_FINDER = "org.mtr.core.path.SidingPathFinder";
    /** The most nodes settled for one hop before the hop is handed back to MTR's own search. */
    private static final int MOST_STATES = 3_000_000;
    private static final boolean ON = !"false".equalsIgnoreCase(System.getProperty("cityworld.mtrFastPath"));

    private static volatile boolean failed;
    private static volatile boolean announced;
    /**
     * Bench-only steering (the element bench's twin pockets): for a hop leaving the saved rail (platform or siding) with
     * this id, a move over one of these rails ({@link #steerKey}) costs {@link #STEER_PENALTY} more, so the search takes
     * another way when there is one. Empty, as it always is outside the bench: no hop is touched.
     */
    private static volatile Map<Long, Set<String>> steering = Map.of();
    public static final long STEER_PENALTY = 3_600_000;
    private static volatile boolean steerFailed;
    private static Field startSavedRail;
    private static Method savedRailId, nodePosition, getX, getY, getZ;
    private static Field completed, startNode, endNode, data;
    private static Method getConnections, node, duration, waitingTime, routeId;

    private static synchronized boolean init(Object finder) {
        if (getConnections != null)
            return true;
        if (failed)
            return false;
        try {
            Class<?> pf = finder.getClass().getSuperclass(); // org.mtr.core.path.PathFinder
            completed = field(pf, "completed");
            startNode = field(pf, "startNode");
            endNode = field(pf, "endNode");
            data = field(pf, "data");
            Class<?> cd = Class.forName(pf.getName() + "$ConnectionDetails", false, pf.getClassLoader());
            node = accessor(cd, "node");
            duration = accessor(cd, "duration");
            waitingTime = accessor(cd, "waitingTime");
            routeId = accessor(cd, "routeId");
            Method m = pf.getDeclaredMethod("getConnections", long.class, Object.class, Long.class);
            m.setAccessible(true);
            getConnections = m;
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail("MTR's path finder is not the one this was written for", e);
            return false;
        }
    }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method accessor(Class<?> c, String name) throws NoSuchMethodException {
        Method m = c.getDeclaredMethod(name);
        m.setAccessible(true);
        return m;
    }

    private static void fail(String why, Throwable e) {
        failed = true;
        CityWorldMod.LOGGER.warn("CityWorld: {}; MTR finds depot paths its own way again: {}", why, e.toString());
    }

    /** A node reached: the move that reached it, the step before, the time so far and the moves so far. */
    private record Step(Object node, Object move, Step before, long time, int moves) {
    }

    /**
     * {@code PathFinder.findPath()} for a siding path finder, answered in full: the path, or MTR's empty list when there
     * is none. {@code null} leaves the call to MTR (not a siding path finder, already answered, switched off, failed).
     */
    public static Object find(Object finder) {
        if (!ON || failed || !SIDING_PATH_FINDER.equals(finder.getClass().getName()) || !init(finder))
            return null;
        try {
            if (completed.getBoolean(finder))
                return null; // answered before: MTR returns its data
            List<Object> path = search(finder, startNode.get(finder), endNode.get(finder), avoided(finder));
            if (path == null)
                return null;
            @SuppressWarnings("unchecked")
            List<Object> out = (List<Object>) data.get(finder);
            out.clear();
            out.addAll(path);
            completed.setBoolean(finder, true);
            if (!announced) {
                announced = true;
                CityWorldMod.LOGGER.info("CityWorld: MTR's depot paths are found by CityWorld's shortest-time search "
                        + "(-Dcityworld.mtrFastPath=false for MTR's own)");
            }
            return out;
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail("a depot path could not be worked out", e);
            return null;
        }
    }

    /** The moves from start to end, the quickest (then the fewest); empty when there is none; null past the bound. */
    private static List<Object> search(Object finder, Object start, Object end, Set<String> avoid)
            throws ReflectiveOperationException {
        PriorityQueue<Step> open = new PriorityQueue<>((a, b) -> a.time != b.time ? Long.compare(a.time, b.time)
                : Integer.compare(a.moves, b.moves));
        Map<Object, long[]> best = new HashMap<>();
        open.add(new Step(start, null, null, 0, 0));
        best.put(start, new long[] { 0, 0 });
        int settled = 0;
        while (!open.isEmpty()) {
            Step s = open.poll();
            long[] b = best.get(s.node);
            if (b != null && (s.time > b[0] || s.time == b[0] && s.moves > b[1]))
                continue; // reached sooner since
            if (s.move != null && s.node.equals(end) && s.time > 0) {
                List<Object> path = new ArrayList<>(s.moves);
                for (Step t = s; t.move != null; t = t.before)
                    path.add(t.move);
                Collections.reverse(path);
                return path;
            }
            if (++settled > MOST_STATES)
                return null;
            Long route = s.move == null ? null : (Long) routeId.invoke(s.move);
            for (Object move : (Iterable<?>) getConnections.invoke(finder, s.time, s.node, route)) {
                long d = (Long) duration.invoke(move);
                if (d == 0)
                    continue; // MTR's search takes no move that takes no time
                long t = s.time + d + (Long) waitingTime.invoke(move);
                Object n = node.invoke(move);
                if (avoid != null && avoid.contains(steerKey(s.node, n)))
                    t += STEER_PENALTY;
                long[] nb = best.get(n);
                if (nb != null && (t > nb[0] || t == nb[0] && s.moves + 1 >= nb[1]))
                    continue;
                best.put(n, new long[] { t, s.moves + 1 });
                open.add(new Step(n, move, s, t, s.moves + 1));
            }
        }
        return List.of();
    }

    /** Whether CityWorld answers depot path searches (steering needs it). */
    public static boolean on() {
        return ON && !failed;
    }

    /** Replaces the bench's steering: saved rail id of a hop's start, to the rails ({@link #steerKey}) it avoids. */
    public static void steer(Map<Long, Set<String>> avoid) {
        steering = Map.copyOf(avoid);
    }

    /** A rail's key for steering: its two end blocks, either way round. */
    public static String steerKey(long x1, long y1, long z1, long x2, long y2, long z2) {
        String a = x1 + "," + y1 + "," + z1, b = x2 + "," + y2 + "," + z2;
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    private static String steerKey(Object from, Object to) throws ReflectiveOperationException {
        Object a = nodePosition.invoke(from), b = nodePosition.invoke(to);
        return steerKey((Long) getX.invoke(a), (Long) getY.invoke(a), (Long) getZ.invoke(a), (Long) getX.invoke(b),
                (Long) getY.invoke(b), (Long) getZ.invoke(b));
    }

    /** The rails this hop avoids, or null: no steering (always, outside the bench), or steering that cannot be read. */
    private static Set<String> avoided(Object finder) {
        Map<Long, Set<String>> rules = steering;
        if (rules.isEmpty() || steerFailed)
            return null;
        try {
            if (startSavedRail == null) {
                startSavedRail = finder.getClass().getField("startSavedRail");
                Object node = startNode.get(finder);
                nodePosition = node.getClass().getMethod("position");
                Class<?> position = nodePosition.getReturnType();
                getX = position.getMethod("getX");
                getY = position.getMethod("getY");
                getZ = position.getMethod("getZ");
            }
            Object rail = startSavedRail.get(finder);
            if (savedRailId == null)
                savedRailId = rail.getClass().getMethod("getId");
            return rules.get((Long) savedRailId.invoke(rail));
        } catch (ReflectiveOperationException | RuntimeException e) {
            steerFailed = true;
            CityWorldMod.LOGGER.warn("CityWorld: bench steering is off, MTR's path finder could not be read: {}", e.toString());
            return null;
        }
    }
}
