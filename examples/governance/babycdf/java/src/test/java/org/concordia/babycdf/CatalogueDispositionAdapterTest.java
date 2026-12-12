// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
import static org.concordia.babycdf.SourceCatalogueLedgerTest.*;

class CatalogueDispositionAdapterTest {
    @TempDir Path directory;
    @Test void actualAdapterSubmitsOnlyAdministrativeChoiceAndReconcilesRestart() throws Exception {
        var server=new Server() {
            @Override public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws java.io.IOException {
                sends++;last=request;
                assertEquals(1,request.getCommands().getCommandsCount());
                var action=request.getCommands().getCommands(0);
                assertFalse(action.hasCreate());
                assertEquals("RecordClosedWithoutVote",action.getExercise().getChoice());
                var argument=action.getExercise().getChoiceArgument().getRecord();
                active.add(created("administrative","CatalogueDisposition",record(
                        "opener",ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),"repo",text(REPOSITORY),
                        "number",IntakeLedger.field(argument,"number"),
                        "sourceFingerprint",IntakeLedger.field(argument,"sourceFingerprint"),
                        "evidenceDigest",IntakeLedger.field(argument,"evidenceDigest"),
                        "disposition",text("closed without vote")).getRecord()));
                return TransactionOuterClass.Transaction.getDefaultInstance();
            }
        };
        server.active.add(created("checkpoint","SourceCheckpoint",checkpoint(1,"",false,1,"",198)));
        var now=Instant.parse("2026-05-01T00:00:00Z");
        var observation=new SourceObservation(198,SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/198","Closed source","a".repeat(64),
                "closed",now,now,null,"",false,"a".repeat(64),false);
        server.active.add(created("source","SourceObservationCredential",record(
                "opener",ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),"repo",text(REPOSITORY),
                "observation",observation(observation),"fingerprint",text(observation.fingerprint()),"version",integer(1),
                "previousDigest",ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build()).getRecord()));
        var ledger=new SourceCatalogueLedger(PARTY,PKG,"user",directory.toRealPath(),server);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var proposal=json.readTree("{\"number\":198,\"state\":\"closed\",\"merged_at\":null,\"assignees\":[],\"created_at\":\"2026-04-29T00:00:00Z\"}");
        var events=json.readTree("[{\"event\":\"closed\",\"id\":1,\"actor\":{\"id\":2},\"created_at\":\"2026-04-30T00:00:00Z\"}]");
        var capture=new HistoricalDecisionInputs.Capture(proposal,events,json.readTree("[]"),true);
        var first=CatalogueLifecycle.classify(capture,HistoricalDecisionReplay.APPROVED_CUTOFF,now,false);
        ledger.recordClosedWithoutVote(198,first.evidenceDigest());
        assertEquals(1,server.sends);
        ((com.fasterxml.jackson.databind.node.ObjectNode)proposal).put("comments_count",99);
        ((com.fasterxml.jackson.databind.node.ObjectNode)events.get(0)).put("avatar_url","changed");
        var recomputed=CatalogueLifecycle.classify(capture,HistoricalDecisionReplay.APPROVED_CUTOFF,now,false);
        var restarted=new SourceCatalogueLedger(PARTY,PKG,"user",directory.toRealPath(),server);
        restarted.recordClosedWithoutVote(198,recomputed.evidenceDigest());
        ((com.fasterxml.jackson.databind.node.ObjectNode)events.get(0)).put("event","assigned");
        assertEquals(CatalogueLifecycle.Route.WAIT,CatalogueLifecycle.classify(capture,
                HistoricalDecisionReplay.APPROVED_CUTOFF,now,false).route());
        assertEquals(1,server.sends,"restart must reconcile authoritative annotation, not rely on 24h dedup");
        assertEquals(1,server.active.stream().filter(event->event.getTemplateId().getEntityName().equals("CatalogueDisposition")).count());
    }
}
