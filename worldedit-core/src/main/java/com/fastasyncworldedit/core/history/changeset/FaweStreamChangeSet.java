package com.fastasyncworldedit.core.history.changeset;

import com.fastasyncworldedit.core.configuration.Settings;
import com.fastasyncworldedit.core.history.change.ChangePopulator;
import com.fastasyncworldedit.core.history.change.MutableBiomeChange;
import com.fastasyncworldedit.core.history.change.MutableBlockChange;
import com.fastasyncworldedit.core.history.change.MutableEntityChange;
import com.fastasyncworldedit.core.history.change.MutableFullBlockChange;
import com.fastasyncworldedit.core.history.change.MutableTileChange;
import com.fastasyncworldedit.core.internal.exception.FaweSmallEditUnsupportedException;
import com.fastasyncworldedit.core.internal.io.FaweInputStream;
import com.fastasyncworldedit.core.internal.io.FaweOutputStream;
import com.fastasyncworldedit.core.nbt.FaweCompoundTag;
import com.fastasyncworldedit.core.util.MainUtil;
import com.fastasyncworldedit.core.util.MathMan;
import com.sk89q.jnbt.CompoundTag;
import com.sk89q.jnbt.NBTInputStream;
import com.sk89q.jnbt.NBTOutputStream;
import com.sk89q.worldedit.extent.inventory.BlockBag;
import com.sk89q.worldedit.history.change.Change;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BlockTypes;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Exchanger;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * FAWE stream ChangeSet offering support for extended-height worlds
 */
public abstract class FaweStreamChangeSet extends AbstractChangeSet {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    public static final int HEADER_SIZE = 9;
    private static final int VERSION = 2;
    // equivalent to Short#MIN_VALUE three times stored with [(x) & 0xff, ((rx) >> 8) & 0xff]
    private static final byte[] MAGIC_NEW_RELATIVE = new byte[]{0, (byte) 128, 0, (byte) 128, 0, (byte) 128};
    private int mode;
    private final int compression;
    private final int minY;

    protected long blockSize;
    private int originX;
    private int originZ;
    private int version;

    protected FaweStreamIdDelegate idDel;
    protected FaweStreamPositionDelegate posDel;

    public FaweStreamChangeSet(World world) {
        this(world, Settings.settings().HISTORY.COMPRESSION_LEVEL, Settings.settings().HISTORY.STORE_REDO, Settings.settings().HISTORY.SMALL_EDITS);
    }

    public FaweStreamChangeSet(World world, int compression, boolean storeRedo, boolean smallLoc) {
        super(world);
        this.compression = compression;
        this.minY = world.getMinY();
        init(storeRedo, smallLoc);
    }

    private void init(boolean storeRedo, boolean smallLoc) {
        if (storeRedo) {
            if (smallLoc) {
                mode = 4;
            } else {
                mode = 3;
            }
        } else if (smallLoc) {
            mode = 1;
        } else {
            mode = 2;
        }
    }

    public interface FaweStreamPositionDelegate {

        void write(OutputStream out, int x, int y, int z) throws IOException;

        int readX(FaweInputStream in) throws IOException;

        int readY(FaweInputStream in) throws IOException;

        int readZ(FaweInputStream in) throws IOException;

    }

    public interface FaweStreamIdDelegate {

        void writeChange(FaweOutputStream out, int from, int to) throws IOException;

        void readCombined(FaweInputStream in, MutableBlockChange change, boolean dir) throws IOException;

        void readCombined(FaweInputStream in, MutableFullBlockChange change) throws IOException;

    }

