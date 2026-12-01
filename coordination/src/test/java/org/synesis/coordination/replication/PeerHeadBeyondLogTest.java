package org.synesis.coordination.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.synesis.coordination.application.WorkIntentService;
import org.synesis.coordination.domain.collaboration.ResourceSelector;
import org.synesis.coordination.domain.collaboration.WorkIntent;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationCodec;
import org.synesis.coordination.persistence.ReplicationMessage;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.identity.NodeIdentity;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.link.session.PeerSession;
import org.synesis.link.session.SessionCloseReason;

/**
 * A peer that names a head beyond what it serves, and answers every pull with entries this computer already holds,
 * must not hold the exchange's single worker: the pull ends once a page moves the copy nowhere, the peer is reported
 * connected, and the next pull still runs.
 */
@Timeout(60)
final class PeerHeadBeyondLogTest {

    // region Fields

    /**
     * The member's live session to the peer, closed after the test.
     */
    private PeerSession session;

    /**
     * The log exchange under test, closed after the test.
     */
    private LogExchange exchange;

    /**
     * The peer's prepared invitation host, closed after the test.
     */
    private Onboarding.PreparedHost host;

    /**
     * This computer's prepared join, closed after the test.
     */
    private Onboarding.PreparedJoin join;

    // endregion

    // region Setup

    /**
     * Closes the session and every opened resource, ignoring failures.
     */
    @AfterEach
    void close() {
        if (session != null) {
            session.closeGracefully(SessionCloseReason.LOCAL_REQUEST);
        }
        for (AutoCloseable resource : new AutoCloseable[] {exchange, join, host}) {
            try {
                if (resource != null) {
                    resource.close();
                }
            } catch (Exception ignored) {
                // Best effort.
            }
        }
    }

    // endregion

    // region Tests

    /**
     * A peer that names a head beyond its log and keeps answering with held entries is reported connected, and a second
     * pull still asks for heads.
     */
    @Test
    void aPeerHeadBeyondItsLogDoesNotHoldTheExchangeWorker(@TempDir Path temp) throws Exception {
        var project = UUID.randomUUID();
        NodeIdentity peer = new IdentityBootstrap(temp.resolve("peer/profile")).loadOrCreate().identity();
        new IdentityBootstrap(temp.resolve("self/profile")).loadOrCreate();
        Path sourceRoot = temp.resolve("peer/coordination");
        ReplicationSettings.leader(java.util.Set.of()).write(sourceRoot);
        var intentId = UUID.randomUUID();
        var lane = new WorkIntent(intentId, project, "agt-a", "codex", UUID.randomUUID(), "Build a board",
                "CRUD and persistence", "base-commit", List.of(ResourceSelector.pathExact("src/a.py")), 1,
                UUID.randomUUID(), WorkIntent.defaultAuthorityLineage(intentId), WorkIntent.Status.ANNOUNCED,
                WorkIntent.Role.PRODUCER, List.of());
        var source = new PredictionEventStore(sourceRoot, project);
        assertTrue(new WorkIntentService(source, peer).announce(lane).acquired());
        List<byte[]> first = source.entriesAfter(PredictionEventStore.OWN_LOG, 0, 1, 1 << 20);
        assertEquals(1, first.size());

        Path selfRoot = temp.resolve("self/coordination");
        ReplicationSettings.member(peer.nodeId()).write(selfRoot);
        var headsAsked = new AtomicInteger();
        exchange = new LogExchange(selfRoot, project, node -> true, node -> true, () -> {
        });
        host = new Onboarding(temp.resolve("peer/profile"), ignored -> {
        }).createCompactInvitation(null, (remote, payload) -> {
            ReplicationMessage request;
            try {
                request = ReplicationCodec.decode(payload);
            } catch (Exception malformed) {
                return CompletableFuture.failedFuture(malformed);
            }
            ReplicationMessage answer;
            if (request instanceof ReplicationMessage.Heads) {
                headsAsked.incrementAndGet();
                answer = new ReplicationMessage.HeadList(Map.of(peer.nodeId(), 1000L));
            } else {
                answer = new ReplicationMessage.Entries(first);
            }
            return CompletableFuture.completedFuture(ReplicationCodec.encode(answer));
        }, ignored -> {
        });
        CompletableFuture.supplyAsync(() -> {
            try {
                return host.awaitConnectionAndKeepAlive();
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        });
        join = new Onboarding(temp.resolve("self/profile"), ignored -> {
        }).importInvitation(host.invitationLink(), exchange::handle, ignored -> {
        });
        session = join.connectAndKeepAlive();
        exchange.attach(session);

        await(() -> exchange.state(peer.nodeId()) == LogExchange.State.CONNECTED, 10);
        exchange.pullNow();
        await(() -> headsAsked.get() >= 2, 10);
    }

    // endregion

    // region Helpers

    /**
     * Polls a condition until it holds or the seconds run out, failing the test in that case.
     */
    private static void await(BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "condition not reached in " + seconds + " s");
    }

    // endregion
}
