package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * PR 270 comment IDs, times, authors and visible text are the public ones. The capture tool stripped HTML
 * from those bodies; WRAPPED_CLOSE takes its details wrapper from the cncf/gitvote vote-closed.md template.
 */
class GitVoteCreationRoundTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AttributedVoteInputs.Subject PR =
            new AttributedVoteInputs.Subject(SourceEvidenceCollector.REPO, 270, "proposal", "head");
    private static final long FIRST = 6645808910L, FIRST_CLOSE = 7178466958L;
    private static final long SECOND = 7263065022L, SECOND_CLOSE = 7895085721L;
    private static final String SOURCE_TIME = "2026-11-06 0:40:56.0 +00:00:00";
    private static final String CREATED = "## Vote created\n\n**@hythloda** has called for a vote on "
            + "`Proposal: Extension and maintenance of c7-digital/ledger and /react libraries` (#270).\n";
    private static final String CANCELLED =
            "## Vote cancelled\n\n@hythloda has cancelled the vote in progress in this pull request.\n";
    private static final String ONE_CLOSE = """
            ## Vote closed

            The vote **did not pass**.

            In favor: `20.00%` · Against: `0.00%` · Passing threshold: `51%`

            ### Summary

            | In favor | Against | Abstain | Not voted |
            | :--------------------: | :-------------------: | :------------------: | :---------------------: |
            | 1 | 0 | 0 | 4 |

            ### Binding votes (1)

            | User | Vote | Timestamp |
            | ---- | :---: | :-------: |
            | @heslin-zenith | In favor | 2026-11-06 0:40:56.0 +00:00:00 |


             Non-binding votes (3)\s

            | User | Vote | Timestamp |
            | ---- | :---: | :-------: |
            | @ManuxmeB | In favor | 2026-11-05 18:03:13.0 +00:00:00 |
            | @nicolartex | In favor | 2026-11-05 19:27:32.0 +00:00:00 |
            | @Alexm126 | In favor | 2026-11-06 7:13:05.0 +00:00:00 |
            """;
    private static final String WRAPPED_CLOSE = ONE_CLOSE.replace(" Non-binding votes (3) ",
            "    <details>\n      <summary><h3>Non-binding votes (3)</h3></summary>\n") + "    </details>\n";
    private static final String ZERO_CLOSE = """
            ## Vote closed

            The vote **did not pass**.

            In favor: `0.00%` · Against: `0.00%` · Passing threshold: `51%`

            ### Summary

            | In favor | Against | Abstain | Not voted |
            | :--------------------: | :-------------------: | :------------------: | :---------------------: |
            | 0 | 0 | 0 | 5 |

            """;

    private static ObjectNode comment(long id, String at, String body, boolean bot) {
        var row = JSON.createObjectNode().put("id", id).put("created_at", at).put("updated_at", at).put("body", body)
                .put("issue_url", "https://api.github.com/repos/" + SourceEvidenceCollector.REPO + "/issues/270")
                .put("html_url", "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/270#issuecomment-" + id);
        row.putObject("user").put("login", bot ? "git-vote[bot]" : "hythloda")
                .put("id", bot ? 106591916L : 1L).put("type", bot ? "Bot" : "User");
        return row;
    }

    private static ArrayNode rounds(String firstClose, String secondClose) {
        return JSON.createArrayNode()
                .add(comment(6645808162L, "2026-11-05T00:09:53Z", "/vote", false))
                .add(comment(FIRST, "2026-11-05T00:09:55Z", CREATED, true))
                .add(comment(FIRST_CLOSE, "2026-11-26T00:10:00Z", firstClose, true))
                .add(comment(7263064448L, "2026-11-29T21:40:46Z", "/vote", false))
                .add(comment(SECOND, "2026-11-29T21:40:49Z", CREATED, true))
                .add(comment(SECOND_CLOSE, "2026-12-20T21:40:51Z", secondClose, true));
    }

    private static ObjectNode row(ArrayNode comments, long id) {
        for (var comment : comments) if (comment.path("id").asLong() == id) return (ObjectNode) comment;
        throw new AssertionError("missing fixture comment " + id);
    }

    private static ArrayNode without(ArrayNode comments, long id) {
        var kept = JSON.createArrayNode();
        for (var comment : comments) if (comment.path("id").asLong() != id) kept.add(comment);
        return kept;
    }

    private static GitVoteTableInputs.CreationRound extract(long creation, ArrayNode comments) {
        return GitVoteTableInputs.extractCreation(PR, creation, comments, null, true);
    }

    private static void assertStatus(GitVoteTableInputs.CreationStatus status, String reason,
            GitVoteTableInputs.CreationRound round) {
        assertEquals(status, round.status(), round.reason());
        assertEquals(reason, round.reason());
        assertTrue(round.bindingVotes().isEmpty());
        assertTrue(round.closeId().isEmpty());
    }

    private static void assertInvalid(String reason, String firstClose) {
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, reason, extract(FIRST, rounds(firstClose, ZERO_CLOSE)));
    }

    @Test void twoRoundsYieldOneBindingVoteAndAPositiveZero() {
        for (String close : List.of(ONE_CLOSE, WRAPPED_CLOSE, ONE_CLOSE.replace("\n", "\r\n"))) {
            var comments = rounds(close, ZERO_CLOSE);
            var first = extract(FIRST, comments);
            assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, first.status(), first.reason());
            assertEquals(OptionalLong.of(FIRST_CLOSE), first.closeId());
            assertEquals(1, first.bindingVotes().size());
            var vote = first.bindingVotes().getFirst();
            assertEquals("heslin-zenith", vote.vote().authorLogin());
            assertEquals(AttributedVoteInputs.Choice.YES, vote.vote().choice());
            assertEquals(Long.toString(FIRST_CLOSE), vote.vote().evidence().commentOrVoteId());
            assertEquals("head", vote.vote().evidence().sha());
            assertEquals(SOURCE_TIME, vote.sourceTimestamp());
            assertEquals(Optional.of(Instant.parse("2026-11-06T00:40:56Z")), vote.votedAt());

            var second = extract(SECOND, comments);
            assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, second.status(), second.reason());
            assertEquals(OptionalLong.of(SECOND_CLOSE), second.closeId());
            assertTrue(second.bindingVotes().isEmpty());
        }
    }

    @Test void replayAndInputOrderDoNotChangeTheResult() {
        var comments = rounds(ONE_CLOSE, ZERO_CLOSE);
        var before = comments.deepCopy();
        var reversed = JSON.createArrayNode();
        for (int i = comments.size() - 1; i >= 0; i--) reversed.add(comments.get(i));
        for (long creation : List.of(FIRST, SECOND)) {
            var expected = extract(creation, comments);
            assertEquals(expected, extract(creation, comments));
            assertEquals(expected, extract(creation, reversed));
        }
        assertEquals(before, comments);
    }

    @Test void equalCreationTimesAreOrderedByCommentId() {
        var comments = rounds(ONE_CLOSE, ZERO_CLOSE);
        for (long id : List.of(6645808162L, FIRST))
            row(comments, id).put("created_at", "2026-11-05T00:09:55Z").put("updated_at", "2026-11-05T00:09:55Z");
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, extract(FIRST, comments).status());
    }

    @Test void closesAtTheSameInstantKeepTheirOwnIdAndTally() {
        String instant = "2026-11-26T00:10:00Z";
        String against = ONE_CLOSE.replace("| 1 | 0 | 0 | 4 |", "| 0 | 1 | 0 | 4 |")
                .replace("| @heslin-zenith | In favor | " + SOURCE_TIME, "| @heslin-zenith | Against | 2026-11-26 0:10:00.0 +00:00:00");
        var comments = rounds(ONE_CLOSE, against);
        for (long id : List.of(7263064448L, SECOND, SECOND_CLOSE))
            row(comments, id).put("created_at", instant).put("updated_at", instant);
        var first = extract(FIRST, comments);
        var second = extract(SECOND, comments);
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, first.status(), first.reason());
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, second.status(), second.reason());
        assertEquals(OptionalLong.of(FIRST_CLOSE), first.closeId());
        assertEquals(OptionalLong.of(SECOND_CLOSE), second.closeId());
        assertEquals(List.of(AttributedVoteInputs.Choice.YES),
                first.bindingVotes().stream().map(vote -> vote.vote().choice()).toList());
        assertEquals(List.of(AttributedVoteInputs.Choice.NO),
                second.bindingVotes().stream().map(vote -> vote.vote().choice()).toList());
    }

    @Test void eachSummaryColumnIsCheckedAgainstItsOwnChoice() {
        String voter = "| @heslin-zenith | In favor | " + SOURCE_TIME + " |";
        String mixed = ONE_CLOSE.replace("### Binding votes (1)", "### Binding votes (6)").replace(voter, voter
                + "\n| @n1 | Against | " + SOURCE_TIME + " |\n| @n2 | Against | " + SOURCE_TIME + " |"
                + "\n| @a1 | Abstain | " + SOURCE_TIME + " |\n| @a2 | Abstain | " + SOURCE_TIME + " |"
                + "\n| @a3 | Abstain | " + SOURCE_TIME + " |");
        var round = extract(FIRST, rounds(mixed.replace("| 1 | 0 | 0 | 4 |", "| 1 | 2 | 3 | 0 |"), ZERO_CLOSE));
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, round.status(), round.reason());
        assertEquals(6, round.bindingVotes().size());
        for (String swapped : List.of("| 2 | 1 | 3 | 0 |", "| 1 | 3 | 2 | 0 |", "| 3 | 2 | 1 | 0 |"))
            assertInvalid("inconsistent_binding_count", mixed.replace("| 1 | 0 | 0 | 4 |", swapped));
    }

    @Test void nonBindingVotesAloneAreStillAPositiveZero() {
        String close = ZERO_CLOSE + ONE_CLOSE.substring(ONE_CLOSE.indexOf(" Non-binding votes"));
        var round = extract(FIRST, rounds(close, ZERO_CLOSE));
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, round.status(), round.reason());
        assertTrue(round.bindingVotes().isEmpty());
    }

    @Test void missingOrMalformedCloseEvidenceIsNeverZero() {
        assertInvalid("missing_or_malformed_summary",
                "## Vote closed\n\nThe vote **did not pass**.\n");
        assertInvalid("missing_or_malformed_summary", ZERO_CLOSE.replace("| 0 | 0 | 0 | 5 |", ""));
        assertInvalid("missing_or_malformed_summary", ZERO_CLOSE.replace("| 0 | 0 | 0 | 5 |", "| 0 | 0 | none | 5 |"));
        assertInvalid("inconsistent_binding_count", ZERO_CLOSE.replace("| 0 | 0 | 0 | 5 |", "| 1 | 0 | 0 | 4 |"));
        assertInvalid("inconsistent_binding_count", ONE_CLOSE.replace("| 1 | 0 | 0 | 4 |", "| 0 | 0 | 0 | 5 |"));
        assertInvalid("inconsistent_binding_count", ONE_CLOSE.replace("| 1 | 0 | 0 | 4 |", "| 0 | 1 | 0 | 4 |"));
        assertInvalid("inconsistent_binding_count", ZERO_CLOSE + "### Binding votes (0)\n");
        assertInvalid("unexpected_close_section", ONE_CLOSE.replace("### Binding votes (1)", "### Binding votes"));
        assertInvalid("unexpected_close_content", ZERO_CLOSE + "@heslin-zenith | In favor\n");
        assertInvalid("malformed_binding_table", ONE_CLOSE.replace(" Non-binding votes (3) ", ""));
        assertInvalid("malformed_binding_table",
                ONE_CLOSE.replace("| @heslin-zenith | In favor | " + SOURCE_TIME + " |", ""));
        assertInvalid("malformed_binding_row", ONE_CLOSE.replace("@heslin-zenith", "@@heslin-zenith"));
        assertInvalid("malformed_binding_row", ONE_CLOSE.replace("| @heslin-zenith | In favor", "| @heslin-zenith | Maybe"));
        String voter = "| @heslin-zenith | In favor | " + SOURCE_TIME + " |";
        assertInvalid("duplicate_binding_voter", ONE_CLOSE.replace("| 1 | 0 | 0 | 4 |", "| 2 | 0 | 0 | 3 |")
                .replace("### Binding votes (1)", "### Binding votes (2)")
                .replace(voter, voter + "\n" + voter.replace("heslin", "HESLIN")));
    }

    @Test void missingOrMalformedOrderingIsRejected() {
        for (long id : List.of(FIRST, FIRST_CLOSE)) for (String bad : Arrays.asList(null, "", "yesterday")) {
            var comments = rounds(ONE_CLOSE, ZERO_CLOSE);
            if (bad == null) row(comments, id).remove("created_at");
            else row(comments, id).put("created_at", bad);
            assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "mutable_comment_evidence", extract(FIRST, comments));
        }
        var missingId = rounds(ONE_CLOSE, ZERO_CLOSE);
        row(missingId, FIRST_CLOSE).remove("id");
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "invalid_comment_identity", extract(FIRST, missingId));
    }

    @Test void ambiguousAttributionIsRejected() {
        var twoCloses = rounds(ONE_CLOSE, ZERO_CLOSE)
                .add(comment(FIRST_CLOSE + 1, "2026-11-26T00:10:01Z", ZERO_CLOSE, true));
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "incoherent_vote_interval", extract(FIRST, twoCloses));
        var duplicateId = rounds(ONE_CLOSE, ZERO_CLOSE);
        duplicateId.add(row(duplicateId, FIRST).deepCopy());
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "invalid_comment_identity", extract(FIRST, duplicateId));
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "ambiguous_gitvote_interval",
                extract(SECOND, without(rounds(ONE_CLOSE, ZERO_CLOSE), FIRST_CLOSE)));
        for (long id : List.of(1L, FIRST_CLOSE, 6645808162L))
            assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "unknown_creation",
                    extract(id, rounds(ONE_CLOSE, ZERO_CLOSE)));
    }

    @Test void creationAndCloseBothRequireTheGitVoteBot() {
        for (long id : List.of(FIRST, FIRST_CLOSE)) for (String field : List.of("login", "type", "id")) {
            var comments = rounds(ONE_CLOSE, ZERO_CLOSE);
            var user = (ObjectNode) row(comments, id).path("user");
            if (field.equals("id")) user.put(field, 1L);
            else user.put(field, "wrong");
            assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "untrusted_gitvote", extract(FIRST, comments));
        }
        var edited = rounds(ONE_CLOSE, ZERO_CLOSE);
        row(edited, FIRST_CLOSE).put("updated_at", "2026-11-27T00:00:00Z");
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "edited_gitvote_comment", extract(FIRST, edited));
    }

    @Test void activeCancelledAndIncompleteAreNotCloses() {
        var active = without(rounds(ONE_CLOSE, ZERO_CLOSE), SECOND_CLOSE);
        assertStatus(GitVoteTableInputs.CreationStatus.ACTIVE, "vote_active", extract(SECOND, active));
        assertEquals(1, extract(FIRST, active).bindingVotes().size());
        var cancelled = rounds(CANCELLED, ZERO_CLOSE);
        assertStatus(GitVoteTableInputs.CreationStatus.CANCELLED, "vote_cancelled", extract(FIRST, cancelled));
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, extract(SECOND, cancelled).status());
        assertStatus(GitVoteTableInputs.CreationStatus.INCOMPLETE, "incomplete_capture",
                GitVoteTableInputs.extractCreation(PR, FIRST, rounds(ONE_CLOSE, ZERO_CLOSE), null, false));
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "malformed_capture",
                GitVoteTableInputs.extractCreation(PR, FIRST, null, null, true));
    }

    @Test void rowTimestampsAreParsedAndUnusableOnesStayUnusable() {
        var usable = Map.of(
                "2026-11-06 00:40:56.0 +00:00:00", "2026-11-06T00:40:56Z",
                "2026-11-06 7:13:05.123456789 +00:00:00", "2026-11-06T07:13:05.123456789Z",
                "2026-11-06 2:40:56.0 +02:00:00", "2026-11-06T00:40:56Z",
                "2026-11-05 0:09:55.0 +00:00:00", "2026-11-05T00:09:55Z",
                "2026-11-26 0:10:00.0 +00:00:00", "2026-11-26T00:10:00Z");
        usable.forEach((source, instant) -> {
            var round = extract(FIRST, rounds(ONE_CLOSE.replace(SOURCE_TIME, source), ZERO_CLOSE));
            assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, round.status(), source + " " + round.reason());
            assertEquals(source, round.bindingVotes().getFirst().sourceTimestamp());
            assertEquals(Optional.of(Instant.parse(instant)), round.bindingVotes().getFirst().votedAt(), source);
        });
        for (String source : List.of("", "now", "2026-11-06 0:40:56.0", "2026-11-31 0:40:56.0 +00:00:00",
                "2026-11-06 24:40:56.0 +00:00:00", "2026-11-10 [redacted].0 +[redacted]")) {
            var round = extract(FIRST, rounds(ONE_CLOSE.replace(SOURCE_TIME, source), ZERO_CLOSE));
            assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, round.status(), source + " " + round.reason());
            assertEquals(source, round.bindingVotes().getFirst().sourceTimestamp());
            assertEquals(Optional.empty(), round.bindingVotes().getFirst().votedAt(), source);
        }
    }

    @Test void rowsOutsideTheRoundAreRejected() {
        for (String source : List.of("2026-11-26 0:10:01.0 +00:00:00", "2026-11-05 0:09:54.0 +00:00:00",
                "2026-11-26 0:10:00.0 -01:00:00"))
            assertInvalid("binding_vote_outside_round", ONE_CLOSE.replace(SOURCE_TIME, source));
    }

    @Test void capturedMilestoneRoundsKeepZeroAndUnusableTimesDistinct() throws Exception {
        var captured = JSON.readTree(Files.readString(Path.of("../demo/fixtures/concordia/issue-540-comments.json"))).path("data");
        var milestone = new AttributedVoteInputs.Subject(SourceEvidenceCollector.REPO, 540, "milestone", "");
        assertStatus(GitVoteTableInputs.CreationStatus.INVALID, "edit_history_unavailable",
                GitVoteTableInputs.extractCreation(milestone, 6038685939L, captured, null, true));
        var data = JSON.createArrayNode();
        for (var comment : captured)
            if (comment.path("created_at").equals(comment.path("updated_at"))) data.add(comment);
        var zero = GitVoteTableInputs.extractCreation(milestone, 6038685939L, data, null, true);
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, zero.status(), zero.reason());
        assertEquals(OptionalLong.of(6469906731L), zero.closeId());
        assertTrue(zero.bindingVotes().isEmpty());
        var passed = GitVoteTableInputs.extractCreation(milestone, 6606685938L, data, null, true);
        assertEquals(GitVoteTableInputs.CreationStatus.CLOSED, passed.status(), passed.reason());
        assertEquals(OptionalLong.of(6792262767L), passed.closeId());
        assertEquals(List.of("ali-abrar", "heslin-zenith", "jonathan-ieu"),
                passed.bindingVotes().stream().map(vote -> vote.vote().authorLogin()).toList());
        assertTrue(passed.bindingVotes().stream().allMatch(vote -> vote.votedAt().isEmpty()));
    }

    @Test void existingExtractionKeepsItsBehaviorOnTheSameComments() {
        var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (String handle : List.of("heslin-zenith", "h2", "h3", "h4", "h5", "h6", "h7"))
            identities.add(new DelegatedIdentityConfig.Identity("party-" + handle, handle));
        var config = new DelegatedIdentityConfig(identities);
        for (String close : List.of(ONE_CLOSE, ZERO_CLOSE)) {
            var only = JSON.createArrayNode().add(comment(FIRST_CLOSE, "2026-11-26T00:10:00Z", close, true));
            assertEquals(AttributedVoteInputs.Routing.INVALID,
                    GitVoteTableInputs.extract(PR, "run", config, only, true).routing());
        }
        String bindingOnly = ONE_CLOSE.substring(0, ONE_CLOSE.indexOf(" Non-binding votes")).replace(SOURCE_TIME, "now");
        var legacy = GitVoteTableInputs.extract(PR, "run", config,
                JSON.createArrayNode().add(comment(FIRST_CLOSE, "2026-11-26T00:10:00Z", bindingOnly, true)), true);
        assertEquals(AttributedVoteInputs.Routing.PRESENT, legacy.routing());
        assertEquals(1, legacy.ballots().size());
    }
}
