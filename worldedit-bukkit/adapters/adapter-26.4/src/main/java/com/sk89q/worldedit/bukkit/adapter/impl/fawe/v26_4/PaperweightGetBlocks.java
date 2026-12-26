package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import com.fastasyncworldedit.bukkit.adapter.AbstractBukkitGetBlocks;
import com.fastasyncworldedit.bukkit.adapter.NativeEntityFunctionSet;
import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.FaweCache;
import com.fastasyncworldedit.core.extent.processor.heightmap.HeightMapType;
import com.fastasyncworldedit.core.internal.exception.FaweException;
import com.fastasyncworldedit.core.math.BitArrayUnstretched;
import com.fastasyncworldedit.core.nbt.FaweCompoundTag;
import com.fastasyncworldedit.core.queue.IChunk;
import com.fastasyncworldedit.core.queue.IChunkSet;
import com.fastasyncworldedit.core.queue.IQueueExtent;
import com.fastasyncworldedit.core.util.MathMan;
import com.fastasyncworldedit.core.util.TaskManager;
import com.fastasyncworldedit.core.util.collection.AdaptedMap;
import com.google.common.util.concurrent.RateLimiter;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.BukkitEntity;
import com.sk89q.worldedit.bukkit.WorldEditPlugin;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.world.biome.BiomeType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.apache.logging.log4j.Logger;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;

import static com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4.PaperweightPlatformAdapter.createOutput;

public class PaperweightGetBlocks extends AbstractBukkitGetBlocks<ServerLevel, LevelChunk> {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    private static final int MAX_ATTEMPTS = 5;
    /**
     * Something that makes a chunk fail usually makes many of them fail
     */
    private static final RateLimiter FAILURES_TO_LOG = RateLimiter.create(2);
    private static final Function<BlockPos, BlockVector3> posNms2We = v -> BlockVector3.at(v.getX(), v.getY(), v.getZ());
    public static final Function<BlockEntity, FaweCompoundTag> NMS_TO_TILE = ((PaperweightFaweAdapter) WorldEditPlugin
            .getInstance()
            .getBukkitImplAdapter()).blockEntityToCompoundTag();
    private final PaperweightFaweAdapter adapter = ((PaperweightFaweAdapter) WorldEditPlugin
            .getInstance()
            .getBukkitImplAdapter());
    /**
     * The edits of each section that are still waiting for the main thread
     */
    private final AtomicReferenceArray<PaperweightSectionEdit> waiting = new AtomicReferenceArray<>(getSectionCount());
    private volatile LevelChunk levelChunk;
    @Nullable
    private volatile Map<BlockPos, BlockEntity> blockEntities;
    private volatile DataLayer[] blockLight;
    private volatile DataLayer[] skyLight;

    public PaperweightGetBlocks(World world, int chunkX, int chunkZ) {
        this(((CraftWorld) world).getHandle(), chunkX, chunkZ);
    }

    public PaperweightGetBlocks(ServerLevel serverLevel, int chunkX, int chunkZ) {
        super(serverLevel, chunkX, chunkZ, serverLevel.getMinY(), serverLevel.getMaxY() - 1);
        this.skyLight = new DataLayer[getSectionCount()];
        this.blockLight = new DataLayer[getSectionCount()];
    }

    @Override
    public void setLightingToGet(char[][] light, int minSectionPosition, int maxSectionPosition) {
        if (light != null) {
            try {
                fillLightNibble(light, LightLayer.BLOCK, minSectionPosition, maxSectionPosition);
            } catch (Throwable e) {
                LOGGER.error("Error setting lighting to get", e);
            }
        }
    }

    @Override
    public void setSkyLightingToGet(char[][] light, int minSectionPosition, int maxSectionPosition) {
        if (light != null) {
            try {
                fillLightNibble(light, LightLayer.SKY, minSectionPosition, maxSectionPosition);
            } catch (Throwable e) {
                LOGGER.error("Error setting sky lighting to get", e);
            }
        }
    }

