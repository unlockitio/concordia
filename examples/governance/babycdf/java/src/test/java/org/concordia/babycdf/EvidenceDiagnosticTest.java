// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The bounded failure diagnostic itself: what it reveals, and what it must never reveal.
 *
 * <p>Live, every transport fault arrived in the log as the single fixed string
 * {@code evidence transport failed}, so DNS, connect, TLS, timeout and an HTTP status were
 * indistinguishable. The diagnostic adds the cause TYPE chain and the sanitized GitHub status, and
 * deliberately never the message of an arbitrary cause: an HTTP client exception quotes the request
 * headers, and the authorization credential is one of them.
 */
class EvidenceDiagnosticTest {
    private static final String SENTINEL = "ghp_SYNTHETIC_NOT_A_CREDENTIAL";

    /** ROLE: the cause chain is what separates DNS from connect, TLS and timeout. */
    @Test void theCauseTypeChainIsReported() {
        assertEquals("cause=IOException<-ConnectException status=transport",
                SourceOpenerScheduler.evidenceDiagnostic(
                        new IOException("evidence transport failed", new ConnectException("refused"))));
        assertTrue(SourceOpenerScheduler.evidenceDiagnostic(
                new IOException("evidence transport failed", new UnknownHostException("api.github.com")))
                .contains("cause=IOException<-UnknownHostException"));
        assertTrue(SourceOpenerScheduler.evidenceDiagnostic(
                new IOException("evidence transport failed", new javax.net.ssl.SSLHandshakeException("handshake")))
                .contains("cause=IOException<-SSLHandshakeException"));
        assertTrue(SourceOpenerScheduler.evidenceDiagnostic(
                new IOException("evidence transport failed", new java.net.SocketTimeoutException("timeout")))
                .contains("cause=IOException<-SocketTimeoutException"));
        // Same for the batch driver's own diagnostic.
        assertEquals("cause=IOException<-ConnectException status=transport",
                IntakeBatchDriver.diagnostic(
                        new IOException("evidence transport failed", new ConnectException("refused"))));
    }

    /** ROLE: an HTTP failure keeps its status and its already-sanitized rate-limit metadata. */
    @Test void httpStatusAndRateLimitMetadataSurvive() {
        var headers = HttpHeaders.of(
                Map.of("retry-after", List.of("5"), "x-ratelimit-remaining", List.of("0")), (a, b) -> true);
        String line = SourceOpenerScheduler.evidenceDiagnostic(GitHubFetchFailure.http(429, headers, new byte[0]));
        assertTrue(line.contains("cause=GitHubFetchFailure"), line);
        assertTrue(line.contains("http_429"), line);
        assertTrue(line.contains("retry-after=5"), line);
        assertTrue(SourceOpenerScheduler.evidenceDiagnostic(
                new GitHubFetchFailure(GitHubFetchFailure.Code.http_401)).contains("http_401"));
        assertTrue(IntakeBatchDriver.diagnostic(GitHubFetchFailure.http(403, headers, new byte[0]))
                .contains("http_403"));
    }

    /**
     * ROLE: no credential, URL query or forged line from a cause message may appear.
     *
     * <p>This is the guard that decides the design: the cause MESSAGE is never emitted, only its
     * type. The payload below is the exact shape a real HTTP client exception carries.
     */
    @Test void noSecretUrlQueryOrForgedLineEverAppears() {
        String payload = "Authorization: Bearer " + SENTINEL
                + " GET https://api.github.com/repos/x/y?state=all&per_page=100&token=" + SENTINEL
                + "\nforged log line\r[Intake] fake";
        for (String line : List.of(
                SourceOpenerScheduler.evidenceDiagnostic(new IOException("evidence transport failed",
                        new javax.net.ssl.SSLHandshakeException(payload))),
                SourceOpenerScheduler.evidenceDiagnostic(new IOException(payload)),
                IntakeBatchDriver.diagnostic(new IOException("evidence transport failed", new IOException(payload))),
                IntakeBatchDriver.diagnostic(new RuntimeException(payload)))) {
            assertFalse(line.contains(SENTINEL), line);
            assertFalse(line.contains("Bearer"), line);
            assertFalse(line.contains("token="), line);
            assertFalse(line.contains("state=all"), line);
            assertFalse(line.contains("api.github.com"), line);
            assertFalse(line.contains("forged log line"), line);
            assertEquals(1, line.lines().count(), line);
            assertFalse(line.contains("\n"), line);
            assertFalse(line.contains("\r"), line);
            // Single-line under the STRONG sanitizer, not merely newline-stripped.
            assertEquals(line, SourceOpenerQueue.oneLine(line), line);
        }
    }

    /** ROLE: a hostile header value cannot ride in on the status summary. */
    @Test void hostileHeaderValuesAreNotCarried() {
        var hostile = HttpHeaders.of(Map.of(
                "retry-after", List.of("secret"),
                "x-ratelimit-reset", List.of("9".repeat(1000)),
                "x-ratelimit-remaining", List.of("-1")), (a, b) -> true);
        String line = SourceOpenerScheduler.evidenceDiagnostic(
                GitHubFetchFailure.http(403, hostile, "not-json secret".getBytes()));
        assertFalse(line.contains("secret"), line);
        assertFalse(line.contains("999999"), line);
        assertTrue(line.length() <= SourceOpenerScheduler.EVIDENCE_DIAGNOSTIC_MAX, line);
    }

