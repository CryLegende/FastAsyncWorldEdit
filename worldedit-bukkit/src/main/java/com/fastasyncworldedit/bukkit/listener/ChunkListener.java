package com.fastasyncworldedit.bukkit.listener;

import com.fastasyncworldedit.bukkit.FaweBukkit;
import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.configuration.Settings;
import com.fastasyncworldedit.core.util.FaweTimer;
import com.fastasyncworldedit.core.util.TaskManager;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockCanBuildEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockExpEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.block.NotePlayEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.FurnaceBurnEvent;
import org.bukkit.event.inventory.FurnaceSmeltEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * @deprecated FAWE is not necessarily the tool you want to use to limit certain tick actions, e.g. fireworks or elytra flying.
 * The code is untouched since the 1.12 era and there is no guarantee that it will work or will be maintained in the future.
 */
@Deprecated(since = "2.0.0")
public abstract class ChunkListener implements Listener {

    private static final Logger LOGGER = LogManagerCompat.getLogger();
    protected final AtomicInteger rateLimit = new AtomicInteger();
    protected volatile Location lastCancelPos;
    private final int[] badLimit = new int[]{Settings.settings().TICK_LIMITER.PHYSICS_MS,
            Settings.settings().TICK_LIMITER.FALLING, Settings.settings().TICK_LIMITER.ITEMS};

    public ChunkListener() {
        if (Settings.settings().TICK_LIMITER.ENABLED) {
            PluginManager plm = Bukkit.getPluginManager();
            Plugin plugin = Fawe.<FaweBukkit>platform().getPlugin();
            plm.registerEvents(this, plugin);
            TaskManager.taskManager().repeat(() -> {
                Location tmpLoc = lastCancelPos;
                if (tmpLoc != null) {
                    LOGGER.info("[FAWE Tick Limiter] Detected and cancelled physics lag source at {}", tmpLoc);
                }
                rateLimit.decrementAndGet();
                physicsFreeze = false;
                itemFreeze = false;
                interval++;
                lastCancelPos = null;

                counter.clear();
                for (ChunkKey key : badChunks) {
                    counter.put(key, new AtomicIntegerArray(badLimit));
                }
                badChunks.clear();
            }, Settings.settings().TICK_LIMITER.INTERVAL);
        }
    }

    protected abstract int getDepth(Exception ex);

    protected abstract StackTraceElement getElement(Exception ex, int index);

    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    public static volatile boolean physicsFreeze = false;
    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    public static volatile boolean itemFreeze = false;

    // A server may tick its worlds, or parts of a world, on several threads: they share what is counted in each chunk, and each has its
    // own time to spend on physics
    protected final Set<ChunkKey> badChunks = ConcurrentHashMap.newKeySet();
    private final Map<ChunkKey, AtomicIntegerArray> counter = new ConcurrentHashMap<>();
    private final ThreadLocal<Physics> physics = ThreadLocal.withInitial(Physics::new);
    private volatile int interval;

    protected record ChunkKey(UUID world, int x, int z) {

        ChunkKey(Block block) {
            this(block.getWorld().getUID(), block.getX() >> 4, block.getZ() >> 4);
        }

    }

    protected static final class Physics {

        private int interval;
        int skip;
        boolean cancel;
        ChunkKey cancelled;
        long start;
        long tick;

    }

