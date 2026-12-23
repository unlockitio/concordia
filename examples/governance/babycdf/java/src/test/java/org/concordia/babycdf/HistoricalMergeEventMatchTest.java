// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Merge-event identity under GitHub's merged_at/timeline skew, shaped on public #302 data. */
class HistoricalMergeEventMatchTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant OBSERVED = Instant.parse("2026-11-23T00:00:00Z");
    private static final String SHA = "4d395e33684a8b38095a9047260666aa72488de0";
    private static final String MERGED_AT = "2026-08-26T14:56:25Z";
    private static final String EVENT_AT = "2026-08-26T14:56:26Z";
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

    @Test void oneSecondSkewWithMatchingCommitIsAcceptedAtMergedAt() throws Exception {
        var evidence = classify(DECIDER, "[" + merged(30050994398L, EVENT_AT, DECIDER, SHA) + "," + closed() + "]")
                .evidence().orElseThrow();
        assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, evidence.outcome());
        assertEquals(30050994398L, evidence.githubEventId());
        assertEquals(SHA, evidence.mergeCommitSha());
        assertEquals(Instant.parse(MERGED_AT), evidence.decidedAt());
    }

    @Test void oneSecondSkewWithoutCommitIdIsAcceptedAtMergedAt() throws Exception {
        var evidence = classify(DECIDER, "[" + merged(903020, EVENT_AT, DECIDER, null) + "," + closed() + "]")
                .evidence().orElseThrow();
        assertEquals(903020L, evidence.githubEventId());
        assertEquals(Instant.parse(MERGED_AT), evidence.decidedAt());
    }

    @Test void toleranceBoundaryIsInclusive() throws Exception {
        assertEquals(903020L, classify(DECIDER, "[" + merged(903020, "2026-08-26T14:56:27Z", DECIDER, SHA) + "]")
                .evidence().orElseThrow().githubEventId());
        assertEquals(903020L, classify(DECIDER, "[" + merged(903020, "2026-08-26T14:56:23Z", DECIDER, SHA) + "]")
                .evidence().orElseThrow().githubEventId());
    }

    @Test void mismatchingCommitIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(903020, EVENT_AT, DECIDER, "b".repeat(40)) + "]"));
        assertEquals("ambiguous_merge_event", reason("[{\"id\":903020,\"event\":\"merged\",\"created_at\":\""
                + EVENT_AT + "\",\"actor\":{\"id\":" + DECIDER + "},\"commit_id\":42}]"));
    }

    @Test void skewBeyondToleranceIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(903020, "2026-08-26T14:56:28Z", DECIDER, SHA) + "]"));
        assertEquals("ambiguous_merge_event", reason("[" + merged(903020, "2026-08-26T14:56:22Z", DECIDER, SHA) + "]"));
    }

    @Test void twoMergedEventsAreAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(903020, EVENT_AT, DECIDER, SHA) + ","
                + merged(903022, MERGED_AT, DECIDER, SHA) + "]"));
    }

    @Test void secondMergedEventOutOfWindowOrByOtherActorIsAmbiguous() throws Exception {
        String good = merged(903020, EVENT_AT, DECIDER, SHA);
        assertEquals("ambiguous_merge_event", reason("[" + good + ","
                + merged(903022, "2026-08-27T14:56:25Z", DECIDER, SHA) + "]"));
        assertEquals("ambiguous_merge_event", reason("[" + good + "," + merged(903022, EVENT_AT, 99L, SHA) + "]"));
    }

    @Test void explicitNullCommitIdIsAccepted() throws Exception {
        var evidence = classify(DECIDER, "[{\"id\":903020,\"event\":\"merged\",\"created_at\":\"" + EVENT_AT
                + "\",\"actor\":{\"id\":" + DECIDER + "},\"commit_id\":null}]").evidence().orElseThrow();
        assertEquals(903020L, evidence.githubEventId());
        assertEquals(Instant.parse(MERGED_AT), evidence.decidedAt());
    }

    @Test void zeroMergedEventsAreAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + closed() + "]"));
        assertEquals("ambiguous_merge_event", reason("[]"));
    }

    @Test void zeroEventIdIsAmbiguous() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(0, EVENT_AT, DECIDER, SHA) + "]"));
    }

    @Test void actorMismatchKeepsExistingReasons() throws Exception {
        assertEquals("ambiguous_merge_event", reason("[" + merged(903020, EVENT_AT, 99L, SHA) + "]"));
        assertEquals("decided_by_other", classify(99L, "[" + merged(903020, EVENT_AT, 99L, SHA) + "]")
                .skipped().orElseThrow().reason());
    }
}
