package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.ticket.ChunkSystemTicketType;
import ca.spottedleaf.moonrise.patches.starlight.light.BlockStarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.SkyStarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.queue.implementation.QueueHandler;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Util;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.apache.logging.log4j.Logger;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What follows the edit of a chunk in a world: its light, then telling the players.
 * <p>
 * The light engine only looks at the blocks whose light changes. A player who gets the changed blocks works the light out alone, as when
 * the game changes a block. A player who gets a whole chunk does not, so that chunk waits for its light and for the light of the edited
 * chunks around it. The other chunks this light reaches then only need their changed light.
 */
final class PaperweightChunkUpdates {

    private static final Logger LOGGER = LogManagerCompat.getLogger();
    private static final Map<ServerLevel, PaperweightChunkUpdates> LEVELS = new WeakHashMap<>();
    /**
     * Keeps a chunk loaded until its light is right
     */
    private static final TicketType LIGHT_TICKET = ChunkSystemTicketType.create("fawe:light", Long::compareTo);
    private static final AtomicLong TICKET_IDS = new AtomicLong();
    /**
     * Where chunks never stop being edited, the players do not wait longer than this. The light that comes later is sent as well
     */
    private static final long MAX_WAIT_NANOS = 500_000_000;
    /**
     * DivineMC can write the blocks of a chunk packet on another thread, once the packet has its place among the others
     */
    @Nullable
    private static final MethodHandle UNFINISHED_PACKET;
    @Nullable
    private static final MethodHandle FINISH_PACKET;