    /** ROLE: the line is length-bounded and terminates on any chain, including a self-reference. */
    @Test void theLineIsBoundedAndTerminates() {
        IOException deep = new IOException("ultimate");
        for (int i = 0; i < 300; i++) deep = new IOException("layer " + i, deep);
        String scheduler = SourceOpenerScheduler.evidenceDiagnostic(deep);
        String driver = IntakeBatchDriver.diagnostic(deep);
        assertTrue(scheduler.length() <= SourceOpenerScheduler.EVIDENCE_DIAGNOSTIC_MAX, scheduler);
        assertTrue(driver.length() <= IntakeBatchDriver.DIAGNOSTIC_MAX, driver);
        assertEquals(1, scheduler.lines().count(), scheduler);

        // A real cause CYCLE, which the JDK permits between two distinct throwables even though it
        // rejects self-causation. The walk must terminate on the length bound rather than spin.
        var first = new IOException("first");
        var second = new IOException("second", first);
        first.initCause(second);
        assertSame(second, first.getCause());
        assertSame(first, second.getCause());
        String cyclic = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> SourceOpenerScheduler.evidenceDiagnostic(first));
        assertTrue(cyclic.length() <= SourceOpenerScheduler.EVIDENCE_DIAGNOSTIC_MAX, cyclic);
        assertTrue(assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> IntakeBatchDriver.diagnostic(first)).length() <= IntakeBatchDriver.DIAGNOSTIC_MAX);
    }

    /**
     * ROLE: the evidence transport keeps the cause, so the type chain exists at all.
     *
     * <p>Dropping the cause again at the wrap site collapses every fault back to one
     * indistinguishable string, which is the original defect.
     */
    @Test void theEvidenceTransportPreservesTheCause(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
            throws Exception {
        java.nio.file.Path tokenFile = temp.resolve("synthetic");
        java.nio.file.Files.writeString(tokenFile, SENTINEL);
        var auth = IntakeGitHub.configured(Map.of("INTAKE_GITHUB_TOKEN_FILE", tokenFile.toString()));
        var uri = java.net.URI.create(
                "https://api.github.com/repos/canton-foundation/canton-dev-fund/pulls/2001");

        for (IOException transportFault : List.of(
                new ConnectException("connect refused"),
                new UnknownHostException("api.github.com"),
                new javax.net.ssl.SSLHandshakeException("handshake failed"),
                new java.net.SocketTimeoutException("read timed out"))) {
            // The REAL production transport, with only the send step injected.
            var transport = auth.evidenceTransport(request -> { throw transportFault; });
            var thrown = assertThrows(IOException.class, () -> transport.get(uri, ""));

            // R1: the cause TYPE survives, carried as the message, and the cause itself does NOT.
            // Retaining the throwable would expose the request headers, and the credential with
            // them, to every site that renders a chain.
            assertTrue(thrown.getMessage().startsWith("evidence transport failed"), thrown.getMessage());
            assertNull(thrown.getCause(), "a retained cause would re-expose the credential");
            assertTrue(thrown.getMessage().contains(transportFault.getClass().getSimpleName()),
                    thrown.getMessage());
            assertTrue(SourceOpenerScheduler.evidenceDiagnostic(thrown)
                    .contains(transportFault.getClass().getSimpleName()),
                    SourceOpenerScheduler.evidenceDiagnostic(thrown));
            // The credential still never reaches the message or the rendered trace.
            assertFalse(thrown.getMessage().contains(SENTINEL));
            assertFalse(SourceOpenerScheduler.evidenceDiagnostic(thrown).contains(SENTINEL));
        }
    }

    /**
     * ROLE: a header-quoting transport exception leaks nothing, and leaves no cause to render.
     *
     * <p>R1: the originating throwable is not attached at all, so there is no chain for a logger,
     * {@code printStackTrace} or the JVM to walk into. Only the reduced type chain crosses.
     */
    @Test void aHeaderQuotingFailureLeaksNothingAndLeavesNoCause(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        java.nio.file.Path tokenFile = temp.resolve("synthetic");
        java.nio.file.Files.writeString(tokenFile, SENTINEL);
        var auth = IntakeGitHub.configured(Map.of("INTAKE_GITHUB_TOKEN_FILE", tokenFile.toString()));
        // A transport whose exception quotes the request headers, which is what really happens.
        var transport = auth.evidenceTransport(request ->
                { throw new IOException("failed sending " + request.headers().map()); });
        var thrown = assertThrows(IOException.class, () -> transport.get(
                java.net.URI.create("https://api.github.com/repos/canton-foundation/canton-dev-fund/pulls/2001"), ""));

        assertNull(thrown.getCause(), "no cause may be retained; see EvidenceTransportFailure");
        String line = SourceOpenerScheduler.evidenceDiagnostic(thrown);
        assertFalse(line.contains(SENTINEL), line);
        assertFalse(line.contains("Bearer"), line);
        assertFalse(line.contains("Authorization"), line);
        assertEquals("cause=IOException status=transport", line);
        assertFalse(IntakeBatchDriver.diagnostic(thrown).contains(SENTINEL));
    }
}
