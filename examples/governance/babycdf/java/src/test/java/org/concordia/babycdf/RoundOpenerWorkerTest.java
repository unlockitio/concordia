// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RoundOpenerWorkerTest {
    @TempDir Path root;

    @Test void positiveCliConfigurationLoadsImmutableManifestAndGuardedFactory() throws Exception {
        String pkg = "a".repeat(64);
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                pkg, pkg, "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "b".repeat(64), false, true), List.of()));
        var file = root.resolve("cohort");
        CatalogueCohortManifest.persist(file, manifest);
        String[] args = {"--cohort", "6865", "owner", pkg, pkg, "gov", "user", root.toRealPath().toString(),
                file.toString(), "proposals", "0", "50", "ALL"};
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        RoundOpenerCli.run(args, java.util.Map.of("INTAKE_LIFECYCLE", "batch"), (loaded, journal, factory) -> {
            assertEquals(manifest, loaded);
            assertEquals(root.toRealPath(), journal);
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            var rpc = factory.openerRpc(new SourceOpenerLedger.Rpc() {
                public java.time.Instant now() { return java.time.Instant.EPOCH; }
                public java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module, String entity) {
                    reads.incrementAndGet(); return List.of();
                }
                public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("no effect"); }
            });
            assertTrue(rpc.active("Cap.Examples.BabyCdf.RuleVote", "AgendaRoundReceipt").isEmpty());
            assertEquals(1, reads.get());
            var effects = new java.util.ArrayList<com.daml.ledger.api.v2.CommandsOuterClass.Commands>();
            var command = com.daml.ledger.api.v2.CommandsOuterClass.Commands.newBuilder().addActAs("owner").addCommands(
                    com.daml.ledger.api.v2.CommandsOuterClass.Command.newBuilder().setExercise(
                            com.daml.ledger.api.v2.CommandsOuterClass.ExerciseCommand.newBuilder()
                                    .setTemplateId(IntakeLedger.id(pkg, "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor"))
                                    .setContractId("gov").setChoice("ProposeAgenda"))).build();
            factory.submission(effects::add).submit(command);
            assertEquals(List.of(command), effects);
            calls.incrementAndGet();
        });
        assertEquals(1, calls.get());
        for (String role : List.of("vote-importer", "historical-attestor")) {
            RoundOpenerCli.Execution execution = (loaded, journal, factory) -> {
                assertEquals(manifest, loaded);
                var scoped = factory.openerRpc(new SourceOpenerLedger.Rpc() {
                    public java.time.Instant now() { return java.time.Instant.EPOCH; }
                    public java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module, String entity) {
                        fail("foreign opener read reached downstream"); return List.of();
                    }
                    public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("no effect"); }
                });
                assertThrows(java.io.IOException.class, () -> scoped.active("module", "entity"));
                String module = role.equals("vote-importer") ? "Cap.Examples.BabyCdf.DelegatedVote" : "Cap.Examples.BabyCdf.HistoricalDecider";
                String entity = role.equals("vote-importer") ? "ActiveIntakeAuthorization" : "ActiveHistoricalDeciderAuthorization";
                String choice = role.equals("vote-importer") ? "RecordDelegatedVote" : "RecordHistoricalDecision";
                var effects = new java.util.ArrayList<com.daml.ledger.api.v2.CommandsOuterClass.Commands>();
                var command = com.daml.ledger.api.v2.CommandsOuterClass.Commands.newBuilder().addActAs("owner").addCommands(
                        com.daml.ledger.api.v2.CommandsOuterClass.Command.newBuilder().setExercise(
                                com.daml.ledger.api.v2.CommandsOuterClass.ExerciseCommand.newBuilder()
                                        .setTemplateId(IntakeLedger.id(pkg, module, entity)).setContractId("authority").setChoice(choice))).build();
                factory.submission(effects::add).submit(command);
                assertEquals(List.of(command), effects);
                calls.incrementAndGet();
            };
            if (role.equals("vote-importer")) VoteImporterCli.run(args, java.util.Map.of(), execution);
            else HistoricalAttestorCli.run(args, java.util.Map.of(), execution);
        }
        assertEquals(3, calls.get());
        args[5] = "foreign-governor";
        assertThrows(java.io.IOException.class, () -> RoundOpenerCli.configured(args, java.util.Map.of(),
                (loaded, journal, factory) -> fail("context mismatch must precede factory execution")));
    }

    @Test void staleOriginalCredentialIsHeldWithoutCollectionOrSubmission() throws Exception {
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true),
                List.of(new CatalogueGenerationView.Source(1, "archived-original", "d".repeat(64)))));
        var ledger = new SourceOpenerQueueTest.Ledger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger);
             var worker = new RoundOpenerWorker(root.resolve("held.progress"), manifest, source -> false,
                     source -> fail("stale source must not recollect or substitute"), queue, ledger, null)) {
            worker.step(50);
            assertEquals(0, ledger.opens);
            assertTrue(queue.snapshot().isEmpty());
        }
    }

    @Test void sourceHttpFailureDoesNotStarveFollowingCohortMember() throws Exception {
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 50, "ALL");
        var sources = List.of(new CatalogueGenerationView.Source(1, "one", "d".repeat(64)),
                new CatalogueGenerationView.Source(2, "two", "e".repeat(64)));
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true), sources));
        var visited = new java.util.ArrayList<Long>();
        var ledger = new SourceOpenerQueueTest.Ledger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger);
             var worker = new RoundOpenerWorker(root.resolve("http.progress"), manifest, source -> true,
                     source -> {
                         visited.add(source.number());
                         if (source.number() == 1) throw new SourceHttpFailure(new GitHubDiscovery.Response(503,
                                 List.of(), new java.io.ByteArrayInputStream(new byte[0]), java.util.Map.of()), java.time.Clock.systemUTC());
                     }, queue, ledger, null)) {
            assertEquals(2, worker.step(50));
            assertEquals(List.of(1L, 2L), visited);
            assertEquals(0, ledger.opens);
        }
    }

    @Test void ledgerFailureIsFatalAndLeavesIntentForAuthoritativeRecovery() throws Exception {
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true),
                List.of(new CatalogueGenerationView.Source(1, "original", "d".repeat(64)))));
        var ledger = new SourceOpenerQueueTest.Ledger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger);
             var worker = new RoundOpenerWorker(root.resolve("fatal.progress"), manifest, source -> true,
                     source -> { throw new java.io.IOException("ledger authority unavailable"); }, queue, ledger, null)) {
            assertEquals("ledger authority unavailable", assertThrows(java.io.IOException.class,
                    () -> worker.step(50)).getMessage());
            assertEquals(0, ledger.opens);
        }
        try (var progress = new CatalogueWorkerProgress(root.resolve("fatal.progress"), manifest, WorkerRole.ROUND_OPENER)) {
            assertEquals(CatalogueWorkerProgress.State.IN_FLIGHT, progress.states().getFirst());
        }
    }

    @Test void explicitOpeningBudgetRejectsZero() throws Exception {
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 1, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true), List.of()));
        var ledger = new SourceOpenerQueueTest.Ledger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger);
             var worker = new RoundOpenerWorker(root.resolve("budget.progress"), manifest, source -> true,
                     source -> fail("empty selection"), queue, ledger, null)) {
            assertThrows(IllegalArgumentException.class, () -> worker.openingBudget(0));
            worker.openingBudget(1).step(1);
            assertEquals(0, worker.newOpenings());
        }
    }

    @Test void explicitRolesRejectMissingConfigurationBeforeConnections() {
        for (String role : List.of("round-opener", "vote-importer", "historical-attestor")) {
            var failure = assertThrows(java.io.IOException.class,
                    () -> Intake.main(new String[]{"--worker-role", role}));
            assertTrue(failure.getMessage().contains(role.equals("round-opener") ? "--cohort" : "--rounds"));
        }
    }

    @Test void actualOpenerSubmissionCreatesReceiptActionAndDeadlineBoundProof() throws Exception {
        var fixture = new SourceOpenerRealProofFixture(root.toRealPath());
        assertTrue(fixture.attestWithDeadline());
        assertNotNull(fixture.openedRound());
        assertEquals(184, fixture.openedRound().number());
        var manifest = fixture.sharedManifest();
        assertEquals(fixture.openedRound().credentialCid(), manifest.cohort().sources().getFirst().contractId());
        assertEquals(fixture.openedRound().fingerprint(), manifest.cohort().sources().getFirst().fingerprint());
        assertFalse(fixture.createdRows("AgendaProposal").getFirst().getContractId().isBlank());
    }

    @Test void explicitCliRejectsAbsentCohortWithoutLegacyFallback() {
        var failure = assertThrows(java.io.IOException.class,
                () -> Intake.main(new String[]{"--worker-role", "round-opener", "--automatic-source"}));
        assertTrue(failure.getMessage().contains("--cohort"));
        assertTrue(failure.getMessage().contains("deprecated bundled Intake is unavailable"));
    }

    @Test void queueEffectIsReconciledAcrossWorkerRestartWithoutOpeningOutsideCohort() throws Exception {
        var fixture = new SourceOpenerQueueTest();
        var ready = fixture.ready(1);
        var binding = fixture.binding(ready);
        var other = fixture.ready(2);
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true),
                List.of(new CatalogueGenerationView.Source(1, binding.credentialCid(), binding.fingerprint()))));
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(other, fixture.binding(other));
            var progress = root.resolve("progress");
            RoundOpenerWorker.Collection collection = source -> queue.enqueue(ready, binding);
            try (var worker = new RoundOpenerWorker(progress, manifest, source -> true,
                    collection, queue, ledger, null)) {
                assertEquals(1, worker.step(50));
                assertEquals(1, ledger.opens);
                assertTrue(ledger.proof(binding).isPresent());
                assertEquals(SourceOpenerQueue.State.queued, queue.snapshot().stream()
                        .filter(row -> row.binding().number() == 2).findFirst().orElseThrow().state());
            }
            try (var worker = new RoundOpenerWorker(progress, manifest, source -> true,
                    source -> fail("completed cohort must not recollect"), queue, ledger, null)) {
                worker.step(50);
                assertEquals(1, ledger.opens);
            }
        }
    }
}
