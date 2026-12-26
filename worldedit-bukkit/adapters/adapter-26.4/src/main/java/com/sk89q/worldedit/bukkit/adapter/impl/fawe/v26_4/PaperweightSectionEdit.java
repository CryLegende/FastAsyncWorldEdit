package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import com.fastasyncworldedit.core.FaweCache;
import com.sk89q.worldedit.bukkit.adapter.impl.v26_4.PaperweightBlockMaterial;
import com.sk89q.worldedit.world.block.BlockTypesCache;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.WorldlyContainerHolder;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * What an edit changes in one section, worked out from what the section held. True as long as the section still holds it.
 */
final class PaperweightSectionEdit {

    static final int BLOCK_ENTITY = 1;
    static final int CONTAINER = 2;
    static final int POI = 4;
    private static final int HIDES = 8;
    /**
     * One of the blocks starts or stops hiding what is behind it
     */
    static final int VIEW = 16;
    /**
     * A block that a piston is pushing
     */
    static final int PUSHED = 32;

    /**
     * Up to this many blocks, they are set one by one in the section rather than put in a new one
     */
    private static final int FEW_BLOCKS = 32;
    private static final short[] NONE = {};
    private static final ThreadLocal<short[]> CELLS = ThreadLocal.withInitial(() -> new short[4096]);

    final int index;
    /**
     * The FAWE ordinals to set, by {@code y << 8 | z << 4 | x}, {@code __RESERVED__} where the edit leaves the block alone
     */
    final char[] set;
    /**
     * What the section held, or null if this is only a guess
     */
    @Nullable
    private final PaperweightContainerState<BlockState> state;
    final char[] before;
    final char[] after;
    /**
     * The blocks that really change, in order
     */
    final short[] cells;
    /**
     * Those whose light changes
     */
    final short[] lightCells;
    /**
     * What there is among the blocks that change, before and after
     */
    final int flags;
    /**
     * If one of the new blocks may bury an entity
     */
    final boolean buries;
    /**
     * The section to put in place of the current one, or null if the blocks are to be set in it
     */
    @Nullable
    final LevelChunkSection replacement;

    PaperweightSectionEdit(
            ServerLevel level,
            ChunkPos pos,
            int index,
            char[] set,
            @Nullable PaperweightContainerState<BlockState> state,
            char[] before,
            PalettedContainer<Holder<Biome>> biomes
    ) {
        this.index = index;
        this.set = set;
        this.state = state;
        this.before = before;
        this.after = before.clone();
        short[] found = CELLS.get();
        int count = 0;
        int lit = 0;
        int flags = 0;
        boolean buries = false;
        for (int i = 0; i < set.length; i++) {
            char to = set[i];
            if (to == BlockTypesCache.ReservedIDs.__RESERVED__) {
                continue;
            }
            char from = before[i];
            if (from == to) {
                continue;
            }
            after[i] = to;
            buries |= to > BlockTypesCache.ReservedIDs.VOID_AIR;
            found[count++] = (short) i;
            flags |= States.FLAGS[from] | States.FLAGS[to];
            if (States.hasDifferentLight(from, to)) {
                lit++;
            }
            if (((States.FLAGS[from] ^ States.FLAGS[to]) & HIDES) != 0) {
                flags |= VIEW;
            }
        }
        this.flags = flags;
        this.buries = buries;
        this.cells = count == 0 ? NONE : Arrays.copyOf(found, count);
        if (lit == count) {
            this.lightCells = cells;
        } else {
            short[] lightCells = new short[lit];
            for (int i = 0, j = 0; j < lit; i++) {
                short cell = cells[i];
                if (States.hasDifferentLight(before[cell], after[cell])) {
                    lightCells[j++] = cell;
                }
            }
            this.lightCells = lightCells;
        }
        this.replacement = count > FEW_BLOCKS ? build(level, pos, level.getSectionYFromSectionIndex(index), after, biomes) : null;
    }