    @Override
    public void setHeightmapToGet(HeightMapType type, int[] data) {
        // height + 1 to match server internal
        BitArrayUnstretched bitArray = new BitArrayUnstretched(MathMan.log2nlz(getChunk().getHeight() + 1), 256);
        bitArray.fromRaw(data);
        Heightmap.Types nativeType = Heightmap.Types.valueOf(type.name());
        Heightmap heightMap = getChunk().heightmaps.get(nativeType);
        heightMap.setRawData(getChunk(), nativeType, bitArray.getData());
    }

    @Override
    public BiomeType getBiomeType(int x, int y, int z) {
        LevelChunkSection section = getChunk().getSections()[(y >> 4) - getMinSectionPosition()];
        // 26.4 stores biomes per block, so the section takes block-local coordinates
        Holder<Biome> biomes = section.getBiome(x & 15, y & 15, z & 15);
        return PaperweightPlatformAdapter.adapt(biomes, serverLevel);
    }

    @Override
    public void removeSectionLighting(int layer, boolean sky) {
        SectionPos sectionPos = SectionPos.of(getChunk().getPos(), layer);
        DataLayer dataLayer = serverLevel.getChunkSource().getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(
                sectionPos);
        if (dataLayer != null) {
            synchronized (dataLayer) {
                byte[] bytes = dataLayer.getData();
                Arrays.fill(bytes, (byte) 0);
            }
        }
        if (sky) {
            SectionPos sectionPos1 = SectionPos.of(getChunk().getPos(), layer);
            DataLayer dataLayer1 = serverLevel
                    .getChunkSource()
                    .getLightEngine()
                    .getLayerListener(LightLayer.SKY)
                    .getDataLayerData(sectionPos1);
            if (dataLayer1 != null) {
                    synchronized (dataLayer1) {
                    byte[] bytes = dataLayer1.getData();
                    Arrays.fill(bytes, (byte) 0);
                }
            }
        }
    }

    @Override
    public FaweCompoundTag tile(final int x, final int y, final int z) {
        BlockPos pos = new BlockPos((x & 15) + (chunkX << 4), y, (z & 15) + (chunkZ << 4));
        BlockEntity blockEntity;
        if (Fawe.isTickThread()) {
            // This also creates those that were loaded as data only
            blockEntity = getChunk().getBlockEntity(pos);
        } else {
            Map<BlockPos, BlockEntity> read = blockEntities;
            if (read == null) {
                blockEntities = read = PaperweightPlatformAdapter.getBlockEntities(getChunk());
            }
            blockEntity = read.get(pos);
        }
        return blockEntity == null ? null : NMS_TO_TILE.apply(blockEntity);
    }

    @Override
    public Map<BlockVector3, FaweCompoundTag> tiles() {
        Map<BlockPos, BlockEntity> nmsTiles = PaperweightPlatformAdapter.getBlockEntities(getChunk());
        if (nmsTiles.isEmpty()) {
            return Collections.emptyMap();
        }
        return AdaptedMap.immutable(nmsTiles, posNms2We, NMS_TO_TILE);
    }

    @Override
    public int getSkyLight(int x, int y, int z) {
        int layer = y >> 4;
        int alayer = layer - getMinSectionPosition();
        if (skyLight[alayer] == null) {
            SectionPos sectionPos = SectionPos.of(getChunk().getPos(), layer);
            DataLayer dataLayer =
                    serverLevel.getChunkSource().getLightEngine().getLayerListener(LightLayer.SKY).getDataLayerData(sectionPos);
            // If the server hasn't generated the section's NibbleArray yet, it will be null
            if (dataLayer == null) {
                byte[] LAYER_COUNT = new byte[2048];
                // Safe enough to assume if it's not created, it's under the sky. Unlikely to be created before lighting is fixed anyway.
                Arrays.fill(LAYER_COUNT, (byte) 15);
                dataLayer = new DataLayer(LAYER_COUNT);
                ((LevelLightEngine) serverLevel.getChunkSource().getLightEngine()).queueSectionData(
                        LightLayer.BLOCK,
                        sectionPos,
                        dataLayer
                );
            }
            skyLight[alayer] = dataLayer;
        }
        return skyLight[alayer].get(x & 15, y & 15, z & 15);
    }

