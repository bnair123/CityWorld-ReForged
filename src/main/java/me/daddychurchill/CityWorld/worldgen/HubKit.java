package me.daddychurchill.CityWorld.worldgen;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import me.daddychurchill.CityWorld.CityWorldMod;

import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * A station kit (7.4 station kits): swappable pieces that dress the central station in place of its own building and
 * footbridge, read from a folder of the player's ({@code config/cityworld/stations/<kit>/kit.properties} and the
 * schematics it names; never shipped in the jar, since the builds are other people's). Off unless the world's
 * {@code transit.hubKit} (or {@code -Dcityworld.hubKit}) names a kit.
 *
 * <p>Three modules, each fitted from the station's own geometry, so a bigger build can replace one without redoing
 * the fitting:
 * <ul>
 * <li><b>entrance</b>: a hall on the city side. Its {@code entrance.rear} point (local x, y, z: just past its rear
 * wall, on its floor) is put on the station's edge row at the middle of the platforms, its floor at the street's
 * level, its local +z toward the tracks. Stairs climb from its floor through the edge row onto the near platform.</li>
 * <li><b>bay</b>: a covered footbridge section, repeated along its local x across every track from edge wall to edge
 * wall, its {@code bay.floor} layer at the old footbridge's deck (6 blocks of air over the trackbed, as before), its
 * ends capped.</li>
 * <li><b>landing</b>: per passenger platform, a straight flight from the bridge down the platform's middle (found from
 * the generated platforms, not a table), the bridge's parapet opened over it, piers under the bridge's sides.</li>
 * </ul>
 * If the kit cannot be read, or the hall would stand on city ground, a highway or a railway line, the station keeps
 * its own building (logged once). Nothing here changes a plan: no track, platform, road or MTR route moves.
 */
public final class HubKit {

    /** A block grid read from a schematic, air kept (the module clears what stood inside its box). */
    public record Module(String name, int sx, int sy, int sz, BlockState[] palette, short[] cells) {
        public BlockState at(int x, int y, int z) {
            return palette[cells[(y * sz + z) * sx + x]];
        }

        public boolean open(int x, int y, int z) {
            return at(x, y, z).isAir();
        }
    }

    /**
     * A kit as read: the entrance and its rear point, the bridge bay and its deck layer, the landing's stair and fill,
     * the bridge's end cap, and an optional lamp in every {@code lampEvery}-th bay.
     */
    public record Kit(String name, Module entrance, int rearX, int rearY, int rearZ, Module bay, int bayFloor,
            BlockState stair, BlockState fill, BlockState cap, BlockState lamp, int lampX, int lampY, int lampZ,
            int lampEvery) {
    }

    private HubKit() {
    }

    private static final ConcurrentHashMap<String, java.util.Optional<Kit>> KITS = new ConcurrentHashMap<>();

    /** The folder kits are read from. */
    public static Path root() {
        return net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("cityworld").resolve("stations");
    }

    /** The kit of that name, read once; null (logged once) when it is missing or does not read. */
    public static Kit kit(String name) {
        if (name == null || name.isBlank())
            return null;
        return KITS.computeIfAbsent(name.trim(), n -> {
            try {
                return java.util.Optional.of(load(root().resolve(n)));
            } catch (Exception e) {
                CityWorldMod.LOGGER.warn("HubKit: kit '{}' FAILED to load from {}: {}", n, root().resolve(n), e.toString());
                return java.util.Optional.empty();
            }
        }).orElse(null);
    }

