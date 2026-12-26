package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import com.fastasyncworldedit.bukkit.adapter.NMSAdapter;
import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.internal.exception.FaweException;
import com.fastasyncworldedit.core.util.TaskManager;
import com.sk89q.worldedit.bukkit.WorldEditPlugin;
import com.sk89q.worldedit.bukkit.adapter.BukkitImplAdapter;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.biome.BiomeTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.apache.logging.log4j.Logger;
import org.bukkit.Chunk;
import org.bukkit.craftbukkit.CraftChunk;
import org.enginehub.linbus.tree.LinCompoundTag;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static net.minecraft.core.registries.Registries.BIOME;

public final class PaperweightPlatformAdapter extends NMSAdapter {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    private static final Field fieldBiomes;
    private static final VarHandle PENDING_BLOCK_ENTITIES;

    static {
        try {
            fieldBiomes = LevelChunkSection.class.getDeclaredField("biomes");
            fieldBiomes.setAccessible(true);
            PENDING_BLOCK_ENTITIES = MethodHandles.privateLookupIn(ChunkAccess.class, MethodHandles.lookup())
                    .findVarHandle(ChunkAccess.class, "pendingBlockEntities", Map.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static LinValueOutput createOutput() {
        return LinValueOutput.createWithContext(
                ProblemReporter.DISCARDING,
                DedicatedServer.getServer().registryAccess()
        );
    }

    public static LinValueInput createInput(LinCompoundTag input) {
        return LinValueInput.create(
                ProblemReporter.DISCARDING,
                DedicatedServer.getServer().registryAccess(),
                input
        );
    }

    public static CompletableFuture<LevelChunk> ensureLoaded(ServerLevel serverLevel, int chunkX, int chunkZ) {
        LevelChunk levelChunk = getChunkImmediatelyAsync(serverLevel, chunkX, chunkZ);
        if (levelChunk != null) {
            return CompletableFuture.completedFuture(levelChunk);
        }
        CompletableFuture<LevelChunk> future = serverLevel
            .getWorld()
            .getChunkAtAsync(chunkX, chunkZ, true, true)
            .thenApply(chunk -> {
                addTicket(serverLevel, chunkX, chunkZ);
                try {
                    return toLevelChunk(chunk);
                } catch (Throwable e) {
                    LOGGER.error("Could not asynchronously load chunk at {},{}", chunkX, chunkZ, e);
                    return null;
                }
            });
        try {
            if (!future.isCompletedExceptionally() || (future.isDone() && future.get() != null)) {
                return future;
            }
            Throwable t = future.exceptionNow();
            LOGGER.error("Asynchronous chunk load at {},{} exceptionally completed immediately", chunkX, chunkZ, t);
        } catch (InterruptedException | ExecutionException e) {
            LOGGER.error(
                "Unexpected error when getting completed future at chunk {},{}. Returning to default.",
                chunkX,
                chunkZ,
                e
            );
        }
        return CompletableFuture.supplyAsync(() -> TaskManager.taskManager().sync(() -> serverLevel.getChunk(chunkX, chunkZ)));
    }

    private static LevelChunk toLevelChunk(Chunk chunk) {
        return (LevelChunk) ((CraftChunk) chunk).getHandle(ChunkStatus.FULL);
    }

    public static @Nullable LevelChunk getChunkImmediatelyAsync(ServerLevel serverLevel, int chunkX, int chunkZ) {
        LevelChunk nmsChunk = serverLevel.getChunkSource().getChunkAtIfCachedImmediately(chunkX, chunkZ);
        if (nmsChunk != null) {
            addTicket(serverLevel, chunkX, chunkZ);
            return nmsChunk;
        }
        nmsChunk = serverLevel.getChunkSource().getChunkAtIfLoadedImmediately(chunkX, chunkZ);
        if (nmsChunk != null) {
            addTicket(serverLevel, chunkX, chunkZ);
            return nmsChunk;
        }
        // Avoid "async" methods from the main thread, or from one it waits for.
        if (Fawe.isTickThread()) {
            return serverLevel.getChunk(chunkX, chunkZ);
        }
        return null;
    }

    private static void addTicket(ServerLevel serverLevel, int chunkX, int chunkZ) {
        // Ensure chunk is definitely loaded before applying a ticket
        io.papermc.paper.util.MCUtil.MAIN_EXECUTOR.execute(() -> serverLevel
                .getChunkSource()
                .addTicketWithRadius(ChunkHolderManager.UNLOAD_COOLDOWN, new ChunkPos(chunkX, chunkZ), 0));
    }

    /**
     * Nothing more can be done in a world that was unloaded, and it never loads a chunk again: the edit stops there.
     */
    static void checkWorld(ServerLevel level) {
        if (level.moonrise$getChunkTaskScheduler().hasShutdown()) {
            throw new FaweException(
                    TextComponent.of("World " + level.getWorld().getName() + " was unloaded"),
                    FaweException.Type.OTHER,
                    false
            );
        }
    }

    /**
     * {@return the block entities that were loaded as data only, until something needs them}
     */
    @SuppressWarnings("unchecked")
    static Map<BlockPos, CompoundTag> getPendingBlockEntities(LevelChunk chunk) {
        return (Map<BlockPos, CompoundTag>) PENDING_BLOCK_ENTITIES.get(chunk);
    }

    /**
     * {@return the block entities of a chunk, in a map that does not change}
     */
    static Map<BlockPos, BlockEntity> getBlockEntities(LevelChunk chunk) {
        boolean pending = !getPendingBlockEntities(chunk).isEmpty();
        if (!pending && chunk.getBlockEntities().isEmpty()) {
            return Map.of();
        }
        if (!pending && !Fawe.isTickThread()) {
            // The world may change them meanwhile, which can hide one. It would have to hide the same one twice
            Map<BlockPos, BlockEntity> last = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                try {
                    Map<BlockPos, BlockEntity> read = new HashMap<>(chunk.getBlockEntities());
                    if (read.equals(last)) {
                        return read;
                    }
                    last = read;
                } catch (RuntimeException ignored) {
                    last = null;
                }
            }
        }
        return TaskManager.taskManager().sync(() -> {
            // This creates those that are only data yet
            List.copyOf(getPendingBlockEntities(chunk).keySet()).forEach(chunk::getBlockEntity);
            return new HashMap<>(chunk.getBlockEntities());
        });
    }

    public static void setBiomesToChunkSection(LevelChunkSection section, PalettedContainer<Holder<Biome>> biomes) {
        try {
            fieldBiomes.set(section, biomes);
        } catch (IllegalAccessException e) {
            LOGGER.error("Could not set biomes to chunk section", e);
        }
    }

    /**
     * Write FAWE's per-section biomes into a 26.4 block-resolution container. FAWE stores one biome per 4x4x4 cell
     * (64 per section, indexed {@code y << 4 | z << 2 | x}); each non-null cell is written to all 64 blocks it covers.
     * Null cells are left untouched.
     *
     * @param container     container to write to. Must not be shared with a live section while writing.
     * @param sectionBiomes FAWE's 64 cell biomes for this section
     * @param biomeRegistry biome id map
     */
    static void fillBiomeCells(
            PalettedContainer<Holder<Biome>> container,
            BiomeType[] sectionBiomes,
            IdMap<Holder<Biome>> biomeRegistry
    ) {
        BukkitImplAdapter<?> adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        for (int cellY = 0, index = 0; cellY < 4; cellY++) {
            for (int cellZ = 0; cellZ < 4; cellZ++) {
                for (int cellX = 0; cellX < 4; cellX++, index++) {
                    BiomeType biomeType = sectionBiomes[index];
                    if (biomeType == null) {
                        continue;
                    }
                    Holder<Biome> biome = biomeRegistry.byId(adapter.getInternalBiomeId(biomeType));
                    if (biome == null) {
                        continue;
                    }
                    int minX = cellX << 2;
                    int minY = cellY << 2;
                    int minZ = cellZ << 2;
                    for (int y = minY; y < minY + 4; y++) {
                        for (int z = minZ; z < minZ + 4; z++) {
                            for (int x = minX; x < minX + 4; x++) {
                                // The container is a private copy until it is swapped into the section, so skip
                                // the threading-detector lock
                                container.getAndSetUnchecked(x, y, z, biome);
                            }
                        }
                    }
                }
            }
        }
    }

    public static BiomeType adapt(Holder<Biome> biome, LevelAccessor levelAccessor) {
        final Registry<Biome> biomeRegistry = levelAccessor.registryAccess().lookupOrThrow(BIOME);
        final int id = biomeRegistry.getId(biome.value());
        if (id < 0) {
            // this shouldn't be the case, but other plugins can be weird
            return BiomeTypes.OCEAN;
        }
        return BiomeTypes.getLegacy(id);
    }

    static List<Entity> getEntities(LevelChunk chunk) {
        return Optional.ofNullable(chunk.getLevel()
                .moonrise$getEntityLookup()
                .getChunk(chunk.locX, chunk.locZ)).map(ChunkEntitySlices::getAllEntities).orElse(Collections.emptyList());
    }

}
