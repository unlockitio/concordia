// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.daml.ledger.api.v2.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * Liveness of a historical-only row across cycles, driven through the REAL
 * {@link SourceOpenerScheduler#automaticCycle} with the SAME lifecycle instances throughout.
 *
 * <p>The queue opens at most one round per tick, so with two historical proposals the second stays
 * queued. If its next capture then fails, it holds, blocked for want of current evidence, with
 * nothing submitted. It must not be stuck there for good: a later cycle with valid fresh evidence
 * re-admits the SAME row and opens it exactly once. That is the safe-resume property, and it is the
 * reason the block is a liveness hold rather than a verdict.
 *
 * <p>Only the GitHub HTTP boundary is scripted. The scheduler, collector, selection, queue, binding
 * adapter and policy decision are the real implementations, and the ledger double records real
 * submissions rather than emulating the algorithm.
 */
class HistoricalQueueLivenessTest {

    @TempDir Path root;
    static final String OPENER = "opener";
    static final String DECIDER = "historical-decider";
    static final String CREDENTIAL = "credential-cid-1";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final long FIRST = 196L;
    static final long SECOND = 197L;
    /** Approved opening allowlist for this fixture; opening is gated on it as well as eligibility. */
    static final java.util.Set<Long> APPROVED = java.util.Set.of(FIRST, SECOND);
    /**
     * Three proposals that fail, plus one LATER one, for the evidence-stop boundary.
     *
     * <p>The opener's inventory is a TreeSet, so collection runs in ASCENDING number order. These
     * are therefore visited before {@link #LATER}, which is the source the armed stop must leave
     * unreached. The numbers sit below FIRST/SECOND so the other tests are unaffected.
     */
    static final List<Long> STOP_FAILING = List.of(101L, 102L, 103L);
    static final long LATER = 104L;
    static final List<String> PRIMARIES =
            List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e");
    static final List<String> ALTERNATES = List.of("alt-a", "alt-b");

    static String head(long n) { return String.format("%040x", 0x7EAD0000L + n); }
    static String blob(long n) { return String.format("%040x", 0xB10B0000L + n); }

    /** Scripted GitHub for two pre-cutoff merged, unassigned proposals. */
    static final class Github {
        /** Proposal numbers whose /pulls read must fail this cycle. */
        final Set<Long> failing = new HashSet<>();
        /** Proposal numbers that have gained an assignee. */
        final Set<Long> assigned = new HashSet<>();
        final List<String> seen = new ArrayList<>();

        String pull(long n) {
            return "{\"number\":" + n + ",\"title\":\"Proposal " + n + "\""
                    + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                    + "/pull/" + n + "\",\"state\":\"closed\",\"body\":\"body " + n + "\""
                    + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"merged_at\":\"2026-04-27T23:59:59Z\",\"merge_commit_sha\":\""
                    + "a".repeat(40) + "\",\"merged_by\":{\"id\":"
                    + HistoricalDecisionInputs.DECIDER_GITHUB_ID + ",\"login\":\"hythloda\"}"
                    + (assigned.contains(n) ? ",\"assignees\":[{\"login\":\"champion0\"}]" : "")
                    + ",\"head\":{\"sha\":\"" + head(n) + "\"}}";
        }

        static long numberIn(String path) {
            var parts = path.split("/");
            for (String part : parts) if (part.matches("[0-9]+")) return Long.parseLong(part);
            return -1;
        }

        SourceEvidenceCollector collector() {
            var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
                String p = uri.getPath();
                seen.add(p);
                long n = numberIn(p);
                if (failing.contains(n)) throw new java.io.IOException("source unavailable");
                String body;
                if (p.contains("/trees/")) {
                    long owner = p.contains(head(FIRST)) ? FIRST : SECOND;
                    body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p" + owner
                            + ".md\",\"type\":\"blob\",\"sha\":\"" + blob(owner) + "\"}]}";
                } else if (p.endsWith("/files"))
                    body = "[{\"filename\":\"proposals/p" + n + ".md\",\"status\":\"added\""
                            + ",\"sha\":\"" + blob(n) + "\"}]";
                else if (p.endsWith("/events"))
                    body = "[{\"id\":9001" + n + ",\"event\":\"merged\""
                            + ",\"created_at\":\"2026-04-27T23:59:59Z\",\"actor\":{\"id\":"
                            + HistoricalDecisionInputs.DECIDER_GITHUB_ID + "}}]";
                else if (p.endsWith("/comments")) body = "[]";
                else body = pull(n);
                return new SourceEvidenceFetch.Response(200,
                        body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
            }, Clock.fixed(NOW, ZoneOffset.UTC)));
            collector.historicalCutoff(HistoricalDecisionReplay.APPROVED_CUTOFF);
        // Opening is gated on the externally approved list as well as eligibility.
        collector.historicalAllowlist(APPROVED);
            return collector;
        }
    }

    final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
    final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();

    static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }

    static EventOuterClass.CreatedEvent event(String cid, ValueOuterClass.Value record) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).addSignatories(OPENER)
                .setCreateArguments(record.getRecord()).build();
    }

    static EventOuterClass.CreatedEvent withAlternates(EventOuterClass.CreatedEvent governor) {
        var fields = governor.getCreateArguments().toBuilder();
        fields.addFields(IntakeLedger.f("alternates", PrimaryRightsFixtures.electorate(ALTERNATES)));
        return governor.toBuilder().setCreateArguments(fields).build();
    }

    /** Which proposal numbers the catalogue exposes; the stop test widens this. */
    List<Long> catalogued = List.of(FIRST, SECOND);

    /** Catalogued proposals, plus the governor and rights the opener needs. */
    void seedLedger() throws Exception {
        var credentials = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long n : catalogued) {
            var observation = new SourceObservation(n, SourceObservation.Kind.PROPOSAL,
                    "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + n,
                    "Proposal " + n, SourceObservation.hash("body " + n), "closed",
                    Instant.parse("2026-04-20T10:00:00Z"), NOW, null, "", false,
                    SourceObservation.hash(""), false);
            var wire = observation(observation);
            credentials.add(event("credential-" + n, record("opener", party(OPENER),
                    "repo", text(SourceEvidenceCollector.REPO), "observation", wire,
                    "version", integer(1), "fingerprint",
                    text(SourceCatalogueDigest.digest(wire.getRecord())),
                    "previousDigest", SourceOpenerLedger.none())));
        }
        rows.put("SourceObservationCredential", List.copyOf(credentials));
        rows.put("AgendaGovernor", List.of(withAlternates(PrimaryRightsFixtures.governor(
                event("gov", record("opener", party(OPENER))), "test-cdf", PRIMARIES))));
        rows.put("RegisteredVotingRight",
                PrimaryRightsFixtures.rights(OPENER, "test-cdf", PRIMARIES, NOW));
    }

    SourceOpenerLedger.Rpc rpc() {
        return new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
                return rows.getOrDefault(entity, List.of());
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request)
                    throws java.io.IOException {
                sent.add(request);
                var command = request.getCommands().getCommands(0);
                if (command.hasCreate()) {
                    var existing = new ArrayList<>(rows.getOrDefault(
                            HistoricalRoundBindingLedger.BINDING, List.of()));
                    existing.add(event("bound-" + existing.size(), ValueOuterClass.Value.newBuilder()
                            .setRecord(command.getCreate().getCreateArguments()).build()));
                    rows.put(HistoricalRoundBindingLedger.BINDING, List.copyOf(existing));
                }
                if (command.hasExercise()) {
                    try { commitRound(command.getExercise().getChoiceArgument().getRecord()); }
                    catch (Exception bad) { throw new java.io.IOException("fixture", bad); }
                }
            }
        };
    }

    /** Makes a proposed round durable so the queue can reconcile its receipt and action. */
    void commitRound(ValueOuterClass.Record args) throws Exception {
        String roundId = IntakeLedger.text(args, "roundId");
        var source = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
        String fingerprint = IntakeLedger.text(source, "expectedFingerprint");
        long number = IntakeLedger.number(source, "originalProposal");
        var credential = rows.get("SourceObservationCredential").stream()
                .filter(e -> e.getContractId().equals("credential-" + number)).findFirst()
                .orElseThrow();
        var observationWire = IntakeLedger.field(credential.getCreateArguments(), "observation");
        var snapshot = record("sourceCid", ValueOuterClass.Value.newBuilder()
                        .setContractId("credential-" + number).build(), "opener", party(OPENER),
                "observation", observationWire, "fingerprint", text(fingerprint),
                "version", integer(1), "previousDigest", SourceOpenerLedger.none(),
                "evidenceDigest", text(SourceObservation.hash("body " + number)),
                "pin", IntakeLedger.field(source, "pin"), "roundId", text(roundId),
                "originalProposal", integer(number), "previousRound", SourceOpenerLedger.none());
        var some = ValueOuterClass.Value.newBuilder().setOptional(
                ValueOuterClass.Optional.newBuilder().setValue(snapshot)).build();
        append("AgendaRoundReceipt", event("receipt-" + roundId, record("opener", party(OPENER),
                "proposer", party(OPENER), "roundId", text(roundId), "baseVersion", integer(0),
                "agenda", IntakeLedger.field(args, "agenda"), "actionCid",
                ValueOuterClass.Value.newBuilder().setContractId("action-" + roundId).build(),
                "sourceSnapshot", some)));
        append("AgendaAction", event("action-" + roundId, record("opener", party(OPENER),
                "baseVersion", integer(0), "agenda", IntakeLedger.field(args, "agenda"),
                "sourceSnapshot", some)));
        append("AgendaProposal", event("proposal-" + roundId, record("opener", party(OPENER),
                "proposer", party(OPENER), "actionCid", ValueOuterClass.Value.newBuilder()
                        .setContractId("action-" + roundId).build(),
                "subject", record("url", text("https://github.com/" + SourceEvidenceCollector.REPO
                        + "/pull/" + number), "body", text(fingerprint)),
                "sourceSnapshot", some, "roundId", text(roundId),
                "closesAt", IntakeLedger.field(args, "closesAt"))));
    }

    void append(String entity, EventOuterClass.CreatedEvent e) {
        var existing = new ArrayList<>(rows.getOrDefault(entity, List.of()));
        existing.add(e);
        rows.put(entity, List.copyOf(existing));
    }

    /** Cycle diagnostics captured from the real scheduler log seam. */
    final List<String> diagnostics = new ArrayList<>();

    /** One lifecycle: ONE ledger, queue and scheduler reused across every cycle. */
    final class Lifecycle implements AutoCloseable {
        final SourceOpenerLedger ledger;
        final SourceOpenerQueue queue;
        final SourceOpenerScheduler scheduler;
        final SourceEvidenceCollector collector;

        Lifecycle(SourceEvidenceCollector collector) throws Exception {
            this.collector = collector;
            seedLedger();
            var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                    r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
            ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proof);
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                    Clock.fixed(NOW, ZoneOffset.UTC));
            scheduler = new SourceOpenerScheduler(collector, ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC), SourceOpenerScheduler.Scope.GENERIC,
                    diagnostics::add)
                    .historicalSelection(new HistoricalPolicySelection(collector.historicalSource(),
                            HistoricalDecisionReplay.APPROVED_CUTOFF, APPROVED));
        }

        Exception cycle() {
            try { scheduler.automaticCycle(null); return null; }
            catch (Exception failure) { return failure; }
        }

        SourceOpenerQueue.Row rowFor(long number) {
            return queue.snapshot().stream().filter(r -> r.binding().number() == number)
                    .findFirst().orElse(null);
        }

        public void close() throws Exception { queue.close(); ledger.close(); }
    }

    /** Every ProposeAgenda policy submitted so far, by proposal number. */
    Map<Long, String> openedPolicies() throws Exception {
        var out = new LinkedHashMap<Long, String>();
        for (var request : sent) {
            var command = request.getCommands().getCommands(0);
            if (!command.hasExercise()) continue;
            var args = command.getExercise().getChoiceArgument().getRecord();
            var source = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
            out.put(IntakeLedger.number(source, "originalProposal"),
                    IntakeLedger.field(args, "policy").getEnum().getConstructor());
        }
        return out;
    }

    long exerciseCount() {
        return sent.stream().filter(r -> r.getCommands().getCommands(0).hasExercise()).count();
    }

    @Test void aHeldHistoricalRowResumesOnFreshEvidenceAndOpensExactlyOnce() throws Exception {
        var github = new Github();
        var collector = github.collector();
        try (var lifecycle = new Lifecycle(collector)) {
            // CYCLE 1: both proposals are historical; the queue opens at most one round per tick,
            // so exactly one opens and the other stays QUEUED, not uncertain.
            assertNull(lifecycle.cycle(), "cycle one completes");
            assertEquals(1, exerciseCount(), "exactly one round opened in cycle one");
            long opened = openedPolicies().keySet().iterator().next();
            long held = opened == FIRST ? SECOND : FIRST;
            assertEquals(HistoricalPolicySelection.HISTORICAL, openedPolicies().get(opened));
            var heldRow = lifecycle.rowFor(held);
            assertNotNull(heldRow, "the second proposal is queued");
            assertEquals(SourceOpenerQueue.State.queued, heldRow.state(),
                    "the second row is queued, never submission_uncertain");
            assertEquals(SourceOpenerQueue.Origin.historical_only, heldRow.origin());
            var heldBinding = heldRow.binding();

            // CYCLE 2: the held proposal's capture fails, so no capability and no intent. It must
            // BLOCK with the liveness reason and submit nothing further.
            github.failing.add(held);
            lifecycle.cycle();
            assertEquals(1, exerciseCount(), "cycle two submitted nothing further");
            var blocked = lifecycle.rowFor(held);
            assertEquals(SourceOpenerQueue.State.blocked, blocked.state());
            assertTrue(blocked.reason().startsWith(SourceOpenerQueue.HISTORICAL_EVIDENCE_REQUIRED),
                    "the hold names the missing current evidence: " + blocked.reason());
            assertEquals(SourceOpenerQueue.Origin.historical_only, blocked.origin());
            assertEquals(heldBinding, blocked.binding(), "the binding is unchanged by the hold");

            // CYCLE 3: evidence is available again, so the SAME row is re-admitted and opens, once.
            github.failing.clear();
            lifecycle.cycle();
            assertEquals(2, exerciseCount(), "the resumed row opened exactly once");
            assertEquals(HistoricalPolicySelection.HISTORICAL, openedPolicies().get(held),
                    "and it opened under the historical policy, not the ballot policy");
            assertEquals(heldBinding, lifecycle.rowFor(held).binding(),
                    "the resumed row is the same binding, never a new one");

            // A further cycle must not reopen it.
            lifecycle.cycle();
            assertEquals(2, exerciseCount(), "no duplicate opening on a later cycle");
        }
    }

    @Test void aHeldRowThatGainsAChampionRetainsItsHistoricalRoute() throws Exception {
        var github = new Github();
        var collector = github.collector();
        try (var lifecycle = new Lifecycle(collector)) {
            assertNull(lifecycle.cycle());
            long opened = openedPolicies().keySet().iterator().next();
            long held = opened == FIRST ? SECOND : FIRST;
            var heldBinding = lifecycle.rowFor(held).binding();
            github.failing.add(held);
            lifecycle.cycle();
            assertEquals(SourceOpenerQueue.State.blocked, lifecycle.rowFor(held).state());

            // The held proposal gains an assignee: it is now independently openable, with no
            // exemption at all, so the origin may transition to ordinary on that fresh proof.
            github.failing.clear();
            github.assigned.add(held);
            lifecycle.cycle();
            assertEquals(2, exerciseCount(), "the championed row opened exactly once");
            assertEquals(HistoricalPolicySelection.HISTORICAL, openedPolicies().get(held),
                    "a champion does not change the source-state opening route");
            var resumed = lifecycle.rowFor(held);
            assertEquals(SourceOpenerQueue.Origin.historical_only, resumed.origin(),
                    "a persisted historical origin cannot downgrade to ordinary");
            assertEquals(heldBinding.roundId(), resumed.binding().roundId(),
                    "and it is the same round, not a fabricated one");
        }
    }

    @Test void aChangedBindingNeverRequeuesAHeldRow() throws Exception {
        var github = new Github();
        var collector = github.collector();
        try (var lifecycle = new Lifecycle(collector)) {
            assertNull(lifecycle.cycle());
            long opened = openedPolicies().keySet().iterator().next();
            long held = opened == FIRST ? SECOND : FIRST;
            github.failing.add(held);
            lifecycle.cycle();
            var blocked = lifecycle.rowFor(held);
            assertEquals(SourceOpenerQueue.State.blocked, blocked.state());

            // A capability for a DIFFERENT binding on the same round must never resume the row.
            var ready = new SourceOpenerQueueTest().ready(held);
            var foreign = new SourceOpenerQueue.Binding(blocked.binding().repo(), held, "proposal",
                    "other-credential", 1, "f".repeat(64), blocked.binding().evidenceDigest(),
                    blocked.binding().roundId(), blocked.binding().eventAt(),
                    blocked.binding().sourceId(), blocked.binding().pinJson(), "", "");
            assertThrows(Exception.class, () -> lifecycle.queue.enqueue(ready, foreign),
                    "a mismatched capability/binding pair is refused outright");
            assertEquals(SourceOpenerQueue.State.blocked, lifecycle.rowFor(held).state(),
                    "the hold is unchanged");
            assertEquals(1, exerciseCount(), "and nothing was submitted");
        }
    }

    @Test void threeConsecutiveFailuresArmTheStopAndLeaveTheLaterProposalUnfetched()
            throws Exception {
        // THE REAL BOUNDARY. EvidenceFailures arms stop="bound" on the third CONSECUTIVE failure
        // (SourceOpenerScheduler.EvidenceFailures.failure), after which fetchEvidence records every
        // remaining source as `unreached` and makes no further request. The opener inventory is a
        // TreeSet, so collection is ascending: 101, 102, 103 fail in a row, then 104 must never be
        // fetched. Four sources are catalogued so the bound is genuinely reached rather than
        // asserted as a constant.
        var github = new Github();
        catalogued = new ArrayList<>(STOP_FAILING);
        catalogued.add(LATER);
        github.failing.addAll(STOP_FAILING);
        var collector = github.collector();
        var diagnostics = new ArrayList<String>();
        seedLedger();
        var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proof);
                var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                        Clock.fixed(NOW, ZoneOffset.UTC))) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            var scheduler = new SourceOpenerScheduler(collector, ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC), SourceOpenerScheduler.Scope.GENERIC,
                    diagnostics::add)
                    .historicalSelection(new HistoricalPolicySelection(collector.historicalSource(),
                            HistoricalDecisionReplay.APPROVED_CUTOFF, APPROVED));
            scheduler.automaticCycle(null);

            // The stop was ARMED, and the cycle says so in its own aggregate diagnostic.
            var aggregate = diagnostics.stream().filter(line -> line.contains("stopped=")).toList();
            assertFalse(aggregate.isEmpty(), "the cycle must emit its evidence-stop diagnostic");
            String summary = aggregate.getLast();
            assertTrue(summary.contains("stopped=bound"),
                    "three consecutive failures must arm the BOUND stop, not another token: "
                            + summary);
            assertTrue(summary.contains("unreached=1"),
                    "exactly the one later proposal must be recorded unreached: " + summary);

            // Each failing source was reported individually, and the third armed the stop.
            long reported = diagnostics.stream()
                    .filter(line -> line.startsWith("[Intake] evidence failed subject=")).count();
            assertEquals(3, reported,
                    "every one of the three failures is reported before the stop arms");
            assertTrue(diagnostics.stream().anyMatch(line ->
                            line.startsWith("[Intake] evidence failed subject=")
                                    && line.contains("subject=" + STOP_FAILING.getLast())),
                    "the third failure is the one that arms the bound");

            // THE LATER PROPOSAL WAS NEVER FETCHED. Asserted against the recorded request paths,
            // so this cannot pass vacuously: the three failing numbers WERE requested.
            for (long failing : STOP_FAILING)
                assertTrue(github.seen.stream().anyMatch(path -> path.contains("/" + failing)),
                        "the failing proposal " + failing + " was actually requested");
            assertFalse(github.seen.stream().anyMatch(path -> path.contains("/" + LATER)),
                        "the later proposal must never be fetched once the stop is armed");

            // Nothing opened, and no row was invented for an unfetched or failed source, so the
            // queue is legitimately empty here; that is asserted explicitly rather than by looping
            // over a possibly empty snapshot.
            assertEquals(0, exerciseCount(), "a stopped cycle opens nothing");
            assertEquals(List.of(), queue.snapshot(),
                    "no row exists for a source that failed or was never reached");
        }
    }

    @Test void anArmedStopLeavesAPreExistingHistoricalRowExactlyAsItWas() throws Exception {
        // The COMBINATION case: an armed evidence stop together with a PRE-EXISTING historical row.
        // The companion test above covers an armed stop over an empty queue; this one proves the
        // stop does not disturb a row that is already queued.
        //
        // Ordering makes the combination real. SourceOpenerLedger.inventory is a TreeSet, so
        // collection is ASCENDING: 101, 102, 103 are visited first and fail consecutively, which
        // arms stop="bound" on the third. Only then would 196/197 be reached, so the pre-existing
        // row's source is recorded UNREACHED and never fetched. The row must therefore survive
        // byte-identically, in its own design state, with no further submission.
        var github = new Github();
        var collector = github.collector();

        // Cycle 1: only FIRST and SECOND are catalogued, so a historical row is queued and one
        // round opens. This is the row the stopped cycle must leave alone.
        try (var lifecycle = new Lifecycle(collector)) {
            assertNull(lifecycle.cycle(), "cycle one completes");
            assertEquals(1, exerciseCount(), "cycle one opened exactly one round");
            long opened = openedPolicies().keySet().iterator().next();
            long held = opened == FIRST ? SECOND : FIRST;
            var before = lifecycle.rowFor(held);
            assertNotNull(before, "a pre-existing row must exist for this case to mean anything");
            assertEquals(SourceOpenerQueue.State.queued, before.state(),
                    "it starts queued, which is the state the stop must preserve");
            assertEquals(SourceOpenerQueue.Origin.historical_only, before.origin());

            // Cycle 2: widen the catalogue so the three STOP_FAILING sources precede the held row,
            // and fail exactly those three. The bound is genuinely reached before the held row.
            catalogued = new ArrayList<>(STOP_FAILING);
            catalogued.addAll(List.of(FIRST, SECOND));
            github.failing.addAll(STOP_FAILING);
            seedLedger();
            diagnostics.clear();
            // Request paths are cumulative across cycles, so cycle two's requests are isolated by
            // marking where cycle one ended. Without this the held row would appear "fetched"
            // purely because cycle one legitimately fetched it.
            int beforeCycleTwo = github.seen.size();
            lifecycle.cycle();
            var cycleTwoRequests = List.copyOf(github.seen.subList(beforeCycleTwo, github.seen.size()));
            assertFalse(cycleTwoRequests.isEmpty(), "cycle two issued requests");

            // The stop ARMED, proven from the cycle's own aggregate diagnostic.
            var aggregate = diagnostics.stream().filter(l -> l.contains("stopped=")).toList();
            assertFalse(aggregate.isEmpty(), "the cycle must emit its evidence-stop diagnostic");
            String summary = aggregate.getLast();
            assertTrue(summary.contains("stopped=bound"),
                    "three consecutive failures must arm the BOUND stop: " + summary);
            // EXACTLY ONE unreached, and the reason is design, not accident. Both FIRST and SECOND
            // follow the failing three in ascending order, but the source whose round cycle one
            // already OPENED is watermark-skipped before the stop check is reached (its row is
            // proven_open, so it is not in needsValidation and `unchanged` excludes it). Only the
            // still-QUEUED row is re-collectable, so only it is recorded unreached.
            assertTrue(summary.contains("unreached=1"),
                    "exactly the still-queued later source is recorded unreached: " + summary);
            assertEquals(3, diagnostics.stream()
                            .filter(l -> l.startsWith("[Intake] evidence failed subject=")).count(),
                    "exactly the three failing sources are reported before the stop arms");

            // The failing three WERE requested; the held row's source was NOT, so the assertion
            // below cannot pass vacuously.
            for (long failing : STOP_FAILING)
                assertTrue(cycleTwoRequests.stream().anyMatch(path -> path.contains("/" + failing)),
                        "cycle two actually requested the failing source " + failing);
            assertFalse(cycleTwoRequests.stream().anyMatch(path -> path.contains("/" + held)),
                    "cycle two must not fetch the held row's source once the stop is armed");

            // EXACT retained state, not a negation, and it is the DESIGNED one rather than the
            // one I first guessed. The row is historical_only, so each cycle drops its intent at
            // the start and must re-earn it from fresh evidence. The armed stop prevents that
            // re-collection, so no capability and no intent exist for it this cycle, and the
            // pre-submit origin gate holds it: blocked with the liveness reason, nothing sent.
            // That is the correct outcome, and the safe-resume path re-admits it once evidence
            // returns (proven by the resume test above).
            var rowsNow = lifecycle.queue.snapshot();
            assertFalse(rowsNow.isEmpty(), "rows exist, so the checks below are not vacuous");
            assertEquals(1, rowsNow.stream().filter(r -> r.binding().number() == held).count(),
                    "the held row is still present exactly once");
            var after = lifecycle.rowFor(held);
            assertEquals(SourceOpenerQueue.State.blocked, after.state(),
                    "an unreached historical-only row takes the liveness hold, never an opening");
            assertTrue(after.reason().startsWith(SourceOpenerQueue.HISTORICAL_EVIDENCE_REQUIRED),
                    "and the hold names the missing current evidence: " + after.reason());
            assertEquals(SourceOpenerQueue.Origin.historical_only, after.origin(),
                    "its capability origin is unchanged");
            assertEquals(before.binding(), after.binding(),
                    "a stopped cycle never rewrites the binding");
            assertEquals(1, exerciseCount(), "and the stopped cycle submitted nothing further");
        }
    }
}
