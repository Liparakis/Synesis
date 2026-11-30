package org.synesis.workspace.application.provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.synesis.workspace.application.provider.ProviderSessionBindingService.Binding;
import org.synesis.workspace.lifecycle.process.GitProcessRunner;
import org.synesis.workspace.lifecycle.process.GitRepositoryLayout;

/**
 * Reads Git and filesystem facts about a binding's worktree: whether Git registers it on the
 * expected branch and common directory, whether its base commit is an ancestor of HEAD, and
 * whether it holds user changes. The authority checks that build on these facts live elsewhere;
 * keeping the facts here means each one is answered the same way for allocation, refresh, and
 * verification. A fact that cannot be read is reported as "no" or as an exception, never guessed,
 * so callers treat it as unverified.
 *
 * <p>A worktree change counts as Synesis's own only when its whole path is one Synesis writes: the {@code .synesis}
 * folder at the worktree root, a managed hook file, or a Python bytecode cache. A user file that merely contains one
 * of those names is the user's work.</p>
 */
final class ProviderWorktreeGitFacts {

    // region Constants

    /**
     * What {@link #currentCommit(Path)} answers when a checkout has no readable head.
     */
    private static final String NO_HEAD = "GIT_HEAD_UNAVAILABLE";

    /**
     * The prefix of a full branch reference.
     */
    private static final String BRANCH_REF = "refs/heads/";

    /**
     * The prefix of a worktree line in {@code git worktree list --porcelain}.
     */
    private static final String WORKTREE_LINE = "worktree ";

    /**
     * The prefix of a branch line in {@code git worktree list --porcelain}.
     */
    private static final String BRANCH_LINE = "branch " + BRANCH_REF;

    /**
     * A full commit identifier.
     */
    private static final Pattern COMMIT = Pattern.compile("[0-9a-fA-F]{40}");

    /**
     * The all-zero identifier Git uses for no commit.
     */
    private static final Pattern NULL_COMMIT = Pattern.compile("0{40}");

    /**
     * The width of a porcelain status line's two status letters and the space after them.
     */
    private static final int STATUS_PREFIX = 3;

    /**
     * Synesis's own folder at a worktree root.
     */
    private static final String SYNESIS_FOLDER = ".synesis";

    /**
     * The hook files Synesis writes into a worktree, relative to it.
     */
    private static final Set<String> MANAGED_FILES = Set.of(".claude/settings.json", ".codex/hooks.json");

    /**
     * The folder Python writes bytecode into beside any module.
     */
    private static final String PYTHON_CACHE = "__pycache__";

    // endregion

    // region Constructors

    /**
     * Not instantiable: every operation is static.
     */
    private ProviderWorktreeGitFacts() {
    }

    // endregion

    // region Worktree identity

    /**
     * Records whether a binding's worktree is registered on its branch, in the control repository, from its base.
     *
     * @param controlRoot the control checkout
     * @param binding     the binding
     * @return the binding with its verification state; trust stays verified only when it was and the check passed
     */
    static Binding verifyBinding(Path controlRoot, Binding binding) {
        try {
            var assigned = Path.of(binding.worktreePath());
            var common = canonicalGitCommon(controlRoot);
            var verified = registeredWorktree(controlRoot, assigned, binding) && sameGitCommonDirectory(controlRoot, assigned, binding) && onBranchFromBase(assigned, binding);
            var trust = verified && "VERIFIED".equals(binding.providerTrustState()) ? "VERIFIED" : "WORKSPACE_UNVERIFIED";
            return binding.withWorktreeVerification(controlRoot.toString(), common, verified, trust);
        } catch (Exception failure) {
            return binding.withWorktreeVerification(controlRoot.toString(), binding.gitCommonDir(), false, "WORKSPACE_UNVERIFIED");
        }
    }

