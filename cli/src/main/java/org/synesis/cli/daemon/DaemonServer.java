package org.synesis.cli.daemon;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.synesis.link.protocol.CompactAnswer;
import org.synesis.link.protocol.CompactBootstrapInvitation;
import org.synesis.link.protocol.ProjectInvitation;
import org.synesis.workspace.discovery.InstallationHome;
import org.synesis.workspace.discovery.KnownProjectRegistry;
import org.synesis.workspace.infrastructure.json.ProviderJson;

/**
 * Authenticated loopback server for the installation daemon: it starts and holds the project runtimes, opens the UI on
 * one of them, and routes a Synesis link to the runtime that can use it.
 *
 * <p>Every request carries the token of the endpoint document, compared in constant time, and nothing is done for a
 * request without it. A request line is bounded in size and time, the worker pool and its queue are bounded, and a
 * connection beyond them is closed unanswered. Requests are served one at a time under this object's monitor, because
 * they share the runtimes and the pending selections.</p>
 */
final class DaemonServer implements AutoCloseable {

    // region Constants

    /**
     * How many connections the listening socket queues before accepting them.
     */
    private static final int ACCEPT_BACKLOG = 32;

    /**
     * How many connections are served at once.
     */
    private static final int WORKER_COUNT = 8;

    /**
     * How many accepted connections wait for a worker before the next one is closed unanswered.
     */
    private static final int MAX_QUEUED_CONNECTIONS = 32;

    /**
     * The buffer for one request line: one byte more than a request may hold, so an oversized line is detected.
     */
    private static final int MAX_LINE_BYTES = DaemonProtocol.MAX_REQUEST_BYTES + 1;

    /**
     * How long a client has to send its whole request line.
     */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The random bytes in a token.
     */
    private static final int TOKEN_BYTES = 32;

    /**
     * The addresses that only ask for the UI, lower case and without trailing slashes.
     */
    private static final Set<String> UI_ADDRESSES = Set.of("synesis:", "synesis://ui", "synesis://open");

    /**
     * The scheme every link handed to the daemon has.
     */
    private static final String SCHEME = "synesis";

    /**
     * The start of an answer link, which goes to the one live runtime because it names no project.
     */
    private static final String ANSWER_PREFIX = "synesis://answer/";

    /**
     * The path prefix each link host's payload must have: a bootstrap invitation, an answer, a project link.
     */
    private static final Map<String, String> PAYLOAD_PREFIXES = Map.of("join", "/SLB3-", "answer", "/SLA3-", "project", "/SLP1-");

    // endregion

    // region Fields

    /**
     * The singleton lock, held for this server's life.
     */
    private final DaemonLock lock;

    /**
     * The listening loopback socket.
     */
    private final ServerSocket server;

    /**
     * The token every request must carry.
     */
    private final String token;

    /**
     * The endpoint document that publishes the port and token.
     */
    private final Path endpointFile;

    /**
     * The projects this installation knows.
     */
    private final KnownProjectRegistry projectRegistry;

    /**
     * Starts a project runtime.
     */
    private final RuntimeStarter runtimeStarter;

    /**
     * Pending choices of a project for a link several projects could take.
     */
    private final LocalProjectSelectionStore selections;

    /**
     * Makes sure the installation's own workspace exists, for the UI of an installation that knows no project.
     */
    private final HomeWorkspace home;

    /**
     * Connections being served, closed when the server closes.
     */
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();

    /**
     * The bounded pool that serves connections; a connection it cannot take is closed.
     */
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(WORKER_COUNT, WORKER_COUNT, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(MAX_QUEUED_CONNECTIONS),
            Thread.ofPlatform().name("synesis-daemon-ipc").daemon().factory(), new ThreadPoolExecutor.AbortPolicy());

    /**
     * The runtimes this daemon started, by project folder, in start order. Guarded by this object's monitor.
     */
    private final Map<Path, RuntimeHandle> runtimes = new LinkedHashMap<>();

