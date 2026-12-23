// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Merge-event identity by uniqueness, actor and commit, never time, shaped on public #302 data. */
class HistoricalMergeEventMatchTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant OBSERVED = Instant.parse("2026-11-23T00:00:00Z");
    private static final String SHA = "4d395e33684a8b38095a9047260666aa72488de0";
    private static final String MERGED_AT = "2026-08-26T14:56:25Z";
    private static final String EVENT_AT = "2026-08-26T14:56:26Z";
    private static final long EVENT_ID = 30050994398L;
    private static final long DECIDER = 51727488L;

    private static JsonNode proposal(long mergedById) throws Exception {
        return JSON.readTree("{\"number\":302,\"title\":\"Proposal 302\",\"html_url\":"
                + "\"https://github.com/canton-foundation/canton-dev-fund/pull/302\",\"state\":\"closed\","
                + "\"body\":\"proposal body 302\",\"updated_at\":\"2026-08-26T14:56:26Z\","
                + "\"merged_at\":\"" + MERGED_AT + "\",\"merge_commit_sha\":\"" + SHA + "\","
                + "\"merged_by\":{\"id\":" + mergedById + ",\"login\":\"hythloda\"}}");
    }

    private static String merged(long id, String at, long actor, String commit) {
        return "{\"id\":" + id + ",\"event\":\"merged\",\"created_at\":\"" + at + "\",\"actor\":{\"id\":" + actor
                + ",\"login\":\"hythloda\"}" + (commit == null ? "" : ",\"commit_id\":\"" + commit + "\"") + "}";
    }

    private static String closed() {
        return "{\"id\":903021,\"event\":\"closed\",\"created_at\":\"" + EVENT_AT
                + "\",\"actor\":{\"id\":" + DECIDER + ",\"login\":\"hythloda\"}}";
    }

    private static HistoricalDecisionInputs.Result classify(long mergedById, String events) throws Exception {
        return HistoricalDecisionInputs.classify(new HistoricalDecisionInputs.Capture(proposal(mergedById),
                JSON.readTree(events), JSON.createArrayNode(), true, null), OBSERVED);
    }

    private static String reason(String events) throws Exception {
        return classify(DECIDER, events).skipped().orElseThrow().reason();
    }

    private static HistoricalDecisionEvidence accepted(String events) throws Exception {
        return classify(DECIDER, events).evidence().orElseThrow();
    }

    @Test void live302ShapeIsAcceptedAtMergedAt() throws Exception {
        var evidence = accepted("[" + merged(EVENT_ID, EVENT_AT, DECIDER, SHA) + "," + closed() + "]");
        assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, evidence.outcome());
        assertEquals(EVENT_ID, evidence.githubEventId());
        assertEquals(SHA, evidence.mergeCommitSha());
        assertEquals(Instant.parse(MERGED_AT), evidence.decidedAt());
    }

    @Test void largeSkewWithMatchingCommitIsAcceptedAtMergedAt() throws Exception {
        var evidence = accepted("[" + merged(EVENT_ID, "2026-08-26T15:56:26Z", DECIDER, SHA) + "]");
        assertEquals(EVENT_ID, evidence.githubEventId());
        assertEquals(Instant.parse(MERGED_AT), evidence.decidedAt());
    }

    @Test void absentOrNullCommitIdWithUniqueActorEventIsAccepted() throws Exception {
        var absent = accepted("[" + merged(EVENT_ID, EVENT_AT, DECIDER, null) + "," + closed() + "]");
        assertEquals(EVENT_ID, absent.githubEventId());
        assertEquals(Instant.parse(MERGED_AT), absent.decidedAt());
        var explicitNull = accepted("[{\"id\":" + EVENT_ID + ",\"event\":\"merged\",\"created_at\":\"" + EVENT_AT
                + "\",\"actor\":{\"id\":" + DECIDER + "},\"commit_id\":null}]");
        assertEquals(EVENT_ID, explicitNull.githubEventId());
        assertEquals(Instant.parse(MERGED_AT), explicitNull.decidedAt());
    }

    @Test void mismatchingCommitIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(EVENT_ID, EVENT_AT, DECIDER, "b".repeat(40)) + "]"));
    }

    @Test void headShaInsteadOfMergeCommitIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(EVENT_ID, EVENT_AT, DECIDER,
                "e35e1291fe40ee18d84b3be3a35fbe00a43c822e") + "]"));
    }

    @Test void nonTextCommitIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[{\"id\":" + EVENT_ID + ",\"event\":\"merged\",\"created_at\":\""
                + EVENT_AT + "\",\"actor\":{\"id\":" + DECIDER + "},\"commit_id\":42}]"));
    }

    @Test void twoMergedEventsAreAmbiguousRegardlessOfTime() throws Exception {
        String good = merged(EVENT_ID, EVENT_AT, DECIDER, SHA);
        assertEquals("ambiguous_merge_event", reason("[" + good + "," + merged(903022, EVENT_AT, DECIDER, SHA) + "]"));
        assertEquals("ambiguous_merge_event", reason("[" + good + ","
                + merged(903022, "2026-08-27T14:56:25Z", DECIDER, SHA) + "]"));
        assertEquals("ambiguous_merge_event", reason("[" + good + "," + merged(903022, EVENT_AT, 99L, SHA) + "]"));
    }

    @Test void zeroMergedEventsAreAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + closed() + "]"));
        assertEquals("ambiguous_merge_event", reason("[]"));
    }

    @Test void zeroEventIdIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(0, EVENT_AT, DECIDER, SHA) + "]"));
    }

    @Test void unparseableCreatedAtIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(EVENT_ID, "not-a-time", DECIDER, SHA) + "]"));
    }

    @Test void reopenAfterMergedAtDefersEvenWithLateMergeEvent() throws Exception {
        assertEquals("reopened_after_decision", reason("[{\"id\":903030,\"event\":\"reopened\",\"created_at\":"
                + "\"2026-08-26T15:06:25Z\",\"actor\":{\"id\":" + DECIDER + "}},"
                + merged(EVENT_ID, "2026-08-26T15:56:25Z", DECIDER, SHA) + "]"));
    }

    @Test void actorMismatchKeepsExistingReasons() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(EVENT_ID, EVENT_AT, 99L, SHA) + "]"));
        assertEquals("decided_by_other", classify(99L, "[" + merged(EVENT_ID, EVENT_AT, 99L, SHA) + "]")
                .skipped().orElseThrow().reason());
    }
}
