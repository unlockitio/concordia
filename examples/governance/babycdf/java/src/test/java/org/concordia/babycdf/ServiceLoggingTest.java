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
