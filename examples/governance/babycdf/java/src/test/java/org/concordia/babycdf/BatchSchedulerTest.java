// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BATCH against the REAL {@link SourceOpenerScheduler}, reusing the existing harness
 * ({@link AllEligibleSourceRoundsTest}) with its recording fetch, so every assertion about chunk
 * scoping and GitHub cost is made against the wired path rather than a driver-level fake.
 */
class BatchSchedulerTest extends AllEligibleSourceRoundsTest {

    /**
     * A manifest entry pinning two real proposals, built the same way
     * {@link RequestBudgetManifestTest} builds one: the pin is the hash of the collector's own
     * {@code pinJson}, and {@code evidenceId} is a comment id the collector actually observed.
     */
    private String entry(SourceEvidenceCollector collector, long original, long amending) throws Exception {
        return "{\"repo\":\"" + SourceEvidenceCollector.REPO + "\",\"evidenceId\":" + AMENDMENT_COMMENT_ID
                + ",\"original\":{\"number\":" + original + ",\"pin\":\"" + pin(collector, original) + "\"}"
                + ",\"amending\":{\"number\":" + amending + ",\"pin\":\"" + pin(collector, amending) + "\"}"
                + ",\"declaration\":\"amends:" + original + "\"}";
    }
    private static String manifest(String... entries) {
        return "{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[" + String.join(",", entries) + "]}";
    }
    private static String pin(SourceEvidenceCollector collector, long number) throws Exception {
        return SourceObservation.hash(collector.readyProposal(number, NOW).orElseThrow().pinJson());
    }
    /** The comment id served by {@link #amendmentCollector}. */
    static final long AMENDMENT_COMMENT_ID = 950000;

    /**
     * The harness collector plus an {@code amends:} comment on each proposal's issue thread, which
     * is what {@code SourceEvidenceCollector.observedSourceIds} requires: the body must match
     * {@code amends:N} and {@code created_at} must equal {@code updated_at}
     * ({@code SourceEvidenceCollector.java:63-65}). The base harness serves {@code /vote} bodies,
     * which qualify for milestone rounds but never as an amendment source id.
     */
    SourceEvidenceCollector amendmentCollector(java.util.function.Consumer<String> seen, long original) {
        var headToNumber = new HashMap<String, Long>();
        for (long n = 2000; n < 2060; n++) headToNumber.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.accept(p);
            long number = number(p);
            String body;
            if (p.contains("/trees/")) {
                String sha = p.substring(p.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = headToNumber.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(owner)
                          + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            }
            else if (p.endsWith("/comments"))
                body = "[{\"id\":" + AMENDMENT_COMMENT_ID + ",\"issue_url\":\"https://api.github.com/repos/"
                        + SourceEvidenceCollector.REPO + "/issues/" + number + "\",\"html_url\":\"https://github.com/"
                        + SourceEvidenceCollector.REPO + "/issues/" + number + "#issuecomment-" + AMENDMENT_COMMENT_ID
                        + "\",\"body\":\"amends:" + original + "\",\"created_at\":\"2026-11-22T02:00:00Z\""
                        + ",\"updated_at\":\"2026-11-22T02:00:00Z\"},"
                         + OpenerClassificationIsolationTest.openingVoteComments(number).substring(1);
            else if (p.endsWith("/events")) body = "[]";
            else if (p.contains("/commits"))
                body = "{\"sha\":\"" + head(number) + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + path(number) + "\",\"status\":\"added\",\"sha\":\"" + blob(number) + "\"}]";
            else body = "{\"number\":"+number+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(number) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
    }

    private static Set<Long> subjects(List<String> requests) {
        var seen = new TreeSet<Long>();
        for (String request : requests) {
            long number = number(request);
            if (number > 0) seen.add(number);
        }
        return seen;
    }

    @Test void onlyChunkProposalsAreRequestedFromGitHub() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2010; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-proposals")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add));
        var result = scheduler.batchCycle(List.of(2003L, 2004L), null);
        // Exactly the chunk was visited: nothing else cost a single GitHub request.
        assertEquals(Set.of(2003L, 2004L), subjects(requests), requests.toString());
        assertTrue(logs.contains("[Intake] catalogue inventory proposals=2 milestones=0"), logs.toString());
        // Collection admitted the chunk's rounds but did NOT drain them.
        assertEquals("collected", result.tick());
        assertEquals(2, lastQueue.snapshot().size());
        assertTrue(lastQueue.snapshot().stream().allMatch(row -> row.state() == SourceOpenerQueue.State.queued));
        lastQueue.close();
    }

