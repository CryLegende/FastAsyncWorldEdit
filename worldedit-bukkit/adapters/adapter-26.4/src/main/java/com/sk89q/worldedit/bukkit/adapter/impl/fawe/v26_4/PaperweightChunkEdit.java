package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.FaweCache;
import com.fastasyncworldedit.core.configuration.Settings;
import com.fastasyncworldedit.core.nbt.FaweCompoundTag;
import com.fastasyncworldedit.core.queue.IChunkSet;
import com.fastasyncworldedit.core.queue.implementation.QueueHandler;
import com.fastasyncworldedit.core.util.NbtUtils;
import com.sk89q.worldedit.internal.Constants;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.SideEffect;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BlockTypesCache;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortArraySet;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import org.apache.logging.log4j.Logger;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.enginehub.linbus.tree.LinCompoundTag;
import org.enginehub.linbus.tree.LinDoubleTag;
import org.enginehub.linbus.tree.LinFloatTag;
import org.enginehub.linbus.tree.LinListTag;
import org.enginehub.linbus.tree.LinStringTag;
import org.enginehub.linbus.tree.LinTagType;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.BLOCK_ENTITY;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.CONTAINER;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.POI;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.PUSHED;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.States.FLAGS;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.States.STATE;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightSectionEdit.VIEW;
import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightPlatformAdapter.createInput;

/**
 * The edit of one chunk. Any thread works it out beside the world; the main thread then puts it in the world at once.
 * <p>
 * The main thread first checks that each section still holds what the edit was worked out from. A section that does not, because a player,
 * a piston or a plant changed a block in the meantime, is worked out again there and then, when nothing else can change it. So the blocks
 * the edit leaves alone keep what was done to them, and history gets exactly what the edit replaced. Blocks, block entities, height maps,
 * light and points of interest change together, so nobody ever sees a part of them.
 */
final class PaperweightChunkEdit {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    private static final Heightmap.Types[] HEIGHTMAPS = {
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE
    };
    /**
     * How many sections may wait for the main thread, all edits together. Each takes about 30kB
     */
    private static final int MAX_WAITING_SECTIONS = 1024;
    private static final Semaphore WAITING_SECTIONS = new Semaphore(MAX_WAITING_SECTIONS, true);
    /**
     * Entities are created one by one on the main thread: those of a chunk that has many are spread over several tasks of this length
     */
    private static final long ENTITIES_NANOS = 200_000;

    private static final VarHandle SECTION = MethodHandles.arrayElementVarHandle(LevelChunkSection[].class);
    private static final VarHandle CHANGED_BLOCKS;
    private static final VarHandle HAS_CHANGED_BLOCKS;
    private static final VarHandle PATH_TYPES;
    /**
     * DivineMC works out which entities the walls hide from each player, and has to know when a wall changes
     */
    @Nullable
    private static final MethodHandle VIEW_CHANGED;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandles.Lookup holder = MethodHandles.privateLookupIn(ChunkHolder.class, lookup);
            CHANGED_BLOCKS = holder.findVarHandle(ChunkHolder.class, "changedBlocksPerSection", ShortSet[].class);
            HAS_CHANGED_BLOCKS = holder.findVarHandle(ChunkHolder.class, "hasChangedSections", boolean.class);
            PATH_TYPES = MethodHandles.privateLookupIn(PathTypeCache.class, lookup)
                    .findVarHandle(PathTypeCache.class, "pathTypes", PathType[].class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
        MethodHandle viewChanged = null;
        try {
            viewChanged = MethodHandles.lookup().unreflect(Class.forName("org.bxteam.divinemc.culling.EntityCullingManager").getMethod(
                    "onBlockChange",
                    Level.class,
                    BlockPos.class,
                    BlockState.class,
                    BlockState.class
            ));
        } catch (ReflectiveOperationException ignored) {
        }
        VIEW_CHANGED = viewChanged;
    }

    private final PaperweightGetBlocks get;
    private final PaperweightFaweAdapter adapter;
    private final ServerLevel level;
    private final LevelChunk chunk;
    private final ChunkPos pos;
    private final IChunkSet set;
    @Nullable
    private final PaperweightGetBlocks_Copy copy;
    /**
     * If the caller is the main thread: everything is then done on the spot
     */
    private final boolean onMainThread;

