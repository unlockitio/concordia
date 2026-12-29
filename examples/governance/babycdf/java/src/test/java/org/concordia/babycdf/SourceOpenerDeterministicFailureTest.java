// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A DETERMINISTIC malformed-evidence failure returns the same bytes on every re-read, so retrying
 * it can only consume the tick budget and leave every other row untouched. These tests pin the
 * three distinct outcomes:
 *
 * <ul>
 *   <li>never submitted + deterministic failure: the row is BLOCKED and the siblings still open;
 *   <li>already submitted + deterministic failure: the row STAYS submission_uncertain and is never
 *       resubmitted, because the submission may have landed;
 *   <li>a genuinely transient failure keeps its existing bounded-retry behaviour.
 * </ul>
 */
class SourceOpenerDeterministicFailureTest {
    @TempDir Path root;
    final Instant now = Instant.parse("2026-11-23T00:00:00Z");

    SourceEvidenceCollector.Ready ready(long number) throws Exception {
        String sha = "a".repeat(40), blob = "b".repeat(40);
        var fetch = new SourceEvidenceFetch((u, e) -> {
            String body = u.getPath().endsWith("files")
                    ? "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\"" + blob + "\"}]"
                    : u.getPath().contains("trees")
                    ? "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\"" + blob + "\"}]}"
                    : "{\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + sha + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(), "", "", Map.of());
        }, Clock.fixed(now, ZoneOffset.UTC));
        return new SourceEvidenceCollector(fetch).readyProposal(number, now).orElseThrow();
    }

    SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r) {
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, r.number(), "proposal", "credential", 1,
                "a".repeat(64), SourceObservation.hash(""), r.roundId(), r.eventAt(), r.number(), r.pinJson(), "", "");
    }

    /** Fake ledger whose classify() can fail deterministically, exactly as the live defect did. */
    static class Ledger implements SourceOpenerQueue.Ledger {
        int opens;
        boolean landed = true;
        /** Rounds whose classify() throws a deterministic malformed-evidence failure. */
        final Set<String> malformed = new HashSet<>();
        /** Rounds whose classify() throws a transient failure. */
        final Set<String> unavailable = new HashSet<>();
        /** Rounds whose validate() fails BEFORE any submission. */
        final Set<String> invalid = new HashSet<>();
        boolean loseAck;
        final Map<String, SourceOpenerQueue.Proof> proofs = new HashMap<>();
        final List<String> classifyCalls = new ArrayList<>();

        public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding b, Optional<Instant> deadline) throws IOException {
            classifyCalls.add(b.roundId());
            if (malformed.contains(b.roundId())) throw new MalformedLedgerEvidence("BLOCKED: malformed field previousDigest");
            if (unavailable.contains(b.roundId())) throw new IOException("BLOCKED: ACS failed");
            return SourceOpenerQueue.Ledger.super.classify(b, deadline);
        }
        public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b) {
            var p = proofs.get(b.roundId());
            return p == null ? Optional.empty() : Optional.of(p);
        }
        public boolean anyActiveRound() { return !proofs.isEmpty(); }
        public void validate(SourceOpenerQueue.Binding b) throws IOException {
            if (invalid.contains(b.roundId())) throw new IOException("revision/archive");
        }
        public void openAt(SourceOpenerQueue.Binding b, Instant deadline) throws IOException { open(b, 120); }
        public void open(SourceOpenerQueue.Binding b, int seconds) throws IOException {
            opens++;
            if (landed) proofs.put(b.roundId(), new SourceOpenerQueue.Proof(b.roundId(), SourceOpenerQueue.digest(b), false));
            if (loseAck) throw new IOException("lostack");
        }
    }

    private static SourceOpenerQueue.Row row(SourceOpenerQueue queue, long number) {
        return queue.snapshot().stream().filter(r -> r.binding().number() == number).findFirst().orElseThrow();
    }

    @Test void deterministicFailureOnAQueuedRowBlocksItAndLetsTheOthersOpen() throws Exception {
        var first = ready(1);
        var second = ready(2);
        var ledger = new Ledger();
        var firstBinding = binding(first);
        ledger.malformed.add(firstBinding.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(first, firstBinding);
            queue.enqueue(second, binding(second));
            // The bad row no longer aborts the tick: the same tick opens the healthy row and reports the failure.
            assertEquals("blocked", queue.tick());
            assertEquals(SourceOpenerQueue.State.blocked, row(queue, 1).state());
            assertTrue(row(queue, 1).reason().contains("malformed"), row(queue, 1).reason());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, 2).state());
            // The blocked row is never classified again: no retry loop.
            int before = ledger.classifyCalls.size();
            queue.tick();
            assertEquals(0, ledger.classifyCalls.subList(before, ledger.classifyCalls.size()).stream()
                    .filter(r -> r.equals(firstBinding.roundId())).count());
            // Exactly one submission happened overall: the healthy row's.
            assertEquals(1, ledger.opens);
        }
    }

    @Test void deterministicFailureAfterSubmissionKeepsUncertaintyAndNeverReplays() throws Exception {
        var evidence = ready(1);
        var binding = binding(evidence);
        var ledger = new Ledger();
        ledger.loseAck = true;
        // Nothing observable landed, so absence is NOT proof the submission failed.
        ledger.landed = false;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(evidence, binding);
            // Submitted, then the acknowledgement is lost: genuine uncertainty.
            assertThrows(IOException.class, queue::tick);
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, 1).state());
            assertEquals(1, ledger.opens);
            // Now reconciliation itself fails deterministically. The row MUST stay uncertain:
            // the submission may have landed, so it is never downgraded to blocked and never resent.
            ledger.malformed.add(binding.roundId());
            ledger.loseAck = false;
            for (int i = 0; i < 5; i++) queue.tick();
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, 1).state());
            assertEquals(1, ledger.opens, "no replay for a row that may have been submitted");
        }
    }

    @Test void transientFailureStillPropagatesForBoundedRetry() throws Exception {
        var evidence = ready(1);
        var binding = binding(evidence);
        var ledger = new Ledger();
        ledger.unavailable.add(binding.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(evidence, binding);
            // A transient failure is NOT swallowed: the driver's bounded retry still sees it.
            assertThrows(IOException.class, queue::tick);
            assertEquals(SourceOpenerQueue.State.queued, row(queue, 1).state());
            assertEquals(0, ledger.opens);
        }
    }

    @Test void preSubmitValidationFailureIsBlockedNotUncertain() throws Exception {
        var evidence = ready(1);
        var binding = binding(evidence);
        var ledger = new Ledger();
        ledger.invalid.add(binding.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(evidence, binding);
            assertEquals("blocked", queue.tick());
            // Nothing was submitted, so the row is NOT uncertain.
            assertEquals(SourceOpenerQueue.State.blocked, row(queue, 1).state());
            assertEquals(0, ledger.opens, "validation runs before any submission");
        }
    }

    @Test void freshLedgerVersionOneCredentialsOpenTheirRounds() throws Exception {
        var first = ready(1);
        var second = ready(2);
        // No round is malformed: this is the fixed fresh-ledger path end to end.
        var ledger = new Ledger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(first, binding(first));
            queue.enqueue(second, binding(second));
            assertEquals("opened", queue.tick());
            assertEquals("opened", queue.tick());
            assertEquals(2, ledger.opens);
            assertTrue(queue.snapshot().stream().allMatch(r -> r.state() == SourceOpenerQueue.State.proven_open));
        }
    }
}
