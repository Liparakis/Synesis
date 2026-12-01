package org.synesis.coordination.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.exception.CoordinationException;

/**
 * {@code code.remote} names the Git remote that code moves through (ADR-0098). It is a name and nothing else, and a
 * file written before it existed still reads as it did.
 */
final class ReplicationCodeRemoteSettingTest {

    // region Constants

    /**
     * A valid Git remote name used as the configured code remote.
     */
    private static final String ORIGIN_REMOTE = "origin";

    /**
     * The leader node ID named in member-role settings files.
     */
    private static final String LEADER_NODE = "sl1-a";

    // endregion

    // region Tests

    /**
     * The code remote is read from both a member file and a leader file alongside the other settings.
     */
    @Test
    void theRemoteIsReadFromAMemberFileAndALeaderFile(@TempDir Path root) throws Exception {
        ReplicationSettings member = read(root, "role=member\nleader=sl1-a\ncode.remote=origin\n");
        assertEquals(ORIGIN_REMOTE, member.codeRemote());
        assertEquals(LEADER_NODE, member.leaderNodeId());

        ReplicationSettings leader = read(root, "role=leader\ncode.remote=upstream\nmember=sl1-b\n");
        assertEquals("upstream", leader.codeRemote());
        assertEquals(Set.of("sl1-b"), leader.members());
    }

    /**
     * A settings file written before the code remote existed still reads and reports no remote.
     */
    @Test
    void aFileWithoutTheRemoteStillReadsAndHasNone(@TempDir Path root) throws Exception {
        assertNull(read(root, "role=member\nleader=sl1-a\n").codeRemote());
        assertNull(read(root, "role=leader\nmember=sl1-b\n").codeRemote());
    }

    /**
     * A settings value with a code remote is written and read back equal.
     */
    @Test
    void theRemoteSurvivesAWrite(@TempDir Path root) throws Exception {
        ReplicationSettings.member(LEADER_NODE).withCodeRemote(ORIGIN_REMOTE).write(root);

        assertEquals(ReplicationSettings.member(LEADER_NODE).withCodeRemote(ORIGIN_REMOTE), ReplicationSettings.read(root).orElseThrow());
    }

    /**
     * Names shaped like an option, a URL, a path or an empty or spaced name are refused with the invalid code.
     */
    @Test
    void aRemoteThatCouldBeAnOptionAUrlOrAPathIsRefused(@TempDir Path root) throws Exception {
        for (String name : new String[] {"", "-delete", "--upload-pack=x", "https://host/repo.git", "../other", "a b", "a/b", ".hidden"}) {
            CoordinationException refused = assertThrows(CoordinationException.class,
                    () -> read(root, "role=member\nleader=sl1-a\ncode.remote=" + name + "\n"), name);
            assertEquals(ReplicationSettings.INVALID, refused.code());
        }
    }

    /**
     * A settings file that sets the code remote twice is refused.
     */
    @Test
    void aRemoteNamedTwiceIsRefused(@TempDir Path root) {
        assertThrows(CoordinationException.class, () -> read(root, "role=leader\ncode.remote=a\ncode.remote=b\n"));
    }

    // endregion

    // region Helpers

    /**
     * Writes a replication settings file with the given text and reads it back.
     */
    private static ReplicationSettings read(Path root, String text) throws Exception {
        Files.writeString(root.resolve(ReplicationSettings.FILE), text, StandardCharsets.UTF_8);
        return ReplicationSettings.read(root).orElseThrow();
    }

    // endregion
}
