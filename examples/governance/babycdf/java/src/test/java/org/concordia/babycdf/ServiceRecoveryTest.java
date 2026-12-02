// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ServiceRecoveryTest {
    @TempDir Path journal;
    final Resolver.Candidate proposal = new Resolver.Candidate("proposal", "governor", "opener", 3,
            Instant.parse("2030-01-01T00:00:00Z"), new byte[]{1});
    final Executor.Candidate executable = new Executor.Candidate("execution", "opener", new byte[]{2});

    @Test void resolverLostAckReconcilesAndRestartDoesNotResend() throws Exception {
        var rpc = new ResolveRpc(); rpc.lands = true;
        assertEquals("Decided Yes", new Resolver(rpc, journal).resolve(proposal).verdict());
        assertEquals("Decided Yes", new Resolver(rpc, journal).resolve(proposal).verdict());
        assertEquals(1, rpc.calls);
    }
    @Test void resolverUncertainHistoryNeverReplays() throws Exception {
        var rpc = new ResolveRpc();
        assertThrows(IOException.class, () -> new Resolver(rpc, journal).resolve(proposal));
        assertThrows(IOException.class, () -> new Resolver(rpc, journal).resolve(proposal));
        assertEquals(1, rpc.calls);
    }
    @Test void executorLostAckReconcilesAndRestartDoesNotResend() throws Exception {
        var rpc = new ExecuteRpc(); rpc.lands = true;
        assertEquals(List.of("approval"), new Executor(rpc, journal).execute(executable).created());
        assertEquals(List.of("approval"), new Executor(rpc, journal).execute(executable).created());
        assertEquals(1, rpc.calls);
    }
    @Test void executorUncertainHistoryNeverReplays() throws Exception {
        var rpc = new ExecuteRpc();
        assertThrows(IOException.class, () -> new Executor(rpc, journal).execute(executable));
        assertThrows(IOException.class, () -> new Executor(rpc, journal).execute(executable));
        assertEquals(1, rpc.calls);
    }
    @Test void executorMissingLineageCannotTransmit() {
        var rpc = new ExecuteRpc() {
            public void verifyResolutionLineage(Executor.Candidate candidate) throws IOException {
                throw new IOException("BLOCKED: pruned resolution history");
            }
        };
        assertThrows(IOException.class, () -> new Executor(rpc, journal).execute(executable));
        assertEquals(0, rpc.calls);
    }
    @Test void competingResolversAuthorizeOnlyOneTransmission() throws Exception {
        var transmissions=new java.util.concurrent.atomic.AtomicInteger();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var rpc=new ResolveRpc() {
            public void submit(Resolver.Candidate candidate) throws IOException {
                transmissions.incrementAndGet(); entered.countDown();
                try { if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("timeout"); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                throw new IOException("lost ack");
            }
        };
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->assertThrows(IOException.class,()->new Resolver(rpc,journal).resolve(proposal)));
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(IOException.class,()->new Resolver(rpc,journal).resolve(proposal));
            release.countDown(); first.get(5,java.util.concurrent.TimeUnit.SECONDS);
        } finally { release.countDown(); }
        assertEquals(1,transmissions.get());
    }
    @Test void competingExecutorsAuthorizeOnlyOneTransmission() throws Exception {
        var transmissions=new java.util.concurrent.atomic.AtomicInteger();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var rpc=new ExecuteRpc() {
            public void submit(Executor.Candidate candidate) throws IOException {
                transmissions.incrementAndGet(); entered.countDown();
                try { if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("timeout"); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                throw new IOException("lost ack");
            }
        };
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->assertThrows(IOException.class,()->new Executor(rpc,journal).execute(executable)));
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(IOException.class,()->new Executor(rpc,journal).execute(executable));
            release.countDown(); first.get(5,java.util.concurrent.TimeUnit.SECONDS);
        } finally { release.countDown(); }
        assertEquals(1,transmissions.get());
    }
    static class ResolveRpc implements Resolver.Transport {
        int calls; boolean lands;
        public List<Resolver.Candidate> discover() { return List.of(); }
        public Instant now() { return Instant.parse("2026-01-01T00:00:00Z"); }
        public Resolver.Resolution reconcile(Resolver.Candidate candidate) {
            return lands && calls > 0 ? new Resolver.Resolution("Decided Yes", List.of("execution"), "ResolveAgenda actual result") : null;
        }
        public void submit(Resolver.Candidate candidate) throws IOException { calls++; throw new IOException("lost ack"); }
    }
    static class ExecuteRpc implements Executor.Transport {
        int calls; boolean lands;
        public List<Executor.Candidate> discover() { return List.of(); }
        public void verifyResolutionLineage(Executor.Candidate candidate) throws IOException {}
        public Executor.Execution reconcile(Executor.Candidate candidate) {
            return lands && calls > 0 ? new Executor.Execution(List.of("approval"), "Executable_Execute actual result") : null;
        }
        public void submit(Executor.Candidate candidate) throws IOException { calls++; throw new IOException("lost ack"); }
    }
}
