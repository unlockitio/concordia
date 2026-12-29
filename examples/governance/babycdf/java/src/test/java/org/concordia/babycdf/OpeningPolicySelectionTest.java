package org.concordia.babycdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OpeningPolicySelectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private HistoricalDecisionInputs.Capture capture(String state, String merged, String comments,
                                                     boolean complete) throws Exception {
        return new HistoricalDecisionInputs.Capture(JSON.readTree("{\"number\":197,\"state\":\""
                + state + "\",\"merged_at\":" + merged + ",\"head\":{\"sha\":\""
                + "a".repeat(40) + "\"}}"), JSON.readTree("[]"), JSON.readTree(comments), complete, null);
    }

    private String vote(String heading, long actor, String subject) {
        return "[{\"id\":6,\"body\":\"/vote\",\"issue_url\":\"https://api.github.com/repos/" + SourceEvidenceCollector.REPO + "/issues/197\",\"created_at\":\"2026-04-01T00:00:00Z\",\"updated_at\":\"2026-04-01T00:00:00Z\"},{\"id\":7,\"body\":\"## Vote " + heading + " (#197)\","
                + "\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":" + actor + "},"
                + "\"created_at\":\"2026-04-01T00:00:00Z\",\"updated_at\":\"2026-04-01T00:00:00Z\","
                + "\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + subject + "#issuecomment-7\","
                + "\"issue_url\":\"https://api.github.com/repos/" + SourceEvidenceCollector.REPO
                + "/issues/" + subject + "\"}]";
    }

    @Test void trustedCreationWithoutClosureSelectsBallotForOpenAndMerged() throws Exception {
        for (String state : new String[]{"open", "closed"}) {
            String merged = state.equals("open") ? "null" : "\"2026-05-01T00:00:00Z\"";
            var selection = OpeningPolicySelection.classify(197,
                    capture(state, merged, vote("created", 106591916L, "197"), true));
            assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
            assertEquals(1, selection.intervals().size());
            var interval = selection.intervals().getFirst();
            assertEquals(7L, interval.creationId());
            org.junit.jupiter.api.Assertions.assertNotNull(interval.createdAt());
            org.junit.jupiter.api.Assertions.assertNull(interval.closedAt());
            org.junit.jupiter.api.Assertions.assertNull(interval.cancelledAt());
        }
    }

    @Test void trustedCancellationIsNotAnActualClosure() throws Exception {
        String creation = vote("created", 106591916L, "197");
        String cancellation = vote("cancelled", 106591916L, "197");
        String comments = creation.substring(0, creation.length()-1) + ","
                + cancellation.substring(cancellation.indexOf("{\"id\":7"))
                        .replace("\"id\":7", "\"id\":8").replace("#issuecomment-7", "#issuecomment-8");
        var selection = OpeningPolicySelection.classify(197, capture("open", "null", comments, true));
        assertEquals("vote_cancelled", selection.reason());
        assertEquals(1, selection.intervals().size());
        var interval = selection.intervals().getFirst();
        assertEquals(7L, interval.creationId());
        org.junit.jupiter.api.Assertions.assertNull(interval.closedAt());
        org.junit.jupiter.api.Assertions.assertNotNull(interval.cancelledAt());
    }

    @Test void aClosedVoteOpensForOpenAndMergedProposals() throws Exception {
        String creation = vote("created", 106591916L, "197");
        String close = vote("closed", 106591916L, "197").replace("Vote closed (#197)", "Vote closed (#197) **passed**");
        String comments = creation.substring(0, creation.length()-1) + ","
                + close.substring(close.indexOf("{\"id\":7")).replace("\"id\":7", "\"id\":8").replace("#issuecomment-7", "#issuecomment-8");
        var selection = OpeningPolicySelection.classify(197, capture("open", "null", comments, true));
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        assertEquals(1, selection.intervals().size());
        var interval = selection.intervals().getFirst();
        assertEquals(7L, interval.creationId());
        org.junit.jupiter.api.Assertions.assertNotNull(interval.closedAt());
        org.junit.jupiter.api.Assertions.assertNull(interval.cancelledAt());
        assertEquals(OpeningPolicySelection.Route.BALLOT, OpeningPolicySelection.classify(197,
                capture("closed", "\"2026-05-01T00:00:00Z\"", comments, true)).route());
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, OpeningPolicySelection.classify(197,
                capture("closed", "null", comments, true)).route());
    }

    @Test void spoofedWrongSubjectEditedAndDuplicateEvidenceWaits() throws Exception {
        String trusted = vote("created", 106591916L, "197");
        for (String comments : new String[]{vote("created", 1, "197"),
                vote("created", 106591916L, "198"),
                trusted.replace("\"updated_at\":\"2026-04-01", "\"updated_at\":\"2026-04-02"),
                trusted.substring(0, trusted.length() - 1) + "," + trusted.substring(1)}) {
            assertEquals(OpeningPolicySelection.Route.WAIT, OpeningPolicySelection.classify(197,
                    capture("closed", "\"2026-05-01T00:00:00Z\"", comments, true)).route());
        }
    }

    @Test void changedCaptureCannotReuseAnOpeningProof() throws Exception {
        var before = OpeningPolicySelection.classify(197,
                capture("closed", "\"2026-04-01T00:00:00Z\"", "[]", true));
        var after = OpeningPolicySelection.classify(197,
                capture("closed", "\"2026-05-01T00:00:00Z\"", "[]", true));
        assertFalse(before.proof().matches(after.proof()));
    }

    @Test void gitVoteCommentUrlMustMatchRepositorySubjectAndIdentity() throws Exception {
        String trusted=vote("created",106591916L,"197");
        for(String invalid:new String[]{
                trusted.replace("/pull/197#issuecomment-7","/pull/198#issuecomment-7"),
                trusted.replace("https://github.com/"+SourceEvidenceCollector.REPO,"https://github.com/foreign/repo"),
                trusted.replace("#issuecomment-7","#issuecomment-8"),
                trusted.replace("\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/pull/197#issuecomment-7\",", "")}) {
            assertEquals(OpeningPolicySelection.Route.WAIT,OpeningPolicySelection.classify(197,
                    capture("closed","\"2026-05-01T00:00:00Z\"",invalid,true)).route());
        }
        assertEquals(OpeningPolicySelection.Route.BALLOT,OpeningPolicySelection.classify(197,
                capture("open","null",trusted.replace("/pull/197#issuecomment-7","/issues/197#issuecomment-7"),true)).route());
    }

    @Test void unresolvedVoteCommandNeverProvesGitVoteAbsence() throws Exception {
        String comments="[{\"id\":6,\"body\":\"/vote\",\"issue_url\":\"https://api.github.com/repos/"+SourceEvidenceCollector.REPO+"/issues/197\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/pull/197#issuecomment-6\",\"created_at\":\"2026-04-01T00:00:00Z\",\"updated_at\":\"2026-04-01T00:00:00Z\"}]";
        for(String state:new String[]{"open","closed"}) {
            String merged=state.equals("open")?"null":"\"2026-05-01T00:00:00Z\"";
            assertEquals(OpeningPolicySelection.Route.WAIT,OpeningPolicySelection.classify(197,capture(state,merged,comments,true)).route());
        }
    }

    @Test void completeAbsenceNeverRoutesAnOpenProposalToHistorical() throws Exception {
        assertEquals(OpeningPolicySelection.Route.NO_OPEN,
                OpeningPolicySelection.classify(197, capture("open", "null", "[]", true)).route());
    }

    @Test void historicalOpeningDoesNotDependOnTheDecisionCutoff() throws Exception {
        for (String merged : new String[]{"2026-04-27T23:59:59Z", "2026-04-28T00:00:00Z",
                "2026-04-29T00:00:00Z"}) {
            var selection = OpeningPolicySelection.classify(197,
                    capture("closed", "\"" + merged + "\"", "[]", true));
            assertEquals(OpeningPolicySelection.Route.HISTORICAL, selection.route());
            assertNotNull(selection.proof());
        }
    }

    @Test void closedUnmergedNeverOpens() throws Exception {
        assertEquals(OpeningPolicySelection.Route.NO_OPEN,
                OpeningPolicySelection.classify(197, capture("closed", "null", "[]", true)).route());
    }

    @Test void paginationMustTerminateForBothCommentsAndEvents() throws Exception {
        for (String endpoint : new String[]{"comments", "events"}) {
            for (boolean terminate : new boolean[]{true, false}) {
                var requests = new java.util.ArrayList<String>();
                var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
                    requests.add(uri.toString());
                    String body = uri.getPath().contains("/pulls/")
                            ? "{\"number\":197,\"state\":\"closed\",\"merged_at\":\"2026-05-01T00:00:00Z\",\"head\":{\"sha\":\"" + "a".repeat(40) + "\"}}"
                            : "[]";
                    String next = "";
                    if (uri.getPath().endsWith(endpoint)) {
                        int page = uri.getQuery().contains("page=") && !uri.getQuery().equals("per_page=100")
                                ? Integer.parseInt(uri.getQuery().substring(uri.getQuery().lastIndexOf("page=")+5)) : 1;
                        if (!terminate || page == 1) next = "https://api.github.com" + uri.getPath() + "?page=" + (page+1);
                    }
                    return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"",next,java.util.Map.of());
                },java.time.Clock.fixed(java.time.Instant.parse("2026-11-23T00:00:00Z"),java.time.ZoneOffset.UTC)));
                var selected = OpeningPolicySelection.classify(197,collector.historicalCapture(197));
                assertEquals(terminate ? OpeningPolicySelection.Route.HISTORICAL : OpeningPolicySelection.Route.WAIT,selected.route());
                assertTrue(requests.stream().anyMatch(path -> path.endsWith("?page=2")));
            }
        }
    }

    @Test void partialCaptureCannotProveAbsence() throws Exception {
        assertEquals(OpeningPolicySelection.Route.WAIT,
                OpeningPolicySelection.classify(197,
                        capture("closed", "\"2026-05-01T00:00:00Z\"", "[]", false)).route());
    }
}
