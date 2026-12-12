// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueLifecycleTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Instant now=Instant.parse("2026-05-01T00:00:00Z");
    private HistoricalDecisionInputs.Capture closed(boolean complete,String events,String comments) throws Exception {
        return new HistoricalDecisionInputs.Capture(json.readTree("{\"number\":198,\"state\":\"closed\",\"merged_at\":null,\"assignees\":[],\"created_at\":\"2026-04-29T00:00:00Z\"}"),
                json.readTree(events),json.readTree(comments),complete);
    }
    @Test void completeUnchampionedClosedSourceIsAdministrativeOnly() throws Exception {
        var disposition=CatalogueLifecycle.classify(closed(true,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]"),
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false);
        assertEquals(CatalogueLifecycle.Route.CLOSED_WITHOUT_VOTE,disposition.route());
        assertEquals("closed without vote",disposition.reason());
        assertTrue(disposition.evidenceDigest().matches("[0-9a-f]{64}"));
    }
    @Test void incompleteHistoryDoesNotInferNeverVoted() throws Exception {
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(
                closed(false,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]"),HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }
    @Test void earlierRoundOrAssignmentPreventsAdministrativeClassification() throws Exception {
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(
                closed(true,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]"),HistoricalDecisionReplay.APPROVED_CUTOFF,now,true).route());
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(
                closed(true,"[{\"event\":\"assigned\"},{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]"),HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }
    @Test void openSourcesKeepOrdinaryChampionAndTimeRules() throws Exception {
        var capture=closed(true,"[]","[]");
        var proposal=(com.fasterxml.jackson.databind.node.ObjectNode)capture.proposal();
        proposal.put("state","open");
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(capture,
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
        proposal.withArray("assignees").addObject().put("id",10);
        assertEquals(CatalogueLifecycle.Route.BALLOT,CatalogueLifecycle.classify(capture,
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }

    @Test void eligibleHistoricalAndTrustedGitVoteTakePrecedence() throws Exception {
        assertEquals(CatalogueLifecycle.Route.HISTORICAL,CatalogueLifecycle.classify(
                HistoricalDecisionLedgerTest.mergedCapture(104),HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
        var capture=closed(true,"[]","[{\"body\":\"## Vote closed\",\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}]");
        assertEquals(CatalogueLifecycle.Route.GITVOTE,CatalogueLifecycle.classify(
                capture,HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }

    @Test void votingLabelsAndEditedCommentsRemainPending() throws Exception {
        for(String event:java.util.List.of("labeled","unlabeled")) {
            var capture=closed(true,"[{\"event\":\""+event+"\",\"label\":{\"name\":\"VoTe\"}},{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]");
            assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(capture,
                    HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
        }
        var capture=closed(true,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]",
                "[{\"body\":\"removed command\",\"created_at\":\"2026-04-29T00:00:00Z\",\"updated_at\":\"2026-04-30T00:00:00Z\"}]");
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(capture,
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }

    @Test void administrativeProofIgnoresIrrelevantMetadata() throws Exception {
        var capture=closed(true,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[]");
        var first=CatalogueLifecycle.classify(capture,HistoricalDecisionReplay.APPROVED_CUTOFF,now,false);
        ((com.fasterxml.jackson.databind.node.ObjectNode)capture.proposal()).put("comments_count",25);
        ((com.fasterxml.jackson.databind.node.ObjectNode)capture.events().get(0)).put("avatar_url","changed");
        assertEquals(first.evidenceDigest(),CatalogueLifecycle.classify(capture,
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).evidenceDigest());
    }

    @Test void voteCommandsRequireReconciliation() throws Exception {
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(
                closed(true,"[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-29T00:00:00Z\"}]","[{\"body\":\"/vote\"}]"),HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
    }
}
