package org.synesis.link.candidate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Bounded compatibility filtering and deterministic pair ranking.
 *
 * <p>A pair is compatible when neither side is a relay and both addresses are of the same family.
 */
public final class CandidatePairs {

    // region Constants

    /**
     * Ranks pairs by combined priority, then by local candidate type, then by identifier, so the order is total.
     */
    private static final Comparator<CandidatePair> RANKING = Comparator.comparingLong((CandidatePair pair) -> (long) pair.local().priority() + pair.remote().priority())
            .thenComparingInt(pair -> pair.local().type().ordinal())
            .thenComparing(CandidatePair::identifier);

    // endregion

    // region Constructors

    /**
     * Not instantiable: the class holds static operations.
     */
    private CandidatePairs() {
    }

    // endregion

    // region Public methods

    /**
     * Pairs each remote endpoint, in the order given, with the first local candidate of its address family, and
     * leaves out a remote endpoint this machine has no address of the family for.
     *
     * <p>This is the pairing for a dial from one wildcard-bound socket, where the local candidate names the family and
     * does not select a route: a pair per local address would attempt the same destination repeatedly and crowd
     * other destinations out of a bounded race.
     *
     * @param local  local candidates
     * @param remote remote endpoints in the order to try them
     * @return at most one pair per remote endpoint, in the order of {@code remote}
     */
    public static List<CandidatePair> onePerRemote(List<Candidate> local, List<Candidate> remote) {
        var pairs = new ArrayList<CandidatePair>();
        for (var right : remote) {
            local.stream()
                    .filter(left -> left.type() != CandidateType.RELAY && sameFamily(left, right))
                    .findFirst()
                    .ifPresent(left -> pairs.add(new CandidatePair(left, right)));
        }
        return List.copyOf(pairs);
    }

    /**
     * Generates only same-family non-relay pairs and ranks them deterministically.
     *
     * @param local   local candidates
     * @param remote  remote descriptor candidates
     * @param maximum maximum retained pairs
     * @return stable ranked compatible pairs
     * @throws IllegalArgumentException when {@code maximum} is not positive
     */
    public static List<CandidatePair> generate(List<Candidate> local, List<Candidate> remote, int maximum) {
        if (maximum < 1) {
            throw new IllegalArgumentException("maximum pairs must be positive");
        }

        var pairs = new ArrayList<CandidatePair>();
        for (var left : local) {
            for (var right : remote) {
                if (left.type() != CandidateType.RELAY && right.type() != CandidateType.RELAY && sameFamily(left, right)) {
                    pairs.add(new CandidatePair(left, right));
                }
            }
        }
        pairs.sort(RANKING);
        return List.copyOf(pairs.subList(0, Math.min(maximum, pairs.size())));
    }

    // endregion

    // region Private helpers

    /**
     * Returns whether two candidates have addresses of the same family.
     *
     * @param left  one candidate
     * @param right the other candidate
     * @return whether both are IPv4 or both are IPv6
     */
    private static boolean sameFamily(Candidate left, Candidate right) {
        return left.address().getAddress().length == right.address().getAddress().length;
    }

    // endregion
}
