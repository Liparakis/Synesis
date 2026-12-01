package org.synesis.cli.command.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.synesis.cli.command.ErrorShapeAssert.assertShaped;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.cli.terminal.ConsoleTerminal;
import org.synesis.cli.terminal.StatusRenderer;

import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.candidate.Candidate;
import org.synesis.link.candidate.CandidateType;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.link.protocol.CompactBootstrapInvitation;
import org.synesis.link.protocol.ProjectInvitation;
import org.synesis.link.protocol.ProtocolVersion;

import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.discovery.KnownProjectRegistry;

import picocli.CommandLine;

/**
 * {@code synesis link invite|join|answer} start the operation on the project's running runtime, print the links, and
 * report whether a new session was established (ADR-0098 step 2, slice 4).
 */
@Timeout(60)
class LinkCommandsTest {

    // region Constants

    /**
     * The Link profile directory name, relative to the temporary directory.
     */
    private static final String PROFILE = "profile";

    /**
     * The registry file name, relative to the temporary directory.
     */
    private static final String REGISTRY_FILE = "registry.json";

    /**
     * The code remote address that project links carry.
     */
    private static final String CODE_REMOTE_URL = "https://example.test/p.git";

    // endregion

    // region Fields

    /**
     * The directory that holds the project, the registry and the profile.
     */
    @TempDir
    Path tmp;

    /**
     * The root of the initialized project.
     */
    private Path root;

    /**
     * The runtime that stands in for the project's running runtime.
     */
    private FakeRuntime runtime;

    // endregion

    // region Setup

    /**
     * Initializes a project and creates a fresh fake runtime before each test.
     */
    @BeforeEach
    void project() throws Exception {
        root = Files.createDirectories(tmp.resolve("project"));
        new ProjectApplicationService().init(root);
        runtime = new FakeRuntime();
    }

    // endregion

    // region Tests

    /**
     * Proves that invite starts the invitation on the runtime, prints its links and code remote, waits, and reports the
     * peer that connected.
     */
    @Test
    void inviteStartsTheInvitationOnTheRuntimePrintsItAndReportsThePeerThatConnected() throws Exception {
        var peer = NodeIdentity.generate().nodeId();
        runtime.connectsAfterReads = 3;
        runtime.peerNode = peer;

        var invited = invite("--expect", peer);

        assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
        assertEquals(List.of("OPERATION_ID=op-1", "INVITE_LINK=synesis://project/SLP1-test", "EXPIRES_AT=2026-10-16T12:00:00Z", "CODE_REMOTE=origin", "CODE_REMOTE_URL=https://example.test/p.git", "LINK_STATE=CONNECTED", "PEER_NODE_ID=" + peer), invited.stdout());
        assertEquals(1, runtime.commands.size());
        assertTrue(runtime.commands.getFirst().startsWith("invite ") && runtime.commands.getFirst().contains("project=true") && runtime.commands.getFirst().contains("expectedPeer=" + peer), runtime.commands.toString());
    }

    /**
     * Proves that a project invitation without a remote address says why, and that a plain invitation prints only its
     * link and a pending state.
     */
    @Test
    void aProjectInvitationWithoutAnUrlSaysWhyAndAMemberHostsAPlainInvitation() throws Exception {
        runtime.inviteKind = "NO_URL";

        var none = invite("--wait-seconds", "0");

        assertTrue(none.stdout().contains("CODE_REMOTE_URL=NONE"), none.toString());
        assertTrue(none.stdout().stream().anyMatch(line -> line.startsWith("NOTE=this project has several Git remotes")), none.toString());

        runtime.inviteKind = "PLAIN";
        var plain = invite("--wait-seconds", "0");

        assertEquals(ExitCodes.OK, plain.exit(), plain.toString());
        assertEquals(List.of("OPERATION_ID=op-1", "INVITE_LINK=synesis://join/SLB3-test", "EXPIRES_AT=2026-10-16T12:00:00Z", "LINK_STATE=PENDING"), plain.stdout());
    }

    /**
     * Proves that the firewall notes are printed after the links and before the link state.
     */
    @Test
    void inviteSaysAfterTheLinksWhenTheFirewallKeepsTheOtherComputerFromDialing() throws Exception {
        var invited = run(cli -> new LinkInviteCommand(cli, project -> runtime, 5, () -> List.of("LINK_FIREWALL=MISSING", "NOTE=fix it", "FIX=run it")), "--wait-seconds", "0");

        assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
        assertEquals(List.of("OPERATION_ID=op-1", "INVITE_LINK=synesis://project/SLP1-test", "EXPIRES_AT=2026-10-16T12:00:00Z", "CODE_REMOTE=origin", "CODE_REMOTE_URL=https://example.test/p.git", "LINK_FIREWALL=MISSING", "NOTE=fix it", "FIX=run it",
                "LINK_STATE=PENDING"), invited.stdout());
    }

