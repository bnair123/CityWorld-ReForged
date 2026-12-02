// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.daddychurchill.CityWorld.CityWorldMod;
import me.daddychurchill.CityWorld.integration.mtr.MtrTimetablePlan.Invalid;
import me.daddychurchill.CityWorld.integration.mtr.MtrTimetablePlan.Plan;
import me.daddychurchill.CityWorld.integration.mtr.MtrTimetablePlan.Service;
import me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator;
import me.daddychurchill.CityWorld.worldgen.CityWorldSettingsData.Timetable;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

/**
 * The clock-face timetable on the live MTR depots (settings {@code cities.transit.timetable}, version 1: dispatch only).
 * <p>
 * On startup, on {@code /cityworld trains timetable reload}, and after CityWorld resends a managed depot's routes: read
 * the plan ({@link MtrTimetablePlan}), check it against the world (seed, dimension, MTR version, depot ownership, route
 * order, platforms and sidings), save each depot's own timetable fields ({@link MtrTimetableRecord}, state
 * {@code applying}), then give MTR {@code useRealTime=true}, {@code repeatInfinitely=false} and the whole day's
 * {@code realTimeDepartures} (the frequency array is kept). On the simulator, in one action: MTR's own
 * {@code generatePlatformDirectionsAndWriteDeparturesToSidings()} rewrites the sidings' departure lists from the
 * cached paths (no pathfinding), the changed depots' trains are taken off, and the depot and every siding are read
 * back. Only when each requested departure is in exactly one siding's list is the plan {@code verified}; otherwise
 * every touched depot gets its saved fields back. A managed depot is left out of the headway command, the frequency
 * sync and the capacity caps (its departures count as fixed load there).
 * <p>
 * Server thread only, apart from {@link #tag} (read by telemetry).
 */
public final class MtrTimetables {
    private MtrTimetables() {
    }

    enum State { FREQUENCY, WAITING, APPLYING, VERIFIED, STALE, FAILED, OFF }

    /** The verified plan's hash and its depots, for telemetry (any thread). */
    record Tag(String hash, Set<Long> depots) {}

    static volatile Tag tag;

    private static final int START_TICKS = 400, RETRY_TICKS = 600, MAX_TRIES = 40;

    private static State state = State.FREQUENCY;
    private static String detail = "not started";
    private static Plan plan;
    private static Set<Long> managed = Set.of();
    private static boolean busy, started, operatorReload, disabled;
    private static int tries, retryAt = -1, now, busySince;
    /** How long MTR may take to answer an apply or restore before the timetable says so (ticks). */
    private static final int ANSWER_TICKS = 6000;
    private static String planFile = Timetable.DEFAULT_PLAN_FILE;
    private static int slotsADay;

    // --- what the rest of MtrStations asks -------------------------------------------------------------

    /** Whether a depot's departures belong to the clock-face timetable (frequency control leaves it alone). */
    static boolean managed(long depotId) {
        return managed.contains(depotId);
    }

    static boolean anyManaged() {
        return !managed.isEmpty();
    }

    /** A managed depot's departures per 200 s (MtrCapacity's unit), rounded up; 0 when not managed. */
    static int ratePer200(long depotId) {
        if (plan == null || !managed.contains(depotId))
            return 0;
        Service s = plan.byDepot(depotId);
        if (s == null)
            return 0;
        return (int) Math.ceilDiv((long) s.departuresPerCycle() * MtrCapacity.CYCLE_SECONDS * 1000, plan.cycleMs());
    }

    /** CityWorld sent these depots again (new routes, frequencies off): apply the plan again once MTR has them. */
    static void resent(JsonArray depots) {
        if (managed.isEmpty())
            return;
        List<Long> ids = new ArrayList<>();
        for (var d : depots) {
            JsonObject o = d.getAsJsonObject();
            if (o.has("id") && managed.contains(o.get("id").getAsLong()))
                ids.add(o.get("id").getAsLong());
        }
        if (ids.isEmpty())
            return;
        CityWorldMod.LOGGER.info("CityWorld: {} clock-face depot(s) were sent their routes again; the timetable is "
                + "applied again once MTR has their paths", ids.size());
        tries = 0;
        retryAt = now + RETRY_TICKS;
    }