    @Override
    public int getEmittedLight(int x, int y, int z) {
        int layer = y >> 4;
        int alayer = layer - getMinSectionPosition();
        if (blockLight[alayer] == null) {
            serverLevel.getRawBrightness(new BlockPos(1, 1, 1), 5);
            SectionPos sectionPos = SectionPos.of(getChunk().getPos(), layer);
            DataLayer dataLayer = serverLevel
                    .getChunkSource()
                    .getLightEngine()
                    .getLayerListener(LightLayer.BLOCK)
                    .getDataLayerData(sectionPos);
            // If the server hasn't generated the section's DataLayer yet, it will be null
            if (dataLayer == null) {
                byte[] LAYER_COUNT = new byte[2048];
                // Safe enough to assume if it's not created, it's under the sky. Unlikely to be created before lighting is fixed anyway.
                Arrays.fill(LAYER_COUNT, (byte) 15);
                dataLayer = new DataLayer(LAYER_COUNT);
                ((LevelLightEngine) serverLevel.getChunkSource().getLightEngine()).queueSectionData(LightLayer.BLOCK, sectionPos,
                        dataLayer
                );
            }
            blockLight[alayer] = dataLayer;
        }
        return blockLight[alayer].get(x & 15, y & 15, z & 15);
    }

    @Override
    public int[] getHeightMap(HeightMapType type) {
        long[] longArray = getChunk().heightmaps.get(Heightmap.Types.valueOf(type.name())).getRawData();
        BitArrayUnstretched bitArray = new BitArrayUnstretched(MathMan.log2nlz(getChunk().getHeight() + 1), 256, longArray);
        return bitArray.toRaw(new int[256]);
    }

    @Override
    public @Nullable FaweCompoundTag entity(final UUID uuid) {
        List<Entity> entities = PaperweightPlatformAdapter.getEntities(getChunk());
        Entity entity = null;
        for (Entity e : entities) {
            if (e.getUUID().equals(uuid)) {
                entity = e;
                break;
            }
        }
        if (entity != null) {
            org.bukkit.entity.Entity bukkitEnt = entity.getBukkitEntity();
            return FaweCompoundTag.of(BukkitAdapter.adapt(bukkitEnt).getState().getNbt());
        }
        return null;
    }

    @Override
    public Collection<FaweCompoundTag> entities() {
        List<Entity> entities = PaperweightPlatformAdapter.getEntities(getChunk());
        if (entities.isEmpty()) {
            return Collections.emptyList();
        }
        return new NativeEntityFunctionSet<>(entities, Entity::getUUID, e -> {
            LinValueOutput output = createOutput();
            e.save(output);
            return FaweCompoundTag.of(output::buildResult);
        });
    }

    @Override
    public Set<com.sk89q.worldedit.entity.Entity> getFullEntities() {
        List<Entity> entities = PaperweightPlatformAdapter.getEntities(getChunk());
        if (entities.isEmpty()) {
            return Collections.emptySet();
        }
        return new NativeEntityFunctionSet<>(entities, Entity::getUUID, e -> new BukkitEntity(e.getBukkitEntity()));
    }

    @Override
    public CompletableFuture<LevelChunk> ensureLoaded(ServerLevel nmsWorld) {
        return PaperweightPlatformAdapter.ensureLoaded(nmsWorld, chunkX, chunkZ);
    }

    @Override
    public boolean settlesItself() {
        return true;
    }

