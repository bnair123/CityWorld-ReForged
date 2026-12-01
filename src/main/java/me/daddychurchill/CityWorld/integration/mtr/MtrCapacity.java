package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import me.daddychurchill.CityWorld.CityWorldMod;
import net.minecraft.server.level.ServerLevel;

/** Sized in dispatches per 200 seconds, the units of MTR's game-time timetable. */
final class MtrCapacity {
    static final int CYCLE_SECONDS = 200;

    private MtrCapacity() {}

    record Point(long x, long y, long z) implements Comparable<Point> {
        @Override
        public int compareTo(Point other) {
            int byX = Long.compare(x, other.x);
            int byY = Long.compare(y, other.y);
            return byX != 0 ? byX : byY != 0 ? byY : Long.compare(z, other.z);
        }

        @Override
        public String toString() {
            return "(" + x + "," + y + "," + z + ")";
        }
    }

    record Turn(Point a, Point b) implements Comparable<Turn> {
        Turn {
            if (a.compareTo(b) > 0) {
                Point previous = a;
                a = b;
                b = previous;
            }
        }

        @Override
        public int compareTo(Turn other) {
            int first = a.compareTo(other.a);
            return first != 0 ? first : b.compareTo(other.b);
        }

        @Override
        public String toString() {
            return a + "-" + b;
        }
    }

    record Duty(double seconds, long trains, Map<Turn, Integer> turns) {}

    static final class Service {
        final long id;
        final String name;
        final boolean fast;
        final int requested;
        final Duty duty;
        final Set<Turn> bindingTurns = new TreeSet<>();
        int applied;
        String metro = "";
        String fleet = "";

        Service(long id, String name, boolean fast, int requested, int applied, Duty duty) {
            this.id = id;
            this.name = name;
            this.fast = fast;
            this.requested = requested;
            this.applied = applied;
            this.duty = duty;
        }

        void limitFleet() {
            if (duty.seconds() <= 0 || duty.trains() <= 0)
                return;
            int ceiling = fleetFrequency(duty.seconds(), duty.trains());
            if (applied > ceiling) {
                applied = ceiling;
                fleet = String.format(java.util.Locale.ROOT, "fleet %.1f s duty / %d trains (f <= %d)", duty.seconds(),
                        duty.trains(), ceiling);
            }
        }
    }

    static int fleetFrequency(double seconds, long trains) {
        return Math.max(1, (int) Math.floor(CYCLE_SECONDS * (double) trains / seconds));
    }

    record PocketLoads(Map<Turn, Integer> requested, Map<Turn, Integer> applied) {}

    static PocketLoads limitTurns(List<Service> services, double budget) {
        Map<Turn, Integer> requested = new TreeMap<>(), loads = new TreeMap<>();
        for (Service service : services)
            service.duty.turns().forEach((turn, count) -> {
                requested.merge(turn, service.requested * count, Integer::sum);
                loads.merge(turn, service.applied * count, Integer::sum);
            });
        if (budget <= 0)
            return new PocketLoads(requested, loads);

        double units = budget * CYCLE_SECONDS / 60;
        while (true) {
            Set<Turn> overloaded = new LinkedHashSet<>();
            loads.forEach((turn, load) -> {
                if (load > units + 1e-9)
                    overloaded.add(turn);
            });
            // Prefer a Local, then the highest remaining frequency. Break ties by turns saved, then depot ID.
            Comparator<Service> order = Comparator.comparing((Service s) -> s.fast)
                    .thenComparingInt(s -> -s.applied)
                    .thenComparingInt(s -> -turnsAt(s, overloaded))
                    .thenComparingLong(s -> s.id);
            Service next = services.stream().filter(s -> s.applied > 1 && turnsAt(s, overloaded) > 0)
                    .min(order).orElse(null);
            if (next == null)
                return new PocketLoads(requested, loads);
            next.applied--;
            next.duty.turns().forEach((turn, count) -> {
                if (overloaded.contains(turn))
                    next.bindingTurns.add(turn);
                loads.merge(turn, -count, Integer::sum);
            });
        }
    }

    private static int turnsAt(Service service, Set<Turn> overloaded) {
        int turns = 0;
        for (Turn turn : overloaded)
            turns += service.duty.turns().getOrDefault(turn, 0);
        return turns;
    }

    record SidingDuty(long milliseconds, long trains, Map<Turn, Integer> turns) {}

    /**
     * Read planner data from the same live simulator as MtrDump. The client listing does not expose the journey
     * time (the value Siding.addDeparture uses to book a vehicle) or the siding's stitched main path.
     * Called inside the listing callback, like the other MTR reads.
     */
    static final class Read {
        private static boolean failed;
        private static Field area, routeIds, routeMap, durations;
        private static Field outbound, main, inbound;
        private static Method journeyTime, sidingMaxVehicles, opposite, first, second, x, y, z;
        private static Method id;

