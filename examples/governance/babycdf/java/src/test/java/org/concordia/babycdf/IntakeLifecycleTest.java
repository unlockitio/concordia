// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IntakeLifecycleTest {
    @TempDir Path journal;
    final java.util.concurrent.atomic.AtomicReference<String> ledgerInstance=new java.util.concurrent.atomic.AtomicReference<>("ledger-a");
    /** Anchor whose recorded snapshot must still be present on the connected ledger. */
    IntakeLifecycleState.LedgerAnchor instanceAnchor() {
        return new IntakeLifecycleState.LedgerAnchor() {
            public String snapshot() { return ledgerInstance.get(); }
            public void verify(String recorded) throws IOException {
                if (!recorded.equals(ledgerInstance.get()))
                    throw new IOException("FULL checkpoint does not match the connected ledger catalogue state;"
                            + " existing state was not reset");
            }
        };
    }
    IntakeLifecycleState state() throws Exception {
        return new IntakeLifecycleState(journal.toRealPath(),"governor",instanceAnchor());
    }
    @Test void fullCompletesOnceAndReturnsWithoutPause() throws Exception {
        var calls=new AtomicInteger(); var state=state();
        IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,()->{calls.incrementAndGet();return "opened";},
                millis->{fail("FULL must exit");},30000,line->{});
        assertEquals(1,calls.get()); state.requireCompleted();
    }
    @Test void failureDoesNotMarkCompletion() throws Exception {
        var state=state();
        assertThrows(IOException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,
                ()->{throw new IOException("catalogue failed");},millis->{},30000,line->{}));
        assertThrows(IOException.class,state::requireCompleted);
    }
    @Test void failedRepeatFullInvalidatesPreviousCompletion() throws Exception {
        var state=state(); state.complete();
        assertThrows(IOException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,
                ()->{throw new IOException("repeat catalogue failed");},millis->{},30000,line->{}));
        assertThrows(IOException.class,state::requireCompleted);
    }
    @Test void fullRejectsIncompatibleCompletionBeforeCallingSource() throws Exception {
        state().complete();
        var foreign=new IntakeLifecycleState(journal.toRealPath(),"foreign",instanceAnchor());
        assertThrows(IOException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.FULL,foreign,
                ()->{fail("incompatible state must be rejected before catalogue mutation");return "";},millis->{},30000,line->{}));
        state().requireCompleted();
    }
    @Test void incrementalRefusesBeforeCallingSource() throws Exception {
        var state=state();
        assertThrows(IOException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state,
                ()->{fail("source must not run");return "";},millis->{},30000,line->{}));
    }
    @Test void restartPreservesCompletionAndRejectsForeignBinding() throws Exception {
        state().complete(); state().requireCompleted();
        assertThrows(IOException.class,()->new IntakeLifecycleState(journal.toRealPath(),"foreign",instanceAnchor()).requireCompleted());
        state().requireCompleted();
    }
    @Test void sameConfigurationOnADifferentLedgerInstanceIsRefused() throws Exception {
        state().complete(); state().requireCompleted();
        // Same opener, packages and governor; only the connected ledger changed.
        ledgerInstance.set("ledger-b");
        var moved=assertThrows(IOException.class,()->state().requireCompleted());
        assertTrue(moved.getMessage().contains("does not match the connected ledger catalogue state"),moved.getMessage());
        assertTrue(moved.getMessage().contains("existing state was not reset"),moved.getMessage());
        // The receipt is preserved, and returning to the original ledger still works.
        ledgerInstance.set("ledger-a");
        state().requireCompleted();
    }
    @Test void resetCatalogueStateOnTheSameLedgerIsRefused() throws Exception {
        state().complete();
        ledgerInstance.set("ledger-a-after-catalogue-reset");
        assertThrows(IOException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state(),
                ()->{fail("mutation must not run against unmatched ledger state");return "";},millis->{},30000,line->{}));
    }
    @Test void blankOrWhitespaceAnchorIsRejected() throws Exception {
        for (String invalid : java.util.List.of("","  ","a b")) {
            var state=new IntakeLifecycleState(journal.toRealPath(),"governor",new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return invalid; }
                public void verify(String recorded) {}
            });
            assertThrows(IOException.class,state::complete);
        }
    }
    static SourceOpenerQueue.Binding binding(long number) {
        return new SourceOpenerQueue.Binding("org/repo",number,"proposal","cid"+number,1,"finger"+number,"evidence"+number,
                "org/repo/pull/"+number,java.time.Instant.parse("2026-01-01T00:00:00Z"),10+number,"[]","","");
    }
    static Intake.CatalogueState catalogue(java.util.List<Long> opened,boolean attested) {
        return new Intake.CatalogueState() {
            public java.util.List<SourceOpenerQueue.Row> rows() {
                return opened.stream().map(number->new SourceOpenerQueue.Row(binding(number),SourceOpenerQueue.State.proven_open,"")).toList();
            }
            public boolean attested(SourceOpenerQueue.Binding b) { return attested; }
            public boolean governorActive() { return true; }
        };
    }
    @Test void anchorCoversTheOpenedRoundSetAndIgnoresLaterGrowth() throws Exception {
        String atFull=Intake.catalogueAnchor(catalogue(java.util.List.of(184L),true));
        assertEquals(atFull,Intake.catalogueAnchor(catalogue(java.util.List.of(184L),true)));
        // A clone or reset that lost the opened round yields a different digest.
        assertNotEquals(atFull,Intake.catalogueAnchor(catalogue(java.util.List.of(),true)));
        // Rounds opened later are allowed: the recorded set is a subset check, not equality.
        Intake.requireOpenedRoundsStillAttested(catalogue(java.util.List.of(184L,185L,186L),true));
        var unattested=catalogue(java.util.List.of(184L),false);
        var missing=assertThrows(IOException.class,()->Intake.requireOpenedRoundsStillAttested(unattested));
        assertTrue(missing.getMessage().contains("not attested by the connected ledger"),missing.getMessage());
    }
    /**
     * F2 regression: after FULL, INCREMENTAL progress grows the state. New sources are catalogued
     * (past the 50-entry inventory bound that inventory() refuses), new rounds are opened and one
     * completes. A restart must still accept the checkpoint.
     */
    @Test void restartSucceedsAfterRealIngestionOfMoreThanFiftyCatalogueItems() throws Exception {
        var ledger=new JavaSourceIngestionTest.Ledger();
        var original=JavaSourceIngestionTest.observation();
        var catalogued=new java.util.ArrayList<SourceObservation>();
        // 120 real observations, committed through the actual JavaSourceIngestion sweep in pages of
        // 50, which is above the 50-entry bound that SourceOpenerLedger.inventory() refuses.
        for (long number=200;number<320;number++)
            catalogued.add(JavaSourceIngestionTest.changed(original,number,SourceObservation.Kind.PROPOSAL,
                    "body-"+number,original.updatedAt(),original.observedAt()));
        var pages=new java.util.ArrayDeque<java.util.List<SourceObservation>>();
        for (int from=0;from<catalogued.size();from+=50)
            pages.add(catalogued.subList(from,Math.min(from+50,catalogued.size())));
        JavaSourceIngestion.Discovery source=checkpoint->{
            var page=pages.poll();
            return page==null?new JavaSourceIngestion.Page(java.util.List.of(),"",true)
                    :new JavaSourceIngestion.Page(page,pages.isEmpty()?"":"cursor-"+pages.size(),pages.isEmpty());
        };
        var openedAtFull=java.util.List.of(new SourceOpenerQueue.Row(binding(184),SourceOpenerQueue.State.proven_open,""));
        var anchor=Intake.ledgerAnchor(rowsOf(openedAtFull.toArray(new SourceOpenerQueue.Row[0])));
        var state=new IntakeLifecycleState(journal.toRealPath(),"governor",anchor);
        IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,()->"catalogued",millis->fail("FULL must not pause"),30000,line->{});
        // Real ingestion after FULL: 120 items land on the ledger fake.
        new JavaSourceIngestion(ledger,source,line->{}).completeSweep();
        assertEquals(120,ledger.items.size(),"real sweep must have catalogued more than fifty items");
        // The restart still succeeds: the anchor never consults inventory().
        new IntakeLifecycleState(journal.toRealPath(),"governor",anchor).requireCompleted();
    }
    @Test void emptyAnchorIsRefusedWhenTheBoundGovernorIsAbsent() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(journal.toRealPath());
        assertTrue(fixture.governorActive(true),"governor must be visible on the original ledger");
        var present=Intake.ledgerAnchor(emptyCatalogue(true));
        var state=new IntakeLifecycleState(journal.toRealPath(),"governor",present);
        state.complete();
        state.requireCompleted();
        // Same empty-anchor receipt, ledger without the bound governor: refused, state not reset.
        var absent=new IntakeLifecycleState(journal.toRealPath(),"governor",Intake.ledgerAnchor(emptyCatalogue(false)));
        var refusal=assertThrows(IOException.class,absent::requireCompleted);
        assertTrue(refusal.getMessage().contains("bound governor"),refusal.getMessage());
        assertTrue(refusal.getMessage().contains("existing state was not reset"),refusal.getMessage());
        state.requireCompleted();
        assertFalse(fixture.governorActive(false),"real adapter must report an absent governor");
    }
    static Intake.CatalogueState emptyCatalogue(boolean governor) {
        return new Intake.CatalogueState() {
            public java.util.List<SourceOpenerQueue.Row> rows() { return java.util.List.of(); }
            public boolean attested(SourceOpenerQueue.Binding b) { return true; }
            public boolean governorActive() { return governor; }
        };
    }
    @Test void restartSucceedsAfterCataloguingAndOpeningGrowBeyondTheInventoryBound() throws Exception {
        var openedAtFull=new java.util.ArrayList<SourceOpenerQueue.Row>();
        openedAtFull.add(new SourceOpenerQueue.Row(binding(184),SourceOpenerQueue.State.proven_open,""));
        var live=new java.util.ArrayList<>(openedAtFull);
        Intake.LifecycleAdapters adapters=new Intake.LifecycleAdapters() {
            public void sweep() {}
            public String openCycle() { return "idle"; }
            public IntakeLifecycleState.LedgerAnchor anchor() {
                // The real production anchor, over a catalogue view that grows between calls.
                return Intake.ledgerAnchor(new Intake.CatalogueState() {
                    public java.util.List<SourceOpenerQueue.Row> rows() { return java.util.List.copyOf(live); }
                    public boolean attested(SourceOpenerQueue.Binding b) { return true; }
                    public boolean governorActive() { return true; }
                });
            }
            public IntakeComposition composition(IntakeActions.Catalogue catalogue) throws IOException {
                return IntakeComposition.configured(java.util.Map.of(),6865,"opener","impl","governor","user",journal.toRealPath(),catalogue);
            }
            public void close() {}
        };
        assertTrue(Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),config->adapters,
                millis->fail("FULL must not pause")));
        // Growth after FULL: 120 catalogued items (inventory() would throw above 50), 60 further
        // rounds opened, and the original round completes with its proposalCid cleared.
        live.set(0,new SourceOpenerQueue.Row(binding(184),SourceOpenerQueue.State.completed,""));
        for (long number=300;number<360;number++)
            live.add(new SourceOpenerQueue.Row(binding(number),SourceOpenerQueue.State.proven_open,""));
        assertThrows(InterruptedException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),
                config->adapters,millis->{throw new InterruptedException("stop fake worker");}));
        // A clone that never opened the FULL-time round is still refused through the real anchor.
        live.clear();
        for (long number=300;number<360;number++)
            live.add(new SourceOpenerQueue.Row(binding(number),SourceOpenerQueue.State.proven_open,""));
        var clone=assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),
                config->adapters,millis->fail("no cycle may run")));
        assertTrue(clone.getMessage().contains("recorded as opened by FULL is absent or unattested"),clone.getMessage());
    }
    @Test void anchorExcludesProposalCidAndCompletionState() throws Exception {
        var open=new SourceOpenerQueue.Row(binding(184),SourceOpenerQueue.State.proven_open,"");
        var completed=new SourceOpenerQueue.Row(binding(184),SourceOpenerQueue.State.completed,"");
        // proposalCid is cleared on completion and is deliberately not part of the digest, so an
        // opened round that later completes must not move the anchor.
        assertEquals(Intake.catalogueAnchor(rowsOf(open)),Intake.catalogueAnchor(rowsOf(completed)));
    }
    /**
     * F1 regression: the real SourceOpenerLedger receipt lookup, over a fake RPC that reports an
     * ACTIVE proposal for the round. The old anchor called proof(binding), which resolves to
     * proof(b, Optional.empty()) and throws "active proposal deadline provenance unavailable",
     * so FULL could never checkpoint while a voting window was open.
     */
    @Test void realProofPathSucceedsOnAnActiveProposalWithItsPersistedDeadline() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(journal.toRealPath());
        // The round is genuinely open: an AgendaProposal with closesAt is active on the fake ledger.
        var attested=fixture.attestWithDeadline();
        assertTrue(attested,"real proof path must succeed for an active proposal with its deadline");
        // Companion: the same input through the Optional.empty() path, which the old anchor used,
        // refuses for want of deadline provenance. The new path never takes it.
        var withoutDeadline=assertThrows(IOException.class,fixture::attestWithoutDeadline);
        assertTrue(withoutDeadline.getMessage().contains("deadline provenance unavailable"),withoutDeadline.getMessage());
    }
    @Test void realOpenerAttestationDoesNotThrowWhileAVotingWindowIsOpen() throws Exception {
        var binding=binding(184);
        var rows=new java.util.HashMap<String,java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>>();
        rows.put("AgendaRoundReceipt",java.util.List.of(receiptEvent(binding.roundId())));
        rows.put("AgendaProposal",java.util.List.of(receiptEvent(binding.roundId())));
        var opener=new SourceOpenerLedger("opener","a".repeat(64),"gov","user",
                new SourceOpenerLedger.Rpc() {
                    public java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity) {
                        return rows.getOrDefault(entity,java.util.List.of());
                    }
                    public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) {}
                    public java.time.Instant now() { return java.time.Instant.parse("2026-01-01T00:00:00Z"); }
                },
                new IntakeLedger("opener","a".repeat(64),"b".repeat(64),"gov","user",journal.toRealPath(),
                        r->{},(p,m,e)->java.util.List.of(),false));
        // Existence only: no deadline provenance is required, and the active-proposal path is never entered.
        assertTrue(opener.receiptExists(binding));
        // Drive the same attestation through the anchor's own verification, with the round recorded
        // as opened; it must complete rather than throw.
        Intake.requireOpenedRoundsStillAttested(new Intake.CatalogueState() {
            public java.util.List<SourceOpenerQueue.Row> rows() {
                return java.util.List.of(new SourceOpenerQueue.Row(binding,SourceOpenerQueue.State.proven_open,""));
            }
            public boolean attested(SourceOpenerQueue.Binding b) throws IOException { return opener.receiptExists(b); }
            public boolean governorActive() { return true; }
        });
        // The deadline-less proof path still throws for this same input, which is what the old
        // anchor called and why FULL could not checkpoint while a window was open. The exact
        // message varies with how far the proof path gets on a synthetic binding, so assert only
        // that it fails where receiptExists succeeds.
        assertThrows(IOException.class,()->opener.proof(binding));
    }
    static com.daml.ledger.api.v2.EventOuterClass.CreatedEvent receiptEvent(String roundId) {
        return com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("cid-"+roundId)
                .setCreateArguments(com.daml.ledger.api.v2.ValueOuterClass.Record.newBuilder()
                        .addFields(IntakeLedger.f("roundId",IntakeLedger.txt(roundId))))
                .build();
    }
    static Intake.CatalogueState rowsOf(SourceOpenerQueue.Row... rows) {
        return new Intake.CatalogueState() {
            public java.util.List<SourceOpenerQueue.Row> rows() { return java.util.List.of(rows); }
            public boolean attested(SourceOpenerQueue.Binding b) { return true; }
            public boolean governorActive() { return true; }
        };
    }
    @Test void legacyJournalIsPreservedDuringFullMigration() throws Exception {
        Files.writeString(journal.resolve("existing.intent"),"keep");
        state().complete();
        assertEquals("keep",Files.readString(journal.resolve("existing.intent")));
    }
    @Test void incrementalObservesChangesAfterFullAndContinues() throws Exception {
        var version=new AtomicInteger(1); var observed=new AtomicInteger(); var state=state();
        IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,()->"v"+version.get(),millis->{},30000,line->{});
        version.set(2);
        assertThrows(InterruptedException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state,
                ()->{observed.set(version.get());return "changed";},millis->{throw new InterruptedException("stop fake worker");},30000,line->{}));
        assertEquals(2,observed.get());
    }
    @Test void sourceSweepHandoffRetainsInterveningChangesAndSkipsUnchangedItems() throws Exception {
        var ledger=new JavaSourceIngestionTest.Ledger();
        var original=JavaSourceIngestionTest.observation();
        var current=new java.util.concurrent.atomic.AtomicReference<>(original);
        var changes=new java.util.ArrayList<String>();
        JavaSourceIngestion.Discovery source=checkpoint->new JavaSourceIngestion.Page(java.util.List.of(current.get()),"",true);
        IntakeActions.Catalogue catalogue=()->{
            new JavaSourceIngestion(ledger,source,changes::add).completeSweep(); return "catalogued";
        };
        IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state(),catalogue,millis->{fail("FULL must exit");},30000,line->{});
        current.set(JavaSourceIngestionTest.changed(original,184,original.kind(),"intervening change",
                original.updatedAt().plusSeconds(1),original.observedAt().plusSeconds(1)));
        for(int restart=0;restart<2;restart++) {
            assertThrows(InterruptedException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state(),
                    catalogue,millis->{throw new InterruptedException("stop fake worker");},30000,line->{}));
        }
        assertEquals(java.util.List.of("Proposal #184 added","Proposal #184 updated"),changes);
        assertEquals(2,ledger.items.get(184L).version());
        assertTrue(ledger.submitted.page().items().isEmpty());
    }
    @Test void incrementalRestartReusesVoteJournalAndNeverInventsMissingVote() throws Exception {
        state().complete();
        var ledger=new DelegatedVoteServiceTest.Fake();
        for(int restart=0;restart<2;restart++) {
            var service=new DelegatedVoteService(ledger,new DelegatedVoteJournal(journal.toRealPath()));
            assertThrows(InterruptedException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state(),()->{
                ledger.run(service); return "processed";
            },millis->{throw new InterruptedException("stop fake worker");},30000,line->{}));
        }
        assertEquals(1,ledger.submissions);
        assertEquals(1,ledger.state.receipts().size());
        var subject=ledger.state.proposal().subject();
        var absent=new GitVoteTableInputs.RoundInputs("round",AttributedVoteInputs.prepare(subject,"run",ledger.config,
                false,true,java.util.List.of()));
        var service=new DelegatedVoteService(ledger,new DelegatedVoteJournal(journal.toRealPath()));
        assertTrue(absent.inputs().ballots().isEmpty());
        var outcome=service.record("opener","auth","proposal",ledger.config,absent);
        assertEquals(DelegatedVoteService.Status.NO_PARTICIPANTS,outcome.status());
        assertEquals(1,ledger.submissions);
    }
    /** Records what the real explicitLifecycle entry point actually drives, with no live stack. */
    static final class WiringFake implements Intake.LifecycleAdapters {
        final java.util.List<String> calls=new java.util.ArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<String> anchor;
        final java.util.List<String> openResults;
        final Path journal;
        int openIndex; boolean closed; int compositions;
        WiringFake(java.util.concurrent.atomic.AtomicReference<String> anchor,java.util.List<String> openResults,Path journal) {
            this.anchor=anchor; this.openResults=openResults; this.journal=journal;
        }
        public void sweep() { calls.add("sweep"); }
        public String openCycle() {
            String result=openResults.get(Math.min(openIndex++,openResults.size()-1));
            calls.add("open:"+result); return result;
        }
        public IntakeLifecycleState.LedgerAnchor anchor() {
            return new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return anchor.get(); }
                public void verify(String recorded) throws IOException {
                    if (!recorded.equals(anchor.get()))
                        throw new IOException("FULL checkpoint does not match the connected ledger catalogue state;"
                                + " existing state was not reset");
                }
            };
        }
        public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
            compositions++;
            // Empty environment: the delegated action is disabled before any RPC is opened.
            return IntakeComposition.configured(java.util.Map.of(),6865,"opener","impl","governor","user",journal,catalogue);
        }
        public void close() { closed=true; calls.add("close"); }
    }
    String[] lifecycleArgs() throws Exception {
        return new String[]{"--automatic-source","6865","opener","impl","demo","governor","user",journal.toRealPath().toString()};
    }
    java.util.Map<String,String> lifecycleEnv(String lifecycle) {
        return java.util.Map.of("INTAKE_LIFECYCLE",lifecycle,"INTAKE_DISCOVERY_MODE","live");
    }
    WiringFake wiring(java.util.List<String> openResults) throws Exception {
        return new WiringFake(ledgerInstance,openResults,journal.toRealPath());
    }
    /** Same configuration binding the real entry point derives from lifecycleArgs(). */
    IntakeLifecycleState productionState() throws Exception {
        return new IntakeLifecycleState(journal.toRealPath(),"opener\nimpl\ndemo\ngovernor",instanceAnchor());
    }
    @Test void productionWiringFullSweepsOpensCheckpointsAndExitsWithoutDelegation() throws Exception {
        var adapters=wiring(java.util.List.of("opened","idle"));
        assertTrue(Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),config->adapters,
                millis->fail("FULL must not pause")));
        assertEquals(java.util.List.of("sweep","open:opened","open:idle","close"),adapters.calls);
        assertEquals(0,adapters.compositions,"FULL must construct no delegated adapters");
        assertTrue(adapters.closed);
        productionState().requireCompleted();
    }
    @Test void productionWiringIncrementalFailsOnABlockedOrUncertainCycle() throws Exception {
        for (String result : java.util.List.of("blocked", "proof-pending")) {
            var adapters=wiring(java.util.List.of(result));
            var failure=assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),
                    config->adapters,millis->{ throw new InterruptedException("a clean cycle would pause"); }));
            assertTrue(failure.getMessage().contains(result),failure.getMessage());
        }
    }
    @Test void productionWiringFullDoesNotCheckpointOnAPendingHeadRetry() throws Exception {
        var adapters=wiring(java.util.List.of("head-retry"));
        assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),
                config->adapters,millis->fail("FULL must not pause")));
        assertThrows(IOException.class,()->productionState().requireCompleted());
        assertTrue(adapters.closed,"adapters must close on failure");
    }
    @Test void productionWiringFullDoesNotCheckpointWhenOpeningIsIncomplete() throws Exception {
        var adapters=wiring(java.util.List.of("proof-pending"));
        var failure=assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),
                config->adapters,millis->fail("FULL must not pause")));
        assertTrue(failure.getMessage().contains("catalogue opening incomplete"),failure.getMessage());
        assertThrows(IOException.class,()->productionState().requireCompleted());
        assertTrue(adapters.closed,"adapters must close on failure");
    }
    @Test void productionWiringIncrementalRunsFromCheckpointAndRestartsCleanly() throws Exception {
        var full=wiring(java.util.List.of("opened","idle"));
        Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),config->full,millis->fail("FULL must not pause"));
        productionState().requireCompleted();
        for (int restart=0;restart<2;restart++) {
            var incremental=wiring(java.util.List.of("idle"));
            assertThrows(InterruptedException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),
                    config->incremental,millis->{throw new InterruptedException("stop fake worker");}));
            assertEquals(java.util.List.of("sweep","open:idle","close"),incremental.calls);
            assertEquals(1,incremental.compositions,"INCREMENTAL composes the delegated action");
            assertTrue(incremental.closed);
            productionState().requireCompleted();
        }
    }
    @Test void productionWiringIncrementalRefusesWhenLedgerStateMovedAfterFull() throws Exception {
        var full=wiring(java.util.List.of("idle"));
        Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("full"),config->full,millis->fail("FULL must not pause"));
        ledgerInstance.set("ledger-b");
        var moved=wiring(java.util.List.of("idle"));
        var refusal=assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),
                config->moved,millis->fail("no cycle may run")));
        assertTrue(refusal.getMessage().contains("does not match the connected ledger catalogue state"),refusal.getMessage());
        assertTrue(moved.calls.stream().noneMatch(call->call.startsWith("sweep")||call.startsWith("open:")),moved.calls.toString());
        assertEquals(0,moved.compositions);
        assertTrue(moved.closed);
    }
    @Test void incrementalUnhandledCatalogueFailuresRemainFatal() throws Exception {
        productionState().complete();
        for(String failure:java.util.List.of("round evidence conflict round=round fields=pinJson","uncertain source commit; proof required","corrupt opener journal")) {
            var adapters=new Intake.LifecycleAdapters() {
                public void sweep() throws IOException { throw new IOException(failure); }
                public String openCycle() { return "idle"; }
                public IntakeLifecycleState.LedgerAnchor anchor() { return instanceAnchor(); }
                public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
                    return IntakeComposition.configured(Map.of(),6865,"opener","impl","governor","user",journal,catalogue);
                }
                public void close() { }
            };
            var error=assertThrows(IOException.class,()->Intake.explicitLifecycle(lifecycleArgs(),lifecycleEnv("incremental"),config->adapters,
                millis->fail("unhandled catalogue failure must stop")));
            assertEquals(failure,error.getMessage());
            assertInstanceOf(IOException.class,error.getCause());
            assertEquals(failure,error.getCause().getMessage());
        }
    }
    @Test void mainFactoryKeepsUnsetInvocationAndBootstrapsMissingCheckpoint() throws Exception {
        assertFalse(Intake.explicitLifecycle(new String[0],Map.of()));
        String[] args={"--integrated-demo","6865","opener","impl","demo","governor","user",journal.toRealPath().toString()};
        // S6: INCREMENTAL no longer refuses without a FULL checkpoint. Batches replace the cold
        // FULL, so a cold journal bootstraps from the ledger's attested state and then runs its
        // ordinary bounded cycle. It is the cycle's pause that stops this test, not a refusal.
        var bootstrapping=wiring(java.util.List.of("idle"));
        assertThrows(InterruptedException.class,()->Intake.explicitLifecycle(args,lifecycleEnv("incremental"),
                config->bootstrapping,millis->{throw new InterruptedException("stop fake worker");}));
        // The bootstrap wrote a real checkpoint, so the ordinary strict path now accepts it.
        productionState().requireCompleted();
        // Fixture discovery is refused for explicit lifecycles before any checkpoint work.
        var fixture=assertThrows(IllegalArgumentException.class,()->Intake.explicitLifecycle(args,
                Map.of("INTAKE_LIFECYCLE","incremental","INTAKE_DISCOVERY_MODE","fixture"),
                config->{throw new IOException("adapters must not be built");},millis->{}));
        assertTrue(fixture.getMessage().contains("requires a real source catalogue"),fixture.getMessage());
        assertEquals(IntakeLifecycle.FULL,IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE","full","INTAKE_DISCOVERY_MODE","fixture")));
        assertThrows(IllegalArgumentException.class,()->IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE","")));
    }
}