    private final PaperweightSectionEdit[] sections;
    /**
     * Data given for the blocks of each section, by cell
     */
    private final Int2ObjectMap<FaweCompoundTag>[] tiles;
    private final List<BlockEntity>[] newBlockEntities;
    private final PaperweightContainerState<Holder<Biome>>[] oldBiomes;
    private final PalettedContainer<Holder<Biome>>[] newBiomes;
    private Heights heights;
    /**
     * The sections that became empty, or no longer are
     */
    private final boolean[] emptinessChanged;
    /**
     * If this was worked out from an edit that is still waiting, not from the world
     */
    private boolean guessed;
    /**
     * If the players are to be sent the whole chunk rather than the blocks that changed
     */
    private boolean resend;

    @SuppressWarnings("unchecked")
    PaperweightChunkEdit(
            PaperweightGetBlocks get,
            PaperweightFaweAdapter adapter,
            LevelChunk chunk,
            IChunkSet set,
            @Nullable PaperweightGetBlocks_Copy copy
    ) {
        this.get = get;
        this.adapter = adapter;
        this.level = (ServerLevel) chunk.getLevel();
        this.chunk = chunk;
        this.pos = chunk.getPos();
        this.set = set;
        this.copy = copy;
        this.onMainThread = Fawe.isMainThread();
        int count = chunk.getSections().length;
        this.sections = new PaperweightSectionEdit[count];
        this.tiles = new Int2ObjectMap[count];
        this.newBlockEntities = new List[count];
        this.oldBiomes = new PaperweightContainerState[count];
        this.newBiomes = new PalettedContainer[count];
        this.emptinessChanged = new boolean[count];
    }

    /**
     * Work the edit out, then have the main thread do it.
     *
     * @param finalizer what to do afterwards, once the copy holds what was replaced
     * @param again     what to do if the chunk was unloaded in the meantime
     * @return the future of what is left to do, if anything
     */
    @Nullable
    Future<?> run(Runnable finalizer, Callable<Future<?>> again) throws Exception {
        if (onMainThread) {
            prepare();
            if (!place()) {
                return again.call();
            }
            for (Iterator<FaweCompoundTag> entities = set.entities().iterator(); entities.hasNext(); ) {
                placeEntity(entities);
            }
            finalizer.run();
            return null;
        }
        // What is ready but not placed yet stays in memory, so there has to be an end to it. The main thread waits for nobody
        int count = 0;
        for (int layer = set.getMinSectionPosition(); layer <= set.getMaxSectionPosition(); layer++) {
            count += set.hasSection(layer) ? 1 : 0;
        }
        int permits = Math.clamp(count, 1, MAX_WAITING_SECTIONS);
        WAITING_SECTIONS.acquire(permits);
        QueueHandler queue = Fawe.instance().getQueueHandler();
        PaperweightSectionEdit[] waiting = null;
        try {
            prepare();
            if (!changesNothing()) {
                // The main thread may replace some of them
                waiting = sections.clone();
                get.setWaiting(waiting);
            }
        } finally {
            if (waiting == null) {
                WAITING_SECTIONS.release(permits);
            }
        }
        if (waiting == null) {
            finalizer.run();
            return null;
        }
        PaperweightSectionEdit[] placed = waiting;
        return queue.sync((Callable<Future<?>>) () -> {
            boolean done;
            try {
                done = place();
            } catch (Throwable t) {
                throw get.failed(t);
            } finally {
                get.clearWaiting(placed);
                WAITING_SECTIONS.release(permits);
            }
            return done ? placeEntities(set.entities().iterator(), finalizer) : queue.submitToBlocking((Callable) again);
        });
    }

    /**
     * {@return if everything already was as the edit wants it when it was read, which leaves nothing to do}
     */
    private boolean changesNothing() {
        if (guessed || !set.entities().isEmpty() || !set.getEntityRemoves().isEmpty()) {
            return false;
        }
        for (int i = 0; i < sections.length; i++) {
            if (newBiomes[i] != null || tiles[i] != null || sections[i] != null && sections[i].cells.length > 0) {
                return false;
            }
        }
        if (copy != null) {
            for (PaperweightSectionEdit section : sections) {
                if (section != null) {
                    copy.storeSection(section.index, section.before);
                }
            }
        }
        return true;
    }

