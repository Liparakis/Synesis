package org.synesis.cli.command.coordination;


import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.synesis.cli.bootstrap.CliRuntime;
import org.synesis.cli.command.CoordinationCliSupport;
import org.synesis.cli.exit.ExitCodes;
import org.synesis.coordination.persistence.PredictionEventStore;
import org.synesis.coordination.persistence.ReplicationSettings;
import org.synesis.coordination.replication.LeaderReplication;
import org.synesis.coordination.replication.ReplicationJournal;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Inspects durable coordination state without mutating it.
 */
@Command(name = "status", description = "Inspect durable coordination state.", mixinStandardHelpOptions = true)
public final class CoordinationStatusCommand implements Callable<Integer> {

    // region Fields

    /**
     * The composed CLI runtime.
     */
    private final CliRuntime runtime;

    /**
     * Initialized project directory.
     */
    @Option(names = "--project", description = "Initialized project directory.")
    private Path project;

    /**
     * Coordinator state directory.
     */
    @Option(names = "--data", description = "Coordinator state directory.")
    private Path data;

    // endregion

    // region Constructors

    /**
     * Creates a status command.
     *
     * @param runtime composed CLI runtime
     */
    public CoordinationStatusCommand(CliRuntime runtime) {
        this.runtime = runtime;
    }

    // endregion

    // region Public methods

    /**
     * Prints the current sequence and projections.
     *
     * @return stable process exit code
     */
    @Override
    public Integer call() {
        try {
            var location = CoordinationCliSupport.project(runtime, project);
            var projectData = CoordinationCliSupport.data(location, data);
            var replication = ReplicationSettings.read(projectData);
            var store = new PredictionEventStore(projectData, location.projectId());
            runtime.terminal().stdout("COORDINATION_STATUS=PASS");
            runtime.terminal().stdout("PROJECT_ID=" + location.projectId());
            runtime.terminal().stdout("PROJECT_SEQUENCE=" + store.headSequence());
            runtime.terminal().stdout("PREDICTIONS=" + store.projection().snapshot().size());
            runtime.terminal().stdout("TASKS=" + store.coordinationProjection().tasks().size());
            runtime.terminal().stdout("OWNERSHIPS=" + store.coordinationProjection().ownerships().size());
            // Entries of other computers that counted for nothing, or wait for what they name (ADR-0098 step 4).
            store.logHeads().forEach((log, head) -> {
                if (!log.equals(PredictionEventStore.OWN_LOG)) {
                    runtime.terminal().stdout("LOG_COPY=" + log + " " + head);
                }
            });
            for (String problem : store.problems()) {
                runtime.terminal().stdout("LOG_PROBLEM=" + problem);
            }
            replication.ifPresent(settings -> {
                runtime.terminal().stdout("REPLICATION_ROLE=" + (settings.shared() ? "shared" : settings.isMember() ? "member" : "leader"));
                if (settings.shared()) {
                    // Who belongs is in the logs (ADR-0098 step 6); the running server only says how each is connected.
                    var membership = store.membershipProjection();
                    membership.owner().ifPresent(owner -> runtime.terminal().stdout("REPLICATION_OWNER=" + owner));
                    runtime.terminal().stdout("REPLICATION_RECOVERY_KEY=" + (membership.recoveryPublicKey().length > 0 ? "SET" : "NONE"));
                    var recorded = LeaderReplication.recordedMembers(projectData);
                    String self = selfNode(location);
                    membership.members().stream().sorted().forEach(node -> runtime.terminal().stdout("REPLICATION_MEMBER=" + node + " "
                            + (node.equals(self) ? "STATE=THIS_COMPUTER" : recorded.map(members -> connection(members.get(node)))
                                    .orElse("STATE=NO_COORDINATION_SERVER"))));
                    membership.openRequests().forEach(request -> runtime.terminal().stdout("JOIN_REQUEST=" + request.joinerNodeId()
                            + " inviter=" + request.inviterNodeId()));
                } else if (settings.isMember()) {
                    runtime.terminal().stdout("REPLICATION_LEADER=" + settings.leaderNodeId());
                    // The shared side records its connection to the leader a step-5 member file still names (ADR-0098 step 6).
                    runtime.terminal().stdout("REPLICATION_STATE=" + LeaderReplication.recordedMembers(projectData)
                            .map(members -> members.containsKey(settings.leaderNodeId()) ? members.get(settings.leaderNodeId()).state().name() : "DISCONNECTED")
                            .orElse("NO_COORDINATION_SERVER"));
                } else {
                    // The role file names the members; the running leader server only says how each is connected.
                    var recorded = LeaderReplication.recordedMembers(projectData);
                    settings.members().stream().sorted().forEach(node -> runtime.terminal().stdout("REPLICATION_MEMBER=" + node + " "
                            + recorded.map(members -> connection(members.get(node))).orElse("STATE=NO_COORDINATION_SERVER")));
                }
                // The reason, the time and the details of the last session that ended; more is in replication.log.
                ReplicationJournal.lastDisconnect(projectData)
                        .ifPresent(line -> runtime.terminal().stdout("REPLICATION_LAST_DISCONNECT=" + line));
            });
            return ExitCodes.OK;
        } catch (Exception failure) {
            runtime.terminal().stderr("COORDINATION_ERROR=" + failure.getMessage());
            return ExitCodes.LOCAL_CONFIGURATION;
        }
    }

    // endregion

    // region Helpers

    /**
     * Returns this computer's node ID, or {@code null} when its identity cannot be read.
     */
    private static String selfNode(org.synesis.workspace.application.project.ProjectLocation location) {
        try {
            return location.loadOrCreateIdentity().nodeId();
        } catch (Exception unreadable) {
            return "";
        }
    }

    /**
     * A member the running server has not recorded was named after its last write and has not connected since.
     */
    private static String connection(LeaderReplication.MemberConnection recorded) {
        return recorded == null ? "STATE=DISCONNECTED" : "STATE=" + recorded.state() + " since=" + recorded.since();
    }

    // endregion
}