    /**
     * Whether Git lists the assigned path as a worktree on the binding's branch.
     *
     * @param root     the control checkout
     * @param assigned the assigned worktree
     * @param binding  the binding
     * @return whether the worktree is registered on its branch
     * @throws Exception when Git cannot list the worktrees
     */
    static boolean registeredWorktree(Path root, Path assigned, Binding binding) throws Exception {
        var pathFound = false;
        for (var line : runGit(root, "worktree", "list", "--porcelain").lines().toList()) {
            if (line.startsWith(WORKTREE_LINE)) {
                // Git and a packaged Windows host can spell one existing worktree through different LOCALAPPDATA aliases;
                // Files.isSameFile follows those aliases without accepting a merely similar or nonexistent path
                pathFound = sameFilesystemObject(Path.of(line.substring(WORKTREE_LINE.length())).toAbsolutePath().normalize(), assigned);
            }

            if (pathFound && line.equals(BRANCH_LINE + binding.branch())) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether two paths name one existing filesystem object.
     *
     * @param left  a path, or {@code null}
     * @param right a path, or {@code null}
     * @return whether both exist and are the same; {@code false} when either cannot be read
     */
    static boolean sameFilesystemObject(Path left, Path right) {
        if (left == null || right == null) {
            return false;
        }

        try {
            return Files.isSameFile(left, right);
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    /**
     * Whether a path is a folder or lies inside it, by filesystem identity rather than spelling.
     *
     * @param candidate the path, or {@code null}
     * @param parent    the folder, or {@code null}
     * @return whether the candidate or one of its ancestors is the folder
     */
    static boolean sameOrDescendant(Path candidate, Path parent) {
        if (candidate == null || parent == null) {
            return false;
        }

        for (var current = candidate.toAbsolutePath().normalize(); current != null; current = current.getParent()) {
            if (sameFilesystemObject(current, parent)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether a worktree shares the control repository's Git common directory, and the one the binding recorded.
     *
     * @param root     the control checkout
     * @param assigned the assigned worktree
     * @param binding  the binding
     * @return whether the common directories match
     * @throws Exception when a common directory cannot be resolved
     */
    static boolean sameGitCommonDirectory(Path root, Path assigned, Binding binding) throws Exception {
        var expected = Path.of(canonicalGitCommon(root));
        var actual = Path.of(canonicalGitCommon(assigned));
        return sameFilesystemObject(expected, actual) && (binding.gitCommonDir() == null || sameFilesystemObject(Path.of(binding.gitCommonDir()), actual));
    }

    /**
     * Resolves a checkout's Git common directory to its real path, from the layout on disk when it can and from Git
     * otherwise.
     *
     * @param root the checkout
     * @return the real path of its common directory
     * @throws Exception when neither the layout nor Git names one
     */
    private static String canonicalGitCommon(Path root) throws Exception {
        var onDisk = GitRepositoryLayout.commonDirectory(root);
        if (onDisk.isPresent()) {
            return onDisk.get().toRealPath().toString();
        }

        var common = Path.of(git(root, "rev-parse", "--git-common-dir"));
        return (common.isAbsolute() ? common : root.resolve(common)).toRealPath().toString();
    }

    // endregion

    // region Commits

    /**
     * Asks a checkout which branch it is on and which commit it is at, in one Git process. Each
     * used to be its own process on every check of a session.
     *
     * @param checkout checkout to ask
     * @return its branch and commit
     * @throws Exception when Git cannot answer, HEAD is detached, or HEAD names no commit
     */
    static Head head(Path checkout) throws Exception {
        // rev-parse takes its arguments in order: the commit is printed first, and only what follows the option is
        // printed as a name
        var answer = git(checkout, "rev-parse", "HEAD", "--symbolic-full-name", "HEAD").lines().map(String::trim).toList();
        if (answer.size() != 2 || !validCommit(answer.get(0)) || !answer.get(1).startsWith(BRANCH_REF)) {
            throw new IOException("WORKSPACE_HEAD_UNAVAILABLE");
        }

        return new Head(answer.get(1).substring(BRANCH_REF.length()), answer.get(0));
    }

    /**
     * Reports whether a checkout is on the binding's branch at a commit that descends from the
     * binding's base commit.
     *
     * @param assigned the checkout
     * @param binding  the binding
     * @return whether the branch matches and the base is an ancestor
     * @throws Exception when Git cannot answer
     */
    static boolean onBranchFromBase(Path assigned, Binding binding) throws Exception {
        var head = head(assigned);
        return binding.branch().equals(head.branch()) && isBaseAncestor(assigned, binding.baseCommit(), head.commit());
    }

    /**
     * Reports whether a base commit is an ancestor of the commit a checkout is at. A commit is
     * its own ancestor, which is the usual case before an agent has committed anything, and Git
     * is not started to hear it.
     *
     * @param assigned   the checkout
     * @param baseCommit the base
     * @param headCommit the checkout's head
     * @return whether the base is a valid ancestor of the head
     * @throws Exception when Git cannot answer
     */
    static boolean isBaseAncestor(Path assigned, String baseCommit, String headCommit) throws Exception {
        if (!validCommit(baseCommit)) {
            return false;
        }

        return baseCommit.equals(headCommit) || GitProcessRunner.isAncestor(assigned, baseCommit, "HEAD");
    }

    /**
     * Whether a value is a full, non-null commit identifier.
     *
     * @param value the value, or {@code null}
     * @return whether it names a commit
     */
    static boolean validCommit(String value) {
        return value != null && COMMIT.matcher(value).matches() && !NULL_COMMIT.matcher(value).matches();
    }

    /**
     * The commit a checkout is at.
     *
     * @param root the checkout
     * @return its commit, or {@code GIT_HEAD_UNAVAILABLE} when it has none or Git cannot answer
     */
    static String currentCommit(Path root) {
        try {
            var value = git(root, "rev-parse", "--verify", "HEAD");
            return validCommit(value) ? value : NO_HEAD;
        } catch (Exception ignored) {
            return NO_HEAD;
        }
    }

    // endregion

    // region Git

    /**
     * Runs Git and trims its output.
     *
     * @param root      where Git runs
     * @param arguments its arguments
     * @return the trimmed output
     * @throws Exception when Git fails
     */
    static String git(Path root, String... arguments) throws Exception {
        return runGit(root, arguments).trim();
    }

    /**
     * Runs Git.
     *
     * @param root      where Git runs
     * @param arguments its arguments
     * @return the output as printed
     * @throws Exception when Git fails
     */
    static String runGit(Path root, String... arguments) throws Exception {
        return GitProcessRunner.run(root, arguments);
    }

    /**
     * Runs a Git command that prints NUL-separated paths.
     *
     * @param root      where Git runs
     * @param arguments its arguments, which must ask for {@code -z} output
     * @return the paths
     * @throws IOException when Git fails or prints more than its output bound, which would cut the list short
     */
    static List<String> gitPaths(Path root, String... arguments) throws IOException {
        var output = GitProcessRunner.runBytes(root, arguments);
        if (output.length >= GitProcessRunner.DEFAULT_MAX_OUTPUT_BYTES) {
            throw new IOException("Workspace path inspection exceeded its output bound");
        }

        return Arrays.stream(new String(output, StandardCharsets.UTF_8).split("\u0000")).filter(path -> !path.isEmpty()).toList();
    }

    // endregion

    // region Uncommitted work

    /**
     * Whether a binding's worktree holds no change but Synesis's own.
     *
     * @param binding the binding, or {@code null}
     * @return whether it is clean; {@code false} when Git cannot answer
     */
    static boolean isWorktreeClean(Binding binding) {
        if (binding == null || binding.worktreePath() == null) {
            return false;
        }

        try {
            return statusLines(binding).allMatch(ProviderWorktreeGitFacts::isManagedStatusLine);
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * Whether a binding's worktree holds a change that is not Synesis's own.
     *
     * @param binding the binding, or {@code null}
     * @return whether user work is confirmed; {@code false} when Git cannot answer
     */
    static boolean hasConfirmedUncommittedWork(Binding binding) {
        if (binding == null || binding.worktreePath() == null) {
            return false;
        }

        try {
            return statusLines(binding).anyMatch(line -> !isManagedStatusLine(line));
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * Whether one {@code git status --porcelain} line is a change Synesis made. The status letters take the first
     * columns, so the path is read from its fixed offset; a quoted or renamed path is never Synesis's.
     *
     * @param line a porcelain status line, untrimmed
     * @return whether its path is Synesis's own
     */
    static boolean isManagedStatusLine(String line) {
        if (line.length() <= STATUS_PREFIX) {
            return false;
        }

        var path = line.substring(STATUS_PREFIX).replace('\\', '/');
        return path.equals(SYNESIS_FOLDER) || path.startsWith(SYNESIS_FOLDER + "/") || MANAGED_FILES.contains(path) || isPythonBytecodeCache(path);
    }

    /**
     * The status lines of a binding's worktree, untracked files listed one by one.
     *
     * @param binding the binding
     * @return the non-blank lines, untrimmed
     * @throws Exception when Git cannot answer
     */
    private static Stream<String> statusLines(Binding binding) throws Exception {
        // Raw bytes, because the text runner trims the whole output and would cut the leading space of a first " M" line
        var raw = GitProcessRunner.runBytes(Path.of(binding.worktreePath()), "status", "--porcelain", "--untracked-files=all");
        return new String(raw, StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank());
    }

    /**
     * Whether a path is a Python bytecode cache or lies inside one.
     *
     * @param path a slash-separated path
     * @return whether it is a cache path
     */
    private static boolean isPythonBytecodeCache(String path) {
        return path.equals(PYTHON_CACHE) || path.startsWith(PYTHON_CACHE + "/") || path.endsWith("/" + PYTHON_CACHE) || path.contains("/" + PYTHON_CACHE + "/");
    }

    // endregion

    // region Types

    /**
     * The branch a checkout is on and the commit it is at.
     *
     * @param branch short branch name
     * @param commit full commit identifier
     */
    record Head(String branch, String commit) {
    }

    // endregion
}
