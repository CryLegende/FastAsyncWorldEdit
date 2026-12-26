package com.fastasyncworldedit.core.entity;

import com.fastasyncworldedit.core.Fawe;
import com.fastasyncworldedit.core.util.TaskManager;
import com.google.common.util.concurrent.Futures;
import com.sk89q.worldedit.entity.BaseEntity;
import com.sk89q.worldedit.world.entity.EntityType;
import org.enginehub.linbus.tree.LinCompoundTag;

import javax.annotation.Nullable;
import java.util.concurrent.Future;
import java.util.function.Supplier;

public class LazyBaseEntity extends BaseEntity {

    private Supplier<LinCompoundTag> saveTag;
    private Future<LinCompoundTag> asked;

    public LazyBaseEntity(EntityType type, Supplier<LinCompoundTag> saveTag) {
        super(type);
        this.saveTag = saveTag;
    }

    /**
     * Ask the main thread for the data now, without waiting for it.
     */
    public void prefetch() {
        if (saveTag != null && !Fawe.isTickThread()) {
            asked = Fawe.instance().getQueueHandler().sync(saveTag);
            saveTag = null;
        }
    }

    /**
     * {@return the data of the entity, or null if it has been removed from the world}
     */
    @Nullable
    @Override
    public LinCompoundTag getNbt() {
        Supplier<LinCompoundTag> tmp = saveTag;
        if (tmp != null) {
            saveTag = null;
            if (Fawe.isMainThread()) {
                setNbt(tmp.get());
            } else {
                setNbt(TaskManager.taskManager().sync(tmp));
            }
        } else if (asked != null) {
            setNbt(Futures.getUnchecked(asked));
            asked = null;
        }
        return super.getNbt();
    }

}