    /**
     * Proves that at a terminal the invite lists the join request and accepts it only on an explicit yes.
     */
    @Test
    void atATerminalTheInviteAsksWhoWantsToJoinAndAcceptsOnlyOnAnExplicitYes() throws Exception {
        for (String yes : List.of("y\n", "YES\n", " yes \n")) {
            runtime = new FakeRuntime();
            String peer = joiner();

            var invited = invitedAt(true, yes);

            assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
            assertEquals(List.of("accept-join " + Map.of("nodeId", peer)), runtime.commands.subList(1, runtime.commands.size()), invited.toString());
            assertTrue(invited.stdout().contains("JOIN_REQUEST=" + peer + " REQUESTED_AT=2026-10-16T12:00:00Z EXPIRES_AT=2026-10-16T12:10:00Z"), invited.toString());
            assertTrue(invited.stdout().getLast().contains("JOIN_REQUEST=" + peer + " STATE=ACCEPTED"), invited.toString());
            assertTrue(invited.stdout().stream().anyMatch(line -> line.contains(peer + " wants to join project. Accept? [y/N] ")), invited.toString());
        }
    }

    /**
     * Proves that at a terminal the invite declines on no, a blank line, any other answer and the end of input.
     */
    @Test
    void atATerminalTheInviteDeclinesOnNoOnABlankLineOnAnythingElseAndOnTheEndOfInput() throws Exception {
        for (String answer : List.of("n\n", "no\n", "\n", "maybe\n", "yes please\n", "")) {
            runtime = new FakeRuntime();
            String peer = joiner();

            var invited = invitedAt(true, answer);

            assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
            assertEquals(List.of("decline-join " + Map.of("nodeId", peer)), runtime.commands.subList(1, runtime.commands.size()), "answer " + answer.strip() + ": " + invited);
            assertTrue(invited.stdout().getLast().contains("JOIN_REQUEST=" + peer + " STATE=DECLINED"), invited.toString());
        }
    }

    /**
     * Proves that without a terminal the invite asks nothing and decides nothing, so the accept command still does.
     */
    @Test
    void inAScriptTheInviteAsksNothingAndDecidesNothingSoLinkAcceptStillDoes() throws Exception {
        String peer = joiner();

        var invited = invitedAt(false, "y\n");

        assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
        assertEquals(1, runtime.commands.size(), "only the invite itself: " + runtime.commands);
        assertEquals(List.of("OPERATION_ID=op-1", "INVITE_LINK=synesis://project/SLP1-test", "EXPIRES_AT=2026-10-16T12:00:00Z", "CODE_REMOTE=origin", "CODE_REMOTE_URL=https://example.test/p.git", "LINK_STATE=CONNECTED", "PEER_NODE_ID=" + peer),
                invited.stdout());
    }

    /**
     * Proves that nothing is asked when the connected computer has no join request or the invitation is not a project
     * invitation.
     */
    @Test
    void atATerminalNothingIsAskedWhenTheConnectedComputerHasNoJoinRequestOrTheInvitationIsNotAProjectOne() throws Exception {
        joiner();
        runtime.joinRequests = List.of();

        var none = invitedAt(true, "y\n");

        assertEquals(ExitCodes.OK, none.exit(), none.toString());
        assertEquals(1, runtime.commands.size(), runtime.commands.toString());
        assertTrue(none.stdout().stream().noneMatch(line -> line.contains("Accept?")), none.toString());

        runtime = new FakeRuntime();
        joiner();
        runtime.inviteKind = "PLAIN";

        var plain = invitedAt(true, "y\n");

        assertEquals(1, runtime.commands.size(), runtime.commands.toString());
        assertTrue(plain.stdout().stream().noneMatch(line -> line.contains("Accept?")), plain.toString());
    }

