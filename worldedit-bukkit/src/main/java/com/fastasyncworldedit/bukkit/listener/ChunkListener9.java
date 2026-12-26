package com.fastasyncworldedit.bukkit.listener;

import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.configuration.Settings;
import com.fastasyncworldedit.core.util.FaweTimer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockPhysicsEvent;

/**
 * @deprecated FAWE is not necessarily the tool you want to use to limit certain tick actions, e.g. fireworks or elytra flying.
 * The code is untouched since the 1.12 era and there is no guarantee that it will work or will be maintained in the future.
 */
@Deprecated(since = "2.0.0")
public class ChunkListener9 extends ChunkListener {

    /**
     * @deprecated see {@link com.fastasyncworldedit.bukkit.listener.ChunkListener9} for an explanation of the deprecation
     */
    @Deprecated(since = "2.0.0")
    public ChunkListener9() {
        super();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    @Override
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
            if (badChunks.contains(chunk)
                    || System.currentTimeMillis() - physics.start > Settings.settings().TICK_LIMITER.PHYSICS_MS) {
                physics.cancelled = chunk;
                event.setCancelled(true);
                return;
            }
        }
        FaweTimer timer = Fawe.instance().getTimer();
        if (timer.getTick() != physics.tick) {
            physics.tick = timer.getTick();
            physics.start = System.currentTimeMillis();
            physics.skip = 0;
            physics.cancel = false;
            return;
        }
        if ((++physics.skip & 1023) == 0
                && System.currentTimeMillis() - physics.start > Settings.settings().TICK_LIMITER.PHYSICS_MS) {
            cancelPhysics(event, physics);
        }
    }

    @Override
    protected int getDepth(Exception ex) {
        return ex.getStackTrace().length;
    }

    @Override
    protected StackTraceElement getElement(Exception ex, int i) {
        StackTraceElement[] elems = ex.getStackTrace();
        return elems.length > i ? elems[i] : null;
    }

}