    static Kit load(Path dir) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(dir.resolve("kit.properties"), StandardCharsets.UTF_8)) {
            p.load(r);
        }
        Module entrance = module(dir, need(p, "entrance"));
        int[] rear = ints(need(p, "entrance.rear"), 3);
        Module bay = module(dir, need(p, "bay"));
        int bayFloor = Integer.parseInt(p.getProperty("bay.floor", "0").trim());
        BlockState stair = state(p.getProperty("landing.stair", "minecraft:stone_brick_stairs"));
        BlockState fill = state(p.getProperty("landing.fill", "minecraft:stone_bricks"));
        BlockState cap = state(p.getProperty("bridge.cap", "minecraft:glass"));
        BlockState lamp = null;
        int[] lampAt = { 0, 0, 0 };
        String lampSpec = p.getProperty("bay.lamp", "").trim();
        if (!lampSpec.isEmpty()) {
            String[] parts = lampSpec.split(",", 4);
            lampAt = new int[] { Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()) };
            lamp = state(parts[3]);
        }
        int lampEvery = Math.max(1, Integer.parseInt(p.getProperty("bay.lampEvery", "2").trim()));
        if (!(stair.getBlock() instanceof StairBlock))
            throw new IOException("landing.stair is not a stair: " + stair);
        if (bayFloor < 0 || bayFloor + 3 >= bay.sy())
            throw new IOException("bay.floor " + bayFloor + " leaves no 3 blocks of headroom in a bay " + bay.sy() + " high");
        if (rear[0] < 0 || rear[0] >= entrance.sx() || rear[1] < 0 || rear[1] >= entrance.sy())
            throw new IOException("entrance.rear is outside the entrance");
        Kit kit = new Kit(dir.getFileName().toString(), entrance, rear[0], rear[1], rear[2], bay, bayFloor, stair, fill,
                cap, lamp, lampAt[0], lampAt[1], lampAt[2], lampEvery);
        CityWorldMod.LOGGER.info("HubKit: kit '{}': entrance {} {}x{}x{} (rear {},{},{}), bay {} {}x{}x{}", kit.name(),
                entrance.name(), entrance.sx(), entrance.sy(), entrance.sz(), rear[0], rear[1], rear[2], bay.name(),
                bay.sx(), bay.sy(), bay.sz());
        return kit;
    }

    private static String need(Properties p, String key) throws IOException {
        String v = p.getProperty(key);
        if (v == null || v.isBlank())
            throw new IOException("kit.properties has no " + key);
        return v.trim();
    }

    private static int[] ints(String s, int n) throws IOException {
        String[] parts = s.split(",");
        if (parts.length != n)
            throw new IOException("expected " + n + " numbers: " + s);
        int[] out = new int[n];
        for (int i = 0; i < n; i++)
            out[i] = Integer.parseInt(parts[i].trim());
        return out;
    }

    private static BlockState state(String s) throws IOException {
        try {
            return net.minecraft.commands.arguments.blocks.BlockStateParser
                    .parseForBlock(BuiltInRegistries.BLOCK.asLookup(), s.trim(), false).blockState();
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new IOException("not a block state: " + s + " (" + e.getMessage() + ")");
        }
    }

    /** A schematic ({@code .schem}, {@code .litematic}, {@code .nbt}, as the schematic library reads them), air kept. */
    static Module module(Path dir, String file) throws IOException {
        StructureTemplate template;
        try (InputStream in = Files.newInputStream(dir.resolve(file))) {
            template = me.daddychurchill.CityWorld.Clipboard.Clipboard.readTemplate(file, in,
                    BuiltInRegistries.BLOCK.asLookup(), true);
        }
        int sx = template.getSize().getX(), sy = template.getSize().getY(), sz = template.getSize().getZ();
        if (sx <= 0 || sy <= 0 || sz <= 0)
            throw new IOException(file + " is empty");
        CompoundTag tag = template.save(new CompoundTag());
        ListTag palette = tag.getList("palette", net.minecraft.nbt.Tag.TAG_COMPOUND);
        ListTag blocks = tag.getList("blocks", net.minecraft.nbt.Tag.TAG_COMPOUND);
        List<BlockState> states = new ArrayList<>();
        states.add(Blocks.AIR.defaultBlockState()); // 0: a cell the file leaves out
        for (int i = 0; i < palette.size(); i++)
            states.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), palette.getCompound(i)));
        if (states.size() > Short.MAX_VALUE)
            throw new IOException(file + " has too many block states");
        short[] cells = new short[sx * sy * sz];
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag b = blocks.getCompound(i);
            ListTag pos = b.getList("pos", net.minecraft.nbt.Tag.TAG_INT);
            int x = pos.getInt(0), y = pos.getInt(1), z = pos.getInt(2);
            if (x < 0 || x >= sx || y < 0 || y >= sy || z < 0 || z >= sz)
                continue;
            cells[(y * sz + z) * sx + x] = (short) (b.getInt("state") + 1);
        }
        return new Module(file, sx, sy, sz, states.toArray(new BlockState[0]), cells);
    }

    // --- fitting --------------------------------------------------------------------------------------------------

    /** The rotation that turns a module's local +x and +z to these compass directions (null if that would mirror it). */
    static Rotation rotationFor(Direction localX, Direction localZ) {
        for (Rotation r : Rotation.values())
            if (r.rotate(Direction.EAST) == localX && r.rotate(Direction.SOUTH) == localZ)
                return r;
        return null;
    }

    static Direction facing(double vx, double vz) {
        return Math.abs(vx) >= Math.abs(vz) ? (vx > 0 ? Direction.EAST : Direction.WEST)
                : (vz > 0 ? Direction.SOUTH : Direction.NORTH);
    }

    /**
     * A kit fitted to one station, in the station's frame ({@code a} along the tracks, {@code c} across them, positive
     * away from the city; whole numbers at block centres). Built by {@link #fit}; read by the station's drawing.
     */
    public static final class Fit {
        public final Railways.Hub hub;
        public final Kit kit;
        public final int deck, ptop, bridgeY;
        // the entrance: local (x, z) -> station (a, c) = (a0 + x * hxA, c0 + z) [its +z toward the tracks]
        final int hallA0, hallC0, hxA;
        public final int hallALo, hallAHi, hallCLo, hallCHi;
        final Rotation hallRot;
        // the stairs from the hall's floor up through the edge row: rows stepC0 .. stepC0 + steps - 1, across the opening
        public final int stepALo, stepAHi, stepC0, steps;
        /** Every opening in the hall's rear row along the platform, {aLo, aHi}: each gets the steps. */
        public final List<int[]> stepRuns;
        // the bridge: a in [bridgeALo, bridgeALo + bay depth - 1], c in [bridgeCLo, bridgeCHi]; local x along c
        public final int bridgeALo, bridgeAHi, bridgeCLo, bridgeCHi;
        final Rotation bayRot;
        // the landings: one flight per platform on the bridge's +a side, its cells across, its top at flightA0
        public final List<int[]> platforms; // {lo, hi} cells across, every passenger platform
        public final List<int[]> flights; // {col0, col1}
        public final int flightA0, rise;
        final net.minecraft.core.Direction stepFacing, flightFacing;
        final BlockState stepStair, flightStair;

        Fit(Railways.Hub hub, Kit kit, int deck, int platformRise, double bedEdge) {
            this.hub = hub;
            this.kit = kit;
            this.deck = deck;
            this.ptop = deck + platformRise;
            int side = hub.side();
            double hw = hub.halfWidth();
            int edge = (int) Math.floor(hw) + 1; // the first row past the platforms: the edge wall's
            Module e = kit.entrance();
            // the entrance: its local +z along +c (toward the tracks), its +x along side * u (no mirror)
            hxA = side;
            hallA0 = -kit.rearX() * hxA;
            hallC0 = -edge - kit.rearZ();
            hallALo = Math.min(hallA0, hallA0 + (e.sx() - 1) * hxA);
            hallAHi = Math.max(hallA0, hallA0 + (e.sx() - 1) * hxA);
            hallCLo = hallC0;
            hallCHi = hallC0 + e.sz() - 1;
            hallRot = rotationFor(facing(hub.ux() * side, hub.uz() * side), facing(hub.nx(), hub.nz()));
            // the bridge deck at the old footbridge's: 6 clear over the trackbed
            bridgeY = deck + RAIL_HEADROOM + 1;
            Module b = kit.bay();
            // its local +x along +c, its +z along -side * u
            bayRot = rotationFor(facing(hub.nx(), hub.nz()), facing(-hub.ux() * side, -hub.uz() * side));
            bridgeALo = -(b.sz() / 2);
            bridgeAHi = bridgeALo + b.sz() - 1;
            bridgeCLo = -edge;
            bridgeCHi = edge;
            // the stairs up from the hall's floor through the edge row: one a step, onto the platform's level
            steps = Math.max(0, ptop - deck);
            stepC0 = -edge;
            // across the rear opening: the walkable run of the hall's last row through its rear point
            int lz = kit.rearZ() - 1, y0 = kit.rearY();
            int lo = kit.rearX(), hi = kit.rearX();
            if (lz >= 0 && lz < e.sz()) {
                while (lo - 1 >= 0 && walkable(e, lo - 1, y0, lz))
                    lo--;
                while (hi + 1 < e.sx() && walkable(e, hi + 1, y0, lz))
                    hi++;
            }
            int aLo = hallA0 + lo * hxA, aHi = hallA0 + hi * hxA;
            stepALo = Math.min(aLo, aHi);
            stepAHi = Math.max(aLo, aHi);
            // and every other opening in that row that faces the platform (along its length): steps up through each
            stepRuns = new ArrayList<>();
            int reach = (int) Math.ceil(hub.platformEnd()) - 1;
            if (lz >= 0 && lz < e.sz())
                for (int x = 0; x < e.sx(); x++) {
                    if (!walkable(e, x, y0, lz))
                        continue;
                    int x1 = x;
                    while (x1 + 1 < e.sx() && walkable(e, x1 + 1, y0, lz))
                        x1++;
                    int r0 = hallA0 + x * hxA, r1 = hallA0 + x1 * hxA;
                    int rLo = Math.max(-reach, Math.min(r0, r1)), rHi = Math.min(reach, Math.max(r0, r1));
                    if (rLo <= rHi)
                        stepRuns.add(new int[] { rLo, rHi });
                    x = x1;
                }
            // the platforms, as drawStation lays them: every run of cells across that is not a track's bed
            platforms = new ArrayList<>();
            flights = new ArrayList<>();
            int start = Integer.MIN_VALUE;
            for (int c = -edge + 1; c <= edge; c++) {
                boolean plat = c < edge && !inBed(hub, c, bedEdge);
                if (plat && start == Integer.MIN_VALUE)
                    start = c;
                if (!plat && start != Integer.MIN_VALUE) {
                    int pl = start, ph = c - 1;
                    platforms.add(new int[] { pl, ph });
                    // two cells down its middle (where the middle falls between two, those either side of it)
                    int col0 = (int) Math.ceil((pl + ph) / 2.0 - 1);
                    flights.add(new int[] { col0, col0 + 1 });
                    start = Integer.MIN_VALUE;
                }
            }
            rise = bridgeY - ptop;
            flightA0 = bridgeAHi + 1;
            // climbing toward the bridge (-a) and, from the hall, toward the tracks (+c)
            flightFacing = facing(-hub.ux(), -hub.uz());
            stepFacing = facing(hub.nx(), hub.nz());
            stepStair = kit.stair().setValue(StairBlock.FACING, stepFacing);
            flightStair = kit.stair().setValue(StairBlock.FACING, flightFacing);
        }

        private static boolean walkable(Module m, int x, int y, int z) {
            return !m.open(x, y, z) && y + 2 < m.sy() && m.open(x, y + 1, z) && m.open(x, y + 2, z);
        }

        /** Whether a cell across the station is a track's bed (as drawStation decides it). */
        static boolean inBed(Railways.Hub hub, int c, double bedEdge) {
            int j = (int) Math.round(c / (double) Railways.PAIR_SPACING + (hub.pairs() - 1) / 2.0);
            j = Math.max(0, Math.min(hub.pairs() - 1, j));
            return Math.abs(c - hub.pairCentre(j)) < bedEdge;
        }

        // --- the entrance

        public boolean inHall(int a, int c) {
            return a >= hallALo && a <= hallAHi && c >= hallCLo && c <= hallCHi;
        }

        /** How far outside the hall a cell is (0 inside), for the ground's slopes round it. */
        public double hallOutside(double a, double c) {
            double oa = Math.max(0, Math.max(hallALo - a, a - hallAHi)), oc = Math.max(0, Math.max(hallCLo - c, c - hallCHi));
            return Math.hypot(oa, oc);
        }

        public int hallHeight() {
            return kit.entrance().sy();
        }

        /** The entrance's block at a cell, {@code ly} over its floor's base. */
        public BlockState hallAt(int a, int c, int ly) {
            int x = (a - hallA0) * hxA, z = c - hallC0;
            return kit.entrance().at(x, ly, z).rotate(hallRot);
        }

        /** The y of the entrance's local layer 0: its floor (the rear point's layer) at the street's level. */
        public int hallBase() {
            return deck - kit.rearY();
        }

        /** The y of a step's stair: one over the hall's floor, then one more each row in. */
        public int stepY(int k) {
            return deck + 1 + k;
        }

        // --- the stairs from the hall onto the near platform

        /** Which step a cell is (0 the lowest), or -1. */
        public int step(int a, int c) {
            if (c < stepC0 || c >= stepC0 + steps)
                return -1;
            for (int[] r : stepRuns)
                if (a >= r[0] && a <= r[1])
                    return c - stepC0;
            return -1;
        }

        public BlockState stepStair() {
            return stepStair;
        }

        // --- the bridge

        public boolean inBridge(int a, int c) {
            return a >= bridgeALo && a <= bridgeAHi && c >= bridgeCLo && c <= bridgeCHi;
        }

        /** The bridge's block at a cell, {@code ly} over the bay's base (its deck at {@code bay.floor}), or null to leave it. */
        public BlockState bridgeAt(int a, int c, int ly) {
            Module b = kit.bay();
            int lx = Math.floorMod(c - bridgeCLo, b.sx());
            int bayIndex = Math.floorDiv(c - bridgeCLo, b.sx());
            int side = hub.side();
            int lz = side > 0 ? bridgeAHi - a : a - bridgeALo;
            int deckLayer = kit.bayFloor();
            boolean aisle = !b.open(lx, deckLayer, lz) && b.open(lx, deckLayer + 1, lz);
            // the ends capped across the aisle
            if ((c == bridgeCLo || c == bridgeCHi) && ly > deckLayer && ly < b.sy() - 1 && (aisle || b.open(lx, ly, lz)))
                return kit.cap();
            // the parapet opened over each flight
            if (a == bridgeAHi && (ly == deckLayer + 1 || ly == deckLayer + 2) && flightCol(c) >= 0)
                return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            if (kit.lamp() != null && lx == kit.lampX() && ly == kit.lampY() && lz == kit.lampZ()
                    && Math.floorMod(bayIndex, kit.lampEvery()) == 0 && c != bridgeCLo && c != bridgeCHi)
                return kit.lamp();
            return b.at(lx, ly, lz).rotate(bayRot);
        }

        public int bayHeight() {
            return kit.bay().sy();
        }

        /** The y of the bay's local layer 0. */
        public int bayBase() {
            return bridgeY - kit.bayFloor();
        }

        // --- the landings

        /** Which platform's flight a cell across lies on (its index), or -1. */
        public int flightCol(int c) {
            for (int i = 0; i < flights.size(); i++)
                if (c == flights.get(i)[0] || c == flights.get(i)[1])
                    return i;
            return -1;
        }

        /** Which step of a flight a cell is (0 the top, beside the bridge), or -1. */
        public int flight(int a, int c) {
            if (flightCol(c) < 0)
                return -1;
            int i = a - flightA0;
            return i >= 0 && i < rise ? i : -1;
        }

        public BlockState flightStair() {
            return flightStair;
        }

        /** A pier under the bridge's two sides, on each platform's first flight cell. */
        public boolean pier(int a, int c) {
            if (a != bridgeALo && a != bridgeAHi)
                return false;
            for (int[] f : flights)
                if (c == f[0])
                    return true;
            return false;
        }

        /** Where the station leaves out its platform furniture: under the bridge, its flights, and a step either side. */
        public boolean clearZone(int a) {
            return a >= bridgeALo - 1 && a <= flightA0 + rise + 1;
        }

        /** The kit's world box, slopes round the hall included ({minX, minZ, maxX, maxZ}). */
        public int[] box(int margin) {
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            int[][] corners = { { hallALo, hallCLo }, { hallAHi, hallCLo }, { hallALo, bridgeCHi }, { hallAHi, bridgeCHi } };
            for (int[] k : corners) {
                int x = (int) Math.floor(hub.x(k[0], k[1])), z = (int) Math.floor(hub.z(k[0], k[1]));
                minX = Math.min(minX, x);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxZ = Math.max(maxZ, z);
            }
            return new int[] { minX - margin, minZ - margin, maxX + margin, maxZ + margin };
        }

        public boolean touches(int x0, int z0, int x1, int z1, int margin) {
            int[] b = box(margin);
            return x1 >= b[0] && x0 <= b[2] && z1 >= b[1] && z0 <= b[3];
        }

        /** The world block at a cell of the station's frame. */
        public int worldX(int a, int c) {
            return (int) Math.floor(hub.x(a, c));
        }

        public int worldZ(int a, int c) {
            return (int) Math.floor(hub.z(a, c));
        }

        @Override
        public String toString() {
            return "kit " + kit.name() + " at station " + hub.site().centreX() + "," + hub.site().centreZ() + " (centre "
                    + hub.cx() + "," + hub.cz() + " dir " + hub.dir() + " side " + hub.side() + " pairs " + hub.pairs()
                    + "): hall a " + hallALo + ".." + hallAHi + " c " + hallCLo + ".." + hallCHi + ", steps " + steps
                    + " up from " + stepRuns.size() + " openings (the middle a " + stepALo + ".." + stepAHi + "), bridge a "+ bridgeALo + ".." + bridgeAHi + " c "
                    + bridgeCLo + ".." + bridgeCHi + " deck y " + bridgeY + ", " + platforms.size() + " platforms, flights of "
                    + rise;
        }
    }

    /** From the old footbridge's height: its deck stands this far over the trackbed plus one. */
    static final int RAIL_HEADROOM = 6;

    /**
     * The kit fitted to the central station, or null where it does not fit (why, logged once per station): the station
     * must be a through one, its platforms long enough for the bridge and its flights, and the hall's ground (and a
     * block round it) clear of every city's ground, highway and railway line.
     */
    public static Fit fit(Railways rw, Highways highways, CitySites sites, Railways.Hub hub, Kit kit, int deck) {
        if (hub == null || kit == null || hub.terminus())
            return null;
        Fit f = new Fit(hub, kit, deck, rw.settings().platformRise(), rw.trackOffset() + Railways.PLATFORM_EDGE);
        String why = null;
        if (f.hallRot == null || f.bayRot == null)
            why = "a module would be mirrored";
        else if (f.flightA0 + f.rise + 2 > hub.platformEnd() || f.bridgeALo - 1 < -hub.platformEnd())
            why = "the platforms are too short for the bridge and its flights";
        else if (f.stepAHi - f.stepALo < 2)
            why = "the entrance has no rear opening at its rear point";
        else if (f.steps > 3)
            why = "the platforms stand more than three over the hall's floor";
        else {
            int margin = 0; // the city's own street may meet the hall's front: only an overlap is refused
            var lines = rw.linesTouching(f.box(4)[0], f.box(4)[1], f.box(4)[2], f.box(4)[3]);
            List<Highways.Link> lineLinks = new ArrayList<>();
            for (var l : lines)
                lineLinks.add(l.link());
            var roads = highways == null ? List.<Highways.Link>of()
                    : highways.linksTouching(f.box(4)[0], f.box(4)[1], f.box(4)[2], f.box(4)[3]);
            outer:
            for (int a = f.hallALo - margin; a <= f.hallAHi + margin; a++)
                for (int c = f.hallCLo - margin; c <= f.hallCHi; c++) {
                    int x = f.worldX(a, c), z = f.worldZ(a, c);
                    if (sites.isCityChunk(x >> 4, z >> 4)) {
                        why = "city ground at " + x + "," + z;
                        break outer;
                    }
                    if (!roads.isEmpty() && Highways.nearest(roads, x + 0.5, z + 0.5, highways.halfWidth() + 2) != null) {
                        why = "a highway at " + x + "," + z;
                        break outer;
                    }
                    if (!lineLinks.isEmpty() && Highways.nearest(lineLinks, x + 0.5, z + 0.5, rw.bedHalf() + 1.5) != null) {
                        why = "a railway line at " + x + "," + z;
                        break outer;
                    }
                }
        }
        if (why != null) {
            if (SAID.add(f + why))
                CityWorldMod.LOGGER.warn("HubKit: {} does NOT fit: {}; the station keeps its own building", f, why);
            return null;
        }
        if (SAID.add(f.toString()))
            CityWorldMod.LOGGER.info("HubKit: {} fits", f);
        return f;
    }

    /** The verdicts already logged: a few worldgen threads may work out the same fit at once (it is not locked). */
    private static final java.util.Set<String> SAID = ConcurrentHashMap.newKeySet();
}
