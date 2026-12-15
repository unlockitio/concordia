// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SourceAttemptIdentityTest {
    @TempDir Path root;
    @Test void independentClientsDeriveSameSuccessorFromLedgerNotJournal() throws Exception {
        var fixture = new SourceOpenerQueueTest();
        var ready = fixture.ready(1);
        var state = SourceCatalogueCodec.record("opener", com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                "kind", SourceCatalogueCodec.text("proposal"), "number", SourceCatalogueCodec.integer(1),
                "latest", SourceCatalogueCodec.text("prior-attempt"), "state",
                com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setEnum(
                        com.daml.ledger.api.v2.ValueOuterClass.Enum.newBuilder().setConstructor("SourceAttemptRetryable")).build()).getRecord();
        var event = com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder().setContractId("lifecycle").setCreateArguments(state).build();
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return Instant.EPOCH; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity) {
                return entity.equals("SourceAttemptLifecycle") ? List.of(event) : List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("selection is read only"); }
        };
        String pkg = "a".repeat(64);
        var firstJournal=java.nio.file.Files.createDirectory(root.resolve("first-client")).toRealPath();
        var secondJournal=java.nio.file.Files.createDirectory(root.resolve("second-client")).toRealPath();
        var proof = new IntakeLedger("opener",pkg,pkg,"gov","user",firstJournal,r->{},(p,m,e)->List.of(),false);
        var otherProof = new IntakeLedger("opener",pkg,pkg,"gov","user",secondJournal,r->{},(p,m,e)->List.of(),false);
        try (var first = new SourceOpenerLedger("opener",pkg,"gov","user",rpc,proof);
             var second = new SourceOpenerLedger("opener",pkg,"gov","user",rpc,otherProof)) {
            var a = first.attemptCapability(ready);
            var b = second.attemptCapability(ready);
            assertEquals(a.roundId(), b.roundId());
            assertEquals(ready.roundId()+"/retry/"+SourceObservation.hash("prior-attempt"),a.roundId());
            assertEquals("prior-attempt",a.attemptPrevious());
            assertEquals(ready.sourceId(),a.sourceId());
            assertEquals(ready.pinJson(),a.pinJson());
        }
    }
}
