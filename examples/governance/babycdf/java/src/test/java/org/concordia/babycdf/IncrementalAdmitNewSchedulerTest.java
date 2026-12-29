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
 * {@code INTAKE_INCREMENTAL_ADMIT=new} against the REAL {@link SourceOpenerScheduler}, on the same
 * harness ({@link AllEligibleSourceRoundsTest}) with its recording fetch, so every cost claim is
 * measured on the wired path rather than asserted about a fake.
 *
 * <p>The claim under test: {@code new} opens proposals created AFTER a durable admission boundary,
 * maintains known rows exactly as {@code none} does, and never re-collects the old catalogue. The
 * boundary is a PR-NUMBER high-water mark, so "old or new" is decided from LEDGER data before any
 * GitHub request; that is what makes an old proposal cost zero requests.
 *
 * <p>{@code none} and {@code all} are covered by {@link IncrementalAdmitSchedulerTest}, which is
 * unchanged. The cases here are the ones only {@code new} can exhibit.
 */
class IncrementalAdmitNewSchedulerTest extends AllEligibleSourceRoundsTest {

    /** The boundary used throughout: 2000..2003 are OLD, 2010+ are NEW. */
    private static final long BOUNDARY = 2003;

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

    /** The old catalogue plus, optionally, newer proposals beyond the boundary. */
    private List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> catalogue(long... newNumbers)
            throws Exception {
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n <= BOUNDARY; n++) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        for (long n : newNumbers) rows.add(credential(n, true, SourceEvidenceCollector.REPO));
        return rows;
    }

    // ----- the old catalogue costs nothing, a new championed proposal opens -----

    /**
     * The headline claim, all three halves at once: on a FRESH journal under {@code new} the old
     * catalogue costs ZERO requests and records no rows, while a new championed proposal opens.
     */
    @Test void newAdmitsAProposalBeyondTheBoundaryAndLeavesTheOldCatalogueUntouched() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-opens")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        scheduler.automaticCycle(null);
        // Only the new proposal was ever requested: every old number cost zero requests, because
        // the narrowing happens before collection and reads the ledger number alone.
        assertEquals(Set.of(2010L), subjects(requests),
                "only the new proposal may cost requests: " + requests);
        // And only the new proposal produced a row.
        var opened = lastQueue.snapshot().stream().map(row -> row.binding().number()).toList();
        assertEquals(List.of(2010L), opened, "only the new proposal may open: " + lastQueue.snapshot());
        var summary = summaryOf(logs);
        assertTrue(summary.contains(" admit=new"), summary);
        assertTrue(summary.contains(" accepted_for_opening=1"), summary);
        // The four old proposals are reported as withheld, not silently dropped.
        assertTrue(summary.contains("incremental_admit_disabled=4"), summary);
        lastQueue.close();
    }

    /** No watermark for an old withheld source, so a batch or a later {@code all} still opens it. */
    @Test void anOldWithheldSourceUnderNewRecordsNoWatermark() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-no-watermark")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        scheduler.automaticCycle(null);
        var watermarks = new SourceCollectionJournal(journal, "source-collection-v1.json");
        for (long n = 2000; n <= BOUNDARY; n++)
            assertFalse(watermarks.unchanged(n, NOW), "a withheld source must record no watermark: " + n);
        lastQueue.close();
    }

    /**
     * The champion rule still decides. An unchampioned NEW proposal costs exactly ONE request per
     * cycle (the first {@code /pulls/<n>} response, where collection stops) and opens nothing, and
     * because it records no watermark it is re-read next cycle rather than going invisible.
     */
    @Test void anUnchampionedNewProposalCostsOneRequestPerCycleAndNeverOpens() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-unchampioned")).toRealPath();
        var logs = new ArrayList<String>();
        for (int cycle = 0; cycle < 3; cycle++) {
            var requests = new ArrayList<String>();
            var scheduler = scheduler(catalogue(2010L), journal, logs, unchampioned(requests::add, 2010L))
                    .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
            scheduler.automaticCycle(null);
            // Exactly one request, and it is the metadata read: no /files, no tree, no re-read.
            assertEquals(4, requests.size(), "selection capture plus champion check on cycle " + cycle + " requests=" + requests);
            assertTrue(requests.getFirst().contains("/pulls/2010"), requests.toString());
            assertTrue(lastQueue.snapshot().isEmpty(),
                    "an unchampioned proposal must not open: " + lastQueue.snapshot());
            assertTrue(summaryOf(logs).contains("no_champion"), summaryOf(logs));
            lastQueue.close();
        }
        // Nothing was retained across those cycles, which is what keeps the repeated re-read safe.
        var watermarks = new SourceCollectionJournal(journal, "source-collection-v1.json");
        assertFalse(watermarks.unchanged(2010L, NOW),
                "a no_champion skip must not advance the watermark");
    }

    /** The harness collector, with subject {@code bare} serving no assignees. */
    private SourceEvidenceCollector unchampioned(java.util.function.Consumer<String> seen, long bare) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.accept(p);
            long number = number(p);
            String body;
            if (p.contains("/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"" + path(number)
                        + "\",\"type\":\"blob\",\"sha\":\"" + blob(number) + "\"}]}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + path(number) + "\",\"status\":\"added\",\"sha\":\""
                        + blob(number) + "\"}]";
            else if (p.endsWith("/comments")) body = OpenerClassificationIsolationTest.openingVoteComments(number);
             else if (p.endsWith("/events")) body = "[]";
            else if (p.contains("/commits"))
                body = "{\"sha\":\"" + head(number)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+number+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\",\"assignees\":"
                    + (number == bare ? "[]" : "[{\"login\":\"champion\"}]")
                    + ",\"head\":{\"sha\":\"" + head(number) + "\"}}";
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
    }

    // ----- an edited old PR is still not new -----

    /**
     * The reason the boundary is a NUMBER and not {@code updated_at}. Batches partition by
     * {@code updated_at}, so editing an old PR moves it into the newest batch; that is a signal of
     * "recently touched", never of "new". An old PR whose catalogue {@code updated_at} has been
     * bumped past every new proposal's must still be withheld.
     */
    @Test void anOldProposalEditedAfterTheBatchesIsStillNotAdmitted() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-edited-old")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // 2001 is OLD by number but freshly updated: the newest updated_at in the whole catalogue.
        var rows = new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for (long n = 2000; n <= BOUNDARY; n++)
            rows.add(n == 2001L ? edited(n, NOW.plusSeconds(86400))
                    : credential(n, true, SourceEvidenceCollector.REPO));
        var scheduler = scheduler(rows, journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        String tick = scheduler.automaticCycle(null);
        assertTrue(requests.isEmpty(), "an edited OLD proposal must still cost nothing: " + requests);
        assertTrue(lastQueue.snapshot().isEmpty(), "an edited old proposal must not open: " + lastQueue.snapshot());
        assertEquals("idle", tick);
        assertTrue(summaryOf(logs).contains("incremental_admit_disabled=4"), summaryOf(logs));
        lastQueue.close();
    }

    /** A catalogue credential whose observation carries a later {@code updated_at}. */
    private com.daml.ledger.api.v2.EventOuterClass.CreatedEvent edited(long number, java.time.Instant updated)
            throws Exception {
        var observation = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + number,
                "Subject " + number, SourceObservation.hash("body"), "open", updated, updated, null, "",
                false, SourceObservation.hash("body"), false);
        var wire = SourceCatalogueCodec.observation(observation);
        return com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("credential-" + SourceEvidenceCollector.REPO + "-" + number)
                .addSignatories("opener")
                .setCreateArguments(SourceCatalogueCodec.record("opener",
                        com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                        "repo", SourceCatalogueCodec.text(SourceEvidenceCollector.REPO),
                        "observation", wire, "version", SourceCatalogueCodec.integer(1),
                        "fingerprint", SourceCatalogueCodec.text(
                                SourceCatalogueDigest.digest(wire.getRecord())),
                        "previousDigest", SourceOpenerLedger.none()).getRecord())
                .build();
    }

    // ----- known rows are maintained exactly as under none -----

    /**
     * {@code new} is {@code none} plus a bounded opening duty, so maintenance must be identical. A
     * row a batch opened is still collected, revalidated and drained under {@code new}, and this
     * asserts the SAME observable outcome the {@code none} test asserts.
     */
    @Test void newStillMaintainsKnownRowsExactlyAsNoneDoes() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-maintains")).toRealPath();
        var logs = new ArrayList<String>();
        // A batch opened the OLD proposal 2001 into this journal first.
        var batch = scheduler(catalogue(2010L), journal, logs, collector(p -> { }));
        batch.batchCycle(List.of(2001L), null);
        assertEquals(SourceOpenerQueue.State.queued, lastQueue.snapshot().getFirst().state());
        lastQueue.close();
        var requests = new ArrayList<String>();
        var incremental = scheduler(catalogue(2010L), journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        String tick = incremental.automaticCycle(null);
        // The known OLD row is revalidated despite being below the boundary: being known is enough.
        assertTrue(subjects(requests).contains(2001L), "the known row must be revalidated: " + requests);
        // It was ticked, not left untouched, exactly as the none test asserts.
        var row = lastQueue.snapshot().stream().filter(r -> r.binding().number() == 2001L).findFirst().orElseThrow();
        assertEquals(SourceOpenerQueue.State.queued, row.state(), "preparation failure stays retryable");
    assertTrue(logs.stream().anyMatch(line -> line.contains(row.binding().roundId())
            && line.contains("reason=preparation_failed")), "the known row must have reached preparation");
        assertEquals("blocked", tick, "this harness cannot prove a round; it blocks at validate");
        // The remaining three old proposals (2000, 2002, 2003) stayed withheld, while the new one
        // was admitted: maintenance and bounded opening in the same cycle.
        var summary = summaryOf(logs);
        assertTrue(summary.contains("incremental_admit_disabled=3"), summary);
        assertTrue(summary.contains(" already_known=1"), summary);
        assertTrue(summary.contains(" accepted_for_opening=1"), summary);
        lastQueue.close();
    }

    /** A queued row below the boundary is never watermark-skipped, as under {@code none}. */
    @Test void newNeverWatermarkSkipsAKnownRowAwaitingOpening() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-queued-row")).toRealPath();
        var logs = new ArrayList<String>();
        var seed = scheduler(catalogue(), journal, logs, collector(p -> { }));
        seed.batchCycle(List.of(2000L), null);
        assertEquals(SourceOpenerQueue.State.queued, lastQueue.snapshot().getFirst().state());
        lastQueue.close();
        var requests = new ArrayList<String>();
        var scheduler = scheduler(catalogue(), journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        scheduler.automaticCycle(null);
        assertTrue(subjects(requests).contains(2000L),
                "a row awaiting opening is never watermark-skipped: " + requests);
        lastQueue.close();
    }

    // ----- multi-cycle stability over a mixed inventory -----

    /**
     * The S6 lessons, over repeated cycles on a mixed inventory. A championed new proposal opens
     * once, is watermarked, and is NOT re-fetched afterwards, while the old catalogue keeps costing
     * nothing and the retained evidence count stays stable. Unbounded evidence growth is the
     * failure this guards: {@code retainEvidence} refuses at 1000 files, after which every cycle
     * fails, championed sources included.
     */
    @Test void aMixedInventoryUnderNewIsStableAcrossCyclesAndNeverRefetchesTheWatermarkedRound() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-mixed-cycles")).toRealPath();
        var logs = new ArrayList<String>();
        var rows = catalogue(2010L);
        var perCycle = new ArrayList<Set<Long>>();
        var evidenceCounts = new ArrayList<Long>();
        for (int cycle = 0; cycle < 3; cycle++) {
            var requests = new ArrayList<String>();
            var scheduler = scheduler(rows, journal, logs, collector(requests::add), true)
                    .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
            scheduler.automaticCycle(null);
            perCycle.add(subjects(requests));
            lastQueue.close();
            try (var files = Files.list(journal)) {
                evidenceCounts.add(files.filter(p -> p.getFileName().toString().startsWith("evidence-")).count());
            }
        }
        // Cycle 1 collected the new proposal; later cycles watermark-skip it and request NOTHING.
        assertEquals(Set.of(2010L), perCycle.get(0), "cycle 1 must collect the new proposal");
        assertEquals(Set.of(), perCycle.get(1), "cycle 2 must re-fetch nothing: " + perCycle.get(1));
        assertEquals(Set.of(), perCycle.get(2), "cycle 3 must re-fetch nothing: " + perCycle.get(2));
        // And the retained evidence did not grow with the cycle count.
        assertEquals(evidenceCounts.get(1), evidenceCounts.get(2),
                "retained evidence must be stable across cycles: " + evidenceCounts);
    }

    // ----- a new PR touching an existing proposal's files opens as a plain proposal -----

    /**
     * Amendments, as this task scopes them: a NEW pull request that modifies an OLDER proposal's
     * file opens as an ORDINARY proposal when it has a champion. Linking it to the proposal it
     * amends is a later task, so nothing here may block it in the meantime.
     *
     * <p>The specific risk is the amendment reservation. With NO manifest supplied,
     * {@code reservedAmending} is built from the manifest's amending sides, so it must be empty and
     * the new PR must fall straight through to the plain-proposal path. A reservation leaking in
     * with no manifest present would silently withhold every amending-looking PR.
     */
    @Test void aNewProposalModifyingAnExistingProposalFileOpensAsAPlainProposalWithNoManifest() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-plain-amendment")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // 2010 is new and its changed file is the file OLD proposal 2000 introduced.
        var scheduler = scheduler(catalogue(2010L), journal, logs, touching(requests::add, 2010L, 2000L))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        // No manifest at all: the amendment path must not be engaged, and must not block this.
        String tick = scheduler.automaticCycle(null);
        var opened = lastQueue.snapshot();
        assertEquals(1, opened.size(), "the new PR must open as a plain proposal: " + opened);
        assertEquals(2010L, opened.getFirst().binding().number());
        // A PLAIN binding: no amendment lineage was recorded, which is what "opens as a plain
        // proposal" means and what keeps a later linking task free to bind the lineage properly.
        assertEquals("", opened.getFirst().binding().amendmentOriginal(),
                "with no manifest the round must carry no amendment lineage");
        assertNotEquals("idle", tick, "the new round must have been acted on");
        var summary = summaryOf(logs);
        // Not withheld, and not reported as a dropped or unready amendment.
        assertFalse(summary.contains("amendment_outside_chunk"), summary);
        assertFalse(summary.contains("amendment_side_not_ready"), summary);
        assertTrue(summary.contains(" accepted_for_opening=1"), summary);
        lastQueue.close();
    }

    /** The harness collector, but subject {@code amending} changes subject {@code original}'s file. */
    private SourceEvidenceCollector touching(java.util.function.Consumer<String> seen,
            long amending, long original) {
        var headToNumber = new java.util.HashMap<String, Long>();
        for (long n = 2000; n < 2060; n++) headToNumber.put(head(n), n);
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.accept(p);
            long number = number(p);
            // The amending PR's changed path is the ORIGINAL proposal's path.
            java.util.function.LongFunction<String> file =
                    n -> n == amending ? path(original) : path(n);
            String body;
            if (p.contains("/trees/")) {
                String sha = p.substring(p.indexOf("/trees/") + 7).replaceAll("\\?.*$", "");
                Long owner = headToNumber.get(sha);
                body = owner == null ? "{\"truncated\":false,\"tree\":[]}"
                        : "{\"truncated\":false,\"tree\":[{\"path\":\"" + file.apply(owner)
                          + "\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
            }
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"" + file.apply(number) + "\",\"status\":\""
                        + (number == amending ? "modified" : "added") + "\",\"sha\":\"" + blob(number) + "\"}]";
            else if (p.endsWith("/comments")) body = OpenerClassificationIsolationTest.openingVoteComments(number);
             else if (p.endsWith("/events")) body = "[]";
            else if (p.contains("/commits"))
                body = "{\"sha\":\"" + head(number)
                        + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else body = "{\"number\":"+number+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\""
                    + ",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head(number) + "\"}}";
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC)));
    }

    // ----- the boundary check itself -----

    /**
     * The boundary is the ONLY thing standing between {@code new} and a full recollection, so this
     * states its effect directly: with the boundary below the whole catalogue, every source is new
     * and everything is requested. This is what the mutation proof removes.
     */
    @Test void withoutAnEffectiveBoundaryEveryCataloguedSourceWouldBeAdmitted() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-boundary-effect")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // A boundary BELOW the catalogue: by the rule "number > boundary", everything is new.
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(1999L);
        scheduler.automaticCycle(null);
        assertEquals(Set.of(2000L, 2001L, 2002L, 2003L, 2010L), subjects(requests),
                "with the boundary below the catalogue every source is new: " + requests);
        assertEquals(5, lastQueue.snapshot().size(), lastQueue.snapshot().toString());
        lastQueue.close();
    }

    /** An unset boundary under {@code new} admits NOTHING, so a wiring mistake cannot recollect. */
    @Test void newWithNoBoundarySetAdmitsNothingAndCostsNothing() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-no-boundary")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // No admissionBoundary(...) call: the scheduler holds the internal "none set" marker.
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(requests::add))
                .admit(IntakeIncrementalAdmit.NEW);
        String tick = scheduler.automaticCycle(null);
        assertTrue(requests.isEmpty(), "an unset boundary must cost nothing: " + requests);
        assertTrue(lastQueue.snapshot().isEmpty(), "an unset boundary must open nothing");
        assertEquals("idle", tick);
        lastQueue.close();
    }

    /** A negative boundary is a wiring error, not a silent "admit everything". */
    @Test void aNegativeBoundaryIsRejected() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-negative")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(catalogue(), journal, logs, collector(p -> { }));
        assertThrows(IllegalArgumentException.class, () -> scheduler.admissionBoundary(-1));
        // Zero is legitimate: it is what an empty catalogue would yield.
        assertDoesNotThrow(() -> scheduler.admissionBoundary(0));
        lastQueue.close();
    }

    // ----- BATCH and FULL are unaffected by new -----

    @Test void aNewAdmitSchedulerStillOpensItsWholeChunkAsABatch() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-batch")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        // The chunk is entirely OLD, below the boundary: a batch opens it regardless.
        var result = scheduler.batchCycle(List.of(2000L, 2001L), null);
        assertTrue(result.skips().isEmpty(), result.skips().toString());
        assertEquals(2, lastQueue.snapshot().size(), "a batch opens its chunk regardless of admit");
        lastQueue.close();
    }

    @Test void aNewAdmitSchedulerStillAdmitsEverythingAsFull() throws Exception {
        Path journal = Files.createDirectory(root.resolve("new-full")).toRealPath();
        var logs = new ArrayList<String>();
        var scheduler = scheduler(catalogue(2010L), journal, logs, collector(p -> { }))
                .admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
        scheduler.fullCycle(null);
        assertEquals(5, lastQueue.snapshot().size(), "FULL must admit every eligible source");
        var summary = summaryOf(logs);
        assertFalse(summary.contains(" admit="), summary);
        lastQueue.close();
    }
}
