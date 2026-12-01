package org.synesis.workspace.lifecycle.codex;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Windows Job Object implementation of the managed process-tree boundary.
 *
 * <p>The native launch path creates the root suspended, assigns it to a new
 * kill-on-close Job, and resumes its primary thread only after assignment. The Java {@link Process}
 * returned to the lifecycle retains the native process and pipe handles; no later PID adoption or
 * descendant polling is used as the ownership boundary.</p>
 *
 * <p>This class intentionally exposes only the existing narrow supervisor
 * contract. It is Windows-only and requires Java native access to be enabled for the hosting
 * JVM.</p>
 *
 * @since 1.0
 */
@SuppressWarnings("restricted")
final class WindowsJobObjectProcessTreeSupervisor implements ManagedProcessTreeSupervisor, AutoCloseable {

    // region Constants

    /**
     * CREATE_SUSPENDED.
     */
    static final int CREATE_SUSPENDED = 0x00000004;

    /**
     * CREATE_UNICODE_ENVIRONMENT.
     */
    static final int CREATE_UNICODE_ENVIRONMENT = 0x00000400;

    /**
     * STARTF_USESTDHANDLES.
     */
    static final int STARTF_USESTDHANDLES = 0x00000100;

    /**
     * HANDLE_FLAG_INHERIT.
     */
    static final int HANDLE_FLAG_INHERIT = 0x00000001;

    /**
     * JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE.
     */
    static final int JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000;

    /**
     * JobObjectExtendedLimitInformation.
     */
    static final int JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9;

    /**
     * JobObjectBasicAccountingInformation.
     */
    static final int JOB_OBJECT_BASIC_ACCOUNTING_INFORMATION = 1;

    /**
     * WAIT_OBJECT_0.
     */
    static final int WAIT_OBJECT_0 = 0;

    /**
     * WAIT_TIMEOUT.
     */
    static final int WAIT_TIMEOUT = 0x00000102;

    /**
     * INFINITE.
     */
    static final int INFINITE = 0xFFFFFFFF;

    /**
     * x64 STARTUPINFO size.
     */
    static final long STARTUPINFO_SIZE = 104;

    /**
     * x64 PROCESS_INFORMATION size.
     */
    static final long PROCESS_INFORMATION_SIZE = 24;

    /**
     * x64 JOBOBJECT_EXTENDED_LIMIT_INFORMATION size.
     */
    static final long JOB_LIMITS_SIZE = 144;

    /**
     * x64 JOBOBJECT_BASIC_ACCOUNTING_INFORMATION size.
     */
    static final long JOB_ACCOUNTING_SIZE = 48;

    /**
     * {@code ERROR_BROKEN_PIPE}: the other end of the pipe was closed.
     */
    static final int ERROR_BROKEN_PIPE = 109;

    /**
     * Name of the call state that holds a native call's own last error.
     */
    private static final String LAST_ERROR_STATE = "GetLastError";

    /**
     * The captured-call-state layout and its last-error reader, in a holder so they load only when a Windows call needs
     * them: other platforms' layouts have no {@code GetLastError} element, and resolving it eagerly would stop this
     * class from loading there at all.
     */
    private static final class CallState {

        /**
         * Layout of the call state a capturing downcall writes.
         */
        static final StructLayout LAYOUT = Linker.Option.captureStateLayout();

        /**
         * Reads the last error from a captured call state.
         */
        static final VarHandle LAST_ERROR = LAYOUT.varHandle(MemoryLayout.PathElement.groupElement(LAST_ERROR_STATE));

        /**
         * Not instantiable.
         */
        private CallState() {
        }
    }

    /**
     * The monitor every inheriting launch in this JVM holds, in a holder so it resolves only on the first launch.
     *
     * <p>A Windows child started with inheritance on receives every inheritable handle in the parent, so a pipe end
     * made inheritable here could leak into a process another thread starts at the same moment, and that process would
     * then keep the pipe open after this child exits. The JDK's Windows launcher holds the monitor of
     * {@code java.lang.ProcessImpl} while its own pipe ends are inheritable (its {@code create} is
     * {@code static synchronized}, for Microsoft KB315939), so this class holds the same monitor while its child ends
     * are inheritable, and neither launch can see the other's handles.
     */
    private static final class LaunchMonitor {

        /**
         * The JDK launcher's class, or this holder when the JDK has none of that name, which still serializes the
         * launches of this class.
         */
        static final Object MONITOR = jdkLauncher();

        /**
         * Not instantiable.
         */
        private LaunchMonitor() {
        }

        /**
         * Finds the JDK's process launcher class.
         *
         * @return the class whose monitor the JDK holds while it launches
         */
        private static Object jdkLauncher() {
            try {
                return Class.forName("java.lang.ProcessImpl");
            } catch (ClassNotFoundException missing) {
                return LaunchMonitor.class;
            }
        }
    }

