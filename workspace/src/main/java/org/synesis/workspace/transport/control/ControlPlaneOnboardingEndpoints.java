package org.synesis.workspace.transport.control;

import static org.synesis.workspace.transport.control.ControlPlaneHttpJson.failure;
import static org.synesis.workspace.transport.control.ControlPlaneHttpJson.newResponse;
import static org.synesis.workspace.transport.control.ControlPlaneHttpJson.ordered;
import static org.synesis.workspace.transport.control.ControlPlaneHttpJson.requiredText;
import static org.synesis.workspace.transport.control.ControlPlaneHttpJson.sendJson;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import org.synesis.link.onboarding.OnboardingFailure;
import org.synesis.link.onboarding.OnboardingFailureCode;
import org.synesis.link.protocol.CompactAnswer;
import org.synesis.link.protocol.CompactBootstrapInvitation;
import org.synesis.link.protocol.IncompatibleVersionException;
import org.synesis.link.protocol.LinkCompatibility;
import org.synesis.workspace.transport.control.ControlPlaneLinkOperations.PendingHost;
import org.synesis.workspace.transport.control.ControlPlaneLinkOperations.PendingJoin;

/**
 * Link onboarding endpoints and the bounded registry of pending host and join operations they create.
 *
 * <p>Owns the operation maps, their expiry, and the locks that guard them, because every endpoint
 * here, the snapshot's pending-operation view, expiry cleanup, and shutdown must observe one
 * consistent registry. The handler holds one instance and never touches the maps directly.
 */
final class ControlPlaneOnboardingEndpoints {

    // region Constants

    /**
     * Upper bound for concurrently pending host and join operations combined.
     */
    private static final int MAX_PENDING_OPERATIONS = 16;

    /**
     * Maximum accepted length of an expected-peer identity.
     */
    private static final int MAX_PEER_LENGTH = 256;

    /**
     * Maximum accepted length of an operation identifier.
     */
    private static final int MAX_OPERATION_ID_LENGTH = 128;

    /**
     * Maximum accepted length of an invitation, answer, or deep-link URI.
     */
    private static final int MAX_LINK_LENGTH = 65_536;

    /**
     * How many ended operations are remembered, so that a client which polls can still say how one ended.
     */
    private static final int MAX_ENDED_OPERATIONS = 32;

    /**
     * The refusal code when no pending onboarding operation matches the request.
     */
    private static final String OPERATION_NOT_FOUND = "OPERATION_NOT_FOUND";

    // endregion

    // region Fields

    /**
     * Owner of Link invitation, import, and teardown operations.
     */
    private final ControlPlaneLinkOperations linkOperations;

    /**
     * Guards {@link #hosts}, {@link #joins}, and {@link #operationExpiry}.
     */
    private final Object operationLock = new Object();

    /**
     * Serializes creation and import of Link invitations, which the Link layer does not support concurrently.
     */
    private final Object onboardingLock = new Object();

    /**
     * Pending host operations by operation id. Guarded by {@link #operationLock}.
     */
    private final Map<String, PendingHost> hosts = new HashMap<>();

    /**
     * Pending join operations by operation id. Guarded by {@link #operationLock}.
     */
    private final Map<String, PendingJoin> joins = new HashMap<>();

    /**
     * Expiry of each pending operation by operation id. Guarded by {@link #operationLock}.
     */
    private final Map<String, Instant> operationExpiry = new HashMap<>();

