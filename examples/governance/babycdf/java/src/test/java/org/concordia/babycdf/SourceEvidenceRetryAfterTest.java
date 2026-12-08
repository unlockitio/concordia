// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/**
 * S6: GitHub secondary rate limits. A 403/429 carrying {@code Retry-After} names an authoritative
 * short wait, so the fetch waits it out and reissues the same request a bounded number of times
 * instead of abandoning the collection.
 *
 * <p>No real sleeping: the {@link SourceEvidenceFetch.Pause} seam is injected and drives a mutable
 * test clock, so every wait is observed rather than performed.
 */
class SourceEvidenceRetryAfterTest {
    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    private static final String URL = "https://api.github.com/repos/canton-foundation/canton-dev-fund/issues/540";

    /** Test clock the injected pause advances, so a bounded wait is observable without sleeping. */
    private static final class Ticking extends Clock {
        private Instant now;
        Ticking(Instant start) { this.now = start; }
        public ZoneOffset getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public Instant instant() { return now; }
        void set(Instant value) { now = value; }
    }

    private static SourceEvidenceFetch.Response limited(String retryAfter) {
        return new SourceEvidenceFetch.Response(429, new byte[0], "", "", Map.of("Retry-After", List.of(retryAfter)));
    }

    private static SourceEvidenceFetch.Response ok(String body) {
        return new SourceEvidenceFetch.Response(200, body.getBytes(), "tag", "", Map.of());
    }

    // ----- the retry happens, and is bounded -----

