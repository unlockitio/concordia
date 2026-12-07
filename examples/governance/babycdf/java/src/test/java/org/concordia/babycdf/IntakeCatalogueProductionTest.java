// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class IntakeCatalogueProductionTest {
    @TempDir Path journal;
    static Intake.LifecycleAdapters adapters(Intake.LifecycleConfig config,SourceCatalogueLedger sources,
            SourceOpenerLedger opener,SourceOpenerQueue queue,JavaSourceIngestion ingestion,
            SourceOpenerScheduler scheduler) throws Exception {
        var method=Intake.class.getDeclaredMethod("adapters",Intake.LifecycleConfig.class,SourceCatalogueLedger.class,
                SourceOpenerLedger.class,SourceOpenerQueue.class,JavaSourceIngestion.class,SourceOpenerScheduler.class);
        method.setAccessible(true);
        return (Intake.LifecycleAdapters)method.invoke(null,config,sources,opener,queue,ingestion,scheduler);
    }
    @Test void productionIncrementalUncertaintyStillMaintainsOpenerAndVotes() throws Exception {
        runIncremental(null,null,false);
    }
    @Test void productionCheckpointAuthenticationFailureIsFatal() throws Exception {
        runIncremental("SourceCheckpoint",io.grpc.Status.UNAUTHENTICATED,false);
    }
    @Test void productionItemAuthorizationFailureIsFatal() throws Exception {
        runIncremental("SourceObservationCredential",io.grpc.Status.PERMISSION_DENIED,false);
    }
    @Test void productionCommittedUncertainSubmissionKeepsMaintenanceAndVotes() throws Exception {
        runIncremental(null,null,false,true);
    }
    @Test void productionTransientReadsRemainFatal() throws Exception {
        runIncremental("SourceCheckpoint",io.grpc.Status.UNAVAILABLE,false);
        runIncremental("SourceObservationCredential",io.grpc.Status.DEADLINE_EXCEEDED,false);
    }
    @Test void productionPreflightPreservesAuthenticationCause() throws Exception {
        runIncremental("SourceCheckpoint",io.grpc.Status.UNAUTHENTICATED,true);
    }
    private void runIncremental(String failingEntity,io.grpc.Status status,boolean preflight) throws Exception {
        runIncremental(failingEntity,status,preflight,false);
    }
    private void runIncremental(String failingEntity,io.grpc.Status status,boolean preflight,boolean committed) throws Exception {
        var clock=Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC);
        var armed=new java.util.concurrent.atomic.AtomicBoolean();
        var checkpointReads=new java.util.concurrent.atomic.AtomicInteger();
        var failure=status==null?null:status.asRuntimeException();
        var server=new SourceCatalogueLedgerTest.Server() {
            public Iterator<com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsResponse> active(
                    com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsRequest request) {
                String entity=request.getEventFormat().getFiltersByPartyOrThrow("opener").getCumulative(0)
                        .getTemplateFilter().getTemplateId().getEntityName();
                if(armed.get() && entity.equals(failingEntity)
                        && (!preflight || !entity.equals("SourceCheckpoint") || checkpointReads.incrementAndGet()>=3)) throw failure;
                return super.active(request);
            }
            public Iterator<com.daml.ledger.api.v2.UpdateServiceOuterClass.GetUpdatesResponse> updates(
                    com.daml.ledger.api.v2.UpdateServiceOuterClass.GetUpdatesRequest request) {
                return committed?List.<com.daml.ledger.api.v2.UpdateServiceOuterClass.GetUpdatesResponse>of().iterator():super.updates(request);
            }
        };
        var ticks=new java.util.concurrent.atomic.AtomicLong();
        var sources=new SourceCatalogueLedger("opener",SourceCatalogueLedgerTest.PKG,"user",journal.toRealPath(),server)
                .proofWait(ticks::get,millis->ticks.addAndGet(millis*1000000),1);
        sources.checkpoint();server.reject=!committed;server.lose=committed;
        var log=new ArrayList<String>();
        var ingestion=new JavaSourceIngestion(sources,c->new JavaSourceIngestion.Page(List.of(),"",true),log::add);
        var reads=new ArrayList<String>();
        var rpc=new SourceOpenerLedger.Rpc() {
            public Instant now() { return clock.instant(); }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity) {
                reads.add(entity);return List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("empty opener must not submit"); }
        };
        var proof=new IntakeLedger("opener",SourceCatalogueLedgerTest.PKG,SourceCatalogueLedgerTest.PKG,"gov","user",
                journal.toRealPath(),r->{},(p,m,e)->List.of(),false);
        var opener=new SourceOpenerLedger("opener",SourceCatalogueLedgerTest.PKG,"gov","user",rpc,proof);
        var queue=new SourceOpenerQueue(journal.toRealPath(),opener,Duration.ofDays(21),clock);
        var scheduler=new SourceOpenerScheduler(null,opener,queue,clock);
        var environment=Map.of("INTAKE_LIFECYCLE","incremental","INTAKE_DISCOVERY_MODE","live");
        var config=new Intake.LifecycleConfig(6865,"opener",SourceCatalogueLedgerTest.PKG,SourceCatalogueLedgerTest.PKG,
                "gov","user",journal.toRealPath(),null,"--automatic-source",environment,clock);
        var production=adapters(config,sources,opener,queue,ingestion,scheduler);
        var votes=new java.util.concurrent.atomic.AtomicInteger();
        Intake.LifecycleAdapters wiring=new Intake.LifecycleAdapters() {
            public void sweep() throws java.io.IOException { armed.set(true);production.sweep(); }
            public String openCycle() throws java.io.IOException { return production.openCycle(); }
            public IntakeLifecycleState.LedgerAnchor anchor() {
                return new IntakeLifecycleState.LedgerAnchor() {
                    public String snapshot() { return "test-ledger"; }
                    public void verify(String recorded) { assertEquals("test-ledger",recorded); }
                };
            }
            public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
                try {
                    var constructor=IntakeComposition.class.getDeclaredConstructor(IntakeActions.class,AutoCloseable.class,String.class);
                    constructor.setAccessible(true);
                    return constructor.newInstance(new IntakeActions(catalogue,()->{
                        assertFalse(reads.isEmpty(),"production opener maintenance must precede votes");
                        votes.incrementAndGet();return new DelegatedVoteScanner.Result(List.of());
                    }),null,"fake votes");
                } catch(ReflectiveOperationException failure) { throw new AssertionError(failure); }
            }
            public void close() throws Exception { production.close(); }
        };
        String[] args={"--automatic-source","6865","opener",SourceCatalogueLedgerTest.PKG,SourceCatalogueLedgerTest.PKG,
                "gov","user",journal.toRealPath().toString()};
        var pauses=new java.util.concurrent.atomic.AtomicInteger();
        if(status!=null) {
            var thrown=assertThrows(java.io.IOException.class,()->Intake.explicitLifecycle(args,environment,c->wiring,
                    millis->fail("fatal read must not continue"),code->fail("no exit")));
            Throwable root=thrown;while(root.getCause()!=null) root=root.getCause();
            assertSame(failure,root,"original gRPC failure must survive all wrappers");
            assertFalse(thrown instanceof JavaSourceIngestion.CatalogueUncertainException);
            assertTrue(reads.isEmpty(),"fatal read must not run opener maintenance");
            assertEquals(0,votes.get(),"fatal read must not run votes");
            assertTrue(log.isEmpty(),"fatal read must not be narrated as uncertainty");
            assertEquals(1,server.sends);
            return;
        }
        assertThrows(InterruptedException.class,()->Intake.explicitLifecycle(args,environment,c->wiring,millis->{
            assertEquals(pauses.incrementAndGet(),votes.get());
            reads.clear();
            if(pauses.get()==2) throw new InterruptedException("stop fake worker");
        },code->fail("INCREMENTAL must not exit")));
        assertEquals(2,votes.get());
        assertEquals(2,server.sends,"one initial checkpoint and one uncertain batch, never replay");
        assertEquals(2,log.size());
        assertTrue(log.stream().allMatch(line->line.equals("[Intake] catalogue cycle deferred: CatalogueUncertainException")));
    }
    @Test void productionBatchNeverCommitsCatalogue() throws Exception {
        var server=new SourceCatalogueLedgerTest.Server();
        var sources=new SourceCatalogueLedger("opener",SourceCatalogueLedgerTest.PKG,"user",journal.toRealPath(),server);
        sources.checkpoint();
        int before=server.sends;
        var ingestion=new JavaSourceIngestion(sources,c->new JavaSourceIngestion.Page(List.of(),"",true),line->{});
        var proof=new IntakeLedger("opener",SourceCatalogueLedgerTest.PKG,SourceCatalogueLedgerTest.PKG,"gov","user",
                journal.toRealPath(),r->{},(p,m,e)->List.of(),false);
        var rpc=new SourceOpenerLedger.Rpc() {
            public Instant now() { return Instant.EPOCH; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity) { return List.of(); }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("empty batch must not open"); }
        };
        var opener=new SourceOpenerLedger("opener",SourceCatalogueLedgerTest.PKG,"gov","user",rpc,proof);
        var config=new Intake.LifecycleConfig(6865,"opener",SourceCatalogueLedgerTest.PKG,SourceCatalogueLedgerTest.PKG,
                "gov","user",journal.toRealPath(),null,"--automatic-source",Map.of("INTAKE_LIFECYCLE","batch"),Clock.systemUTC());
        try(var production=adapters(config,sources,opener,null,ingestion,null)) {
            try { production.batch(new IntakeBatchConfig("proposals",1,50)); }
            catch(IllegalArgumentException emptyPartition) { assertTrue(emptyPartition.getMessage().contains("0 batches")); }
            assertEquals(0,server.sends-before,"production BATCH must commit zero catalogue transactions");
        }
    }
}
