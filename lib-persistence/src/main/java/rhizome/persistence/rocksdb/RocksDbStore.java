package rhizome.persistence.rocksdb;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteOptions;

import rhizome.core.common.StoreWriteException;
import rhizome.persistence.PersistenceException;

import static rhizome.core.common.Utils.longToBytes;

/**
 * Common scaffolding for the five RocksDB-backed stores.
 *
 * <p>Opening and closing a database, the synced write option, the point-access helpers, and
 * the key/height/long mapping used to be spelled out in every adaptor, three times each with
 * a different exception vocabulary and a fourth time with a different height-key encoding.
 * The scaffolding lives here once: {@code db}, its options and the column-family handles are
 * opened in one place (with the DBOptions kept and closed <em>after</em> {@code db.close()} —
 * closing it while the DB is live corrupts the native heap, and not closing it at all leaked
 * the native handle, audit F12), every helper throws the single {@link PersistenceException}
 * of this module, and the height/bytes key mapping is the one copy every store shares.
 *
 * <p>Every point write in this module is SYNCED ({@link #writeOptions}): a write that
 * advances or rewinds committed state must be fsync-durable before the node reports the
 * block applied (audit F3). The interfaces expose no unsynced write a caller could
 * mistake for a durable one (audit: durability in the type).
 *
 * <p>The ONE exception is the bulk path ({@link #putBulk}/{@link #deleteBulk}), and it is a
 * contract, not a caller choice: it exists solely for the snap-sync bootstrap's seeding
 * window, where a per-entry fsync made importing a large state effectively unusable. Three
 * rules keep that window sound, and each store that opens one is responsible for all three:
 * <ol>
 *   <li>a SYNCED marker ({@code beginBootstrap}) lands before the first bulk write, so a
 *       crash or power loss inside the window is detected at the next boot instead of
 *       running on half-seeded state (audit M8);</li>
 *   <li>the WAL is fsynced every {@link #BULK_SYNC_EVERY} bulk writes ({@link
 *       #noteBulkWrite()}), bounding the power-loss tail inside the window; and</li>
 *   <li>an explicit {@link #syncWal()} barrier runs before the marker clears, so a
 *       successfully closed window is fully durable.</li>
 * </ol>
 * Nothing outside such a marker-guarded window may call the bulk methods — that is the
 * whole difference from the pre-L10 world, where the same unsynced writes were a
 * call-site convention maintained by comments.
 */
abstract class RocksDbStore implements AutoCloseable {

    static {
        // The WriteOptions field initializers below call native methods at construction time:
        // without this, a JVM that opens any store before another loaded the library crashed
        // with UnsatisfiedLinkError — long masked in the test suite by another store loading
        // it first into the shared test JVM (audit 17th pass, latent).
        RocksDB.loadLibrary();
    }

    /** Throttles the unsynced bulk-write tail: one WAL fsync per {@link #BULK_SYNC_EVERY} writes. */
    private static final long BULK_SYNC_EVERY = 4096;

    /**
     * Range tombstones one column family's memtable may hold before RocksDB switches it out for a
     * flush. The retention prunes write nested {@code [0, cutoff)} tombstones (the ledger journal one
     * per block), and RocksDB fragments a memtable's tombstones keeping every covering sequence number
     * per fragment, so reading or flushing n of them costs memory in n squared. A quiet chain writes
     * too little to fill a memtable, so nothing else ever flushed them: a staging node held 37 335
     * after three days and its WAL recovery could no longer finish in any memory (OOM-kill loop,
     * 2026-12-06). At this bound a fragmented list stays near 4 MB.
     */
    static final int MEMTABLE_MAX_RANGE_DELETIONS = 1000;

    /**
     * Live WAL bytes a store may keep before RocksDB flushes the column families that pin the oldest
     * WAL file. A quiet column family (block bodies and headers on a near-empty chain) pins every WAL
     * written since its last flush, and the default bound, four times the memtable budget, is about
     * 4.6 GB for the node store: months of WAL that every boot replays.
     */
    static final long MAX_TOTAL_WAL_SIZE = 64L * 1024 * 1024;

    private final String storeName;

    protected final RocksDB db;
    protected final DBOptions dbOptions;
    /** Shared by every column family; closed with {@link #dbOptions}, after the DB. */
    private final ColumnFamilyOptions cfOptions;

    /** Every open column-family handle, in creation order ({@code default} first). */
    protected final List<ColumnFamilyHandle> handles;
    protected final ColumnFamilyHandle defaultCf;

    // Synced: every write that advances (or rewinds) committed state must be fsync-durable
    // before the node reports the block applied (audit F3).
    protected final WriteOptions writeOptions = new WriteOptions().setSync(true);
    // Unsynced: ONLY for the marker-guarded bootstrap seeding window (see the class javadoc) —
    // a per-entry fsync made snap-sync effectively unusable (audit perf).
    protected final WriteOptions bulkWriteOptions = new WriteOptions().setSync(false);
    private long bulkWritesSinceSync;

