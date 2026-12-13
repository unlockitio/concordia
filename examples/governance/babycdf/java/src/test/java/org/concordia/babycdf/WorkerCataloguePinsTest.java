// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCataloguePinsTest {
    static final String DEMO="a".repeat(64), IMPL="b".repeat(64);
    @TempDir Path path;
    static EventOuterClass.CreatedEvent repin(EventOuterClass.CreatedEvent event) {
        if(event.getTemplateId().getEntityName().equals("SourceObservationCredential"))
            return event.toBuilder().setTemplateId(event.getTemplateId().toBuilder().setPackageId(IMPL)).build();
        return event;
    }
    static TransactionOuterClass.Transaction repin(TransactionOuterClass.Transaction tx) {
        var result=tx.toBuilder().clearEvents();
        for(var event:tx.getEventsList()) result.addEvents(event.hasCreated()?event.toBuilder().setCreated(repin(event.getCreated())).build():event);
        return result.build();
    }
    @Test void distinctDemoAndImplementationPinsSurviveRealCommitItemsAndProof() throws Exception {
        var server=new SourceCatalogueLedgerTest.Server() {
            @Override public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws java.io.IOException {
                assertEquals(DEMO,request.getCommands().getCommands(0).hasCreate()
                    ?request.getCommands().getCommands(0).getCreate().getTemplateId().getPackageId()
                    :request.getCommands().getCommands(0).getExercise().getTemplateId().getPackageId());
                var tx=super.submit(request);
                active.replaceAll(WorkerCataloguePinsTest::repin);
                history.replaceAll(WorkerCataloguePinsTest::repin);
                return repin(tx);
            }
        };
        var factory=new WorkerRoleFactory(WorkerRole.CATALOGUER,"opener",Set.of(),Set.of(DEMO,IMPL));
        try(var ledger=factory.catalogue("opener",DEMO,IMPL,"user",path,server)) {
            var cp=ledger.checkpoint();
            var source=SourceCatalogueCodecTest.sample();
            var batch=new JavaSourceIngestion.Batch(cp,new JavaSourceIngestion.Page(List.of(source),"",true),
                "babycdf-source-v2-"+"d".repeat(64));
            ledger.commit(batch);
            assertEquals(source,ledger.items(Set.of(7L)).get(7L).observation());
            assertTrue(ledger.proof(batch).isPresent());
            assertEquals(2,server.sends);
        }
    }
}