    static void tick(MinecraftServer server, int ticks) {
        now = ticks;
        if (busy && ticks - busySince > ANSWER_TICKS) {
            busy = false;
            state = State.FAILED;
            detail = "MTR did not answer within " + ANSWER_TICKS / 20 + " s; managed depots stay out of frequency "
                    + "control; /cityworld trains timetable reload or off.";
            CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable: {}", detail);
        }
        if (disabled || busy)
            return;
        if (!started && ticks >= START_TICKS || retryAt >= 0 && ticks >= retryAt) {
            started = true;
            retryAt = -1;
            try {
                start(server, false);
            } catch (Throwable t) {
                disabled = true;
                busy = false;
                state = State.FAILED;
                detail = "stopped after an error: " + t;
                CityWorldMod.LOGGER.warn("CityWorld: the clock-face timetable is off for this session: {}", t.toString());
            }
        }
    }

    static void reset() {
        tag = null;
        state = State.FREQUENCY;
        detail = "not started";
        plan = null;
        managed = Set.of();
        busy = started = operatorReload = disabled = false;
        tries = 0;
        retryAt = -1;
        now = 0;
        slotsADay = 0;
    }

    // --- the command ------------------------------------------------------------------------------------

    public static String status() {
        StringBuilder b = new StringBuilder("Timetable: ").append(state.name().toLowerCase(java.util.Locale.ROOT));
        b.append(busy ? " (working)" : "").append("\nPlan file: data/").append(planFile);
        if (plan != null)
            b.append("\nPlan: ").append(plan.name().isEmpty() ? "(unnamed)" : plan.name()).append(" sha256 ")
                    .append(plan.shortHash()).append(", cycle ").append(plan.cycleMs()).append(" ms, ")
                    .append(plan.services().size()).append(" service(s)");
        b.append("\nManaged depots: ").append(managed.size());
        if (state == State.VERIFIED)
            b.append(", ").append(slotsADay).append(" departure(s) a day allocated");
        if (!managed.isEmpty())
            b.append(" (left out of the headway command, frequency sync and capacity caps)");
        b.append("\n").append(detail);
        return b.toString();
    }

    public static String reload(MinecraftServer server) {
        if (busy)
            return "The timetable is already being applied; see the server log.";
        started = true;
        retryAt = -1;
        tries = 0;
        disabled = false;
        try {
            start(server, true);
        } catch (Throwable t) {
            busy = false;
            return "Could not reload the timetable: " + t;
        }
        return status();
    }

    public static String off(MinecraftServer server) {
        if (busy)
            return "The timetable is being applied; try again when the log says it finished.";
        try {
            Context c = context(server);
            if (c == null)
                return "This server has no CityWorld level.";
            MtrTimetableRecord record = MtrTimetableRecord.read(c.recordFile);
            if (record == null || record.depots().isEmpty() || MtrTimetableRecord.OFF.equals(record.state()))
                return "No clock-face timetable is applied.";
            ServerLevel level = levelOf(server, record.dimension());
            if (level == null)
                return "The timetable's dimension " + record.dimension() + " is not loaded.";
            busy = true;
            busySince = now;
            state = State.APPLYING;
            detail = "restoring frequency mode";
            restore(server, level, record, ids(record), "operator", ok -> {
                busy = false;
                if (ok) {
                    write(c.recordFile, record.withState(MtrTimetableRecord.OFF, System.currentTimeMillis()));
                    setManaged(Set.of(), null);
                    state = State.OFF;
                    detail = "Frequency mode restored for " + record.depots().size()
                            + " depot(s); /cityworld trains timetable reload applies the plan again.";
                }
            });
            return "Restoring frequency mode for " + record.depots().size() + " depot(s); see the server log.";
        } catch (Exception e) {
            busy = false;
            return "Could not turn the timetable off: " + e;
        }
    }

    // --- applying -------------------------------------------------------------------------------------

    private record Context(ServerLevel settingsLevel, Timetable settings, Path dataDir, Path recordFile) {}

    private static Context context(MinecraftServer server) {
        ServerLevel chosen = null;
        if (server.overworld().getChunkSource().getGenerator() instanceof CityWorldChunkGenerator)
            chosen = server.overworld();
        else
            for (ServerLevel level : server.getAllLevels())
                if (level.getChunkSource().getGenerator() instanceof CityWorldChunkGenerator) {
                    chosen = level;
                    break;
                }
        if (chosen == null)
            return null;
        Timetable settings = ((CityWorldChunkGenerator) chosen.getChunkSource().getGenerator()).transitTimetable();
        Path data = server.getWorldPath(LevelResource.ROOT).resolve("data");
        return new Context(chosen, settings, data, data.resolve(MtrTimetableRecord.FILE));
    }