    /**
     * Not synchronised, unlike the method it replaces: nothing here is waited for while something the main thread needs is locked.
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T extends Future<T>> T call(IQueueExtent<? extends IChunk> owner, IChunkSet set, Runnable finalizer) {
        if (!callLock.isHeldByCurrentThread()) {
            throw new IllegalStateException("Attempted to call chunk GET but chunk was not call-locked.");
        }
        PaperweightGetBlocks_Copy copy = createCopy ? new PaperweightGetBlocks_Copy(serverLevel, chunkX, chunkZ) : null;
        if (copy != null && copies.putIfAbsent(copyKey, copy) != null) {
            throw new IllegalStateException("Copy key already used.");
        }
        return (T) edit(set, copy, finalizer, 1);
    }

    /**
     * Edit this chunk. An edit that fails did not change anything, unless the console says otherwise.
     */
    private Future<?> edit(IChunkSet set, @Nullable PaperweightGetBlocks_Copy copy, Runnable finalizer, int attempt) {
        callLock.lock();
        try {
            return new PaperweightChunkEdit(this, adapter, getChunk(), set, copy).run(finalizer, () -> {
                // Unloaded while it was waiting for the main thread
                if (attempt == MAX_ATTEMPTS) {
                    throw new IllegalStateException("Chunk " + chunkX + "," + chunkZ + " does not stay loaded");
                }
                return edit(set, copy, finalizer, attempt + 1);
            });
        } catch (Throwable t) {
            throw failed(t);
        } finally {
            callLock.unlock();
        }
    }

    /**
     * Say which chunk could not be edited. Whoever waits for the edit says why, and tells the player that a part is missing.
     */
    RuntimeException failed(Throwable t) {
        if (FAILURES_TO_LOG.tryAcquire()) {
            LOGGER.error("Could not edit chunk {},{} in world {}: {}", chunkX, chunkZ, serverLevel.getWorld().getName(), t.toString());
        }
        return t instanceof RuntimeException e ? e : new RuntimeException(t);
    }

    @Override
    protected <T extends Future<T>> T internalCall(
            IChunkSet set,
            Runnable finalizer,
            int copyKey,
            LevelChunk nmsChunk,
            ServerLevel nmsWorld
    ) {
        throw new UnsupportedOperationException("See PaperweightChunkEdit");
    }

    /**
     * {@return the last edit of a section that is still waiting for the main thread, if any}
     */
    @Nullable
    PaperweightSectionEdit getWaiting(int index) {
        return waiting.get(index);
    }

    /**
     * From now on, whoever reads this chunk sees what these edits will make of it.
     */
    void setWaiting(PaperweightSectionEdit[] edits) {
        for (int i = 0; i < edits.length; i++) {
            if (edits[i] != null) {
                synchronized (sectionLocks[i]) {
                    waiting.set(i, edits[i]);
                    blocks[i] = null;
                }
            }
        }
    }

    /**
     * These edits are in the world, or never will be. For the main thread, so without locking anything.
     */
    void clearWaiting(PaperweightSectionEdit[] edits) {
        for (int i = 0; i < edits.length; i++) {
            if (edits[i] != null) {
                waiting.compareAndSet(i, edits[i], null);
            }
        }
    }

    @Override
    public void send() {
        TaskManager.taskManager().taskNowMain(() -> PaperweightChunkUpdates.resend(serverLevel, chunkX, chunkZ));
    }

    /**
     * Update a given (nullable) data array to the current data stored in the server's chunk, or to what an edit that is still waiting
     * for the main thread will make of it.
     *
     * @param layer      layer index (0 may denote a negative layer in the world, e.g. at y=-32)
     * @param data       array to be updated/filled with data or null
     * @param aggressive ignored, the section is always read from the chunk
     * @return the given array to be filled with data, or a new array if null is given.
     */
    @Override
    public char[] update(int layer, char[] data, boolean aggressive) {
        PaperweightSectionEdit edit = waiting.get(layer);
        char[] blocks = edit != null
                ? edit.after.clone()
                : adapter.toOrdinals(PaperweightContainerState.read(getChunk().getSections()[layer].getStates()));
        if (data == null || data == FaweCache.INSTANCE.EMPTY_CHAR_4096 || data.length != blocks.length) {
            return blocks;
        }
        System.arraycopy(blocks, 0, data, 0, blocks.length);
        return data;
    }

