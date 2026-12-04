package rhizome.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.EOFException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The import-side chunk reader ({@link SnapshotBootstrap.SpooledChunks}) reports a spool that is
 * shorter than its index claims with its own message, so a bootstrap that replays a damaged spool
 * fails loudly with the chunk named rather than decoding garbage.
 */
class SpooledChunksTest {

    @TempDir
    Path dir;

    @Test
    void aSpoolShorterThanItsIndexFailsTheReplayReadWithItsOwnMessage() throws Exception {
        // The index claims an 8-byte chunk at offset 0, but the file holds only 3 bytes.
        Path file = Files.write(dir.resolve("spool"), new byte[] {1, 2, 3});
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            var chunks = new SnapshotBootstrap.SpooledChunks(channel, new long[] {0}, new long[] {8}, 1);
            var ex = assertThrows(IllegalStateException.class, () -> chunks.get(0));
            assertEquals("snapshot spool read failed at chunk 0", ex.getMessage());
            assertInstanceOf(EOFException.class, ex.getCause());
            assertEquals("spool truncated at chunk 0", ex.getCause().getMessage());
            assertThrows(IndexOutOfBoundsException.class, () -> chunks.get(1));
        }
    }
}
