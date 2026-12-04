package rhizome.node;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * The one positional read of a snapshot chunk from its spool file, shared by the export side
 * ({@link SnapshotService.MaterializedSnapshot}) and the import side ({@link SnapshotBootstrap}).
 * Each caller keeps its own failure wording; only the read loop lives here.
 */
final class SpoolChunkReader {

    private SpoolChunkReader() {}

    /**
     * Fills {@code buf} from {@code channel} starting at {@code offset}. Returns {@code false} when
     * the file ends before the buffer is full, i.e. the spool was truncated under the reader.
     */
    static boolean readFully(FileChannel channel, ByteBuffer buf, long offset) throws IOException {
        while (buf.hasRemaining()) {
            if (channel.read(buf, offset + buf.position()) < 0) {
                return false;
            }
        }
        return true;
    }
}
