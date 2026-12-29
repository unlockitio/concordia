package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OpeningReopenRevoteTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String REPO = SourceEvidenceCollector.REPO;
    static final String SHA = "a".repeat(40);
    static final Instant NOW = Instant.parse("2026-12-19T00:00:00Z");
    static final String FAILED = "## Vote closed\n\nThe vote **did not pass**.\n\nIn favor: `0.00%`\n\n| 0 | 0 | 0 | 5 |\n";
    static final String PASSED = "## Vote closed\n\nThe vote **passed**.\n\nIn favor: `100%`\n\n| 1 | 0 | 0 | 6 |\n"
            + "### Binding votes (1)\n| User | Vote | Time |\n| --- | --- | --- |\n| @h1 | In favor | now |";

    final ArrayNode comments = JSON.createArrayNode();
    final ArrayNode events = JSON.createArrayNode();
    long number = 453;

    void comment(long id, String body, String at, boolean bot) {
        var row = comments.addObject().put("id", id).put("body", body).put("created_at", at).put("updated_at", at);
        row.put("issue_url", "https://api.github.com/repos/" + REPO + "/issues/" + number);
        row.put("html_url", "https://github.com/" + REPO + "/issues/" + number + "#issuecomment-" + id);
        row.putObject("user").put("login", bot ? "git-vote[bot]" : "hythloda").put("type", bot ? "Bot" : "User")
                .put("id", bot ? 106591916L : 51727488L);
    }
    void command(long id, String at) { comment(id, "/vote", at, false); }
    void created(long id, String at) { comment(id, "## Vote created\n\n**@hythloda** has called for a vote on `P` (#" + number + ").", at, true); }
    void closed(long id, String body, String at) { comment(id, body, at, true); }
    void event(long id, String kind, String at, String login, long actor) {
        var row = events.addObject().put("id", id).put("event", kind).put("created_at", at);
        row.putObject("actor").put("login", login).put("id", actor).put("type", login.endsWith("[bot]") ? "Bot" : "User");
    }
    void botClose(long id, String at) { event(id, "closed", at, "github-actions[bot]", 41898282L); }
    void reopen(long id, String at) { event(id, "reopened", at, "hythloda", 51727488L); }

    void issue453Intervals() {
        command(6220310834L, "2026-10-16T16:46:31Z");
        created(6220312019L, "2026-10-16T16:46:35Z");
        closed(6690228561L, FAILED, "2026-11-06T16:46:39Z");
        command(6750730539L, "2026-11-09T20:32:10Z");
        created(6750732289L, "2026-11-09T20:32:14Z");
        closed(7291083145L, FAILED, "2026-11-30T20:32:18Z");
        command(7322008469L, "2026-12-01T19:01:07Z");
        created(7322010821L, "2026-12-01T19:01:11Z");
    }

    JsonNode pull(String state, String merged) {
        return JSON.createObjectNode().put("number", number).put("state", state).put("merged_at", merged)
                .put("title", "P").put("body", "proposal body").put("created_at", "2026-01-01T00:00:00Z")
                .put("updated_at", "2026-01-02T00:00:00Z").set("head", JSON.createObjectNode().put("sha", SHA));
    }

    OpeningPolicySelection.Selection classify(String state, String merged) {
        return OpeningPolicySelection.classify(number,
                new HistoricalDecisionInputs.Capture(pull(state, merged), events, comments, true, null));
    }

    @Test void automaticBotCloseThenReopenBeforeVoteFollowsTheMatrix() {
        number = 606;
        botClose(28663203324L, "2026-07-29T13:34:08Z");
        reopen(28664681769L, "2026-07-29T13:58:38Z");
        assertEquals(OpeningPolicySelection.Route.NO_OPEN, classify("open", null).route());
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, classify("closed", "2026-10-30T00:00:00Z").route());
        command(1, "2026-08-01T00:00:00Z");
        created(2, "2026-08-01T00:00:04Z");
        var ballot = classify("open", null);
        assertEquals(OpeningPolicySelection.Route.BALLOT, ballot.route());
        assertEquals(List.of(2L), OpeningActiveVoteTest.creations(ballot));
    }

    @Test void humanLateDeletedOrUnpairedReopenHistoryStillWaits() {
        number = 606;
        event(1, "closed", "2026-07-29T13:34:08Z", "hythloda", 51727488L);
        reopen(2, "2026-07-29T13:58:38Z");
        assertWaits(classify("open", null));

        events.removeAll();
        event(1, "closed", "2026-07-29T13:34:08Z", "github-actions[bot]", 1L);
        reopen(2, "2026-07-29T13:58:38Z");
        assertWaits(classify("open", null));

        events.removeAll();
        reopen(2, "2026-07-29T13:58:38Z");
        assertWaits(classify("open", null));

        events.removeAll();
        botClose(1, "2026-07-29T13:34:08Z");
        assertWaits(classify("open", null));

        events.removeAll();
        botClose(1, "2026-07-29T13:34:08Z");
        reopen(2, "2026-07-29T13:58:38Z");
        event(3, "comment_deleted", "2026-07-29T14:00:00Z", "hythloda", 51727488L);
        assertWaits(classify("open", null));

        events.removeAll();
        botClose(1, "2026-07-29T13:34:08Z");
        reopen(2, "2026-07-29T13:58:38Z");
        ((com.fasterxml.jackson.databind.node.ObjectNode) events.get(0).path("actor")).put("type", "User");
        assertWaits(classify("open", null));
    }

    @Test void reopenCutoffIsTheFirstVoteCreationOrTheMerge() {
        number = 606;
        botClose(1, "2026-10-29T13:34:08Z");
        reopen(2, "2026-10-29T13:58:38Z");
        assertWaits(classify("closed", "2026-10-01T00:00:00Z"));
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, classify("closed", "2026-10-29T13:58:39Z").route());
        assertWaits(classify("closed", "2026-10-29T13:58:38Z"));

        command(10, "2026-10-29T13:00:00Z");
        created(11, "2026-10-29T13:00:04Z");
        assertWaits(classify("open", null));
        comments.removeAll();
        command(10, "2026-10-29T13:58:39Z");
        created(11, "2026-10-29T13:58:40Z");
        assertEquals(OpeningPolicySelection.Route.BALLOT, classify("open", null).route());
    }

    @Test void mergeByTheActionsBotFollowsTheDeciderRule() {
        number = 606;
        event(1, "merged", "2026-10-29T13:34:08Z", "github-actions[bot]", 41898282L);
        botClose(2, "2026-10-29T13:34:08Z");
        assertEquals(OpeningPolicySelection.Route.HISTORICAL, classify("closed", "2026-10-29T13:34:08Z").route());
        var pull = (com.fasterxml.jackson.databind.node.ObjectNode) pull("closed", "2026-10-29T13:34:08Z");
        pull.put("merge_commit_sha", SHA).putObject("merged_by").put("id", 41898282L).put("login", "github-actions[bot]");
        var decided = HistoricalDecisionInputs.classify(new HistoricalDecisionInputs.Capture(pull, events, comments, true, null), NOW);
        assertEquals("decided_by_other", decided.skipped().orElseThrow().reason());
    }

    @Test void everyIntervalIsEligibleWhateverTheEarlierResults() {
        issue453Intervals();
        var selection = classify("open", null);
        assertEquals(OpeningPolicySelection.Route.BALLOT, selection.route());
        var votes = List.of(6220312019L, 6750732289L, 7322010821L);
        assertEquals(votes, OpeningActiveVoteTest.creations(selection));
        closed(7400000000L, PASSED, "2026-12-18T00:00:00Z");
        assertEquals(OpeningPolicySelection.Route.BALLOT, classify("open", null).route());
        assertEquals(votes, OpeningActiveVoteTest.creations(classify("open", null)));
    }

    @Test void aPassedVoteNeverHidesALaterOneButIncoherentIntervalsStillWait() {
        command(1, "2026-10-01T00:00:00Z");
        created(2, "2026-10-01T00:00:04Z");
        closed(3, PASSED, "2026-10-22T00:00:00Z");
        command(4, "2026-11-01T00:00:00Z");
        created(5, "2026-11-01T00:00:04Z");
        assertEquals(List.of(2L, 5L), OpeningActiveVoteTest.creations(classify("open", null)));

        comments.removeAll();
        command(1, "2026-10-01T00:00:00Z");
        created(2, "2026-10-01T00:00:04Z");
        command(4, "2026-11-01T00:00:00Z");
        created(5, "2026-11-01T00:00:04Z");
        assertWaits(classify("open", null));

        comments.removeAll();
        command(1, "2026-10-01T00:00:00Z");
        command(4, "2026-11-01T00:00:00Z");
        created(5, "2026-11-01T00:00:04Z");
        assertWaits(classify("open", null));

        comments.removeAll();
        command(1, "2026-10-01T00:00:00Z");
        created(2, "2026-10-01T00:00:04Z");
        command(4, "2026-10-05T00:00:00Z");
        closed(3, FAILED, "2026-10-22T00:00:00Z");
        created(5, "2026-11-01T00:00:04Z");
        assertWaits(classify("open", null));

        comments.removeAll();
        command(1, "2026-10-01T00:00:00Z");
        created(2, "2026-10-01T00:00:04Z");
        closed(3, FAILED, "2026-10-22T00:00:00Z");
        command(4, "2026-11-01T00:00:00Z");
        created(5, "2026-11-01T00:10:00Z");
        assertWaits(classify("open", null));

        comments.removeAll();
        command(1, "2026-10-01T00:00:00Z");
        created(2, "2026-10-01T00:00:04Z");
        closed(3, FAILED, "2026-10-22T00:00:00Z");
        closed(6, FAILED, "2026-10-23T00:00:00Z");
        assertWaits(classify("open", null));
    }

    @Test void importerUsesTheLastIntervalClosure() {
        issue453Intervals();
        closed(7400000000L, PASSED, "2026-12-18T00:00:00Z");
        var subject = new AttributedVoteInputs.Subject(REPO, number, "proposal", SHA);
        var revote = REPO + "/pull/" + number + "/vote/7322010821";
        var capture = capture(subject, revote);
        assertTrue(capture.complete());
        assertEquals(revote, capture.batch().entries().getFirst().roundId());
        var round = GitVoteTableInputs.extractRound(subject, revote, config(), revote, capture.batch(), capture.comments(), capture.complete());
        assertEquals(AttributedVoteInputs.Routing.PRESENT, round.inputs().routing());
        assertEquals(1, round.inputs().ballots().size());
        assertEquals("7400000000", round.inputs().ballots().getFirst().evidence().commentOrVoteId());

        for (String other : List.of(REPO + "/pull/" + number, REPO + "/pull/" + number + "/vote/6750732289",
                REPO + "/pull/" + number + "/vote/6220312019"))
            assertFalse(capture(subject, other).complete(), other);
        assertTrue(capture(subject, revote + "/retry/" + "b".repeat(64)).complete());

        for (var row : comments) if (row.path("id").asLong() == 7291083145L)
            ((com.fasterxml.jackson.databind.node.ObjectNode) row).put("body", PASSED);
        assertFalse(capture(subject, revote).complete());
    }

    @Test void openLastIntervalCapturesThePendingCreation() {
        issue453Intervals();
        var subject = new AttributedVoteInputs.Subject(REPO, number, "proposal", SHA);
        var revote = REPO + "/pull/" + number + "/vote/7322010821";
        var capture = capture(subject, revote);
        assertTrue(capture.complete());
        var result = (List<?>) capture.batch().entries().getFirst().payload().get("result");
        assertEquals("open", result.getFirst());
        assertEquals(7322010821L, ((Number) result.get(7)).longValue());
    }

    @Test void readyProposalYieldsOneRoundPerVote() throws Exception {
        issue453Intervals();
        assertEquals(List.of(REPO + "/pull/453/vote/6220312019", REPO + "/pull/453/vote/6750732289",
                REPO + "/pull/453/vote/7322010821"), rounds());
        comments.removeAll();
        command(7322008469L, "2026-12-01T19:01:07Z");
        created(7322010821L, "2026-12-01T19:01:11Z");
        assertEquals(List.of(REPO + "/pull/453/vote/7322010821"), rounds());
    }

    List<String> rounds() throws Exception {
        return ready().rounds().stream().map(SourceEvidenceCollector.Ready::roundId).toList();
    }

    SourceEvidenceCollector.VoteCapture capture(AttributedVoteInputs.Subject subject, String round) {
        var issue = new SourceEvidenceCollector.Capture(JSON.createObjectNode().put("body", "proposal")
                .put("updated_at", "2026-01-02T00:00:00Z"), NOW, true, "complete");
        return collector().voteCapture(subject, round, NOW, issue,
                new SourceEvidenceCollector.Capture(comments, NOW, true, "complete"),
                new SourceEvidenceCollector.Capture(events, NOW, true, "complete"));
    }

    SourceEvidenceCollector.Ready ready() throws Exception {
        var collector = collector();
        collector.requireOpeningMatrix();
        return collector.readyProposal(number, NOW).orElseThrow();
    }

    SourceEvidenceCollector collector() {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String path = uri.getPath();
            String body;
            if (path.contains("/git/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\",\"type\":\"blob\",\"sha\":\"" + "b".repeat(40) + "\"}]}";
            else if (path.endsWith("/files"))
                body = "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\"" + "b".repeat(40) + "\"}]";
            else if (path.endsWith("/events")) body = events.toString();
            else if (path.endsWith("/comments")) body = comments.toString();
            else {
                var pull = (com.fasterxml.jackson.databind.node.ObjectNode) pull("open", null);
                pull.putArray("assignees").addObject().put("login", "champion");
                body = pull.toString();
            }
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    static DelegatedIdentityConfig config() {
        var pairs = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 7; i++) pairs.add(new DelegatedIdentityConfig.Identity("party-" + i, "h" + i));
        return new DelegatedIdentityConfig(pairs);
    }

    static void assertWaits(OpeningPolicySelection.Selection selection) {
        assertEquals(OpeningPolicySelection.Route.WAIT, selection.route(), selection.reason());
    }
}
