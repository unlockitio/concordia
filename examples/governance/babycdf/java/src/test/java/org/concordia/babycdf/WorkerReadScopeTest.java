// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.Set;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerReadScopeTest {
    static final String PKG="a".repeat(64);
    @Test void historicalAttestorCannotAcquireReadAsThroughAnyTransport() {
        assertThrows(IllegalArgumentException.class,()->new WorkerRoleFactory(
            WorkerRole.HISTORICAL_ATTESTOR,"opener",Set.of("foreign"),Set.of(PKG)));
        assertThrows(IllegalArgumentException.class,()->new WorkerCapabilityPolicy(
            WorkerRole.HISTORICAL_ATTESTOR,"opener",Set.of("foreign"),Set.of(PKG)));
    }
    @Test void delegatedTransportRejectsForeignActorAndReadScopeBeforeRpc() throws Exception {
        var factory=new WorkerRoleFactory(WorkerRole.VOTE_IMPORTER,"delegate",Set.of("opener"),Set.of(PKG));
        try(var rpc=factory.delegated(1,PKG)) {
            var actor=assertThrows(IOException.class,()->rpc.active("module","entity","foreign",Set.of("opener")));
            assertTrue(actor.getMessage().contains("scope"));
            var readers=assertThrows(IOException.class,()->rpc.active("module","entity","delegate",Set.of("foreign")));
            assertTrue(readers.getMessage().contains("scope"));
        }
    }
    @Test void catalogueActorMismatchMakesZeroDownstreamReads() throws Exception {
        var reads=new AtomicInteger();
        var rpc=new SourceCatalogueLedger.Rpc() {
            public long end(){reads.incrementAndGet();return 1;}
            public java.util.Iterator<com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsResponse> active(com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsRequest request){reads.incrementAndGet();return java.util.Collections.emptyIterator();}
            public java.util.Iterator<com.daml.ledger.api.v2.UpdateServiceOuterClass.GetUpdatesResponse> updates(com.daml.ledger.api.v2.UpdateServiceOuterClass.GetUpdatesRequest request){reads.incrementAndGet();return java.util.Collections.emptyIterator();}
            public com.daml.ledger.api.v2.TransactionOuterClass.Transaction submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request){throw new AssertionError("no submit");}
        };
        var factory=new WorkerRoleFactory(WorkerRole.CATALOGUER,"opener",Set.of(),Set.of(PKG));
        assertThrows(IllegalArgumentException.class,()->factory.catalogue("foreign",PKG,"user",null,rpc));
        assertEquals(0,reads.get());
    }
    @Test void serviceActorMismatchFailsBeforeTransportConstruction() {
        var factory=new WorkerRoleFactory(WorkerRole.RESOLVER,"opener",Set.of(),Set.of(PKG));
        assertThrows(IllegalArgumentException.class,()->factory.service(1,"foreign",PKG));
    }
}