    static {
        MethodHandle unfinishedPacket = null;
        MethodHandle finishPacket = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            unfinishedPacket = lookup.findConstructor(
                    ClientboundLevelChunkWithLightPacket.class,
                    MethodType.methodType(void.class, LevelChunk.class, LevelLightEngine.class)
            );
            finishPacket = lookup.findVirtual(
                    ClientboundLevelChunkWithLightPacket.class,
                    "finishAsyncSerialization",
                    MethodType.methodType(void.class)
            );
        } catch (ReflectiveOperationException e) {
            unfinishedPacket = null;
        }
        UNFINISHED_PACKET = unfinishedPacket;
        FINISH_PACKET = finishPacket;
    }

    // All of this belongs to the main thread

    /**
     * The chunks to send again whose light is not right yet, with the number of edits they wait for
     */
    private final Long2IntOpenHashMap lighting = new Long2IntOpenHashMap();
    private final Long2ObjectOpenHashMap<Refresh> refreshes = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet biomes = new LongOpenHashSet();

    private PaperweightChunkUpdates() {
    }

    static PaperweightChunkUpdates of(ServerLevel level) {
        synchronized (LEVELS) {
            return LEVELS.computeIfAbsent(level, l -> new PaperweightChunkUpdates());
        }
    }

    @Nullable
    static ChunkHolder holder(ServerLevel level, int x, int z) {
        LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
        NewChunkHolder holder = chunk == null ? null : chunk.moonrise$getChunkHolder();
        return holder == null ? null : holder.vanillaChunkHolder;
    }

    /**
     * Keep a chunk loaded until its light is right: unloaded before, it would be saved with its old light.
     *
     * @return what to give to {@link #letUnload}
     */
    private static long keepLoaded(ServerLevel level, ChunkPos pos) {
        long ticket = TICKET_IDS.getAndIncrement();
        level.moonrise$getChunkTaskScheduler().chunkHolderManager.addTicketAtLevel(
                LIGHT_TICKET,
                pos,
                StarLightInterface.LIGHT_TICKET_LEVEL,
                (Long) ticket
        );
        return ticket;
    }

    private static void letUnload(ServerLevel level, ChunkPos pos, long ticket) {
        level.moonrise$getChunkTaskScheduler().chunkHolderManager.removeTicketAtLevel(
                LIGHT_TICKET,
                pos,
                StarLightInterface.LIGHT_TICKET_LEVEL,
                (Long) ticket
        );
    }

    /**
     * On the main thread: send the biomes of this chunk.
     */
    void sendBiomes(ServerLevel level, ChunkPos pos) {
        if (biomes.isEmpty()) {
            // After the other chunks that are ready: one that is edited again by then is only sent once
            Fawe.instance().getQueueHandler().syncLater(() -> {
                for (LongIterator chunks = biomes.iterator(); chunks.hasNext(); ) {
                    ChunkPos next = ChunkPos.unpack(chunks.nextLong());
                    ChunkHolder holder = holder(level, next.x(), next.z());
                    LevelChunk chunk = holder == null ? null : holder.getChunkToSend();
                    if (chunk != null) {
                        send(holder.moonrise$getPlayers(false), ClientboundChunksBiomesPacket.forChunks(List.of(chunk)));
                    }
                }
                biomes.clear();
                return null;
            });
        }
        biomes.add(pos.pack());
    }

    /**
     * On the main thread: have the light of the changed blocks worked out, then tell the players.
     *
     * @param cells            the blocks whose light changes, by section
     * @param emptinessChanged the sections that became empty, or no longer are
     * @param resend           if the whole chunk is to be sent
     */
    void light(ServerLevel level, LevelChunk chunk, short[][] cells, boolean[] emptinessChanged, boolean resend) {
        ChunkPos pos = chunk.getPos();
        QueueHandler queue = Fawe.instance().getQueueHandler();
        Positions positions = new Positions(level, pos, cells);
        LitSections lit = new LitSections(level, pos);
        boolean anyEmptinessChanged = false;
        for (boolean emptiness : emptinessChanged) {
            anyEmptinessChanged |= emptiness;
        }
        if (resend) {
            lighting.addTo(pos.pack(), 1);
        }
        if (positions.isEmpty() && !anyEmptinessChanged) {
            if (resend) {
                queue.syncLater(() -> tellPlayers(level, pos, lit, true));
            }
            return;
        }
        long ticket = keepLoaded(level, pos);
        StarLightInterface light = level.getChunkSource().getLightEngine().starlight$getLightEngine();
        StarLightInterface.ServerLightQueue lightQueue = light.getServerLightQueue();
        LevelChunkSection[] sections = chunk.getSections();
        lightQueue.queueChunkLightTask(pos, () -> {
            try {
                Boolean[] empty = new Boolean[sections.length];
                for (int i = 0; i < sections.length; i++) {
                    empty[i] = emptinessChanged[i] ? (Boolean) sections[i].hasOnlyAir() : null;
                }
                light(light, positions, empty, lit);
            } catch (Throwable t) {
                LOGGER.error("Error lighting chunk {},{} in world {}", pos.x(), pos.z(), level.getWorld().getName(), t);
            }
            // What the game wants done to the light of this chunk still has to be
            return false;
        }, Priority.NORMAL).queueOrRunTask(() -> {
            letUnload(level, pos, ticket);
            queue.syncLater(() -> tellPlayers(level, pos, lit, resend));
        });
        for (int i = 0; i < sections.length; i++) {
            if (emptinessChanged[i]) {
                // The game may have told the light engine otherwise just before the edit, and it goes by the last word
                lightQueue.queueSectionChange(SectionPos.of(pos, level.getSectionYFromSectionIndex(i)), sections[i].hasOnlyAir());
            }
        }
    }

    private static void light(StarLightInterface light, Positions positions, Boolean[] empty, LitSections lit) {
        SkyStarLightEngine sky = light.getSkyLightEngine();
        try {
            if (sky != null) {
                sky.blocksChangedInChunk(lit, lit.center.x(), lit.center.z(), positions, empty.clone());
            }
        } finally {
            light.releaseSkyLightEngine(sky);
        }
        BlockStarLightEngine block = light.getBlockLightEngine();
        try {
            if (block != null) {
                block.blocksChangedInChunk(lit, lit.center.x(), lit.center.z(), positions, empty.clone());
            }
        } finally {
            light.releaseBlockLightEngine(block);
        }
    }

    /**
     * On the main thread: the light of a chunk and of those around it is right.
     */
    @Nullable
    private Void tellPlayers(ServerLevel level, ChunkPos pos, LitSections lit, boolean resend) {
        int minSection = level.getLightEngine().getMinLightSection();
        if (!resend) {
            // The game sends it to the players who do not have all it depends on, and has the chunks saved
            lit.forEach((x, z, sky, block) -> {
                ChunkHolder holder = holder(level, x, z);
                if (holder != null) {
                    sky.stream().forEach(i -> holder.sectionLightChanged(LightLayer.SKY, minSection + i));
                    block.stream().forEach(i -> holder.sectionLightChanged(LightLayer.BLOCK, minSection + i));
                    level.getChunkSource().onChunkReadyToSend(holder);
                }
            });
            return null;
        }
        long key = pos.pack();
        if (lighting.addTo(key, -1) == 1) {
            lighting.remove(key);
        }
        lit.forEach((x, z, sky, block) -> {
            LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
            if (chunk != null) {
                chunk.markUnsaved();
                Refresh refresh = refreshes.computeIfAbsent(ChunkPos.pack(x, z), k -> new Refresh());
                refresh.sky.or(sky);
                refresh.block.or(block);
            }
        });
        refreshes.computeIfAbsent(key, k -> new Refresh()).whole = true;
        for (int x = pos.x() - 1; x <= pos.x() + 1; x++) {
            for (int z = pos.z() - 1; z <= pos.z() + 1; z++) {
                refresh(level, x, z);
            }
        }
        return null;
    }

    /**
     * Send what changed in a chunk, unless the light of an edited chunk around it has yet to reach it.
     */
    private void refresh(ServerLevel level, int x, int z) {
        long key = ChunkPos.pack(x, z);
        Refresh refresh = refreshes.get(key);
        if (refresh == null || isLighting(x, z) && System.nanoTime() - refresh.since < MAX_WAIT_NANOS) {
            return;
        }
        refreshes.remove(key);
        ChunkHolder holder = holder(level, x, z);
        LevelChunk chunk = holder == null ? null : holder.getChunkToSend();
        List<ServerPlayer> players = chunk == null ? List.of() : holder.moonrise$getPlayers(false);
        if (players.isEmpty()) {
            return;
        }
        if (refresh.whole) {
            send(level, chunk, players);
        } else {
            send(players, new ClientboundLightUpdatePacket(chunk.getPos(), level.getLightEngine(), refresh.sky, refresh.block));
        }
    }

    /**
     * {@return if the light of an edited chunk, this one or one around it, is not right yet}
     */
    private boolean isLighting(int x, int z) {
        for (int nextX = x - 1; nextX <= x + 1; nextX++) {
            for (int nextZ = z - 1; nextZ <= z + 1; nextZ++) {
                if (lighting.containsKey(ChunkPos.pack(nextX, nextZ))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * On the main thread: send a whole chunk to the players who have it.
     */
    static void resend(ServerLevel level, int x, int z) {
        ChunkHolder holder = holder(level, x, z);
        LevelChunk chunk = holder == null ? null : holder.getChunkToSend();
        if (chunk != null) {
            send(level, chunk, holder.moonrise$getPlayers(false));
        }
    }

    private static void send(ServerLevel level, LevelChunk chunk, List<ServerPlayer> players) {
        ClientboundLevelChunkWithLightPacket plain = null;
        ClientboundLevelChunkWithLightPacket obfuscated = null;
        for (ServerPlayer player : players) {
            if (level.chunkPacketBlockController.shouldModify(player, chunk)) {
                if (obfuscated == null) {
                    obfuscated = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, true);
                }
                player.connection.send(obfuscated);
            } else {
                if (plain == null) {
                    plain = plainPacket(level, chunk);
                }
                player.connection.send(plain);
            }
        }
        if (plain != null && UNFINISHED_PACKET != null) {
            ClientboundLevelChunkWithLightPacket packet = plain;
            // It holds the packets behind it until then, so it does not wait behind the history of a large edit
            Util.backgroundExecutor().execute(() -> {
                try {
                    FINISH_PACKET.invoke(packet);
                } catch (Throwable t) {
                    LOGGER.error("Error writing the packet of chunk {}", chunk.getPos(), t);
                }
            });
        }
    }

    private static ClientboundLevelChunkWithLightPacket plainPacket(ServerLevel level, LevelChunk chunk) {
        if (UNFINISHED_PACKET != null) {
            try {
                return (ClientboundLevelChunkWithLightPacket) UNFINISHED_PACKET.invoke(chunk, (LevelLightEngine) level.getLightEngine());
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }
        return new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, false);
    }

    private static void send(List<ServerPlayer> players, Packet<?> packet) {
        for (ServerPlayer player : players) {
            player.connection.send(packet);
        }
    }

    /**
     * What has to be sent of a chunk.
     */
    private static final class Refresh {

        private final long since = System.nanoTime();
        private final BitSet sky = new BitSet();
        private final BitSet block = new BitSet();
        private boolean whole;

    }

    /**
     * Gives the light engine the chunks of the world, and notes which sections it changed.
     */
    private static final class LitSections implements LightChunkGetter {

        private final LightChunkGetter chunks;
        private final ChunkPos center;
        private final int minSection;
        private final BitSet[] sky = new BitSet[9];
        private final BitSet[] block = new BitSet[9];

        private LitSections(ServerLevel level, ChunkPos center) {
            this.chunks = level.getChunkSource();
            this.center = center;
            this.minSection = level.getLightEngine().getMinLightSection();
        }

        @Nullable
        @Override
        public LightChunk getChunkForLighting(int x, int z) {
            return chunks.getChunkForLighting(x, z);
        }

        @Override
        public BlockGetter getLevel() {
            return chunks.getLevel();
        }

        @Override
        public void onLightUpdate(LightLayer layer, SectionPos pos) {
            // Light goes no further than 15 blocks
            BitSet[] sections = layer == LightLayer.SKY ? sky : block;
            int index = (pos.x() - center.x() + 1) * 3 + pos.z() - center.z() + 1;
            if (sections[index] == null) {
                sections[index] = new BitSet();
            }
            sections[index].set(pos.y() - minSection);
        }

        private void forEach(LitChunkConsumer consumer) {
            for (int i = 0; i < 9; i++) {
                if (sky[i] != null || block[i] != null) {
                    consumer.accept(
                            center.x() + i / 3 - 1,
                            center.z() + i % 3 - 1,
                            sky[i] == null ? new BitSet() : sky[i],
                            block[i] == null ? new BitSet() : block[i]
                    );
                }
            }
        }

    }

    @FunctionalInterface
    private interface LitChunkConsumer {

        void accept(int x, int z, BitSet sky, BitSet block);

    }

    /**
     * Positions in a chunk, without an object for each: there may be a hundred thousand. The light engine only goes through them.
     */
    private static final class Positions extends AbstractSet<BlockPos> {

        private final int minX;
        private final int minY;
        private final int minZ;
        private final short[][] cells;
        private final int size;

        private Positions(ServerLevel level, ChunkPos pos, short[][] cells) {
            this.minX = pos.getMinBlockX();
            this.minY = level.getMinY();
            this.minZ = pos.getMinBlockZ();
            this.cells = cells;
            int size = 0;
            for (short[] section : cells) {
                size += section == null ? 0 : section.length;
            }
            this.size = size;
        }

        @Override
        public int size() {
            return size;
        }

        @Nonnull
        @Override
        public Iterator<BlockPos> iterator() {
            return new Iterator<>() {
                private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                private int section = 0;
                private int next = 0;
                private int left = size;

                @Override
                public boolean hasNext() {
                    return left > 0;
                }

                @Override
                public BlockPos next() {
                    if (left-- <= 0) {
                        throw new NoSuchElementException();
                    }
                    while (cells[section] == null || next == cells[section].length) {
                        section++;
                        next = 0;
                    }
                    int cell = cells[section][next++];
                    return pos.set(minX + (cell & 15), minY + (section << 4) + (cell >> 8), minZ + (cell >> 4 & 15));
                }
            };
        }

    }

}
