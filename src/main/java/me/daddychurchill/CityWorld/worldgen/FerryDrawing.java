package me.daddychurchill.CityWorld.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.ChunkAccess;

import me.daddychurchill.CityWorld.integration.mtr.MtrBlocks;
import me.daddychurchill.CityWorld.worldgen.Ferries.Ferry;

/**
 * A ferry's piers in one chunk ({@link Ferries}): a timber pier at sea level from a short stone abutment on the bank out
 * to deep water, spruce posts down to the bed, railings with an opening along the berth, lanterns, a little canopy
 * over the abutment with a board naming the far city, and MTR's boat nodes on the water along the berth (and, at the
 * first city's pier, its siding). Drawn after vanilla's decoration.
 * <p>
 * Frame: as {@link Ferry}; a pier's own {@code w} runs from its shore (0) out over the water to its head ({@code len}).
 * The deck spans {@code v} from {@link #DECK_L} to {@link #DECK_R}, the boats' lane lies at {@link Ferries#LANE}.
 */
public final class FerryDrawing {
    private FerryDrawing() {
    }

    static final int DECK_L = -2, DECK_R = 1, ABUTMENT = 6;

    private static final BlockState AIR = Blocks.AIR.defaultBlockState(), DECK = Blocks.SPRUCE_PLANKS.defaultBlockState(),
            POST = Blocks.SPRUCE_LOG.defaultBlockState(), STONE = Blocks.STONE_BRICKS.defaultBlockState(),
            FENCE = Blocks.SPRUCE_FENCE.defaultBlockState(),
            ROOF = Blocks.SPRUCE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
            LANTERN = Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, false),
            HANGING = Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true);

    /** The boat nodes' height: in the water's top block. */
    public static int nodeY(int sea) {
        return sea - 1;
    }

    /** Draws both piers' parts of this chunk; {@code nameA}, {@code nameB}: the cities' names, for the boards. */
    public static void draw(Ferry f, WorldGenLevel level, ChunkAccess chunk, int sea, String nameA, String nameB) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        pier(f, level, x0, z0, sea, f.shoreA(), f.tipA() - f.shoreA(), 1, nameB);
        pier(f, level, x0, z0, sea, f.shoreB(), f.shoreB() - f.tipB(), -1, nameA);
    }

    private static void pier(Ferry f, WorldGenLevel level, int x0, int z0, int sea, int shore, int len, int step, String to) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int deck = sea;
        boolean first = step > 0;
        int berthFrom = len - Ferries.BERTH - (first ? Ferries.SIDING : 0);
        Direction out = Direction.fromDelta(f.dx() * step, 0, f.dz() * step);
        for (int lx = 0; lx < 16; lx++)
            for (int lz = 0; lz < 16; lz++) {
                int x = x0 + lx, z = z0 + lz;
                int ox = x - f.x0(), oz = z - f.z0();
                int u = ox * f.dx() + oz * f.dz(), v = -ox * f.dz() + oz * f.dx();
                int w = (u - shore) * step;
                if (w < -ABUTMENT || w > len + 1 || v < DECK_L - 1 || v > Ferries.LANE + 2)
                    continue;
                if (v > DECK_R) {
                    // the berth's water: clear of anything vanilla grew there (kelp, lily pads)
                    if (w >= berthFrom - 1 && w <= len + 1)
                        for (int y = deck - 4; y <= deck + 3; y++) {
                            BlockState s = level.getBlockState(p.set(x, y, z));
                            if (y < deck && !s.getFluidState().isEmpty() && !s.is(Blocks.WATER))
                                level.setBlock(p, Blocks.WATER.defaultBlockState(), 2);
                            else if (y >= deck && !s.isAir())
                                level.setBlock(p, AIR, 2);
                        }
                    continue;
                }
                if (v < DECK_L || w > len)
                    continue;
                if (w < 0) {
                    // the abutment: stone from the bed (or the bank) up to the deck, the bank cleared above it
                    for (int y = deck - 1; y > deck - 12; y--) {
                        BlockState s = level.getBlockState(p.set(x, y, z));
                        if (!s.getFluidState().isEmpty() || s.isAir() || s.canBeReplaced())
                            level.setBlock(p, STONE, 2);
                        else if (y < deck - 2)
                            break;
                    }
                    level.setBlock(p.set(x, deck, z), w == -ABUTMENT || v == DECK_L || v == DECK_R ? STONE : DECK, 2);
                    for (int y = deck + 1; y <= deck + 5; y++)
                        level.setBlock(p.set(x, y, z), AIR, 2);
                    canopy(level, p, x, z, w, v, deck);
                    continue;
                }
                // the pier: planks on spruce posts every four blocks along its edges
                level.setBlock(p.set(x, deck, z), DECK, 2);
                for (int y = deck + 1; y <= deck + 4; y++) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    if (!s.isAir())
                        level.setBlock(p, AIR, 2);
                }
                if (w % 4 == 0 && (v == DECK_L || v == DECK_R))
                    for (int y = deck - 1; y > deck - 24; y--) {
                        BlockState s = level.getBlockState(p.set(x, y, z));
                        if (s.getFluidState().isEmpty() && !s.isAir() && !s.canBeReplaced())
                            break;
                        level.setBlock(p, POST, 2);
                    }
                // railings: along the outer edge and the head, and along the lane's side short of the berth
                boolean berth = w >= berthFrom;
                boolean rail = v == DECK_L || w == len || (v == DECK_R && !berth);
                if (rail) {
                    level.setBlock(p.set(x, deck + 1, z), FENCE, 2);
                    if (v == DECK_L && w % 8 == 4)
                        level.setBlock(p.set(x, deck + 2, z), LANTERN, 2);
                }
                // a lantern on a post at each end of the berth's opening
                if (v == DECK_R && (w == berthFrom || w == len)) {
                    level.setBlock(p.set(x, deck + 1, z), FENCE, 2);
                    level.setBlock(p.set(x, deck + 2, z), LANTERN, 2);
                }
            }
        // MTR's boat nodes on the lane: the berth's two ends, and the siding's far end at the first city
        int yn = nodeY(sea);
        int[] ws = first ? new int[] { berthFrom, len - Ferries.BERTH, len } : new int[] { len - Ferries.BERTH, len };
        for (int w : ws) {
            int u = shore + step * w;
            int x = f.x(u, Ferries.LANE), z = f.z(u, Ferries.LANE);
            if (x < x0 || x >= x0 + 16 || z < z0 || z >= z0 + 16)
                continue;
            BlockState node = MtrBlocks.of("boat_node", "facing", f.dx() != 0 ? "true" : "false", "is_22_5", "false",
                    "is_45", "false", "is_connected", "true");
            if (node == null)
                break;
            if (node.hasProperty(BlockStateProperties.WATERLOGGED))
                node = node.setValue(BlockStateProperties.WATERLOGGED, true);
            level.setBlock(p.set(x, yn, z), node, 2);
        }
        board(f, level, p, x0, z0, shore, step, deck, out, to);
    }

    /** The canopy over the abutment: four posts and a slab roof, a lantern hanging under it. */
    private static void canopy(WorldGenLevel level, BlockPos.MutableBlockPos p, int x, int z, int w, int v, int deck) {
        int w0 = -ABUTMENT + 1, w1 = -1;
        if (w < w0 || w > w1)
            return;
        boolean corner = (w == w0 || w == w1) && (v == DECK_L || v == DECK_R);
        if (corner)
            for (int y = deck + 1; y <= deck + 3; y++)
                level.setBlock(p.set(x, y, z), POST, 2);
        level.setBlock(p.set(x, deck + 4, z), corner ? DECK : ROOF, 2);
        if (w == (w0 + w1) / 2 && v == (DECK_L + DECK_R) / 2)
            level.setBlock(p.set(x, deck + 3, z), HANGING, 2);
    }

    /** The board on the canopy's landward post, facing the bank: FERRY to the far city. */
    private static void board(Ferry f, WorldGenLevel level, BlockPos.MutableBlockPos p, int x0, int z0, int shore,
            int step, int deck, Direction out, String to) {
        int u = shore + step * (-ABUTMENT + 1);
        Direction toBank = out.getOpposite();
        int x = f.x(u, DECK_L) + toBank.getStepX(), z = f.z(u, DECK_L) + toBank.getStepZ();
        if (x < x0 || x >= x0 + 16 || z < z0 || z >= z0 + 16)
            return;
        BlockState sign = Blocks.SPRUCE_WALL_SIGN.defaultBlockState()
                .setValue(net.minecraft.world.level.block.WallSignBlock.FACING, toBank);
        level.setBlock(p.set(x, deck + 2, z), sign, 2);
        if (level.getBlockEntity(p) instanceof net.minecraft.world.level.block.entity.SignBlockEntity s) {
            var front = s.getFrontText()
                    .setMessage(0, net.minecraft.network.chat.Component.literal("FERRY"))
                    .setMessage(1, net.minecraft.network.chat.Component.literal("to"))
                    .setMessage(2, net.minecraft.network.chat.Component.literal(to == null ? "the far shore" : to));
            s.frontText = front; // straight to the field: setText needs a level, null while generating
        }
    }
}