        final Map<Long, List<SidingDuty>> depots = new HashMap<>();
        final Map<Long, List<?>> published = new HashMap<>();

        static Read of(ServerLevel level, boolean readTurns) {
            Read result = new Read();
            if (failed || !MtrDump.init())
                return result;
            try {
                init();
                Object engine = MtrDump.main.get(null);
                if (engine == null)
                    return result;
                String key = level.dimension().location().toString().replace(':', '/');
                for (Object sim : (List<?>) MtrDump.simulators.get(engine)) {
                    if (!key.equals(String.valueOf(MtrDump.dimension.get(sim)).replace(':', '/')))
                        continue;
                    for (Object siding : (Collection<?>) MtrDump.sidings.get(sim)) {
                        Object depot = area.get(siding);
                        if (depot == null || ((List<?>) routeIds.get(depot)).isEmpty())
                            continue;
                        long millis = (long) journeyTime.invoke(siding);
                        Map<Turn, Integer> turns = readTurns && millis > 0 ? turns(siding) : Map.of();
                        result.depots.computeIfAbsent((long) id.invoke(depot), ignored -> new ArrayList<>())
                                .add(new SidingDuty(millis, (long) sidingMaxVehicles.invoke(siding), turns));
                    }
                    for (Object route : ((Map<?, ?>) routeMap.get(sim)).values())
                        result.published.put((long) id.invoke(route), (List<?>) durations.get(route));
                    break;
                }
                return result;
            } catch (ReflectiveOperationException | RuntimeException e) {
                failed = true;
                CityWorldMod.LOGGER.warn("CityWorld: could not read MTR's generated duties: {}", e.toString());
                return new Read();
            }
        }

        private static void init() throws ReflectiveOperationException {
            if (journeyTime != null)
                return;
            String prefix = "org.mtr.core.data.";
            Class<?> siding = Class.forName(prefix + "Siding");
            Class<?> depot = Class.forName("org.mtr.core.generated.data.DepotSchema");
            Class<?> rail = Class.forName(prefix + "SavedRailBase");
            Class<?> path = Class.forName(prefix + "PathData");
            Class<?> point = Class.forName(prefix + "Position");
            Class<?> route = Class.forName(prefix + "Route");
            area = field(rail, "area");
            routeIds = field(depot, "routeIds");
            routeMap = Class.forName(prefix + "Data").getField("routeIdMap");
            durations = route.getField("durations");
            id = MtrDump.depotId;
            outbound = field(siding, "pathSidingToMainRoute");
            main = field(siding, "pathMainRoute");
            inbound = field(siding, "pathMainRouteToSiding");
            sidingMaxVehicles = siding.getMethod("getMaxVehicles");
            opposite = path.getMethod("isOppositeRail", path);
            first = path.getMethod("getOrderedPosition1");
            second = path.getMethod("getOrderedPosition2");
            x = point.getMethod("getX");
            y = point.getMethod("getY");
            z = point.getMethod("getZ");
            journeyTime = siding.getDeclaredMethod("getJourneyTime");
            journeyTime.setAccessible(true);
        }

        private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }

        private static Map<Turn, Integer> turns(Object siding) throws ReflectiveOperationException {
            Map<Turn, Integer> turns = new HashMap<>();
            Object previous = null;
            for (Field leg : List.of(outbound, main, inbound))
                for (Object segment : (List<?>) leg.get(siding)) {
                    if (previous != null && (boolean) opposite.invoke(previous, segment)) {
                        Turn key = new Turn(point(first.invoke(segment)), point(second.invoke(segment)));
                        turns.merge(key, 1, Integer::sum);
                    }
                    previous = segment;
                }
            return turns;
        }

        private static Point point(Object position) throws ReflectiveOperationException {
            return new Point(((Number) x.invoke(position)).longValue(), ((Number) y.invoke(position)).longValue(),
                    ((Number) z.invoke(position)).longValue());
        }

        Duty duty(long id, Duty fallback) {
            List<SidingDuty> sidings = depots.getOrDefault(id, List.of());
            List<SidingDuty> generated = sidings.stream().filter(s -> s.milliseconds() > 0).toList();
            if (generated.isEmpty())
                return fallback;
            // Use the longest journey and highest turn count on each rail, so any siding can take a departure.
            double seconds = 0;
            long trains = 0;
            boolean unlimited = false;
            Map<Turn, Integer> turns = new HashMap<>();
            for (SidingDuty siding : generated) {
                seconds = Math.max(seconds, siding.milliseconds() / 1000.0);
                trains += siding.trains();
                unlimited |= siding.trains() == 0; // MTR's unlimited mode
                siding.turns().forEach((turn, count) -> turns.merge(turn, count, Math::max));
            }
            return new Duty(seconds, unlimited ? 0 : trains, turns);
        }
    }
}