    /**
     * How the most recently ended operations ended, by operation id, oldest first. Guarded by {@link #operationLock}.
     */
    private final Map<String, Ended> ended = new LinkedHashMap<>() {
        /**
         * Serialization version.
         */
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        /**
         * Drops the oldest ended operation once more than the bound are remembered.
         *
         * @param eldest the oldest entry
         * @return {@code true} when it must go
         */
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Ended> eldest) {
            return size() > MAX_ENDED_OPERATIONS;
        }
    };

    // endregion

    // region Constructors

    /**
     * Creates the onboarding endpoints over a Link operation owner.
     *
     * @param linkOperations supported Link operation owner
     */
    ControlPlaneOnboardingEndpoints(ControlPlaneLinkOperations linkOperations) {
        this.linkOperations = linkOperations;
    }

    // endregion

    // region Package methods

    /**
     * Closes pending Link onboarding handles and then the Link operation owner.
     */
    void close() {
        List<AutoCloseable> pending = new ArrayList<>();
        synchronized (operationLock) {
            pending.addAll(hosts.values());
            pending.addAll(joins.values());
            hosts.clear();
            joins.clear();
            operationExpiry.clear();
        }
        pending.forEach(ControlPlaneOnboardingEndpoints::closeQuietly);
        linkOperations.close();
    }

    /**
     * Describes the non-sensitive pending operations for the snapshot.
     *
     * <p>Invitation and answer links are deliberately omitted; only ids, states, and expiry are exposed. An operation
     * that ended stays listed in {@code endedOperations} for a while, failed ones with their reason, so that no client
     * has to report a bare failure.
     *
     * @return {@code pendingHosts}, {@code pendingJoins}, {@code joinRequests} and {@code endedOperations}
     */
    Map<String, Object> pending() {
        List<Map<String, Object>> pendingHosts = new ArrayList<>();
        List<Map<String, Object>> pendingJoins = new ArrayList<>();
        List<Map<String, Object>> endedOperations = new ArrayList<>();
        synchronized (operationLock) {
            ended.forEach((operationId, how) -> endedOperations.add(how.describe(operationId)));
            for (Map.Entry<String, PendingHost> host : hosts.entrySet()) {
                Instant expiresAt = operationExpiry.get(host.getKey());
                if (expiresAt == null) {
                    continue;
                }
                pendingHosts.add(ordered("operationId", host.getKey(), "state", "WAITING_FOR_CONNECTION", "expiresAt", expiresAt.toString()));
            }
            for (String operationId : joins.keySet()) {
                Instant expiresAt = operationExpiry.get(operationId);
                if (expiresAt == null) {
                    continue;
                }
                pendingJoins.add(ordered("operationId", operationId, "state", "CONNECTING", "expiresAt", expiresAt.toString()));
            }
        }
        List<Map<String, Object>> joinRequests = new ArrayList<>();
        for (ControlPlaneLinkOperations.JoinRequest request : linkOperations.joinRequests()) {
            joinRequests.add(ordered("nodeId", request.nodeId(), "requestedAt", request.requestedAt().toString(), "expiresAt", request.expiresAt().toString()));
        }
        return ordered("pendingHosts", pendingHosts, "pendingJoins", pendingJoins, "joinRequests", joinRequests, "endedOperations", endedOperations);
    }

    /**
     * Routes a {@code synesis://} deep link handed over by the local installation shell.
     *
     * @param exchange HTTP exchange
     * @param body     request body containing {@code uri}
     * @throws IOException when the response cannot be written
     * @throws ApiFailure  when the link is invalid, unsupported, or matches no pending operation
     */
    void deepLink(HttpExchange exchange, Map<String, Object> body) throws IOException, ApiFailure {
        String link = requiredText(body, "uri", MAX_LINK_LENGTH);
        URI parsed;
        try {
            parsed = URI.create(link);
        } catch (IllegalArgumentException malformed) {
            throw failure(400, "URI_INVALID", "deep-link URI is invalid");
        }
        String action = parsed.getHost();
        if (!"synesis".equals(parsed.getScheme()) || action == null) {
            throw failure(400, "URI_UNSUPPORTED", "deep-link URI is not a supported Synesis link");
        }
        if ("join".equals(action)) {
            join(exchange, Map.of("inviteUri", link));
            return;
        }
        if ("answer".equals(action)) {
            String operationId = matchingHostOperation(parseAnswer(link));
            answer(exchange, Map.of("operationId", operationId, "answerUri", link));
            return;
        }
        throw failure(400, "URI_UNSUPPORTED", "deep-link action is not supported");
    }

    /**
     * Creates an invitation and registers it as a pending host operation.
     *
     * <p>The peer connects on its own, so completion is monitored; an answer only helps it through.
     *
     * @param exchange HTTP exchange
     * @param body     request body with optional {@code expectedPeer} and optional boolean
     *                 {@code openRouterPort}, the user's choice to have the router forward a port
     * @throws IOException when the response cannot be written
     * @throws ApiFailure  when capacity is exhausted or the Link layer fails
     */
    void invite(HttpExchange exchange, Map<String, Object> body) throws IOException, ApiFailure {
        sendJson(exchange, 201, startInvitation(body, link -> link));
    }

    /**
     * Creates an invitation, registers its pending host operation and describes it.
     *
     * @param body    request body of {@code invite}
     * @param handOut the link given back as {@code inviteUri}
     * @return the response body
     * @throws ApiFailure when capacity is exhausted or the Link layer fails
     */
    Map<String, Object> startInvitation(Map<String, Object> body, InvitationLink handOut) throws ApiFailure {
        String expectedPeer = body.get("expectedPeer") == null ? null : requiredText(body, "expectedPeer", MAX_PEER_LENGTH);
        boolean openRouterPort = Boolean.TRUE.equals(body.get("openRouterPort"));
        ensureCapacity();
        PendingHost prepared;
        try {
            synchronized (onboardingLock) {
                prepared = linkOperations.createInvitation(expectedPeer, openRouterPort);
            }
        } catch (OnboardingFailure failure) {
            throw onboardingFailure(failure);
        }
        String link = prepared.invitationLink();
        InvitationDetails parsed = parseInvitationDetails(link);
        String operationId = UUID.randomUUID().toString();
        synchronized (operationLock) {
            hosts.put(operationId, prepared);
            operationExpiry.put(operationId, parsed.expiresAt());
        }
        monitorHost(operationId, prepared);
        Map<String, Object> response = newResponse();
        response.put("operationId", operationId);
        try {
            response.put("inviteUri", handOut.of(link));
        } catch (IOException | java.security.GeneralSecurityException | RuntimeException unsigned) {
            cancelQuietly(operationId);
            throw failure(500, "INVITE_NOT_SIGNED", "the invitation could not be signed");
        }
        response.put("peerIdentity", parsed.peerIdentity());
        response.put("expiresAt", parsed.expiresAt().toString());
        response.put("state", "WAITING_FOR_CONNECTION");
        return response;
    }

    /**
     * Imports an invitation as a pending join operation.
     *
     * <p>The join dials the host in the background until it connects or the invitation expires, and
     * the response returns at once with the answer link the host's user may need.
     *
     * @param exchange HTTP exchange
     * @param body     request body containing {@code inviteUri}
     * @throws IOException when the response cannot be written
     * @throws ApiFailure  when the invitation is invalid, capacity is exhausted, or the Link layer fails
     */
    void join(HttpExchange exchange, Map<String, Object> body) throws IOException, ApiFailure {
        sendJson(exchange, 201, startJoin(requiredText(body, "inviteUri", MAX_LINK_LENGTH)));
    }

    /**
     * Imports a connection invitation as a pending join operation and describes it.
     *
     * @param link the {@code SLB3} invitation
     * @return the response body
     * @throws ApiFailure when the invitation is invalid, capacity is exhausted, or the Link layer fails
     */
    Map<String, Object> startJoin(String link) throws ApiFailure {
        return startJoin(link, () -> { });
    }

    /**
     * Imports a connection invitation as a pending join operation, runs {@code beforeConnect}, and only then dials. If
     * the step fails the operation is closed and nothing is dialed.
     *
     * @param link          the {@code SLB3} invitation
     * @param beforeConnect what is done once the invitation is known to be usable, such as taking a role
     * @return the response body
     * @throws ApiFailure when the invitation is invalid, capacity is exhausted, the Link layer fails or the step fails
     */
    Map<String, Object> startJoin(String link, BeforeConnect beforeConnect) throws ApiFailure {
        InvitationDetails parsed = parseInvitationDetails(link);
        ensureCapacity();
        PendingJoin prepared;
        try {
            synchronized (onboardingLock) {
                prepared = linkOperations.importInvitation(link);
            }
        } catch (OnboardingFailure failure) {
            throw onboardingFailure(failure);
        }
        String operationId = UUID.randomUUID().toString();
        synchronized (operationLock) {
            joins.put(operationId, prepared);
            operationExpiry.put(operationId, parsed.expiresAt());
        }
        try {
            beforeConnect.run();
        } catch (ApiFailure | RuntimeException refused) {
            synchronized (operationLock) {
                joins.remove(operationId);
                operationExpiry.remove(operationId);
            }
            closeQuietly(prepared);
            throw refused;
        }
        // Not marked running: a join dials until its invitation expires, and cancelling or expiry
        // must be able to close it, which ends the dialing.
        Thread.ofVirtual().start(() -> {
            Ended outcome = Ended.failed(Ended.JOIN, OnboardingFailureCode.INTERNAL.name());
            try {
                prepared.connect();
                outcome = Ended.connected(Ended.JOIN);
            } catch (OnboardingFailure failed) {
                outcome = Ended.failed(Ended.JOIN, failed);
            } finally {
                finish(joins, operationId, prepared, outcome, prepared.retainsSession());
            }
        });
        Map<String, Object> response = newResponse();
        response.put("operationId", operationId);
        response.put("answerUri", prepared.answerLink());
        response.put("peerIdentity", parsed.peerIdentity());
        response.put("expiresAt", parsed.expiresAt().toString());
        response.put("state", "CONNECTING");
        return response;
    }

    /**
     * Gives a waiting host operation the joiner's answer, which makes it send toward the joiner.
     * The operation keeps waiting for the peer.
     *
     * @param exchange HTTP exchange
     * @param body     request body containing {@code operationId} and {@code answerUri}
     * @throws IOException when the response cannot be written
     * @throws ApiFailure  when the operation is unknown or the Link layer rejects the answer
     */
    void answer(HttpExchange exchange, Map<String, Object> body) throws IOException, ApiFailure {
        String operationId = requiredText(body, "operationId", MAX_OPERATION_ID_LENGTH);
        String answer = requiredText(body, "answerUri", MAX_LINK_LENGTH);
        PendingHost prepared;
        synchronized (operationLock) {
            prepared = hosts.get(operationId);
        }
        if (prepared == null) {
            throw failure(404, OPERATION_NOT_FOUND, "host operation is not available");
        }
        try {
            prepared.importAnswer(answer);
        } catch (OnboardingFailure failure) {
            throw onboardingFailure(failure);
        }
        sendJson(exchange, 200, operationResult(operationId, "SENDING_TO_JOINER"));
    }

    /**
     * Cancels a pending operation and closes its handle, which also ends a join that is still dialing.
     *
     * @param exchange HTTP exchange
     * @param body     request body containing {@code operationId}
     * @throws IOException when the response cannot be written
     * @throws ApiFailure  404 when the operation does not exist
     */
    void cancel(HttpExchange exchange, Map<String, Object> body) throws IOException, ApiFailure {
        String operationId = requiredText(body, "operationId", MAX_OPERATION_ID_LENGTH);
        AutoCloseable pending;
        synchronized (operationLock) {
            pending = hosts.remove(operationId);
            if (pending == null) {
                pending = joins.remove(operationId);
            }
            if (pending == null) {
                throw failure(404, OPERATION_NOT_FOUND, "onboarding operation is not available");
            }
            operationExpiry.remove(operationId);
            ended.put(operationId, Ended.failed(pending instanceof PendingHost ? Ended.HOST : Ended.JOIN, Ended.CANCELLED));
        }
        closeQuietly(pending);
        sendJson(exchange, 200, operationResult(operationId, "CANCELLED"));
    }

    /**
     * Closes and forgets operations past their expiry.
     */
    void cleanupExpiredOperations() {
        Instant now = Instant.now();
        List<AutoCloseable> expired = new ArrayList<>();
        synchronized (operationLock) {
            operationExpiry.entrySet().removeIf(entry -> {
                if (now.isBefore(entry.getValue())) {
                    return false;
                }
                PendingHost host = hosts.remove(entry.getKey());
                PendingJoin join = joins.remove(entry.getKey());
                if (host != null) {
                    expired.add(host);
                }
                if (join != null) {
                    expired.add(join);
                }
                ended.put(entry.getKey(), Ended.failed(host != null ? Ended.HOST : Ended.JOIN, Ended.EXPIRED));
                return true;
            });
        }
        // Closed outside the lock: handle teardown may block.
        expired.forEach(ControlPlaneOnboardingEndpoints::closeQuietly);
    }

    // endregion

    // region Helpers

    /**
     * Cancels a pending operation, ignoring a failure to close its handle.
     *
     * @param operationId the operation
     */
    private void cancelQuietly(String operationId) {
        AutoCloseable pending;
        synchronized (operationLock) {
            pending = hosts.remove(operationId);
            operationExpiry.remove(operationId);
        }
        if (pending != null) {
            closeQuietly(pending);
        }
    }

    /**
     * Finds the single pending host operation whose invitation the given answer belongs to.
     *
     * @param answer parsed answer
     * @return operation id
     * @throws ApiFailure 404 when nothing matches, 409 when more than one operation matches
     */
    private String matchingHostOperation(CompactAnswer answer) throws ApiFailure {
        List<String> matches = new ArrayList<>();
        synchronized (operationLock) {
            for (Map.Entry<String, PendingHost> entry : hosts.entrySet()) {
                try {
                    CompactBootstrapInvitation invitation = CompactBootstrapInvitation.fromShareLink(entry.getValue().invitationLink());
                    if (invitation.sessionId().equals(answer.sessionId())) {
                        matches.add(entry.getKey());
                    }
                } catch (IOException | IllegalArgumentException invalidStoredInvitation) {
                    // A malformed retained handle cannot become a routing oracle.
                }
            }
        }
        if (matches.isEmpty()) {
            throw failure(404, OPERATION_NOT_FOUND, "answer does not match a pending host operation");
        }
        if (matches.size() != 1) {
            throw failure(409, "OPERATION_AMBIGUOUS", "answer matches multiple host operations");
        }
        return matches.getFirst();
    }

    /**
     * Extracts the display details of an invitation.
     *
     * @param link share link
     * @return peer identity and expiry
     * @throws ApiFailure 400 when the link is invalid
     */
    private static InvitationDetails parseInvitationDetails(String link) throws ApiFailure {
        try {
            CompactBootstrapInvitation invitation = CompactBootstrapInvitation.fromShareLink(link);
            return new InvitationDetails(invitation.hostNodeId(), invitation.expiresAt());
        } catch (IncompatibleVersionException differentVersion) {
            throw incompatible(differentVersion.mismatch());
        } catch (IOException | IllegalArgumentException invalid) {
            throw failure(400, "INVITE_INVALID", "invitation link is invalid");
        }
    }

    /**
     * Parses an answer link.
     *
     * @param link share link
     * @return parsed answer
     * @throws ApiFailure 400 when the link is invalid
     */
    private static CompactAnswer parseAnswer(String link) throws ApiFailure {
        try {
            return CompactAnswer.fromShareLink(link);
        } catch (IncompatibleVersionException differentVersion) {
            throw incompatible(differentVersion.mismatch());
        } catch (IOException | IllegalArgumentException invalid) {
            throw failure(400, "ANSWER_INVALID", "answer link is invalid");
        }
    }

    /**
     * A different compatibility number is not a malformed link, so it gets its own code and the
     * message that says which side is older and what to do. The message holds only the two
     * numbers, so it is safe to return.
     */
    private static ApiFailure incompatible(LinkCompatibility.Mismatch mismatch) {
        return failure(400, "INCOMPATIBLE_VERSION", mismatch.message());
    }

    /**
     * Maps a Link onboarding failure to a 400 without leaking its detail.
     *
     * @param failure Link failure
     * @return API failure coded {@code ONBOARDING_<code>}
     */
    private static ApiFailure onboardingFailure(OnboardingFailure failure) {
        if (failure.mismatch() != null) {
            return incompatible(failure.mismatch());
        }
        return failure(400, "ONBOARDING_" + failure.code().name(), "onboarding operation failed");
    }

    /**
     * Builds a bare operation response.
     *
     * @param operationId operation id
     * @param state       operation state
     * @return mutable response body so callers can add fields
     */
    private Map<String, Object> operationResult(String operationId, String state) {
        Map<String, Object> result = newResponse();
        result.put("operationId", operationId);
        result.put("state", state);
        return result;
    }

    /**
     * Retires a finished operation and closes its handle unless the established session must outlive it. How it ended
     * is remembered only while it was still pending: a cancelled or expired operation was retired, with its reason, by
     * whoever closed it.
     *
     * @param registry    {@link #hosts} or {@link #joins}
     * @param operationId operation id
     * @param prepared    the handle that ran
     * @param outcome     how it ended
     * @param retains     whether a connected handle owns a live session and must stay open
     * @param <T>         handle type
     */
    private <T extends AutoCloseable> void finish(Map<String, T> registry, String operationId, T prepared, Ended outcome, boolean retains) {
        synchronized (operationLock) {
            if (registry.remove(operationId, prepared)) {
                operationExpiry.remove(operationId);
                ended.put(operationId, outcome);
            }
        }
        if (!(outcome.connected() && retains)) {
            closeQuietly(prepared);
        }
    }

    /**
     * Retires a host operation once its peer connects or the wait fails.
     *
     * @param operationId operation id
     * @param prepared    the host handle
     */
    private void monitorHost(String operationId, PendingHost prepared) {
        prepared.completion().whenComplete((ignored, failure) -> {
            Throwable cause = failure instanceof CompletionException wrapped ? wrapped.getCause() : failure;
            Ended outcome = cause == null ? Ended.connected(Ended.HOST)
                    : cause instanceof OnboardingFailure onboarding ? Ended.failed(Ended.HOST, onboarding)
                    : Ended.failed(Ended.HOST, OnboardingFailureCode.INTERNAL.name());
            finish(hosts, operationId, prepared, outcome, prepared.retainsSession());
        });
    }

    /**
     * Rejects new operations once the pending limit is reached.
     *
     * @throws ApiFailure 429 when {@link #MAX_PENDING_OPERATIONS} is reached
     */
    private void ensureCapacity() throws ApiFailure {
        synchronized (operationLock) {
            if (hosts.size() + joins.size() >= MAX_PENDING_OPERATIONS) {
                throw failure(429, "OPERATION_LIMIT", "too many pending onboarding operations");
            }
        }
    }

    /**
     * Closes a handle, deliberately discarding any failure.
     *
     * @param value handle to close
     */
    private static void closeQuietly(AutoCloseable value) {
        try {
            value.close();
        } catch (Exception ignored) {
            // Best-effort teardown: nothing useful can be done about a failed close.
        }
    }

    // endregion

    // region Types

    /**
     * Turns the connection invitation this computer made into the link it hands out; a project link signs it.
     */
    @FunctionalInterface
    interface InvitationLink {

        String of(String connectionLink) throws IOException, java.security.GeneralSecurityException;
    }

    /**
     * A step that must succeed once the connection is prepared and before it dials.
     */
    @FunctionalInterface
    interface BeforeConnect {

        void run() throws ApiFailure;
    }

    /**
     * How one operation ended: {@code CONNECTED}, or {@code FAILED} with a reason code and a one-line explanation the
     * person can act on. The reasons are the Link failure codes, {@link #EXPIRED} and {@link #CANCELLED}.
     *
     * @param kind    {@link #HOST} for an invitation this computer made, {@link #JOIN} for one it opened
     * @param reason  the failure code, or {@code null} when it connected
     * @param message the explanation, or {@code null} when it connected
     * @param endedAt when it ended
     */
    private record Ended(String kind, String reason, String message, Instant endedAt) {

        static final String HOST = "HOST";
        static final String JOIN = "JOIN";
        static final String EXPIRED = "EXPIRED";
        static final String CANCELLED = "CANCELLED";

        static Ended connected(String kind) {
            return new Ended(kind, null, null, Instant.now());
        }

        static Ended failed(String kind, OnboardingFailure failure) {
            if (failure.mismatch() != null) {
                return new Ended(kind, OnboardingFailureCode.INCOMPATIBLE_VERSION.name(), failure.mismatch().message(), Instant.now());
            }
            return failed(kind, failure.code().name());
        }

        static Ended failed(String kind, String reason) {
            return new Ended(kind, reason, explanation(HOST.equals(kind), reason), Instant.now());
        }

        boolean connected() {
            return reason == null;
        }

        private static String explanation(boolean host, String reason) {
            return switch (reason) {
                case EXPIRED -> host ? "the invitation expired before the other computer connected; make a new invitation"
                        : "the invitation expired before this computer could connect; ask for a new invitation";
                case CANCELLED -> "the operation was cancelled";
                case "HOST_TIMEOUT" -> "nobody connected before the invitation expired; make a new invitation";
                case "CONNECTION_FAILED" -> host ? "the other computer connected but the connection could not be completed; make a new invitation"
                        : "no connection was made before the invitation expired; on different networks the owner pastes this computer's answer link";
                case "NO_USABLE_CANDIDATE" -> "the invitation names no address this computer can reach";
                case "HOST_IDENTITY_MISMATCH" -> "the computer that answered is not the one that made the invitation";
                default -> "the connection could not be made";
            };
        }

        Map<String, Object> describe(String operationId) {
            Map<String, Object> view = ordered("operationId", operationId, "kind", kind, "state", connected() ? "CONNECTED" : "FAILED", "endedAt", endedAt.toString());
            if (!connected()) {
                view.put("reason", reason);
                view.put("message", message);
            }
            return view;
        }
    }

    /**
     * Display details extracted from an invitation link.
     *
     * @param peerIdentity node id of the inviting peer
     * @param expiresAt    invitation expiry
     */
    private record InvitationDetails(String peerIdentity, Instant expiresAt) {

    }

    // endregion
}