    protected void setupStreamDelegates(int mode) {
        this.mode = mode;
        if (mode == 3 || mode == 4) {
            idDel = new FaweStreamIdDelegate() {
                @Override
                public void writeChange(FaweOutputStream stream, int combinedFrom, int combinedTo) throws IOException {
                    stream.writeVarInt(combinedFrom);
                    stream.writeVarInt(combinedTo);
                }

                @Override
                public void readCombined(FaweInputStream is, MutableBlockChange change, boolean dir) throws IOException {
                    if (dir) {
                        is.readVarInt();
                        change.ordinal = is.readVarInt();
                    } else {
                        change.ordinal = is.readVarInt();
                        is.readVarInt();
                    }
                }

                @Override
                public void readCombined(FaweInputStream is, MutableFullBlockChange change) throws IOException {
                    change.from = is.readVarInt();
                    change.to = is.readVarInt();
                }
            };
        } else {
            idDel = new FaweStreamIdDelegate() {
                @Override
                public void writeChange(FaweOutputStream stream, int combinedFrom, int to) throws IOException {
                    stream.writeVarInt(combinedFrom);
                }

                @Override
                public void readCombined(FaweInputStream in, MutableBlockChange change, boolean dir) throws IOException {
                    change.ordinal = in.readVarInt();
                }

                @Override
                public void readCombined(FaweInputStream is, MutableFullBlockChange change) throws IOException {
                    change.from = is.readVarInt();
                    change.to = BlockTypes.AIR.getInternalId();
                }
            };
        }
        if (mode == 1 || mode == 4) { // small
            posDel = new FaweStreamPositionDelegate() {
                int lx;
                int ly;
                int lz;

                @Override
                public void write(OutputStream out, int x, int y, int z) throws IOException {
                    if (y < 0 || y > 255) {
                        throw new FaweSmallEditUnsupportedException();
                    }
                    int rx = -lx + (lx = x);
                    int ry = -ly + (ly = y);
                    int rz = -lz + (lz = z);
                    byte b1 = (byte) (ry);
                    byte b2 = (byte) (rx);
                    byte b3 = (byte) (rz);
                    int x16 = (rx >> 8) & 0xF;
                    int z16 = (rz >> 8) & 0xF;
                    byte b4 = MathMan.pair16(x16, z16);
                    out.write(b1);
                    out.write(b2);
                    out.write(b3);
                    out.write(b4);
                }

                final byte[] buffer = new byte[4];

                @Override
                public int readX(FaweInputStream in) throws IOException {
                    in.readFully(buffer);
                    return lx = lx + ((((buffer[1] & 0xFF) | ((MathMan.unpair16x(buffer[3])) << 8)) << 20) >> 20);
                }

                @Override
                public int readY(FaweInputStream in) {
                    return (ly = ly + buffer[0]) & 0xFF;
                }

                @Override
                public int readZ(FaweInputStream in) throws IOException {
                    return lz = lz + ((((buffer[2] & 0xFF) | ((MathMan.unpair16y(buffer[3])) << 8)) << 20) >> 20);
                }
            };
        } else {
            posDel = new FaweStreamPositionDelegate() {
                final byte[] buffer = new byte[6];
                int lx;
                int ly;
                int lz;

                @Override
                public void write(OutputStream stream, int x, int y, int z) throws IOException {
                    int rx = -lx + (lx = x);
                    int ry = -ly + (ly = y);
                    int rz = -lz + (lz = z);
                    // Use LE/GE to ensure we don't accidentally write MAGIC_NEW_RELATIVE
                    if (rx >= Short.MAX_VALUE || rz >= Short.MAX_VALUE || rx <= Short.MIN_VALUE || rz <= Short.MIN_VALUE) {
                        stream.write(MAGIC_NEW_RELATIVE);
                        stream.write((byte) (x >> 24));
                        stream.write((byte) (x >> 16));
                        stream.write((byte) (x >> 8));
                        stream.write((byte) (x));
                        stream.write((byte) (z >> 24));
                        stream.write((byte) (z >> 16));
                        stream.write((byte) (z >> 8));
                        stream.write((byte) (z));
                        rx = 0;
                        rz = 0;
                    }
                    stream.write((rx) & 0xff);
                    stream.write(((rx) >> 8) & 0xff);
                    stream.write((rz) & 0xff);
                    stream.write(((rz) >> 8) & 0xff);
                    stream.write((ry) & 0xff);
                    stream.write(((ry) >> 8) & 0xff);
                }

                @Override
                public int readX(FaweInputStream is) throws IOException {
                    is.readFully(buffer);
                    // Don't break reading version 1 history (just in case)
                    if (version == 2 && Arrays.equals(buffer, MAGIC_NEW_RELATIVE)) {
                        lx = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read());
                        lz = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read());
                        is.readFully(buffer);
                    }
                    return lx = lx + ((buffer[0] & 0xFF) | (buffer[1] << 8));
                }

                @Override
                public int readY(FaweInputStream is) throws IOException {
                    return ly = ly + ((buffer[4] & 0xFF) | (buffer[5]) << 8);
                }

                @Override
                public int readZ(FaweInputStream is) throws IOException {
                    return lz = lz + ((buffer[2] & 0xFF) | (buffer[3]) << 8);
                }
            };
        }
    }

    public void writeHeader(OutputStream os, int x, int y, int z) throws IOException {
        os.write(mode);
        // Allows for version detection of history in case of changes to format.
        os.write(VERSION);
        setOrigin(x, z);
        os.write((byte) (x >> 24));
        os.write((byte) (x >> 16));
        os.write((byte) (x >> 8));
        os.write((byte) (x));
        os.write((byte) (z >> 24));
        os.write((byte) (z >> 16));
        os.write((byte) (z >> 8));
        os.write((byte) (z));
        setupStreamDelegates(mode);
    }

    public void readHeader(InputStream is) throws IOException {
        // skip mode
        int mode = is.read();
        version = is.read();
        if (version != 1 && version != VERSION) { // version 1 is fine
            throw new UnsupportedOperationException(String.format("Version %s history not supported!", version));
        }
        // origin
        int x = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read());
        int z = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read());
        setOrigin(x, z);
        setupStreamDelegates(mode);
    }

    /**
     * Go on after the changes a block stream already holds: each is written relative to the one before.
     *
     * @param held what the stream holds, header included
     */
    protected void resumeAfter(byte[] held) throws IOException {
        FaweInputStream is = new FaweInputStream(new ByteArrayInputStream(held));
        readHeader(is);
        MutableBlockChange change = new MutableBlockChange(0, 0, 0, BlockTypes.AIR.getInternalId());
        while (is.available() > 0) {
            posDel.readX(is);
            posDel.readY(is);
            posDel.readZ(is);
            idDel.readCombined(is, change, false);
        }
    }

    public FaweOutputStream getCompressedOS(OutputStream os) throws IOException {
        return MainUtil.getCompressedOS(os, compression);
    }

    @Override
    public boolean isEmpty() {
        if (blockSize > 0) {
            return false;
        }
        if (!super.isEmpty()) {
            return false;
        }
        flush();
        return blockSize == 0;
    }

    @Override
    public long longSize() {
        // Flush so we can accurately get the size
        flush();
        return blockSize;
    }

    @Override
    public int size() {
        return (int) longSize();
    }

    public abstract int getCompressedSize();

    public abstract long getSizeInMemory();

    public long getSizeOnDisk() {
        return 0;
    }

    public abstract FaweOutputStream getBlockOS(int x, int y, int z) throws IOException;

    public abstract FaweOutputStream getBiomeOS() throws IOException;

    public abstract NBTOutputStream getEntityCreateOS() throws IOException;

    public abstract NBTOutputStream getEntityRemoveOS() throws IOException;

    public abstract NBTOutputStream getTileCreateOS() throws IOException;

    public abstract NBTOutputStream getTileRemoveOS() throws IOException;

    public abstract FaweInputStream getBlockIS() throws IOException;

    public abstract FaweInputStream getBiomeIS() throws IOException;

    public abstract NBTInputStream getEntityCreateIS() throws IOException;

    public abstract NBTInputStream getEntityRemoveIS() throws IOException;

    public abstract NBTInputStream getTileCreateIS() throws IOException;

    public abstract NBTInputStream getTileRemoveIS() throws IOException;

    public void setOrigin(int x, int z) {
        originX = x;
        originZ = z;
    }

    public int getOriginX() {
        return originX;
    }

    public int getOriginZ() {
        return originZ;
    }

    @Override
    public void add(int x, int y, int z, int combinedFrom, int combinedTo) {
        blockSize++;
        try {
            FaweOutputStream stream = getBlockOS(x, y, z);
            //x
            posDel.write(stream, x - originX, y, z - originZ);
            idDel.writeChange(stream, combinedFrom, combinedTo);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void addBiomeChange(int bx, int by, int bz, BiomeType from, BiomeType to) {
        blockSize++;
        try {
            int x = bx >> 2;
            int y = by >> 2;
            int z = bz >> 2;
            FaweOutputStream os = getBiomeOS();
            os.write((byte) (x >> 24));
            os.write((byte) (x >> 16));
            os.write((byte) (x >> 8));
            os.write((byte) (x));
            os.write((byte) (z >> 24));
            os.write((byte) (z >> 16));
            os.write((byte) (z >> 8));
            os.write((byte) (z));
            // only need to store biomes in the 4x4x4 chunks so only need one byte for y still (signed byte -128 -> 127)
            //  means -512 -> 508. Add 128 to avoid negative value casting.
            os.write((byte) (y + 128));
            os.writeVarInt(from.getInternalId());
            os.writeVarInt(to.getInternalId());
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void addTileCreate(final FaweCompoundTag tag) {
        blockSize++;
        try {
            NBTOutputStream nbtos = getTileCreateOS();
            nbtos.writeTag(new CompoundTag(tag.linTag()));
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void addTileRemove(final FaweCompoundTag tag) {
        blockSize++;
        try {
            NBTOutputStream nbtos = getTileRemoveOS();
            nbtos.writeTag(new CompoundTag(tag.linTag()));
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void addEntityRemove(final FaweCompoundTag tag) {
        blockSize++;
        try {
            NBTOutputStream nbtos = getEntityRemoveOS();
            nbtos.writeTag(new CompoundTag(tag.linTag()));
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void addEntityCreate(final FaweCompoundTag tag) {
        blockSize++;
        try {
            NBTOutputStream nbtos = getEntityCreateOS();
            nbtos.writeTag(new CompoundTag(tag.linTag()));
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public Iterator<MutableBlockChange> getBlockIterator(final boolean dir) throws IOException {
        final FaweInputStream is = getBlockIS();
        if (is == null) {
            return Collections.emptyIterator();
        }
        final MutableBlockChange change = new MutableBlockChange(0, 0, 0, BlockTypes.AIR.getInternalId());
        return new Iterator<MutableBlockChange>() {
            private MutableBlockChange last = read();

            public MutableBlockChange read() {
                try {
                    change.x = posDel.readX(is) + originX;
                    change.y = posDel.readY(is);
                    change.z = posDel.readZ(is) + originZ;
                    idDel.readCombined(is, change, dir);
                    return change;
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return last != null || ((last = read()) != null);
            }

            @Override
            public MutableBlockChange next() {
                MutableBlockChange tmp = last;
                if (tmp == null) {
                    tmp = read();
                }
                last = null;
                return tmp;
            }

            @Override
            public void remove() {
                throw new IllegalArgumentException("CANNOT REMOVE");
            }
        };
    }

    public Iterator<MutableBiomeChange> getBiomeIterator(final boolean dir) throws IOException {
        final FaweInputStream is = getBiomeIS();
        if (is == null) {
            return Collections.emptyIterator();
        }
        final MutableBiomeChange change = new MutableBiomeChange();
        return new Iterator<MutableBiomeChange>() {
            private MutableBiomeChange last = new MutableBiomeChange();

            public MutableBiomeChange read() {
                try {
                    int int1 = is.read();
                    if (int1 != -1) {
                        int x = ((int1 << 24) + (is.read() << 16) + (is.read() << 8) + is.read()) << 2;
                        int z = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read()) << 2;
                        int y = (is.read() - 128) << 2;
                        int from = is.readVarInt();
                        int to = is.readVarInt();
                        change.setBiome(x, y, z, from, to);
                        return change;
                    }
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return last != null || ((last = read()) != null);
            }

            @Override
            public MutableBiomeChange next() {
                MutableBiomeChange tmp = last;
                if (tmp == null) {
                    tmp = read();
                }
                last = null;
                return tmp;
            }

            @Override
            public void remove() {
                throw new IllegalArgumentException("CANNOT REMOVE");
            }
        };
    }

    @Override
    public Iterator<Change> getIterator(BlockBag blockBag, int mode, boolean redo) {
        final Queue<ChangePopulator<?>> populators;
        try {
            populators = populators(blockBag, mode, redo);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return new Iterator<>() {
            private Change last;
            private Change next;

            @Override
            public boolean hasNext() {
                return next != null || (next = nextChange(last, populators)) != null;
            }

            @Override
            public Change next() {
                if (!hasNext()) {
                    throw new NoSuchElementException("End of iterator");
                }
                last = next;
                next = null;
                return last;
            }
        };
    }

    public Iterator<MutableFullBlockChange> getFullBlockIterator(BlockBag blockBag, int inventory, final boolean dir) throws
            IOException {
        final FaweInputStream is = getBlockIS();
        if (is == null) {
            return Collections.emptyIterator();
        }
        final MutableFullBlockChange change = new MutableFullBlockChange(blockBag, inventory, dir);
        return new Iterator<MutableFullBlockChange>() {
            private MutableFullBlockChange last = read();

            public MutableFullBlockChange read() {
                try {
                    change.x = posDel.readX(is) + originX;
                    change.y = posDel.readY(is);
                    change.z = posDel.readZ(is) + originZ;
                    idDel.readCombined(is, change);
                    return change;
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return last != null || ((last = read()) != null);
            }

            @Override
            public MutableFullBlockChange next() {
                MutableFullBlockChange tmp = last;
                if (tmp == null) {
                    tmp = read();
                }
                last = null;
                return tmp;
            }

            @Override
            public void remove() {
                throw new IllegalArgumentException("CANNOT REMOVE");
            }
        };
    }

    public Iterator<MutableEntityChange> getEntityIterator(final NBTInputStream is, final boolean create) {
        if (is == null) {
            return Collections.emptyIterator();
        }
        final MutableEntityChange change = new MutableEntityChange(null, create);
        try {
            return new Iterator<MutableEntityChange>() {
                private MutableEntityChange last = read();

                public MutableEntityChange read() {
                    try {
                        change.tag = (CompoundTag) is.readTag();
                        return change;
                    } catch (Exception ignored) {
                    }
                    try {
                        is.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                    return null;
                }

                @Override
                public boolean hasNext() {
                    return last != null || ((last = read()) != null);
                }

                @Override
                public MutableEntityChange next() {
                    MutableEntityChange tmp = last;
                    if (tmp == null) {
                        tmp = read();
                    }
                    last = null;
                    return tmp;
                }

                @Override
                public void remove() {
                    throw new IllegalArgumentException("CANNOT REMOVE");
                }
            };
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    public Iterator<MutableTileChange> getTileIterator(final NBTInputStream is, final boolean create) {
        if (is == null) {
            return Collections.emptyIterator();
        }
        final MutableTileChange change = new MutableTileChange(null, create);
        try {
            return new Iterator<MutableTileChange>() {
                private MutableTileChange last = read();

                public MutableTileChange read() {
                    try {
                        change.tag = (CompoundTag) is.readTag();
                        return change;
                    } catch (Exception ignored) {
                    }
                    try {
                        is.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                    return null;
                }

                @Override
                public boolean hasNext() {
                    return last != null || ((last = read()) != null);
                }

                @Override
                public MutableTileChange next() {
                    MutableTileChange tmp = last;
                    if (tmp == null) {
                        tmp = read();
                    }
                    last = null;
                    return tmp;
                }

                @Override
                public void remove() {
                    throw new IllegalArgumentException("CANNOT REMOVE");
                }
            };
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    @Override
    public ChangeExchangeCoordinator getCoordinatedChanges(BlockBag blockBag, int mode, boolean dir) {
        try {
            return coordinatedChanges(blockBag, mode, dir);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private ChangeExchangeCoordinator coordinatedChanges(final BlockBag blockBag, final int mode, boolean dir) throws IOException {
        Queue<ChangePopulator<?>> populators = populators(blockBag, mode, dir);
        BiConsumer<Exchanger<Change[]>, Change[]> task = (exchanger, array) -> {
            while (fillArray(array, populators)) {
                try {
                    array = exchanger.exchange(array);
                } catch (InterruptedException e) {
                    return;
                }
            }
        };
        return new ChangeExchangeCoordinator(task);
    }

    /**
     * The changes to undo or redo, in the order they have to be applied. Entities come last: placed before the blocks around them, they
     * would be taken for entities these blocks bury.
     */
    private Queue<ChangePopulator<?>> populators(final BlockBag blockBag, final int mode, boolean dir) throws IOException {
        close();
        var blockChange = blockBag != null && mode > 0 ? fullBlockChangePopulator(blockBag, mode, dir) : blockChangePopulator(dir);
        List<CompoundTag> entitiesCreated = readTags(getEntityCreateIS());
        List<CompoundTag> entitiesRemoved = readTags(getEntityRemoveIS());
        if (!entitiesCreated.isEmpty() && !entitiesRemoved.isEmpty()) {
            // An entity this edit both created and removed was there neither before nor after it
            Set<UUID> passing = entitiesCreated.stream().map(CompoundTag::getUUID).collect(Collectors.toSet());
            passing.retainAll(entitiesRemoved.stream().map(CompoundTag::getUUID).collect(Collectors.toSet()));
            entitiesCreated.removeIf(tag -> passing.contains(tag.getUUID()));
            entitiesRemoved.removeIf(tag -> passing.contains(tag.getUUID()));
        }
        return new ArrayDeque<>(List.of(
                new BlockAndTilePopulator(blockChange, readTags(dir ? getTileCreateIS() : getTileRemoveIS()), dir),
                biomeChangePopulator(dir),
                entityChangePopulator(entitiesCreated, true),
                entityChangePopulator(entitiesRemoved, false)
        ));
    }

    private static List<CompoundTag> readTags(@Nullable NBTInputStream stream) {
        List<CompoundTag> tags = new ArrayList<>();
        if (stream != null) {
            try (stream) {
                while (true) {
                    tags.add((CompoundTag) stream.readTag());
                }
            } catch (EOFException ignored) {
            } catch (IOException | RuntimeException e) {
                LOGGER.error("Part of this history cannot be read", e);
            }
        }
        return tags;
    }

    /**
     * {@return the next change, or null at the end}
     *
     * @param reuse a change that is no longer needed, to write the next one to
     */
    @Nullable
    private static Change nextChange(@Nullable Change reuse, Queue<ChangePopulator<?>> populators) {
        for (ChangePopulator<?> populator; (populator = populators.peek()) != null; populators.remove()) {
            Change change = populator.updateOrCreate(reuse);
            if (change != null) {
                return change;
            }
        }
        return null;
    }

    private boolean fillArray(Change[] changes, Queue<ChangePopulator<?>> populators) {
        if (populators.isEmpty()) {
            return false;
        }
        for (int i = 0; i < changes.length; i++) {
            if ((changes[i] = nextChange(changes[i], populators)) == null) {
                return true; // the end is marked, but the elements of the current round still need to be consumed
            }
        }
        return true;
    }

    private static long positionKey(int x, int y, int z) {
        return (x & 0x3FFFFFFL) << 38 | (z & 0x3FFFFFFL) << 12 | y & 0xFFFL;
    }

    /**
     * The block changes, each followed by the tile entity that belongs to it. Both then reach the chunk before it is placed, however
     * many chunks the edit has: a chest is never placed without its content, which would be lost.
     * <p>
     * An edit may have changed a position several times, if it came back to a chunk after placing it. Undoing it restores what was there
     * before the first of these changes, so only that one counts.
     */
    private static final class BlockAndTilePopulator implements ChangePopulator<Change> {

        private final ChangePopulator<? extends Change> blocks;
        private final Long2ObjectLinkedOpenHashMap<CompoundTag> tiles = new Long2ObjectLinkedOpenHashMap<>();
        private final Long2ObjectOpenHashMap<long[]> undone = new Long2ObjectOpenHashMap<>();
        private final boolean redo;
        private CompoundTag tileOfLastBlock;

        private BlockAndTilePopulator(ChangePopulator<? extends Change> blocks, List<CompoundTag> tiles, boolean redo) {
            this.blocks = blocks;
            this.redo = redo;
            for (CompoundTag tag : tiles) {
                long key = positionKey(tag.getInt("x"), tag.getInt("y"), tag.getInt("z"));
                if (redo) {
                    this.tiles.put(key, tag);
                } else {
                    this.tiles.putIfAbsent(key, tag);
                }
            }
        }

        @Nullable
        @Override
        public Change updateOrCreate(@Nullable final Change change) {
            if (tileOfLastBlock != null) {
                CompoundTag tag = tileOfLastBlock;
                tileOfLastBlock = null;
                return tileChange(change, tag);
            }
            Change block = change;
            while ((block = blocks.updateOrCreate(block)) != null) {
                int x;
                int y;
                int z;
                if (block instanceof MutableBlockChange simple) {
                    x = simple.x;
                    y = simple.y;
                    z = simple.z;
                } else {
                    MutableFullBlockChange full = (MutableFullBlockChange) block;
                    x = full.x;
                    y = full.y;
                    z = full.z;
                }
                if (redo || isFirst(x, y, z)) {
                    if (!tiles.isEmpty()) {
                        tileOfLastBlock = tiles.remove(positionKey(x, y, z));
                    }
                    return block;
                }
            }
            // Only their data changed, not the blocks
            return tiles.isEmpty() ? null : tileChange(change, tiles.removeFirst());
        }

        private boolean isFirst(int x, int y, int z) {
            long[] section = undone.computeIfAbsent(positionKey(x >> 4, y >> 4, z >> 4), k -> new long[64]);
            int index = (y & 15) << 8 | (z & 15) << 4 | x & 15;
            long bit = 1L << index;
            boolean first = (section[index >> 6] & bit) == 0;
            section[index >> 6] |= bit;
            return first;
        }

        private MutableTileChange tileChange(@Nullable Change reuse, CompoundTag tag) {
            if (reuse instanceof MutableTileChange change) {
                change.tag = tag;
                change.create = redo;
                return change;
            }
            return new MutableTileChange(tag, redo);
        }

        @Override
        public @NotNull Change create() {
            throw new UnsupportedOperationException();
        }

        @Override
        public @Nullable Change populate(@NotNull final Change change) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean accepts(final Change change) {
            return change instanceof MutableTileChange || blocks.accepts(change);
        }

    }

    private static ChangePopulator<MutableEntityChange> entityChangePopulator(List<CompoundTag> tags, boolean create) {
        Iterator<CompoundTag> iterator = tags.iterator();
        return new ChangePopulator<>() {

            @Override
            public @NotNull MutableEntityChange create() {
                return new MutableEntityChange(null, create);
            }

            @Override
            public @Nullable MutableEntityChange populate(@NotNull final MutableEntityChange change) {
                if (!iterator.hasNext()) {
                    return null;
                }
                change.tag = iterator.next();
                change.create = create;
                return change;
            }

            @Override
            public boolean accepts(final Change change) {
                return change instanceof MutableEntityChange;
            }

        };
    }

    private ChangePopulator<MutableFullBlockChange> fullBlockChangePopulator(BlockBag blockBag, int mode, boolean dir) throws
            IOException {
        final FaweInputStream is = getBlockIS();
        if (is == null) {
            return ChangePopulator.empty();
        }
        class Populator implements ChangePopulator<MutableFullBlockChange> {

            @Override
            public @NotNull MutableFullBlockChange create() {
                return new MutableFullBlockChange(blockBag, mode, dir);
            }

            @Override
            public @Nullable MutableFullBlockChange populate(@NotNull final MutableFullBlockChange change) {
                try {
                    change.x = posDel.readX(is) + originX;
                    change.y = posDel.readY(is);
                    change.z = posDel.readZ(is) + originZ;
                    idDel.readCombined(is, change);
                    return change;
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean accepts(final Change change) {
                return change instanceof MutableFullBlockChange;
            }

        }
        return new Populator();

    }

    private ChangePopulator<MutableBlockChange> blockChangePopulator(boolean dir) throws IOException {
        final FaweInputStream is = getBlockIS();
        if (is == null) {
            return ChangePopulator.empty();
        }
        class Populator implements ChangePopulator<MutableBlockChange> {

            @Override
            public @NotNull MutableBlockChange create() {
                return new MutableBlockChange(0, 0, 0, BlockTypes.AIR.getInternalId());
            }

            @Override
            public @Nullable MutableBlockChange populate(@NotNull final MutableBlockChange change) {
                try {
                    change.x = posDel.readX(is) + originX;
                    change.y = posDel.readY(is);
                    change.z = posDel.readZ(is) + originZ;
                    idDel.readCombined(is, change, dir);
                    return change;
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean accepts(final Change change) {
                return change instanceof MutableBlockChange;
            }

        }
        return new Populator();
    }

    private ChangePopulator<MutableBiomeChange> biomeChangePopulator(boolean dir) throws IOException {
        final FaweInputStream is = getBiomeIS();
        if (is == null) {
            return ChangePopulator.empty();
        }
        class Populator implements ChangePopulator<MutableBiomeChange> {

            private final LongSet undone = new LongOpenHashSet();

            @Override
            public @NotNull MutableBiomeChange create() {
                return new MutableBiomeChange();
            }

            @Override
            public @Nullable MutableBiomeChange populate(@NotNull final MutableBiomeChange change) {
                try {
                    int int1;
                    while ((int1 = is.read()) != -1) {
                        int x = ((int1 << 24) + (is.read() << 16) + (is.read() << 8) + is.read()) << 2;
                        int z = ((is.read() << 24) + (is.read() << 16) + (is.read() << 8) + is.read()) << 2;
                        int y = (is.read() - 128) << 2;
                        int from = is.readVarInt();
                        int to = is.readVarInt();
                        if (dir || undone.add(positionKey(x, y, z))) {
                            change.setBiome(x, y, z, from, to);
                            return change;
                        }
                    }
                } catch (EOFException ignored) {
                } catch (Exception e) {
                    e.printStackTrace();
                }
                try {
                    is.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
                return null;
            }

            @Override
            public boolean accepts(final Change change) {
                return change instanceof MutableBiomeChange;
            }

        }
        return new Populator();
    }

    @Override
    public Iterator<Change> getIterator(final boolean dir) {
        return getIterator(null, 0, dir);
    }

    @Override
    public Iterator<Change> backwardIterator() {
        return getIterator(false);
    }

    @Override
    public Iterator<Change> forwardIterator() {
        return getIterator(true);
    }

    protected SimpleChangeSetSummary summarizeShallow() {
        return new SimpleChangeSetSummary(getOriginX(), getOriginZ());
    }

    @Override
    public SimpleChangeSetSummary summarize(Region region, boolean shallow) {
        int ox = getOriginX();
        int oz = getOriginZ();
        SimpleChangeSetSummary summary = summarizeShallow();
        if (region != null && !region.contains(ox, oz)) {
            return summary;
        }
        try (FaweInputStream fis = getBlockIS()) {
            if (fis == null) {
                return summary;
            }
            if (!shallow) {
                int amount = (Settings.settings().HISTORY.BUFFER_SIZE - HEADER_SIZE) / 9;
                MutableFullBlockChange change = new MutableFullBlockChange(null, 0, false);
                for (int i = 0; i < amount; i++) {
                    int x = posDel.readX(fis) + ox;
                    int y = posDel.readY(fis);
                    int z = posDel.readZ(fis) + oz;
                    idDel.readCombined(fis, change);
                    summary.add(x, z, change.to);
                }
            }
        } catch (EOFException ignored) {
        } catch (IOException e) {
            e.printStackTrace();
        }
        return summary;
    }

}