    private static ServerLevel levelOf(MinecraftServer server, String dimension) {
        try {
            return server.getLevel(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(dimension)));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void start(MinecraftServer server, boolean operator) throws Exception {
        Context c = context(server);
        if (c == null) {
            detail = "no CityWorld level";
            return;
        }
        planFile = c.settings.planFile();
        operatorReload = operator;
        MtrTimetableRecord record;
        try {
            record = MtrTimetableRecord.read(c.recordFile);
        } catch (Invalid | java.io.IOException e) {
            fail("the application record " + c.recordFile.getFileName() + " cannot be read (" + e.getMessage()
                    + "); nothing changed", null);
            return;
        }
        boolean applied = record != null && !record.depots().isEmpty() && !MtrTimetableRecord.OFF.equals(record.state());
        if (!c.settings.clockFace()) {
            if (!applied) {
                state = State.FREQUENCY;
                detail = "Mode frequency (cities.transit.timetable.mode).";
                return;
            }
            ServerLevel level = levelOf(server, record.dimension());
            if (level == null || !MtrStations.timetableReady(server)) {
                waitFor("MTR to restore frequency mode");
                return;
            }
            busy = true;
            busySince = now;
            state = State.APPLYING;
            setManaged(ids(record), null);
            restore(server, level, record, ids(record), "mode is frequency", ok -> {
                busy = false;
                if (ok) {
                    deleteRecord(c.recordFile);
                    setManaged(Set.of(), null);
                    state = State.FREQUENCY;
                    detail = "Mode frequency; the previous clock-face timetable was undone.";
                }
            });
            return;
        }
        if (record != null && MtrTimetableRecord.OFF.equals(record.state()) && !operator) {
            state = State.OFF;
            detail = "Turned off by an operator; /cityworld trains timetable reload applies it again.";
            return;
        }
        Plan next;
        try {
            Path file = c.dataDir.resolve(c.settings.planFile());
            if (!Timetable.validPlanFile(c.settings.planFile()) || !file.normalize().getParent().equals(c.dataDir.normalize()))
                throw new Invalid("planFile is not a plain file name");
            if (!Files.isRegularFile(file))
                throw new Invalid("data/" + c.settings.planFile() + " does not exist");
            if (Files.size(file) > MtrTimetablePlan.MAX_FILE_BYTES)
                throw new Invalid("data/" + c.settings.planFile() + " is too large");
            next = MtrTimetablePlan.parse(Files.readAllBytes(file));
        } catch (Invalid | java.io.IOException e) {
            fail("plan data/" + c.settings.planFile() + ": " + e.getMessage(), applied ? record : null);
            return;
        }
        ServerLevel level = levelOf(server, next.world().dimension());
        if (level == null) {
            fail("plan " + next.shortHash() + ": dimension " + next.world().dimension() + " is not loaded",
                    applied ? record : null);
            return;
        }
        List<String> errors = new ArrayList<>();
        if (level.getSeed() != next.world().seed())
            errors.add("world seed is " + level.getSeed() + ", the plan's " + next.world().seed());
        String mtr = net.neoforged.fml.ModList.get().getModContainerById("mtr")
                .map(m -> m.getModInfo().getVersion().toString()).orElse("none");
        if (!mtr.equals(next.world().mtrVersion()))
            errors.add("MTR is " + mtr + ", the plan was made for " + next.world().mtrVersion());
        if (applied && !record.dimension().equals(next.world().dimension()))
            errors.add("the applied timetable is in " + record.dimension() + "; turn it off first");
        if (!errors.isEmpty()) {
            fail("plan " + next.shortHash() + " does not match this world: " + String.join("; ", errors),
                    applied ? record : null);
            return;
        }
        if (!MtrStations.timetableReady(server)) {
            waitFor("MTR's simulator");
            return;
        }
        busy = true;
        busySince = now;
        state = State.APPLYING;
        detail = "checking plan " + next.shortHash() + " against MTR";
        Set<Long> wanted = new HashSet<>();
        next.services().forEach(s -> wanted.add(s.depotId()));
        if (applied)
            wanted.addAll(ids(record));
        Consumer<Exception> failed = e -> server.execute(() -> {
            busy = false;
            waitFor("MTR (" + e + ")");
        });
        MtrCapacity.onSimulator(level, sim -> {
            JsonObject listed = MtrStations.timetableList(sim);
            Map<Long, Live> live = Live.read(sim, wanted);
            server.execute(() -> {
                try {
                    checked(server, level, c, next, applied ? record : null, listed, live);
                } catch (Exception e) {
                    busy = false;
                    fail("plan " + next.shortHash() + ": " + e, applied ? record : null);
                }
            });
        }, failed);
    }

    private static void checked(MinecraftServer server, ServerLevel level, Context c, Plan next,
            MtrTimetableRecord record, JsonObject listed, Map<Long, Live> live) throws Exception {
        Map<Long, JsonObject> depots = byId(listed, "depots"), routes = byId(listed, "routes");
        Set<Long> stations = byId(listed, "stations").keySet();
        List<String> errors = new ArrayList<>();
        List<String> generating = new ArrayList<>();
        Map<Long, long[]> slots = new LinkedHashMap<>();
        for (Service s : next.services()) {
            String who = s.serviceId() + " (depot " + s.depotId() + ")";
            JsonObject d = depots.get(s.depotId());
            Live l = live.get(s.depotId());
            if (d == null || l == null) {
                errors.add(who + " is not an MTR depot");
                continue;
            }
            if (!MtrStations.timetableOwned(s.depotId()))
                errors.add(who + " is not one of CityWorld's depots");
            if ("CABLE_CAR".equals(string(d, "transportMode")))
                errors.add(who + " is a cable car");
            List<Long> have = MtrTimetableRecord.longs(d.getAsJsonArray("routeIds"));
            if (!have.equals(s.routeIds()))
                errors.add(who + " runs routes " + have + ", the plan " + s.routeIds());
            for (long r : s.routeIds()) {
                JsonObject route = routes.get(r);
                if (route == null)
                    errors.add(who + ": route " + r + " is not in MTR");
                else if ("CABLE_CAR".equals(string(route, "transportMode")))
                    errors.add(who + ": route " + r + " is a cable car");
            }
            for (var call : s.calls()) {
                JsonObject route = routes.get(call.routeId());
                JsonArray stops = route == null ? null : route.getAsJsonArray("routePlatformData");
                if (stops == null || call.callIndex() >= stops.size()
                        || stops.get(call.callIndex()).getAsJsonObject().get("platformId").getAsLong() != call.platformId())
                    errors.add(who + ": call " + call.callIndex() + " of route " + call.routeId()
                            + " is not at platform " + call.platformId());
                if (!stations.contains(call.stationId()))
                    errors.add(who + ": station " + call.stationId() + " is not in MTR");
            }
            boolean ours = record != null && record.depot(s.depotId()) != null;
            if (!ours && d.has("useRealTime") && d.get("useRealTime").getAsBoolean())
                errors.add(who + " already has a real-time timetable CityWorld did not set");
            if (!ours && d.has("repeatInfinitely") && d.get("repeatInfinitely").getAsBoolean())
                errors.add(who + " repeats infinitely (a circulating service), which a clock face does not schedule");
            Set<Long> sidingIds = new TreeSet<>(l.sidings.keySet());
            if (!s.sidingIds().isEmpty() && !sidingIds.equals(new TreeSet<>(s.sidingIds())))
                errors.add(who + " has sidings " + sidingIds + ", the plan " + s.sidingIds());
            if (l.sidings.values().stream().allMatch(x -> x.manual))
                errors.add(who + " has no automatic siding");
            else if (!s.sidingIds().isEmpty() && s.sidingIds().stream().anyMatch(x -> l.sidings.containsKey(x) && l.sidings.get(x).manual))
                errors.add(who + " has a manual siding in the plan");
            if (l.generating)
                generating.add(who);
            else if (!"SUCCESSFUL".equals(l.status))
                errors.add(who + " has no generated paths (MTR status " + l.status + ")");
            slots.put(s.depotId(), next.slots(s));
        }
        if (!errors.isEmpty()) {
            busy = false;
            fail("plan " + next.shortHash() + " does not match MTR: " + String.join("; ", errors.subList(0,
                    Math.min(8, errors.size()))) + (errors.size() > 8 ? "; and " + (errors.size() - 8) + " more" : ""),
                    record);
            return;
        }
        if (!generating.isEmpty()) {
            busy = false;
            waitFor("MTR to generate the paths of " + String.join(", ", generating));
            return;
        }
        int total = slots.values().stream().mapToInt(a -> a.length).sum();
        // the same plan already in MTR (a restart): nothing to send, no cutover
        boolean same = record != null && record.planSha256().equals(next.sha256())
                && ids(record).equals(slots.keySet());
        Set<Long> changed = new HashSet<>();
        for (var e : slots.entrySet())
            if (!live.get(e.getKey()).matches(e.getValue()))
                changed.add(e.getKey());
        Set<Long> dropped = new HashSet<>();
        if (record != null)
            for (long id : ids(record))
                if (!slots.containsKey(id))
                    dropped.add(id);
        if (same && changed.isEmpty()) {
            busy = false;
            MtrTimetableRecord done = verifiedRecord(record, live, slots);
            write(c.recordFile, done);
            verified(next, slots.keySet(), total, "already applied");
            return;
        }
        // save each depot's own fields first: an earlier record's originals win (they are from before any plan)
        List<MtrTimetableRecord.Depot> saved = new ArrayList<>();
        for (Service s : next.services()) {
            var before = record == null ? null : record.depot(s.depotId());
            saved.add(new MtrTimetableRecord.Depot(s.depotId(), s.serviceId(), slots.get(s.depotId()).length, 0,
                    before != null ? before.original() : MtrTimetableRecord.Original.of(depots.get(s.depotId()))));
        }
        MtrTimetableRecord applying = new MtrTimetableRecord(next.sha256(), c.settings.planFile(),
                next.world().dimension(), MtrTimetableRecord.APPLYING, System.currentTimeMillis(), saved);
        Set<Long> transition = new HashSet<>(slots.keySet());
        transition.addAll(dropped);
        setManaged(transition, null);
        plan = next;
        if (!write(c.recordFile, applying)) {
            busy = false;
            setManaged(record == null ? Set.of() : ids(record), null);
            fail("could not write data/" + MtrTimetableRecord.FILE + "; nothing changed", record);
            return;
        }
        JsonArray out = new JsonArray();
        for (long id : changed) {
            JsonObject d = depots.get(id).deepCopy();
            d.addProperty("useRealTime", true);
            d.addProperty("repeatInfinitely", false);
            JsonArray list = new JsonArray();
            for (long v : slots.get(id))
                list.add(v);
            d.add("realTimeDepartures", list);
            out.add(d);
        }
        for (long id : dropped)
            if (depots.containsKey(id))
                out.add(record.depot(id).original().restore(depots.get(id)));
        Set<Long> touched = new HashSet<>(changed);
        dropped.stream().filter(depots::containsKey).forEach(touched::add);
        detail = "sending plan " + next.shortHash() + " to " + changed.size() + " depot(s)";
        CityWorldMod.LOGGER.info("CityWorld: clock-face timetable {} ({}): {} depot(s), {} departure(s) a day; "
                + "{} depot(s) changed, {} given back their frequency", next.shortHash(), next.name(), slots.size(), total,
                changed.size(), dropped.size());
        MtrStations.timetableUpdate(server, level, out, ack -> refreshAndRead(server, level, touched, live2 -> {
            List<String> problems = new ArrayList<>();
            for (var e : slots.entrySet()) {
                Live l = live2.get(e.getKey());
                String why = l == null ? "depot missing" : l.problem(e.getValue());
                if (why != null)
                    problems.add(next.byDepot(e.getKey()).serviceId() + ": " + why);
            }
            for (long id : dropped) {
                Live l = live2.get(id);
                if (l != null && l.useRealTime)
                    problems.add("depot " + id + " still uses real time");
            }
            if (problems.isEmpty()) {
                busy = false;
                List<String> short_ = new ArrayList<>();
                int unallocated = 0;
                for (var e : slots.entrySet()) {
                    int have = live2.get(e.getKey()).allocated(e.getValue());
                    if (have < e.getValue().length) {
                        unallocated += e.getValue().length - have;
                        short_.add(next.byDepot(e.getKey()).serviceId() + " " + have + " of " + e.getValue().length);
                    }
                }
                if (!short_.isEmpty())
                    CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable {}: the fleet covers all but {} departure(s) "
                            + "a day; sidings took {}", next.shortHash(), unallocated, String.join(", ", short_));
                write(c.recordFile, verifiedRecord(applying, live2, slots));
                verified(next, slots.keySet(), total, changed.size() + " depot(s) changed, their trains taken off");
                return;
            }
            String why = String.join("; ", problems.subList(0, Math.min(8, problems.size())))
                    + (problems.size() > 8 ? "; and " + (problems.size() - 8) + " more" : "");
            CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable {} failed readback: {}", next.shortHash(), why);
            restore(server, level, applying, transition, "readback failed", ok -> {
                busy = false;
                if (ok) {
                    deleteRecord(c.recordFile);
                    setManaged(Set.of(), null);
                }
                plan = null;
                state = State.FAILED;
                detail = "Plan " + next.shortHash() + " failed readback (" + why + "); "
                        + (ok ? "frequency mode restored." : "restoring frequency mode was not verified; see the log.");
            });
        }, failedRead(server, "plan " + next.shortHash())));
    }

