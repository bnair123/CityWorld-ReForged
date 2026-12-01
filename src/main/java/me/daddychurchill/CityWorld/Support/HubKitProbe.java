package me.daddychurchill.CityWorld.Support;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import me.daddychurchill.CityWorld.CityWorldMod;
import me.daddychurchill.CityWorld.worldgen.CityWorldChunkGenerator;
import me.daddychurchill.CityWorld.worldgen.HubKit;
import me.daddychurchill.CityWorld.worldgen.Railways;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * {@code -Dcityworld.probe=hubkit} (with {@code -Dcityworld.hubKit=<kit>}): generates the central station with its kit
 * ({@link HubKit}) and checks what was built, block by block: the hall and the bridge against their modules, the air
 * over every track under the bridge, and a walk with no jumps and no drops (a step up or down only onto or off a stair
 * or slab) from the street's end of the station road through the hall, over the bridge and down to every platform.
 * Writes {@code hubkit-probe.txt} (results, a height map of the station and each route) for plotting.
 */
public final class HubKitProbe {

    private HubKitProbe() {
    }

    public static void run(MinecraftServer server, ServerLevel level) throws Exception {
        var gen = (CityWorldChunkGenerator) level.getChunkSource().getGenerator();
        Railways rw = gen.railways();
        HubKit.Fit fit = gen.hubFit();
        if (rw == null || fit == null) {
            CityWorldMod.LOGGER.warn("PROBE hubkit: FAILED, no kit fitted (railways {}, central {}, -Dcityworld.hubKit={})",
                    rw != null, rw == null ? null : rw.centralCity(), System.getProperty("cityworld.hubKit"));
            return;
        }
        Railways.Hub hub = fit.hub;
        CityWorldMod.LOGGER.warn("PROBE hubkit: {}", fit);
        // the chunks: the platforms' length and the kit's box, and the road from the street
        Set<Long> chunks = new LinkedHashSet<>();
        int pe = (int) Math.ceil(hub.platformEnd()) + 16, edge = fit.bridgeCHi;
        for (int a = -pe; a <= pe; a += 4)
            for (int c = fit.hallCLo - 20; c <= edge + 12; c += 4)
                chunks.add(ChunkPos.asLong(fit.worldX(a, c) >> 4, fit.worldZ(a, c) >> 4));
        int[] box = fit.box(20);
        for (int x = box[0] >> 4; x <= box[2] >> 4; x++)
            for (int z = box[1] >> 4; z <= box[3] >> 4; z++)
                chunks.add(ChunkPos.asLong(x, z));
        if (hub.road() != null)
            for (int k = 0; k < hub.road().x().length; k++)
                chunks.add(ChunkPos.asLong((int) Math.floor(hub.road().x()[k]) >> 4, (int) Math.floor(hub.road().z()[k]) >> 4));
        CityWorldMod.LOGGER.warn("PROBE hubkit: generating {} chunks", chunks.size());
        int n = 0;
        long t0 = System.nanoTime();
        for (long c : chunks) {
            int sx = ChunkPos.getX(c), sz = ChunkPos.getZ(c);
            if (++n % 50 == 0)
                CityWorldMod.LOGGER.warn("PROBE hubkit: {} of {} ({} s)", n, chunks.size(), (System.nanoTime() - t0) / 1_000_000_000);
            server.submit(() -> level.getChunk(sx, sz, ChunkStatus.FULL, true)).join();
        }
        StringBuilder out = new StringBuilder();
        // the city's metro entrance, planned in the old forecourt, now comes up inside the hall: its columns set apart
        Set<Long> metro = new java.util.HashSet<>();
        MetroWalk.Walk walk = MetroWalk.of(gen.getContext(level), hub.site());
        if (walk != null && !walk.cells().isEmpty()) {
            List<int[]> at = new ArrayList<>();
            for (MetroWalk.Cell k : walk.cells())
                at.add(new int[] { k.x(), k.z() });
            MetroWalk.Cell k0 = walk.cells().get(0);
            for (int i = 1; i <= 4; i++)
                at.add(new int[] { k0.x() - i * k0.dx(), k0.z() - i * k0.dz() });
            for (int[] p : at)
                for (int dx = -3; dx <= 3; dx++)
                    for (int dz = -3; dz <= 3; dz++)
                        metro.add(BlockPos.asLong(p[0] + dx, 0, p[1] + dz));
        }
        server.submit(() -> check(level, rw, fit, metro, out)).join();
        java.nio.file.Files.writeString(java.nio.file.Path.of("hubkit-probe.txt"), out);
        CityWorldMod.LOGGER.warn("PROBE hubkit: report written to hubkit-probe.txt");
    }