    /**
     * {@return the chunk, once it is loaded} The caller must hold no lock that the main thread may want, as it loads the chunk.
     */
    public LevelChunk getChunk() {
        LevelChunk loaded = serverLevel.getChunkSource().getChunkAtIfLoadedImmediately(chunkX, chunkZ);
        if (loaded != null && loaded == levelChunk) {
            return loaded;
        }
        try {
            CompletableFuture<LevelChunk> loading = ensureLoaded(serverLevel);
            while (!loading.isDone()) {
                PaperweightPlatformAdapter.checkWorld(serverLevel);
                try {
                    loading.get(1, TimeUnit.SECONDS);
                } catch (TimeoutException ignored) {
                }
            }
            LevelChunk chunk = loading.get();
            if (chunk == null) {
                throw new IllegalStateException("Not loaded");
            }
            levelChunk = chunk;
            return chunk;
        } catch (InterruptedException | ExecutionException | IllegalStateException e) {
            LOGGER.error("Could not get chunk at {},{}", chunkX, chunkZ, e);
            throw new FaweException(
                    TextComponent.of("Could not get chunk at " + chunkX + "," + chunkZ + ": " + e.getMessage()),
                    FaweException.Type.OTHER,
                    false
            );
        }
    }

    private void fillLightNibble(char[][] light, LightLayer lightLayer, int minSectionPosition, int maxSectionPosition) {
        for (int Y = 0; Y <= maxSectionPosition - minSectionPosition; Y++) {
            if (light[Y] == null) {
                continue;
            }
            SectionPos sectionPos = SectionPos.of(levelChunk.getPos(), Y + minSectionPosition);
            DataLayer dataLayer = serverLevel.getChunkSource().getLightEngine().getLayerListener(lightLayer).getDataLayerData(
                    sectionPos);
            if (dataLayer == null) {
                byte[] LAYER_COUNT = new byte[2048];
                Arrays.fill(LAYER_COUNT, lightLayer == LightLayer.SKY ? (byte) 15 : (byte) 0);
                dataLayer = new DataLayer(LAYER_COUNT);
                ((LevelLightEngine) serverLevel.getChunkSource().getLightEngine()).queueSectionData(
                        lightLayer,
                        sectionPos,
                        dataLayer
                );
            }
            synchronized (dataLayer) {
                for (int x = 0; x < 16; x++) {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            int i = y << 8 | z << 4 | x;
                            if (light[Y][i] < 16) {
                                dataLayer.set(x, y, z, light[Y][i]);
                            }
                        }
                    }
                }
            }
        }
    }

    @Override
    public char[] load(int layer) {
        prepareToRead(layer - minSectionPosition);
        return super.load(layer);
    }

    @Override
    public char get(int x, int y, int z) {
        prepareToRead((y >> 4) - minSectionPosition);
        return super.get(x, y, z);
    }

    /**
     * Reading a section locks it, so the chunk has to be there before.
     */
    private void prepareToRead(int index) {
        if (index >= 0 && index < sectionCount && blocks[index] == null) {
            getChunk();
        }
    }

    @Override
    public boolean hasSection(int layer) {
        layer -= getMinSectionPosition();
        return layer >= 0 && layer < sectionCount;
    }

    @Override
    public boolean hasNonEmptySection(int layer) {
        layer -= getMinSectionPosition();
        return layer >= 0 && layer < sectionCount
                && (waiting.get(layer) != null || !getChunk().getSections()[layer].hasOnlyAir());
    }

    /**
     * Forgets what was read, as players and the game change blocks in the meantime. An edit starts with this.
     */
    @Override
    public boolean trim(boolean aggressive) {
        skyLight = new DataLayer[getSectionCount()];
        blockLight = new DataLayer[getSectionCount()];
        blockEntities = null;
        if (aggressive) {
            levelChunk = null;
        }
        return super.trim(aggressive);
    }

}