    private void prepare() {
        for (Map.Entry<BlockVector3, FaweCompoundTag> entry : set.tiles().entrySet()) {
            BlockVector3 at = entry.getKey();
            int index = level.getSectionIndex(at.y());
            if (index >= 0 && index < sections.length) {
                if (tiles[index] == null) {
                    tiles[index] = new Int2ObjectOpenHashMap<>();
                }
                tiles[index].put((at.y() & 15) << 8 | (at.z() & 15) << 4 | at.x() & 15, entry.getValue());
            }
        }
        for (int i = 0; i < sections.length; i++) {
            int layer = level.getSectionYFromSectionIndex(i);
            if (set.hasBiomes() && set.hasBiomes(layer)) {
                editBiomes(i);
            }
            char[] blocks = set.hasSection(layer) ? set.loadIfPresent(layer) : null;
            if (blocks == null && tiles[i] != null) {
                blocks = FaweCache.INSTANCE.EMPTY_CHAR_4096;
            }
            if (blocks != null) {
                edit(i, blocks, onMainThread ? null : get.getWaiting(i));
            }
        }
        heights = new Heights();
    }

    /**
     * @param previous an edit of this section that is still waiting for the main thread, which will do it before this one
     */
    @SuppressWarnings("unchecked")
    private void edit(int i, char[] blocks, @Nullable PaperweightSectionEdit previous) {
        guessed |= previous != null;
        LevelChunkSection section = previous != null && previous.replacement != null ? previous.replacement : chunk.getSections()[i];
        PaperweightContainerState<BlockState> state = null;
        char[] before;
        if (previous != null && previous.replacement == null) {
            // Set block by block, it does not tell which arrays the section will have: the main thread will have to work this out again
            before = previous.after;
        } else {
            state = PaperweightContainerState.read(section.getStates());
            before = adapter.toOrdinals(state);
        }
        PalettedContainer<Holder<Biome>> biomes = newBiomes[i] != null
                ? newBiomes[i]
                : (PalettedContainer<Holder<Biome>>) section.getBiomes();
        do {
            sections[i] = new PaperweightSectionEdit(level, pos, i, blocks, state, before, biomes);
            newBlockEntities[i] = createBlockEntities(sections[i]);
        } while (removeGhosts(sections[i], newBlockEntities[i]));
    }

    /**
     * A block that a piston is pushing is nothing without its data, and nobody could break it. A copy may have it without: its blocks and
     * their data are not read at the same time. The game removes such a block as well.
     *
     * @return if there were some: the edit then has to be worked out without them
     */
    private boolean removeGhosts(PaperweightSectionEdit section, @Nullable List<BlockEntity> created) {
        if ((section.flags & PUSHED) == 0) {
            return false;
        }
        Set<BlockPos> complete = new HashSet<>();
        if (created != null) {
            created.forEach(blockEntity -> complete.add(blockEntity.getBlockPos()));
        }
        boolean any = false;
        for (short cell : section.cells) {
            if ((FLAGS[section.after[cell]] & PUSHED) != 0 && !complete.contains(blockPos(section.index, cell))) {
                section.set[cell] = BlockTypesCache.ReservedIDs.AIR;
                any = true;
            }
        }
        return any;
    }

    @SuppressWarnings("unchecked")
    private void editBiomes(int i) {
        oldBiomes[i] = PaperweightContainerState.read((PalettedContainer<Holder<Biome>>) chunk.getSections()[i].getBiomes());
        PalettedContainer<Holder<Biome>> biomes = oldBiomes[i].container().copy();
        BiomeType[] cells = set.getBiomes()[level.getSectionYFromSectionIndex(i) - set.getMinSectionPosition()];
        PaperweightPlatformAdapter.fillBiomeCells(biomes, cells, adapter.getBiomeIdMap(level));
        newBiomes[i] = biomes;
    }

    @Nullable
    private List<BlockEntity> createBlockEntities(PaperweightSectionEdit section) {
        Int2ObjectMap<FaweCompoundTag> tiles = this.tiles[section.index];
        if (tiles == null && (section.flags & BLOCK_ENTITY) == 0) {
            return null;
        }
        List<BlockEntity> created = new ArrayList<>();
        for (short cell : section.cells) {
            createBlockEntity(section, cell, tiles == null ? null : tiles.get(cell), created);
        }
        if (tiles != null) {
            for (Int2ObjectMap.Entry<FaweCompoundTag> entry : tiles.int2ObjectEntrySet()) {
                if (!section.changes(entry.getIntKey())) {
                    createBlockEntity(section, entry.getIntKey(), entry.getValue(), created);
                }
            }
        }
        return created.isEmpty() ? null : created;
    }