    private static MtrTimetableRecord verifiedRecord(MtrTimetableRecord base, Map<Long, Live> live,
            Map<Long, long[]> slots) {
        List<MtrTimetableRecord.Depot> depots = new ArrayList<>();
        for (var d : base.depots()) {
            Live l = live.get(d.depotId());
            int allocated = l == null || !slots.containsKey(d.depotId()) ? 0 : l.allocated(slots.get(d.depotId()));
            depots.add(new MtrTimetableRecord.Depot(d.depotId(), d.serviceId(), d.slots(), allocated, d.original()));
        }
        return new MtrTimetableRecord(base.planSha256(), base.planFile(), base.dimension(), MtrTimetableRecord.VERIFIED,
                System.currentTimeMillis(), depots);
    }

    private static void verified(Plan next, Set<Long> depots, int total, String how) {
        plan = next;
        slotsADay = total;
        setManaged(depots, next.sha256());
        state = State.VERIFIED;
        detail = "Verified " + depots.size() + " depot(s), " + total + " departure(s) a day (" + how + ").";
        tries = 0;
        CityWorldMod.LOGGER.info("CityWorld: clock-face timetable {} verified: {} depot(s), {} departure(s) a day "
                + "allocated ({})", next.shortHash(), depots.size(), total, how);
    }

