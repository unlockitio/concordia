// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;

/**
 * An evidence transport failure reduced to the exception TYPE chain, carrying no cause.
 *
 * <p>Live, every transport fault reached the log as the single fixed string
 * {@code evidence transport failed}, so DNS, connect, TLS, timeout and an HTTP status were
 * indistinguishable. The useful discriminator is the originating exception TYPE, which is a class
 * name and therefore code identity rather than request content.
 *
 * <p>The originating throwable is deliberately NOT attached as a cause. An HTTP client exception
 * message can quote the request headers, and {@code Authorization: Bearer <token>} is one of them.
 * Attaching it would expose the credential to every site that renders a chain, including
 * {@link Throwable#printStackTrace()}, the JVM's own printout for an exception that reaches
 * {@code main}, a logging framework, and {@code String.valueOf(throwable)}. This class therefore
 * keeps the type chain as its OWN message and reports {@code null} for its cause, so there is no
 * chain to render.
 *
 * <p>The message prefix is unchanged, so existing assertions and operator narration that match
 * {@code evidence transport failed} keep working.
 */
final class EvidenceTransportFailure extends IOException {
    /** Unchanged prefix, so existing assertions and narration keep matching. */
    static final String PREFIX = "evidence transport failed";
    /** Hard cap on the rendered chain, so a pathological nesting cannot flood a log record. */
    static final int MAX_CHAIN_CHARS = 120;

    private final String chain;

    private EvidenceTransportFailure(String chain) {
        // No cause argument: there is deliberately nothing to walk into.
        super(PREFIX + " (" + chain + ")");
        this.chain = chain;
    }

    /**
     * Reduces {@code failure} and its causes to their type simple names, outermost first.
     *
     * <p>Only {@code getClass().getSimpleName()} is read from each link. No message, no suppressed
     * exception and no stack frame is copied, so nothing attacker-influenced or credential-bearing
     * is carried over.
     */
    static EvidenceTransportFailure of(Throwable failure) {
        var types = new StringBuilder();
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        for (Throwable walk = failure; walk != null && types.length() < MAX_CHAIN_CHARS; walk = walk.getCause()) {
            // Identity-based cycle guard: the JDK forbids self-causation but permits a cycle
            // between two distinct throwables, which would otherwise loop here.
            if (!seen.add(walk)) break;
            if (!types.isEmpty()) types.append("<-");
            types.append(walk.getClass().getSimpleName());
        }
        String rendered = types.isEmpty() ? "unknown" : types.toString();
        if (rendered.length() > MAX_CHAIN_CHARS) rendered = rendered.substring(0, MAX_CHAIN_CHARS);
        return new EvidenceTransportFailure(rendered);
    }

    /** The exception type chain, outermost first, for example {@code IOException<-ConnectException}. */
    String chain() { return chain; }

    /**
     * Always {@code null}: this carrier exists precisely so that no chain can be rendered.
     *
     * <p>Overridden rather than merely left unset, so a future {@code initCause} call cannot
     * reintroduce the exposure.
     */
    @Override public synchronized Throwable getCause() { return null; }

    @Override public synchronized Throwable initCause(Throwable cause) {
        throw new UnsupportedOperationException("an evidence transport failure never carries a cause");
    }
}
