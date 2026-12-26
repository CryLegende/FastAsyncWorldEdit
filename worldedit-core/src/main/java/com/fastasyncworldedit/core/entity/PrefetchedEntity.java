package com.fastasyncworldedit.core.entity;

import com.sk89q.worldedit.entity.BaseEntity;
import com.sk89q.worldedit.entity.Entity;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.util.Location;

import javax.annotation.Nullable;

/**
 * An entity whose state is asked for in advance, and once. The main thread has to read it, and only gets to it once a tick: asked for all
 * at once, a hundred entities take it a few ticks, not one or more each.
 */
public final class PrefetchedEntity implements Entity {

    private final Entity entity;
    @Nullable
    private final BaseEntity state;

    public PrefetchedEntity(Entity entity) {
        this.entity = entity;
        this.state = entity.getState();
        if (state instanceof LazyBaseEntity lazy) {
            lazy.prefetch();
        }
    }

    @Nullable
    @Override
    public BaseEntity getState() {
        return state;
    }

    @Override
    public boolean remove() {
        return entity.remove();
    }

    @Nullable
    @Override
    public <T> T getFacet(Class<? extends T> cls) {
        return entity.getFacet(cls);
    }

    @Override
    public Location getLocation() {
        return entity.getLocation();
    }

    @Override
    public boolean setLocation(Location location) {
        return entity.setLocation(location);
    }

    @Override
    public Extent getExtent() {
        return entity.getExtent();
    }

}