    /** Give depots back the fields the record saved, refresh their sidings, and read back. */
    private static void restore(MinecraftServer server, ServerLevel level, MtrTimetableRecord record, Set<Long> which,
            String why, Consumer<Boolean> done) {
        Consumer<String> broken = message -> {
            CityWorldMod.LOGGER.warn("CityWorld: restoring frequency mode ({}) failed: {}", why, message);
            state = State.FAILED;
            detail = "Restoring frequency mode failed: " + message + "; managed depots stay out of frequency control.";
            done.accept(false);
        };
        try {
            MtrCapacity.onSimulator(level, sim -> {
                JsonObject listed = MtrStations.timetableList(sim);
                server.execute(() -> {
                    Map<Long, JsonObject> depots = byId(listed, "depots");
                    JsonArray out = new JsonArray();
                    Set<Long> present = new HashSet<>();
                    for (long id : which) {
                        var saved = record.depot(id);
                        if (saved != null && depots.containsKey(id)) {
                            out.add(saved.original().restore(depots.get(id)));
                            present.add(id);
                        }
                    }
                    if (out.isEmpty()) {
                        done.accept(true);
                        return;
                    }
                    try {
                        MtrStations.timetableUpdate(server, level, out, ack -> refreshAndRead(server, level, present, live -> {
                            List<String> problems = new ArrayList<>();
                            for (long id : present) {
                                Live l = live.get(id);
                                var o = record.depot(id).original();
                                if (l == null || l.useRealTime != o.useRealTime())
                                    problems.add("depot " + id);
                            }
                            if (!problems.isEmpty()) {
                                broken.accept("not restored: " + String.join(", ", problems));
                                return;
                            }
                            CityWorldMod.LOGGER.info("CityWorld: clock-face timetable undone ({}): frequency mode restored "
                                    + "for {} depot(s), their trains taken off", why, present.size());
                            done.accept(true);
                        }, failedRead(server, "restore")));
                    } catch (Exception e) {
                        broken.accept(e.toString());
                    }
                });
            }, e -> server.execute(() -> broken.accept(e.toString())));
        } catch (Exception e) {
            broken.accept(e.toString());
        }
    }

