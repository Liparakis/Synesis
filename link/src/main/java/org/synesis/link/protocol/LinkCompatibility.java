package org.synesis.link.protocol;

/**
 * The compatibility number: the one value that decides whether two Synesis builds may talk.
 *
 * <p><b>The rule:</b> raise {@link #CURRENT} whenever any format sent between computers changes,
 * that is the invitation, the answer, the handshake, the application frames, and later the
 * replicated log. Never raise it for anything else, and never derive it from the build string:
 * two builds with different version strings and the same number work together.
 *
 * <p>The number sits where a future build can still read it, whatever else changed: in the first
 * two payload bytes of an invitation and an answer, and in the two bytes after the magic and
 * format byte of the handshake envelope. A build that finds a different number refuses to go on,
 * with an {@link IncompatibleVersionException} before it parses anything else.
 *
 * <p>It stands at 12: logs carry the owner's signed policy decisions ({@code PROJECT_POLICY_SET}, wire code 93, the
 * validation gate, review, the unsandboxed-commands allowance), which a build at 11 cannot even resolve and would
 * refuse the log for (ADR-0104). It was 11 when logs carried the trash entries ({@code WORK_TRASHED}, {@code TRASH_RESTORED},
 * {@code TRASH_EMPTIED}), which a build at 10 would not apply, a takeover's continuation names
 * another computer's lane by its snapshot or base, and trashed commits are served under their
 * trash refs (ADR-0098 step 7). It was 10 when who belongs to a project went into the logs (the
 * membership entries, among them {@code PROJECT_SHARED} and {@code MEMBER_CARD}, which a build at 9
 * would not apply), and every member began dialing every other member's card (ADR-0098 step 6). It
 * was 9 when every computer began
 * merging its own lanes, so logs carry integration entries
 * from every computer and the re-merge entry {@code REMERGE_SNAPSHOT_CREATED}, which a build at 8
 * would not apply (ADR-0098 step 5). It was 8 when every computer began writing its own log, and
 * the replication protocol pulled per log and checked claims between connected computers
 * (ADR-0098 step 4); 7 for code over
 * Link ({@code SCX1}, ADR-0098 step 3), and 6 for the project invitation ({@code SLP1}, ADR-0098
 * "Joining, revised"), where a joiner the owner has not accepted is held without being served,
 * which the build at 5 does not know. It was 5 for the member protocol of the replicated project
 * log and the 512 KiB application-stream payload bound.
 *
 * <p>It started at 4 because the invitation and answer layouts before this rule, which carried no
 * number, were the third generation ({@code SLB3}, {@code SLA3}). Builds from before the rule
 * cannot read the number, so they report a newer link as invalid; that cannot be fixed.
 *
 * @since 1.0
 */
public final class LinkCompatibility {

    /** The compatibility number of this build. */
    public static final int CURRENT = 12;

    /**
     * Not instantiable: the class holds the number and its mismatch type.
     */
    private LinkCompatibility() {
    }

    /**
     * Two compatibility numbers that differ, and what carried the other one.
     *
     * @param subject {@code invitation}, {@code answer} or {@code connection}
     * @param local   this build's number
     * @param remote  the other side's number
     */
    public record Mismatch(String subject, int local, int remote) implements java.io.Serializable {

        /**
         * Returns the plain sentence for the person: both numbers, who is older, what to do.
         *
         * @return a message safe to show as is
         */
        public String message() {
            var origin = subject.equals("connection") ? "The other computer runs a different Synesis version" : "This " + subject + " comes from a different Synesis version";
            var numbers = " (compatibility " + remote + "; this computer has " + local + "). ";
            var then = switch (subject) {
                case "invitation" -> "ask for a new invitation.";
                case "answer" -> "create a new invitation.";
                default -> "try again.";
            };
            return origin + numbers + (remote > local
                    ? "This computer is older: update Synesis on this computer, then " + then
                    : "The other computer is older: ask its owner to update Synesis, then " + then);
        }
    }
}
