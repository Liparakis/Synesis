package org.synesis.cli.command.project;

import java.util.Set;

import org.synesis.cli.bootstrap.CliRuntime;

import picocli.CommandLine.Parameters;

/**
 * Lets a computer in, or removes it, by an entry of this computer's log (ADR-0098 step 6): the running side reads the
 * membership for every request, so a change needs no restart. Removing is {@code ProjectSharing.removeMember}, the
 * same steps the project page takes, which also drops the node from {@code replication.peers}.
 */
abstract class ProjectMemberCommand extends ProjectRoleCommand {

    // region Fields

    /**
     * Node ID of the member ('synesis identity show --project' on its computer).
     */
    @Parameters(index = "0", arity = "1", description = "Node ID of the member ('synesis identity show --project' on its computer).")
    private String member;

    // endregion

    // region Constructors

    /**
     * Creates the command.
     *
     * @param runtime composed CLI runtime
     */
    ProjectMemberCommand(CliRuntime runtime) {
        super(runtime, DAEMON);
    }

    // endregion

    // region Package methods

    /**
     * Checks the request and writes the change.
     *
     * @param role this project's role as found
     * @param node the member
     * @return whether anything was written
     * @throws Exception the refusal of the request or of the entry
     */
    abstract boolean change(Role role, String node) throws Exception;

    /**
     * Changes the leader's member list and prints the result.
     *
     * @param role this project's role as found
     * @throws Exception when the change is refused or cannot be written
     */
    @Override
    final void apply(Role role) throws Exception {
        boolean changed = change(role, member);
        Set<String> members = role.location().openCoordinationStore().membershipProjection().members();
        runtime.terminal().stdout("ROLE=shared");
        runtime.terminal().stdout("MEMBER_NODE_ID=" + member);
        runtime.terminal().stdout("CHANGED=" + changed);
        runtime.terminal().stdout("MEMBERS=" + members.size());
    }

    /**
     * The leader reads its member list per request, so its runtime need not start again.
     *
     * @return {@code false}
     */
    @Override
    final boolean needsRuntimeRestart() {
        return false;
    }

    // endregion
}