    @Test void onlyChunkMilestonesAreRequestedAndTheParentGateStillApplies() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 7000; n < 7006; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-milestones")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // The harness publishes the approval for parent 184, which every milestone credential names.
        var scheduler = scheduler(rows, journal, logs, collector(requests::add));
        scheduler.batchCycleOfKind(List.of(7001L, 7002L), null, true);
        assertEquals(Set.of(7001L, 7002L), subjects(requests), requests.toString());
        assertTrue(logs.contains("[Intake] catalogue inventory proposals=0 milestones=2"), logs.toString());
        assertEquals(2, lastQueue.snapshot().size());
        lastQueue.close();
    }

    @Test void gatedMilestoneInTheChunkCostsNoGitHubRequestAndReportsItsParentState() throws Exception {
        var rows = List.of(credential(7001, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-gated")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // No ApprovedGrantProposal is published here, so parent 184 is ABSENT and the gate holds.
        var rpc = new SourceOpenerLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e) {
                return e.equals("SourceObservationCredential") ? rows : List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) {
                fail("a gated milestone must never be submitted");
            }
        };
        var proofs = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> {}, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proofs);
             var queue = new SourceOpenerQueue(journal, ledger, java.time.Duration.ofDays(21),
                     java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(collector(requests::add), ledger, queue,
                    java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC),
                    SourceOpenerScheduler.Scope.GENERIC, logs::add);
            var result = scheduler.batchCycleOfKind(List.of(7001L), null, true);
            // The gate runs on ledger reads only: zero GitHub requests for a gated milestone.
            assertTrue(requests.isEmpty(), requests.toString());
            // And it reports through perSource, which is what the driver maps to PARENT_ABSENT.
            assertEquals(IntakeBatchOutcome.SkipReason.PARENT_ABSENT, result.skips().get(7001L));
            assertTrue(queue.snapshot().isEmpty(), "a gated milestone creates no queue row");
        }
    }

    @Test void perSourceSkipReasonsComeFromTheRealCollector() throws Exception {
        var rows = List.of(credential(2000, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-skip")).toRealPath();
        var logs = new ArrayList<String>();
        // Mismatched head-tree membership downgrades the pin, exactly as the existing suite asserts.
        var scheduler = scheduler(rows, journal, logs, collector(p -> {}, Set.of(2000L)));
        var result = scheduler.batchCycle(List.of(2000L), null);
        assertEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN, result.skips().get(2000L));
        assertTrue(lastQueue.snapshot().isEmpty());
        lastQueue.close();
    }

    @Test void chunkClosedAmendmentIsProcessed() throws Exception {
        var credentials = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) credentials.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-amend-closed")).toRealPath();
        Path file = journal.resolve("amendments.json");
        var evidence = amendmentCollector(p -> {}, 2000);
        Files.writeString(file, manifest(entry(evidence, 2000, 2001)));
        // bindAmendment requires the ORIGINAL round's active receipt on the ledger, exactly as
        // RequestBudgetManifestTest builds it.
        var originalReady = evidence.readyProposal(2000, NOW).orElseThrow();
        var originalPin = SourceOpenerLedger.pin(new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,
                2000, "proposal", "c", 1, "a".repeat(64), "a".repeat(64), originalReady.roundId(),
                originalReady.eventAt(), 2000, originalReady.pinJson(), "", ""));
        var snapshot = SourceCatalogueCodec.record("observation",
                SourceCatalogueCodec.record("number", SourceCatalogueCodec.integer(2000)), "pin", originalPin);
        var receipt = com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("original-receipt")
                .setCreateArguments(SourceCatalogueCodec.record("sourceSnapshot", some(snapshot),
                        "roundId", SourceCatalogueCodec.text(originalReady.roundId())).getRecord()).build();
        var logs = new ArrayList<String>();
        var rpc = new SourceOpenerLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e) {
                return e.equals("SourceObservationCredential") ? credentials
                        : e.equals("AgendaRoundReceipt") ? List.of(receipt) : List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) {
                fail("collection must not submit");
            }
        };
        var proofs = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> {}, (p, m, e) -> List.of(), false);
        try (var opener = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proofs);
             var queue = new SourceOpenerQueue(journal, new SourceOpenerQueueTest.Ledger() {{ landed = true; }})) {
            var scheduler = new SourceOpenerScheduler(evidence, opener, queue,
                    java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC),
                    SourceOpenerScheduler.Scope.GENERIC, logs::add);
            // Both sides inside the chunk: the amendment is parsed and its round admitted.
            var result = scheduler.batchCycle(List.of(2000L, 2001L), file);
            assertTrue(result.skips().isEmpty(), result.skips().toString());
            var summary = logs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
            assertFalse(summary.contains("amendment_outside_chunk"), summary);
            // The amending round carries the amendment lineage, proving parse succeeded.
            assertTrue(queue.snapshot().stream().anyMatch(row -> "2000".equals(row.binding().amendmentOriginal())),
                    "a chunk-closed amendment admits its amended round: " + queue.snapshot());
        }
    }

    @Test void straddlingAmendmentIsSkippedAndNeverThrows() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-amend-straddle")).toRealPath();
        Path file = journal.resolve("amendments.json");
        // 2001 is in the chunk, 2002 is not: the pair straddles the boundary.
        var requests = new ArrayList<String>();
        Files.writeString(file, manifest(entry(amendmentCollector(p -> {}, 2001), 2001, 2002)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(requests::add, 2001));
        var result = assertDoesNotThrow(() -> scheduler.batchCycle(List.of(2000L, 2001L), file));
        assertEquals("collected", result.tick());
        var summary = logs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
        assertTrue(summary.contains("amendment_outside_chunk=1"), summary);
        // The out-of-chunk side cost nothing.
        assertEquals(Set.of(2000L, 2001L), subjects(requests), requests.toString());
        lastQueue.close();
    }

    @Test void amendmentWhollyOutsideTheChunkIsSkippedAndNeverThrows() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2006; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-amend-outside")).toRealPath();
        Path file = journal.resolve("amendments.json");
        var requests = new ArrayList<String>();
        Files.writeString(file, manifest(entry(amendmentCollector(p -> {}, 2004), 2004, 2005)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(requests::add, 2004));
        var result = assertDoesNotThrow(() -> scheduler.batchCycle(List.of(2000L, 2001L), file));
        assertEquals("collected", result.tick());
        assertTrue(logs.stream().anyMatch(l -> l.contains("amendment_outside_chunk=1")), logs.toString());
        assertEquals(Set.of(2000L, 2001L), subjects(requests), requests.toString());
        lastQueue.close();
    }

    @Test void milestoneBatchWithANonEmptyManifestNeverParsesProposalAmendments() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 7000; n < 7003; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-milestone-manifest")).toRealPath();
        Path file = journal.resolve("amendments.json");
        // A real proposal amendment, while this batch holds only milestones: pins would be empty,
        // so parse() would throw if it were ever reached.
        Files.writeString(file, manifest(entry(amendmentCollector(p -> {}, 2000), 2000, 2001)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(p -> {}));
        var result = assertDoesNotThrow(() -> scheduler.batchCycleOfKind(List.of(7000L, 7001L), file, true));
        assertEquals("collected", result.tick());
        assertTrue(logs.stream().anyMatch(l -> l.contains("amendment_outside_chunk=1")), logs.toString());
        lastQueue.close();
    }

    /**
     * Case A. The AMENDING side is inside the chunk and its original is outside, so the manifest is
     * dropped. The amending proposal must NOT open as a plain proposal: {@code ledger.bind} would
     * give it {@code amendmentOriginal=""} and {@code validate} would accept it, so it would open
     * through {@code ProposeAgenda}; a later FULL binding the same roundId WITH the amendment
     * lineage then collides on {@code RoundEvidenceConflict}, which is only logged, and the
     * amendment round would stay blocked permanently behind a round of the wrong kind.
     */
    @Test void anInChunkAmendingProposalIsSkippedNotOpenedAsAPlainProposal() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("r3-case-a")).toRealPath();
        Path file = journal.resolve("amendments.json");
        // amends: original 2001 (outside the chunk) -> amending 2002 (inside the chunk).
        Files.writeString(file, manifest(entry(amendmentCollector(p -> {}, 2001), 2001, 2002)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(p -> {}, 2001));
        var result = scheduler.batchCycle(List.of(2002L, 2003L), file);
        // 2002 is reserved as an amending side: no queue row at all.
        assertTrue(lastQueue.snapshot().stream().noneMatch(row -> row.binding().number() == 2002L),
                "an amending side must not open as a plain proposal: " + lastQueue.snapshot());
        // And it is reported with the distinct reason, never NO_COMPLETE_READY_PIN.
        assertEquals(IntakeBatchOutcome.SkipReason.AMENDMENT_OUTSIDE_CHUNK, result.skips().get(2002L));
        assertNotEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN, result.skips().get(2002L));
        // The unrelated in-chunk proposal still opens normally.
        assertTrue(lastQueue.snapshot().stream().anyMatch(row -> row.binding().number() == 2003L
                && row.binding().amendmentOriginal().isEmpty()), lastQueue.snapshot().toString());
        var summary = logs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
        assertTrue(summary.contains("amendment_outside_chunk"), summary);
        lastQueue.close();
    }

    /**
     * Case B. One chunk-closed entry plus one entry outside the chunk. Under the conservative
     * choice the whole manifest is dropped, so NEITHER entry's amending side opens, including the
     * chunk-closed pair's: its amendment round is deferred to the batch that owns every entry, or
     * to FULL, which alone can stamp the authentic manifest digest.
     */
    @Test void noAmendingSideOpensWhenAnyManifestEntryIsOutsideTheChunk() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2006; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("r3-case-b")).toRealPath();
        Path file = journal.resolve("amendments.json");
        var evidence = amendmentCollector(p -> {}, 2000);
        // Entry 1 is chunk-closed (2000 -> 2001). Entry 2 lies outside (2004 -> 2005).
        Files.writeString(file, manifest(entry(evidence, 2000, 2001), entry(evidence, 2004, 2005)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, evidence);
        var result = scheduler.batchCycle(List.of(2000L, 2001L), file);
        // Neither amending side opens: not 2001 from the chunk-closed pair, nor 2005.
        for (long amending : List.of(2001L, 2005L))
            assertTrue(lastQueue.snapshot().stream().noneMatch(row -> row.binding().number() == amending),
                    "amending " + amending + " must have no plain row: " + lastQueue.snapshot());
        assertEquals(IntakeBatchOutcome.SkipReason.AMENDMENT_OUTSIDE_CHUNK, result.skips().get(2001L));
        // The chunk-closed pair's ORIGINAL still opens as the plain proposal it is.
        assertTrue(lastQueue.snapshot().stream().anyMatch(row -> row.binding().number() == 2000L
                && row.binding().amendmentOriginal().isEmpty()), lastQueue.snapshot().toString());
        // No row anywhere carries amendment lineage, because no manifest was parsed.
        assertTrue(lastQueue.snapshot().stream().allMatch(row -> row.binding().amendmentOriginal().isEmpty()),
                lastQueue.snapshot().toString());
        lastQueue.close();
    }

    /**
     * Reverse direction. The ORIGINAL is inside the chunk and its amendment lies outside. Opening
     * the original as a plain proposal is CORRECT, because it is the original: FULL binds it the
     * same way, with an empty {@code amendmentOriginal}, so no evidence conflict can arise.
     */
    @Test void anInChunkOriginalStillOpensAsAPlainProposal() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("r3-reverse")).toRealPath();
        Path file = journal.resolve("amendments.json");
        // amends: original 2001 (inside the chunk) -> amending 2002 (outside the chunk).
        Files.writeString(file, manifest(entry(amendmentCollector(p -> {}, 2001), 2001, 2002)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(p -> {}, 2001));
        var result = scheduler.batchCycle(List.of(2000L, 2001L), file);
        // The original opens, as a plain proposal with no amendment lineage.
        var original = lastQueue.snapshot().stream().filter(row -> row.binding().number() == 2001L)
                .findFirst().orElseThrow(() -> new AssertionError("the original must open: " + lastQueue.snapshot()));
        assertEquals("", original.binding().amendmentOriginal(), "an original carries no amendment lineage");
        assertEquals(SourceOpenerQueue.State.queued, original.state());
        // It is not reported as a skip: only amending sides are reserved.
        assertNull(result.skips().get(2001L), result.skips().toString());
        lastQueue.close();
    }

    @Test void aChunkSourceIsNeverWatermarkSkipped() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-rewatermark")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add));
        scheduler.batchCycle(List.of(2000L), null);
        requests.clear();
        // A second batch over the same chunk MUST re-collect, so the row re-enters
        // verifiedThisProcess and the driver's drain can legitimately submit it.
        scheduler.batchCycle(List.of(2000L), null);
        assertEquals(Set.of(2000L), subjects(requests), "a chunk source is always re-collected");
        lastQueue.close();
    }

    @Test void batchNeverAdvancesTheSharedManifestWatermark() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-manifest-watermark")).toRealPath();
        Path file = journal.resolve("amendments.json");
        Files.writeString(file, manifest());
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add));
        // A batch over part of the catalogue must not consume INCREMENTAL's recollect-all signal.
        scheduler.batchCycle(List.of(2000L), file);
        requests.clear();
        // INCREMENTAL still sees the manifest as changed, so it recollects every proposal.
        scheduler.automaticCycle(file);
        assertTrue(subjects(requests).containsAll(Set.of(2000L, 2001L, 2002L)),
                "the batch must not have consumed the manifest-changed signal: " + requests);
        lastQueue.close();
    }

    @Test void batchDoesNotTickSoAnUnrelatedStaleQueuedRowIsNeverTouched() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-stale")).toRealPath();
        var logs = new ArrayList<String>();
        // Seed a queued row for 2002, then restart so it is NOT in verifiedThisProcess. Under the
        // old draining batchCycle this made tick() throw "needs collector revalidation".
        var seed = scheduler(rows, journal, logs, collector(p -> {}));
        seed.batchCycle(List.of(2002L), null);
        assertEquals(1, lastQueue.snapshot().size());
        lastQueue.close();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add));
        // A batch over a DIFFERENT chunk completes normally and leaves the stale row alone.
        var result = assertDoesNotThrow(() -> scheduler.batchCycle(List.of(2000L), null));
        assertEquals("collected", result.tick());
        assertEquals(Set.of(2000L), subjects(requests), requests.toString());
        var stale = lastQueue.snapshot().stream()
                .filter(row -> row.binding().number() == 2002L).findFirst().orElseThrow();
        assertEquals(SourceOpenerQueue.State.queued, stale.state(), "the stale row is untouched");
        lastQueue.close();
    }

    @Test void scopedTickIgnoresOutOfScopeRowsAndTheUnscopedTickNeverSubmitsUnconfirmedVotes() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2002; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("batch-scoped-tick")).toRealPath();
        var logs = new ArrayList<String>();
        var seed = scheduler(rows, journal, logs, collector(p -> {}));
        seed.batchCycle(List.of(2000L, 2001L), null);
        assertEquals(2, lastQueue.snapshot().size());
        lastQueue.close();
        // Fresh process: neither row is in verifiedThisProcess.
        var proofs = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> {}, (p, m, e) -> List.of(), false);
        var rpc = new SourceOpenerLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e) {
                return e.equals("SourceObservationCredential") ? rows : List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) { }
        };
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proofs);
             var queue = new SourceOpenerQueue(journal, ledger, java.time.Duration.ofDays(21),
                     java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC), logs::add)) {
            // An empty scope touches nothing at all, so no revalidation guard can fire.
            assertEquals("idle", queue.tickScoped(Set.of()));
            assertTrue(logs.stream().noneMatch(line -> line.contains("vote_not_confirmed_this_run")), logs.toString());
            // The unrestricted tick reports both unconfirmed votes and submits neither.
            assertEquals("idle", queue.tick());
            assertEquals(2, logs.stream().filter(line -> line.contains("reason=vote_not_confirmed_this_run")).count(), logs.toString());
            assertTrue(queue.snapshot().stream().allMatch(row -> row.state() == SourceOpenerQueue.State.queued));
        }
    }
}
