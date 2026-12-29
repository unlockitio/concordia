// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * Informational lineage on the WIRED Intake path: the real {@link SourceOpenerScheduler} and the
 * real {@link SourceOpenerLedger} receipt decode, over the existing harness
 * ({@link AllEligibleSourceRoundsTest}) and its recording fetch, so the cost claims are measured
 * rather than asserted about a fake.
 *
 * <p>Three things are under test and they are separable: that the line appears for a related
 * proposal and not otherwise; that opening and the binding are UNCHANGED by lineage; and that it
 * adds no GitHub request and at most one receipt read per cycle.
 */
class IntakeLineageSchedulerTest extends AllEligibleSourceRoundsTest {

    /** Counts receipt reads, so "one bounded read per cycle" is measured on the real ledger. */
    private static class CountingRpc implements SourceOpenerLedger.Rpc {
        private final List<EventOuterClass.CreatedEvent> credentials;
        private final List<EventOuterClass.CreatedEvent> receipts;
        boolean settleExternal;
        final java.util.Map<String, List<EventOuterClass.CreatedEvent>> published = new java.util.HashMap<>();
        int receiptReads;
        CountingRpc(List<EventOuterClass.CreatedEvent> credentials, List<EventOuterClass.CreatedEvent> receipts) {
            this.credentials = credentials; this.receipts = receipts;
        }
        public Instant now() { return NOW; }
        public List<EventOuterClass.CreatedEvent> active(String module, String entity) throws java.io.IOException {
            if (published.containsKey(entity)) return published.get(entity);
            if (settleExternal && entity.equals("AgendaGovernor")) return AllEligibleSourceRoundsTest.settledGovernors();
            if (settleExternal && entity.equals("RegisteredVotingRight")) return PrimaryRightsFixtures.rights("opener", "test-cdf", HistoricalSelectionIntegrityTest.PRIMARIES, NOW);
            if (entity.equals("SourceObservationCredential")) return credentials;
            if (entity.equals("AgendaRoundReceipt")) { receiptReads++; return receipts(); }
            return List.of();
        }
        /** Overridden to make the receipt read fail. */
        List<EventOuterClass.CreatedEvent> receipts() throws java.io.IOException { return receipts; }
        public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
            if (settleExternal) AllEligibleSourceRoundsTest.publish(published, credentials, request);
        }
    }

    /**
     * An active proposal receipt pinning {@code pinnedPath} for {@code number}.
     *
     * <p>Built in the same shape the harness's proof-backed fixture builds, so the real decode in
     * {@code SourceOpenerLedger.lineageReceipts} runs against a genuine record rather than a stub.
     */
    private static EventOuterClass.CreatedEvent receipt(long number, String round, String pinnedPath,
            boolean proposal) throws Exception {
        var observation = new SourceObservation(number,
                proposal ? SourceObservation.Kind.PROPOSAL : SourceObservation.Kind.MILESTONE,
                "https://github.com/" + SourceEvidenceCollector.REPO + (proposal ? "/pull/" : "/issues/") + number,
                "Subject " + number, SourceObservation.hash("body"), "open", NOW, NOW,
                proposal ? null : 184L, "", false, SourceObservation.hash("body"), false);
        var wire = observation(observation);
        var pin = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor("ProposalPin").setValue(record("headCommit", text(head(number)),
                        "files", ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                                .addElements(record("path", text(pinnedPath), "blob", text(blob(number))))).build()))).build();
        var snapshot = record("sourceCid", cid("credential-" + number), "opener", party(),
                "observation", wire, "fingerprint", text(SourceCatalogueDigest.digest(wire.getRecord())),
                "version", integer(1), "previousDigest", SourceOpenerLedger.none(),
                "evidenceDigest", text(SourceObservation.hash("body")), "pin", pin,
                "roundId", text(round), "originalProposal", integer(number),
                "previousRound", SourceOpenerLedger.none());
        return event("receipt-" + round, record("opener", party(), "proposer", party(),
                "roundId", text(round), "baseVersion", integer(0),
                "agenda", ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                        .setConstructor(proposal ? "Grant" : "Milestone").setValue(record("kind", text(proposal ? "proposal" : "milestone"),
                                "url", text(observation.url()), "contentVersion", text("v")))).build(),
                "actionCid", cid("action-" + round), "sourceSnapshot", some(snapshot)));
    }

    /** A milestone receipt carrying a ProposalPin anyway, to prove the kind filter does the work. */
    private static EventOuterClass.CreatedEvent milestoneReceipt(long number, String round, String pinnedPath)
            throws Exception {
        return receipt(number, round, pinnedPath, false);
    }

    private record Wired(SourceOpenerScheduler scheduler, CountingRpc rpc, SourceOpenerQueue queue,
                         SourceOpenerLedger ledger) { }

    /** The harness wiring, but with a receipt-serving, read-counting RPC. */
    private Wired wired(List<EventOuterClass.CreatedEvent> credentials,
            List<EventOuterClass.CreatedEvent> receipts, Path journal, List<String> logs,
            SourceEvidenceCollector collector) throws Exception {
        var rpc = new CountingRpc(credentials, receipts);
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> { }, (p, m, e) -> rpc.published.getOrDefault(e, List.of()), false);
        var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
        var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21), Clock.fixed(NOW, ZoneOffset.UTC), logs::add);
        var scheduler = new SourceOpenerScheduler(collector, ledger, queue, Clock.fixed(NOW, ZoneOffset.UTC),
                SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);
        return new Wired(scheduler, rpc, queue, ledger);
    }

    /** RELATION lines only. The fail-open "LINEAGE unavailable" notice is deliberately excluded. */
    private static List<String> lineageLines(List<String> logs) {
        return logs.stream().filter(line -> line.startsWith("[Intake] LINEAGE proposal=")).toList();
    }

    // ----- the line appears, and only when it should -----

    /**
     * Proposal 2010's pinned path is the path ANOTHER proposal round (2000) also pinned, so
     * one lineage line names it. The relation is informational: 2010 still opens as an ordinary
     * proposal, which the companion test below asserts on the binding.
     */
    @Test void theLineageLineNamesAnotherProposalSharingAPath() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-one")).toRealPath();
        var logs = new ArrayList<String>();
        var requests = new ArrayList<String>();
        // 2010's own pinned path is path(2010); the receipt for 2000 pins that same path.
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(receipt(2000, "round-2000", path(2010), true)),
                journal, logs, collector(requests::add));
        wired.scheduler().automaticCycle(null);
        var lines = lineageLines(logs);
        assertEquals(1, lines.size(), logs.toString());
        assertEquals("[Intake] LINEAGE proposal=#2010 relates_to=[#2000 round=round-2000] shared_paths=1",
                lines.getFirst());
        // No file path, body, title or digest in the line.
        assertFalse(lines.getFirst().contains(path(2010)), lines.getFirst());
        wired.queue().close();
    }

    @Test void twoOtherProposalsAreBothNamedInOneLine() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-two")).toRealPath();
        var logs = new ArrayList<String>();
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(receipt(2001, "round-2001", path(2010), true),
                        receipt(2000, "round-2000", path(2010), true)),
                journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        var lines = lineageLines(logs);
        assertEquals(1, lines.size(), logs.toString());
        // Ascending number, regardless of the order the ACS returned them.
        assertEquals("[Intake] LINEAGE proposal=#2010"
                + " relates_to=[#2000 round=round-2000, #2001 round=round-2001] shared_paths=2",
                lines.getFirst());
        wired.queue().close();
    }

    @Test void noLineageLineForAnUnrelatedProposal() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-none")).toRealPath();
        var logs = new ArrayList<String>();
        // The other round pinned a DIFFERENT path.
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(receipt(2000, "round-2000", "proposals/something-else.md", true)),
                journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        assertTrue(lineageLines(logs).isEmpty(), logs.toString());
        wired.queue().close();
    }

    @Test void aMilestoneReceiptIsNeverReportedAsLineage() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-milestone")).toRealPath();
        var logs = new ArrayList<String>();
        // A milestone receipt that pins the very same path: excluded by kind, not by luck.
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(milestoneReceipt(7000, "round-7000", path(2010))),
                journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        assertTrue(lineageLines(logs).isEmpty(), logs.toString());
        wired.queue().close();
    }

    @Test void theProposalsOwnOtherRoundIsNeverReportedAsLineage() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-self")).toRealPath();
        var logs = new ArrayList<String>();
        // A receipt for 2010 ITSELF, pinning 2010's own path, as a reopened round would.
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(receipt(2010, "round-2010-other", path(2010), true)),
                journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        assertTrue(lineageLines(logs).isEmpty(), logs.toString());
        wired.queue().close();
    }

    /** A proposal with no receipt is invisible: the ledger is the only authority. */
    @Test void aProposalThatNeverOpenedARoundIsNotReported() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-unopened")).toRealPath();
        var logs = new ArrayList<String>();
        // 2000 is CATALOGUED and shares the path, but has no receipt, so it never opened.
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(), journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        assertTrue(lineageLines(logs).isEmpty(), logs.toString());
        wired.queue().close();
    }

    @Test void theCapIsAppliedOnTheWiredPath() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-cap")).toRealPath();
        var logs = new ArrayList<String>();
        var receipts = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number = 2000; number < 2013; number++)
            receipts.add(receipt(number, "round-" + number, path(2010), true));
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                receipts, journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        var line = lineageLines(logs).getFirst();
        // 2010 is itself excluded, so twelve others overlap: ten named, two counted.
        assertTrue(line.contains("+2 more"), line);
        assertEquals(SourceLineage.MAX_RELATIONS, line.split("round=", -1).length - 1, line);
        wired.queue().close();
    }

    // ----- opening and the binding are unchanged -----

    /**
     * The non-interference claim, stated as a comparison rather than an assertion of intent: the
     * SAME cycle run with and without lineage produces an identical queue row, binding and digest.
     * Only the log differs.
     */
    @Test void openingAndTheBindingAreIdenticalWithAndWithoutLineage() throws Exception {
        var credentials = List.of(credential(2010, true, SourceEvidenceCollector.REPO));
        // With lineage: another round shares the path.
        Path withJournal = Files.createDirectory(root.resolve("lineage-binding-with")).toRealPath();
        var withLogs = new ArrayList<String>();
        var with = wired(credentials, List.of(receipt(2000, "round-2000", path(2010), true)),
                withJournal, withLogs, collector(p -> { }));
        String withTick = with.scheduler().automaticCycle(null);
        var withRows = List.copyOf(with.queue().snapshot());
        with.queue().close();
        // Without lineage: no receipts at all, so no relation exists.
        Path withoutJournal = Files.createDirectory(root.resolve("lineage-binding-without")).toRealPath();
        var withoutLogs = new ArrayList<String>();
        var without = wired(credentials, List.of(), withoutJournal, withoutLogs, collector(p -> { }));
        String withoutTick = without.scheduler().automaticCycle(null);
        var withoutRows = List.copyOf(without.queue().snapshot());
        without.queue().close();
        // The lineage line is the ONLY difference in observable behaviour.
        assertEquals(1, lineageLines(withLogs).size());
        assertTrue(lineageLines(withoutLogs).isEmpty());
        assertEquals(withoutTick, withTick, "lineage must not change the cycle result");
        assertEquals(withoutRows.size(), withRows.size());
        for (int i = 0; i < withRows.size(); i++) {
            var a = withRows.get(i); var b = withoutRows.get(i);
            assertEquals(b.binding(), a.binding(), "lineage must not change the binding");
            assertEquals(SourceOpenerQueue.digest(b.binding()), SourceOpenerQueue.digest(a.binding()),
                    "lineage must not change the binding digest");
            assertEquals(b.state(), a.state(), "lineage must not change the queue state");
            assertEquals(b.reason(), a.reason());
            // Specifically: no amendment lineage was recorded. This is NOT the amendment mechanism.
            assertEquals("", a.binding().amendmentOriginal(),
                    "informational lineage must never set amendmentOriginal");
            assertEquals("", a.binding().previousRound(),
                    "informational lineage must never set previousRound");
        }
        // And the catalogue summary is identical, so no counter moved.
        assertEquals(withoutLogs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).toList(),
                withLogs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).toList());
    }

    // ----- cost -----

    /**
     * Zero extra GitHub requests, measured with the harness's recording fetch: the request set is
     * identical with and without a lineage relation.
     */
    @Test void lineageAddsNoGitHubRequest() throws Exception {
        var credentials = List.of(credential(2010, true, SourceEvidenceCollector.REPO));
        Path withJournal = Files.createDirectory(root.resolve("lineage-cost-with")).toRealPath();
        var withRequests = new ArrayList<String>();
        var with = wired(credentials, List.of(receipt(2000, "round-2000", path(2010), true)),
                withJournal, new ArrayList<>(), collector(withRequests::add));
        with.scheduler().automaticCycle(null);
        with.queue().close();
        Path withoutJournal = Files.createDirectory(root.resolve("lineage-cost-without")).toRealPath();
        var withoutRequests = new ArrayList<String>();
        var without = wired(credentials, List.of(), withoutJournal, new ArrayList<>(),
                collector(withoutRequests::add));
        without.scheduler().automaticCycle(null);
        without.queue().close();
        assertEquals(withoutRequests, withRequests,
                "lineage must add no GitHub request: " + withRequests);
    }

    /**
     * Lineage performs exactly ONE receipt read per cycle, however many proposals the cycle
     * enqueues, and it is LAZY: a cycle that enqueues no proposal performs none at all.
     *
     * <p>Counted on the LINEAGE PATH ONLY, through {@code SourceOpenerLedger.lineageReads()}. A
     * total read count cannot support this claim: the queue's own reconciliation reads the same
     * template once per queued row through {@code classify}, so with six proposals a regression to
     * one lineage read per proposal would be hidden inside a total that moves for unrelated
     * reasons. This counter moves only when {@code lineageReceipts} is called, so "1 for six
     * proposals" is a real assertion and the mutation proof can break it.
     */
    @Test void lineageReadsReceiptsOncePerCycleRegardlessOfProposalCount() throws Exception {
        var credentials = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number = 2010; number < 2016; number++)
            credentials.add(credential(number, true, SourceEvidenceCollector.REPO));
        Path journal = Files.createDirectory(root.resolve("lineage-one-read")).toRealPath();
        var logs = new ArrayList<String>();
        var wired = wired(credentials, List.of(receipt(2000, "round-2000", path(2010), true)),
                journal, logs, collector(p -> { }));
        wired.scheduler().automaticCycle(null);
        // Six proposals enqueued, five of them unrelated: still exactly one lineage read.
        assertEquals(6, wired.queue().snapshot().size(), wired.queue().snapshot().toString());
        assertEquals(1, wired.ledger().lineageReads(),
                "lineage must read receipts ONCE per cycle, not once per proposal");
        assertEquals(1, lineageLines(logs).size(), logs.toString());
        wired.queue().close();

        // A cycle with nothing to enqueue performs NO lineage read at all.
        Path idleJournal = Files.createDirectory(root.resolve("lineage-idle")).toRealPath();
        var idle = wired(List.of(), List.of(receipt(2000, "round-2000", path(2010), true)),
                idleJournal, new ArrayList<>(), collector(p -> { }));
        idle.scheduler().automaticCycle(null);
        assertEquals(0, idle.ledger().lineageReads(), "an idle cycle must perform no lineage read");
        // And nothing else read receipts either, so the lazy claim is not hidden by another caller.
        assertEquals(0, idle.rpc().receiptReads, "an idle cycle must perform no receipt read at all");
        idle.queue().close();
    }

    /**
     * FAIL OPEN. When the receipt read itself throws, the proposal still collects, enqueues and
     * opens, no relation is claimed, and the degradation is stated once per cycle.
     *
     * <p>The "no relation claimed" half matters as much as the "still opens" half: reporting
     * nothing silently would be indistinguishable from genuinely having no relation, so the cycle
     * says plainly that lineage was unavailable.
     */
    @Test void anUnavailableReceiptReadStillOpensAndSaysLineageIsUnavailableOncePerCycle() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-unavailable")).toRealPath();
        var logs = new ArrayList<String>();
        // Six proposals, so a per-proposal message would show up six times.
        var credentials = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number = 2010; number < 2016; number++)
            credentials.add(credential(number, true, SourceEvidenceCollector.REPO));
        // Fail ONLY the lineage read. The lineage read is the first AgendaRoundReceipt read of the
        // cycle: it happens inside the proposal enqueue loop, before the milestone parent gate and
        // before queue.tick(). Failing every receipt read would also break the queue's own
        // reconciliation (SourceOpenerLedger.classify), which legitimately propagates an
        // unavailable ACS and is not what this test is about.
        var rpc = new CountingRpc(credentials, List.of()) {
            List<EventOuterClass.CreatedEvent> receipts() throws java.io.IOException {
                if (receiptReads == 1) throw new java.io.IOException("bounded opener ACS unavailable");
                return List.of();
            }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> { }, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
             var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(collector(p -> { }), ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);
            // The cycle must NOT fail.
            assertDoesNotThrow(() -> scheduler.automaticCycle(null));
            // Every proposal still enqueued: opening is entirely unaffected.
            assertEquals(6, queue.snapshot().size(), queue.snapshot().toString());
            var summary = logs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
            assertTrue(summary.contains("accepted_for_opening=6"), summary);
            // No relation is claimed.
            assertTrue(lineageLines(logs).isEmpty(), "no relation may be reported: " + logs);
            // And the degradation is stated ONCE, not per proposal.
            var unavailable = logs.stream().filter(l -> l.startsWith("[Intake] LINEAGE unavailable")).toList();
            assertEquals(1, unavailable.size(), "stated once per cycle, not per proposal: " + logs);
            // A fixed CATEGORY, never the exception message. See the payload test below.
            assertTrue(unavailable.getFirst().contains("reason=IOException"), unavailable.getFirst());
            assertFalse(unavailable.getFirst().contains("bounded opener ACS unavailable"),
                    "the raw message must not be logged: " + unavailable.getFirst());
            assertTrue(unavailable.getFirst().contains("opening is unaffected"), unavailable.getFirst());
            // Single-line and escaped, carrying no file content.
            assertFalse(unavailable.getFirst().contains("\n"));
            assertEquals(unavailable.getFirst(), SourceOpenerQueue.oneLine(unavailable.getFirst()));
        }
    }

    /**
     * A RuntimeException from the lineage read fails open too.
     *
     * <p>{@code lineageReceipts} decodes protobuf, so a malformed row can raise an unchecked
     * exception from an accessor rather than an IOException. An informational line must not turn
     * that into a failed cycle, so the catch covers both.
     */
    @Test void anUncheckedFailureInTheLineageReadStillOpensAndIsReportedOnce() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-runtime-failure")).toRealPath();
        var logs = new ArrayList<String>();
        var credentials = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number = 2010; number < 2013; number++)
            credentials.add(credential(number, true, SourceEvidenceCollector.REPO));
        var rpc = new CountingRpc(credentials, List.of()) {
            List<EventOuterClass.CreatedEvent> receipts() {
                if (receiptReads == 1) throw new IllegalStateException("synthetic decoder failure");
                return List.of();
            }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> { }, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
             var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(collector(p -> { }), ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);
            assertDoesNotThrow(() -> scheduler.automaticCycle(null));
            assertEquals(3, queue.snapshot().size(), "opening must be unaffected: " + queue.snapshot());
            assertTrue(lineageLines(logs).isEmpty(), "no relation may be reported: " + logs);
            var unavailable = logs.stream().filter(l -> l.startsWith("[Intake] LINEAGE unavailable")).toList();
            assertEquals(1, unavailable.size(), "one notice per cycle: " + logs);
            assertTrue(unavailable.getFirst().contains("reason=IllegalStateException"), unavailable.getFirst());
        }
    }

    /**
     * The notice carries a fixed CATEGORY, never the exception message.
     *
     * <p>This is the payload guard. The IOExceptions on this path carry fixed strings, but an
     * unchecked exception does not: {@code NumberFormatException} echoes its input, and a decoder
     * message can quote a field value, so the message text is partly attacker-influenced source
     * content. Here the exception message contains a URL, a token-shaped string and a newline; none
     * of it may reach the log.
     */
    @Test void theUnavailableNoticeNeverCarriesTheExceptionMessagePayload() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-payload")).toRealPath();
        var logs = new ArrayList<String>();
        String payload = "https://github.com/secret/repo ghp_DEADBEEFTOKEN\nforged log line";
        var rpc = new CountingRpc(List.of(credential(2010, true, SourceEvidenceCollector.REPO)), List.of()) {
            List<EventOuterClass.CreatedEvent> receipts() {
                if (receiptReads == 1) throw new NumberFormatException(payload);
                return List.of();
            }
        };
        var proof = new IntakeLedger("opener", PKG, PKG, "gov", "user", journal, r -> { }, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proof);
             var queue = new SourceOpenerQueue(journal, ledger, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            var scheduler = new SourceOpenerScheduler(collector(p -> { }), ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC),
                    SourceOpenerScheduler.callerScope("--integrated-demo"), logs::add);
            assertDoesNotThrow(() -> scheduler.automaticCycle(null));
            assertEquals(1, queue.snapshot().size(), "opening must be unaffected");
            var notice = logs.stream().filter(l -> l.startsWith("[Intake] LINEAGE unavailable")).toList();
            assertEquals(1, notice.size(), logs.toString());
            // The useful category is present ...
            assertTrue(notice.getFirst().contains("reason=NumberFormatException"), notice.getFirst());
            // ... and none of the payload is.
            assertFalse(notice.getFirst().contains("github.com"), notice.getFirst());
            assertFalse(notice.getFirst().contains("ghp_"), notice.getFirst());
            assertFalse(notice.getFirst().contains("forged log line"), notice.getFirst());
            assertFalse(notice.getFirst().contains("\n"), notice.getFirst());
            assertEquals(notice.getFirst(), SourceOpenerQueue.oneLine(notice.getFirst()));
        }
    }

    /**
     * One malformed ROW costs only itself: the other rounds' relations survive.
     *
     * <p>Every per-row step sits inside the per-row try, including the roundId read, so an
     * unchecked exception from one row's accessors cannot abort the whole read.
     */
    @Test void oneMalformedRowDoesNotCostTheOtherRelations() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-bad-row")).toRealPath();
        var logs = new ArrayList<String>();
        // A row with no fields at all, ahead of a perfectly good receipt.
        var broken = EventOuterClass.CreatedEvent.newBuilder().setContractId("broken").build();
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(broken, receipt(2000, "round-2000", path(2010), true)),
                journal, logs, collector(p -> { }));
        assertDoesNotThrow(() -> wired.scheduler().automaticCycle(null));
        assertEquals(1, wired.queue().snapshot().size());
        // The good relation is still reported, and no unavailable notice was needed.
        assertEquals(1, lineageLines(logs).size(), logs.toString());
        assertTrue(lineageLines(logs).getFirst().contains("#2000"), logs.toString());
        assertTrue(logs.stream().noneMatch(l -> l.startsWith("[Intake] LINEAGE unavailable")), logs.toString());
        wired.queue().close();
    }

    /**
     * A malformed receipt is skipped, not fatal. Lineage is informational, so one unreadable ACS
     * row must never stop a cycle that opens rounds.
     */
    @Test void aMalformedReceiptIsSkippedAndTheCycleStillOpens() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-malformed")).toRealPath();
        var logs = new ArrayList<String>();
        // A receipt with a roundId and nothing else usable.
        var broken = event("receipt-broken", record("roundId", text("round-broken")));
        var wired = wired(List.of(credential(2010, true, SourceEvidenceCollector.REPO)),
                List.of(broken, receipt(2000, "round-2000", path(2010), true)),
                journal, logs, collector(p -> { }));
        assertDoesNotThrow(() -> wired.scheduler().automaticCycle(null));
        assertEquals(1, wired.queue().snapshot().size(), "the cycle must still enqueue the proposal");
        // The good receipt is still reported; the broken one is simply absent.
        assertEquals(1, lineageLines(logs).size(), logs.toString());
        assertFalse(lineageLines(logs).getFirst().contains("round-broken"), logs.toString());
        wired.queue().close();
    }

    /**
     * The line is stated on the cycles that actually COLLECT the proposal, and a watermark-skipped
     * cycle states nothing.
     *
     * <p>This follows from where lineage sits rather than from a separate rule: it compares the
     * READY PIN, and a source whose collection watermark is unchanged is skipped before collection
     * (that is what makes a settled cycle cost zero GitHub requests), so no pin exists to compare.
     * The effect is desirable: the relation is announced when the round is taken on, and a settled
     * demo does not repeat it every ten seconds. The Reviewer narrates the standing relation for
     * an open round, which is the durable statement.
     */
    @Test void theLineIsStatedWhenCollectedAndNotOnAWatermarkSkippedCycle() throws Exception {
        Path journal = Files.createDirectory(root.resolve("lineage-repeat")).toRealPath();
        var logs = new ArrayList<String>();
        var credentials = List.of(credential(2010, true, SourceEvidenceCollector.REPO));
        var receipts = List.of(receipt(2000, "round-2000", path(2010), true));
        var wired = wired(credentials, receipts, journal, logs, collector(p -> { }));
        wired.rpc().settleExternal = true;
        wired.scheduler().automaticCycle(null);
        assertEquals(1, lineageLines(logs).size(), logs.toString());
        // The journal holds a single-writer lock, so the first queue must close before a second
        // process-equivalent opens on the same journal.
        wired.queue().close();
        logs.clear();
        var requests = new ArrayList<String>();
        var settled = wired(credentials, receipts, journal, logs, collector(requests::add));
        settled.scheduler().automaticCycle(null);
        var summary = logs.stream().filter(l -> l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
        assertTrue(summary.contains("unchanged_skipped=1"), summary);
        assertTrue(requests.isEmpty(), "a settled cycle must cost nothing: " + requests);
        assertTrue(lineageLines(logs).isEmpty(),
                "a watermark-skipped proposal has no ready pin, so nothing is restated: " + logs);
        settled.queue().close();
    }
}
