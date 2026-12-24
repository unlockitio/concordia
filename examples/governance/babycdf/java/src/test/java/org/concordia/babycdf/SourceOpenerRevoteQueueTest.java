package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SourceOpenerRevoteQueueTest {
    @TempDir Path root;
    final Instant now = Instant.parse("2026-01-01T00:00:00Z");
    static final String REVOTE = SourceEvidenceCollector.REPO + "/pull/1/vote/7322010821";

    SourceEvidenceCollector.Ready ready() throws Exception {
        String sha = "a".repeat(40), blob = "b".repeat(40);
        var fetch = new SourceEvidenceFetch((u, e) -> {
            String body = u.getPath().endsWith("files") ? "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\"" + blob + "\"}]"
                    : u.getPath().contains("trees") ? "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\"" + blob + "\"}]}"
                    : "{\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + sha + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(), "", "", Map.of());
        }, Clock.fixed(now, ZoneOffset.UTC));
        return new SourceEvidenceCollector(fetch).readyProposal(1, now).orElseThrow();
    }
    SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r) {
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, r.number(), "proposal", "credential", 1, "a".repeat(64),
                SourceObservation.hash(""), r.roundId(), r.eventAt(), r.number(), r.pinJson(), "", "");
    }
    SourceOpenerQueue.Row row(SourceOpenerQueue queue, String round) {
        return queue.snapshot().stream().filter(r -> r.binding().roundId().equals(round)).findFirst().orElseThrow();
    }

    @Test void queuedLegacyRowIsBlockedAsSupersededAndTheRevoteOpensOnce() throws Exception {
        var legacy = ready();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        try (var before = new SourceOpenerQueue(root.toRealPath(), ledger)) { before.enqueue(legacy, binding(legacy)); }
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            var revote = ready().forAttempt(REVOTE, "");
            queue.enqueue(revote, binding(revote));
            assertEquals("opened", queue.tick());
            var old = row(queue, legacy.roundId());
            assertEquals(SourceOpenerQueue.State.blocked, old.state());
            assertTrue(old.reason().startsWith("superseded_round_identity: later round " + REVOTE), old.reason());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, REVOTE).state());
            assertEquals("proven-open", queue.tick());
            assertEquals(1, ledger.opens);
        }
    }

    @Test void provenOpenLegacyRowHoldsTheRevoteWithoutFailing() throws Exception {
        var legacy = ready();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(legacy, binding(legacy));
            assertEquals("opened", queue.tick());
            var revote = ready().forAttempt(REVOTE, "");
            queue.enqueue(revote, binding(revote));
            for (int i = 0; i < 2; i++) assertEquals("proven-open", queue.tick());
            assertEquals(SourceOpenerQueue.State.queued, row(queue, REVOTE).state());
            assertEquals(1, ledger.opens);
        }
    }

    @Test void uncertainLegacyRowIsNeverResentAndTheRevoteIsNeverSubmitted() throws Exception {
        var legacy = ready();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.lose = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(legacy, binding(legacy));
            assertThrows(IOException.class, queue::tick);
            ledger.lose = false;
            var revote = ready().forAttempt(REVOTE, "");
            queue.enqueue(revote, binding(revote));
            assertEquals("proof-pending", queue.tick());
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, legacy.roundId()).state());
            assertEquals(SourceOpenerQueue.State.queued, row(queue, REVOTE).state());
            assertEquals(1, ledger.opens);
        }
    }

    @Test void completedLegacyRowBlocksTheRevoteInsteadOfSubmittingIt() throws Exception {
        var legacy = ready();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        ledger.complete = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(legacy, binding(legacy));
            queue.tick();
            assertEquals(SourceOpenerQueue.State.completed, row(queue, legacy.roundId()).state());
            var revote = ready().forAttempt(REVOTE, "");
            queue.enqueue(revote, binding(revote));
            assertEquals("idle", queue.tick());
            var blocked = row(queue, REVOTE);
            assertEquals(SourceOpenerQueue.State.blocked, blocked.state());
            assertTrue(blocked.reason().startsWith("superseded_round_identity: prior round " + legacy.roundId()), blocked.reason());
            queue.enqueue(revote, binding(revote));
            assertEquals("idle", queue.tick());
            assertEquals(1, ledger.opens);
            assertEquals(2, queue.snapshot().size());
        }
    }
}
