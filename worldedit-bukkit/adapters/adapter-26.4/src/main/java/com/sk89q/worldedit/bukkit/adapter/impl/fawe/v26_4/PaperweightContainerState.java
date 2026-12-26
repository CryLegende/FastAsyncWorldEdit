package com.sk89q.worldedit.bukkit.adapter.impl.fawe.v26_4;

import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What a palette container (the blocks or the biomes of a chunk section) held when it was read, which any thread may do, and whether it
 * still does.
 * <p>
 * A palette only ever grows, and moves to another object when its size changes. So a container holds the same as before exactly when it
 * has the same data object and the same packed array. Comparing them takes about 0.1 µs, and nothing has to be told of a change.
 *
 * @param entries the palette, or null if it is the palette of all that exists
 */
record PaperweightContainerState<T>(PalettedContainer<T> container, PalettedContainer.Data<T> data, long[] raw, List<T> entries) {

    static <T> PaperweightContainerState<T> read(PalettedContainer<T> container) {
        // Paper has everything that writes to a container hold its lock
        synchronized (container) {
            PalettedContainer.Data<T> data = container.data;
            Palette<T> palette = data.palette();
            List<T> entries = null;
            if (!(palette instanceof GlobalPalette)) {
                entries = new ArrayList<>(palette.getSize());
                for (int i = 0; i < palette.getSize(); i++) {
                    entries.add(palette.valueFor(i));
                }
            }
            return new PaperweightContainerState<>(container, data, data.storage().getRaw().clone(), entries);
        }
    }

    /**
     * {@return if this is what the given container holds now} Only means something on a thread that keeps the others from changing it.
     */
    boolean isStill(Object container) {
        return this.container == container && this.container.data == data && Arrays.equals(data.storage().getRaw(), raw);
    }

}
