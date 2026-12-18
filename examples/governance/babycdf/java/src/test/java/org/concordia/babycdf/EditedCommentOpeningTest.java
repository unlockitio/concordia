// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EditedCommentOpeningTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ISSUE = "https://api.github.com/repos/" + SourceEvidenceCollector.REPO + "/issues/197";

    private static String comment(long id, String body, String login, long actor, boolean edited) throws Exception {
        var node = JSON.createObjectNode().put("id", id).put("node_id", "IC_" + id).put("body", body)
                .put("issue_url", ISSUE)
                .put("html_url", "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/197#issuecomment-" + id)
                .put("created_at", "2026-04-01T00:00:00Z")
                .put("updated_at", edited ? "2026-04-02T00:00:00Z" : "2026-04-01T00:00:00Z");
        node.putObject("user").put("login", login).put("type", login.endsWith("[bot]") ? "Bot" : "User").put("id", actor);
        return JSON.writeValueAsString(node);
    }

    private static HistoricalDecisionInputs.Capture merged(String comments, JsonNode edits) throws Exception {
        return new HistoricalDecisionInputs.Capture(JSON.readTree("{\"number\":197,\"state\":\"closed\","
                + "\"merged_at\":\"2026-05-01T00:00:00Z\",\"head\":{\"sha\":\"" + "a".repeat(40) + "\"}}"),
                JSON.readTree("[]"), JSON.readTree(comments), true, edits);
    }

    private static JsonNode history(long id, String... bodies) {
        var edits = JSON.createObjectNode();
        var entry = edits.putObject(Long.toString(id)).put("complete", true);
        var array = entry.putArray("bodies");
        for (var body : bodies) array.add(body);
        return edits;
    }

    @Test void editedHumanCommentWithCleanCompleteHistoryRoutesHistorical() throws Exception {
        var selection = OpeningPolicySelection.classify(197, merged("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]",
                history(5, "LGTM, merged", "LGTM")));
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, selection.route());
        assertEquals(SourceObservation.hash(history(5, "LGTM, merged", "LGTM").toString()), selection.proof().editsDigest());
    }

    @Test void historicalProofBindsTheEditEvidence() throws Exception {
        String comments = "[" + comment(5, "LGTM, merged", "alice", 7, true) + "]";
        var one = OpeningPolicySelection.classify(197, merged(comments, history(5, "LGTM, merged", "LGTM")));
        var other = OpeningPolicySelection.classify(197, merged(comments, history(5, "LGTM, merged", "ok")));
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, other.route());
        assertFalse(one.proof().matches(other.proof()));
    }

    @Test void voteCommandInAnEarlierRevisionWaits() throws Exception {
        var selection = OpeningPolicySelection.classify(197, merged("[" + comment(5, "never mind", "alice", 7, true) + "]",
                history(5, "never mind", "/vote")));
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("edited_vote_evidence", selection.reason());
        for (String heading : new String[]{"## Vote created (#197)", "## Vote closed (#197) **passed**"})
            assertEquals("edited_vote_evidence", OpeningPolicySelection.classify(197, merged(
                    "[" + comment(5, "gone", "alice", 7, true) + "]", history(5, "gone", heading))).reason());
    }

    @Test void currentlyEditedVoteCommandWaits() throws Exception {
        assertEquals("edited_vote_evidence", OpeningPolicySelection.classify(197, merged(
                "[" + comment(5, "/vote", "alice", 7, true) + "]", history(5, "/vote", "hello"))).reason());
    }

    @Test void incompleteMissingOrInconsistentHistoryWaits() throws Exception {
        String comments = "[" + comment(5, "LGTM, merged", "alice", 7, true) + "]";
        var incomplete = JSON.createObjectNode();
        incomplete.putObject("5").put("complete", false);
        assertEquals("edit_history_unavailable", OpeningPolicySelection.classify(197, merged(comments, incomplete)).reason());
        assertEquals("edit_history_unavailable", OpeningPolicySelection.classify(197, merged(comments, null)).reason());
        assertEquals("edit_history_unavailable", OpeningPolicySelection.classify(197, merged(comments, JSON.createObjectNode())).reason());
        assertEquals("edit_history_inconsistent", OpeningPolicySelection.classify(197, merged(comments, history(5, "other", "LGTM"))).reason());
        assertEquals("edit_history_inconsistent", OpeningPolicySelection.classify(197, merged(comments, history(5, "LGTM, merged"))).reason());
    }

    @Test void editedGitVoteBotCommentWaitsEvenWithCleanHistory() throws Exception {
        var selection = OpeningPolicySelection.classify(197, merged("[" + comment(5, "hello", "git-vote[bot]", 106591916L, true) + "]",
                history(5, "hello", "hi")));
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route());
        assertEquals("edited_gitvote_comment", selection.reason());
    }

    @Test void uneditedMatrixIsUnchanged() throws Exception {
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, OpeningPolicySelection.classify(197,
                merged("[" + comment(5, "LGTM", "alice", 7, false) + "]", null)).route());
        assertEquals(OpeningPolicySelection.Route.WAIT, OpeningPolicySelection.classify(197,
                merged("[" + comment(5, "/vote", "alice", 7, false) + "]", null)).route());
        var open = new HistoricalDecisionInputs.Capture(JSON.readTree("{\"number\":197,\"state\":\"open\",\"merged_at\":null}"),
                JSON.readTree("[]"), JSON.readTree("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]"), true,
                history(5, "LGTM, merged", "LGTM"));
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, OpeningPolicySelection.classify(197, open).route());
        var closed = new HistoricalDecisionInputs.Capture(JSON.readTree("{\"number\":197,\"state\":\"closed\",\"merged_at\":null}"),
                JSON.readTree("[]"), JSON.readTree("[]"), true, null);
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, OpeningPolicySelection.classify(197, closed).route());
        assertEquals(OpeningPolicySelection.Route.WAIT, OpeningPolicySelection.classify(197,
                new HistoricalDecisionInputs.Capture(merged("[]", null).proposal(), JSON.readTree("[]"), JSON.readTree("[]"), false, null)).route());
    }

    private record Page(String cursor, boolean more, List<String> bodies, long total, boolean createdEdit, boolean deleted) {
        Page(String cursor, boolean more, List<String> bodies, long total) { this(cursor, more, bodies, total, true, false); }
    }

    private static CommentEditHistory.Transport graphql(List<String> requests, Map<String, Page> pages) {
        return request -> {
            var parsed = JSON.readTree(request);
            requests.add(parsed.path("variables").path("after").asText("FIRST"));
            var page = pages.get(parsed.path("variables").path("after").isNull() ? "FIRST" : parsed.path("variables").path("after").asText());
            if (page == null) throw new java.io.IOException("unexpected cursor");
            var root = JSON.createObjectNode();
            var node = root.putObject("data").putObject("node").put("__typename", "IssueComment").put("databaseId", 5)
                    .put("includesCreatedEdit", page.createdEdit());
            var edits = node.putObject("userContentEdits").put("totalCount", page.total());
            edits.putObject("pageInfo").put("hasNextPage", page.more()).put("endCursor", page.cursor());
            var nodes = edits.putArray("nodes");
            for (var body : page.bodies()) {
                var edit = nodes.addObject().put("diff", body);
                if (page.deleted()) edit.put("deletedAt", "2026-04-03T00:00:00Z"); else edit.putNull("deletedAt");
            }
            return JSON.writeValueAsBytes(root);
        };
    }

    @Test void paginatedHistoryIsFetchedToTheEnd() throws Exception {
        var requests = new ArrayList<String>();
        var history = new CommentEditHistory(graphql(requests, Map.of(
                "FIRST", new Page("c1", true, List.of("LGTM, merged", "LGTM!"), 3),
                "c1", new Page("c2", false, List.of("LGTM"), 3))));
        var edits = history.capture(JSON.readTree("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]"));
        assertEquals(List.of("FIRST", "c1"), requests);
        assertTrue(edits.path("5").path("complete").asBoolean());
        assertEquals(3, edits.path("5").path("bodies").size());
        assertTrue(CommentEditHistory.retrieved(edits));
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, OpeningPolicySelection.classify(197,
                merged("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]", edits)).route());
    }

    @Test void shortOrFailedHistoryIsIncomplete() throws Exception {
        var comments = JSON.readTree("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]");
        var shortHistory = new CommentEditHistory(graphql(new ArrayList<>(), Map.of(
                "FIRST", new Page("c1", false, List.of("LGTM, merged"), 2)))).capture(comments);
        assertFalse(shortHistory.path("5").path("complete").asBoolean());
        var failed = new CommentEditHistory(request -> { throw new java.io.IOException("down"); }).capture(comments);
        assertFalse(failed.path("5").path("complete").asBoolean());
        assertFalse(CommentEditHistory.retrieved(failed));
        var errors = new CommentEditHistory(request -> "{\"errors\":[{\"message\":\"x\"}]}".getBytes(StandardCharsets.UTF_8)).capture(comments);
        assertFalse(CommentEditHistory.retrieved(errors));
        var noTransport = new CommentEditHistory(null).capture(comments);
        assertFalse(noTransport.path("5").path("complete").asBoolean());
        assertEquals(OpeningPolicySelection.Route.WAIT, OpeningPolicySelection.classify(197, merged(comments.toString(), failed)).route());
        assertEquals(0, new CommentEditHistory(request -> { throw new AssertionError("unedited comments need no history"); })
                .capture(JSON.readTree("[" + comment(5, "LGTM", "alice", 7, false) + "]")).size());
    }

    private static SourceEvidenceCollector collector(String comments) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String body = uri.getPath().contains("/pulls/")
                    ? "{\"number\":197,\"state\":\"closed\",\"merged_at\":\"2026-05-01T00:00:00Z\",\"head\":{\"sha\":\"" + "a".repeat(40) + "\"}}"
                    : uri.getPath().endsWith("comments") ? comments : "[]";
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, java.time.Clock.fixed(java.time.Instant.parse("2026-11-23T00:00:00Z"), java.time.ZoneOffset.UTC)));
    }

    @Test void captureCallersUseTheSameEditEvidence() throws Exception {
        String comments = "[" + comment(5, "LGTM, merged", "alice", 7, true) + "]";
        var clean = collector(comments);
        clean.editHistory(new CommentEditHistory(graphql(new ArrayList<>(), Map.of(
                "FIRST", new Page("c1", false, List.of("LGTM, merged", "LGTM"), 2)))));
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, new OpeningPolicySelection(clean.openingSource(), null).selectCaptured(197).route());
        var historical = clean.historicalCapture(197);
        assertTrue(historical.complete());
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, OpeningPolicySelection.classify(197, historical).route());

        var failing = collector(comments);
        failing.editHistory(new CommentEditHistory(request -> { throw new java.io.IOException("down"); }));
        assertThrows(java.io.IOException.class, () -> new OpeningPolicySelection(failing.openingSource(), null).selectCaptured(197));
        assertEquals("opening_capture_unavailable", new OpeningPolicySelection(failing.openingSource(), null).select(197).reason());
        assertFalse(failing.historicalCapture(197).complete());
    }

    @Test void historicalCaptureWithAnIncompleteEditHistoryIsIncomplete() throws Exception {
        String comments = "[" + comment(5, "LGTM, merged", "alice", 7, true) + "]";
        var shapes = new java.util.LinkedHashMap<String, CommentEditHistory>();
        shapes.put("null transport", new CommentEditHistory(null));
        shapes.put("deleted revision", new CommentEditHistory(graphql(new ArrayList<>(), Map.of(
                "FIRST", new Page("c1", false, List.of("LGTM, merged", "LGTM"), 2, true, true)))));
        shapes.put("retention bound", new CommentEditHistory(graphql(new ArrayList<>(), Map.of(
                "FIRST", new Page("c1", false, List.of("LGTM, merged", "LGTM"), 100)))));
        shapes.put("no created edit", new CommentEditHistory(graphql(new ArrayList<>(), Map.of(
                "FIRST", new Page("c1", false, List.of("LGTM, merged", "LGTM"), 2, false, false)))));
        for (var shape : shapes.entrySet()) {
            var collector = collector(comments);
            collector.editHistory(shape.getValue());
            var capture = collector.historicalCapture(197);
            assertFalse(capture.complete(), shape.getKey());
            assertEquals("incomplete_capture", OpeningPolicySelection.classify(197, capture).reason(), shape.getKey());
            assertEquals("incomplete_capture", HistoricalDecisionInputs.classify(capture, java.time.Instant.parse("2026-11-23T00:00:00Z"))
                    .skipped().orElseThrow().reason(), shape.getKey());
            assertEquals(OpeningPolicySelection.Route.WAIT,
                    new OpeningPolicySelection(collector.openingSource(), null).select(197).route(), shape.getKey());
        }
    }

    @Test void decisionClassifierRefusesEditedCommentsWithoutCompleteHistory() throws Exception {
        var base = HistoricalDecisionLedgerTest.mergedCapture(184);
        var observed = java.time.Instant.parse("2026-11-23T00:00:00Z");
        var comments = JSON.readTree("[" + comment(5, "LGTM, merged", "alice", 7, true) + "]");
        var incomplete = JSON.createObjectNode();
        incomplete.putObject("5").put("complete", false);
        for (JsonNode edits : new JsonNode[]{null, JSON.createObjectNode(), incomplete}) {
            var capture = new HistoricalDecisionInputs.Capture(base.proposal(), base.events(), comments, true, edits);
            assertEquals("edit_history_unavailable", HistoricalDecisionInputs.classify(capture, observed).skipped().orElseThrow().reason());
            assertEquals(CatalogueLifecycle.Route.WAIT, CatalogueLifecycle.classify(capture, observed, false).route());
            assertFalse(new HistoricalPolicySelection(number -> capture).select(184, "proposal", observed).historical());
        }
        var clean = new HistoricalDecisionInputs.Capture(base.proposal(), base.events(), comments, true, history(5, "LGTM, merged", "LGTM"));
        assertTrue(HistoricalDecisionInputs.classify(clean, observed).evidence().isPresent());
    }
}
