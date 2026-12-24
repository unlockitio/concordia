package org.concordia.babycdf;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Public canton-dev-fund GitVote shapes (#91, #270); command ids and unspecified timestamps are synthetic. */
class OpeningActiveVoteTest {
    static final String CANCELLED = "## Vote cancelled\n\n@hythloda has cancelled the vote in progress in this pull request.";
    static final String DID_NOT_PASS = "## Vote closed\n\nThe vote **did not pass**.\n\n"
            + "In favor: `0.00%` · Against: `0.00%` · Passing threshold: `51%`";

    final OpeningReopenRevoteTest f = new OpeningReopenRevoteTest();

    void pr91() {
        f.number = 91;
        f.command(6881230000L, "2026-11-20T10:00:00Z");
        f.created(6881232025L, "2026-11-20T10:00:04Z");
        f.closed(7379628061L, CANCELLED, "2026-12-03T13:18:50Z");
    }

    void pr270() {
        f.number = 270;
        f.command(6645800000L, "2026-11-01T10:00:00Z");
        f.created(6645808910L, "2026-11-01T10:00:04Z");
        f.closed(7100000000L, DID_NOT_PASS, "2026-11-22T10:00:08Z");
        f.command(7263060000L, "2026-11-28T10:00:00Z");
        f.created(7263065022L, "2026-11-28T10:00:04Z");
        f.closed(7895085721L, DID_NOT_PASS, "2026-12-19T10:00:08Z");
    }

    @Test void openWithActiveVoteOpensBallot() {
        f.number = 91;
        f.command(6881230000L, "2026-11-20T10:00:00Z");
        f.created(6881232025L, "2026-11-20T10:00:04Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(0L, selection.revoteCreation());
    }

    @Test void openWhoseLatestVoteFailedDoesNotOpen() {
        pr270();
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, selection.route());
        assertEquals("open_vote_closed", selection.reason());
    }

    @Test void openWhoseLatestVotePassedDoesNotOpen() {
        f.number = 270;
        f.command(6645800000L, "2026-11-01T10:00:00Z");
        f.created(6645808910L, "2026-11-01T10:00:04Z");
        f.closed(7100000000L, OpeningReopenRevoteTest.PASSED, "2026-11-22T10:00:08Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, selection.route());
        assertEquals("open_vote_closed", selection.reason());
    }

    @Test void openWhoseLatestVoteWasCancelledDoesNotOpen() {
        pr91();
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, selection.route());
        assertEquals("open_vote_cancelled", selection.reason());
    }

    @Test void cancellationBodyIsNotAVoteCommand() {
        assertFalse(SourceEvidence.voteCommand(CANCELLED));
    }

    @Test void newVoteAfterFailedVotesOpensRevote() {
        pr270();
        f.command(7900000000L, "2026-12-20T10:00:00Z");
        f.created(7900000100L, "2026-12-20T10:00:04Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(7900000100L, selection.revoteCreation());
    }

    @Test void newVoteAfterCancellationOpensRevote() {
        pr91();
        f.command(7400000000L, "2026-12-04T10:00:00Z");
        f.created(7400000100L, "2026-12-04T10:00:04Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(7400000100L, selection.revoteCreation());
    }

    @Test void mergedRoutesAreUnchanged() {
        pr270();
        assertEquals(OpeningPolicySelection.Route.BALLOT, f.classify("closed", "2026-12-20T00:00:00Z").route());
        var cancelled = new OpeningActiveVoteTest();
        cancelled.pr91();
        assertEquals(OpeningPolicySelection.Route.BALLOT, cancelled.f.classify("closed", "2026-12-04T00:00:00Z").route());
        var absent = new OpeningActiveVoteTest();
        absent.f.number = 91;
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, absent.f.classify("closed", "2026-12-04T00:00:00Z").route());
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, absent.f.classify("open", null).route());
        assertEquals("open_without_gitvote", absent.f.classify("open", null).reason());
        assertEquals("closed_unmerged", absent.f.classify("closed", null).reason());
    }

    @Test void untrustedCancellationWaits() {
        pr91();
        ((ObjectNode) f.comments.get(2).path("user")).put("id", 51727488L);
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("untrusted_gitvote", selection.reason());
    }

    @Test void spoofedCancellationLoginWaits() {
        pr91();
        ((ObjectNode) f.comments.get(2).path("user")).put("login", "hythloda").put("type", "User");
        assertEquals("untrusted_gitvote", f.classify("open", null).reason());
    }

    @Test void editedCancellationWaits() {
        pr91();
        ((ObjectNode) f.comments.get(2)).put("updated_at", "2026-12-03T13:20:00Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("edited_gitvote_comment", selection.reason());
    }

    @Test void cancellationAfterClosureWaits() {
        pr270();
        f.closed(7900000000L, CANCELLED, "2026-12-20T10:00:00Z");
        assertEquals("incoherent_vote_interval", f.classify("open", null).reason());
    }

    @Test void twoCancellationsInOneIntervalWait() {
        pr91();
        f.closed(7379628062L, CANCELLED, "2026-12-03T13:19:00Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("incoherent_vote_interval", selection.reason());
    }

    @Test void cancellationBetweenCommandAndCreationWaits() {
        f.number = 91;
        f.command(6881230000L, "2026-11-20T10:00:00Z");
        f.closed(6881231000L, CANCELLED, "2026-11-20T10:00:02Z");
        f.created(6881232025L, "2026-11-20T10:00:04Z");
        var selection = f.classify("open", null);
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("incoherent_vote_interval", selection.reason());
    }

    @Test void timestampTieIsOrderedById() {
        f.number = 91;
        f.command(6881230000L, "2026-11-20T10:00:00Z");
        f.created(6881232025L, "2026-11-20T10:00:04Z");
        f.closed(7379628061L, CANCELLED, "2026-11-20T10:00:04Z");
        assertEquals("open_vote_cancelled", f.classify("open", null).reason());
        var reversed = new OpeningActiveVoteTest();
        reversed.f.number = 91;
        reversed.f.command(6881230000L, "2026-11-20T10:00:00Z");
        reversed.f.created(7379628061L, "2026-11-20T10:00:04Z");
        reversed.f.closed(6881232025L, CANCELLED, "2026-11-20T10:00:04Z");
        assertEquals("incoherent_vote_interval", reversed.f.classify("open", null).reason());
    }

    @Test void mergedCancelledThenCreationOpensRevoteBallot() {
        pr91();
        f.command(7400000000L, "2026-12-04T10:00:00Z");
        f.created(7400000100L, "2026-12-04T10:00:04Z");
        var selection = f.classify("closed", "2026-12-05T00:00:00Z");
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(7400000100L, selection.revoteCreation());
    }

    @Test void mergedFailedThenFinalClosureKeepsRevoteIdentity() {
        f.issue453Intervals();
        f.closed(7400000000L, OpeningReopenRevoteTest.PASSED, "2026-12-18T00:00:00Z");
        var selection = f.classify("closed", "2026-12-18T12:00:00Z");
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(7322010821L, selection.revoteCreation());
    }

    @Test void cancellationWithoutCreationWaits() {
        f.number = 91;
        f.command(6881230000L, "2026-11-20T10:00:00Z");
        f.closed(7379628061L, CANCELLED, "2026-12-03T13:18:50Z");
        assertEquals(OpeningPolicySelection.Route.WAIT, f.classify("open", null).route());
    }
}