    protected RocksDbStore(String path, String storeName, byte[]... cfNames) throws IOException {
        this.storeName = storeName;
        ColumnFamilyOptions familyOptions = new ColumnFamilyOptions()
            .setMemtableMaxRangeDeletions(MEMTABLE_MAX_RANGE_DELETIONS);
        List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(cfNames.length + 1);
        descriptors.add(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, familyOptions));
        for (byte[] name : cfNames) {
            descriptors.add(new ColumnFamilyDescriptor(name, familyOptions));
        }
        // DBOptions is kept and closed in close() AFTER db.close(): never while the DB is live
        // (rocksdbjni keeps referencing it — closing it live corrupts the native heap), and not
        // at all was a native-handle leak (audit F12).
        DBOptions options = new DBOptions()
            .setCreateIfMissing(true)
            .setCreateMissingColumnFamilies(true)
            .setMaxTotalWalSize(MAX_TOTAL_WAL_SIZE);
        List<ColumnFamilyHandle> created = new ArrayList<>();
        RocksDB opened;
        try {
            opened = RocksDB.open(options, path, descriptors, created);
        } catch (RocksDBException e) {
            options.close();
            familyOptions.close();
            throw new IOException("Failed to open " + storeName + " at " + path, e);
        }
        this.db = opened;
        this.dbOptions = options;
        this.cfOptions = familyOptions;
        this.handles = created;
        this.defaultCf = created.get(0);
    }

    // ---- point access, one exception vocabulary (audit: three vocabularies) ----

    protected final byte[] raw(ColumnFamilyHandle cf, byte[] key) {
        try {
            return db.get(cf, key);
        } catch (RocksDBException e) {
            throw new PersistenceException(storeName + " read failed", e);
        }
    }

    protected final void put(ColumnFamilyHandle cf, byte[] key, byte[] value) {
        try {
            db.put(cf, writeOptions, key, value);
        } catch (RocksDBException e) {
            throw new StoreWriteException(storeName + " write failed", e);
        }
    }

    protected final void delete(ColumnFamilyHandle cf, byte[] key) {
        try {
            db.delete(cf, writeOptions, key);
        } catch (RocksDBException e) {
            throw new StoreWriteException(storeName + " delete failed", e);
        }
    }

    // ---- bulk path: marker-guarded bootstrap seeding ONLY (see the class javadoc) ----

    /**
     * Unsynced write for the bootstrap seeding window: process-crash safe (WAL), with the
     * power-loss tail bounded by {@link #noteBulkWrite()} and closed by the window's {@link
     * #syncWal()} barrier. Calling this outside a marker-guarded window is a durability bug.
     */
    protected final void putBulk(ColumnFamilyHandle cf, byte[] key, byte[] value) {
        try {
            db.put(cf, bulkWriteOptions, key, value);
            noteBulkWrite();
        } catch (RocksDBException e) {
            throw new PersistenceException(storeName + " bulk write failed", e);
        }
    }

    /** Unsynced delete, same window contract as {@link #putBulk}. */
    protected final void deleteBulk(ColumnFamilyHandle cf, byte[] key) {
        try {
            db.delete(cf, bulkWriteOptions, key);
            noteBulkWrite();
        } catch (RocksDBException e) {
            throw new PersistenceException(storeName + " bulk delete failed", e);
        }
    }

    /** Bounds the unsynced tail: one WAL fsync per {@link #BULK_SYNC_EVERY} bulk writes. */
    private void noteBulkWrite() {
        if (++bulkWritesSinceSync >= BULK_SYNC_EVERY) {
            syncWal();
            bulkWritesSinceSync = 0;
        }
    }

    /** fsyncs the WAL — the durability barrier that closes a bulk-import window. */
    protected final void syncWal() {
        try {
            db.syncWal();
            bulkWritesSinceSync = 0;
        } catch (RocksDBException e) {
            throw new PersistenceException(storeName + " WAL sync failed", e);
        }
    }

    // ---- key mapping (one copy instead of one per store) ----

    /** Fixed-width height key: 8 bytes big-endian, the sortable layout every store shares. */
    protected static byte[] heightKey(long height) {
        return longToBytes(height);
    }

    /**
     * Decodes an 8-byte big-endian value at {@code offset}. Fixed-width values are written as
     * exactly 8 bytes, so a short record means store corruption — fail with a diagnosable
     * {@link PersistenceException}, not a raw {@code ArrayIndexOutOfBoundsException}
     * (audit: fixed-width decode).
     */
    protected long bytesToLong(byte[] b, int offset) {
        if (b.length < offset + 8) {
            throw new PersistenceException("corrupt " + storeName + ": expected 8-byte value at offset "
                + offset + ", array length " + b.length);
        }
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[offset + i] & 0xFFL);
        }
        return v;
    }

    protected static boolean startsWith(byte[] array, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (array[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    protected static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Override
    public void close() {
        for (ColumnFamilyHandle cf : handles) {
            cf.close();
        }
        writeOptions.close();
        bulkWriteOptions.close();
        db.close();
        dbOptions.close(); // after the DB: rocksdbjni references the options while the DB is live
        cfOptions.close();
    }
}