    private void createBlockEntity(PaperweightSectionEdit section, int cell, @Nullable FaweCompoundTag tile, List<BlockEntity> to) {
        char ordinal = section.after[cell];
        if ((FLAGS[ordinal] & BLOCK_ENTITY) == 0) {
            return;
        }
        BlockState state = STATE[ordinal];
        BlockPos at = blockPos(section.index, cell);
        BlockEntity blockEntity = ((EntityBlock) state.getBlock()).newBlockEntity(at, state);
        if (tile != null) {
            LinCompoundTag tag = tile.linTag().toBuilder().putInt("x", at.getX()).putInt("y", at.getY()).putInt("z", at.getZ()).build();
            try {
                if (blockEntity == null) {
                    // A block being pushed by a piston only exists with its data
                    blockEntity = BlockEntity.loadStatic(at, state, (CompoundTag) adapter.fromNativeLin(tag), level.registryAccess());
                } else {
                    blockEntity.loadWithComponents(createInput(tag));
                }
            } catch (RuntimeException e) {
                LOGGER.error("Invalid data for {} at {} in world {}: {}", state, at, level.getWorld().getName(), tag, e);
            }
        }
        if (blockEntity != null) {
            to.add(blockEntity);
        }
    }

    private BlockPos blockPos(int section, int cell) {
        return new BlockPos(
                pos.getMinBlockX() + (cell & 15),
                SectionPos.sectionToBlockCoord(level.getSectionYFromSectionIndex(section)) + (cell >> 8),
                pos.getMinBlockZ() + (cell >> 4 & 15)
        );
    }

    /**
     * {@return the edit of the section this block is in, if it is in this chunk}
     */
    @Nullable
    private PaperweightSectionEdit sectionOf(BlockPos at) {
        int index = level.getSectionIndex(at.getY());
        return at.getX() >> 4 == pos.x() && at.getZ() >> 4 == pos.z() && index >= 0 && index < sections.length ? sections[index] : null;
    }

    private static int cellOf(BlockPos at) {
        return (at.getY() & 15) << 8 | (at.getZ() & 15) << 4 | at.getX() & 15;
    }

    /**
     * Put the edit in the world. Only the main thread may, and not while worlds are ticking: nothing else can then change a block.
     *
     * @return false if the chunk is no longer the one in the world, in which case nothing was done
     */
    private boolean place() {
        PaperweightPlatformAdapter.checkWorld(level);
        if (level.getChunkSource().getChunkAtIfLoadedImmediately(pos.x(), pos.z()) != chunk) {
            return false;
        }
        // First, as a plugin may do anything when an inventory closes
        attempt("closing inventories", this::closeInventories);
        LevelChunkSection[] live = chunk.getSections();
        boolean sameBlocks = true;
        for (int i = 0; i < sections.length; i++) {
            boolean sameBiomes = oldBiomes[i] == null || oldBiomes[i].isStill(live[i].getBiomes());
            if (!sameBiomes) {
                editBiomes(i);
            }
            if (sections[i] != null && !(sameBiomes && sections[i].isRightFor(live[i]))) {
                edit(i, sections[i].set, null);
                sameBlocks = false;
            }
        }
        if (!sameBlocks) {
            attempt("closing inventories", this::closeInventories);
        }
        if (!sameBlocks || !heights.areStill(live)) {
            heights = new Heights();
        }

        // From here on only what others attach to these changes may fail, and it must not leave the chunk half done
        removeBlockEntities();
        int changed = 0;
        for (int i = 0; i < sections.length; i++) {
            changed += placeSection(live, i);
        }
        heights.apply();
        placeBlockEntities();
        forgetUselessTiles();
        updatePointsOfInterest();
        chunk.markUnsaved();
        attempt("removing entities", this::removeEntities);
        if (changed > 0) {
            attempt("notifying hoppers", this::notifyHoppers);
            // Mobs remember what they can walk on, by position
            Arrays.fill((PathType[]) PATH_TYPES.get(level.getPathTypeCache()), null);
        }
        int blocks = changed;
        attempt("telling the players", () -> tellPlayers(blocks));
        attempt("lighting", this::light);
        return true;
    }