    protected final Physics physics() {
        Physics physics = this.physics.get();
        if (physics.interval != interval) {
            physics.interval = interval;
            physics.skip = 0;
            physics.cancelled = null;
            physics.cancel = false;
        }
        return physics;
    }

    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    protected AtomicIntegerArray getCount(ChunkKey chunk) {
        return counter.computeIfAbsent(chunk, k -> new AtomicIntegerArray(3));
    }

    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    public void cleanup(Chunk chunk) {
        for (Entity entity : chunk.getEntities()) {
            if (entity.getType() == EntityType.ITEM) {
                entity.remove();
            }
        }

    }

    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    public final void reset() {
        Physics physics = physics();
        physics.skip = 0;
        physics.start = System.currentTimeMillis();
        physics.cancel = false;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockExplodeEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockBurnEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockCanBuildEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockDamageEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockDispenseEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockExpEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockFadeEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockFromToEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockGrowEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockIgniteEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockPlaceEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(FurnaceBurnEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(FurnaceSmeltEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(LeavesDecayEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(NotePlayEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(SignChangeEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void event(BlockRedstoneEvent event) {
        reset();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPhysics(BlockPhysicsEvent event) {
        if (physicsFreeze) {
            event.setCancelled(true);
            return;
        }
        Physics physics = physics();
        if (physics.cancel) {
            ChunkKey chunk = new ChunkKey(event.getBlock());
            if (chunk.equals(physics.cancelled)) {
                event.setCancelled(true);
                return;
            }
            if (badChunks.contains(chunk)) {
                physics.cancelled = chunk;
                event.setCancelled(true);
                return;
            }
        } else {
            if ((++physics.skip & 1023) != 0) {
                return;
            }
            FaweTimer timer = Fawe.instance().getTimer();
            if (timer.getTick() != physics.tick) {
                physics.tick = timer.getTick();
                physics.start = System.currentTimeMillis();
                return;
            } else if (System.currentTimeMillis() - physics.start
                    < Settings.settings().TICK_LIMITER.PHYSICS_MS) {
                return;
            }
        }
        Exception e = new Exception();
        int depth = getDepth(e);
        if (depth >= 256) {
            if (containsSetAir(e, event)) {
                cancelPhysics(event, physics);
                return;
            }
        }
        physics.skip = 1;
        physics.cancel = false;
    }

    protected void cancelPhysics(BlockPhysicsEvent event, Physics physics) {
        Block block = event.getBlock();
        physics.cancelled = new ChunkKey(block);
        if (rateLimit.get() <= 0) {
            rateLimit.set(20);
            lastCancelPos = block.getLocation();
        }
        cancelNearby(physics.cancelled);
        event.setCancelled(true);
        physics.cancel = true;
    }

    protected boolean containsSetAir(Exception e, BlockPhysicsEvent event) {
        for (int frame = 25; frame < 35; frame++) {
            StackTraceElement elem = getElement(e, frame);
            if (elem != null) {
                String methodName = elem.getMethodName();
                // setAir | setTypeAndData (hacky, but this needs to be efficient)
                if (methodName.charAt(0) == 's' && methodName.length() == 6
                        || methodName.length() == 14) {
                    return true;
                }
            }
        }
        return false;
    }

    protected void cancelNearby(ChunkKey chunk) {
        for (int x = chunk.x() - 1; x <= chunk.x() + 1; x++) {
            for (int z = chunk.z() - 1; z <= chunk.z() + 1; z++) {
                ChunkKey key = new ChunkKey(chunk.world(), x, z);
                badChunks.add(key);
                counter.put(key, new AtomicIntegerArray(new int[]{Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE}));
            }
        }
    }

    // Falling
    @EventHandler(priority = EventPriority.LOWEST)
    public void onBlockChange(EntityChangeBlockEvent event) {
        if (physicsFreeze) {
            event.setCancelled(true);
            return;
        }
        Block block = event.getBlock();
        ChunkKey chunk = new ChunkKey(block);
        AtomicIntegerArray count = getCount(chunk);
        if (count.get(1) >= Settings.settings().TICK_LIMITER.FALLING) {
            event.setCancelled(true);
            return;
        }
        if (event.getEntityType() == EntityType.FALLING_BLOCK) {
            if (count.incrementAndGet(1) >= Settings.settings().TICK_LIMITER.FALLING) {

                // Only cancel falling blocks when it's lagging
                if (Fawe.instance().getTimer().getTPS() < 18) {
                    cancelNearby(chunk);
                    if (rateLimit.get() <= 0) {
                        rateLimit.set(20);
                        lastCancelPos = block.getLocation();
                    }
                    event.setCancelled(true);
                } else {
                    count.set(1, 0);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (physicsFreeze) {
            event.setCancelled(true);
            return;
        }
        Location loc = event.getLocation();
        ChunkKey chunk = new ChunkKey(loc.getWorld().getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        AtomicIntegerArray count = getCount(chunk);
        if (count.get(2) >= Settings.settings().TICK_LIMITER.ITEMS) {
            event.setCancelled(true);
            return;
        }
        if (count.incrementAndGet(2) >= Settings.settings().TICK_LIMITER.ITEMS) {
            cleanup(loc.getChunk());
            cancelNearby(chunk);
            if (rateLimit.get() <= 0) {
                rateLimit.set(20);
                LOGGER.warn(
                        "[FAWE `tick-limiter`] Detected and cancelled item lag source at {}", loc);
            }
            event.setCancelled(true);
        }
    }

}
