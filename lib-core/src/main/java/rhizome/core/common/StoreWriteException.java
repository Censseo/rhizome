package rhizome.core.common;

/**
 * A durable store refused a write: a full disk, an I/O error, a log it can no longer append to.
 *
 * <p>Its own type because the caller cannot treat it as an ordinary failed block. The block can be
 * unwound and the chain left exact, but the store takes no further write in this process (RocksDB
 * keeps refusing once an append to its log has failed), so the engine marks the node degraded,
 * restart required, instead of failing every later block on a node that looks healthy.
 */
public class StoreWriteException extends IllegalStateException {

    public StoreWriteException(String message, Throwable cause) {
        super(message, cause);
    }
}
