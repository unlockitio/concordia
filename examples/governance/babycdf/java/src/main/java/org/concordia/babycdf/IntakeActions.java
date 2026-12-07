// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.Objects;

/**
 * Sequences the opener microservice's two independent actions in one bounded cycle.
 *
 * <p>Action 1 catalogues and opens topics under the existing conditions and is independent of
 * delegation. Action 2 registers missing delegated votes on existing open topics only when a valid
 * persistent delegation is present.
 *
 * <p>The actions are isolated in both directions: a missing or expired delegation, or any Action 2
 * failure, must not starve cataloguing or opening, and an Action 1 failure must not prevent vote
 * registration on topics that are already open. Execution is sequential on purpose; no threading
 * framework is introduced.
 */
public final class IntakeActions {
    @FunctionalInterface public interface Catalogue { String cycle() throws IOException; }
    @FunctionalInterface public interface Votes { DelegatedVoteScanner.Result cycle() throws IOException; }
    public record Cycle(String catalogue, String catalogueFailure, String votes, String votesFailure,
                        String votesVisibility,Throwable catalogueCause) {
        public Cycle(String catalogue, String catalogueFailure, String votes, String votesFailure) {
            this(catalogue, catalogueFailure, votes, votesFailure, null, null);
        }
        public Cycle(String catalogue, String catalogueFailure, String votes, String votesFailure,String votesVisibility) {
            this(catalogue, catalogueFailure, votes, votesFailure, votesVisibility, null);
        }
        public boolean catalogueFailed() { return catalogueFailure != null; }
        public boolean votesFailed() { return votesFailure != null; }
        public String summary() {
            return "catalogue=" + (catalogueFailed() ? "paused:" + catalogueFailure : catalogue)
                    + " " + (votesFailed() ? "votes=paused:" + votesFailure : votes);
        }
    }
    private final Catalogue catalogue;
    private final Votes votes;

    public IntakeActions(Catalogue catalogue, Votes votes) {
        this.catalogue = Objects.requireNonNull(catalogue);
        this.votes = Objects.requireNonNull(votes);
    }

    /** Runs both actions, isolating each failure so neither can starve the other. */
    public Cycle cycle() {
        String catalogueResult = null, catalogueFailure = null;
        Throwable catalogueCause=null;
        try { catalogueResult = catalogue.cycle(); }
        catch (IOException | RuntimeException failure) { catalogueFailure = describe(failure); catalogueCause=failure; }
        String votesResult = null, votesFailure = null, votesVisibility = null;
        try {
            var result = votes.cycle();
            votesResult = result.summary();
            votesVisibility = result.visibility();
        }
        catch (IOException | RuntimeException failure) { votesFailure = describe(failure); }
        return new Cycle(catalogueResult, catalogueFailure, votesResult, votesFailure, votesVisibility,catalogueCause);
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