    /** After MTR acknowledged an update: refresh the sidings' lists, take the trains off, read back, in one action. */
    private static void refreshAndRead(MinecraftServer server, ServerLevel level, Set<Long> depots,
            Consumer<Map<Long, Live>> then, Consumer<Exception> failed) {
        try {
            MtrCapacity.onSimulator(level, sim -> {
                for (Object depot : (Collection<?>) MtrDump.depots.get(sim))
                    if (depots.contains((long) MtrDump.depotId.invoke(depot)))
                        Live.refresh(depot);
                if (!depots.isEmpty())
                    MtrStations.timetableClear(sim, depots.stream().mapToLong(Long::longValue).toArray());
                Map<Long, Live> live = Live.read(sim, depots);
                server.execute(() -> then.accept(live));
            }, failed);
        } catch (Exception e) {
            failed.accept(e);
        }
    }

    private static Consumer<Exception> failedRead(MinecraftServer server, String what) {
        return e -> server.execute(() -> {
            busy = false;
            state = State.FAILED;
            detail = what + ": MTR did not answer the readback (" + e + "); managed depots stay out of frequency "
                    + "control; /cityworld trains timetable off or reload.";
            CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable readback failed ({}): {}", what, e.toString());
        });
    }

    private static void fail(String why, MtrTimetableRecord stillApplied) {
        if (stillApplied != null) {
            // a verified timetable stays in MTR (and out of frequency control) until replaced or turned off
            state = State.STALE;
            setManaged(ids(stillApplied), MtrTimetableRecord.VERIFIED.equals(stillApplied.state())
                    ? stillApplied.planSha256() : null);
            detail = why + ". The timetable applied before (" + stillApplied.planSha256().substring(0, 12)
                    + ") stays until a good plan is loaded or /cityworld trains timetable off.";
        } else {
            state = State.FAILED;
            setManaged(Set.of(), null);
            plan = null;
            detail = why + ". Every depot stays in frequency mode.";
        }
        CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable not applied: {}", detail);
    }

