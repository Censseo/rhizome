package rhizome.persistence.rocksdb;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyHandle;

/**
 * Locks the memtable range-tombstone bound every store inherits from {@link RocksDbStore}.
 */
class RocksDbStoreRangeTombstoneTest {

    @TempDir
    Path dir;

    /** The smallest store: one column family, enough to reach the shared options. */
    private static final class OneFamilyStore extends RocksDbStore {
        OneFamilyStore(Path path) throws IOException {
            super(path.toString(), "test store", "journal".getBytes(UTF_8));
        }

        ColumnFamilyHandle journal() {
            return handles.get(1);
        }
    }

    /**
     * The retention prunes write nested {@code [0, cutoff)} range tombstones, the ledger journal one
     * per block. RocksDB keeps every covering sequence number per fragment when it fragments a
     * memtable's tombstones, so reading or flushing a memtable holding n of them costs memory in n
     * squared: a staging node held 37 335 after three days and could no longer reopen its store
     * (OOM-kill loop, 2026-12-06). Past {@link RocksDbStore#MEMTABLE_MAX_RANGE_DELETIONS} the
     * memtable must be switched out for a flush instead of accumulating them for the life of the WAL.
     */
    @Test
    void nestedRangeTombstonesDoNotAccumulateInTheMemtablePastTheBound() throws Exception {
        try (OneFamilyStore store = new OneFamilyStore(dir)) {
            int written = RocksDbStore.MEMTABLE_MAX_RANGE_DELETIONS * 3;
            for (int i = 1; i <= written; i++) {
                store.db.deleteRange(store.journal(), store.bulkWriteOptions,
                    RocksDbStore.heightKey(0), RocksDbStore.heightKey(i));
            }
            long active = store.db.getLongProperty(store.journal(), "rocksdb.num-entries-active-mem-table");
            assertTrue(active <= RocksDbStore.MEMTABLE_MAX_RANGE_DELETIONS,
                written + " nested range tombstones written, " + active + " still in the active memtable");
        }
    }

    /**
     * A quiet column family pins every WAL file written since its last flush, so boot replays them
     * all. Past {@link RocksDbStore#MAX_TOTAL_WAL_SIZE} of live WAL, RocksDB must flush the quiet
     * family so the oldest files can go, instead of waiting for the default bound of four times the
     * memtable budget.
     */
    @Test
    void aQuietColumnFamilyIsFlushedOnceTheLiveWalPassesTheBound() throws Exception {
        try (OneFamilyStore store = new OneFamilyStore(dir)) {
            store.db.put(store.defaultCf, store.bulkWriteOptions, RocksDbStore.heightKey(0), new byte[8]);
            byte[] value = new byte[64 * 1024];
            long chunks = RocksDbStore.MAX_TOTAL_WAL_SIZE / value.length * 2;
            for (long i = 0; i < chunks; i++) {
                store.db.put(store.journal(), store.bulkWriteOptions, RocksDbStore.heightKey(i), value);
            }
            long quiet = store.db.getLongProperty(store.defaultCf, "rocksdb.num-entries-active-mem-table");
            assertTrue(quiet == 0, "the quiet column family still holds " + quiet + " entries in its memtable after "
                + chunks * value.length / (1024 * 1024) + " MB of WAL");
        }
    }
}
