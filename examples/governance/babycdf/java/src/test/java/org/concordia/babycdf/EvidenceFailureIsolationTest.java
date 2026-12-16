// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandServiceOuterClass;
import com.daml.ledger.api.v2.EventOuterClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Per-source GitHub evidence isolation, the consecutive-failure bound, and the immediate stop.
 *
 * <p>Before this, an {@code IOException} from either collection loop escaped {@code automaticCycle}
 * entirely, so ONE unreachable source made the batch driver report the whole chunk blocked: live,
 * {@code blocked=50} after a single fetch failure. These tests pin that a failure is attributed to
 * its own source, that the loop continues, that a failed source keeps no watermark and is retried,
 * that three consecutive failures stop the cycle, and that a suspension or credential rejection
 * stops it at once without burning further quota.
 *
 * <p>It extends {@link AllEligibleSourceRoundsTest} to reuse the real wiring: the real scheduler,
 * ledger, queue and collector, with only the HTTP fetch replaced. Inherited members ({@code root},
 * {@code NOW}, {@code PKG}, {@code head}, {@code blob}, {@code path}, {@code credential},
 * {@code number}, {@code lastQueue}) are used as-is and never shadowed.
 */
class EvidenceFailureIsolationTest extends AllEligibleSourceRoundsTest {
    /** The credential sentinel a real transport exception would quote via the request headers. */
    private static final String SENTINEL = "ghp_SYNTHETIC_NOT_A_CREDENTIAL";

    /**
     * The inherited healthy fetch, with chosen subjects made to fail.
     *
     * <p>Deliberately NOT the inherited {@code collector(...)}: the failure must be injected at the
     * transport, which is the only place a real GitHub evidence failure can come from.
     */
    private SourceEvidenceCollector failingCollector(Map<Long, IOException> failures, List<String> seen) {
        var heads = new HashMap<String, Long>();
        for (long n = 2000; n < 2100; n++) heads.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String requested = uri.getPath();
            seen.add(requested);
            long subject = number(requested);
            var failure = failures.get(subject);
            if (failure != null) throw failure;
            String body;
            if (requested.contains("/trees/")) {
                String sha = requested.substring(requested.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = heads.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            } else if (requested.endsWith("/files"))
                body = "[{\"filename\":\"" + path(subject) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(subject) + "\"}]";
            else if (requested.endsWith("/comments")) body = OpenerClassificationIsolationTest.openingVoteComments(subject);
            else if (requested.endsWith("/events")) body = "[]";
            else if (requested.contains("/commits"))
                body = "{\"sha\":\"" + head(subject)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+subject+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\","
                    + "\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\","
                    + "\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(subject) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    private List<EventOuterClass.CreatedEvent> proposals(List<Long> numbers) throws Exception {
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : numbers) rows.add(credential(number, true, SourceEvidenceCollector.REPO));
        return rows;
    }

    private static List<String> failureLines(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence failed")).toList();
    }

    private static String aggregate(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence_failures="))
                .findFirst().orElseThrow(() -> new AssertionError("no aggregate line in " + logs));
    }

    private static List<String> attempted(List<String> seen, long number) {
        return seen.stream().filter(entry -> entry.contains("/pulls/" + number)).toList();
    }

    // ------------------------------------------------------------------ per-source isolation

