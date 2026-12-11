package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ServiceLoggingTest {
    @TempDir Path root;
    @Test void resolverReportsActualOutcomesAndOnlyChangedHeartbeat() throws Exception {
        for (String outcome : List.of("DecidedYes", "DecidedNo", "Undecided", "Lapsed")) {
            var logs = new ArrayList<String>();
            var candidate = new Resolver.Candidate("proposal", "governor", "opener", 3, Instant.EPOCH, new byte[0]);
            var transport = new Resolver.Transport() {
                int scans;
                public List<Resolver.Candidate> discover() { return scans++ == 0 ? List.of(candidate) : List.of(); }
                public Instant now() { return Instant.EPOCH; }
                public Resolver.Resolution reconcile(Resolver.Candidate c) { return new Resolver.Resolution(outcome, List.of(), "proof"); }
                public void submit(Resolver.Candidate c) { fail("already reconciled"); }
                public String roundId(Resolver.Candidate c) { return "round-184"; }
            };
            var journal = java.nio.file.Files.createDirectory(root.resolve(outcome));
            var resolver = new Resolver(transport, journal, logs::add);
            resolver.step(); resolver.step(); resolver.step();
            assertEquals(List.of("[Resolver] open=1 ready=1", "[Resolver] round=round-184 outcome="+outcome,
                    "[Resolver] open=0 ready=0"), logs);
        }
    }
    @Test void historicalMissingEvidenceNarratesRejectionWithoutChangingBallotUndecided() throws Exception {
        for (String kind : List.of("HistoricalClosure", "BallotClosure")) {
            var logs = new ArrayList<String>();
            var payload = kind.equals("HistoricalClosure")
                    ? com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(com.daml.ledger.api.v2.ValueOuterClass.Optional.getDefaultInstance()).build()
                    : com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()).build();
            var closure = com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setVariant(
                    com.daml.ledger.api.v2.ValueOuterClass.Variant.newBuilder().setConstructor(kind).setValue(payload)).build();
            var command = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
                    com.daml.ledger.api.v2.CommandsOuterClass.Commands.newBuilder().addCommands(
                            com.daml.ledger.api.v2.CommandsOuterClass.Command.newBuilder().setExercise(
                                    com.daml.ledger.api.v2.CommandsOuterClass.ExerciseCommand.newBuilder().setChoice("ResolveAgenda")
                                            .setChoiceArgument(SourceCatalogueCodec.record("closure", closure))))).build();
            var candidate = new Resolver.Candidate("proposal", "governor", "opener", 0, Instant.EPOCH, command.toByteArray());
            var outcome = new Resolver.Resolution("Undecided", List.of(), "proof");
            var transport = new Resolver.Transport() {
                public List<Resolver.Candidate> discover() { return List.of(candidate); }
                public Instant now() { return Instant.EPOCH; }
                public Resolver.Resolution reconcile(Resolver.Candidate c) { return outcome; }
                public void submit(Resolver.Candidate c) { fail("already reconciled"); }
            };
            new Resolver(transport, java.nio.file.Files.createDirectory(root.resolve(kind)), logs::add).step();
            assertEquals("Undecided", outcome.verdict());
            assertTrue(outcome.executions().isEmpty());
            assertTrue(logs.contains("[Resolver] round=proposal outcome=Undecided"));
            assertEquals(kind.equals("HistoricalClosure"), logs.stream().anyMatch(s -> s.contains("REJECTED:")));
            if (kind.equals("HistoricalClosure")) {
                assertTrue(logs.getLast().contains("public Foundation outcome replayed and attested by synthetic demo parties"));
                assertTrue(logs.getLast().contains("no member votes counted; no execution"));
            }
        }
    }

    @Test void historicalMissingEvidenceRefusesAnyVerdictOtherThanUndecided() throws Exception {
        for (String verdict : List.of("DecidedYes", "DecidedNo", "Lapsed")) {
            var closure = com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setVariant(
                    com.daml.ledger.api.v2.ValueOuterClass.Variant.newBuilder().setConstructor("HistoricalClosure")
                            .setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(
                                    com.daml.ledger.api.v2.ValueOuterClass.Optional.getDefaultInstance()))).build();
            var command = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
                    com.daml.ledger.api.v2.CommandsOuterClass.Commands.newBuilder().addCommands(
                            com.daml.ledger.api.v2.CommandsOuterClass.Command.newBuilder().setExercise(
                                    com.daml.ledger.api.v2.CommandsOuterClass.ExerciseCommand.newBuilder().setChoice("ResolveAgenda")
                                            .setChoiceArgument(SourceCatalogueCodec.record("closure", closure))))).build();
            var candidate = new Resolver.Candidate("proposal", "governor", "opener", 0, Instant.EPOCH, command.toByteArray());
            var logs = new ArrayList<String>();
            var transport = new Resolver.Transport() {
                public List<Resolver.Candidate> discover() { return List.of(candidate); }
                public Instant now() { return Instant.EPOCH; }
                public Resolver.Resolution reconcile(Resolver.Candidate c) { return new Resolver.Resolution(verdict, List.of(), "proof"); }
                public void submit(Resolver.Candidate c) { fail("already reconciled"); }
            };
            var resolver = new Resolver(transport, java.nio.file.Files.createDirectory(root.resolve("verdict-" + verdict)), logs::add);
            // RuleVote.daml:544-546 resolves absent evidence to Undecided. Anything else is
            // a broken coupling and must fail loudly instead of being narrated as a result.
            var blocked = assertThrows(java.io.IOException.class, resolver::step);
            assertTrue(blocked.getMessage().contains("missing historical evidence returned verdict " + verdict), blocked.getMessage());
            assertFalse(logs.stream().anyMatch(s -> s.contains("REJECTED:")),
                    "a non-Undecided verdict must not be narrated as a historical rejection");
        }
    }

    @Test void executorReportsEffectsAndOnlyChangedHeartbeat() throws Exception {
        var logs = new ArrayList<String>();
        var candidate = new Executor.Candidate("executable", "opener", new byte[0]);
        var transport = new Executor.Transport() {
            int scans;
            public List<Executor.Candidate> discover() { return scans++ == 0 ? List.of(candidate) : List.of(); }
            public void verifyResolutionLineage(Executor.Candidate c) { }
            public Executor.Execution reconcile(Executor.Candidate c) { return new Executor.Execution(List.of("approval"), "proof"); }
            public void submit(Executor.Candidate c) { fail("already reconciled"); }
            public String effect(Executor.Candidate c, Executor.Execution e) { return "ApprovedGrantProposal"; }
        };
        var executor = new Executor(transport, root, logs::add);
        executor.step(); executor.step(); executor.step();
        assertEquals(List.of("[Executor] pending=1", "[Executor] executable=executable effect=ApprovedGrantProposal",
                "[Executor] pending=0"), logs);
    }
}