    /**
     * Where the home workspace is, once it has been needed. Guarded by this object's monitor.
     */
    private Path homeRoot;

    /**
     * Whether the server has closed.
     */
    private volatile boolean closed;

    // endregion

    // region Constructors

    /**
     * Creates a server on resources {@link #start} acquired.
     */
    private DaemonServer(DaemonLock lock, ServerSocket server, String token, Path endpointFile, KnownProjectRegistry projectRegistry, RuntimeStarter runtimeStarter, LocalProjectSelectionStore selections,
            HomeWorkspace home) {
        this.lock = lock;
        this.server = server;
        this.token = token;
        this.endpointFile = endpointFile;
        this.projectRegistry = Objects.requireNonNull(projectRegistry, "project registry");
        this.runtimeStarter = Objects.requireNonNull(runtimeStarter, "runtime starter");
        this.selections = Objects.requireNonNull(selections, "selection store");
        this.home = Objects.requireNonNull(home, "home workspace");
    }

    // endregion

    // region Lifecycle

    /**
     * Starts this user's daemon.
     *
     * @return the started server
     * @throws IOException when another daemon runs or the endpoint cannot be published
     */
    static DaemonServer start() throws IOException {
        return start(DaemonEndpoint.directory(), new KnownProjectRegistry());
    }

    /**
     * Starts a daemon in a given folder with the real runtime starter.
     *
     * @param endpointDirectory the daemon folder
     * @param projectRegistry   the known projects
     * @return the started server
     * @throws IOException when another daemon runs or the endpoint cannot be published
     */
    static DaemonServer start(Path endpointDirectory, KnownProjectRegistry projectRegistry) throws IOException {
        return start(endpointDirectory, projectRegistry, ProcessRuntimeHandle::start, new LocalProjectSelectionStore());
    }

    /**
     * Starts a daemon whose home workspace is the installation's own.
     *
     * @param endpointDirectory the daemon folder
     * @param projectRegistry   the known projects
     * @param runtimeStarter    starts a project runtime
     * @param selections        the pending selections
     * @return the started server
     * @throws IOException when another daemon runs or the endpoint cannot be published
     */
    static DaemonServer start(Path endpointDirectory, KnownProjectRegistry projectRegistry, RuntimeStarter runtimeStarter, LocalProjectSelectionStore selections) throws IOException {
        return start(endpointDirectory, projectRegistry, runtimeStarter, selections, InstallationHome::ensure);
    }

    /**
     * Takes the singleton lock, listens on loopback and publishes the endpoint. Whatever was acquired is released when a
     * later step fails.
     *
     * @param endpointDirectory the daemon folder
     * @param projectRegistry   the known projects
     * @param runtimeStarter    starts a project runtime
     * @param selections        the pending selections
     * @param home              makes sure the home workspace exists
     * @return the started server
     * @throws IOException when another daemon runs or the endpoint cannot be published
     */
    static DaemonServer start(Path endpointDirectory, KnownProjectRegistry projectRegistry, RuntimeStarter runtimeStarter, LocalProjectSelectionStore selections, HomeWorkspace home) throws IOException {
        var normalizedDirectory = Objects.requireNonNull(endpointDirectory, "endpoint directory").toAbsolutePath().normalize();
        var endpointFile = DaemonEndpoint.endpointFile(normalizedDirectory);
        var lock = DaemonLock.acquire(DaemonEndpoint.lockFile(normalizedDirectory));
        ServerSocket server = null;
        String token = null;
        try {
            server = new ServerSocket(0, ACCEPT_BACKLOG, InetAddress.getLoopbackAddress());
            token = randomToken();
            DaemonEndpoint.write(endpointFile, server.getLocalPort(), token, ProcessHandle.current().pid());
            return new DaemonServer(lock, server, token, endpointFile, projectRegistry, runtimeStarter, selections, home);
        } catch (IOException | RuntimeException failure) {
            if (token != null) {
                DaemonEndpoint.clearIfOwned(endpointFile, token);
            }

            if (server != null) {
                closeInto(failure, server);
            }

            closeInto(failure, lock);
            throw failure;
        }
    }