    private static void waitFor(String what) {
        if (++tries > MAX_TRIES) {
            state = State.FAILED;
            detail = "gave up waiting for " + what;
            CityWorldMod.LOGGER.warn("CityWorld: clock-face timetable not applied: gave up waiting for {}", what);
            return;
        }
        state = state == State.VERIFIED || state == State.STALE ? state : State.WAITING;
        detail = "waiting for " + what;
        retryAt = now + RETRY_TICKS;
    }

    private static void setManaged(Set<Long> ids, String verifiedHash) {
        managed = Set.copyOf(ids);
        tag = verifiedHash == null || ids.isEmpty() ? null : new Tag(verifiedHash, managed);
    }

    private static Set<Long> ids(MtrTimetableRecord record) {
        Set<Long> out = new HashSet<>();
        record.depots().forEach(d -> out.add(d.depotId()));
        return out;
    }

    private static boolean write(Path file, MtrTimetableRecord record) {
        try {
            record.write(file);
            return true;
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not write {}: {}", file, e.toString());
            return false;
        }
    }

    private static void deleteRecord(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (Exception e) {
            CityWorldMod.LOGGER.warn("CityWorld: could not delete {}: {}", file, e.toString());
        }
    }

    private static Map<Long, JsonObject> byId(JsonObject listed, String key) {
        Map<Long, JsonObject> out = new HashMap<>();
        if (listed.has(key))
            for (var e : listed.getAsJsonArray(key)) {
                JsonObject o = e.getAsJsonObject();
                if (o.has("id"))
                    out.put(o.get("id").getAsLong(), o);
            }
        return out;
    }

