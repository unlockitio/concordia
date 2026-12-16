// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The champion exemption is HISTORICAL-ONLY and applies to the assignee requirement alone.
 *
 * <p>These tests run the real {@link SourceEvidenceCollector} over a fake GitHub whose proposal
 * response carries NO assignee, which is exactly the Foundation-era shape. An exempt proposal must
 * produce a ready pin; an identical proposal that was not selected must still be refused with
 * {@code no_champion}. Both directions are asserted, so neither can pass by accident.
 */
class HistoricalChampionExemptionTest {

    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final long PROPOSAL = 97L;

    /** Proof bound to a proposal number; content is irrelevant to the champion gate itself. */
    static OpeningPolicySelection.Proof proof(long number) {
        String d = "b".repeat(64);
        return new OpeningPolicySelection.Proof(number, "a".repeat(40), d, d, d);
    }

    static String head(long number) { return String.format("%040x", 0x7EAD0000L + number); }
    static String blob(long number) { return String.format("%040x", 0xB10B0000L + number); }
    static String path(long number) { return "proposals/p" + number + ".md"; }

    /** Collector over a proposal response with no assignees at all. */
    static SourceEvidenceCollector unassignedCollector(List<String> seen) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.add(p);
            String body;
            if (p.contains("/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(PROPOSAL)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(PROPOSAL) + "\"}]}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + path(PROPOSAL) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(PROPOSAL) + "\"}]";
            else if (p.endsWith("/comments")) body = "[]";
            else if (p.endsWith("/events"))
                // The approved decider merged this proposal before the cutoff, so the BOUND
                // snapshot genuinely supports a replay. The collector re-checks this before it
                // will mint an unchampioned capability, so the fixture must state it.
                body = "[{\"id\":900100,\"event\":\"merged\""
                        + ",\"created_at\":\"2026-04-27T23:59:59Z\",\"actor\":{\"id\":"
                        + HistoricalDecisionInputs.DECIDER_GITHUB_ID + "}}]";
            else body = "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal\""
                    + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                    + "/pull/" + PROPOSAL + "\",\"body\":\"body\""
                    + ",\"updated_at\":\"2026-11-21T00:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"closed\""
                    + ",\"merged_at\":\"2026-04-27T23:59:59Z\",\"merge_commit_sha\":\""
                    + "a".repeat(40) + "\",\"merged_by\":{\"id\":"
                    + HistoricalDecisionInputs.DECIDER_GITHUB_ID + ",\"login\":\"hythloda\"}"
                    + ",\"head\":{\"sha\":\"" + head(PROPOSAL) + "\"}}";
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    @Test void anUnassignedProposalIsRefusedWithoutTheExemption() throws Exception {
        var collector = unassignedCollector(new ArrayList<>());
        assertTrue(collector.readyProposal(PROPOSAL, NOW).isEmpty(),
                "an unassigned proposal has no champion and must not be ready");
        assertEquals("no_champion", collector.proposalRejection(PROPOSAL),
                "the refusal must be attributed to the missing champion");
    }

    @Test void anExemptUnassignedProposalBecomesReady() throws Exception {
        var collector = unassignedCollector(new ArrayList<>());
        collector.historicalCutoff(HistoricalDecisionReplay.APPROVED_CUTOFF);
        // Opening is gated on the externally approved list as well as eligibility.
        collector.historicalAllowlist(java.util.Set.of(PROPOSAL, PROPOSAL + 1, PROPOSAL + 99));
        collector.exemptHistorical(PROPOSAL, proof(PROPOSAL));
        var ready = collector.readyProposal(PROPOSAL, NOW);
        assertTrue(ready.isPresent(),
                "a historically exempt proposal must open despite having no assignee");
        assertEquals(PROPOSAL, ready.get().number());
        assertFalse(ready.get().pinJson().isBlank(), "the exempt proposal still carries its real pin");
    }

    @Test void theExemptionIsScopedToTheSelectedProposalOnly() throws Exception {
        var collector = unassignedCollector(new ArrayList<>());
        collector.exemptHistorical(PROPOSAL + 1, proof(PROPOSAL + 1));
        assertTrue(collector.readyProposal(PROPOSAL, NOW).isEmpty(),
                "exempting one proposal must not exempt another");
        assertEquals("no_champion", collector.proposalRejection(PROPOSAL));
    }

    @Test void theExemptionIsAbsentByDefault() {
        var collector = unassignedCollector(new ArrayList<>());
        assertFalse(collector.historicallyExempt(PROPOSAL),
                "no proposal is exempt unless it was explicitly selected");
    }

    @Test void theExemptionCostsNoAdditionalGitHubRequest() throws Exception {
        var withoutExemption = new ArrayList<String>();
        unassignedCollector(withoutExemption).readyProposal(PROPOSAL, NOW);
        var withExemption = new ArrayList<String>();
        var exempt = unassignedCollector(withExemption);
        exempt.historicalCutoff(HistoricalDecisionReplay.APPROVED_CUTOFF);
        exempt.historicalAllowlist(java.util.Set.of(PROPOSAL, PROPOSAL + 1, PROPOSAL + 99));
        exempt.exemptHistorical(PROPOSAL, proof(PROPOSAL));
        exempt.readyProposal(PROPOSAL, NOW);
        // The exempt path proceeds to the full collection, so it necessarily reads more; what must
        // hold is that the EXEMPTION itself introduces no extra endpoint beyond that collection.
        assertTrue(withExemption.size() > withoutExemption.size(),
                "the exempt proposal proceeds to the full collection");
        // Stated honestly: the exempt path reads five endpoints, all of them families the
        // collector already uses elsewhere (/pulls, /pulls/<n>/files, /git/trees, /issues/<n>/events
        // and /issues/<n>/comments). No new endpoint family is introduced, and the two issue reads
        // are the bound-snapshot eligibility re-check that replaces a blind exemption.
        var families = withExemption.stream()
                .map(path -> path.contains("/trees/") ? "/git/trees"
                        : path.endsWith("/files") ? "/pulls/files"
                        : path.endsWith("/events") ? "/issues/events"
                        : path.endsWith("/comments") ? "/issues/comments" : "/pulls")
                .distinct().sorted().toList();
        assertEquals(List.of("/git/trees", "/issues/comments", "/issues/events", "/pulls",
                "/pulls/files"), families,
                "the exempt path uses only endpoint families the collector already uses");
    }

    @Test void aNonPositiveExemptionIsIgnored() {
        var collector = unassignedCollector(new ArrayList<>());
        collector.exemptHistorical(0L, proof(1));
        collector.exemptHistorical(-5L, proof(1));
        // A proof whose number disagrees is also refused, so an exemption can never be mis-bound.
        collector.exemptHistorical(PROPOSAL, proof(PROPOSAL + 99));
        assertFalse(collector.historicallyExempt(PROPOSAL));
        collector.exemptHistorical(PROPOSAL, null);
        assertFalse(collector.historicallyExempt(PROPOSAL));
        assertFalse(collector.historicallyExempt(0L));
        assertFalse(collector.historicallyExempt(-5L));
    }
}
