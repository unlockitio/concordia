// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Historical capture over the REAL {@link SourceEvidenceCollector} and {@link SourceEvidenceFetch}
 * adapters, driven by an in-process transport double. These are mocked unit tests: the transport
 * boundary is faked, so nothing here demonstrates a connection to GitHub or to a ledger, and no
 * component or end-to-end claim is made. No HTTP client is constructed and no socket is opened.
 */
final class HistoricalCaptureTest {
    private static final String ROOT = "https://api.github.com/repos/canton-foundation/canton-dev-fund";
    private static final Instant NOW = Instant.parse("2026-05-01T00:00:00Z");
    private static final Instant CUTOFF = Instant.parse("2026-04-28T00:00:00Z");
    private final ObjectMapper json = new ObjectMapper();

    /** Scripted transport: exact URL to response. Records call order so pagination is observable. */
    private static final class Scripted implements SourceEvidenceFetch.Transport {
        private final Map<String, SourceEvidenceFetch.Response> pages = new LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();
        Scripted body(String url, String body) { return page(url, body, ""); }
        Scripted page(String url, String body, String next) {
            pages.put(url, new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8),
                    "", next, Map.of()));
            return this;
        }
        Scripted status(String url, int code) {
            pages.put(url, new SourceEvidenceFetch.Response(code, new byte[0], "", "", Map.of()));
            return this;
        }
        @Override public SourceEvidenceFetch.Response get(URI uri, String etag) throws IOException {
            calls.add(uri.toString());
            var response = pages.get(uri.toString());
            if (response == null) throw new IOException("unscripted evidence URL " + uri);
            return response;
        }
    }

    private static SourceEvidenceCollector collector(Scripted transport) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch(transport,
                Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    private String proposal(long number, String merged, long mergedBy, String sha) {
        return "{\"number\":" + number + ",\"state\":\"closed\",\"merged_at\":" + merged
                + ",\"merged_by\":{\"id\":" + mergedBy + "},\"merge_commit_sha\":\"" + sha + "\","
                + "\"title\":\"Proposal " + number + "\",\"body\":\"text\","
                + "\"html_url\":\"https://github.com/canton-foundation/canton-dev-fund/pull/" + number + "\","
                + "\"updated_at\":\"2026-04-01T00:00:00Z\"}";
    }

    private Scripted merged(long number, String sha) {
        return new Scripted()
                .body(ROOT + "/pulls/" + number, proposal(number, "\"2026-04-01T00:00:00Z\"",
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, sha))
                .body(ROOT + "/issues/" + number + "/events?per_page=100",
                        "[{\"event\":\"merged\",\"id\":9001,\"actor\":{\"id\":"
                                + HistoricalDecisionInputs.DECIDER_GITHUB_ID
                                + "},\"created_at\":\"2026-04-01T00:00:00Z\"}]")
                .body(ROOT + "/issues/" + number + "/comments?per_page=100", "[]");
    }

    @Test void captureUsesTheExistingEndpointsAndClassifiesAMergedDecision() throws Exception {
        var transport = merged(184, "a".repeat(40));
        var capture = collector(transport).historicalCapture(184);
        assertTrue(capture.complete(), "all three captures are complete");
        assertEquals(List.of(ROOT + "/pulls/184",
                ROOT + "/issues/184/events?per_page=100",
                ROOT + "/issues/184/comments?per_page=100"), transport.calls,
                "capture must reuse exactly the existing proposal, events and comments endpoints");
        var result = HistoricalDecisionInputs.classify(capture, CUTOFF, NOW);
        assertTrue(result.skipped().isEmpty(), () -> "unexpected skip " + result.skipped());
        var evidence = result.evidence().orElseThrow();
        assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, evidence.outcome());
        assertEquals(9001L, evidence.githubEventId());
        assertEquals(HistoricalDecisionInputs.DECIDER_GITHUB_ID, evidence.deciderGithubId());
        assertEquals("a".repeat(40), evidence.mergeCommitSha());
    }

    @Test void captureFollowsCommentPaginationAndStaysComplete() throws Exception {
        String second = ROOT + "/issues/184/comments?per_page=100&page=2";
        var transport = merged(184)
                .page(ROOT + "/issues/184/comments?per_page=100", "[{\"id\":1,\"body\":\"one\"}]", second)
                .body(second, "[{\"id\":2,\"body\":\"two\"}]");
        var capture = collector(transport).historicalCapture(184);
        assertTrue(capture.complete(), "a fully followed continuation is a complete capture");
        assertEquals(2, capture.comments().size(), "both pages must be concatenated");
        assertTrue(transport.calls.contains(second), "the continuation page must actually be fetched");
    }

    private Scripted merged(long number) { return merged(number, "a".repeat(40)); }

    @Test void aPartialCommentPageSetFailsClosedAsIncompleteCapture() throws Exception {
        // One page allowed, a continuation offered: pages() returns status "partial".
        var transport = merged(184).page(ROOT + "/issues/184/comments?per_page=100",
                "[{\"id\":1,\"body\":\"one\"}]", ROOT + "/issues/184/comments?per_page=100&page=2");
        var fetch = new SourceEvidenceFetch(transport, Clock.fixed(NOW, ZoneOffset.UTC));
        var partial = fetch.pages(ROOT + "/issues/184/comments?per_page=100", 1, 1, Duration.ofSeconds(10));
        assertEquals("partial", partial.status(), "a bounded page budget yields a partial status");

        var capture = new HistoricalDecisionInputs.Capture(
                json.readTree(proposal(184, "\"2026-04-01T00:00:00Z\"",
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, "a".repeat(40))),
                json.readTree("[]"), json.readTree("[]"), false);
        var result = HistoricalDecisionInputs.classify(capture, CUTOFF, NOW);
        assertEquals("incomplete_capture", result.skipped().orElseThrow().reason(),
                "an incomplete capture is never attested");
        assertTrue(result.evidence().isEmpty());
    }

    @Test void anHttpFailureOnOneEndpointMakesThatCaptureIncompleteNotFatal() throws Exception {
        var transport = merged(184).status(ROOT + "/issues/184/events?per_page=100", 500);
        var capture = collector(transport).historicalCapture(184);
        assertFalse(capture.complete(), "a failed endpoint cannot yield a complete capture");
        assertEquals("incomplete_capture",
                HistoricalDecisionInputs.classify(capture, CUTOFF, NOW).skipped().orElseThrow().reason());
    }

    @Test void aPaginationCycleIsRefused() {
        String first = ROOT + "/issues/184/comments?per_page=100";
        var transport = merged(184).page(first, "[]", first);
        var failure = assertThrows(IOException.class, () -> collector(transport).historicalCapture(184));
        assertEquals("evidence pagination cycle", failure.getMessage());
    }

    @Test void oneUnavailableProposalSkipsOnlyItselfAndNeverFailsTheBatch() throws Exception {
        // 185 is deliberately unscripted, so its capture raises IOException.
        var transport = merged(184);
        var batch = HistoricalDecisionInputs.classifyBatch(collector(transport).historicalSource(),
                List.of(184L, 185L), CUTOFF, NOW);
        assertEquals(1, batch.decided().size(), "the healthy proposal is still classified");
        assertEquals(184L, batch.decided().getFirst().number());
        assertEquals(1, batch.skipped().size(), "and the broken one is a reason-carrying skip");
        assertEquals(185L, batch.skipped().getFirst().number());
        assertEquals("capture_unavailable", batch.skipped().getFirst().reason());
    }

    @Test void malformedCommentsFailClosedRatherThanAttesting() throws Exception {
        var transport = merged(184).body(ROOT + "/issues/184/comments?per_page=100", "{}");
        var failure = assertThrows(IOException.class, () -> collector(transport).historicalCapture(184));
        assertEquals("invalid evidence array", failure.getMessage(),
                "a non-array comments payload is refused by the existing array seam");

        var capture = new HistoricalDecisionInputs.Capture(
                json.readTree(proposal(184, "\"2026-04-01T00:00:00Z\"",
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, "a".repeat(40))),
                json.readTree("[]"), json.readTree("{}"), true);
        assertEquals("malformed_comments",
                HistoricalDecisionInputs.classify(capture, CUTOFF, NOW).skipped().orElseThrow().reason());
    }
}