    /**
     * Proves that a decision the runtime refuses is reported as a local-configuration failure.
     */
    @Test
    void aDecisionTheRuntimeRefusesIsReportedNotHidden() throws Exception {
        joiner();
        runtime.decisionRejection = "JOIN_REQUEST_UNKNOWN";

        var invited = invitedAt(true, "y\n");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, invited.exit(), invited.toString());
    }

    /**
     * Proves that a session that existed before the invite is not taken as the connection, so the wait ends with
     * LINK_WAIT_TIMEOUT.
     */
    @Test
    void aSessionThatAlreadyExistedIsNotTheOneConnected() throws Exception {
        runtime.existingSession = "old-session";

        var invited = invite("--wait-seconds", "1");

        assertEquals(ExitCodes.COMMAND_FAILED, invited.exit(), invited.toString());
        assertTrue(invited.stdout().contains("LINK_STATE=WAITING"), invited.toString());
        assertTrue(invited.stdout().stream().noneMatch(line -> line.startsWith("PEER_NODE_ID")), invited.toString());
        assertShaped(invited.stderr(), "LINK_WAIT_TIMEOUT");
    }

    /**
     * Proves that an invitation that expires without a session is reported as failed with its reason and detail.
     */
    @Test
    void anInvitationThatEndsWithoutASessionSaysWhyItFailed() throws Exception {
        runtime.endsWithoutSession = true;
        runtime.endedOperations = List.of(expired("op-1"));

        var invited = invite();

        assertEquals(ExitCodes.COMMAND_FAILED, invited.exit(), invited.toString());
        assertEquals(List.of("LINK_STATE=FAILED", "LINK_FAILURE=EXPIRED", "LINK_FAILURE_DETAIL=the invitation expired before the other computer connected"),
                invited.stdout().subList(invited.stdout().size() - 3, invited.stdout().size()));
        assertShaped(invited.stderr(), "EXPIRED");
    }

    /**
     * Proves that an unknown failure reason is reported as LINK_FAILED with the runtime's own message.
     */
    @Test
    void aFailureReasonTheShapeDoesNotKnowIsStillExplainedAndNamedAsALinkFailure() throws Exception {
        runtime.endsWithoutSession = true;
        runtime.endedOperations = List.of(Map.of("operationId", "op-1", "kind", "HOST", "state", "FAILED", "reason", "SOME_NEW_REASON", "message", "something new went wrong"));

        var invited = invite();

        assertEquals(ExitCodes.COMMAND_FAILED, invited.exit(), invited.toString());
        assertShaped(invited.stderr(), "LINK_FAILED");
        assertEquals("MESSAGE=something new went wrong", invited.stderr().get(1));
    }

    /**
     * Proves that every link command refuses a folder that is not an initialized project, in the error shape, and sends
     * the runtime nothing.
     */
    @Test
    void everyLinkCommandRefusesAProjectThatIsNotInitializedWithTheShapeAndKeepsItsCode() throws Exception {
        var bare = Files.createDirectories(tmp.resolve("bare"));
        var node = NodeIdentity.generate().nodeId();
        List<Run> runs = List.of(
                runIn(bare.toString(), cli -> new LinkInviteCommand(cli, project -> runtime, 5, List::of)),
                runIn(bare.toString(), cli -> new LinkJoinCommand(cli, project -> runtime, 5), "synesis://join/SLB3-abc"),
                runIn(bare.toString(), cli -> new LinkAnswerCommand(cli, project -> runtime, 5), "op-1", "synesis://answer/SLA3-x"),
                runIn(bare.toString(), cli -> new LinkRequestsCommand(cli, project -> runtime)),
                runIn(bare.toString(), cli -> new LinkAcceptCommand(cli, project -> runtime), node),
                runIn(bare.toString(), cli -> new LinkDeclineCommand(cli, project -> runtime), node));
        for (Run refused : runs) {
            assertEquals(ExitCodes.LOCAL_CONFIGURATION, refused.exit(), refused.toString());
            assertShaped(refused.stderr(), "NOT_FOUND");
        }
        assertEquals(List.of(), runtime.commands);
    }

    /**
     * Proves that every link command whose runtime cannot be reached refuses with PROJECT_RUNTIME_UNAVAILABLE in the
     * error shape.
     */
    @Test
    void everyLinkCommandWhoseRuntimeCannotBeReachedRefusesWithTheShape() throws Exception {
        RuntimeControl.Source unreachable = project -> {
            throw new IOException("project_runtime_unavailable");
        };
        var node = NodeIdentity.generate().nodeId();
        List<Run> runs = List.of(
                run(cli -> new LinkInviteCommand(cli, unreachable, 5, List::of)),
                run(cli -> new LinkAnswerCommand(cli, unreachable, 5), "op-1", "synesis://answer/SLA3-x"),
                run(cli -> new LinkRequestsCommand(cli, unreachable)),
                run(cli -> new LinkAcceptCommand(cli, unreachable), node),
                run(cli -> new LinkDeclineCommand(cli, unreachable), node));
        for (Run refused : runs) {
            assertEquals(ExitCodes.LOCAL_CONFIGURATION, refused.exit(), refused.toString());
            assertShaped(refused.stderr(), "PROJECT_RUNTIME_UNAVAILABLE");
        }
    }

    /**
     * Proves that an invitation of another compatibility keeps its wording and gains a fix.
     */
    @Test
    void anInvitationThatIsNotValidKeepsItsWordingAndGetsItsFix() throws Exception {
        var joined = runIn(root.toString(), cli -> new LinkJoinCommand(cli, project -> runtime, 5), "synesis://project/SLP1-AAAA");

        assertShaped(joined.stderr(), "INCOMPATIBLE_VERSION");
        assertFalse(joined.stderr().get(1).contains("could not complete"), joined.toString());
    }

    /**
     * Proves that an operation whose session ended, or that the runtime forgot, is reported as SESSION_ENDED or
     * OPERATION_UNKNOWN and never as a bare failure.
     */
    @Test
    void anOperationThatConnectedButWhosePeerIsGoneOrThatTheRuntimeForgotIsNeverABareFailure() throws Exception {
        runtime.endsWithoutSession = true;
        runtime.endedOperations = List.of(Map.of("operationId", "op-1", "kind", "HOST", "state", "CONNECTED"));

        var vanished = invite();

        assertEquals(ExitCodes.COMMAND_FAILED, vanished.exit(), vanished.toString());
        assertTrue(vanished.stdout().contains("LINK_FAILURE=SESSION_ENDED"), vanished.toString());
        assertShaped(vanished.stderr(), "SESSION_ENDED");
        runtime.endedOperations = List.of();
        var forgotten = invite();
        assertTrue(forgotten.stdout().contains("LINK_FAILURE=OPERATION_UNKNOWN"), forgotten.toString());
        assertShaped(forgotten.stderr(), "OPERATION_UNKNOWN");
    }

    /**
     * Proves that an answer pasted after the invitation expired reports that it expired.
     */
    @Test
    void anAnswerPastedAfterTheInvitationExpiredSaysItExpired() throws Exception {
        runtime.answerRejection = "OPERATION_NOT_FOUND";
        runtime.endsWithoutSession = true;
        runtime.endedOperations = List.of(expired("op-1"));

        var answered = run(cli -> new LinkAnswerCommand(cli, project -> runtime, 5), "op-1", "synesis://answer/SLA3-x");

        assertEquals(ExitCodes.COMMAND_FAILED, answered.exit(), answered.toString());
        assertEquals(List.of("OPERATION_ID=op-1", "LINK_STATE=FAILED", "LINK_FAILURE=EXPIRED", "LINK_FAILURE_DETAIL=the invitation expired before the other computer connected"),
                answered.stdout());
        assertShaped(answered.stderr(), "EXPIRED");
        assertEquals("MESSAGE=the invitation expired before the other computer connected", answered.stderr().get(1));
    }

    /**
     * Proves that an answer to an unknown operation is refused with the runtime's code.
     */
    @Test
    void anAnswerToAnOperationNobodyKnowsIsStillRefusedWithTheRuntimesCode() throws Exception {
        runtime.answerRejection = "OPERATION_NOT_FOUND";

        var answered = run(cli -> new LinkAnswerCommand(cli, project -> runtime, 5), "op-9", "synesis://answer/SLA3-x");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, answered.exit(), answered.toString());
        assertShaped(answered.stderr(), "OPERATION_NOT_FOUND");
    }

    /**
     * Proves that waiting zero seconds returns at once with the links and a pending state.
     */
    @Test
    void waitingZeroSecondsReturnsAtOnceWithTheLinks() throws Exception {
        var invited = invite("--wait-seconds", "0");

        assertEquals(ExitCodes.OK, invited.exit(), invited.toString());
        assertEquals("LINK_STATE=PENDING", invited.stdout().getLast());
    }

    /**
     * Proves that an expected peer that is not a node identifier is refused before the runtime is asked.
     */
    @Test
    void anExpectedPeerThatIsNotANodeIdIsRefusedBeforeTheRuntimeIsAsked() throws Exception {
        var invited = invite("--expect", "somebody");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, invited.exit());
        assertShaped(invited.stderr(), "INVALID_NODE_ID");
        assertEquals(List.of(), runtime.commands);
    }

    /**
     * Proves that join sends the invitation to the runtime and prints the operation, the host, the answer link and the
     * connection.
     */
    @Test
    void joinPrintsTheAnswerLinkForTheOtherNetworkAndTheHostAndReportsTheConnection() throws Exception {
        runtime.connectsAfterReads = 2;
        runtime.peerNode = "sl1-host";

        var joined = run(cli -> new LinkJoinCommand(cli, project -> runtime, 5), "synesis://join/SLB3-abc");

        assertEquals(ExitCodes.OK, joined.exit(), joined.toString());
        assertEquals(List.of("OPERATION_ID=op-2", "HOST_NODE_ID=sl1-host", "ANSWER_LINK=synesis://answer/SLA3-test", "EXPIRES_AT=2026-10-16T12:00:00Z", "LINK_STATE=CONNECTED", "PEER_NODE_ID=sl1-host"),
                joined.stdout());
        assertEquals(List.of("join " + Map.of("inviteUri", "synesis://join/SLB3-abc")), runtime.commands);
    }

    /**
     * Proves that answer sends the answer to the named operation and waits for the connection.
     */
    @Test
    void answerGivesTheAnswerToTheNamedOperationAndWaitsForTheConnection() throws Exception {
        runtime.connectsAfterReads = 2;
        runtime.peerNode = "sl1-joiner";
        runtime.operation = "op-1";

        var answered = run(cli -> new LinkAnswerCommand(cli, project -> runtime, 5), "op-1", "synesis://answer/SLA3-x");

        assertEquals(ExitCodes.OK, answered.exit(), answered.toString());
        assertEquals(List.of("OPERATION_ID=op-1", "LINK_STATE=CONNECTED", "PEER_NODE_ID=sl1-joiner"), answered.stdout());
        assertEquals(List.of("answer " + Map.of("operationId", "op-1", "answerUri", "synesis://answer/SLA3-x")), runtime.commands);
    }

    /**
     * Proves that a refusal of the runtime is printed with its code and the exit code of that kind of failure.
     */
    @Test
    void aRefusalOfTheRuntimeIsPrintedWithItsCodeAndTheExitCodeOfThatKindOfFailure() throws Exception {
        runtime.rejection = "INVITE_INVALID";

        var joined = run(cli -> new LinkJoinCommand(cli, project -> runtime, 5), "synesis://join/SLB3-abc");

        assertEquals(ExitCodes.INVITE_INVALID, joined.exit());
        assertShaped(joined.stderr(), "INVITE_INVALID");
    }

    /**
     * Proves that a runtime that cannot be reached is reported and nothing is waited for.
     */
    @Test
    void aRuntimeThatCannotBeReachedIsReportedAndNothingIsWaitedFor() throws Exception {
        var joined = run(cli -> new LinkJoinCommand(cli, project -> {
            throw new IOException("project_runtime_unavailable");
        }, 5), "synesis://join/SLB3-abc");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, joined.exit());
        assertShaped(joined.stderr(), "PROJECT_RUNTIME_UNAVAILABLE");
    }

    /**
     * Proves that joining a project link finds the project in the registry without a folder and asks the runtime to
     * follow it.
     */
    @Test
    void joiningAProjectLinkFindsTheProjectInTheRegistryWithoutAFolderAndAsksItsRuntimeToFollow() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));
        registry.register(root);
        var link = projectLink(CODE_REMOTE_URL);
        runtime.connectsAfterReads = 2;
        runtime.peerNode = "sl1-host";

        var joined = runIn(null, cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), link);

        assertEquals(ExitCodes.OK, joined.exit(), joined.toString());
        assertEquals(List.of("join-project-link " + Map.of("link", link)), runtime.commands);
        assertTrue(joined.stdout().contains("PROJECT_FOLDER=" + root), joined.toString());
        assertTrue(joined.stdout().contains("LINK_STATE=CONNECTED"), joined.toString());
    }

    /**
     * Proves that joining reports when this computer cannot fetch from the code remote and still joins.
     */
    @Test
    void joiningAProjectLinkSaysWhenThisComputerCannotFetchFromTheCodeRemoteAndStillJoins() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));
        registry.register(root);
        GitProcessRunner.run(root, "init");
        GitProcessRunner.run(root, "remote", "add", "synesis", tmp.resolve("gone.git").toString());
        runtime.connectsAfterReads = 2;
        runtime.peerNode = "sl1-host";
        runtime.codeRemote = "synesis";

        var joined = runIn(null, cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), projectLink(CODE_REMOTE_URL));

        assertEquals(ExitCodes.OK, joined.exit(), joined.toString());
        assertTrue(joined.stdout().contains("CODE_REMOTE_CHECK=CODE_REMOTE_UNAVAILABLE"), joined.toString());
        assertTrue(joined.stdout().stream().anyMatch(line -> line.startsWith("CODE_REMOTE_DETAIL=") && line.contains("git fetch synesis")), joined.toString());
        assertTrue(joined.stdout().contains("LINK_STATE=CONNECTED"), joined.toString());
    }

    /**
     * Proves that a project link of a project that is not on this computer says where to clone from and does nothing.
     */
    @Test
    void joiningAProjectLinkOfAProjectNotOnThisComputerTellsWhereToCloneFromAndDoesNothing() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));

        var joined = runIn(null, cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), projectLink(CODE_REMOTE_URL));

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, joined.exit(), joined.toString());
        assertShaped(joined.stderr(), "PROJECT_NOT_ON_THIS_COMPUTER");
        assertTrue(joined.stdout().contains("CODE_REMOTE_URL=https://example.test/p.git"), joined.toString());
        assertTrue(joined.stdout().stream().anyMatch(line -> line.startsWith("NEXT=") && line.contains("--into")), joined.toString());
        assertEquals(List.of(), runtime.commands);
    }

    /**
     * Proves that joining into a new folder makes it a copy of the project whose code comes over Link, registers it and
     * asks the runtime to follow.
     */
    @Test
    void joiningAProjectLinkIntoANewFolderMakesItACopyThatGetsTheCodeOverLinkAndAsksItsRuntimeToFollow() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));
        var into = tmp.resolve("joined");
        var link = projectLink(CODE_REMOTE_URL);
        runtime.connectsAfterReads = 2;
        runtime.peerNode = "sl1-host";

        var joined = runIn(null, cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), link, "--into", into.toString());

        assertEquals(ExitCodes.OK, joined.exit(), joined.toString());
        assertEquals(List.of("join-project-link " + Map.of("link", link)), runtime.commands);
        assertTrue(joined.stdout().contains("PROJECT_FOLDER=" + into), joined.toString());
        assertTrue(joined.stdout().stream().anyMatch(line -> line.startsWith("NEXT=") && line.contains("over Link")), joined.toString());
        assertTrue(Files.exists(into.resolve(".synesis/project.json")), "the folder is a copy of the project");
        assertFalse(Files.exists(into.resolve(".git")), "its code comes over Link once the owner accepts");
        assertEquals(List.of(into), registry.projects().stream().map(KnownProjectRegistry.ProjectView::path).toList());
    }

    /**
     * Proves that joining into a folder that holds anything is refused before the runtime is asked and writes nothing.
     */
    @Test
    void joiningIntoAFolderThatHoldsAnythingIsRefusedBeforeTheRuntimeIsAsked() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));
        var into = Files.createDirectories(tmp.resolve("busy"));
        Files.writeString(into.resolve("notes.txt"), "mine\n");

        var joined = runIn(null, cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), projectLink(null), "--into", into.toString());

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, joined.exit(), joined.toString());
        assertShaped(joined.stderr(), "PROJECT_FOLDER_NOT_EMPTY");
        assertEquals(List.of(), runtime.commands);
        assertFalse(Files.exists(into.resolve(".synesis")), "nothing was written into it");
    }

    /**
     * Proves that a folder given with a project link must be that project, and that only the chosen folder is
     * registered.
     */
    @Test
    void joiningAProjectLinkWithAFolderChecksThatFolderIsTheProject() throws Exception {
        var registry = new KnownProjectRegistry(tmp.resolve(REGISTRY_FILE));
        var other = Files.createDirectories(tmp.resolve("other"));
        new ProjectApplicationService().init(other);
        var link = projectLink(null);

        var wrong = runIn(other.toString(), cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), link);
        var right = runIn(root.toString(), cli -> new LinkJoinCommand(cli, project -> runtime, 5, registry), link, "--wait-seconds", "0");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, wrong.exit(), wrong.toString());
        assertShaped(wrong.stderr(), "PROJECT_IDENTITY_MISMATCH");
        assertEquals(ExitCodes.OK, right.exit(), right.toString());
        assertEquals(List.of("join-project-link " + Map.of("link", link)), runtime.commands);
        assertEquals(List.of(root), registry.projects().stream().map(KnownProjectRegistry.ProjectView::path).toList(), "the chosen folder is registered, the wrong one is not");
    }

    /**
     * Proves that a project link of another compatibility number is refused before the runtime is asked.
     */
    @Test
    void aProjectLinkOfAnotherCompatibilityNumberIsRefusedBeforeTheRuntimeIsAsked() throws Exception {
        var joined = runIn(root.toString(), cli -> new LinkJoinCommand(cli, project -> runtime, 5), "synesis://project/SLP1-AAAA");

        assertEquals(ExitCodes.INCOMPATIBLE_VERSION, joined.exit(), joined.toString());
        assertEquals(List.of(), runtime.commands);
    }

    /**
     * Proves that requests lists the computers waiting to join.
     */
    @Test
    void requestsListsTheComputersWaitingToJoin() throws Exception {
        runtime.joinRequests = List.of(Map.of("nodeId", "sl1-friend", "requestedAt", "2026-10-16T12:00:00Z", "expiresAt", "2026-10-16T12:10:00Z"));

        var listed = run(cli -> new LinkRequestsCommand(cli, project -> runtime));

        assertEquals(ExitCodes.OK, listed.exit(), listed.toString());
        assertEquals(List.of("JOIN_REQUESTS=1", "JOIN_REQUEST=sl1-friend REQUESTED_AT=2026-10-16T12:00:00Z EXPIRES_AT=2026-10-16T12:10:00Z"), listed.stdout());
    }

    /**
     * Proves that accept and decline send the node to the runtime and print the outcome.
     */
    @Test
    void acceptAndDeclineTellTheRuntimeWhichNodeAndPrintTheOutcome() throws Exception {
        var node = NodeIdentity.generate().nodeId();

        var accepted = run(cli -> new LinkAcceptCommand(cli, project -> runtime), node);
        var declined = run(cli -> new LinkDeclineCommand(cli, project -> runtime), node);

        assertEquals(List.of("JOIN_REQUEST=" + node + " STATE=ACCEPTED"), accepted.stdout());
        assertEquals(List.of("JOIN_REQUEST=" + node + " STATE=DECLINED"), declined.stdout());
        assertEquals(List.of("accept-join " + Map.of("nodeId", node), "decline-join " + Map.of("nodeId", node)), runtime.commands);
    }

    /**
     * Proves that deciding on a request that is gone is reported with the runtime's code, and that a value that is not
     * a node identifier is refused.
     */
    @Test
    void decidingOnARequestThatIsGoneIsReportedWithTheRuntimesCode() throws Exception {
        runtime.rejection = "JOIN_REQUEST_UNKNOWN";

        var accepted = run(cli -> new LinkAcceptCommand(cli, project -> runtime), NodeIdentity.generate().nodeId());
        var notANode = run(cli -> new LinkDeclineCommand(cli, project -> runtime), "somebody");

        assertEquals(ExitCodes.LOCAL_CONFIGURATION, accepted.exit());
        assertShaped(accepted.stderr(), "JOIN_REQUEST_UNKNOWN");
        assertShaped(notANode.stderr(), "INVALID_NODE_ID");
    }

    // endregion

    // region Helpers

    /**
     * Runs a link command against the project, with the project option prepended, and returns what it printed.
     */
    private Run run(Function<CliRuntime, Callable<Integer>> command, String... arguments) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);
        List<String> all = new ArrayList<>(List.of("--project", root.toString()));
        all.addAll(List.of(arguments));
        var exit = new CommandLine(command.apply(cli)).execute(all.toArray(String[]::new));
        return new Run(exit, out.toString(StandardCharsets.UTF_8).lines().toList(), err.toString(StandardCharsets.UTF_8).lines().toList());
    }

    /**
     * Runs the invite command with a short wait.
     */
    private Run invite(String... arguments) {
        return run(cli -> new LinkInviteCommand(cli, project -> runtime, 5, List::of), arguments);
    }

    /**
     * Runs the invite command at a terminal that is or is not interactive and reads the given text, and returns its
     * standard output.
     */
    private Run invitedAt(boolean terminal, String typed, String... arguments) {
        var out = new ByteArrayOutputStream();
        var person = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new java.io.ByteArrayInputStream(typed.getBytes(StandardCharsets.UTF_8)), terminal);
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(person)), person);
        List<String> all = new ArrayList<>(List.of("--project", root.toString()));
        all.addAll(List.of(arguments));
        var exit = new CommandLine(new LinkInviteCommand(cli, project -> runtime, 5, List::of)).execute(all.toArray(String[]::new));
        return new Run(exit, out.toString(StandardCharsets.UTF_8).lines().toList(), List.of());
    }

    /**
     * Arranges for the fake runtime to connect a new peer that has a pending join request, and returns the peer's node
     * identifier.
     */
    private String joiner() throws java.security.GeneralSecurityException {
        var peer = NodeIdentity.generate().nodeId();
        runtime.connectsAfterReads = 3;
        runtime.peerNode = peer;
        runtime.joinRequests = List.of(Map.of("nodeId", peer, "requestedAt", "2026-10-16T12:00:00Z", "expiresAt", "2026-10-16T12:10:00Z"));
        return peer;
    }

    /**
     * Builds the record of an invitation operation that failed because it expired.
     */
    private static Map<String, Object> expired(String operation) {
        return Map.of("operationId", operation, "kind", "HOST", "state", "FAILED", "reason", "EXPIRED", "message", "the invitation expired before the other computer connected");
    }

    /**
     * Runs a link command with the project option naming a folder, or none when the folder is null, and returns what it
     * printed.
     */
    private Run runIn(String folder, Function<CliRuntime, Callable<Integer>> command, String... arguments) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = new ConsoleTerminal(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        var cli = new CliRuntime(new Onboarding(tmp.resolve(PROFILE), new StatusRenderer(terminal)), terminal);
        List<String> all = new ArrayList<>();
        if (folder != null) {
            all.addAll(List.of("--project", folder));
        }
        all.addAll(List.of(arguments));
        var exit = new CommandLine(command.apply(cli)).execute(all.toArray(String[]::new));
        return new Run(exit, out.toString(StandardCharsets.UTF_8).lines().toList(), err.toString(StandardCharsets.UTF_8).lines().toList());
    }

    /**
     * Creates a project link for the initialized project, with the given code remote address.
     */
    private String projectLink(String url) throws Exception {
        var host = NodeIdentity.generate();
        var location = new ProjectApplicationService().require(root);
        var connection = CompactBootstrapInvitation.createMinimized(host, ProtocolVersion.V1, Instant.now(), Instant.now().plusSeconds(300),
                new byte[CompactBootstrapInvitation.MINIMIZED_CAPABILITY_BYTES],
                List.of(new Candidate(CandidateType.MANUAL, InetAddress.getByName("203.0.113.7"), 4433, 0)));
        return ProjectInvitation.create(host, connection, location.projectId(), location.createdAt(), url).shareLink();
    }

    // endregion

    // region Types

    /**
     * What one invocation of a link command returned.
     */
    private record Run(int exit, List<String> stdout, List<String> stderr) {

        /**
         * Prints the exit code and both streams, for assertion messages.
         */
        @Override
        public String toString() {
            return "exit=" + exit + " stdout=" + stdout + " stderr=" + stderr;
        }
    }

    /**
     * A runtime whose network view gains a peer after a number of reads.
     */
    private static final class FakeRuntime implements RuntimeControl {

        /**
         * The commands the runtime received, each as its name and body.
         */
        final List<String> commands = new ArrayList<>();

        /**
         * The number of network reads after which the peer appears.
         */
        int connectsAfterReads = Integer.MAX_VALUE;

        /**
         * The node identifier of the peer that connects.
         */
        String peerNode = "sl1-peer";

        /**
         * The identifier of a session that existed before the command started, or null.
         */
        String existingSession;

        /**
         * Whether the operations end without ever connecting.
         */
        boolean endsWithoutSession;

        /**
         * The code with which every command is refused, or null.
         */
        String rejection;

        /**
         * The code with which accept and decline are refused, or null.
         */
        String decisionRejection;

        /**
         * The code with which an answer is refused, or null.
         */
        String answerRejection;

        /**
         * The join requests that the onboarding snapshot lists.
         */
        List<Map<String, Object>> joinRequests = List.of();

        /**
         * The operations that the onboarding snapshot lists as ended.
         */
        List<Map<String, Object>> endedOperations = List.of();

        /**
         * The operation identifier that an answer is given to.
         */
        String operation = "op-1";

        /**
         * The kind of invitation the runtime creates: PROJECT, PLAIN or NO_URL.
         */
        String inviteKind = "PROJECT";

        /**
         * The code remote that a joined project link reports, or null.
         */
        String codeRemote;

        /**
         * How many times the network was read.
         */
        private int networkReads;

        /**
         * Records the command and answers it the way the runtime does, or refuses it with the configured code.
         */
        @Override
        public Map<String, Object> command(String name, Map<String, Object> body) throws Rejected {
            if (rejection != null) {
                throw new Rejected(rejection);
            }
            if (decisionRejection != null && name.endsWith("-join")) {
                throw new Rejected(decisionRejection);
            }
            if (answerRejection != null && name.equals("answer")) {
                throw new Rejected(answerRejection);
            }
            commands.add(name + " " + body);
            return switch (name) {
                case "invite" -> switch (inviteKind) {
                    case "PLAIN" -> Map.of("operationId", "op-1", "inviteUri", "synesis://join/SLB3-test", "expiresAt", "2026-10-16T12:00:00Z");
                    case "NO_URL" -> Map.of("operationId", "op-1", "inviteUri", "synesis://project/SLP1-test", "expiresAt", "2026-10-16T12:00:00Z", "kind", "PROJECT", "codeRemoteReason", "SEVERAL_GIT_REMOTES");
                    default -> Map.of("operationId", "op-1", "inviteUri", "synesis://project/SLP1-test", "expiresAt", "2026-10-16T12:00:00Z", "kind", "PROJECT", "codeRemoteName", "origin",
                            "codeRemoteUrl", CODE_REMOTE_URL);
                };
                case "join-project-link", "join" -> {
                    Map<String, Object> started = new java.util.HashMap<>(Map.of("operationId", "op-2", "answerUri", "synesis://answer/SLA3-test", "peerIdentity", "sl1-host", "expiresAt", "2026-10-16T12:00:00Z"));
                    if (codeRemote != null) {
                        started.put("codeRemote", codeRemote);
                    }
                    yield started;
                }
                case "accept-join" -> Map.of("state", "ACCEPTED");
                case "decline-join" -> Map.of("state", "DECLINED");
                default -> Map.of("operationId", operation, "state", "SENDING_TO_JOINER");
            };
        }

        /**
         * Answers a network read with the peers that exist so far, and any other read with the onboarding snapshot.
         */
        @Override
        public Map<String, Object> read(String route) {
            if (route.equals("network")) {
                networkReads++;
                List<Map<String, Object>> peers = new ArrayList<>();
                if (existingSession != null) {
                    peers.add(Map.of("nodeId", "sl1-old", "sessionId", existingSession, "usable", true));
                }
                if (networkReads > connectsAfterReads) {
                    peers.add(Map.of("nodeId", peerNode, "sessionId", "new-session", "usable", true));
                }
                return Map.of("network", Map.of("peers", peers));
            }
            boolean pending = !endsWithoutSession;
            return Map.of("onboarding", Map.of("pendingHosts", pending ? List.of(Map.of("operationId", "op-1")) : List.of(), "pendingJoins", pending ? List.of(Map.of("operationId", "op-2")) : List.of(), "joinRequests", joinRequests,
                    "endedOperations", endedOperations));
        }
    }

    // endregion
}
