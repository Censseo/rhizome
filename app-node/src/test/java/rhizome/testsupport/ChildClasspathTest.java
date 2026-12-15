package rhizome.testsupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Locks the contract the process-spawning harnesses rely on: when the build stages a child
 * classpath ({@code rhizome.test.childClasspath}, see {@code stageChildClasspath} in
 * {@code app-node/build.gradle}) the child gets exactly that — not the worker's live
 * {@code java.class.path}, whose entries sibling Gradle tasks rewrite concurrently during a
 * parallel {@code ./gradlew build} (the {@code NoClassDefFoundError: io/activej/promise/Promise}
 * flake). A staged entry that no longer exists must fail here, naming the entry, not in a child.
 */
class ChildClasspathTest {

    @TempDir
    Path tempDir;

    private String restore(String key) {
        String previous = System.getProperty(key);
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
        return previous;
    }

    @Test
    void aStagedClasspathIsUsedVerbatimWhenEveryEntryExists() throws Exception {
        Path jar = Files.createFile(tempDir.resolve("staged.jar"));
        Path dir = Files.createDirectory(tempDir.resolve("staged-dir"));
        String staged = jar + java.io.File.pathSeparator + dir;
        String previous = System.getProperty("rhizome.test.childClasspath");
        try {
            System.setProperty("rhizome.test.childClasspath", staged);
            assertEquals(staged, SubprocessRunner.childClasspath());
        } finally {
            restore("rhizome.test.childClasspath");
            assertEquals(previous, System.getProperty("rhizome.test.childClasspath"));
        }
    }

    @Test
    void aMissingStagedEntryFailsNamingTheEntry() throws Exception {
        Path missing = tempDir.resolve("no-such-jar.jar");
        String previous = System.getProperty("rhizome.test.childClasspath");
        try {
            System.setProperty("rhizome.test.childClasspath", missing.toString());
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                SubprocessRunner::childClasspath);
            assertTrue(thrown.getMessage().contains(missing.toString()),
                "the failure must name the missing entry, got: " + thrown.getMessage());
        } finally {
            restore("rhizome.test.childClasspath");
            assertEquals(previous, System.getProperty("rhizome.test.childClasspath"));
        }
    }

    @Test
    void withoutAStagedClasspathItFallsBackToJavaClassPath() {
        String previous = System.getProperty("rhizome.test.childClasspath");
        try {
            System.clearProperty("rhizome.test.childClasspath");
            assertEquals(System.getProperty("java.class.path"), SubprocessRunner.childClasspath());
        } finally {
            restore("rhizome.test.childClasspath");
            assertEquals(previous, System.getProperty("rhizome.test.childClasspath"));
        }
    }
}
