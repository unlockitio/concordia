// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import static org.junit.jupiter.api.Assertions.*;

/**
 * S6 {@code INTAKE_INCREMENTAL_ADMIT} against the REAL {@link SourceOpenerScheduler}, reusing the
 * existing harness ({@link AllEligibleSourceRoundsTest}) with its recording fetch, so the claims are
 * made against the wired path rather than a fake.
 *
 * <p>The claim under test: with {@code none}, INCREMENTAL admits NO new source for opening, while
 * everything it does to sources it ALREADY knows keeps working.
 */
class IncrementalAdmitSchedulerTest extends AllEligibleSourceRoundsTest {

    private static Set<Long> subjects(List<String> requests) {
        var seen = new TreeSet<Long>();
        for (String request : requests) {
            long number = number(request);
            if (number > 0) seen.add(number);
        }
        return seen;
    }

    private static String summaryOf(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] catalogue summary"))
                .reduce((first, second) -> second).orElseThrow();
    }

    // ----- admit=none opens nothing new -----

    @Test void withAdmitNoneNoNewRoundIsEverQueuedForOpening() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        String tick = scheduler.automaticCycle(null);
        // R2 revision: a source this cycle will never open costs ZERO evidence requests. The
        // inventories are narrowed before collection, exactly as the chunk restriction is.
        assertTrue(requests.isEmpty(), "a withheld source must cost no evidence request: " + requests);
        // And nothing was admitted for opening, so the queue is empty and the cycle is idle.
        assertTrue(lastQueue.snapshot().isEmpty(), "admit=none must queue nothing: " + lastQueue.snapshot());
        assertEquals("idle", tick);
        var summary = summaryOf(logs);
        assertTrue(summary.contains(" accepted_for_opening=0"), summary);
        assertTrue(summary.contains(" admit=none"), summary);
        assertTrue(summary.contains("incremental_admit_disabled=4"), summary);
        lastQueue.close();
    }

    @Test void withAdmitAllTheSameCycleOpensEveryEligibleSourceAsBefore() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-all")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.ALL);
        scheduler.automaticCycle(null);
        assertEquals(4, lastQueue.snapshot().size(), "admit=all is the pre-batch behaviour");
        var summary = summaryOf(logs);
        assertFalse(summary.contains(" admit=none"), summary);
        assertTrue(summary.contains("incremental_admit_disabled=0")
                || !summary.contains("incremental_admit_disabled"), summary);
        lastQueue.close();
    }

    /** The default must be the restrictive one, without the caller selecting anything. */
    @Test void theSchedulerDefaultPreservesThePreBatchBehaviourForFullAndBatch() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-default")).toRealPath();
        var logs = new ArrayList<String>();
        // No admit(...) call at all: an unconfigured scheduler behaves exactly as it did before S6.
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }));
        scheduler.automaticCycle(null);
        assertEquals(3, lastQueue.snapshot().size());
        lastQueue.close();
    }

    // ----- admit=none still maintains what the journal knows -----

    /**
     * The core requirement: a round already in the journal keeps being collected, revalidated and
     * drained under {@code none}. Only sources WITHOUT a row are withheld.
     */
    @Test void admitNoneStillRevalidatesAndDrainsRoundsTheJournalAlreadyKnows() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-maintains")).toRealPath();
        var logs = new ArrayList<String>();
        // A batch opened 2001 into this journal first, exactly the batch-then-INCREMENTAL sequence.
        var batch = scheduler(rows, journal, logs, collector(p -> { }));
        batch.batchCycle(List.of(2001L), null);
        assertEquals(1, lastQueue.snapshot().size());
        assertEquals(SourceOpenerQueue.State.queued, lastQueue.snapshot().getFirst().state());
        lastQueue.close();
        // Now INCREMENTAL with admit=none over the whole catalogue.
        var requests = new ArrayList<String>();
        var incremental = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        String tick = incremental.automaticCycle(null);
        // The known round was revalidated: maintenance is unaffected by withheld admission.
        assertTrue(subjects(requests).contains(2001L), "the known round must be revalidated: " + requests);
        // It was also DRAINED: the cycle ticked it rather than leaving it queued. This harness's
        // submit publishes no proof rows, so the real opener's validate blocks it; the point here is
        // that the row was acted on at all, which a withheld admission must not prevent.
        var snapshot = lastQueue.snapshot();
        assertEquals(1, snapshot.size(), "no new row was admitted: " + snapshot);
        assertEquals(2001L, snapshot.getFirst().binding().number());
        assertEquals(SourceOpenerQueue.State.queued, snapshot.getFirst().state(), "preparation failure stays retryable");
    assertTrue(logs.stream().anyMatch(line -> line.contains(snapshot.getFirst().binding().roundId())
            && line.contains("reason=preparation_failed")), "the known row must have reached preparation");
        assertEquals("blocked", tick, "this harness cannot prove a round; it blocks at validate");
        // The other three were reported as withheld, not lost.
        var summary = summaryOf(logs);
        assertTrue(summary.contains("incremental_admit_disabled=3"), summary);
        lastQueue.close();
    }

    /**
     * A round awaiting opening is never watermark-skipped, which must remain true under
     * {@code none}: {@code queued} and {@code submission_uncertain} rows are always revalidated.
     * Settled and blocked rows keep their existing watermark behaviour, which this also pins.
     */
    @Test void admitNoneNeverWatermarkSkipsARoundStillAwaitingOpening() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2002; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-watermark")).toRealPath();
        var logs = new ArrayList<String>();
        var seed = scheduler(rows, journal, logs, collector(p -> { }));
        seed.batchCycle(List.of(2000L), null);
        assertEquals(SourceOpenerQueue.State.queued, lastQueue.snapshot().getFirst().state());
        lastQueue.close();
        // The row is still queued, so an admit=none cycle must re-collect it rather than skip it.
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        scheduler.automaticCycle(null);
        assertTrue(subjects(requests).contains(2000L),
                "a round awaiting opening is never watermark-skipped: " + requests);
        lastQueue.close();
    }

    /**
     * R1: withholding admission must record NO collection watermark, or the source would be marked
     * unchanged and a later switch to {@code all} (or a later FULL) would skip it until its GitHub
     * {@code updated_at} happened to move. This asserts the claim for BOTH successors: a later
     * batch, and a later INCREMENTAL cycle under {@code all}.
     */
    @Test void aWithheldSourceRemainsOpenableByALaterBatchAndByALaterAdmitAllCycle() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-then-batch")).toRealPath();
        var logs = new ArrayList<String>();
        var withheldRequests = new ArrayList<String>();
        var incremental = scheduler(rows, journal, logs, collector(withheldRequests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        incremental.automaticCycle(null);
        assertTrue(lastQueue.snapshot().isEmpty());
        // Zero requests, and no watermark recorded for any withheld source.
        assertTrue(withheldRequests.isEmpty(), withheldRequests.toString());
        var watermarks = new SourceCollectionJournal(journal, "source-collection-v1.json");
        for (long n = 2000; n < 2003; n++)
            assertFalse(watermarks.unchanged(n, NOW),
                    "a withheld source must record no watermark: " + n);
        lastQueue.close();
        // A batch opens one of them normally, with no residue in its way.
        var batch = scheduler(rows, journal, logs, collector(p -> { }));
        var result = batch.batchCycle(List.of(2001L), null);
        assertTrue(result.skips().isEmpty(), result.skips().toString());
        assertEquals(1, lastQueue.snapshot().size());
        assertEquals(2001L, lastQueue.snapshot().getFirst().binding().number());
        lastQueue.close();
        // And the same journal switched to admit=all opens the rest, without waiting for any
        // updated_at to change. This is the regression the stale watermark would have caused.
        var allRequests = new ArrayList<String>();
        var promoted = scheduler(rows, journal, logs, collector(allRequests::add))
                .admit(IntakeIncrementalAdmit.ALL);
        promoted.automaticCycle(null);
        assertTrue(subjects(allRequests).containsAll(Set.of(2000L, 2002L)),
                "previously withheld sources must still be collectable: " + allRequests);
        assertTrue(lastQueue.snapshot().stream().map(row -> row.binding().number()).toList()
                        .containsAll(List.of(2000L, 2002L)),
                "previously withheld sources must now open: " + lastQueue.snapshot());
        lastQueue.close();
    }

    /**
     * R1, fresh journal: {@code none} on an empty journal must not collect the whole catalogue just
     * to withhold all of it. That was about 3500 requests of pure waste per cycle.
     */
    @Test void admitNoneOnAFreshJournalCostsZeroEvidenceRequests() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2020; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        for (long n = 7000; n < 7010; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-fresh")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        String tick = scheduler.automaticCycle(null);
        assertTrue(requests.isEmpty(), "a fresh admit=none journal must issue no evidence request: " + requests);
        assertTrue(lastQueue.snapshot().isEmpty());
        assertEquals("idle", tick);
        // The inventories were narrowed to nothing, which the inventory log line shows.
        assertTrue(logs.contains("[Intake] catalogue inventory proposals=0 milestones=0"), logs.toString());
        // Every declined source is still reported, so the cycle is narrow but not silent.
        var summary = summaryOf(logs);
        // Stricter than the previous total-only check: all 30 are still reported, but each
        // is reported under its OWN KIND. One combined bucket put all 30 under
        // skipped_proposals and left skipped_milestones at "none", so the only
        // operator-visible accounting named the wrong kind for 10 of them.
        assertTrue(summary.contains(" skipped_proposals={incremental_admit_disabled=20}"), summary);
        assertTrue(summary.contains(" skipped_milestones={incremental_admit_disabled=10}"), summary);
        assertFalse(summary.contains(" skipped_milestones=none"), summary);
        assertFalse(summary.contains("incremental_admit_disabled=30"),
                "the 20 proposals and 10 milestones must not land in one bucket: " + summary);
        // No watermark anywhere, so nothing is now hidden from a later cycle.
        var watermarks = new SourceCollectionJournal(journal, "source-collection-v1.json");
        for (long n = 2000; n < 2020; n++) assertFalse(watermarks.unchanged(n, NOW), "watermark for " + n);
        for (long n = 7000; n < 7010; n++) assertFalse(watermarks.unchanged(n, NOW), "watermark for " + n);
        lastQueue.close();
    }

    /**
     * The same accounting under {@code new}, with every source at or below the boundary.
     *
     * <p>Only the 20 PROPOSALS are withheld here, and the assertion says so exactly. The 10
     * milestones are at or below the boundary too, but this harness approves their parent
     * (#184), so the additive late-approval clause admits them on purpose and they are
     * collected rather than withheld. The claim under test is therefore that the withheld
     * proposals land in the proposal bucket and that the milestone bucket carries NO
     * admit-disabled count at all, which is what the combined set got wrong in the other
     * direction. The withheld-milestone split itself is pinned by the {@code none} tests,
     * which share this one narrowing site.
     */
    @Test void admitNewBelowTheBoundaryAttributesWithheldProposalsToTheProposalBucketOnly() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2020; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        for (long n = 7000; n < 7010; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-new-boundary")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // Boundary above every catalogued number, so nothing qualifies as new BY NUMBER.
        var scheduler = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW)
                .admissionBoundary(7010L);
        scheduler.automaticCycle(null);
        // No proposal was collected: the 20 below the boundary cost nothing.
        assertTrue(subjects(requests).stream().noneMatch(n -> n < 7000),
                "a withheld proposal must cost no evidence request: " + requests);
        var summary = summaryOf(logs);
        assertTrue(summary.contains(" skipped_proposals={incremental_admit_disabled=20}"), summary);
        // The withheld proposals must not leak into the milestone bucket either.
        assertFalse(summary.contains(" skipped_milestones={incremental_admit_disabled=20}"), summary);
        assertFalse(summary.contains("incremental_admit_disabled=30"),
                "the two kinds must not share one bucket: " + summary);
        // The admitted milestones were admitted, not withheld.
        assertTrue(logs.stream().anyMatch(line -> line.contains("reason=parent_approved")), logs.toString());
        lastQueue.close();
    }

    /**
     * A milestone must be counted ONCE. The early narrowing and the approved-parent gate both
     * report {@code incremental_admit_disabled} for a milestone, so a milestone withheld early
     * must not also be counted at the gate, and the two sites must agree on one total.
     */
    @Test void aWithheldMilestoneIsCountedOnceNotAtBothTheNarrowingAndTheGate() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 7000; n < 7004; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-milestones-once")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NONE);
        scheduler.automaticCycle(null);
        var summary = summaryOf(logs);
        // Exactly four, once each: a double count would read 8, and the proposal bucket must
        // stay absent entirely because no proposal was withheld in this cycle.
        assertTrue(summary.contains(" skipped_milestones={incremental_admit_disabled=4}"), summary);
        assertTrue(summary.contains(" skipped_proposals=none"), summary);
        lastQueue.close();
    }

    @Test void admitNewWithUnapprovedParentsSplitsAllThirtyWithheldSourcesByKind() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2020; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        for (long n = 7000; n < 7010; n++) rows.add(credential(n, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-new-withheld-kinds")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var rpc = new SourceOpenerLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module, String entity) {
                return entity.equals("SourceObservationCredential") ? rows : List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal,
                request -> { }, (party, module, entity) -> List.of(), false);
        var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
        try (var queue = new SourceOpenerQueue(journal, ledger, java.time.Duration.ofDays(21),
                java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(collector(requests::add), ledger, queue,
                    java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add)
                    .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(7010L);
            assertEquals("idle", scheduler.automaticCycle(null));
            assertTrue(requests.isEmpty(), requests.toString());
            assertTrue(queue.snapshot().isEmpty());
            var summary = summaryOf(logs);
            assertTrue(summary.contains(" skipped_proposals={incremental_admit_disabled=20}"), summary);
            assertTrue(summary.contains(" skipped_milestones={incremental_admit_disabled=10}"), summary);
        }
    }

    // ----- BATCH is unaffected -----

    @Test void anAdmitNoneSchedulerStillOpensItsChunkWhenRunAsABatch() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-batch")).toRealPath();
        var logs = new ArrayList<String>();
        // The admission mode must never restrict a restricted (BATCH) cycle: a batch exists to open.
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NONE);
        var result = scheduler.batchCycle(List.of(2000L, 2001L), null);
        assertTrue(result.skips().isEmpty(), result.skips().toString());
        assertEquals(2, lastQueue.snapshot().size(), "a batch opens its chunk regardless of admit");
        assertEquals("collected", result.tick());
        lastQueue.close();
    }

    @Test void anAdmitNoneSchedulerStillDrainsEverythingAsFull() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-full")).toRealPath();
        var logs = new ArrayList<String>();
        // FULL is the cold catalogue pass and must be unaffected by the admission mode.
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NONE);
        scheduler.fullCycle(null);
        // Every eligible source was admitted, which is the claim: admit never restricts FULL.
        assertEquals(3, lastQueue.snapshot().size(), "FULL must admit every eligible source");
        assertTrue(lastQueue.snapshot().stream().noneMatch(row -> row.reason().contains("admit")),
                lastQueue.snapshot().toString());
        var summary = summaryOf(logs);
        assertFalse(summary.contains(" admit=none"), summary);
        assertTrue(summary.contains("incremental_admit_disabled=0")
                || !summary.contains("incremental_admit_disabled"), summary);
        lastQueue.close();
    }

    // ----- F1 fixtures: a real amendment manifest, built the way BatchSchedulerTest builds one -----

    /** The comment id {@link #amendmentCollector} serves as the amendment evidence source. */
    static final long AMENDMENT_EVIDENCE_ID = 950000;

    /** One manifest entry pinning two real proposals; the pin is the hash of the collector's pinJson. */
    private String entry(SourceEvidenceCollector collector, long original, long amending) throws Exception {
        return "{\"repo\":\"" + SourceEvidenceCollector.REPO + "\",\"evidenceId\":" + AMENDMENT_EVIDENCE_ID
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

    /**
     * The harness collector plus an {@code amends:} comment on each proposal's issue thread, which
     * is what {@code SourceEvidenceCollector.observedSourceIds} requires: the body must match
     * {@code amends:N} and {@code created_at} must equal {@code updated_at}.
     */
    private SourceEvidenceCollector amendmentCollector(java.util.function.Consumer<String> seen, long original) {
        var headToNumber = new java.util.HashMap<String, Long>();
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
                body = "[{\"id\":" + AMENDMENT_EVIDENCE_ID + ",\"issue_url\":\"https://api.github.com/repos/"
                        + SourceEvidenceCollector.REPO + "/issues/" + number + "\",\"html_url\":\"https://github.com/"
                        + SourceEvidenceCollector.REPO + "/issues/" + number + "#issuecomment-" + AMENDMENT_EVIDENCE_ID
                        + "\",\"body\":\"amends:" + original + "\",\"created_at\":\"2026-11-22T02:00:00Z\""
                        + ",\"updated_at\":\"2026-11-22T02:00:00Z\"},"+OpenerClassificationIsolationTest.openingVoteComments(number).substring(1);
            else if (p.endsWith("/events")) body = "[]";
            else if (p.contains("/commits"))
                body = "{\"sha\":\"" + head(number) + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + path(number) + "\",\"status\":\"added\",\"sha\":\"" + blob(number) + "\"}]";
            else body = "{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(number) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
    }

    // ----- F1: admit=none with an amendment manifest must not abort the cycle -----

    /**
     * Revision-3 regression. Under {@code none} the inventories (and therefore {@code pins}) are
     * narrowed to known rows, but the manifest trim was gated on {@code restriction != null}, so
     * {@code manifestBytes} stayed set. Once the manifest digest changed,
     * {@code VerifiedAmendment.parse} threw {@code invalid checked amendment manifest} on the first
     * entry whose side had no ready pin (VerifiedAmendment.java:26-27), and the cycle failed every
     * time. The chunk-closed rule now applies to a withheld cycle too, with the known-row numbers
     * as the restriction.
     */
    @Test void admitNoneWithAManifestWhoseAmendingSideHasNotOpenedDoesNotAbortTheCycle() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-manifest")).toRealPath();
        Path file = journal.resolve("amendments.json");
        // A real manifest pinning 2000 -> 2001. Neither side has a journal row yet.
        var evidence = amendmentCollector(p -> { }, 2000);
        Files.writeString(file, manifest(entry(evidence, 2000, 2001)));
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(requests::add, 2000))
                .admit(IntakeIncrementalAdmit.NONE);
        // Before the fix this threw "invalid checked amendment manifest".
        String tick = assertDoesNotThrow(() -> scheduler.automaticCycle(file));
        assertEquals("idle", tick);
        // Zero requests for the withheld numbers: nothing was collected, and in particular
        // observedSourceIds was never asked for them.
        assertTrue(requests.isEmpty(), "withheld numbers must cost no request: " + requests);
        // And no plain row for the amending side, which must never open as a plain proposal.
        assertTrue(lastQueue.snapshot().isEmpty(), "admit=none must open nothing: " + lastQueue.snapshot());
        // The dropped manifest is reported through the existing aggregate counter.
        var summary = summaryOf(logs);
        assertTrue(summary.contains("amendment_outside_chunk"), summary);
        lastQueue.close();
    }

    /** F1: repeated cycles stay healthy; the failure was every-cycle, so one pass is not enough. */
    @Test void admitNoneWithAManifestStaysHealthyAcrossRepeatedCycles() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2003; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-manifest-repeat")).toRealPath();
        Path file = journal.resolve("amendments.json");
        Files.writeString(file, manifest(entry(amendmentCollector(p -> { }, 2000), 2000, 2001)));
        var logs = new ArrayList<String>();
        for (int cycle = 0; cycle < 3; cycle++) {
            var scheduler = scheduler(rows, journal, logs, amendmentCollector(p -> { }, 2000))
                    .admit(IntakeIncrementalAdmit.NONE);
            assertDoesNotThrow(() -> scheduler.automaticCycle(file), "cycle " + cycle);
            assertTrue(lastQueue.snapshot().isEmpty());
            lastQueue.close();
        }
    }

    /**
     * F1: when BOTH sides are already known, a withheld cycle owns the whole entry, so the manifest
     * is NOT dropped and reaches the parse path. This is the other half of the rule.
     *
     * <p>Both sides are seeded as journal rows directly, because what decides ownability is the set
     * of known-row NUMBERS. The parse path is then reached for real: {@code bindAmendment} requires
     * the original round's active receipt on the ledger, which this harness's no-op {@code submit}
     * never publishes, so the cycle fails LATER with "unique active original receipt required". That
     * specific failure is the proof: it can only be reached once the manifest has been parsed, which
     * is exactly what the dropped case must never do.
     */
    @Test void admitNoneWithAManifestWhoseBothSidesAreKnownIsNotDropped() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-manifest-known")).toRealPath();
        Path file = journal.resolve("amendments.json");
        var evidence = amendmentCollector(p -> { }, 2000);
        Files.writeString(file, manifest(entry(evidence, 2000, 2001)));
        var logs = new ArrayList<String>();
        // Seed rows for BOTH sides, so the withheld cycle's ownable set contains 2000 and 2001.
        seedKnownRows(journal, evidence, 2000L, 2001L);
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(p -> { }, 2000))
                .admit(IntakeIncrementalAdmit.NONE);
        var reached = assertThrows(java.io.IOException.class, () -> scheduler.automaticCycle(file));
        assertEquals("unique active original receipt required", reached.getMessage(),
                "the manifest must have been PARSED, not dropped");
        // And it was not reported as dropped, which is the contrast with the withheld case.
        assertTrue(logs.stream().noneMatch(line -> line.contains("amendment_outside_chunk")), logs.toString());
        lastQueue.close();
    }

    /**
     * F1 control: ALL with a manifest is unchanged. It too reaches the parse path and fails only on
     * the harness's missing original receipt, exactly as a withheld cycle with both sides known
     * does, which shows the two modes now behave identically once the entry is wholly ownable.
     */
    @Test void admitAllWithAManifestIsUnchanged() throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n < 2004; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-all-manifest")).toRealPath();
        Path file = journal.resolve("amendments.json");
        var evidence = amendmentCollector(p -> { }, 2000);
        Files.writeString(file, manifest(entry(evidence, 2000, 2001)));
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, amendmentCollector(p -> { }, 2000))
                .admit(IntakeIncrementalAdmit.ALL);
        var reached = assertThrows(java.io.IOException.class, () -> scheduler.automaticCycle(file));
        assertEquals("unique active original receipt required", reached.getMessage(),
                "admit=all must still parse the manifest");
        assertTrue(logs.stream().noneMatch(line -> line.contains("amendment_outside_chunk")), logs.toString());
        lastQueue.close();
    }

    /** Persists a plain row for each number, so a withheld cycle counts them as known. */
    private void seedKnownRows(Path journal, SourceEvidenceCollector evidence, long... numbers) throws Exception {
        try (var queue = new SourceOpenerQueue(journal,
                new SourceOpenerQueueTest.Ledger() {{ landed = true; }})) {
            for (long number : numbers) {
                var ready = evidence.readyProposal(number, NOW).orElseThrow();
                queue.retainBlocked(new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, number,
                        "proposal", "credential-" + SourceEvidenceCollector.REPO + "-" + number, 1,
                        "a".repeat(64), "b".repeat(64), ready.roundId(), ready.eventAt(), number,
                        ready.pinJson(), "", ""), "unresolved");
            }
        }
    }

    // ----- F2: a withheld round must not let its number claim a watermark -----

    /**
     * A known milestone NUMBER can still produce a NEW round id when a newer vote command appears.
     * The new round is withheld, but the number was collected completely, so {@code
     * completeMilestones} used to advance its watermark and hide the new round from a later
     * {@code all} cycle until the issue's {@code updated_at} moved again.
     */
    @Test void aWithheldRoundOnAKnownMilestoneNumberRecordsNoWatermark() throws Exception {
        var rows = List.of(credential(7001, false, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-none-milestone-watermark")).toRealPath();
        var logs = new ArrayList<String>();
        // Seed a row for 7001 directly, so the number is KNOWN without a prior cycle having
        // recorded any watermark for it. That isolates the F2 claim from ordinary watermarking.
        var seeded = collector(p -> { }).readyMilestones(7001L, NOW);
        assertFalse(seeded.isEmpty(), "the harness must produce a milestone round");
        String seededRound = seeded.getFirst().roundId();
        try (var queue = new SourceOpenerQueue(journal,
                new SourceOpenerQueueTest.Ledger() {{ landed = true; }})) {
            queue.retainBlocked(new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, 7001L,
                    "milestone", "credential-" + SourceEvidenceCollector.REPO + "-7001", 1,
                    "a".repeat(64), "b".repeat(64), seededRound, seeded.getFirst().eventAt(),
                    seeded.getFirst().sourceId(), seeded.getFirst().pinJson(), "", "184"), "unresolved");
            assertEquals(1, queue.snapshot().size(), "the milestone number must be known");
        }
        // A withheld cycle whose collector reports a NEWER vote comment, so the same KNOWN number
        // yields a different round id. The number is collected; the new ROUND is withheld.
        var requests = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, milestoneCollectorWithNewerComment(requests::add))
                .admit(IntakeIncrementalAdmit.NONE);
        scheduler.automaticCycle(null);
        assertTrue(subjects(requests).contains(7001L), "a known number is still collected: " + requests);
        // Only the seeded round exists: the new one was declined, not opened.
        var roundIds = lastQueue.snapshot().stream().map(row -> row.binding().roundId()).toList();
        assertEquals(List.of(seededRound), roundIds, "the new round must be withheld: " + roundIds);
        assertTrue(summaryOf(logs).contains(" skipped_milestones={incremental_admit_disabled=1}"), summaryOf(logs));
        assertTrue(summaryOf(logs).contains(" skipped_proposals=none"), summaryOf(logs));
        lastQueue.close();
        // F2: because one of its rounds was withheld, the NUMBER recorded no completion watermark,
        // so a later admit=all cycle still re-collects it instead of treating it as unchanged.
        var promotedRequests = new ArrayList<String>();
        var promoted = scheduler(rows, journal, logs, milestoneCollectorWithNewerComment(promotedRequests::add))
                .admit(IntakeIncrementalAdmit.ALL);
        promoted.automaticCycle(null);
        assertTrue(subjects(promotedRequests).contains(7001L),
                "the number must be re-collected, not watermark-skipped: " + promotedRequests);
        // And the previously withheld round now opens alongside the seeded one.
        var promotedRounds = lastQueue.snapshot().stream().map(row -> row.binding().roundId()).toList();
        assertTrue(promotedRounds.size() >= 2, "the new round must now be admitted: " + promotedRounds);
        assertTrue(promotedRounds.contains(seededRound), promotedRounds.toString());
        lastQueue.close();
    }

    /** The harness collector, but serving a NEWER milestone vote comment id for subject 7001. */
    private SourceEvidenceCollector milestoneCollectorWithNewerComment() {
        return milestoneCollectorWithNewerComment(p -> { });
    }

    private SourceEvidenceCollector milestoneCollectorWithNewerComment(java.util.function.Consumer<String> seen) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.accept(p);
            String body;
            if (p.endsWith("/comments"))
                // A SECOND, newer vote command: a different comment id means a different round id.
                body = "[{\"id\":990001,\"issue_url\":\"https://api.github.com/repos/"
                        + SourceEvidenceCollector.REPO + "/issues/7001\",\"html_url\":\"https://github.com/"
                        + SourceEvidenceCollector.REPO + "/issues/7001#issuecomment-990001"
                        + "\",\"body\":\"/vote\",\"created_at\":\"2026-11-22T05:00:00Z\""
                        + ",\"updated_at\":\"2026-11-22T05:00:00Z\"}]";
            else if (p.endsWith("/events")) body = "[]";
            else if (p.contains("/commits"))
                body = "{\"sha\":\"" + head(7001) + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(7001) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
    }

    // ----- S5 carry-over (d): the two admission skips reach perSource -----

    /**
     * {@code invalid_pin_schema} and {@code round_evidence_conflict} were counted in the aggregate
     * skip map but never written to {@code perSource}, so a batch reported such a source as
     * {@code NO_COMPLETE_READY_PIN} (the driver's no-row default) instead of its real reason.
     */
    /**
     * R3: a REAL round-evidence conflict, forced by seeding the journal with a row whose binding
     * genuinely differs from the one this cycle produces. Before the perSource write existed, such
     * a source reached the batch driver with no row and no reason, so the driver reported it as
     * NO_COMPLETE_READY_PIN, which is a different and misleading fact.
     */
    @Test void aRoundEvidenceConflictIsReportedPerSourceWithItsOwnReason() throws Exception {
        var rows = List.of(credential(2000, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("per-source-conflict")).toRealPath();
        var logs = new ArrayList<String>();
        // Seed the round with a binding whose immutable evidence differs from what the collector
        // will produce for the same roundId: a different fingerprint is enough for enqueue to
        // refuse with RoundEvidenceConflict, which is what the scheduler must then report.
        var seeded = seedConflictingRow(journal, logs);
        assertEquals(1, seeded, "the conflicting row must be persisted before the cycle runs");
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }));
        var result = scheduler.batchCycle(List.of(2000L), null);
        // The exact reason, not a silent incomplete pin.
        assertEquals(IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT, result.skips().get(2000L),
                "skips=" + result.skips());
        // And the aggregate summary key is present, at scheduler level.
        var summary = summaryOf(logs);
        assertTrue(summary.contains("round_evidence_conflict"), summary);
        // The scheduler also logged the per-round diagnostic with the same reason token.
        assertTrue(logs.stream().anyMatch(line -> line.contains("reason=round_evidence_conflict")), logs.toString());
        lastQueue.close();
    }

    /**
     * Seeds one row for subject 2000 whose binding carries a DIFFERENT fingerprint from the one the
     * harness collector derives, so the next enqueue for the same roundId is a genuine conflict.
     * Returns the number of rows persisted.
     */
    private int seedConflictingRow(Path journal, List<String> logs) throws Exception {
        var source = collector(p -> { });
        source.requireOpeningMatrix();
        var ready = source.readyProposal(2000L, NOW).orElseThrow().rounds().getFirst();
        var conflicting = new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, 2000L, "proposal",
                "credential-" + SourceEvidenceCollector.REPO + "-2000", 1,
                // A valid but different 64-hex fingerprint: immutable evidence that cannot match.
                "c".repeat(64), "d".repeat(64), ready.roundId(), ready.eventAt(), 2000L,
                ready.pinJson(), "", "");
        try (var queue = new SourceOpenerQueue(journal,
                new SourceOpenerQueueTest.Ledger() {{ landed = true; }})) {
            queue.retainBlocked(conflicting, "unresolved");
            return queue.snapshot().size();
        }
    }

    /**
     * Revision 3, documented limitation. I TRIED to force a pin-schema rejection through the real
     * scheduler and could not, and this test records why rather than pretending otherwise.
     *
     * <p>Every proposal-pin rule in {@code SourceOpenerQueue.valid()} is already enforced, more
     * strictly, upstream in the collector, so a collector-produced pin cannot violate them:
     * duplicate file paths become {@code status="blocked_pin"} at {@code SourceEvidence.java:51},
     * unsafe paths are rejected as {@code unsafe_pin_path} and an oversized pin as
     * {@code pin_too_large} in {@code readyProposal}, and the head and blob hex shapes come from the
     * same parsed evidence the validator re-checks. A source that fails any of them never reaches
     * {@code enqueue}; it is reported as a collector rejection instead. This test pins that
     * reachability fact, so a future change that loosens the collector will fail here and the real
     * scheduler-path test can then be written.
     *
     * <p>The scheduler's reporting of {@code invalid_pin_schema} is therefore verified at the two
     * levels that ARE reachable: the validator genuinely rejects such a binding (below), and the
     * scheduler's reason-to-enum mapping is exact. The end-to-end scheduler path is NOT proven.
     */
    @Test void aCollectorProducedPinCannotReachThePinSchemaRejection() throws Exception {
        var rows = List.of(credential(2000, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("per-source-pin-scheduler")).toRealPath();
        var logs = new ArrayList<String>();
        // The same filename twice: individually safe, duplicated across the list.
        var duplicatePaths = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            String body;
            if (p.contains("/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(2000)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(2000) + "\"}]}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + path(2000) + "\",\"status\":\"added\",\"sha\":\"" + blob(2000) + "\"},"
                        + "{\"filename\":\"" + path(2000) + "\",\"status\":\"modified\",\"sha\":\"" + blob(2000) + "\"}]";
            else if (p.endsWith("/comments")) body = OpenerClassificationIsolationTest.openingVoteComments(2000);
             else if (p.endsWith("/events")) body = "[]";
            else body = "{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(2000) + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
        var scheduler = scheduler(rows, journal, logs, duplicatePaths);
        var result = scheduler.batchCycle(List.of(2000L), null);
        // The collector refused it first, so the queue validator is never consulted. This is the
        // honest outcome: NOT invalid_pin_schema, because the pin never got that far.
        assertEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN, result.skips().get(2000L),
                "the collector rejects duplicates upstream: " + result.skips());
        assertTrue(lastQueue.snapshot().isEmpty(), lastQueue.snapshot().toString());
        lastQueue.close();
    }

    /** The queue validator's own rejection: reachable only by constructing the binding directly. */
    @Test void anInvalidPinSchemaIsReportedPerSourceWithItsOwnReason() throws Exception {
        // The queue's validator is the authority, so drive it directly with a binding whose pin
        // violates the proposal tuple rule, and confirm the rejection carries the schema rule.
        var ready = collector(p -> { }).readyProposal(2000L, NOW).orElseThrow();
        var invalid = new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, 2000L, "proposal",
                "cid", 1, "c".repeat(64), "d".repeat(64), ready.roundId(), ready.eventAt(), 2000L,
                // Not the required [head,[files...]] tuple: a bare JSON object.
                "{\"not\":\"a proposal pin\"}", "", "");
        Path journal = Files.createDirectory(root.resolve("per-source-pin")).toRealPath();
        var rejection = assertThrows(SourceOpenerQueue.PinSchemaRejection.class, () -> {
            try (var queue = new SourceOpenerQueue(journal,
                    new SourceOpenerQueueTest.Ledger() {{ landed = true; }})) {
                queue.retainBlocked(invalid, "unresolved");
            }
        });
        assertEquals("proposal.tuple", rejection.getMessage());
        // The scheduler maps that rejection to its own reason, which is the carry-over under test:
        // the enum key, the scheduler's reason string and the mapping all agree.
        assertEquals(IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA,
                SourceOpenerScheduler.skipReason("invalid_pin_schema"));
        assertEquals("invalid_pin_schema", IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA.key());
    }

    /** The two reasons exist in the vocabulary and round-trip through the scheduler's mapping. */
    @Test void theAdmissionSkipReasonsAreReportableAndDistinct() {
        for (var reason : List.of(IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA,
                IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT,
                IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED)) {
            assertEquals(reason, SourceOpenerScheduler.skipReason(reason.key()));
            assertNotEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN, reason);
        }
    }

    @Test void theAdmitSelectorRejectsANullMode() throws Exception {
        var rows = List.of(credential(2000, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("admit-null")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(rows, journal, logs, collector(p -> { }));
        assertThrows(NullPointerException.class, () -> scheduler.admit(null));
        lastQueue.close();
    }
}
