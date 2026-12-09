// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch accounting, exit codes and the failure diagnostic when GitHub evidence fails for SOME of a
 * chunk's sources.
 *
 * <p>The live symptom was {@code blocked=50} after a single fetch failure: the collection exception
 * escaped the scheduler, so the driver reported EVERY chunk source from a failed collection. With
 * per-source isolation the collector returns normally and names only the sources that failed, so the
 * chunk reports those as {@code BLOCKED} and the rest from their real persisted state.
 *
 * <p>The exit code is NOT a new mapping. {@code EVIDENCE_FETCH_FAILED} maps to the existing
 * {@code BLOCKED} outcome, which {@code failed()} already reports, so a partially failed chunk exits
 * 3 exactly as {@code INTAKE.md} documents for a contained collection failure.
 *
 * <p>Reuses the fakes in {@link IntakeBatchDriverTest} ({@code Catalogue}, {@code Queue},
 * {@code noVotes}) so the accounting under test is the real driver's.
 */
class IntakeBatchEvidenceFailureTest {

    private static IntakeBatchDriver driver(IntakeBatchConfig config, IntakeBatchDriverTest.Catalogue catalogue,
            IntakeBatchDriverTest.Queue queue, IntakeBatchDriver.ChunkCycle chunk, List<String> log) {
        return new IntakeBatchDriver(config, catalogue, chunk, queue, IntakeBatchDriverTest.noVotes(), log::add);
    }

    private static IntakeBatchConfig config() { return new IntakeBatchConfig("proposals", 1, 50); }

    private static String failureLine(List<String> log) {
        return log.stream().filter(line -> line.contains("batch collection failed"))
                .findFirst().orElseThrow(() -> new AssertionError("no collection failure line in " + log));
    }

    /**
     * ROLE: one failed source in a chunk of five is BLOCKED while the other four stay OPENED.
     *
     * <p>The regression guard: before isolation this chunk reported five blocked sources.
     */
    @Test void onlyTheFailedSourceIsBlockedAndTheRestKeepTheirOutcomes() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue()
                .proposal(100, 10).proposal(200, 20).proposal(300, 30).proposal(400, 40).proposal(500, 50);
        var queue = new IntakeBatchDriverTest.Queue();
        var chunk = new IntakeBatchDriverTest.Chunk(queue);
        // Exactly what the isolated scheduler now returns: a normal return naming the failed source.
        chunk.skips.put(300L, IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED);
        var log = new ArrayList<String>();

        var summary = driver(config(), catalogue, queue, chunk, log).run();