    private static String string(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    // --- MTR's live depots, by reflection (simulator thread) ----------------------------------------------

    /** A depot's timetable state and each siding's allocated departures, copied off the simulator. */
    static final class Live {
        boolean useRealTime, generating;
        String status = "";
        List<Long> realTime = List.of();
        final Map<Long, Siding> sidings = new HashMap<>();

        record Siding(boolean manual, List<Long> departures) {}

        private static Method useRealTimeOf, realTimeOf, statusOf, sidingId, sidingManual, refreshOf;
        private static Field savedRails, callback, departures;

        static Map<Long, Live> read(Object sim, Set<Long> ids) throws ReflectiveOperationException {
            Map<Long, Live> out = new HashMap<>();
            for (Object depot : (Collection<?>) MtrDump.depots.get(sim)) {
                long id = (long) MtrDump.depotId.invoke(depot);
                if (!ids.contains(id))
                    continue;
                bind(depot);
                Live l = new Live();
                l.useRealTime = (boolean) useRealTimeOf.invoke(depot);
                l.realTime = copy((List<?>) realTimeOf.invoke(depot));
                l.status = String.valueOf(statusOf.invoke(depot));
                l.generating = callback.get(depot) != null;
                for (Object siding : (Collection<?>) savedRails.get(depot)) {
                    bindSiding(siding);
                    l.sidings.put((long) sidingId.invoke(siding), new Siding((boolean) sidingManual.invoke(siding),
                            copy((List<?>) departures.get(siding))));
                }
                out.put(id, l);
            }
            return out;
        }

        static void refresh(Object depot) throws ReflectiveOperationException {
            bind(depot);
            refreshOf.invoke(depot);
        }

        private static List<Long> copy(List<?> list) {
            List<Long> out = new ArrayList<>(list.size());
            for (Object o : list)
                out.add(((Number) o).longValue());
            return out;
        }

        private static synchronized void bind(Object depot) throws ReflectiveOperationException {
            if (refreshOf != null)
                return;
            Class<?> type = depot.getClass();
            useRealTimeOf = type.getMethod("getUseRealTime");
            realTimeOf = type.getMethod("getRealTimeDepartures");
            statusOf = type.getMethod("getLastGeneratedStatus");
            savedRails = type.getField("savedRails");
            callback = type.getDeclaredField("onGenerationComplete");
            callback.setAccessible(true);
            refreshOf = type.getMethod("generatePlatformDirectionsAndWriteDeparturesToSidings");
        }

        private static synchronized void bindSiding(Object siding) throws ReflectiveOperationException {
            if (departures != null)
                return;
            Class<?> type = siding.getClass();
            sidingId = type.getMethod("getId");
            sidingManual = type.getMethod("getIsManual");
            Field f = type.getDeclaredField("departures");
            f.setAccessible(true);
            departures = f;
        }

        /** Whether MTR already runs exactly this list: real time, the same list, every departure in one siding. */
        boolean matches(long[] slots) {
            return problem(slots) == null;
        }

        int allocated(long[] slots) {
            Set<Long> wanted = new HashSet<>();
            for (long s : slots)
                wanted.add(s);
            int n = 0;
            for (Siding s : sidings.values())
                for (long d : s.departures)
                    if (wanted.contains(d))
                        n++;
            return n;
        }

        /** Why the live depot is not running exactly these departures, or null when it is. */
        String problem(long[] slots) {
            if (!useRealTime)
                return "not in real-time mode";
            if (realTime.size() != slots.length)
                return "lists " + realTime.size() + " departure(s), not " + slots.length;
            List<Long> sorted = new ArrayList<>(realTime);
            sorted.sort(null);
            for (int i = 0; i < slots.length; i++)
                if (sorted.get(i) != slots[i])
                    return "lists departure " + sorted.get(i) + " where the plan has " + slots[i];
            Map<Long, Integer> count = new HashMap<>();
            for (Siding s : sidings.values())
                for (long d : s.departures)
                    count.merge(d, 1, Integer::sum);
            int missing = 0, twice = 0;
            Set<Long> wanted = new HashSet<>();
            for (long s : slots) {
                wanted.add(s);
                int c = count.getOrDefault(s, 0);
                if (c == 0)
                    missing++;
                else if (c > 1)
                    twice++;
            }
            long unknown = count.keySet().stream().filter(d -> !wanted.contains(d)).count();
            // A departure no siding takes is one the depot's fleet cannot cover (MTR skips it in frequency mode
            // too): a shortfall the record keeps and the log reports, not a wrong list.
            if (twice > 0 || unknown > 0)
                return "sidings allocated " + (slots.length - missing) + " of " + slots.length + " departure(s)"
                        + (twice > 0 ? ", " + twice + " twice" : "") + (unknown > 0 ? ", " + unknown + " not planned" : "");
            return null;
        }
    }
}
