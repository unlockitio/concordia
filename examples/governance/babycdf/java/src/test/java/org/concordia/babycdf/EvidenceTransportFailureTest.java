// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R1: the transport failure must expose the cause TYPE and never a renderable cause chain.
 *
 * <p>Attaching the raw transport exception as a cause would hand the credential to every site that
 * prints a chain: {@link Throwable#printStackTrace()}, the JVM's printout for an exception reaching
 * {@code main}, a logging framework, and {@code String.valueOf(throwable)}. An HTTP client exception
 * message can quote the request headers, and {@code Authorization: Bearer <token>} is one of them.
 *
 * <p>These tests drive the REAL {@code IntakeGitHub.evidenceTransport} with only the send step
 * injected, so they bind to production code rather than to a mirror of it.
 */
class EvidenceTransportFailureTest {
    @TempDir Path temp;
    /** Stands in for the bearer credential a real transport exception would quote. */
    private static final String SENTINEL = "ghp_SYNTHETIC_NOT_A_CREDENTIAL";
    private static final URI EVIDENCE =
            URI.create("https://api.github.com/repos/canton-foundation/canton-dev-fund/pulls/2001");

    private IntakeGitHub configured() throws IOException {
        Path file = temp.resolve("synthetic");
        Files.writeString(file, SENTINEL);
        return IntakeGitHub.configured(Map.of("INTAKE_GITHUB_TOKEN_FILE", file.toString()));
    }

    /** Every rendering of a throwable a real logger or the JVM could produce. */
    private static String everyRendering(Throwable thrown) {
        var trace = new StringWriter();
        thrown.printStackTrace(new PrintWriter(trace));
        var stream = new ByteArrayOutputStream();
        thrown.printStackTrace(new PrintStream(stream));
        return String.join("\n",
                String.valueOf(thrown),
                thrown.toString(),
                String.valueOf(thrown.getMessage()),
                String.valueOf(thrown.getCause()),
                trace.toString(),
                stream.toString());
    }

    /**
     * ROLE: the sentinel never appears in ANY rendering of the thrown exception, and there is no
     * cause to walk into.
     */
    @Test void noRenderingOfTheThrownFailureEverContainsTheCredential() throws Exception {
        var auth = configured();
        // Exactly the shape of a real HTTP client failure: the request headers, which carry the
        // bearer credential, plus a URL query and an embedded forged log record.
        var transport = auth.evidenceTransport(request -> {
            throw new IOException("failed sending " + request.headers().map()
                    + " query=state=all&token=" + SENTINEL + "\n[Intake] forged log line");
        });

        var thrown = assertThrows(IOException.class, () -> transport.get(EVIDENCE, ""));

        String rendered = everyRendering(thrown);
        assertFalse(rendered.contains(SENTINEL), rendered);
        assertFalse(rendered.contains("Bearer"), rendered);
        assertFalse(rendered.contains("token="), rendered);
        assertFalse(rendered.contains("forged log line"), rendered);
        // There is no cause at all, so no chain can ever be rendered.
        assertNull(thrown.getCause(), "a retained cause would re-expose the credential");
        assertEquals(0, thrown.getSuppressed().length);
    }

    /** ROLE: the cause TYPE survives, which is what makes DNS, connect, TLS and timeout distinct. */
    @Test void theCauseTypeSurvivesWithoutTheCause() throws Exception {
        var auth = configured();
        for (IOException fault : List.of(
                new ConnectException("connect refused"),
                new UnknownHostException("api.github.com"),
                new javax.net.ssl.SSLHandshakeException("handshake failed"),
                new java.net.SocketTimeoutException("read timed out"))) {
            var transport = auth.evidenceTransport(request -> { throw fault; });
            var thrown = assertThrows(IOException.class, () -> transport.get(EVIDENCE, ""));

            assertNull(thrown.getCause());
            assertTrue(thrown.getMessage().startsWith(EvidenceTransportFailure.PREFIX), thrown.getMessage());
            assertTrue(thrown.getMessage().contains(fault.getClass().getSimpleName()), thrown.getMessage());
            assertTrue(SourceOpenerScheduler.evidenceDiagnostic(thrown)
                    .contains(fault.getClass().getSimpleName()),
                    SourceOpenerScheduler.evidenceDiagnostic(thrown));
            // And the fault's own message, which could hold anything, is absent.
            assertFalse(everyRendering(thrown).contains("refused")
                    && fault instanceof ConnectException, everyRendering(thrown));
        }
    }

    /** ROLE: the message prefix is unchanged, so existing assertions and narration still match. */
    @Test void theMessagePrefixIsUnchanged() throws Exception {
        var transport = configured().evidenceTransport(request -> { throw new ConnectException("x"); });
        var thrown = assertThrows(IOException.class, () -> transport.get(EVIDENCE, ""));
        assertTrue(thrown.getMessage().startsWith("evidence transport failed"), thrown.getMessage());
    }

    /** ROLE: the carrier refuses to accept a cause later, so the exposure cannot be reintroduced. */
    @Test void theCarrierCannotBeGivenACauseAfterwards() {
        var carrier = EvidenceTransportFailure.of(new ConnectException("refused"));
        assertNull(carrier.getCause());
        assertThrows(UnsupportedOperationException.class,
                () -> carrier.initCause(new IOException("late")));
        assertNull(carrier.getCause());
    }

    /** ROLE: the chain is bounded and terminates on a genuine two-element cause cycle. */
    @Test void theChainIsBoundedAndTerminates() {
        IOException deep = new IOException("ultimate");
        for (int i = 0; i < 300; i++) deep = new IOException("layer " + i, deep);
        var carrier = EvidenceTransportFailure.of(deep);
        assertTrue(carrier.chain().length() <= EvidenceTransportFailure.MAX_CHAIN_CHARS, carrier.chain());
        assertEquals(1, carrier.getMessage().lines().count());

        var first = new IOException("first");
        var second = new IOException("second", first);
        first.initCause(second);
        var cyclic = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> EvidenceTransportFailure.of(first));
        assertTrue(cyclic.chain().length() <= EvidenceTransportFailure.MAX_CHAIN_CHARS, cyclic.chain());
    }

    /**
     * ROLE: this method's own fixed-string signals keep their meaning.
     *
     * <p>The same catch wraps the body deadline, body read failure and response bound signals, so
     * those must still be distinguishable as IOException rather than being lost.
     */
    @Test void theCarrierStillNamesAnInternalIoSignal() {
        var carrier = EvidenceTransportFailure.of(new IOException("evidence body deadline"));
        assertEquals("IOException", carrier.chain());
        assertFalse(carrier.getMessage().contains("deadline"),
                "an internal signal's text is not carried either: " + carrier.getMessage());
    }
}
