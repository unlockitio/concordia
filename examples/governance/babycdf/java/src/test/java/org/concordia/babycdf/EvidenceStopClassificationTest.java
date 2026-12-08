// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandServiceOuterClass;
import com.daml.ledger.api.v2.EventOuterClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R2: the stop classification must rest on what production actually throws and exposes.
 *
 * <p>Two shapes were previously assumed and are not reachable:
 * <ul>
 *   <li>a 401 is NOT thrown as a classified {@code GitHubFetchFailure}. {@code fresh()} classifies
 *       only 403 and 429 ({@code SourceEvidenceFetch.java:143}); a 401 falls through to the generic
 *       {@code IOException("uncached evidence reread failed")} at {@code :148};</li>
 *   <li>every throw site passes an EMPTY body, so {@code GitHubFetchFailure.Message} is always
 *       {@code none} and a rate-limited 403 can never be recognised from the message enum.</li>
 * </ul>
 *
 * <p>These tests therefore drive the REAL {@link SourceEvidenceFetch} through a fake transport that
 * returns real HTTP statuses and headers, assert the resulting stop label, and count the requests
 * actually issued. The classification now reads the fetch's own {@code requestsAvailable()} state,
 * which production arms before throwing.
 */
class EvidenceStopClassificationTest extends AllEligibleSourceRoundsTest {

    /** One recorded request, so the per-status request count is measured and not assumed. */
    private record Call(String target, int status) { }

    /**
     * A collector over the REAL fetch, answering a chosen status for every evidence request.
     *
     * @param headers headers returned with the failing status, exactly as GitHub would
     */
    private SourceEvidenceCollector collectorAnswering(int status, Map<String, List<String>> headers,
            List<Call> calls) {
        var fetch = new SourceEvidenceFetch((uri, etag) -> {
            calls.add(new Call(uri.getPath(), status));
            return new SourceEvidenceFetch.Response(status, new byte[0], "", "", headers);
        }, Clock.fixed(NOW, ZoneOffset.UTC), until -> { }, message -> { }, false);
        return new SourceEvidenceCollector(fetch);
    }

