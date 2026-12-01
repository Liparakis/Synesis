package org.synesis.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pins the predefined task of the onboarding measurement (ADR-0103, "Two onboarding times, measured apart"): the
 * checked-in fixture fails its one test, the task text is the agreed sentence, and the one-line fix passes the same
 * unchanged test, so every measured run asks for the same, possible work.
 */
@Timeout(60)
final class FirstTaskFixtureTest {

    // region Fields

    /**
     * The directory that holds the working copy of the fixture.
     */
    @TempDir
    Path tmp;

    // endregion

    // region Tests

    /**
     * Proves that the fixture's task file holds exactly the agreed task sentence.
     */
    @Test
    void theTaskTextIsTheAgreedSentence() throws IOException {
        assertEquals("Make the failing test pass without changing the test", Files.readString(fixture().resolve("task.txt"), StandardCharsets.UTF_8).strip());
    }

    /**
     * Proves that the fixture's test fails as checked in, passes after the one-line fix, and is byte-identical to the
     * checked-in test afterwards.
     */
    @Test
    void theFixtureTestFailsUntilTheOneLineFixIsMadeAndThePassingRunLeavesTheTestUnchanged() throws Exception {
        assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"), "the fixture test is a POSIX shell script");
        var work = Files.createDirectories(tmp.resolve("repo"));
        for (String name : new String[]{"lib.sh", "test.sh"}) {
            Files.copy(fixture().resolve("repo").resolve(name), work.resolve(name));
        }

        assertEquals(1, run(work), "the fixture's test must fail before the task is done");

        var lib = work.resolve("lib.sh");
        Files.writeString(lib, Files.readString(lib, StandardCharsets.UTF_8).replace("$1 - $2", "$1 + $2"), StandardCharsets.UTF_8);
        assertEquals(0, run(work), "the fixture's test must pass once the task is done");
        assertEquals(Files.readString(fixture().resolve("repo/test.sh"), StandardCharsets.UTF_8), Files.readString(work.resolve("test.sh"), StandardCharsets.UTF_8));
    }

    // endregion

    // region Helpers

    /**
     * Runs the fixture's test script in a directory and returns its exit code.
     */
    private static int run(Path directory) throws Exception {
        var process = new ProcessBuilder("sh", "test.sh").directory(directory.toFile()).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue();
    }

    /**
     * Finds the checked-in first-task fixture by walking up from the working directory.
     */
    private static Path fixture() {
        var directory = Path.of("").toAbsolutePath();
        while (directory != null && !Files.isDirectory(directory.resolve("docs/fixtures/first-task"))) {
            directory = directory.getParent();
        }
        assertTrue(directory != null, "docs/fixtures/first-task not found above " + Path.of("").toAbsolutePath());
        return directory.resolve("docs/fixtures/first-task");
    }

    // endregion
}