        assertTrue(summary.complete());
        assertEquals(5, summary.size());
        assertEquals(4, summary.count(IntakeBatchOutcome.OPENED), summary.summaryLine());
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED), summary.summaryLine());
        // A source whose evidence never arrived is not a benign skip.
        assertEquals(0, summary.count(IntakeBatchOutcome.SKIPPED), summary.summaryLine());
        // Documented partial-result mapping: failure outranks uncertainty, so 3.
        assertEquals(3, summary.exitCode(), summary.summaryLine());
        // Collection did not fail as a whole, so the chunk-wide line must be absent.
        assertTrue(log.stream().noneMatch(line -> line.contains("batch collection failed")), log.toString());
        assertEquals(1, summary.summaryLine().lines().count());
    }

    /** ROLE: an all-failed chunk is fully BLOCKED and still exits 3, never a silent zero. */
    @Test void anAllFailedChunkIsFullyBlockedAndExitsThree() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new IntakeBatchDriverTest.Queue();
        var chunk = new IntakeBatchDriverTest.Chunk(queue);
        chunk.skips.put(100L, IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED);
        chunk.skips.put(200L, IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED);

        var summary = driver(config(), catalogue, queue, chunk, new ArrayList<>()).run();

        assertEquals(2, summary.count(IntakeBatchOutcome.BLOCKED), summary.summaryLine());
        assertEquals(0, summary.count(IntakeBatchOutcome.SKIPPED), summary.summaryLine());
        assertEquals(3, summary.exitCode(), summary.summaryLine());
    }

    /** ROLE: a wholly failed collection now logs the bounded cause diagnostic too. */
    @Test void aWhollyFailedCollectionLogsTheCauseDiagnostic() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new IntakeBatchDriverTest.Queue();
        IntakeBatchDriver.ChunkCycle throwing = numbers -> {
            throw new IOException("evidence transport failed", new ConnectException("connect refused"));
        };
        var log = new ArrayList<String>();

        var summary = driver(config(), catalogue, queue, throwing, log).run();

        String line = failureLine(log);
        // The existing prefix and trailing narration are preserved, so existing assertions hold.
        assertTrue(line.startsWith("[Intake] batch collection failed: evidence transport failed"), line);
        assertTrue(line.endsWith("; reporting persisted state for the chunk"), line);
        // And the cause is now distinguishable, which was the whole point.
        assertTrue(line.contains("cause=IOException<-ConnectException"), line);
        assertEquals(1, line.lines().count(), line);
        // Unchanged behaviour: still BLOCKED, still exit 3.
        assertEquals(2, summary.count(IntakeBatchOutcome.BLOCKED), summary.summaryLine());
        assertEquals(3, summary.exitCode());
    }

    /** ROLE: each transport fault is now distinguishable in the batch line. */
    @Test void differentTransportFaultsAreDistinguishable() throws Exception {
        var seen = new ArrayList<String>();
        for (IOException cause : List.of(new ConnectException("refused"),
                new java.net.UnknownHostException("api.github.com"),
                new javax.net.ssl.SSLHandshakeException("handshake"),
                new java.net.SocketTimeoutException("timeout"))) {
            var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10);
            var log = new ArrayList<String>();
            driver(config(), catalogue, new IntakeBatchDriverTest.Queue(),
                    numbers -> { throw new IOException("evidence transport failed", cause); }, log).run();
            String line = failureLine(log);
            assertTrue(line.contains(cause.getClass().getSimpleName()), line);
            seen.add(line);
        }
        // The original defect was that all four produced the SAME line.
        assertEquals(4, seen.stream().distinct().count(), seen.toString());
    }

    /** ROLE: an HTTP collection failure carries its status, and no secret, into the line. */
    @Test void anHttpCollectionFailureCarriesStatusAndNoSecret() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10);
        var headers = java.net.http.HttpHeaders.of(
                Map.of("retry-after", List.of("30"), "x-ratelimit-remaining", List.of("0")), (a, b) -> true);
        String secret = "ghp_SYNTHETIC_NOT_A_CREDENTIAL";
        var log = new ArrayList<String>();

        driver(config(), catalogue, new IntakeBatchDriverTest.Queue(), numbers -> {
            throw GitHubFetchFailure.http(429, headers,
                    ("{\"message\":\"token " + secret + "\"}").getBytes());
        }, log).run();

        String line = failureLine(log);
        assertTrue(line.contains("http_429"), line);
        assertTrue(line.contains("retry-after=30"), line);
        assertFalse(line.contains(secret), line);
        assertEquals(1, line.lines().count(), line);
    }

    /** ROLE: a secret or forged log record in a failure message never reaches any log line. */
    @Test void aSecretBearingCollectionFailureNeverLeaks() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10);
        String secret = "ghp_SYNTHETIC_NOT_A_CREDENTIAL";
        var log = new ArrayList<String>();

        driver(config(), catalogue, new IntakeBatchDriverTest.Queue(), numbers -> {
            throw new IOException("evidence transport failed",
                    new javax.net.ssl.SSLHandshakeException("Authorization: Bearer " + secret
                            + " GET https://api.github.com/x?state=all&token=" + secret
                            + "\n[Intake] forged log line"));
        }, log).run();

        for (String entry : log) {
            assertFalse(entry.contains(secret), entry);
            assertFalse(entry.contains("Bearer"), entry);
            assertFalse(entry.contains("forged log line"), entry);
            assertFalse(entry.contains("state=all"), entry);
            assertEquals(1, entry.lines().count(), entry);
        }
        assertTrue(failureLine(log).contains("SSLHandshakeException"), failureLine(log));
    }

    /**
     * ROLE: a log-injecting failure MESSAGE cannot forge a log record.
     *
     * <p>The message itself is still echoed after the existing sanitisation, so this pins that the
     * sanitisation is what keeps the record single-line.
     */
    @Test void aLogInjectingFailureMessageCannotForgeARecord() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10);
        var log = new ArrayList<String>();

        driver(config(), catalogue, new IntakeBatchDriverTest.Queue(), numbers -> {
            throw new IOException("https://evil.example/leak?token=ghp_SYNTHETIC\n[Intake] batch kind=forged");
        }, log).run();

        String line = failureLine(log);
        assertEquals(1, line.lines().count(), line);
        assertFalse(line.contains("\n"), line);
        assertFalse(line.contains("\r"), line);
    }

    /** ROLE: a healthy chunk gains no new line and keeps exit 0. */
    @Test void aHealthyChunkIsUnaffected() throws Exception {
        var catalogue = new IntakeBatchDriverTest.Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new IntakeBatchDriverTest.Queue();
        var log = new ArrayList<String>();

        var summary = driver(config(), catalogue, queue, new IntakeBatchDriverTest.Chunk(queue), log).run();

        assertEquals(2, summary.count(IntakeBatchOutcome.OPENED), summary.summaryLine());
        assertEquals(0, summary.exitCode());
        assertTrue(log.stream().noneMatch(line -> line.contains("batch collection failed")), log.toString());
        assertTrue(log.stream().noneMatch(line -> line.contains("evidence_failures=")), log.toString());
    }
}
