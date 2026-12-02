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
import java.util.function.Consumer;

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

    // Zero trains denotes MTR's unlimited mode. A negative number denotes no schedulable siding.
    record Duty(double seconds, long trains, Map<Turn, Integer> turns) {
        Duty {
            turns = Map.copyOf(turns);
        }
    }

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
        String fleetShortfall = "";
        /** Departures set elsewhere (a clock-face timetable): counted on the pockets, never trimmed. */
        boolean fixed;

        Service(long id, String name, boolean fast, int requested, int applied, Duty duty) {
            this.id = id;
            this.name = name;
            this.fast = fast;
            this.requested = requested;
            this.applied = applied;
            this.duty = duty;
        }

        void limitFleet() {
            if (fixed || duty.trains() == 0 || duty.seconds() <= 0 && duty.trains() > 0)
                return;
            int ceiling = fleetFrequency(duty.seconds(), duty.trains());
            if (duty.trains() < 0)
                fleetShortfall = "no scheduled siding at f=1";
            else if (duty.seconds() > CYCLE_SECONDS * (double) duty.trains())
                fleetShortfall = String.format(java.util.Locale.ROOT,
                        "fleet still needs more than %d trains at f=1 (%.1f s duty)", duty.trains(), duty.seconds());
            if (applied > ceiling) {
                applied = ceiling;
                fleet = String.format(java.util.Locale.ROOT, "fleet %.1f s duty / %d trains (f <= %d)", duty.seconds(),
                        duty.trains(), ceiling);
            }
        }
    }

    static int fleetFrequency(double seconds, long trains) {
        return trains < 0 ? 1 : Math.max(1, (int) Math.floor(CYCLE_SECONDS * (double) trains / seconds));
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
            Service next = services.stream().filter(s -> !s.fixed && s.applied > 1 && turnsAt(s, overloaded) > 0)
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

    record Generation(long millis, String status, boolean running) {}

    record YardLeg(long platform, Map<Turn, Integer> turns) {}

    record SidingDuty(long milliseconds, long trains, Map<Turn, Integer> turns) {}

    @FunctionalInterface
    interface SimulatorAction {
        void run(Object simulator) throws ReflectiveOperationException;
    }

    /** Queue work on the owner of MTR's mutable state, including with threaded simulation enabled. */
    static void onSimulator(ServerLevel level, SimulatorAction action, Consumer<Exception> failed)
            throws ReflectiveOperationException {
        if (!MtrDump.init())
            throw new IllegalStateException("MTR reflection is unavailable");
        Object engine = MtrDump.main.get(null);
        String key = level.dimension().location().toString().replace(':', '/');
        if (engine != null)
            for (Object sim : (List<?>) MtrDump.simulators.get(engine))
                if (key.equals(String.valueOf(MtrDump.dimension.get(sim)).replace(':', '/'))) {
                    sim.getClass().getMethod("run", Runnable.class).invoke(sim, (Runnable) () -> {
                        try {
                            action.run(sim);
                        } catch (ReflectiveOperationException | RuntimeException e) {
                            failed.accept(e);
                        }
                    });
                    return;
                }
        throw new IllegalStateException("MTR simulator unavailable for " + key);
    }

    /** A snapshot of generated duties and any known yard legs, with no live MTR objects. */
    record Read(Map<Long, List<SidingDuty>> depots, Map<Long, List<Long>> published,
            Map<Long, Generation> generations, Map<Long, YardLeg> outboundYards, Map<Long, YardLeg> inboundYards) {

        static final Read EMPTY = new Read(Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        private static Field area, routeIds, routeMap, durations, generationCallback;
        private static Field outbound, main, inbound;
        private static Method journeyTime, sidingMaxVehicles, sidingManual, opposite, first, second, x, y, z;
        private static Method id, platformId, lastGeneratedMillis;

        static Read capture(Object sim, boolean readTurns) throws ReflectiveOperationException {
            init();
            Map<Long, List<SidingDuty>> depots = new HashMap<>();
            Map<Long, List<Long>> published = new HashMap<>();
            Map<Long, Generation> generations = new HashMap<>();
            Map<Long, YardLeg> outboundYards = new HashMap<>(), inboundYards = new HashMap<>();
            for (Object depot : (Collection<?>) MtrDump.depots.get(sim))
                generations.put((long) id.invoke(depot), generation(depot));
            for (Object siding : (Collection<?>) MtrDump.sidings.get(sim)) {
                Object depot = area.get(siding);
                if (depot == null || ((List<?>) routeIds.get(depot)).isEmpty())
                    continue;
                var sidings = depots.computeIfAbsent((long) id.invoke(depot), ignored -> new ArrayList<>());
                if ((boolean) sidingManual.invoke(siding))
                    continue;
                long millis = (long) journeyTime.invoke(siding);
                Map<Turn, Integer> dutyTurns = Map.of();
                if (readTurns) {
                    List<?> out = (List<?>) outbound.get(siding), run = (List<?>) main.get(siding),
                            back = (List<?>) inbound.get(siding);
                    if (millis > 0)
                        dutyTurns = turns(out, run, back);
                    long sidingId = (long) id.invoke(siding);
                    if (!out.isEmpty())
                        outboundYards.put(sidingId, new YardLeg((long) platformId.invoke(out.getLast()),
                                turns(out, run.isEmpty() ? List.of() : run.subList(0, 1))));
                    if (!back.isEmpty()) {
                        long platform = (long) platformId.invoke(back.getFirst());
                        // MTR removes the duplicate platform at the join when it stitches the return leg.
                        if (platform == 0 && millis > 0 && !run.isEmpty())
                            platform = (long) platformId.invoke(run.getLast());
                        inboundYards.put(sidingId, new YardLeg(platform,
                                turns(run.isEmpty() ? List.of() : run.subList(run.size() - 1, run.size()), back)));
                    }
                }
                sidings.add(new SidingDuty(millis, (long) sidingMaxVehicles.invoke(siding), dutyTurns));
            }
            for (Object route : ((Map<?, ?>) routeMap.get(sim)).values()) {
                List<Long> times = new ArrayList<>();
                for (Object duration : (List<?>) durations.get(route))
                    times.add(((Number) duration).longValue());
                published.put((long) id.invoke(route), List.copyOf(times));
            }
            depots.replaceAll((id, duties) -> List.copyOf(duties));
            return new Read(Map.copyOf(depots), Map.copyOf(published), Map.copyOf(generations),
                    Map.copyOf(outboundYards), Map.copyOf(inboundYards));
        }

        static Generation generation(Object depot) throws ReflectiveOperationException {
            return new Generation((long) lastGeneratedMillis.invoke(depot), MtrDump.depotStatus.invoke(depot).toString(),
                    generationCallback.get(depot) != null);
        }

        private static synchronized void init() throws ReflectiveOperationException {
            if (journeyTime != null)
                return;
            String prefix = "org.mtr.core.data.";
            Class<?> siding = Class.forName(prefix + "Siding");
            Class<?> depot = Class.forName(prefix + "Depot");
            Class<?> rail = Class.forName(prefix + "SavedRailBase");
            Class<?> path = Class.forName(prefix + "PathData");
            Class<?> point = Class.forName(prefix + "Position");
            Class<?> route = Class.forName(prefix + "Route");
            area = field(rail, "area");
            routeIds = field(depot.getSuperclass(), "routeIds");
            generationCallback = field(depot, "onGenerationComplete");
            lastGeneratedMillis = depot.getMethod("getLastGeneratedMillis");
            routeMap = Class.forName(prefix + "Data").getField("routeIdMap");
            durations = route.getField("durations");
            id = MtrDump.depotId;
            outbound = field(siding, "pathSidingToMainRoute");
            main = field(siding, "pathMainRoute");
            inbound = field(siding, "pathMainRouteToSiding");
            sidingMaxVehicles = siding.getMethod("getMaxVehicles");
            sidingManual = siding.getMethod("getIsManual");
            platformId = path.getMethod("getSavedRailBaseId");
            opposite = path.getMethod("isOppositeRail", path);
            first = path.getMethod("getOrderedPosition1");
            second = path.getMethod("getOrderedPosition2");
            x = point.getMethod("getX");
            y = point.getMethod("getY");
            z = point.getMethod("getZ");
            Method method = siding.getDeclaredMethod("getJourneyTime");
            method.setAccessible(true);
            journeyTime = method;
        }

        private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }

        private static Map<Turn, Integer> turns(List<?>... legs) throws ReflectiveOperationException {
            Map<Turn, Integer> turns = new HashMap<>();
            Object previous = null;
            for (List<?> leg : legs)
                for (Object segment : leg) {
                    if (previous != null && (boolean) opposite.invoke(previous, segment)) {
                        Turn key = new Turn(point(first.invoke(segment)), point(second.invoke(segment)));
                        turns.merge(key, 1, Integer::sum);
                    }
                    previous = segment;
                }
            return Map.copyOf(turns);
        }

        private static Point point(Object position) throws ReflectiveOperationException {
            return new Point(((Number) x.invoke(position)).longValue(), ((Number) y.invoke(position)).longValue(),
                    ((Number) z.invoke(position)).longValue());
        }

        Duty duty(long id) {
            List<SidingDuty> sidings = depots.get(id);
            if (sidings == null)
                return null;
            if (sidings.isEmpty())
                return new Duty(0, -1, Map.of());
            List<SidingDuty> generated = sidings.stream().filter(s -> s.milliseconds() > 0).toList();
            if (generated.isEmpty())
                return null;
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