    private SourceOpenerScheduler schedulerOver(List<Long> catalogued, SourceEvidenceCollector collector,
            Path journal, List<String> logs) throws Exception {
        var rows = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number : catalogued) rows.add(credential(number, true, SourceEvidenceCollector.REPO));
        return scheduler(rows, journal, logs, collector);
    }

    private static String aggregate(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence_failures="))
                .findFirst().orElseThrow(() -> new AssertionError("no aggregate line in " + logs));
    }

    private static List<String> failureLines(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] evidence failed")).toList();
    }

    /** Headers GitHub sends with a primary rate limit: remaining 0 plus a reset in the future. */
    private static Map<String, List<String>> rateLimited() {
        long reset = NOW.plusSeconds(300).getEpochSecond();
        return Map.of("x-ratelimit-remaining", List.of("0"),
                "x-ratelimit-reset", List.of(Long.toString(reset)));
    }

    /** A secondary limit whose Retry-After exceeds the per-call retry cap, so it is not waited out. */
    private static Map<String, List<String>> retryAfterAboveCap() {
        return Map.of("retry-after",
                List.of(Long.toString(SourceEvidenceFetch.RETRY_WAIT_MAX.plusMinutes(10).toSeconds())));
    }

    // ------------------------------------------------------------------ per-status classification

    /**
     * ROLE: a real evidence-path 401 is bounded, NOT an immediate auth stop. Documented limitation.
     *
     * <p>EMPIRICALLY ESTABLISHED, against my own first assumption. On the evidence path a 401 is
     * observed by {@code pages()}, which returns {@code new Partial(pages,next,"http_401")}
     * ({@code SourceEvidenceFetch.java:199}) and arms NO suspension: only 403 and 429 enter the
     * suspension branch at {@code :175-179}. So {@code requestsAvailable()} stays true, the status
     * never reaches the scheduler as a classified {@code GitHubFetchFailure}, and the resulting
     * exception is an ordinary {@code IOException} indistinguishable from a transport fault.
     *
     * <p>The consecutive-failure bound is therefore what limits a 401's cost: 3 sources, not the
     * whole catalogue. Labelling it {@code auth} would require a production change to the evidence
     * fetch to propagate the 401 category, which is outside this slice's remit (diagnostics plus
     * isolation, no transport change). This test pins the ACTUAL behaviour so the limitation is
     * visible rather than assumed away.
     */
    @Test void aRealUnauthorizedIsBoundedAndNotYetLabelledAuth() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L, 2005L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(401, Map.of(), calls);
        var journal = Files.createDirectory(root.resolve("real-401")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        // Bounded, so a rejected credential costs 3 sources rather than the whole inventory.
        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, failureLines(logs).size(), logs.toString());
        assertEquals("bound", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, distinctSources(calls), calls.toString());
        // COST, measured rather than assumed. A 401 is NOT refused on the first response: the
        // collection continues to /pulls/<n>/files and then to the uncached fresh() re-read, which
        // is where it finally fails. So one 401 source costs 3 requests, and the bound caps a
        // rejected token at 3 sources x 3 requests = 9, not 3. Pinned so the real cost is visible.
        assertEquals(3 * SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, calls.size(),
                "a rejected token costs three requests per bounded source: " + calls);
        assertTrue(calls.stream().allMatch(call -> call.status() == 401), calls.toString());
        // The fetch is NOT suspended by a 401 on this path, which is why it is not an auth stop.
        assertTrue(collector.requestsAvailable(),
                "an evidence-path 401 arms no suspension; see SourceEvidenceFetch:175-179 and :199");

        // OPERATOR VISIBILITY: the line must show that the PROVIDER rejected the request, not
        // merely report a generic transport fault. A bare "status=transport" cannot be told apart
        // from a DNS or TLS failure, which is exactly what this slice set out to fix.
        //
        // It cannot say "http_401" here: that status is lost inside the fetch before the scheduler
        // sees it (pages returns it in a Partial, then the uncached re-read throws a fixed-string
        // IOException). Naming the rejected re-read is the most the scheduler can prove without
        // changing the transport, which is out of scope. See RISKS and INTAKE.md.
        String line = failureLines(logs).getFirst();
        assertTrue(line.contains("status=uncached_reread_rejected"),
                "the diagnostic must show a provider rejection, not a bare transport fault: " + line);
        assertFalse(line.contains("status=transport"), line);
        assertEquals(1, line.lines().count(), line);
    }

    /** ROLE: a genuine transport fault is still reported as transport, so the two stay distinct. */
    @Test void aGenuineTransportFaultIsStillReportedAsTransport() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        var seen = new ArrayList<String>();
        var logs = new ArrayList<String>();
        var journal = Files.createDirectory(root.resolve("transport-fault")).toRealPath();
        var collector = throwingCollector(new java.net.ConnectException("connect refused"), seen);

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        String line = failureLines(logs).getFirst();
        assertTrue(line.contains("status=transport"), line);
        assertFalse(line.contains("uncached_reread_rejected"), line);
        assertTrue(line.contains("ConnectException"), line);
    }

    /**
     * ROLE: a classified 401 that DOES reach the scheduler is labelled auth.
     *
     * <p>Keeps the auth branch honest and tested. {@code fresh()} throws a classified
     * {@code GitHubFetchFailure} for 403/429, and other producers (Advisory, OfflineFile) construct
     * one directly, so a {@code http_401} code is representable and the branch must handle it. It
     * is simply not reachable from the evidence pagination path today.
     */
    @Test void aClassifiedUnauthorizedIsLabelledAuth() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L);
        var logs = new ArrayList<String>();
        var seen = new ArrayList<String>();
        var journal = Files.createDirectory(root.resolve("classified-401")).toRealPath();
        var collector = throwingCollector(new GitHubFetchFailure(GitHubFetchFailure.Code.http_401), seen);

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals("auth", stopOf(aggregate(logs)), aggregate(logs));
        assertTrue(failureLines(logs).getFirst().contains("http_401"), failureLines(logs).toString());
    }

    /** A collector whose every evidence request throws the supplied failure. */
    private SourceEvidenceCollector throwingCollector(IOException failure, List<String> seen) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            seen.add(uri.getPath());
            throw failure;
        }, Clock.fixed(NOW, ZoneOffset.UTC), until -> { }, message -> { }, false));
    }

    /** ROLE: a real 403 with remaining 0 stops at once as suspended, not as auth. */
    @Test void aRealRateLimitedForbiddenStopsAsSuspended() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(403, rateLimited(), calls);
        var journal = Files.createDirectory(root.resolve("real-403-limited")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals("suspended", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(1, distinctSources(calls), calls.toString());
    }

    /** ROLE: a real 403 secondary limit above the retry cap stops as suspended, without waiting. */
    @Test void aSecondaryLimitAboveTheCapStopsAsSuspended() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(403, retryAfterAboveCap(), calls);
        var journal = Files.createDirectory(root.resolve("real-403-secondary")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals("suspended", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(1, distinctSources(calls), calls.toString());
    }

    /** ROLE: a real 429 stops at once as suspended. */
    @Test void aRealTooManyRequestsStopsAsSuspended() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(429, rateLimited(), calls);
        var journal = Files.createDirectory(root.resolve("real-429")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals("suspended", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(1, distinctSources(calls), calls.toString());
    }

    /**
     * ROLE: a plain 403 with no rate-limit evidence stops as suspended.
     *
     * <p>SourceHttpFailure suspends a 403 that carries no valid retry evidence
     * ({@code SourceHttpFailure.java:59}), so the fetch reports no requests available and the stop
     * is correct. It is labelled suspended rather than auth because the status alone does not prove
     * a credential problem; only a 401 does.
     */
    @Test void aPlainForbiddenStopsAsSuspended() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(403, Map.of(), calls);
        var journal = Files.createDirectory(root.resolve("real-403-plain")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(1, failureLines(logs).size(), logs.toString());
        assertEquals("suspended", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(1, distinctSources(calls), calls.toString());
    }

    /**
     * ROLE: a 404 does NOT stop the loop, and is bounded by the consecutive-failure bound instead.
     *
     * <p>Documented deliberately: a 404 is per-source (a deleted or invisible pull request), it
     * arms no suspension, so {@code requestsAvailable()} stays true and the next source may well
     * succeed. Stopping on it would let one missing source halt the cycle. It therefore counts
     * toward the bound like any ordinary failure.
     */
    @Test void aNotFoundDoesNotStopTheLoopAndIsBoundedInstead() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L, 2005L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(404, Map.of(), calls);
        var journal = Files.createDirectory(root.resolve("real-404")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        // Not an immediate stop: the bound is what limits the cost.
        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, failureLines(logs).size(), logs.toString());
        assertEquals("bound", stopOf(aggregate(logs)), aggregate(logs));
        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, distinctSources(calls), calls.toString());
    }

    /** ROLE: a 5xx is likewise per-source and bounded, not an immediate stop. */
    @Test void aServerErrorIsBoundedNotAnImmediateStop() throws Exception {
        var catalogued = List.of(2001L, 2002L, 2003L, 2004L, 2005L);
        var calls = new ArrayList<Call>();
        var logs = new ArrayList<String>();
        var collector = collectorAnswering(503, Map.of(), calls);
        var journal = Files.createDirectory(root.resolve("real-503")).toRealPath();

        assertDoesNotThrow(() -> schedulerOver(catalogued, collector, journal, logs).automaticCycle(null));

        assertEquals(SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND, failureLines(logs).size(), logs.toString());
        assertEquals("bound", stopOf(aggregate(logs)), aggregate(logs));
    }

    // ------------------------------------------------------------------ the signal itself

    /**
     * ROLE: pins exactly which statuses arm the fetch's suspension, which is the stop signal.
     *
     * <p>This is the ground truth the classification depends on, asserted against the real fetch
     * rather than assumed. 403 and 429 arm it ({@code SourceEvidenceFetch.java:175-179}); 401, 404
     * and 5xx do not, because {@code pages()} returns their status in a {@code Partial} at
     * {@code :199} without touching {@code suspended} or {@code blockedUntil}.
     */
    @Test void onlyRateLimitStatusesArmTheFetchSuspension() throws Exception {
        for (int status : List.of(403, 429)) {
            var collector = collectorAnswering(status, rateLimited(), new ArrayList<>());
            assertTrue(collector.requestsAvailable(), "fresh fetch must start available");
            assertThrows(IOException.class, () -> collector.readyProposal(2001L, NOW));
            assertFalse(collector.requestsAvailable(),
                    "status " + status + " must leave the fetch unavailable, which is the stop signal");
        }
        // 401 is in this group: it arms nothing, which is the documented limitation above.
        for (int status : List.of(401, 404, 503)) {
            var collector = collectorAnswering(status, Map.of(), new ArrayList<>());
            assertThrows(IOException.class, () -> collector.readyProposal(2001L, NOW));
            assertTrue(collector.requestsAvailable(),
                    "status " + status + " arms no suspension, so it must leave requests available");
        }
    }

    private static String stopOf(String aggregateLine) {
        int at = aggregateLine.indexOf("stopped=");
        return at < 0 ? "" : aggregateLine.substring(at + "stopped=".length()).trim();
    }

    private static long distinctSources(List<Call> calls) {
        return calls.stream().map(call -> {
            var matcher = java.util.regex.Pattern.compile("/(?:pulls|issues)/(\\d+)").matcher(call.target());
            return matcher.find() ? matcher.group(1) : "";
        }).filter(value -> !value.isEmpty()).distinct().count();
    }
}
