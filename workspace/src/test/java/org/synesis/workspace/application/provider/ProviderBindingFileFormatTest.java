package org.synesis.workspace.application.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.workspace.application.provider.ProviderSessionBindingService.Binding;

/** Pins the JSON file a provider session binding is persisted as. */
class ProviderBindingFileFormatTest {

    // region Fields

    /**
     * The temporary directory the binding file is written into.
     */
    @TempDir Path temp;

    // endregion

    // region Tests

    /**
     * A binding is written in exactly the documented JSON form and reads back equal to the original.
     */
    @Test
    void bindingFileFormatAndRoundTrip() throws IOException {
        Binding binding =
                new Binding(
                        2,
                        "session-1",
                        "project-a",
                        "sl1-node",
                        "claude",
                        "fingerprint-1",
                        "supervisor-1",
                        "worker-1",
                        "worktree-1",
                        "/work/tree",
                        "/control",
                        "synesis/branch",
                        "a".repeat(40),
                        "/git/common",
                        "CREATED",
                        "VERIFIED",
                        "ISOLATED",
                        "ACTIVE",
                        1_700_000_000_000L,
                        1_700_000_001_000L,
                        12L,
                        "WORKSPACE_TRUSTED",
                        3,
                        null);
        Path file = temp.resolve("session-1.json");

        ProviderBindingFile.write(file, binding);

        assertEquals(
                """
        {"schemaVersion":2,"sessionId":"session-1","projectId":"project-a","nodeId":"sl1-node","provider":"claude","providerInstanceFingerprint":"fingerprint-1","supervisorId":"supervisor-1","workerId":"worker-1","worktreeId":"worktree-1","worktreePath":"/work/tree","controlCheckoutPath":"/control","branch":"synesis/branch","baseCommit":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","gitCommonDir":"/git/common","creationState":"CREATED","verificationState":"VERIFIED","lastSeenState":"ISOLATED","status":"ACTIVE","createdAtEpochMillis":1700000000000,"lastSeenEpochMillis":1700000001000,"lastVerifiedProjectSequence":12,"providerTrustState":"WORKSPACE_TRUSTED","bindingVersion":3,"completedAt":null}"""
                        + System.lineSeparator(),
                Files.readString(file, StandardCharsets.UTF_8));
        assertEquals(binding, ProviderBindingFile.read(file));
    }

    /**
     * The temporary file of an atomic replace is not mistaken for a binding.
     */
    @Test
    void theTemporaryFileOfAnAtomicReplaceIsNotABinding() {
        assertTrue(ProviderBindingFile.isBindingOf(Path.of("codex-abc.json"), "codex"));
        assertFalse(ProviderBindingFile.isBindingOf(Path.of("codex-abc.json.tmp-1f2e"), "codex"));
        assertFalse(ProviderBindingFile.isBindingOf(Path.of("claude-abc.json"), "codex"));
    }

    /**
     * A provider matches only its own binding files, not those of a provider whose name it prefixes.
     */
    @Test
    void aProviderMatchesOnlyItsOwnBindingsAndNotOnesItsNamePrefixes() {
        assertFalse(ProviderBindingFile.isBindingOf(Path.of("codex-abc.json"), "co"));
        assertFalse(ProviderBindingFile.isBindingOf(Path.of("co-dex-abc.json"), "co"));
        assertTrue(ProviderBindingFile.isBindingOf(Path.of("co-dex-abc.json"), "co-dex"));
        assertFalse(ProviderBindingFile.isBindingOf(Path.of("codex-.json"), "codex"));
    }

    /**
     * An identifier that could leave its folder through a path separator or parent segment is refused.
     */
    @Test
    void anIdentifierThatCouldLeaveItsFolderIsRefused() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ProviderBindingFile.requireText("..\\..\\evil", "provider"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ProviderBindingFile.requireText("../evil", "provider"));
    }

    // endregion
}
