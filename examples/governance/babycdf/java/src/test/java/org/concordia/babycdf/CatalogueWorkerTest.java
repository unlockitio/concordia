// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueWorkerTest {
    @TempDir Path root;
    static class CapturingServer extends SourceCatalogueLedgerTest.Server {
        final List<CommandsOuterClass.Commands> submitted = new ArrayList<>();
        @Override public TransactionOuterClass.Transaction submit(
                CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws IOException {
            submitted.add(request.getCommands());
            long resumedGeneration = -1;
            for (var event : active)
                if (event.getTemplateId().getEntityName().equals("SourceCheckpoint")
                        && IntakeLedger.field(event.getCreateArguments(), "inProgress").getBool())
                    resumedGeneration = IntakeLedger.number(event.getCreateArguments(), "generation");
            String previousFingerprint = "";
            for (var event : active)
                if (event.getTemplateId().getEntityName().equals("SourceCheckpoint")
                        && IntakeLedger.field(event.getCreateArguments(), "inProgress").getBool())
                    previousFingerprint = IntakeLedger.text(event.getCreateArguments(), "scanFingerprint");
            var command = request.getCommands().getCommands(0);
            String correctedFingerprint = null;
            if (command.hasExercise()) {
                var observations = IntakeLedger.field(command.getExercise().getChoiceArgument().getRecord(), "items")
                        .getList().getElementsList();
                var digests = new ArrayList<String>();
                for (var observation : observations)
                    digests.add(SourceCatalogueDigest.text(SourceCatalogueDigest.digest(observation.getRecord())));
                correctedFingerprint = SourceObservation.hash("(" + SourceCatalogueDigest.text(previousFingerprint)
                        + ",[" + String.join(",", digests) + "])");
            }
            long previousHigh = 0;
            for (var event : active)
                if (event.getTemplateId().getEntityName().equals("SourceCheckpoint"))
                    previousHigh = Math.max(previousHigh, IntakeLedger.number(event.getCreateArguments(), "highWater"));
            boolean lost = lose;
            lose = false;
            var transaction = super.submit(request);
            lose = lost;
            var corrected = transaction.toBuilder().clearEvents();
            for (var event : transaction.getEventsList()) {
                if (event.hasCreated() && event.getCreated().getTemplateId().getEntityName().equals("SourceCheckpoint")) {
                    var created = event.getCreated();
                    var record = created.getCreateArguments();
                    long high = Math.max(previousHigh, IntakeLedger.number(record, "highWater"));
                    long generation = resumedGeneration < 0 ? IntakeLedger.number(record, "generation") : resumedGeneration;
                    boolean progress = IntakeLedger.field(record, "inProgress").getBool();
                    var replacement = created.toBuilder().setCreateArguments(SourceCatalogueLedgerTest.checkpoint(
                            generation, IntakeLedger.text(record, "pageToken"), progress,
                            resumedGeneration >= 0 && !progress ? generation : IntakeLedger.number(record, "completedFullGeneration"),
                            correctedFingerprint == null ? IntakeLedger.text(record, "scanFingerprint") : correctedFingerprint, high)).build();
                    active.removeIf(row -> row.getContractId().equals(created.getContractId()));
                    active.add(replacement);
                    corrected.addEvents(event.toBuilder().setCreated(replacement));
                } else corrected.addEvents(event);
            }
            var result = corrected.build();
            history.set(history.size() - 1, result);
            if (lost) throw new IOException("lost response");
            return result;
        }
    }
    private CatalogueWorker worker(Path journal, CapturingServer server, List<String> log) {
        return new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(),
                Set.of(SourceCatalogueLedgerTest.PKG)).cataloguer("opener", SourceCatalogueLedgerTest.PKG,
                SourceCatalogueLedgerTest.PKG, "user", journal, server,
                checkpoint -> new JavaSourceIngestion.Page(List.of(SourceCatalogueCodecTest.sample()), "", true),
                log::add);
    }
    private static void onlyCatalogue(CapturingServer server) {
        assertFalse(server.submitted.isEmpty());
        for (var commands : server.submitted) for (var command : commands.getCommandsList()) {
            if (command.hasCreate()) assertEquals("SourceCheckpoint", command.getCreate().getTemplateId().getEntityName());
            else {
                assertEquals("SourceCheckpoint", command.getExercise().getTemplateId().getEntityName());
                assertEquals("CommitBatch", command.getExercise().getChoice());
            }
        }
    }
    @Test void actualFactoryFullAndIncrementalSubmitOnlyCatalogueCommands() throws Exception {
        Path journal = Files.createDirectory(root.resolve("journal"));
        var server = new CapturingServer();
        var log = new ArrayList<String>();
        try (var worker = worker(journal, server, log)) {
            worker.run(IntakeLifecycle.FULL, journal, 30000, millis -> fail("FULL must terminate"));
            assertTrue(log.stream().anyMatch(line -> line.contains("complete sources=1")));
            assertThrows(InterruptedException.class, () -> worker.run(IntakeLifecycle.INCREMENTAL,
                    journal, 30000, millis -> { throw new InterruptedException("bounded test stop"); }));
            var context = new CatalogueCohortManifest.Context(SourceCatalogueCodec.REPOSITORY, "governor", "opener",
                    SourceCatalogueLedgerTest.PKG, SourceCatalogueLedgerTest.PKG, "all", 0, 50, "ALL");
            var first = worker.captureBatch(journal.resolve("batch"), context, 200).orElseThrow();
            assertEquals(1, first.cohort().sources().size());
            assertTrue(worker.held(first).isEmpty());
            server.active.removeIf(event -> event.getTemplateId().getEntityName().equals("SourceCheckpoint"));
            server.active.add(SourceCatalogueLedgerTest.created("new-generation", "SourceCheckpoint",
                    SourceCatalogueLedgerTest.checkpoint(9, "", false, 9, "e".repeat(64), 7)));
            assertEquals(first, worker.captureBatch(journal.resolve("batch"), context, 200).orElseThrow());
        }
        onlyCatalogue(server);
    }
    @Test void configuredDefaultIncrementalBootstrapsEmptyLedgerOnlyThroughCatalogue() throws Exception {
        Path journal = Files.createDirectory(root.resolve("cold-cli"));
        var server = new CapturingServer();
        var log = new ArrayList<String>();
        assertThrows(InterruptedException.class, () -> Intake.cataloguer(new String[]{"--automatic-source", "1234",
                "opener", SourceCatalogueLedgerTest.PKG, SourceCatalogueLedgerTest.PKG, "governor", "user", journal.toString()},
                Map.of("INTAKE_LIFECYCLE", "incremental"), config -> worker(config.journal(), server, log),
                millis -> { throw new InterruptedException("bounded completed first cycle"); }));
        assertTrue(log.stream().anyMatch(line -> line.contains("bootstrap/resume")));
        assertTrue(log.stream().anyMatch(line -> line.contains("complete sources=1")));
        var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(), Set.of(SourceCatalogueLedgerTest.PKG));
        try (var ledger = factory.catalogue("opener", SourceCatalogueLedgerTest.PKG, "user", journal, server)) {
            assertTrue(ledger.completedGeneration());
            assertEquals(1, ledger.captureCohort(200).orElseThrow().sources().size());
        }
        onlyCatalogue(server);
    }

    @Test void incrementalResumesPersistedPageWithoutResettingGeneration() throws Exception {
        Path journal = Files.createDirectory(root.resolve("resume"));
        var server = new CapturingServer();
        var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(), Set.of(SourceCatalogueLedgerTest.PKG));
        try (var ledger = factory.catalogue("opener", SourceCatalogueLedgerTest.PKG, "user", journal, server)) {
            new JavaSourceIngestion(ledger, checkpoint -> new JavaSourceIngestion.Page(
                    List.of(SourceCatalogueCodecTest.sample()), "resume-token", false), line -> {}).cycle();
        }
        long previousGeneration = IntakeLedger.number(server.active.stream().filter(event ->
                event.getTemplateId().getEntityName().equals("SourceCheckpoint")).findFirst().orElseThrow().getCreateArguments(), "generation");
        var seen = new ArrayList<String>();
        try (var worker = factory.cataloguer("opener", SourceCatalogueLedgerTest.PKG, SourceCatalogueLedgerTest.PKG,
                "user", journal, server, checkpoint -> {
                    seen.add(checkpoint.token());
                    return new JavaSourceIngestion.Page(List.of(SourceCatalogueCodecTest.sample()), "", true);
                }, line -> {})) {
            assertThrows(InterruptedException.class, () -> worker.run(IntakeLifecycle.INCREMENTAL, journal, 30000,
                    millis -> { throw new InterruptedException("completed resumed cycle"); }));
        }
        assertEquals(List.of("resume-token"), seen);
        var completed = server.active.stream().filter(event -> event.getTemplateId().getEntityName().equals("SourceCheckpoint"))
                .findFirst().orElseThrow().getCreateArguments();
        assertTrue(IntakeLedger.number(completed, "generation") >= previousGeneration);
        assertEquals(1, server.submitted.stream().flatMap(commands -> commands.getCommandsList().stream())
                .filter(command -> command.hasCreate()).count());
        assertFalse(IntakeLedger.field(completed, "inProgress").getBool());
        onlyCatalogue(server);
    }

    @Test void concurrentWriterFailsBeforeMutation() throws Exception {
        Path journal = Files.createDirectory(root.resolve("journal"));
        var server = new CapturingServer();
        try (var worker = worker(journal, server, new ArrayList<>())) {
            try (var channel = java.nio.channels.FileChannel.open(journal.resolve("cataloguer.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.lock()) {
                assertThrows(IOException.class, () -> worker.run(IntakeLifecycle.FULL, journal, 30000, millis -> {}));
                assertEquals(0, server.sends);
            }
        }
    }
    @Test void lostResponseAndRestartDoNotDuplicateLogicalObservation() throws Exception {
        Path journal = Files.createDirectory(root.resolve("journal"));
        var server = new CapturingServer();
        server.lose = true;
        try (var worker = worker(journal, server, new ArrayList<>())) {
            worker.run(IntakeLifecycle.FULL, journal, 30000, millis -> {});
        }
        server.lose = false;
        int submitted = server.sends;
        try (var worker = worker(journal, server, new ArrayList<>())) {
            worker.run(IntakeLifecycle.FULL, journal, 30000, millis -> {});
        }
        assertEquals(1, server.active.stream().filter(event -> event.getTemplateId()
                .getEntityName().equals("SourceObservationCredential")).count());
        assertEquals(submitted + 1, server.sends);
        onlyCatalogue(server);
    }
    @Test void actualLedgerRefusesInterleavedAndPartialGenerationCapture() throws Exception {
        Path journal = Files.createDirectory(root.resolve("journal"));
        var server = new CapturingServer() {
            boolean interleave;
            @Override public Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(
                    StateServiceOuterClass.GetActiveContractsRequest request) {
                var result = super.active(request);
                String entity = request.getEventFormat().getFiltersByPartyOrThrow("opener")
                        .getCumulative(0).getTemplateFilter().getTemplateId().getEntityName();
                if (interleave && entity.equals("SourceObservationCredential")) {
                    var old = active.stream().filter(event -> event.getTemplateId().getEntityName().equals("SourceCheckpoint"))
                            .findFirst().orElseThrow();
                    active.remove(old);
                    active.add(old.toBuilder().setContractId("changed-checkpoint").build());
                    interleave = false;
                }
                return result;
            }
        };
        var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(), Set.of(SourceCatalogueLedgerTest.PKG));
        try (var ledger = factory.catalogue("opener", SourceCatalogueLedgerTest.PKG, "user", journal, server)) {
            new JavaSourceIngestion(ledger, cp -> new JavaSourceIngestion.Page(
                    List.of(SourceCatalogueCodecTest.sample()), "", true), line -> {}).completeSweep();
            server.interleave = true;
            assertTrue(ledger.captureCohort(200).isEmpty());
            var current = server.active.stream().filter(event -> event.getTemplateId().getEntityName().equals("SourceCheckpoint"))
                    .findFirst().orElseThrow();
            server.active.remove(current);
            server.active.add(SourceCatalogueLedgerTest.created("partial", "SourceCheckpoint",
                    SourceCatalogueLedgerTest.checkpoint(2, "next", true, 1, "a".repeat(64), 7)));
            assertTrue(ledger.captureCohort(200).isEmpty());
        }
    }

    @Test void sixtyNineProposalFixtureCataloguesWithoutOpeningAndResumesBoundedCapture() throws Exception {
        Path journal = Files.createDirectory(root.resolve("sixty-nine"));
        var server = new CapturingServer();
        var observations = java.util.stream.LongStream.rangeClosed(1, 69).mapToObj(number ->
                new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                        "https://github.com/canton-foundation/canton-dev-fund/pull/" + number,
                        "Eligible proposal " + number, SourceObservation.hash("body-" + number), "closed",
                        java.time.Instant.parse("2026-01-01T00:00:00Z"), java.time.Instant.parse("2026-01-02T00:00:00Z"),
                        null, "", false, SourceObservation.hash("body-" + number), false)).toList();
        var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(), Set.of(SourceCatalogueLedgerTest.PKG));
        // Each page remains a separate attested generation in this fixture; the capture covers the accumulated catalogue.
        for (var page : List.of(observations.subList(0, 50), observations.subList(50, 69))) {
            try (var worker = factory.cataloguer("opener", SourceCatalogueLedgerTest.PKG, SourceCatalogueLedgerTest.PKG,
                    "user", journal, server, cp -> new JavaSourceIngestion.Page(page, "", true), line -> {})) {
                worker.run(IntakeLifecycle.FULL, journal, 30000, millis -> fail("FULL sleeps"));
            }
        }
        try (var ledger = factory.catalogue("opener", SourceCatalogueLedgerTest.PKG, "user", journal, server)) {
            assertTrue(ledger.captureCohort(1).isEmpty());
        }
        try (var restarted = factory.catalogue("opener", SourceCatalogueLedgerTest.PKG, "user", journal, server)) {
            var cohort = restarted.captureCohort(1).orElseThrow();
            assertEquals(69, cohort.sources().size());
            assertEquals(69, cohort.sources().get(68).number());
        }
        assertEquals(69, server.active.stream().filter(event -> event.getTemplateId().getEntityName()
                .equals("SourceObservationCredential")).count());
        onlyCatalogue(server);
    }

    @Test void configuredCliFullUsesInjectedRealCatalogueAdapterOffline() throws Exception {
        Path journal = Files.createDirectory(root.resolve("cli"));
        var server = new CapturingServer();
        var opened = new java.util.concurrent.atomic.AtomicBoolean();
        Intake.cataloguer(new String[]{"--automatic-source", "1234", "opener", SourceCatalogueLedgerTest.PKG,
                SourceCatalogueLedgerTest.PKG, "governor", "user", journal.toString()},
                Map.of("INTAKE_LIFECYCLE", "full"), config -> {
                    opened.set(true);
                    return worker(config.journal(), server, new ArrayList<>());
                }, millis -> fail("FULL must not sleep"));
        assertTrue(opened.get());
        onlyCatalogue(server);
    }

    @Test void incrementalSourceFailureBacksOffAndRecoversWithoutRealSleep() throws Exception {
        Path journal = Files.createDirectory(root.resolve("retry"));
        var server = new CapturingServer();
        try (var bootstrap = worker(journal, server, new ArrayList<>())) {
            bootstrap.run(IntakeLifecycle.FULL, journal, 30000, millis -> {});
        }
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var delays = new ArrayList<Long>();
        var factory = new WorkerRoleFactory(WorkerRole.CATALOGUER, "opener", Set.of(), Set.of(SourceCatalogueLedgerTest.PKG));
        try (var worker = factory.cataloguer("opener", SourceCatalogueLedgerTest.PKG, SourceCatalogueLedgerTest.PKG,
                "user", journal, server, cp -> {
                    if (calls.incrementAndGet() <= 2) throw new IOException("source temporarily unavailable");
                    return new JavaSourceIngestion.Page(List.of(), "", true);
                }, line -> {})) {
            assertThrows(InterruptedException.class, () -> worker.run(IntakeLifecycle.INCREMENTAL, journal, 30000,
                    delay -> { delays.add(delay); if (delays.size() == 3) throw new InterruptedException("stop"); }));
        }
        assertEquals(List.of(30000L, 60000L, 30000L), delays);
        assertEquals(3, calls.get());
        onlyCatalogue(server);
    }

    @Test void explicitCataloguerValidatesLifecycleBeforeAnyLiveComposition() {
        assertThrows(IllegalArgumentException.class, () -> Intake.cataloguer(new String[0], Map.of()));
        assertThrows(IllegalArgumentException.class, () -> Intake.cataloguer(new String[0], Map.of("INTAKE_LIFECYCLE", "full")));
    }
}