    private static boolean passable(ServerLevel level, BlockPos p) {
        return level.getBlockState(p).getCollisionShape(level, p).isEmpty();
    }

    private static boolean stepBlock(BlockState s) {
        return s.getBlock() instanceof StairBlock
                || s.getBlock() instanceof SlabBlock && s.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
    }

    /** A player can stand at {@code p}: something to stand on under it (not a wall or fence), room for a body. */
    private static boolean standable(ServerLevel level, BlockPos p) {
        BlockPos below = p.below();
        BlockState s = level.getBlockState(below);
        var shape = s.getCollisionShape(level, below);
        if (shape.isEmpty() || shape.max(Direction.Axis.Y) > 1.0)
            return false;
        if (!(s.isFaceSturdy(level, below, Direction.UP) || stepBlock(s)))
            return false;
        return passable(level, p) && passable(level, p.above());
    }

    private static void check(ServerLevel level, Railways rw, HubKit.Fit fit, Set<Long> metro, StringBuilder out) {
        Railways.Hub hub = fit.hub;
        out.append("FIT ").append(fit).append('\n');
        BlockPos.MutableBlockPos cur = new BlockPos.MutableBlockPos();
        // --- the hall against its module
        int hallSolid = 0, hallSolidOk = 0, hallAir = 0, hallAirOk = 0, hallMetro = 0, hallBoard = 0;
        List<String> hallBad = new ArrayList<>();
        java.util.Map<String, Integer> hallKinds = new java.util.TreeMap<>();
        for (int a = fit.hallALo; a <= fit.hallAHi; a++)
            for (int c = fit.hallCLo; c <= fit.hallCHi; c++)
                for (int ly = 0; ly < fit.hallHeight(); ly++) {
                    BlockState want = fit.hallAt(a, c, ly), got = level.getBlockState(cur.set(fit.worldX(a, c), fit.hallBase() + ly, fit.worldZ(a, c)));
                    boolean ok = want.isAir() ? got.isAir() : got == want;
                    if (!ok && metro.contains(BlockPos.asLong(fit.worldX(a, c), 0, fit.worldZ(a, c)))) {
                        hallMetro++; // the metro's stairwell, its kiosk and lamps
                        continue;
                    }
                    if (!ok && level.getBlockState(cur.set(fit.worldX(a, c), fit.deck + 2, fit.worldZ(a, c))).getBlock()
                            instanceof net.minecraft.world.level.block.StandingSignBlock) {
                        hallBoard++; // the station's name board on its post
                        continue;
                    }
                    if (want.isAir()) {
                        hallAir++;
                        if (ok)
                            hallAirOk++;
                    } else {
                        hallSolid++;
                        if (ok)
                            hallSolidOk++;
                    }
                    if (!ok) {
                        hallKinds.merge(want.getBlock() + " -> " + got.getBlock(), 1, Integer::sum);
                        if (hallBad.size() < 400)
                            hallBad.add(cur.toShortString() + " a " + a + " c " + c + " ly " + ly + " want " + want + " got " + got);
                    }
                }
        out.append(String.format(Locale.ROOT, "HALL blocks %d/%d as built, air %d/%d clear (set apart: %d of the metro's entrance in %d columns near its walk, %d of the station board)%n",
                hallSolidOk, hallSolid, hallAirOk, hallAir, hallMetro, metro.size(), hallBoard));
        hallKinds.forEach((k, n) -> out.append("HALLKIND ").append(n).append(' ').append(k).append('\n'));
        for (String s : hallBad)
            out.append("HALLDIFF ").append(s).append('\n');
        // --- the bridge against its bays
        int bridge = 0, bridgeOk = 0;
        List<String> bridgeBad = new ArrayList<>();
        for (int a = fit.bridgeALo; a <= fit.bridgeAHi; a++)
            for (int c = fit.bridgeCLo; c <= fit.bridgeCHi; c++)
                for (int ly = 0; ly < fit.bayHeight(); ly++) {
                    BlockState want = fit.bridgeAt(a, c, ly);
                    if (want == null)
                        continue;
                    BlockState got = level.getBlockState(cur.set(fit.worldX(a, c), fit.bayBase() + ly, fit.worldZ(a, c)));
                    bridge++;
                    if (got == want || want.isAir() && got.isAir())
                        bridgeOk++;
                    else if (bridgeBad.size() < 12)
                        bridgeBad.add(cur.toShortString() + " want " + want + " got " + got);
                }
        out.append(String.format(Locale.ROOT, "BRIDGE %d/%d as built, %d bays across c %d..%d, deck y %d%n", bridgeOk, bridge,
                (fit.bridgeCHi - fit.bridgeCLo + 1 + 3) / 4, fit.bridgeCLo, fit.bridgeCHi, fit.bridgeY));
        for (String s : bridgeBad)
            out.append("BRIDGEDIFF ").append(s).append('\n');
        // --- the air over every track under the bridge (and a block either side of each track's centre)
        double off = rw.trackOffset();
        int lanes = 0, blocked = 0;
        List<String> blockedAt = new ArrayList<>();
        for (int j = 0; j < hub.pairs(); j++)
            for (double t : off > 0 ? new double[] { -off, off } : new double[] { 0 }) {
                int tc = (int) Math.round(hub.pairCentre(j) + t);
                lanes++;
                for (int a = fit.bridgeALo - 1; a <= fit.bridgeAHi + 1; a++)
                    for (int c = tc - 1; c <= tc + 1; c++)
                        for (int y = fit.deck + 1; y < fit.bridgeY; y++)
                            if (!passable(level, cur.set(fit.worldX(a, c), y, fit.worldZ(a, c)))) {
                                blocked++;
                                if (blockedAt.size() < 12)
                                    blockedAt.add(cur.toShortString() + " " + level.getBlockState(cur));
                            }
            }
        out.append(String.format(Locale.ROOT,
                "CLEAR %d tracks under the bridge: %d blocks in the way over a 3-wide lane each; %d clear over the rail (y %d..%d), bridge deck at %d%n",
                lanes, blocked, fit.bridgeY - fit.deck - 1, fit.deck + 1, fit.bridgeY - 1, fit.bridgeY));
        for (String s : blockedAt)
            out.append("CLEARBLOCK ").append(s).append('\n');
        // --- the flights' stairs where they should be, facing up toward the bridge
        int stairs = 0, stairsOk = 0;
        for (int[] f : fit.flights)
            for (int col : f)
                for (int i = 0; i < fit.rise; i++) {
                    int a = fit.flightA0 + i;
                    stairs++;
                    if (level.getBlockState(cur.set(fit.worldX(a, col), fit.bridgeY - i, fit.worldZ(a, col))) == fit.flightStair())
                        stairsOk++;
                }
        out.append(String.format(Locale.ROOT, "FLIGHTS %d platforms, %d/%d stairs in place%n", fit.flights.size(), stairsOk, stairs));
        // --- the walk: from the street's end of the station road, no jumps and no drops
        int[] b = fit.box(24);
        int minX = b[0], minZ = b[1], maxX = b[2], maxZ = b[3];
        BlockPos start = null;
        if (hub.road() != null) {
            int sx = (int) Math.floor(hub.road().x()[0]), sz = (int) Math.floor(hub.road().z()[0]);
            for (int dy = -3; dy <= 3 && start == null; dy++)
                if (standable(level, cur.set(sx, fit.deck + 1 + dy, sz)))
                    start = cur.immutable();
            minX = Math.min(minX, sx - 4);
            minZ = Math.min(minZ, sz - 4);
            maxX = Math.max(maxX, sx + 4);
            maxZ = Math.max(maxZ, sz + 4);
        }
        String from = "the road's start at the city's street";
        if (start == null) {
            // no road (or nowhere to stand at its start): from the hall's front, at its middle
            from = "the hall's front";
            int a = 0, c = fit.hallCLo;
            start = new BlockPos(fit.worldX(a, c), fit.deck + 1, fit.worldZ(a, c));
        }
        int yLo = fit.deck - 4, yHi = fit.bridgeY + 6;
        Map<Long, Long> parent = new HashMap<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        parent.put(start.asLong(), Long.MIN_VALUE);
        queue.add(start);
        int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
        while (!queue.isEmpty()) {
            BlockPos p = queue.poll();
            for (int[] d : dirs)
                for (int dy = -1; dy <= 1; dy++) {
                    int nx = p.getX() + d[0], ny = p.getY() + dy, nz = p.getZ() + d[1];
                    if (nx < minX || nx > maxX || nz < minZ || nz > maxZ || ny < yLo || ny > yHi)
                        continue;
                    long key = BlockPos.asLong(nx, ny, nz);
                    if (parent.containsKey(key))
                        continue;
                    if (!standable(level, q.set(nx, ny, nz)))
                        continue;
                    if (dy != 0) {
                        // a step up or down only onto or off a stair (or slab): the higher cell's support
                        BlockPos higher = dy > 0 ? new BlockPos(nx, ny - 1, nz) : p.below();
                        if (!stepBlock(level.getBlockState(higher)))
                            continue;
                        // and room for the head over the lower cell as it rises
                        if (dy > 0 && !passable(level, p.above(2)))
                            continue;
                        if (dy < 0 && !passable(level, new BlockPos(nx, ny + 2, nz)))
                            continue;
                    }
                    parent.put(key, p.asLong());
                    queue.add(new BlockPos(nx, ny, nz));
                }
        }
        out.append(String.format(Locale.ROOT, "WALK from %s %s: %d places reached%n", from, start.toShortString(), parent.size()));
        boolean allReached = true;
        int k = 0;
        for (int[] plat : fit.platforms) {
            k++;
            BlockPos goal = null;
            double best = Double.MAX_VALUE;
            for (long key : parent.keySet()) {
                BlockPos p = BlockPos.of(key);
                if (p.getY() != fit.ptop + 1)
                    continue;
                int a = (int) Math.round(hub.along(p.getX() + 0.5, p.getZ() + 0.5)), c = (int) Math.round(hub.across(p.getX() + 0.5, p.getZ() + 0.5));
                if (c < plat[0] || c > plat[1] || Math.abs(a) > hub.platformEnd() - 1)
                    continue;
                double dist = Math.abs(a - (fit.flightA0 + fit.rise));
                if (dist < best) {
                    best = dist;
                    goal = p;
                }
            }
            if (goal == null) {
                allReached = false;
                out.append(String.format(Locale.ROOT, "ROUTE platform %d (c %d..%d): NOT REACHED%n", k, plat[0], plat[1]));
                continue;
            }
            List<BlockPos> path = new ArrayList<>();
            for (long key = goal.asLong(); key != Long.MIN_VALUE; key = parent.get(key))
                path.add(0, BlockPos.of(key));
            int onBridge = 0, inHall = 0, maxY = Integer.MIN_VALUE;
            for (BlockPos p : path) {
                int a = (int) Math.round(hub.along(p.getX() + 0.5, p.getZ() + 0.5)), c = (int) Math.round(hub.across(p.getX() + 0.5, p.getZ() + 0.5));
                if (p.getY() == fit.bridgeY + 1 && fit.inBridge(a, c))
                    onBridge++;
                if (fit.inHall(a, c))
                    inHall++;
                maxY = Math.max(maxY, p.getY());
            }
            out.append(String.format(Locale.ROOT, "ROUTE platform %d (c %d..%d): reached at %s, %d steps, %d in the hall, %d on the bridge%n",
                    k, plat[0], plat[1], goal.toShortString(), path.size(), inHall, onBridge));
            StringBuilder ps = new StringBuilder("PATH ").append(k);
            for (BlockPos p : path)
                ps.append(' ').append(p.getX()).append(',').append(p.getY()).append(',').append(p.getZ());
            out.append(ps).append('\n');
        }
        // --- a height map of the area for the plot: the top block of each column (station frame too)
        for (int x = minX; x <= maxX; x++)
            for (int z = minZ; z <= maxZ; z++) {
                int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                BlockState s = level.getBlockState(cur.set(x, top, z));
                int a = (int) Math.round(hub.along(x + 0.5, z + 0.5)), c = (int) Math.round(hub.across(x + 0.5, z + 0.5));
                out.append("MAP ").append(x).append(' ').append(z).append(' ').append(a).append(' ').append(c).append(' ')
                        .append(top).append(' ').append(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath())
                        .append('\n');
            }
        // a section across the station through the bridge's middle, and one along the near platform's flight
        for (int pass = 0; pass < 2; pass++) {
            for (int t = (pass == 0 ? fit.hallCLo - 4 : -(int) hub.platformEnd()); t <= (pass == 0 ? fit.bridgeCHi + 4 : (int) hub.platformEnd()); t++) {
                int a = pass == 0 ? (fit.bridgeALo + fit.bridgeAHi) / 2 : t, c = pass == 0 ? t : fit.flights.get(0)[0];
                StringBuilder col = new StringBuilder(pass == 0 ? "SECTC " : "SECTA ").append(t);
                for (int y = fit.deck - 2; y <= fit.deck + 52; y++) {
                    BlockState s = level.getBlockState(cur.set(fit.worldX(a, c), y, fit.worldZ(a, c)));
                    col.append(' ').append(s.isAir() ? "." : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath());
                }
                out.append(col).append('\n');
            }
        }
        String verdict = hallSolidOk == hallSolid && hallAirOk == hallAir && bridgeOk == bridge && blocked == 0 && allReached && stairsOk == stairs
                ? "PASS" : "FAILED";
        out.append("VERDICT ").append(verdict).append('\n');
        for (String line : out.toString().split("\n"))
            if (!line.startsWith("MAP ") && !line.startsWith("PATH ") && !line.startsWith("SECT"))
                CityWorldMod.LOGGER.warn("PROBE hubkit: {}", line);
    }
}