    private void attempt(String doing, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            warn(doing, t);
        }
    }

    @SuppressWarnings("unchecked")
    private int placeSection(LevelChunkSection[] live, int i) {
        PaperweightSectionEdit section = sections[i];
        LevelChunkSection current = live[i];
        if (section != null) {
            boolean wasEmpty = current.hasOnlyAir();
            if (section.replacement != null) {
                if (newBiomes[i] == null && section.replacement.getBiomes() != current.getBiomes()) {
                    PaperweightPlatformAdapter.setBiomesToChunkSection(
                            section.replacement,
                            (PalettedContainer<Holder<Biome>>) current.getBiomes()
                    );
                }
                SECTION.setRelease(live, i, section.replacement);
            } else {
                for (short cell : section.cells) {
                    current.setBlockState(cell & 15, cell >> 8, cell >> 4 & 15, STATE[section.after[cell]]);
                }
            }
            emptinessChanged[i] = wasEmpty != live[i].hasOnlyAir();
            if (emptinessChanged[i]) {
                level.getChunkSource().onSectionEmptinessChanged(
                        pos.x(),
                        level.getSectionYFromSectionIndex(i),
                        pos.z(),
                        live[i].hasOnlyAir()
                );
            }
            if (copy != null) {
                copy.storeSection(i, section.before);
            }
        }
        if (newBiomes[i] != null) {
            if (copy != null) {
                copy.storeBiomes(i, oldBiomes[i].container());
            }
            PaperweightPlatformAdapter.setBiomesToChunkSection(live[i], newBiomes[i]);
        }
        return section == null ? 0 : section.cells.length;
    }

    /**
     * Whoever looks into a chest that the edit removes would go on taking from what is then only in the history.
     */
    private void closeInventories() {
        List<HumanEntity> viewers = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
            if (entry.getValue() instanceof Container container && !container.getViewers().isEmpty() && isReplaced(entry.getKey())) {
                viewers.addAll(container.getViewers());
            }
        }
        viewers.forEach(HumanEntity::closeInventory);
    }

    /**
     * {@return if the edit replaces the block entity there, if there is one}
     */
    private boolean isReplaced(BlockPos at) {
        PaperweightSectionEdit section = sectionOf(at);
        int cell = cellOf(at);
        return section != null && (section.changes(cell) || tiles[section.index] != null && tiles[section.index].containsKey(cell));
    }

    private void removeBlockEntities() {
        Map<BlockPos, CompoundTag> pending = PaperweightPlatformAdapter.getPendingBlockEntities(chunk);
        if (chunk.getBlockEntities().isEmpty() && pending.isEmpty()) {
            return;
        }
        List<BlockPos> replaced = new ArrayList<>();
        for (Set<BlockPos> all : List.of(chunk.getBlockEntities().keySet(), pending.keySet())) {
            for (BlockPos at : all) {
                if (isReplaced(at)) {
                    replaced.add(at);
                }
            }
        }
        for (BlockPos at : replaced) {
            try {
                BlockEntity blockEntity = chunk.getBlockEntity(at);
                if (blockEntity == null) {
                    continue;
                }
                if (copy != null) {
                    copy.storeTile(blockEntity);
                }
                chunk.removeBlockEntity(at);
            } catch (Throwable t) {
                warn("removing the block entity at " + at.toShortString(), t);
            }
        }
    }

    private void placeBlockEntities() {
        for (List<BlockEntity> created : newBlockEntities) {
            if (created == null) {
                continue;
            }
            for (BlockEntity blockEntity : created) {
                try {
                    chunk.addAndRegisterBlockEntity(blockEntity);
                } catch (Throwable t) {
                    warn("placing the block entity at " + blockEntity.getBlockPos().toShortString(), t);
                }
            }
        }
    }

    /**
     * Data given for a block that cannot have any was not placed, and does not belong in history. A copy of a block that a piston was
     * pushing may have some.
     */
    private void forgetUselessTiles() {
        set.tiles().keySet().removeIf(at -> {
            int index = level.getSectionIndex(at.y());
            return index < 0 || index >= sections.length
                    || (FLAGS[sections[index].after[(at.y() & 15) << 8 | (at.z() & 15) << 4 | at.x() & 15]] & BLOCK_ENTITY) == 0;
        });
    }

    private void updatePointsOfInterest() {
        for (PaperweightSectionEdit section : sections) {
            if (section == null || (section.flags & POI) == 0) {
                continue;
            }
            for (short cell : section.cells) {
                char before = section.before[cell];
                char after = section.after[cell];
                if (((FLAGS[before] | FLAGS[after]) & POI) != 0) {
                    try {
                        level.updatePOIOnBlockStateChange(blockPos(section.index, cell), STATE[before], STATE[after]);
                    } catch (Throwable t) {
                        warn("updating the point of interest at " + blockPos(section.index, cell).toShortString(), t);
                    }
                }
            }
        }
    }

    /**
     * Remove the entities the edit removes, and those its blocks bury.
     */
    private void removeEntities() {
        Set<UUID> toRemove = set.getEntityRemoves();
        List<Entity> removed = new ArrayList<>();
        if (!toRemove.isEmpty()) {
            for (UUID uuid : List.copyOf(toRemove)) {
                Entity entity = level.getEntities().get(uuid);
                if (entity != null && (entity.chunkPosition().equals(pos)
                        || Settings.settings().EXPERIMENTAL.REMOVE_ENTITY_FROM_WORLD_ON_CHUNK_FAIL)) {
                    removed.add(entity);
                } else {
                    // Only what is really removed goes to history
                    toRemove.remove(uuid);
                }
            }
        }
        if (!Settings.settings().EXPERIMENTAL.KEEP_ENTITIES_IN_BLOCKS && buries()) {
            for (Entity entity : List.copyOf(PaperweightPlatformAdapter.getEntities(chunk))) {
                BlockPos at = entity.blockPosition();
                PaperweightSectionEdit section = sectionOf(at);
                if (section != null && section.buries(cellOf(at)) && !(entity instanceof Player) && !entity.isPassenger()
                        && entity.getEncodeId() != null && !toRemove.contains(entity.getUUID())) {
                    removed.add(entity);
                    set.removeEntity(entity.getUUID());
                }
            }
        }
        for (Entity entity : removed) {
            try {
                if (copy != null) {
                    copy.storeEntity(entity);
                }
                // The game would drop what is now in history
                if (entity instanceof ContainerEntity container) {
                    container.clearItemStacks();
                }
                if (entity instanceof AbstractBoat boat && boat.isLeashed()) {
                    boat.removeLeash();
                }
                entity.discard();
            } catch (Throwable t) {
                warn("removing entity " + entity.getUUID(), t);
            }
        }
    }

    private boolean buries() {
        for (PaperweightSectionEdit section : sections) {
            if (section != null && section.buries) {
                return true;
            }
        }
        return false;
    }

    /**
     * A hopper remembers what is above it and in front of it until the game tells it that this changed.
     */
    private void notifyHoppers() {
        List<BlockEntity> hoppers = new ArrayList<>();
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (blockEntity instanceof HopperBlockEntity) {
                BlockPos at = blockEntity.getBlockPos();
                if (isChanged(at.above()) || isChanged(at.relative(blockEntity.getBlockState().getValue(HopperBlock.FACING)))) {
                    hoppers.add(blockEntity);
                }
            }
        }
        for (BlockEntity hopper : hoppers) {
            notifyHopper(hopper.getBlockPos(), hopper.getBlockState());
        }
        for (PaperweightSectionEdit section : sections) {
            if (section == null || (section.flags & CONTAINER) == 0) {
                continue;
            }
            for (short cell : section.cells) {
                int x = cell & 15;
                int z = cell >> 4 & 15;
                if ((x == 0 || x == 15 || z == 0 || z == 15)
                        && ((FLAGS[section.before[cell]] | FLAGS[section.after[cell]]) & CONTAINER) != 0) {
                    BlockPos at = blockPos(section.index, cell);
                    for (Direction side : Direction.Plane.HORIZONTAL) {
                        BlockPos next = at.relative(side);
                        if (next.getX() >> 4 == pos.x() && next.getZ() >> 4 == pos.z()) {
                            continue;
                        }
                        BlockState state = level.getBlockStateIfLoaded(next);
                        if (state != null && state.is(Blocks.HOPPER) && state.getValue(HopperBlock.FACING) == side.getOpposite()) {
                            notifyHopper(next, state);
                        }
                    }
                }
            }
        }
    }

    private boolean isChanged(BlockPos at) {
        PaperweightSectionEdit section = sectionOf(at);
        return section != null && section.changes(cellOf(at));
    }

    private void notifyHopper(BlockPos at, BlockState hopper) {
        try {
            hopper.handleNeighborChanged(level, at, Blocks.AIR, null, false);
        } catch (Throwable t) {
            warn("notifying the hopper at " + at.toShortString(), t);
        }
    }

    private void tellPlayers(int changed) {
        if (VIEW_CHANGED != null) {
            for (PaperweightSectionEdit section : sections) {
                if (section != null && (section.flags & VIEW) != 0) {
                    try {
                        VIEW_CHANGED.invoke(
                                (Level) level,
                                blockPos(section.index, 0x888),
                                Blocks.AIR.defaultBlockState(),
                                Blocks.STONE.defaultBlockState()
                        );
                    } catch (Throwable t) {
                        warn("telling which entities can be seen", t);
                    }
                }
            }
        }
        PaperweightChunkUpdates updates = PaperweightChunkUpdates.of(level);
        ChunkHolder holder = PaperweightChunkUpdates.holder(level, pos.x(), pos.z());
        if (holder == null || !holder.moonrise$hasChunkBeenSent()) {
            return;
        }
        if (changed > Settings.settings().QUEUE.CHUNK_PACKET_BLOCKS) {
            resend = true;
            return;
        }
        for (PalettedContainer<Holder<Biome>> biomes : newBiomes) {
            if (biomes != null) {
                updates.sendBiomes(level, pos);
                break;
            }
        }
        if (holder.getChunkToSend() == null) {
            return;
        }
        // The game sends them when the world ticks, with its own changes. It also knows which players are too far to need them at once
        ShortSet[] changedBlocks = (ShortSet[]) CHANGED_BLOCKS.get(holder);
        for (int i = 0; i < sections.length; i++) {
            PaperweightSectionEdit section = sections[i];
            if (section == null) {
                continue;
            }
            if (section.cells.length > 0) {
                short[] positions = section.packedPositions();
                if (changedBlocks[i] == null) {
                    changedBlocks[i] = new ShortArraySet(positions);
                } else {
                    // Looking for a position in an array takes as long as the array is
                    ShortSet all = new ShortOpenHashSet(changedBlocks[i].size() + positions.length);
                    all.addAll(changedBlocks[i]);
                    all.addAll(ShortArrayList.wrap(positions));
                    changedBlocks[i] = all;
                }
                HAS_CHANGED_BLOCKS.set(holder, true);
            }
            if (newBlockEntities[i] != null) {
                for (BlockEntity blockEntity : newBlockEntities[i]) {
                    if (!section.changes(cellOf(blockEntity.getBlockPos()))) {
                        holder.blockChanged(blockEntity.getBlockPos());
                    }
                }
            }
        }
        level.getChunkSource().onChunkReadyToSend(holder);
    }

    /**
     * Only asks for it, but at once, as the game does. The light engine may be going through these blocks already, for something that
     * changed around them: it has to know which sections are no longer empty.
     */
    private void light() {
        short[][] cells = new short[sections.length][];
        if (Settings.settings().LIGHTING.MODE != 0 && set.getSideEffectSet().shouldApply(SideEffect.LIGHTING)) {
            for (int i = 0; i < sections.length; i++) {
                cells[i] = sections[i] == null ? null : sections[i].lightCells;
            }
        }
        PaperweightChunkUpdates.of(level).light(level, chunk, cells, emptinessChanged, resend);
    }

    /**
     * On the main thread, create the entities, over several ticks if there are many.
     */
    private Future<?> placeEntities(Iterator<FaweCompoundTag> entities, Runnable finalizer) {
        long start = System.nanoTime();
        QueueHandler queue = Fawe.instance().getQueueHandler();
        while (entities.hasNext()) {
            placeEntity(entities);
            if (System.nanoTime() - start > ENTITIES_NANOS && entities.hasNext()) {
                return queue.syncLater(() -> placeEntities(entities, finalizer));
            }
        }
        return queue.async(finalizer, null);
    }

    private void placeEntity(Iterator<FaweCompoundTag> entities) {
        final FaweCompoundTag nativeTag = entities.next();
        try {
            final LinCompoundTag linTag = nativeTag.linTag();
            final LinStringTag idTag = linTag.findTag("Id", LinTagType.stringTag());
            final LinListTag<LinDoubleTag> posTag = linTag.findListTag("Pos", LinTagType.doubleTag());
            final LinListTag<LinFloatTag> rotTag = linTag.findListTag("Rotation", LinTagType.floatTag());
            if (idTag == null || posTag == null || rotTag == null) {
                LOGGER.error("Unknown entity tag: {}", nativeTag);
                return;
            }
            final double x = posTag.get(0).valueAsDouble();
            final double y = posTag.get(1).valueAsDouble();
            final double z = posTag.get(2).valueAsDouble();
            final float yaw = rotTag.get(0).valueAsFloat();
            final float pitch = rotTag.get(1).valueAsFloat();
            final String id = idTag.value();

            EntityType<?> type = level.registryAccess()
                    .lookupOrThrow(Registries.ENTITY_TYPE)
                    .getOptional(Identifier.parse(id))
                    .orElse(null);
            Entity entity = type == null ? null : type.create(level, EntitySpawnReason.COMMAND);
            if (entity == null) {
                return;
            }
            final LinCompoundTag.Builder toLoad = linTag.toBuilder();
            for (final String name : Constants.NO_COPY_ENTITY_NBT_FIELDS) {
                toLoad.remove(name);
            }
            entity.load(createInput(toLoad.build()));
            entity.absSnapTo(x, y, z, yaw, pitch);
            entity.setUUID(NbtUtils.uuid(nativeTag));
            boolean added;
            if (set.getSideEffectSet().shouldApply(SideEffect.ENTITY_EVENTS)) {
                added = level.addFreshEntity(entity, CreatureSpawnEvent.SpawnReason.CUSTOM);
            } else {
                entity.spawnReason = CreatureSpawnEvent.SpawnReason.CUSTOM;
                entity.generation = false;
                added = level.moonrise$getEntityLookup().addNewEntity(entity, false);
            }
            if (!added) {
                LOGGER.warn("Could not create entity {} in world {} at {},{},{}", id, level.getWorld().getName(), x, y, z);
                // Unsuccessful create should not be saved to history
                entities.remove();
            }
        } catch (Throwable t) {
            warn("creating an entity", t);
            entities.remove();
        }
    }

    private void warn(String doing, Throwable t) {
        LOGGER.error("Error {} while editing chunk {},{} in world {}", doing, pos.x(), pos.z(), level.getWorld().getName(), t);
    }

    /**
     * The height maps of the chunk after the edit. Only the columns it reaches the top of are worked out.
     */
    private final class Heights {

        private final long[][] before = new long[HEIGHTMAPS.length][];
        private final long[][] after = new long[HEIGHTMAPS.length][];
        /**
         * The sections the edit leaves alone that had to be read to find a new top
         */
        private final PaperweightContainerState<?>[] read = new PaperweightContainerState[sections.length];
        private final char[][] blocks = new char[sections.length][];

        private Heights() {
            int[] highest = new int[256];
            Arrays.fill(highest, -1);
            boolean any = false;
            for (PaperweightSectionEdit section : sections) {
                if (section != null) {
                    blocks[section.index] = section.after;
                    for (short cell : section.cells) {
                        highest[cell & 255] = section.index << 4 | cell >> 8;
                        any = true;
                    }
                }
            }
            if (!any) {
                return;
            }
            for (int type = 0; type < HEIGHTMAPS.length; type++) {
                Heightmap heightmap = chunk.heightmaps.get(HEIGHTMAPS[type]);
                if (heightmap == null) {
                    continue;
                }
                before[type] = heightmap.getRawData().clone();
                long[] raw = before[type].clone();
                SimpleBitStorage heights = new SimpleBitStorage(Mth.ceillog2(chunk.getHeight() + 1), 256, raw);
                for (int column = 0; column < 256; column++) {
                    // One above the highest block that counts
                    int height = heights.get(column);
                    if (highest[column] < 0 || highest[column] < height - 1) {
                        continue;
                    }
                    int y = Math.max(highest[column], height - 1);
                    while (y >= 0) {
                        char[] section = blocks(y >> 4);
                        if (section == null) {
                            y = (y >> 4 << 4) - 1;
                        } else if (HEIGHTMAPS[type].isOpaque().test(STATE[section[(y & 15) << 8 | column]])) {
                            break;
                        } else {
                            y--;
                        }
                    }
                    if (y + 1 != height) {
                        heights.set(column, y + 1);
                        after[type] = raw;
                    }
                }
            }
        }

        /**
         * {@return the blocks of a section, null if it is empty}
         */
        @Nullable
        private char[] blocks(int index) {
            if (blocks[index] == null && read[index] == null) {
                LevelChunkSection section = chunk.getSections()[index];
                PaperweightContainerState<BlockState> state = PaperweightContainerState.read(section.getStates());
                read[index] = state;
                if (state.raw().length > 0 || !state.entries().getFirst().isAir()) {
                    blocks[index] = adapter.toOrdinals(state);
                }
            }
            return blocks[index];
        }

        private boolean areStill(LevelChunkSection[] live) {
            for (int type = 0; type < HEIGHTMAPS.length; type++) {
                if (before[type] != null && !Arrays.equals(chunk.heightmaps.get(HEIGHTMAPS[type]).getRawData(), before[type])) {
                    return false;
                }
            }
            for (int i = 0; i < read.length; i++) {
                if (read[i] != null && !read[i].isStill(live[i].getStates())) {
                    return false;
                }
            }
            return true;
        }

        private void apply() {
            for (int type = 0; type < HEIGHTMAPS.length; type++) {
                if (after[type] != null) {
                    chunk.heightmaps.get(HEIGHTMAPS[type]).setRawData(chunk, HEIGHTMAPS[type], after[type]);
                }
            }
        }

    }

}