    @Test void aSecondaryLimitIsWaitedOutAndTheSameRequestSucceeds() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var waits = new ArrayList<Instant>();
        var log = new ArrayList<String>();
        var fetch = new SourceEvidenceFetch((uri, etag) ->
                calls.incrementAndGet() == 1 ? limited("120") : ok("[]"),
                clock, reset -> { waits.add(reset); clock.set(reset); }, log::add, true);
        var result = fetch.pages(URL, 5, 5, Duration.ofSeconds(30));
        assertEquals("complete", result.status(), "the retried request must complete the page");
        assertEquals(2, calls.get(), "exactly one retry: the limited request plus the reissue");
        // The wait is the provider's own bounded delay, not a guess.
        assertEquals(List.of(NOW.plusSeconds(120)), waits);
        assertTrue(log.stream().anyMatch(line -> line.contains("secondary rate limit retry 1/2")), log.toString());
    }

    @Test void theRetryIsBoundedAndThenReportsTheLimitRatherThanLoopingForever() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> { calls.incrementAndGet(); return limited("120"); },
                clock, reset -> clock.set(reset), line -> { }, true);
        var result = fetch.pages(URL, 10, 10, Duration.ofSeconds(30));
        // Bounded: the original request plus at most SECONDARY_LIMIT_RETRIES reissues.
        assertEquals(1 + SourceEvidenceFetch.SECONDARY_LIMIT_RETRIES, calls.get());
        assertEquals("http_429", result.status(), "an exhausted retry still reports the limit");
        assertEquals(2, SourceEvidenceFetch.SECONDARY_LIMIT_RETRIES);
    }

    @Test void a403SecondaryLimitIsRetriedOnTheSameTerms() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> calls.incrementAndGet() == 1
                ? new SourceEvidenceFetch.Response(403, new byte[0], "", "", Map.of("Retry-After", List.of("60")))
                : ok("[]"), clock, reset -> clock.set(reset), line -> { }, true);
        assertEquals("complete", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(2, calls.get());
    }

    @Test void theUncachedRereadPathAlsoHonoursRetryAfter() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) ->
                calls.incrementAndGet() == 1 ? limited("90") : ok("{}"),
                clock, reset -> clock.set(reset), line -> { }, true);
        var page = fetch.fresh(URL);
        assertNotNull(page);
        assertEquals(2, calls.get(), "fresh() must retry once, not fail the reread");
    }

    // ----- budget accounting -----

    /**
     * The WAIT costs no request. Only the reissued request itself is a request, and it is charged
     * against the caller's own {@code requestBudget} like any other.
     */
    @Test void theWaitCostsNoRequestButTheReissuedRequestCountsAgainstTheBudget() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> { calls.incrementAndGet(); return limited("120"); },
                clock, reset -> clock.set(reset), line -> { }, true);
        // Budget of exactly 1: the first request is spent, so no reissue may be made.
        var result = fetch.pages(URL, 1, 5, Duration.ofSeconds(30));
        assertEquals(1, calls.get(), "a spent request budget forbids the reissue");
        assertEquals("partial", result.status());
    }

    /** The provider-mandated wait must not be charged as collection time. */
    @Test void theWaitDoesNotConsumeThePageDeadline() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) ->
                calls.incrementAndGet() == 1 ? limited("120") : ok("[]"),
                clock, reset -> clock.set(reset), line -> { }, true);
        // The 120 s wait is far longer than the 30 s page deadline, yet the page still completes.
        assertEquals("complete", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(NOW.plusSeconds(120), clock.instant(), "the wait really advanced the clock");
    }

    // ----- fail-closed cases are unchanged -----

    /** Missing or invalid retry evidence suspends, exactly as before: it is never retried. */
    @Test void absentOrInvalidRetryEvidenceIsNeverRetried() throws Exception {
        for (Map<String, List<String>> headers : List.of(
                Map.<String, List<String>>of(),
                Map.of("Retry-After", List.of("-1")),
                Map.of("Retry-After", List.of("1.5")),
                Map.of("Retry-After", List.of("86401")),
                Map.of("Retry-After", List.of("10", "20")))) {
            var clock = new Ticking(NOW);
            var calls = new AtomicInteger();
            var fetch = new SourceEvidenceFetch((uri, etag) -> {
                calls.incrementAndGet();
                return new SourceEvidenceFetch.Response(429, new byte[0], "", "", headers);
            }, clock, reset -> fail("suspended policy must never wait"), line -> { }, true);
            assertEquals("http_429", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
            assertEquals(1, calls.get(), "no retry for " + headers);
            // And the backoff still latches, so the next cycle does not re-ask.
            assertEquals("backoff", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
            assertEquals(1, calls.get());
        }
    }

    @Test void aWaitThatDoesNotReachTheDeadlineFailsClosed() throws Exception {
        var clock = new Ticking(NOW);
        var fetch = new SourceEvidenceFetch((uri, etag) -> limited("120"),
                clock, reset -> { /* a pause that does not actually wait */ }, line -> { }, true);
        var failure = assertThrows(IOException.class, () -> fetch.pages(URL, 5, 5, Duration.ofSeconds(30)));
        assertTrue(failure.getMessage().contains("did not reach the retry deadline"), failure.getMessage());
    }

    // ----- default is off, so existing behaviour is preserved -----

    /**
     * Existing callers and tests assert exactly ONE request on a limited response, so the retry is
     * opt-in. This pins that default rather than leaving it implicit.
     */
    @Test void withoutTheRetryEnabledTheBehaviourIsExactlyOneRequestThenBackoff() throws Exception {
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> { calls.incrementAndGet(); return limited("120"); },
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertEquals("http_429", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals("backoff", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get());
        // The four-argument constructor also defaults to off.
        var calls4 = new AtomicInteger();
        var fetch4 = new SourceEvidenceFetch((uri, etag) -> { calls4.incrementAndGet(); return limited("120"); },
                Clock.fixed(NOW, ZoneOffset.UTC), reset -> fail("must not wait"), line -> { });
        assertEquals("http_429", fetch4.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls4.get());
    }

    // ----- R2: the retry wait is capped independently of the provider's delay -----

    /**
     * {@code SourceHttpFailure} accepts delays up to 24 h, which is the right bound for staying
     * backed off and the wrong bound for sleeping inside one call. A delay above
     * {@link SourceEvidenceFetch#RETRY_WAIT_MAX} must take the unchanged abandon path.
     */
    @Test void aDelayAboveTheRetryCapIsNotWaitedOutAndNotRetried() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> { calls.incrementAndGet(); return limited("3600"); },
                clock, reset -> fail("a delay above the cap must never be waited out"), line -> { }, true);
        // Exactly one request, and the pre-existing reporting is unchanged.
        assertEquals("http_429", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get(), "no retry above the cap");
        assertEquals(NOW, clock.instant(), "no wait was performed");
        // And the existing blocked behaviour still latches, so the next cycle does not re-ask.
        assertEquals("backoff", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get());
    }

    /** The boundary itself is retried: the cap is inclusive, not an off-by-one abandon. */
    @Test void aWaitExactlyAtTheCapIsWaitedOutAndRetried() throws Exception {
        long capSeconds = SourceEvidenceFetch.RETRY_WAIT_MAX.toSeconds();
        assertEquals(300, capSeconds, "the cap is five minutes");
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var waits = new ArrayList<Instant>();
        var fetch = new SourceEvidenceFetch((uri, etag) ->
                calls.incrementAndGet() == 1 ? limited(Long.toString(capSeconds)) : ok("[]"),
                clock, reset -> { waits.add(reset); clock.set(reset); }, line -> { }, true);
        assertEquals("complete", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(2, calls.get(), "a wait at the cap is retried");
        assertEquals(List.of(NOW.plusSeconds(capSeconds)), waits);
        // One second over the cap is refused, which pins the boundary from both sides.
        var overClock = new Ticking(NOW);
        var overCalls = new AtomicInteger();
        var over = new SourceEvidenceFetch((uri, etag) -> {
            overCalls.incrementAndGet();
            return limited(Long.toString(capSeconds + 1));
        }, overClock, reset -> fail("one second over the cap must not wait"), line -> { }, true);
        assertEquals("http_429", over.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, overCalls.get());
    }

    /**
     * The policy also derives a delay from the PRIMARY limit's reset, which is typically an hour
     * away. That must not become a retry wait either.
     */
    @Test void aPrimaryLimitResetBeyondTheCapIsNotWaitedOut() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var headers = Map.of(
                "X-RateLimit-Remaining", List.of("0"),
                "X-RateLimit-Reset", List.of(Long.toString(NOW.plusSeconds(3600).getEpochSecond())));
        var fetch = new SourceEvidenceFetch((uri, etag) -> {
            calls.incrementAndGet();
            return new SourceEvidenceFetch.Response(429, new byte[0], "", "", headers);
        }, clock, reset -> fail("a primary-limit reset must not be waited out by the retry"), line -> { }, true);
        assertEquals("http_429", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get());
        assertEquals(NOW, clock.instant());
    }

    /** The worst case one call can now block for is bounded and small. */
    @Test void theTotalWaitOneCallCanIncurIsBounded() throws Exception {
        var clock = new Ticking(NOW);
        var fetch = new SourceEvidenceFetch((uri, etag) -> limited("300"),
                clock, reset -> clock.set(reset), line -> { }, true);
        fetch.pages(URL, 10, 10, Duration.ofSeconds(30));
        long waited = java.time.Duration.between(NOW, clock.instant()).toSeconds();
        long worstCase = SourceEvidenceFetch.RETRY_WAIT_MAX.toSeconds() * SourceEvidenceFetch.SECONDARY_LIMIT_RETRIES;
        assertEquals(worstCase, waited, "two retries at the cap");
        assertEquals(600, worstCase, "the worst case is ten minutes, not two days");
    }

    @Test void aSuccessfulResponseIsNeverRetried() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> { calls.incrementAndGet(); return ok("[]"); },
                clock, reset -> fail("a success must never wait"), line -> { }, true);
        assertEquals("complete", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get());
    }

    /** A non-rate status keeps its own reporting; it is not a secondary limit. */
    @Test void otherFailuresAreNotTreatedAsSecondaryLimits() throws Exception {
        var clock = new Ticking(NOW);
        var calls = new AtomicInteger();
        var fetch = new SourceEvidenceFetch((uri, etag) -> {
            calls.incrementAndGet();
            return new SourceEvidenceFetch.Response(500, new byte[0], "", "", Map.of("Retry-After", List.of("120")));
        }, clock, reset -> fail("a 500 is not a secondary limit"), line -> { }, true);
        assertEquals("http_500", fetch.pages(URL, 5, 5, Duration.ofSeconds(30)).status());
        assertEquals(1, calls.get());
    }
}