    /**
     * {@return if the section still holds what this was worked out from}
     */
    boolean isRightFor(LevelChunkSection section) {
        return state != null && state.isStill(section.getStates());
    }

    /**
     * {@return if the edit changes the block of this cell}
     */
    boolean changes(int cell) {
        return before[cell] != after[cell];
    }

    boolean buries(int cell) {
        return changes(cell) && after[cell] > BlockTypesCache.ReservedIDs.VOID_AIR;
    }

    /**
     * {@return the changed positions as the game packs them}
     */
    short[] packedPositions() {
        short[] positions = new short[cells.length];
        for (int i = 0; i < positions.length; i++) {
            int cell = cells[i];
            positions[i] = (short) ((cell & 15) << 8 | cell & 0xF0 | cell >> 8);
        }
        return positions;
    }

    private static LevelChunkSection build(
            ServerLevel level,
            ChunkPos pos,
            int sectionY,
            char[] blocks,
            PalettedContainer<Holder<Biome>> biomes
    ) {
        int[] ids = FaweCache.INSTANCE.BLOCK_TO_PALETTE.get();
        int[] entries = FaweCache.INSTANCE.SECTION_BLOCKS.get();
        List<BlockState> palette = new ArrayList<>();
        char[] ordinals = new char[16];
        try {
            for (int i = 0; i < blocks.length; i++) {
                char ordinal = blocks[i];
                int id = ids[ordinal];
                if (id == Integer.MAX_VALUE) {
                    id = palette.size();
                    if (id == ordinals.length) {
                        ordinals = Arrays.copyOf(ordinals, id * 2);
                    }
                    ordinals[id] = ordinal;
                    ids[ordinal] = id;
                    palette.add(States.STATE[ordinal]);
                }
                entries[i] = id;
            }
        } finally {
            for (int i = 0; i < palette.size(); i++) {
                ids[ordinals[i]] = Integer.MAX_VALUE;
            }
        }
        int size = palette.size();
        long[] raw = size == 1 ? null : new SimpleBitStorage(Math.max(4, Mth.ceillog2(size)), blocks.length, entries).getRaw();
        PalettedContainer<BlockState> states = PalettedContainer.unpack(
                level.palettedContainerFactory().blockStatesStrategy(),
                new PalettedContainerRO.PackedData<>(palette, Optional.ofNullable(raw).map(Arrays::stream)),
                Blocks.AIR.defaultBlockState(),
                level.chunkPacketBlockController.getPresetBlockStates(level, pos, sectionY)
        ).getOrThrow();
        return new LevelChunkSection(states, biomes);
    }

    /**
     * What has to be known of each block state, by FAWE ordinal.
     */
    static final class States {

        static final BlockState[] STATE = new BlockState[BlockTypesCache.states.length];
        static final byte[] FLAGS = new byte[STATE.length];
        private static final short[] LIGHT = new short[STATE.length];

        static {
            for (int i = 0; i < STATE.length; i++) {
                BlockState state = ((PaperweightBlockMaterial) BlockTypesCache.states[i].getMaterial()).getState();
                STATE[i] = state;
                FLAGS[i] = (byte) ((state.hasBlockEntity() ? BLOCK_ENTITY : 0)
                        | (state.hasBlockEntity() || state.getBlock() instanceof WorldlyContainerHolder ? CONTAINER : 0)
                        | (PoiTypes.hasPoi(state) ? POI : 0)
                        | (state.isSolidRender() ? HIDES : 0)
                        | (state.is(Blocks.MOVING_PISTON) ? PUSHED : 0));
                LIGHT[i] = (short) (state.useShapeForLightOcclusion() ? -1 : state.getLightDampening() << 8 | state.getLightEmission());
            }
        }

        private static boolean hasDifferentLight(char from, char to) {
            return LIGHT[from] != LIGHT[to] || LIGHT[from] == -1;
        }

    }

}