    /**
     * Serves authenticated requests until shutdown.
     *
     * @throws IOException when the listening socket fails
     */
    void serve() throws IOException {
        try {
            while (!closed) {
                submit(server.accept());
            }
        } catch (SocketException closedSocket) {
            if (!closed) {
                throw closedSocket;
            }
        }
    }

    /**
     * Stops listening, closes every connection and runtime, and withdraws the endpoint. Closing twice does nothing.
     *
     * @throws IOException when the socket, a runtime or the lock fails to close; the first failure, with the rest
     *                     suppressed
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }

        closed = true;
        IOException closeFailure = null;
        try {
            server.close();
        } catch (IOException failure) {
            closeFailure = failure;
        }

        openSockets.forEach(DaemonServer::closeQuietly);
        openSockets.clear();
        for (var runtime : new ArrayList<>(runtimes.values())) {
            try {
                runtime.close();
            } catch (RuntimeException failure) {
                closeFailure = chain(closeFailure, new IOException("daemon runtime cleanup failed", failure));
            }
        }

        runtimes.clear();
        workers.shutdownNow();
        workers.getQueue().clear();
        DaemonEndpoint.clearIfOwned(endpointFile, token);
        try {
            lock.close();
        } catch (IOException failure) {
            closeFailure = chain(closeFailure, failure);
        }

        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    // endregion

    // region Connections

    /**
     * Hands an accepted connection to a worker, or closes it when the server is closed or the pool is full.
     */
    private synchronized void submit(Socket socket) {
        if (closed) {
            closeQuietly(socket);
            return;
        }

        openSockets.add(socket);
        try {
            workers.execute(() -> handle(socket));
        } catch (RejectedExecutionException overloaded) {
            openSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    /**
     * Reads one request, checks its token, and writes one answer.
     */
    private void handle(Socket socket) {
        try (socket;
                InputStream input = socket.getInputStream();
                var writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            try {
                var line = readBoundedLine(socket, input, REQUEST_TIMEOUT);
                if (line == null) {
                    return;
                }

                var request = DaemonProtocol.parse(line);
                if (!MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), request.token().getBytes(StandardCharsets.UTF_8))) {
                    write(writer, error("AUTH_REQUIRED"));
                    return;
                }

                write(writer, dispatch(request));
                if (request.operation() == DaemonProtocol.Operation.SHUTDOWN) {
                    // The caller has its answer; closing ends serve() and with it the process
                    close();
                }
            } catch (Exception failure) {
                write(writer, error(failure instanceof IOException ? "REQUEST_REJECTED" : "REQUEST_FAILED"));
            }
        } catch (IOException ignored) {
            // The peer may have disconnected before a bounded response was written
        } finally {
            openSockets.remove(socket);
        }
    }

    /**
     * Reads one request line within a deadline and a size bound, so a slow or endless client cannot hold a worker.
     *
     * @param socket  the connection, whose read timeout is set to what is left of the deadline before each read
     * @param input   the connection's input
     * @param timeout how long the whole line may take, positive
     * @return the line without its terminator, or {@code null} when the client sent nothing
     * @throws IOException when the deadline passes or the line is oversized
     */
    static String readBoundedLine(Socket socket, InputStream input, Duration timeout) throws IOException {
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("request timeout must be positive, got " + timeout);
        }