    /** ROLE: one failing source in a chunk of N leaves the other N-1 collected and enqueued. */
    @Test void oneFailingSourceDoesNotBlockTheRestOfTheChunk() throws Exception {
        var chunk = List.of(2001L, 2002L, 2003L, 2004L, 2005L);
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var scheduler = scheduler(proposals(chunk), Files.createDirectory(root.resolve("isolation")).toRealPath(),
                logs, failingCollector(Map.of(2003L, new ConnectException("connect refused")), seen));

        var collection = assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, null, false));

        assertEquals(IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED, collection.skips().get(2003L),
                collection.skips().toString());
        for (long number : List.of(2001L, 2002L, 2004L, 2005L))
            assertNull(collection.skips().get(number), "source " + number + " must not be penalised");
        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertEquals(List.of(2001L, 2002L, 2004L, 2005L), queued, "the loop must continue past the failure");
        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertTrue(failureLines(logs).getFirst().contains("subject=2003"), failureLines(logs).toString());
    }

    /** ROLE: a failed source records no watermark, so a later run collects and opens it. */
    @Test void aFailedSourceIsNotWatermarkedAndIsRetriedOnTheNextRun() throws Exception {
        var chunk = List.of(2001L, 2002L);
        Path journal = Files.createDirectory(root.resolve("retryable")).toRealPath();
        var rows = proposals(chunk);

        var firstSeen = new ArrayList<String>();
        scheduler(rows, journal, new ArrayList<>(),
                failingCollector(Map.of(2002L, new UnknownHostException("api.github.com")), firstSeen))
                .batchCycleOfKind(chunk, null, false);
        assertFalse(attempted(firstSeen, 2002).isEmpty(), "2002 must have been attempted");
        assertFalse(lastQueue.snapshot().stream().anyMatch(row -> row.binding().number() == 2002L),
                "the failed source must not be enqueued");
        // The journal is single-writer, so the first run's queue must be released before a second
        // run opens the same journal. This mirrors a real process restart between runs.
        lastQueue.close();

        // Same journal, nothing failing. A watermark for 2002 would have marked it unchanged and
        // skipped it here, which is exactly the regression this guards.
        var secondSeen = new ArrayList<String>();
        var collection = scheduler(rows, journal, new ArrayList<>(), failingCollector(Map.of(), secondSeen))
                .batchCycleOfKind(chunk, null, false);
        assertFalse(attempted(secondSeen, 2002).isEmpty(),
                "the previously failed source must be re-collected: " + secondSeen);
        assertNull(collection.skips().get(2002L), collection.skips().toString());
        assertTrue(lastQueue.snapshot().stream().anyMatch(row -> row.binding().number() == 2002L),
                "the retried source must now be openable");
    }

    /**
     * ROLE: a source that FAILS after an earlier SUCCESS in the same cycle keeps no watermark.
     *
     * <p>The sharp case for the exclusion guard. A collector instance retains
     * {@code lastProposalBatch} from a previous successful collection, so after a later failure that
     * stale, complete batch is still reachable at the watermark site. Without the guard the source
     * would be watermarked from evidence this cycle did not fetch, marking it unchanged and hiding
     * it until its GitHub {@code updated_at} moved again. A single collector is reused across both
     * cycles here precisely to create that stale batch.
     */
    @Test void aSourceThatFailsAfterAnEarlierSuccessKeepsNoWatermark() throws Exception {
        var chunk = List.of(2001L);
        Path journal = Files.createDirectory(root.resolve("stale-batch")).toRealPath();
        var rows = proposals(chunk);
        var failing = new HashMap<Long, IOException>();
        var seen = new ArrayList<String>();
        // ONE collector for both cycles, so the first cycle's batch is still cached in the second.
        var collector = failingCollector(failing, seen);

        // Cycle 1: healthy. The source is collected and a complete batch is cached.
        scheduler(rows, journal, new ArrayList<>(), collector).batchCycleOfKind(chunk, null, false);
        assertFalse(attempted(seen, 2001).isEmpty(), seen.toString());
        assertNotNull(collector.lastProposalBatch(2001L), "cycle 1 must cache a batch");
        lastQueue.close();

        // Cycle 2: the same source now fails, while the stale complete batch is still cached.
        failing.put(2001L, new ConnectException("connect refused"));
        var logs = new ArrayList<String>();
        scheduler(rows, journal, logs, collector).batchCycleOfKind(chunk, null, false);
        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertNotNull(collector.lastProposalBatch(2001L),
                "the stale batch must still be reachable, which is what makes the guard necessary");
        lastQueue.close();

        // Cycle 3: healthy again. If cycle 2 had watermarked the source from the stale batch, the
        // source would now be skipped as unchanged and cost zero requests.
        failing.clear();
        var thirdSeen = new ArrayList<String>();
        var thirdLogs = new ArrayList<String>();
        scheduler(rows, journal, thirdLogs, failingCollector(failing, thirdSeen))
                .batchCycleOfKind(chunk, null, false);
        assertFalse(attempted(thirdSeen, 2001).isEmpty(),
                "a source that failed must not have been watermarked: " + thirdLogs);
    }

    // ------------------------------------------------------------------ the bound

    /** ROLE: three consecutive failures stop the cycle; the rest cost exactly zero requests. */
    @Test void threeConsecutiveFailuresStopCollectionWithABoundedRequestCount() throws Exception {
        var chunk = List.of(2001L, 2002L, 2003L, 2004L, 2005L, 2006L, 2007L);
        var failures = new HashMap<Long, IOException>();
        for (long number : chunk) failures.put(number, new ConnectException("connect refused"));
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var scheduler = scheduler(proposals(chunk), Files.createDirectory(root.resolve("bound")).toRealPath(),
                logs, failingCollector(failures, seen));

        assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, null, false));

        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, failureLines(logs).size(), logs.toString());
        // The cost claim: one request per failed source, and nothing at all afterwards.
        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, seen.size(),
                "worst case is one request per failed source: " + seen);
        for (long number : List.of(2004L, 2005L, 2006L, 2007L))
            assertTrue(attempted(seen, number).isEmpty(),
                    "source " + number + " must cost zero requests after the bound: " + seen);
        assertTrue(aggregate(logs).contains("evidence_failures=3"), aggregate(logs));
        assertTrue(aggregate(logs).contains("stopped=bound"), aggregate(logs));
        assertTrue(aggregate(logs).contains("unreached=4"), aggregate(logs));
    }

    /** ROLE: a success between failures resets the counter, so an intermittent fault never stops. */
    @Test void failureThenSuccessThenFailureDoesNotTripTheBound() throws Exception {
        var chunk = List.of(2001L, 2002L, 2003L, 2004L, 2005L);
        // Fail, succeed, fail, succeed, fail: three failures but never three in a row.
        var failures = Map.<Long, IOException>of(
                2001L, new ConnectException("a"), 2003L, new ConnectException("b"), 2005L, new ConnectException("c"));
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var scheduler = scheduler(proposals(chunk), Files.createDirectory(root.resolve("reset")).toRealPath(),
                logs, failingCollector(failures, seen));

        assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, null, false));

        assertEquals(3, failureLines(logs).size(), logs.toString());
        // Decisive: every source was still reached, so the bound was never tripped.
        assertFalse(attempted(seen, 2004).isEmpty(), "a reset counter must let collection continue: " + seen);
        assertFalse(attempted(seen, 2005).isEmpty(), seen.toString());
        assertTrue(aggregate(logs).contains("stopped=none"), aggregate(logs));
        assertTrue(aggregate(logs).contains("unreached=0"), aggregate(logs));
        // And the two healthy sources still opened.
        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertEquals(List.of(2002L, 2004L), queued, queued.toString());
    }

    /** ROLE: the bound is a named constant with an injection seam, not a literal in the loop. */
    @Test void theBoundIsANamedInjectableConstant() throws Exception {
        assertEquals(3, SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND);
        var chunk = List.of(2001L, 2002L, 2003L, 2004L);
        var failures = new HashMap<Long, IOException>();
        for (long number : chunk) failures.put(number, new ConnectException("refused"));
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var scheduler = scheduler(proposals(chunk), Files.createDirectory(root.resolve("injected")).toRealPath(),
                logs, failingCollector(failures, seen)).evidenceFailureBound(1);

        scheduler.batchCycleOfKind(chunk, null, false);

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals(1, seen.size(), seen.toString());
        assertThrows(IllegalArgumentException.class, () -> scheduler.evidenceFailureBound(0));
    }

    // ------------------------------------------------------------------ immediate stop

    /** ROLE: a rate limit or armed backoff stops at once, without counting toward the bound. */
    @Test void aRateLimitedOrSuspendedFetchStopsImmediately() throws Exception {
        var cases = new ArrayList<IOException>();
        cases.add(GitHubFetchFailure.http(429, java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true), new byte[0]));
        cases.add(new IOException("evidence backoff"));
        int index = 0;
        for (IOException failure : cases) {
            var chunk = List.of(2001L, 2002L, 2003L, 2004L);
            var failures = new HashMap<Long, IOException>();
            for (long number : chunk) failures.put(number, failure);
            var logs = new ArrayList<String>();
            var seen = new ArrayList<String>();
            var scheduler = scheduler(proposals(chunk),
                    Files.createDirectory(root.resolve("suspended-" + index++)).toRealPath(),
                    logs, failingCollector(failures, seen));

            assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, null, false));

            // One failure only: a provider-wide condition must not burn more quota.
            assertEquals(1, failureLines(logs).size(), logs.toString());
            assertEquals(1, seen.size(), "a suspension must not spend further requests: " + seen);
            assertTrue(aggregate(logs).contains("stopped=suspended"), aggregate(logs));
            assertTrue(aggregate(logs).contains("evidence_failures=1"), aggregate(logs));
        }
    }

    /** ROLE: a 401 stops at once and is classified as auth, not as a rate limit. */
    @Test void anUnauthorizedFetchStopsImmediately() throws Exception {
        var chunk = List.of(2001L, 2002L, 2003L);
        var failures = new HashMap<Long, IOException>();
        for (long number : chunk)
            failures.put(number, new GitHubFetchFailure(GitHubFetchFailure.Code.http_401));
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var scheduler = scheduler(proposals(chunk), Files.createDirectory(root.resolve("auth")).toRealPath(),
                logs, failingCollector(failures, seen));

        assertDoesNotThrow(() -> scheduler.batchCycleOfKind(chunk, null, false));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals(1, seen.size(), "a rejected credential must not be retried: " + seen);
        assertTrue(failureLines(logs).getFirst().contains("stop=auth"), failureLines(logs).toString());
        assertTrue(aggregate(logs).contains("stopped=auth"), aggregate(logs));
    }

    /**
     * ROLE: every classified 403 stops as suspended, whatever its body said.
     *
     * <p>CORRECTED against rev 1, which asserted that a non-rate-limited 403 reports {@code auth}.
     * That was unreachable: every production throw site passes an EMPTY body
     * ({@code SourceEvidenceFetch.java:146,:153,:185}), so {@code GitHubFetchFailure.Message} is
     * always {@code none} and the body text can never be consulted. A 403 is therefore reported
     * uniformly as suspended; only a classified 401 reports {@code auth}.
     */
    @Test void everyClassifiedForbiddenStopsAsSuspendedWhateverItsBodySaid() throws Exception {
        var limited = GitHubFetchFailure.http(403,
                java.net.http.HttpHeaders.of(Map.of("x-ratelimit-remaining", List.of("0")), (a, b) -> true),
                "{\"message\":\"API rate limit exceeded for user\"}".getBytes(StandardCharsets.UTF_8));
        var refused = GitHubFetchFailure.http(403, java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true),
                "{\"message\":\"Must have admin rights\"}".getBytes(StandardCharsets.UTF_8));

        var chunk = List.of(2001L, 2002L);
        var logsLimited = new ArrayList<String>();
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("limited")).toRealPath(), logsLimited,
                failingCollector(Map.of(2001L, limited, 2002L, limited), new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);
        assertTrue(aggregate(logsLimited).contains("stopped=suspended"), aggregate(logsLimited));

        var logsRefused = new ArrayList<String>();
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("refused")).toRealPath(), logsRefused,
                failingCollector(Map.of(2001L, refused, 2002L, refused), new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);
        // Same label: the two 403s are indistinguishable once the body is dropped at the throw site.
        assertTrue(aggregate(logsRefused).contains("stopped=suspended"), aggregate(logsRefused));
        // And a classified 401 is what actually produces auth.
        var logsAuth = new ArrayList<String>();
        var unauthorized = new GitHubFetchFailure(GitHubFetchFailure.Code.http_401);
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("unauthorized")).toRealPath(), logsAuth,
                failingCollector(Map.of(2001L, unauthorized, 2002L, unauthorized), new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);
        assertTrue(aggregate(logsAuth).contains("stopped=auth"), aggregate(logsAuth));
    }

    // ------------------------------------------------------------------ diagnostics and secrecy

    /** ROLE: the per-source line names the subject and the cause type chain, on one bounded line. */
    @Test void thePerSourceLineNamesTheSubjectAndTheCauseChain() throws Exception {
        var chunk = List.of(2001L);
        var logs = new ArrayList<String>();
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("diagnostic")).toRealPath(), logs,
                failingCollector(Map.of(2001L,
                        new IOException("evidence transport failed", new ConnectException("refused"))),
                        new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);

        String line = failureLines(logs).getFirst();
        assertTrue(line.contains("subject=2001"), line);
        assertTrue(line.contains("cause=IOException<-ConnectException"), line);
        assertEquals(1, line.lines().count(), line);
        assertEquals(line, SourceOpenerQueue.oneLine(line), line);
        assertTrue(line.length() <= 120 + SourceOpenerScheduler.EVIDENCE_DIAGNOSTIC_MAX, line);
    }

    /** ROLE: an HTTP failure carries its status into the per-source line. */
    @Test void anHttpFailureCarriesItsStatusIntoTheLine() throws Exception {
        var chunk = List.of(2001L);
        var logs = new ArrayList<String>();
        var headers = java.net.http.HttpHeaders.of(
                Map.of("retry-after", List.of("5"), "x-ratelimit-remaining", List.of("0")), (a, b) -> true);
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("status")).toRealPath(), logs,
                failingCollector(Map.of(2001L, GitHubFetchFailure.http(403, headers, new byte[0])),
                        new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);

        String line = failureLines(logs).getFirst();
        assertTrue(line.contains("cause=GitHubFetchFailure"), line);
        assertTrue(line.contains("http_403"), line);
        assertTrue(line.contains("retry-after=5"), line);
    }

    /** ROLE: a secret-bearing cause message never reaches any log line of the cycle. */
    @Test void aSecretBearingExceptionMessageNeverLeaks() throws Exception {
        var chunk = List.of(2001L);
        var logs = new ArrayList<String>();
        // The exact shape of a real transport exception: request headers with the bearer credential,
        // a URL query, and an embedded forged log record.
        String payload = "Authorization: Bearer " + SENTINEL
                + " GET https://api.github.com/repos/x/y?state=all&token=" + SENTINEL
                + "\n[Intake] forged log line";
        scheduler(proposals(chunk), Files.createDirectory(root.resolve("secret")).toRealPath(), logs,
                failingCollector(Map.of(2001L, new IOException("evidence transport failed",
                        new javax.net.ssl.SSLHandshakeException(payload))), new ArrayList<>()))
                .batchCycleOfKind(chunk, null, false);

        String line = failureLines(logs).getFirst();
        assertFalse(line.contains(SENTINEL), line);
        assertFalse(line.contains("Bearer"), line);
        assertFalse(line.contains("token="), line);
        assertFalse(line.contains("state=all"), line);
        assertFalse(line.contains("api.github.com"), line);
        assertFalse(line.contains("forged log line"), line);
        assertEquals(1, line.lines().count(), line);
        // The useful fact survives: the TYPE is what separates TLS from DNS and connect.
        assertTrue(line.contains("SSLHandshakeException"), line);
        // And nothing else printed during the cycle leaked it either.
        for (String entry : logs) {
            assertFalse(entry.contains(SENTINEL), entry);
            assertFalse(entry.contains("forged log line"), entry);
        }
    }

    // ------------------------------------------------------------------ INCREMENTAL / FULL

    /** ROLE: the unrestricted (INCREMENTAL/FULL) cycle keeps running with one failing source. */
    @Test void theUnrestrictedCycleKeepsRunningWithOneFailingSource() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L);
        var logs = new ArrayList<String>();
        var scheduler = scheduler(proposals(catalogued),
                Files.createDirectory(root.resolve("incremental")).toRealPath(), logs,
                failingCollector(Map.of(2002L, new ConnectException("refused")), new ArrayList<>()));

        assertDoesNotThrow(() -> scheduler.automaticCycle(null));

        var queued = lastQueue.snapshot().stream().map(row -> row.binding().number()).sorted().toList();
        assertEquals(List.of(2001L, 2003L), queued, "the healthy sources must still open");
        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertTrue(aggregate(logs).contains("stopped=none"), aggregate(logs));
        // The cycle still produced its ordinary summary: nothing was aborted.
        assertTrue(logs.stream().anyMatch(line -> line.startsWith("[Intake] catalogue summary")), logs.toString());
    }

    /**
     * ROLE: a LEDGER failure stays fatal, so only GitHub evidence is isolated.
     *
     * <p>Guards the catalogue/ledger semantics the isolation must not touch: the per-source catch
     * is scoped to the two collector calls, so a catalogue read failure still ends the cycle.
     */
    @Test void aLedgerCatalogueFailureIsStillFatal() throws Exception {
        Path journal = Files.createDirectory(root.resolve("ledger-fatal")).toRealPath();
        var rpc = new SourceOpenerLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) throws IOException {
                throw new IOException("catalogue unavailable");
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) { }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal,
                r -> { }, (p, m, e) -> List.of(), false);
        var logs = new ArrayList<String>();
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
             var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(failingCollector(Map.of(), new ArrayList<>()), ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);

            assertThrows(IOException.class, () -> scheduler.automaticCycle(null));
            assertTrue(failureLines(logs).isEmpty(),
                    "a ledger failure is not an evidence failure: " + logs);
        }
    }
}