    // region Fields

    /**
     * Bound kernel32 functions.
     */
    private final NativeApi api;

    /**
     * Job of each process this supervisor launched and still owns.
     */
    private final Map<WindowsManagedProcess, Job> jobs = new ConcurrentHashMap<>();

    // region Constructors

    /**
     * Creates the Windows supervisor.
     *
     * @throws IOException when the current platform is not Windows or the native kernel API cannot be
     *                     loaded
     */
    WindowsJobObjectProcessTreeSupervisor() throws IOException {
        if (!isWindows()) {
            throw new IOException("managed_windows_job_objects_unsupported");
        }
        this.api = new NativeApi();
    }

    // region Methods

    /**
     * Checks whether this JVM is running on Windows.
     *
     * @return true when the current operating system is Windows
     */
    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Builds a Unicode environment block, sorted case-insensitively as Windows requires and ended by two NULs.
     *
     * @param values environment
     * @return block text
     */
    private static String environmentBlock(Map<String, String> values) {
        return values.entrySet().stream().sorted(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER)).map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("\0", "", "\0\0"));
    }

    /**
     * Allocates a NUL-terminated UTF-16 string.
     *
     * @param arena allocation arena
     * @param value text
     * @return native string
     */
    private static MemorySegment utf16(Arena arena, String value) {
        return arena.allocateFrom(JAVA_CHAR, (value + "\0").toCharArray());
    }

    /**
     * Joins arguments into one command line that the C runtime splits back into the same arguments.
     *
     * @param command arguments
     * @return command line
     */
    private static String windowsCommandLine(List<String> command) {
        return command.stream().map(WindowsJobObjectProcessTreeSupervisor::quoteWindowsArgument).collect(Collectors.joining(" "));
    }

    /**
     * Quotes one argument by the C runtime rules, doubling backslashes only before a quote or the closing quote.
     *
     * @param value argument
     * @return quoted argument
     */
    private static String quoteWindowsArgument(String value) {
        if (value.indexOf(' ') < 0 && value.indexOf('\t') < 0 && value.indexOf('"') < 0 && !value.isEmpty()) {
            return value;
        }
        StringBuilder quoted = new StringBuilder("\"");
        int slashes = 0;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '\\') {
                slashes++;
            } else if (character == '"') {
                quoted.repeat("\\", slashes * 2 + 1).append('"');
                slashes = 0;
            } else {
                quoted.repeat("\\", slashes).append(character);
                slashes = 0;
            }
        }
        quoted.repeat("\\", slashes * 2).append('"');
        return quoted.toString();
    }

    /**
     * Launches one new root in one new Job before resuming it.
     *
     * @param command          executable argv
     * @param workingDirectory process working directory
     * @param environment      complete child environment
     * @return contained process
     * @throws IOException when native launch or Job assignment fails
     */
    @Override
    public Process launch(List<String> command, Path workingDirectory, Map<String, String> environment) throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Objects.requireNonNull(environment, "environment");
        if (command.isEmpty() || command.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("command is empty or contains null");
        }
        Job job = null;
        Handles handles = null;
        try (Arena arena = Arena.ofConfined()) {
            job = createJob(arena);
            handles = createPipes(arena);
            MemorySegment startup = arena.allocate(STARTUPINFO_SIZE, 8);
            startup.set(JAVA_INT, 0, (int) STARTUPINFO_SIZE);
            startup.set(JAVA_INT, 60, STARTF_USESTDHANDLES);
            startup.set(ADDRESS, 80, handles.childStdInput());
            startup.set(ADDRESS, 88, handles.childStdOutput());
            startup.set(ADDRESS, 96, handles.childStdError());
            MemorySegment processInfo = arena.allocate(PROCESS_INFORMATION_SIZE, 8);
            MemorySegment commandLine = utf16(arena, windowsCommandLine(command));
            MemorySegment environmentBlock = utf16(arena, environmentBlock(environment));
            MemorySegment directory = utf16(arena, workingDirectory.toAbsolutePath().normalize().toString());
            createProcess(handles, commandLine, environmentBlock, directory, startup, processInfo);
            MemorySegment processHandle = processInfo.get(ADDRESS, 0);
            MemorySegment threadHandle = processInfo.get(ADDRESS, 8);
            long processId = Integer.toUnsignedLong(processInfo.get(JAVA_INT, 16));
            try {
                if (api.assignProcessToJob(job.handle(), processHandle) == 0) {
                    throw api.failure("AssignProcessToJobObject");
                }
                int resumed = api.resumeThread(threadHandle);
                if (resumed == -1) {
                    throw api.failure("ResumeThread");
                }
                job.markRunning();
            } catch (IOException failure) {
                api.terminateJob(job.handle());
                // The finally block closes the thread handle; closing it here too closed whatever handle reused the value
                api.closeHandle(processHandle);
                throw failure;
            } finally {
                api.closeHandle(threadHandle);
            }
            handles.closeChildEnds(api);
            WindowsManagedProcess process = new WindowsManagedProcess(api, processHandle, processId, handles.parentStdInput(), handles.parentStdOutput(), handles.parentStdError());
            jobs.put(process, job.withProcess(process));
            return process;
        } catch (Throwable failure) {
            if (handles != null) {
                handles.closeAll(api);
            }
            if (job != null) {
                job.close(api);
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            throw new IOException("managed_windows_job_launch_failed", failure);
        }
    }

    /**
     * Verifies both native process identity and Job membership.
     *
     * @param process process returned by {@link #launch(List, Path, Map)}
     * @return true only for the exact retained process and Job
     */
    @Override
    public boolean owns(Process process) {
        if (!(process instanceof WindowsManagedProcess managed)) {
            return false;
        }
        Job job = jobs.get(managed);
        if (job == null || job.process() != managed || managed.closed()) {
            return false;
        }
        try {
            return api.processId(managed.processHandle()) == managed.pid() && api.isProcessInJob(managed.processHandle(), job.handle());
        } catch (IOException failure) {
            return false;
        }
    }

    /**
     * Returns the native lifecycle state for a process retained by this supervisor.
     *
     * @param process process returned from {@link #launch(List, Path, Map)}
     * @return current state, or {@link State#AMBIGUOUS} when not owned
     */
    public State state(Process process) {
        if (!(process instanceof WindowsManagedProcess managed)) {
            return State.AMBIGUOUS;
        }
        Job job = jobs.get(managed);
        return job == null ? managed.closed() ? State.DEAD : State.AMBIGUOUS : job.state();
    }

    /**
     * Terminates the complete Job and proves root termination plus zero active Job processes before
     * releasing all native handles.
     *
     * @param process contained root process
     * @return true only when the Job is definitively empty
     * @throws IOException when the Job cannot be proven empty
     */
    @Override
    public boolean teardownAndProveEmpty(Process process) throws IOException {
        if (!(process instanceof WindowsManagedProcess managed)) {
            throw new IOException("managed_process_not_owned");
        }
        Job job = jobs.get(managed);
        if (job == null || !owns(managed)) {
            throw new IOException("managed_process_tree_ownership_unproven");
        }
        if (job.state() == State.AMBIGUOUS) {
            throw new IOException("managed_process_tree_death_ambiguous");
        }
        job.markTearingDown();
        if (!job.teardownIssued()) {
            job.markTeardownIssued();
            if (api.terminateJob(job.handle()) == 0 && api.lastError() != 0) {
                throw api.failure("TerminateJobObject");
            }
        }
        int rootWait = api.waitForSingleObject(managed.processHandle(), 10_000);
        if (rootWait == WAIT_TIMEOUT) {
            job.markAmbiguous();
            throw new IOException("managed_process_tree_ambiguous_root_liveness");
        }
        if (rootWait != WAIT_OBJECT_0) {
            job.markAmbiguous();
            throw api.failure("WaitForSingleObject(process)");
        }
        int jobWait = api.waitForSingleObject(job.handle(), 10_000);
        if (jobWait == WAIT_TIMEOUT) {
            job.markAmbiguous();
            throw new IOException("managed_process_tree_ambiguous_job_liveness");
        }
        if (jobWait != WAIT_OBJECT_0) {
            job.markAmbiguous();
            throw api.failure("WaitForSingleObject(job)");
        }
        if (api.activeProcesses(job.handle()) != 0) {
            job.markAmbiguous();
            throw new IOException("managed_process_tree_not_empty");
        }
        job.markDead();
        jobs.remove(managed, job);
        job.close(api);
        managed.closeNativeHandles();
        return true;
    }

    /**
     * Releases any still-owned Job after best-effort teardown.
     */
    @Override
    public void close() {
        for (WindowsManagedProcess process : new ArrayList<>(jobs.keySet())) {
            try {
                teardownAndProveEmpty(process);
            } catch (IOException ignored) {
                // A failed proof remains fail-closed; do not claim cleanup.
            }
        }
    }

    /**
     * Creates a non-inheritable job that kills its processes when its last handle closes.
     *
     * @param arena allocation arena
     * @return the job
     * @throws IOException when a job call fails
     */
    private Job createJob(Arena arena) throws IOException {
        MemorySegment jobHandle = api.createJob();
        if (jobHandle == null || jobHandle.address() == 0) {
            throw api.failure("CreateJobObjectW");
        }
        if (api.setHandleInheritable(jobHandle, false) == 0) {
            api.closeHandle(jobHandle);
            throw api.failure("SetHandleInformation(job)");
        }
        MemorySegment limits = arena.allocate(JOB_LIMITS_SIZE, 8);
        limits.set(JAVA_INT, 16, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE);
        if (api.setJobLimits(jobHandle, limits) == 0) {
            api.closeHandle(jobHandle);
            throw api.failure("SetInformationJobObject");
        }
        return new Job(jobHandle, null);
    }

    /**
     * Starts the suspended root under {@link LaunchMonitor#MONITOR}, with the child pipe ends inheritable only while it
     * is held.
     *
     * @param handles     the launch's pipes
     * @param commandLine command line
     * @param environment environment block
     * @param directory   working directory
     * @param startup     startup information naming the child ends
     * @param processInfo receives the process information
     * @throws IOException when the child ends cannot be made inheritable or the process cannot be created
     */
    private void createProcess(Handles handles, MemorySegment commandLine, MemorySegment environment, MemorySegment directory, MemorySegment startup, MemorySegment processInfo) throws IOException {
        synchronized (LaunchMonitor.MONITOR) {
            try {
                if (!handles.setChildEndsInheritable(api, true)) {
                    throw api.failure("SetHandleInformation(pipe)");
                }

                if (api.createProcess(commandLine, environment, directory, startup, processInfo) == 0) {
                    throw api.failure("CreateProcessW");
                }
            } finally {
                // Best effort: the child ends are closed right after the launch either way, this only shortens the window
                handles.setChildEndsInheritable(api, false);
            }
        }
    }

    /**
     * Creates the three stdio pipes with no end inheritable, so no other launch can inherit them before
     * {@link #createProcess} marks the child ends; on failure every created handle is closed.
     *
     * @param arena allocation arena
     * @return the handles
     * @throws IOException when a pipe call fails
     */
    private Handles createPipes(Arena arena) throws IOException {
        MemorySegment inRead = arena.allocate(ADDRESS);
        MemorySegment inWrite = arena.allocate(ADDRESS);
        MemorySegment outRead = arena.allocate(ADDRESS);
        MemorySegment outWrite = arena.allocate(ADDRESS);
        MemorySegment errRead = arena.allocate(ADDRESS);
        MemorySegment errWrite = arena.allocate(ADDRESS);
        // The slots start zeroed, so a pipe never created closes as a null handle
        var created = api.createPipe(inRead, inWrite) != 0 && api.createPipe(outRead, outWrite) != 0 && api.createPipe(errRead, errWrite) != 0;
        var handles = new Handles(inRead.get(ADDRESS, 0), outWrite.get(ADDRESS, 0), errWrite.get(ADDRESS, 0), inWrite.get(ADDRESS, 0), outRead.get(ADDRESS, 0), errRead.get(ADDRESS, 0));
        if (!created) {
            var failure = api.failure("CreatePipe");
            handles.closeAll(api);
            throw failure;
        }

        return handles;
    }

    // region Nested types

    /**
     * Minimal native process-tree lifecycle classification.
     */
    public enum State {
        /**
         * Job exists but its root has not resumed.
         */
        CREATED,
        /**
         * Root and descendants may execute inside the Job.
         */
        RUNNING,
        /**
         * Job teardown has been requested and is being proven.
         */
        TEARING_DOWN,
        /**
         * Root and Job are definitively dead and empty.
         */
        DEAD,
        /**
         * Native ownership or liveness could not be proven.
         */
        AMBIGUOUS
    }

    /**
     * The stdio pipe handles of one launch.
     *
     * @param childStdInput   child's stdin
     * @param childStdOutput  child's stdout
     * @param childStdError   child's stderr
     * @param parentStdInput  parent's end of stdin
     * @param parentStdOutput parent's end of stdout
     * @param parentStdError  parent's end of stderr
     */
    private record Handles(MemorySegment childStdInput, MemorySegment childStdOutput, MemorySegment childStdError, MemorySegment parentStdInput, MemorySegment parentStdOutput, MemorySegment parentStdError) {

        /**
         * Sets or clears the inherit flag of the three child ends, stopping at the first failure.
         *
         * @param api         native functions
         * @param inheritable whether the child ends become inheritable
         * @return whether every flag was set
         * @throws IOException if a call cannot be made
         */
        private boolean setChildEndsInheritable(NativeApi api, boolean inheritable) throws IOException {
            return api.setHandleInheritable(childStdInput, inheritable) != 0 && api.setHandleInheritable(childStdOutput, inheritable) != 0 && api.setHandleInheritable(childStdError, inheritable) != 0;
        }

        /**
         * Closes the child ends, after the child has its copies.
         *
         * @param api native functions
         */
        private void closeChildEnds(NativeApi api) {
            api.closeHandle(childStdInput);
            api.closeHandle(childStdOutput);
            api.closeHandle(childStdError);
        }

        /**
         * Closes every end.
         *
         * @param api native functions
         */
        private void closeAll(NativeApi api) {
            closeChildEnds(api);
            api.closeHandle(parentStdInput);
            api.closeHandle(parentStdOutput);
            api.closeHandle(parentStdError);
        }
    }

    /**
     * One job with its process and teardown state.
     */
    private static final class Job {

        /**
         * Native handle.
         */
        private final MemorySegment handle;

        /**
         * The job's process, or {@code null} before launch.
         */
        private final WindowsManagedProcess process;

        /**
         * Whether the job was told to terminate.
         */
        private boolean teardownIssued;

        /**
         * Lifecycle state.
         */
        private volatile State state = State.CREATED;

        /**
         * Creates a job record.
         *
         * @param handle  job handle
         * @param process its process, or {@code null}
         */
        private Job(MemorySegment handle, WindowsManagedProcess process) {
            this.handle = handle;
            this.process = process;
        }

        /**
         * Returns this job bound to its process, keeping its state.
         *
         * @param value process
         * @return the copy
         */
        private Job withProcess(WindowsManagedProcess value) {
            Job replacement = new Job(handle, value);
            replacement.state = state;
            replacement.teardownIssued = teardownIssued;
            return replacement;
        }

        /**
         * Returns the job handle.
         *
         * @return job handle
         */
        private MemorySegment handle() {
            return handle;
        }

        /**
         * Returns the job's process.
         *
         * @return process
         */
        private WindowsManagedProcess process() {
            return process;
        }

        /**
         * Tells whether termination was requested.
         *
         * @return whether it was
         */
        private boolean teardownIssued() {
            return teardownIssued;
        }

        /**
         * Returns the lifecycle state.
         *
         * @return state
         */
        private State state() {
            return state;
        }

        /**
         * Marks the job running.
         */
        private void markRunning() {
            state = State.RUNNING;
        }

        /**
         * Marks the job tearing down.
         */
        private void markTearingDown() {
            state = State.TEARING_DOWN;
        }

        /**
         * Marks the job's liveness unproven.
         */
        private void markAmbiguous() {
            state = State.AMBIGUOUS;
        }

        /**
         * Marks the job proven empty.
         */
        private void markDead() {
            state = State.DEAD;
        }

        /**
         * Records that termination was requested.
         */
        private void markTeardownIssued() {
            teardownIssued = true;
        }

        /**
         * Closes the job handle.
         *
         * @param api native functions
         */
        private void close(NativeApi api) {
            api.closeHandle(handle);
        }
    }

    /**
     * A {@link Process} over native handles of a process launched into a job.
     */
    private static final class WindowsManagedProcess extends Process {

        /**
         * Native functions.
         */
        private final NativeApi api;

        /**
         * Process handle.
         */
        private final MemorySegment processHandle;

        /**
         * Process ID.
         */
        private final long pid;

        /**
         * Process stdout.
         */
        private final NativePipeInputStream stdout;

        /**
         * Process stdin.
         */
        private final NativePipeOutputStream stdin;

        /**
         * Process stderr.
         */
        private final NativePipeInputStream stderr;

        /**
         * Whether the native handles were closed.
         */
        private volatile boolean closed;

        /**
         * Wraps a launched process.
         *
         * @param api           native functions
         * @param processHandle process handle
         * @param pid           process ID
         * @param stdin         parent end of stdin
         * @param stdout        parent end of stdout
         * @param stderr        parent end of stderr
         */
        private WindowsManagedProcess(NativeApi api, MemorySegment processHandle, long pid, MemorySegment stdin, MemorySegment stdout, MemorySegment stderr) {
            this.api = api;
            this.processHandle = processHandle;
            this.pid = pid;
            this.stdin = new NativePipeOutputStream(api, stdin);
            this.stdout = new NativePipeInputStream(api, stdout);
            this.stderr = new NativePipeInputStream(api, stderr);
        }

        /**
         * Returns the process handle.
         *
         * @return handle
         */
        private MemorySegment processHandle() {
            return processHandle;
        }

        /**
         * Tells whether the handles were closed.
         *
         * @return whether they were
         */
        private boolean closed() {
            return closed;
        }

        /**
         * Closes the streams and the process handle once.
         */
        private void closeNativeHandles() {
            if (!closed) {
                closed = true;
                stdin.closeQuietly();
                stdout.closeQuietly();
                stderr.closeQuietly();
                api.closeHandle(processHandle);
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int waitFor() throws InterruptedException {
            int result = api.waitForSingleObject(processHandle, INFINITE);
            if (result != WAIT_OBJECT_0) {
                throw new InterruptedException("WaitForSingleObject failed");
            }
            return exitValue();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int exitValue() {
            try {
                if (api.waitForSingleObject(processHandle, 0) == WAIT_TIMEOUT) {
                    throw new IllegalThreadStateException("process is still running");
                }
                return api.exitCode(processHandle);
            } catch (IOException failure) {
                throw new IllegalThreadStateException(failure.getMessage());
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void destroy() {
            try {
                api.terminateProcess(processHandle);
            } catch (IOException ignored) {
                // Process.destroy is best effort; supervisor teardown is authoritative.
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean supportsNormalTermination() {
            return false;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean isAlive() {
            try {
                return api.waitForSingleObject(processHandle, 0) == WAIT_TIMEOUT;
            } catch (RuntimeException failure) {
                return false;
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public long pid() {
            return pid;
        }
    }

    /**
     * Reads a native pipe; a broken pipe is end of stream.
     */
    private static final class NativePipeInputStream extends InputStream {

        /**
         * Native functions.
         */
        private final NativeApi api;

        /**
         * Native handle.
         */
        private final MemorySegment handle;

        /**
         * Whether the native handles were closed.
         */
        private volatile boolean closed;

        /**
         * Wraps a pipe read end.
         *
         * @param api    native functions
         * @param handle pipe handle
         */
        private NativePipeInputStream(NativeApi api, MemorySegment handle) {
            this.api = api;
            this.handle = handle;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (closed) {
                return -1;
            }
            if (length == 0) {
                return 0;
            }
            try (Arena arena = Arena.ofConfined()) {
                var buffer = arena.allocate(length, 1);
                var read = arena.allocate(JAVA_INT);
                var callState = arena.allocate(CallState.LAYOUT);
                if (api.readFile(handle, buffer, length, read, callState) == 0) {
                    var error = (int) CallState.LAST_ERROR.get(callState, 0L);
                    // The writer closing its end is the normal end of a child's output
                    if (error == ERROR_BROKEN_PIPE) {
                        return -1;
                    }

                    throw new IOException("ReadFile failed, win32=" + error);
                }
                int count = read.get(JAVA_INT, 0);
                MemorySegment.copy(buffer, JAVA_BYTE, 0, bytes, offset, count);
                return count;
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void close() {
            closeQuietly();
        }

        /**
         * Closes the pipe once.
         */
        private void closeQuietly() {
            if (!closed) {
                closed = true;
                api.closeHandle(handle);
            }
        }
    }

    /**
     * Writes a native pipe.
     */
    private static final class NativePipeOutputStream extends OutputStream {

        /**
         * Native functions.
         */
        private final NativeApi api;

        /**
         * Native handle.
         */
        private final MemorySegment handle;

        /**
         * Whether the native handles were closed.
         */
        private volatile boolean closed;

        /**
         * Wraps a pipe write end.
         *
         * @param api    native functions
         * @param handle pipe handle
         */
        private NativePipeOutputStream(NativeApi api, MemorySegment handle) {
            this.api = api;
            this.handle = handle;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (closed) {
                throw new IOException("pipe_closed");
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment buffer = arena.allocate(length, 1);
                MemorySegment.copy(bytes, offset, buffer, JAVA_BYTE, 0, length);
                MemorySegment written = arena.allocate(JAVA_INT);
                if (api.writeFile(handle, buffer, length, written) == 0 || written.get(JAVA_INT, 0) != length) {
                    throw api.failure("WriteFile");
                }
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void close() {
            closeQuietly();
        }

        /**
         * Closes the pipe once.
         */
        private void closeQuietly() {
            if (!closed) {
                closed = true;
                api.closeHandle(handle);
            }
        }
    }

    /**
     * The kernel32 functions this supervisor calls, each bound once.
     */
    private static final class NativeApi {

        /**
         * Native linker.
         */
        private final Linker linker = Linker.nativeLinker();

        /**
         * kernel32 symbols.
         */
        private final SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());

        /**
         * {@code CreateJobObjectW}.
         */
        private final MethodHandle createJobObject;

        /**
         * {@code SetInformationJobObject}.
         */
        private final MethodHandle setInformationJobObject;

        /**
         * {@code SetHandleInformation}.
         */
        private final MethodHandle setHandleInformation;

        /**
         * {@code CreatePipe}.
         */
        private final MethodHandle createPipe;

        /**
         * {@code CreateProcessW}.
         */
        private final MethodHandle createProcess;

        /**
         * {@code AssignProcessToJobObject}.
         */
        private final MethodHandle assignProcessToJobObject;

        /**
         * {@code ResumeThread}.
         */
        private final MethodHandle resumeThread;

        /**
         * {@code TerminateJobObject}.
         */
        private final MethodHandle terminateJobObject;

        /**
         * {@code TerminateProcess}.
         */
        private final MethodHandle terminateProcess;

        /**
         * {@code WaitForSingleObject}.
         */
        private final MethodHandle waitForSingleObject;

        /**
         * {@code QueryInformationJobObject}.
         */
        private final MethodHandle queryInformationJobObject;

        /**
         * {@code IsProcessInJob}.
         */
        private final MethodHandle isProcessInJob;

        /**
         * {@code GetProcessId}.
         */
        private final MethodHandle getProcessId;

        /**
         * {@code GetExitCodeProcess}.
         */
        private final MethodHandle getExitCodeProcess;

        /**
         * {@code CloseHandle}.
         */
        private final MethodHandle closeHandle;

        /**
         * {@code GetLastError}, for diagnostics only; a branch on an error uses the error a call captured itself.
         */
        private final MethodHandle getLastError;

        /**
         * {@code ReadFile}, linked once with its last error captured by the call itself.
         */
        private final MethodHandle readFile;

        /**
         * {@code WriteFile}, linked once.
         */
        private final MethodHandle writeFile;

        /**
         * Binds every function.
         *
         * @throws IOException {@code windows_kernel32_binding_failed}
         */
        private NativeApi() throws IOException {
            try {
                createJobObject = bind("CreateJobObjectW", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
                setInformationJobObject = bind("SetInformationJobObject", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));
                setHandleInformation = bind("SetHandleInformation", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
                createPipe = bind("CreatePipe", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
                createProcess = bind("CreateProcessW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
                assignProcessToJobObject = bind("AssignProcessToJobObject", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                resumeThread = bind("ResumeThread", FunctionDescriptor.of(JAVA_INT, ADDRESS));
                terminateJobObject = bind("TerminateJobObject", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
                terminateProcess = bind("TerminateProcess", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
                waitForSingleObject = bind("WaitForSingleObject", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
                queryInformationJobObject = bind("QueryInformationJobObject", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
                isProcessInJob = bind("IsProcessInJob", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
                getProcessId = bind("GetProcessId", FunctionDescriptor.of(JAVA_INT, ADDRESS));
                getExitCodeProcess = bind("GetExitCodeProcess", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                closeHandle = bind("CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));
                getLastError = bind("GetLastError", FunctionDescriptor.of(JAVA_INT));
                readFile = linker.downcallHandle(kernel32.find("ReadFile").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS), Linker.Option.captureCallState(LAST_ERROR_STATE));
                writeFile = bind("WriteFile", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
            } catch (RuntimeException failure) {
                throw new IOException("windows_kernel32_binding_failed", failure);
            }
        }

        /**
         * Binds one kernel32 function.
         *
         * @param name       function name
         * @param descriptor signature
         * @return downcall handle
         */
        private MethodHandle bind(String name, FunctionDescriptor descriptor) {
            return linker.downcallHandle(kernel32.find(name).orElseThrow(), descriptor);
        }

        /**
         * Creates an unnamed job.
         *
         * @return job handle
         * @throws IOException if the call cannot be made
         */
        private MemorySegment createJob() throws IOException {
            return (MemorySegment) invoke(createJobObject, MemorySegment.NULL, MemorySegment.NULL);
        }

        /**
         * Sets a job's extended limits.
         *
         * @param job    job handle
         * @param limits limit structure
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int setJobLimits(MemorySegment job, MemorySegment limits) throws IOException {
            return (int) invoke(setInformationJobObject, job, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION, limits, (int) JOB_LIMITS_SIZE);
        }

        /**
         * Sets or clears a handle's inherit flag.
         *
         * @param handle      handle
         * @param inheritable whether the handle becomes inheritable
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int setHandleInheritable(MemorySegment handle, boolean inheritable) throws IOException {
            return (int) invoke(setHandleInformation, handle, HANDLE_FLAG_INHERIT, inheritable ? HANDLE_FLAG_INHERIT : 0);
        }

        /**
         * Creates a pipe whose ends are not inheritable.
         *
         * @param read  receives the read end
         * @param write receives the write end
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int createPipe(MemorySegment read, MemorySegment write) throws IOException {
            return (int) invoke(createPipe, read, write, MemorySegment.NULL, 0);
        }

        /**
         * Creates a suspended process with a Unicode environment and inherited stdio handles.
         *
         * @param commandLine command line
         * @param environment environment block
         * @param directory   working directory
         * @param startup     startup information
         * @param processInfo receives the process information
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int createProcess(MemorySegment commandLine, MemorySegment environment, MemorySegment directory, MemorySegment startup, MemorySegment processInfo) throws IOException {
            return (int) invoke(createProcess, MemorySegment.NULL, commandLine, MemorySegment.NULL, MemorySegment.NULL, 1, CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT, environment, directory, startup, processInfo);
        }

        /**
         * Assigns a process to a job.
         *
         * @param job     job handle
         * @param process process handle
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int assignProcessToJob(MemorySegment job, MemorySegment process) throws IOException {
            return (int) invoke(assignProcessToJobObject, job, process);
        }

        /**
         * Resumes a suspended thread.
         *
         * @param thread thread handle
         * @return previous suspend count, -1 on failure
         * @throws IOException if the call cannot be made
         */
        private int resumeThread(MemorySegment thread) throws IOException {
            return (int) invoke(resumeThread, thread);
        }

        /**
         * Terminates every process in a job.
         *
         * @param job job handle
         * @return call result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int terminateJob(MemorySegment job) throws IOException {
            return (int) invoke(terminateJobObject, job, 1);
        }

        /**
         * Terminates one process.
         *
         * @param process process handle
         * @throws IOException if the call cannot be made
         */
        private void terminateProcess(MemorySegment process) throws IOException {
            invoke(terminateProcess, process, 1);
        }

        /**
         * Waits for an object.
         *
         * @param handle  handle
         * @param timeout milliseconds, or {@link #INFINITE}
         * @return wait result
         */
        private int waitForSingleObject(MemorySegment handle, int timeout) {
            try {
                return (int) invoke(waitForSingleObject, handle, timeout);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }

        /**
         * Counts a job's active processes.
         *
         * @param job job handle
         * @return active process count
         * @throws IOException when the query fails
         */
        private int activeProcesses(MemorySegment job) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment accounting = arena.allocate(JOB_ACCOUNTING_SIZE, 8);
                MemorySegment returned = arena.allocate(JAVA_INT);
                int result = (int) invoke(queryInformationJobObject, job, JOB_OBJECT_BASIC_ACCOUNTING_INFORMATION, accounting, (int) JOB_ACCOUNTING_SIZE, returned);
                if (result == 0) {
                    throw failure("QueryInformationJobObject");
                }
                return accounting.get(JAVA_INT, 40);
            }
        }

        /**
         * Tells whether a process is in a job.
         *
         * @param process process handle
         * @param job     job handle
         * @return whether it is
         * @throws IOException when the query fails
         */
        private boolean isProcessInJob(MemorySegment process, MemorySegment job) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment result = arena.allocate(JAVA_INT);
                if ((int) invoke(isProcessInJob, process, job, result) == 0) {
                    throw failure("IsProcessInJob");
                }
                return result.get(JAVA_INT, 0) != 0;
            }
        }

        /**
         * Reads a process handle's PID.
         *
         * @param process process handle
         * @return PID
         * @throws IOException if the call cannot be made
         */
        private long processId(MemorySegment process) throws IOException {
            return Integer.toUnsignedLong((int) invoke(getProcessId, process));
        }

        /**
         * Reads a process's exit code.
         *
         * @param process process handle
         * @return exit code
         * @throws IOException when the query fails
         */
        private int exitCode(MemorySegment process) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment result = arena.allocate(JAVA_INT);
                if ((int) invoke(getExitCodeProcess, process, result) == 0) {
                    throw failure("GetExitCodeProcess");
                }
                return result.get(JAVA_INT, 0);
            }
        }

        /**
         * Reads from a pipe.
         *
         * @param handle    pipe handle
         * @param buffer    native buffer
         * @param length    bytes requested
         * @param read      receives the bytes read
         * @param callState receives the call's own last error, laid out as {@link Linker.Option#captureStateLayout()}
         * @return the {@code ReadFile} result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int readFile(MemorySegment handle, MemorySegment buffer, int length, MemorySegment read, MemorySegment callState) throws IOException {
            return (int) invoke(readFile, callState, handle, buffer, length, read, MemorySegment.NULL);
        }

        /**
         * Writes to a pipe.
         *
         * @param handle  pipe handle
         * @param buffer  native buffer
         * @param length  bytes to write
         * @param written receives the bytes written
         * @return the {@code WriteFile} result, zero on failure
         * @throws IOException if the call cannot be made
         */
        private int writeFile(MemorySegment handle, MemorySegment buffer, int length, MemorySegment written) throws IOException {
            return (int) invoke(writeFile, handle, buffer, length, written, MemorySegment.NULL);
        }

        /**
         * Closes a non-null handle, ignoring failure.
         *
         * @param handle handle
         */
        private void closeHandle(MemorySegment handle) {
            if (handle != null && handle.address() != 0) {
                try {
                    invoke(closeHandle, handle);
                } catch (IOException ignored) {
                    // Cleanup is best effort; liveness proof is performed before close.
                }
            }
        }

        /**
         * Reads the thread's last error, for diagnostics.
         *
         * @return error code, or -1
         */
        private int lastError() {
            try {
                return (int) invoke(getLastError);
            } catch (IOException failure) {
                return -1;
            }
        }

        /**
         * Builds a failure naming the operation and the last error.
         *
         * @param operation operation
         * @return the failure
         */
        private IOException failure(String operation) {
            return new IOException(operation + " failed, win32=" + lastError());
        }

        /**
         * Invokes a downcall.
         *
         * @param handle    downcall handle
         * @param arguments arguments
         * @return result
         * @throws IOException {@code windows_native_call_failed}
         */
        private Object invoke(MethodHandle handle, Object... arguments) throws IOException {
            try {
                return handle.invokeWithArguments(arguments);
            } catch (Throwable failure) {
                throw new IOException("windows_native_call_failed", failure);
            }
        }
    }
}