        var deadline = System.nanoTime() + timeout.toNanos();
        var buffer = new byte[MAX_LINE_BYTES];
        var count = 0;
        while (true) {
            var remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new SocketTimeoutException("daemon request deadline exceeded");
            }

            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining))));
            var value = input.read();
            if (value < 0) {
                return count == 0 ? null : new String(buffer, 0, count, StandardCharsets.UTF_8);
            }

            if (value == '\n') {
                var length = count > 0 && buffer[count - 1] == '\r' ? count - 1 : count;
                return new String(buffer, 0, length, StandardCharsets.UTF_8);
            }

            if (count == buffer.length) {
                throw new IOException("daemon request is oversized");
            }

            buffer[count++] = (byte) value;
        }
    }

    // endregion

    // region Operations

    /**
     * Runs one authenticated request.
     */
    private synchronized Map<String, Object> dispatch(DaemonProtocol.Request request) throws IOException {
        if (closed) {
            throw new IOException("daemon_closed");
        }

        return switch (request.operation()) {
            case STATUS -> status();
            case SHUTDOWN -> response("STOPPING", Map.of());
            case OPEN_UI, OPEN_PROJECT -> openProject(request);
            case PROJECT_RUNTIME -> projectRuntime(projectPath(request));
            case STOP_PROJECT_RUNTIME -> stopProjectRuntime(projectPath(request));
            case OPEN_URI -> openUri(request.uri(), request.openBrowser());
            case GET_SELECTION -> describeSelection(UUID.fromString(request.selectionId()));
            case SELECT_PROJECT -> selectProject(UUID.fromString(request.selectionId()), UUID.fromString(request.projectId()));
        };
    }

    /**
     * Reports the running runtimes, after dropping those that stopped answering.
     */
    private Map<String, Object> status() {
        closeUnreachableRuntimes();
        selections.expireStale();
        // The folders are local paths on a loopback socket that needs the daemon's token; `synesis doctor` reads them
        return response("RUNNING", Map.of("runtimeCount", runtimes.size(), "projects", runtimes.keySet().stream().map(Path::toString).toList()));
    }

    /**
     * Opens the UI on the named project, or on a known one when none is named.
     */
    private Map<String, Object> openProject(DaemonProtocol.Request request) throws IOException {
        var runtime = request.project() == null ? knownProjectRuntime() : reachableOrStarted(projectPath(request));
        if (runtime == null) {
            return error("NO_KNOWN_PROJECT");
        }

        return openUi(runtime, "", request.openBrowser());
    }

    /**
     * Starts the project's runtime if needed and returns what a local client needs to drive it.
     */
    private Map<String, Object> projectRuntime(Path project) throws IOException {
        var runtime = reachableOrStarted(project);
        return response("READY", Map.of("endpoint", runtime.endpoint().toString(), "commandToken", runtime.commandToken()));
    }

    /**
     * Stops the project's runtime if this daemon holds one.
     */
    private Map<String, Object> stopProjectRuntime(Path project) {
        var runtime = runtimes.remove(project);
        if (runtime == null) {
            return response("NOT_RUNNING", Map.of());
        }

        runtime.close();
        return response("STOPPED", Map.of());
    }

    /**
     * Reports whether a URI only asks for the UI: the bare scheme, or the {@code ui} or {@code open} address. It
     * carries nothing to verify, so it is matched as text and never reaches a project runtime as a deep link.
     *
     * @param uriValue the URI as received
     * @return whether it only asks for the UI
     */
    static boolean isUiUri(String uriValue) {
        var address = uriValue.strip().toLowerCase(Locale.ROOT);
        while (address.endsWith("/")) {
            address = address.substring(0, address.length() - 1);
        }

        return UI_ADDRESSES.contains(address);
    }

    /**
     * Routes a Synesis link: the UI address to a known project's UI, a project link to the UI that asks for a folder,
     * an answer to the one live runtime, and a bootstrap invitation to the one eligible project or to a selection.
     */
    private Map<String, Object> openUri(String uriValue, boolean openBrowser) throws IOException {
        if (isUiUri(uriValue)) {
            var runtime = knownProjectRuntime();
            return runtime == null ? unresolved("NO_KNOWN_PROJECT") : openUi(runtime, "", openBrowser);
        }

        validateUriShape(uriValue);
        if (ProjectInvitation.isShareLink(uriValue)) {
            // A project link names no folder and may need the person to choose one, so the UI carries it from here
            ProjectInvitation.fromShareLink(uriValue);
            var runtime = knownProjectRuntime();
            return runtime == null ? unresolved("NO_KNOWN_PROJECT") : openUi(runtime, "&projectLink=" + URLEncoder.encode(uriValue, StandardCharsets.UTF_8), openBrowser);
        }

        if (uriValue.regionMatches(true, 0, ANSWER_PREFIX, 0, ANSWER_PREFIX.length())) {
            CompactAnswer.fromShareLink(uriValue);
            return openOnLiveRuntime(uriValue, openBrowser);
        }

        CompactBootstrapInvitation.fromShareLink(uriValue);
        List<KnownProjectRegistry.ProjectView> eligible;
        try {
            eligible = eligibleProjects();
        } catch (IOException unavailable) {
            return unresolved("PROJECT_REGISTRY_UNAVAILABLE");
        }

        if (eligible.isEmpty()) {
            return unresolved("NO_ELIGIBLE_LOCAL_PROJECT");
        }

        if (eligible.size() > 1) {
            return createSelection(uriValue, eligible, openBrowser);
        }

        try {
            return dispatch(runtimeFor(eligible.getFirst()), uriValue, openBrowser);
        } catch (IOException unavailable) {
            return unresolved("PROJECT_RUNTIME_UNAVAILABLE");
        }
    }

    /**
     * Hands an answer to the one running project runtime. The answer names no project; only a runtime that is waiting
     * for a peer can use it, and that runtime is running.
     */
    private Map<String, Object> openOnLiveRuntime(String uriValue, boolean openBrowser) throws IOException {
        closeUnreachableRuntimes();
        if (runtimes.isEmpty()) {
            return unresolved("NO_LIVE_PROJECT_RUNTIME");
        }

        if (runtimes.size() != 1) {
            return response("URI_AMBIGUOUS", Map.of("reason", "MULTIPLE_LIVE_PROJECT_RUNTIMES", "runtimeCount", runtimes.size()));
        }

        return dispatch(runtimes.values().iterator().next(), uriValue, openBrowser);
    }

    /**
     * Holds a choice among several eligible projects, and opens the picker when asked to.
     */
    private Map<String, Object> createSelection(String uriValue, List<KnownProjectRegistry.ProjectView> projects, boolean openBrowser) {
        var projectIds = projects.stream().map(KnownProjectRegistry.ProjectView::projectId).toList();
        try {
            var creation = selections.create(uriValue, projectIds);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("selectionId", creation.selectionId().toString());
            fields.put("projectIds", projectIds.stream().map(UUID::toString).toList());
            fields.put("projects", projects.stream().map(DaemonServer::safeProject).toList());
            fields.put("expiresAt", creation.expiresAt().toString());
            if (openBrowser) {
                fields.put("browserOpened", openSelectionBrowser(creation.selectionId(), projects));
            }

            return response("PROJECT_SELECTION_REQUIRED", fields);
        } catch (LocalProjectSelectionStore.CapacityExceededException full) {
            return unresolved("SELECTION_CAPACITY");
        }
    }

    /**
     * Claims a pending selection and dispatches its link to the chosen project.
     *
     * @param selectionId the selection
     * @param projectId   the chosen project
     * @return the runtime's answer, or why the claim was refused
     * @throws IOException when the runtime cannot be asked
     */
    synchronized Map<String, Object> selectProject(UUID selectionId, UUID projectId) throws IOException {
        List<KnownProjectRegistry.ProjectView> eligible;
        try {
            eligible = eligibleProjects();
        } catch (IOException unavailable) {
            return unresolved("PROJECT_REGISTRY_UNAVAILABLE");
        }

        var claim = selections.claim(selectionId, projectId, eligible.stream().map(KnownProjectRegistry.ProjectView::projectId).toList());
        if (!claim.accepted()) {
            return error(claim.error());
        }

        var selected = eligible.stream().filter(project -> project.projectId().equals(claim.selectedProjectId())).findFirst();
        if (selected.isEmpty()) {
            return unresolved("PROJECT_UNAVAILABLE");
        }

        try {
            return dispatch(runtimeFor(selected.get()), claim.invitation(), false);
        } catch (IOException unavailable) {
            return unresolved("PROJECT_RUNTIME_UNAVAILABLE");
        }
    }

    /**
     * Describes a pending selection by the projects' safe names, without its link.
     *
     * @param selectionId the selection
     * @return the projects to choose from, or why the selection is not pending
     * @throws IOException when the selection cannot be described
     */
    synchronized Map<String, Object> describeSelection(UUID selectionId) throws IOException {
        var description = selections.describe(selectionId);
        if (!description.available()) {
            return error(description.error());
        }

        List<KnownProjectRegistry.ProjectView> projects;
        try {
            projects = knownProjects();
        } catch (IOException unavailable) {
            return unresolved("PROJECT_REGISTRY_UNAVAILABLE");
        }

        var byId = projects.stream().collect(Collectors.toMap(KnownProjectRegistry.ProjectView::projectId, Function.identity(), (first, ignored) -> first));
        var safeProjects = description.eligibleProjectIds().stream().map(byId::get).filter(Objects::nonNull).map(DaemonServer::safeProject).toList();
        if (safeProjects.size() != description.eligibleProjectIds().size()) {
            return error("PROJECT_UNAVAILABLE");
        }

        return response("PROJECT_SELECTION_REQUIRED",
                Map.of("selectionId", selectionId.toString(),
                        "expiresAt", description.expiresAt().toString(),
                        "projects", safeProjects,
                        "projectIds", description.eligibleProjectIds().stream().map(UUID::toString).toList()));
    }

    // endregion

    // region Runtimes

    /**
     * Closes and forgets every runtime that stopped answering.
     */
    private void closeUnreachableRuntimes() {
        runtimes.values().removeIf(runtime -> {
            if (runtime.reachable()) {
                return false;
            }

            runtime.close();
            return true;
        });
    }

    /**
     * Returns the project's runtime, starting a new one when none answers.
     */
    private RuntimeHandle reachableOrStarted(Path path) throws IOException {
        var runtime = runtimes.get(path);
        if (runtime != null && runtime.reachable()) {
            return runtime;
        }

        if (runtime != null) {
            runtime.close();
        }

        runtime = runtimeStarter.start(path);
        runtimes.put(path, runtime);
        return runtime;
    }

    /**
     * Picks the runtime that serves the UI when the caller names no project. The UI lists every known project whichever
     * runtime serves it, so a project runtime that is already up is preferred, then the first known project that
     * starts. An installation that knows no project is served from its own home workspace, so the page on which a
     * project is added always opens.
     *
     * @return a reachable runtime, or {@code null} when not even the home workspace can serve
     */
    private RuntimeHandle knownProjectRuntime() {
        closeUnreachableRuntimes();
        for (var running : runtimes.entrySet()) {
            if (!running.getKey().equals(homeRoot)) {
                return running.getValue();
            }
        }

        try {
            for (var project : eligibleProjects()) {
                try {
                    return runtimeFor(project);
                } catch (IOException unavailable) {
                    // The next known project may still start
                }
            }
        } catch (IOException registryUnavailable) {
            // Without a registry no project is known
        }

        try {
            homeRoot = home.ensure().toAbsolutePath().normalize();
            return reachableOrStarted(homeRoot);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * Returns a reachable runtime of a known project, or fails when it does not answer once started.
     */
    private RuntimeHandle runtimeFor(KnownProjectRegistry.ProjectView project) throws IOException {
        var path = project.path();
        var runtime = reachableOrStarted(path);
        if (!runtime.reachable()) {
            runtime.close();
            runtimes.remove(path);
            throw new IOException("PROJECT_RUNTIME_UNAVAILABLE");
        }

        return runtime;
    }

    // endregion

    // region Projects

    /**
     * Returns one replica of each live or inactive known project, the one a link is dispatched to.
     */
    private List<KnownProjectRegistry.ProjectView> eligibleProjects() throws IOException {
        Map<UUID, KnownProjectRegistry.ProjectView> choices = new LinkedHashMap<>();
        for (var candidate : knownProjects()) {
            if (candidate.status() == KnownProjectRegistry.Status.LIVE || candidate.status() == KnownProjectRegistry.Status.INACTIVE) {
                choices.merge(candidate.projectId(), candidate, this::preferReplica);
            }
        }

        return List.copyOf(choices.values());
    }

    /**
     * Of two folders of one project, prefers the one whose runtime answers, then the one whose path sorts first.
     */
    private KnownProjectRegistry.ProjectView preferReplica(KnownProjectRegistry.ProjectView first, KnownProjectRegistry.ProjectView second) {
        var firstLive = runtimeReachable(first.path());
        var secondLive = runtimeReachable(second.path());
        if (firstLive != secondLive) {
            return secondLive ? second : first;
        }

        return first.path().toString().compareTo(second.path().toString()) <= 0 ? first : second;
    }

    /**
     * Reports whether this daemon holds an answering runtime for a folder.
     */
    private boolean runtimeReachable(Path path) {
        var runtime = runtimes.get(path);
        return runtime != null && runtime.reachable();
    }

    /**
     * Reads the known projects, with a registry failure as an {@link IOException}.
     */
    private List<KnownProjectRegistry.ProjectView> knownProjects() throws IOException {
        try {
            return projectRegistry.projects();
        } catch (KnownProjectRegistry.RegistryException failure) {
            throw new IOException("PROJECT_REGISTRY_UNAVAILABLE", failure);
        }
    }

    /**
     * Names a project by its folder's name only, so a selection shows no path.
     */
    private static Map<String, Object> safeProject(KnownProjectRegistry.ProjectView project) {
        var fileName = project.path().getFileName();
        return Map.of("projectId", project.projectId().toString(), "displayName", fileName == null ? project.projectId().toString() : fileName.toString());
    }

    /**
     * Returns the request's project folder, absolute and normalized.
     */
    private static Path projectPath(DaemonProtocol.Request request) {
        return Path.of(request.project()).toAbsolutePath().normalize();
    }

    // endregion

    // region Browser

    /**
     * Opens a runtime's UI, with {@code fragmentSuffix} after its bootstrap token, when asked to, and reports whether
     * that happened. The UI address is asked for only then, because each one spends a bootstrap token.
     */
    private static Map<String, Object> openUi(RuntimeHandle runtime, String fragmentSuffix, boolean openBrowser) throws IOException {
        var browserOpened = openBrowser && BrowserLauncher.open(URI.create(runtime.uiUri() + fragmentSuffix));
        return response(!openBrowser || browserOpened ? "READY" : "BROWSER_OPEN_FAILED", Map.of("endpoint", runtime.endpoint().toString(), "browserOpened", browserOpened));
    }

    /**
     * Opens the project picker of a selection on the first project's runtime.
     */
    private boolean openSelectionBrowser(UUID selectionId, List<KnownProjectRegistry.ProjectView> projects) {
        try {
            return BrowserLauncher.open(URI.create(runtimeFor(projects.getFirst()).uiUri() + "&selectionId=" + selectionId));
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * Hands a link to a runtime and, when it took the link, opens its UI if asked to.
     */
    private static Map<String, Object> dispatch(RuntimeHandle runtime, String uriValue, boolean openBrowser) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>(runtime.dispatchUri(uriValue));
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            return result;
        }

        result.put("browserOpened", openBrowser && BrowserLauncher.open(runtime.uiUri()));
        result.put("runtimeEndpoint", runtime.endpoint().toString());
        return result;
    }

    // endregion

    // region Helpers

    /**
     * Refuses a link that is not a Synesis link with a known host and payload, or that carries user info, a query or a
     * fragment.
     */
    private static void validateUriShape(String uriValue) throws IOException {
        URI uri;
        try {
            uri = URI.create(Objects.requireNonNull(uriValue, "uri"));
        } catch (IllegalArgumentException failure) {
            throw new IOException("URI_INVALID", failure);
        }

        var host = uri.getHost();
        var path = uri.getPath();
        var payloadPrefix = host == null ? null : PAYLOAD_PREFIXES.get(host.toLowerCase(Locale.ROOT));
        var payload = payloadPrefix != null && path != null && path.startsWith(payloadPrefix);
        if (!SCHEME.equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || !payload) {
            throw new IOException("URI_UNSUPPORTED");
        }
    }

    /**
     * Returns a new random token.
     */
    private static String randomToken() {
        var value = new byte[TOKEN_BYTES];
        new SecureRandom().nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    /**
     * A successful answer in {@code state}, naming this build.
     */
    private static Map<String, Object> response(String state, Map<String, Object> fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("build", BuildInfo.identity());
        result.put("state", state);
        result.putAll(fields);
        return result;
    }

    /**
     * A successful answer that could not route a link, with the reason.
     */
    private static Map<String, Object> unresolved(String reason) {
        return response("URI_UNRESOLVED", Map.of("reason", reason));
    }

    /**
     * A refusal with its code, naming this build.
     */
    private static Map<String, Object> error(String code) {
        return Map.of("ok", false, "build", BuildInfo.identity(), "error", code);
    }

    /**
     * Writes one answer line.
     */
    private static void write(BufferedWriter writer, Map<String, Object> value) throws IOException {
        writer.write(ProviderJson.write(value));
        writer.newLine();
        writer.flush();
    }

    /**
     * Closes a socket that is already unusable.
     */
    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The rejected or shutting-down peer is already unusable
        }
    }

    /**
     * Closes a resource during a failed start, adding its own failure to the start's.
     */
    private static void closeInto(Exception failure, AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /**
     * Keeps the first close failure and suppresses the next in it.
     */
    private static IOException chain(IOException first, IOException next) {
        if (first == null) {
            return next;
        }

        first.addSuppressed(next);
        return first;
    }

    // endregion

    // region Types

    /**
     * Makes sure the installation's own workspace exists.
     */
    @FunctionalInterface
    interface HomeWorkspace {

        /**
         * Makes sure the installation's own workspace exists.
         *
         * @return its root directory
         * @throws IOException when it cannot be created or initialized
         */
        Path ensure() throws IOException;
    }

    /**
     * Starts one project runtime.
     */
    @FunctionalInterface
    interface RuntimeStarter {

        /**
         * Starts or attaches to one project runtime.
         *
         * @param project validated local project path
         * @return process-local runtime handle
         * @throws IOException when the runtime cannot be started
         */
        RuntimeHandle start(Path project) throws IOException;
    }

    /**
     * The daemon's handle on one project runtime.
     */
    interface RuntimeHandle extends AutoCloseable {

        /**
         * Reports whether the runtime is alive and healthy.
         *
         * @return whether the runtime is reachable
         */
        boolean reachable();

        /**
         * Returns a URI that opens the runtime UI once.
         *
         * @return local UI URI carrying a fresh one-time bootstrap token
         * @throws IOException when the runtime cannot issue one
         */
        URI uiUri() throws IOException;

        /**
         * Dispatches an untouched deep-link URI to the runtime.
         *
         * @param uri exact incoming URI
         * @return runtime response
         * @throws IOException when dispatch fails
         */
        Map<String, Object> dispatchUri(String uri) throws IOException;

        /**
         * Returns the runtime control endpoint.
         *
         * @return local endpoint
         */
        URI endpoint();

        /**
         * Returns the secret that authenticates runtime-owned commands, for a local client that drives the control
         * plane directly.
         *
         * @return the runtime command token
         * @throws IOException when this handle does not hold one
         */
        default String commandToken() throws IOException {
            throw new IOException("RUNTIME_COMMAND_UNAVAILABLE");
        }

        /**
         * Stops the process-local runtime handle.
         */
        @Override
        void close();
    }

    // endregion
}
