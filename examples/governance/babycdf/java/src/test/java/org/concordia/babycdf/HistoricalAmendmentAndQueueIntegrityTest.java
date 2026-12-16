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
 * Two integrity properties the exemption must not breach.
 *
 * <p><b>Amendments are never exempt.</b> The historical policy is grant-only and an amendment opens
 * through {@code ProposeAmendment}. The amendment path binds and enqueues directly, so it never
 * passes the historical-only guard the ordinary proposal loop applies; an exemption-minted
 * capability must therefore be refused before it reaches that path.
 *
 * <p><b>A queued historical-only row never downgrades.</b> Historical intent is process-lived and
 * re-granted per cycle from fresh evidence, while queue rows are durable. A row that was admitted
 * only because the champion gate was waived must never open under the ballot policy once the intent
 * is gone: it blocks pre-submit and waits for a cycle that re-establishes its eligibility.
 */
class HistoricalAmendmentAndQueueIntegrityTest {

    @TempDir Path root;
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final long AMENDING = 97L;
    static final String SHA = "a".repeat(40);

    static String head(long n) { return String.format("%040x", 0x7EAD0000L + n); }
    static String blob(long n) { return String.format("%040x", 0xB10B0000L + n); }

    /**
     * A collector over a pre-cutoff merged, UNASSIGNED proposal: exactly the shape that earns the
     * exemption. Serving the same body to every read keeps the bound snapshot historical too.
     */
    static SourceEvidenceCollector exemptCollector(List<String> seen) {
        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.add(p);
            String body;
            if (p.contains("/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\""
                        + ",\"type\":\"blob\",\"sha\":\"" + blob(AMENDING) + "\"}]}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""
                        + blob(AMENDING) + "\"}]";
            else if (p.endsWith("/events"))
                body = "[{\"id\":900100,\"event\":\"merged\""
                        + ",\"created_at\":\"2026-04-27T23:59:59Z\",\"actor\":{\"id\":"
                        + HistoricalDecisionInputs.DECIDER_GITHUB_ID + "}}]";
            else if (p.endsWith("/comments")) body = "[]";
            else body = "{\"number\":" + AMENDING + ",\"title\":\"Proposal\""
                    + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                    + "/pull/" + AMENDING + "\",\"state\":\"closed\",\"body\":\"body\""
                    + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"merged_at\":\"2026-04-27T23:59:59Z\",\"merge_commit_sha\":\"" + SHA + "\""
                    + ",\"merged_by\":{\"id\":" + HistoricalDecisionInputs.DECIDER_GITHUB_ID
                    + ",\"login\":\"hythloda\"},\"head\":{\"sha\":\"" + head(AMENDING) + "\"}}";
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
        collector.historicalCutoff(HistoricalDecisionReplay.APPROVED_CUTOFF);
        // Opening is gated on the externally approved list as well as eligibility.
        collector.historicalAllowlist(java.util.Set.of(AMENDING, AMENDING + 1, AMENDING + 2, AMENDING + 3));
        return collector;
    }

    static OpeningPolicySelection.Proof proof(long number) {
        String d = "c".repeat(64);
        return new OpeningPolicySelection.Proof(number, "a".repeat(40), d, d, d);
    }

    // ---------- R1: amendments are never historically exempt ----------

    @Test void anExemptUnassignedProposalYieldsAHistoricalOnlyCapability() throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        assertTrue(ready.historicalOnly(),
                "baseline: the ordinary proposal path does mint a historical-only capability");
        assertFalse(ready.championed());
    }

    @Test void readyAmendmentRefusesAHistoricalOnlyCapability() throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        // VerifiedAmendment is constructed only by its own verified parse, so the amendment is
        // built through that real path rather than a fabricated instance.
        var amendment = verifiedAmendment();
        // An amendment can never replay a historical decision, so the exemption-minted capability
        // must be refused rather than handed to the amendment path, which binds and enqueues
        // directly and would open it as a ballot round with no champion.
        assertTrue(collector.readyAmendment(amendment, NOW).isEmpty(),
                "an amendment must never receive a historical-only capability");
        assertEquals("no_champion", collector.proposalRejection(AMENDING),
                "the refusal is attributed to the missing champion, which is the real cause");
        assertFalse(collector.historicallyExempt(AMENDING),
                "the exemption is withdrawn so nothing downstream can act on it");
    }

    /** One verified amendment whose amending side is the exempt proposal, via the real parse. */
    static VerifiedAmendment verifiedAmendment() throws Exception {
        var original = new SourceEvidence.Proposal(96L, SHA,
                List.of(new SourceEvidence.FilePin("proposals/p96.md", "added", blob(96), "")),
                true, "ready");
        var amending = new SourceEvidence.Proposal(AMENDING, head(AMENDING),
                List.of(new SourceEvidence.FilePin("proposals/p.md", "added", blob(AMENDING), "")),
                true, "ready");
        // Exact approved manifest shape, as SourceEvidenceR3Test uses it.
        var manifest = ("{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[{\"repo\":\""
                + SourceEvidenceCollector.REPO + "\",\"evidenceId\":7,\"original\":{\"number\":96"
                + ",\"pin\":\"" + VerifiedAmendment.pin(original) + "\"},\"amending\":{\"number\":"
                + AMENDING + ",\"pin\":\"" + VerifiedAmendment.pin(amending)
                + "\"},\"declaration\":\"amends:96\"}]}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var parsed = VerifiedAmendment.parse(manifest,
                Map.of(96L, original, AMENDING, amending), Set.of(7L));
        assertEquals(1, parsed.size(), "the fixture manifest must parse to exactly one amendment");
        return parsed.getFirst();
    }

    @Test void anAssignedAmendmentIsUnaffectedByTheExemptionRule() throws Exception {
        var seen = new ArrayList<String>();
        // Assigned, and NOT historical: the ordinary amendment path must behave exactly as before.
        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            seen.add(p);
            String body;
            if (p.contains("/trees/"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\""
                        + ",\"type\":\"blob\",\"sha\":\"" + blob(AMENDING) + "\"}]}";
            else if (p.endsWith("/files"))
                body = "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""
                        + blob(AMENDING) + "\"}]";
            else if (p.endsWith("/events") || p.endsWith("/comments")) body = "[]";
            else body = "{\"number\":" + AMENDING + ",\"title\":\"Proposal\",\"body\":\"body\""
                    + ",\"state\":\"open\",\"updated_at\":\"2026-11-21T00:00:00Z\""
                    + ",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"assignees\":[{\"login\":\"champion0\"}]"
                    + ",\"head\":{\"sha\":\"" + head(AMENDING) + "\"}}";
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        assertTrue(ready.championed(), "an assigned proposal is championed");
        assertFalse(ready.historicalOnly(), "and carries no historical-only restriction");
    }

    // ---------- R2: a queued historical-only row never downgrades ----------

    /** A ledger that records opens and reports whether intent is held, nothing more. */
    static final class RecordingLedger implements SourceOpenerQueue.Ledger {
        final Set<String> intents = new HashSet<>();
        final List<String> opened = new ArrayList<>();
        boolean proofPresent = false;
        public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b) {
            return proofPresent
                    ? Optional.of(new SourceOpenerQueue.Proof(b.roundId(), SourceOpenerQueue.digest(b), false))
                    : Optional.empty();
        }
        public boolean anyActiveRound() { return false; }
        public void validate(SourceOpenerQueue.Binding b) { }
        public void open(SourceOpenerQueue.Binding b, int windowSeconds) {
            opened.add(b.roundId()); proofPresent = true;
        }
        public void openAt(SourceOpenerQueue.Binding b, Instant deadline) {
            opened.add(b.roundId()); proofPresent = true;
        }
        public boolean historicalIntentHeld(String roundId) { return intents.contains(roundId); }
    }

    @Test void aQueuedHistoricalOnlyRowWithoutIntentBlocksInsteadOfOpeningAsABallot()
            throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        assertTrue(ready.historicalOnly());
        var ledger = new RecordingLedger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            var binding = bindingFor(ready);
            queue.enqueue(ready, binding);
            assertEquals(SourceOpenerQueue.Origin.historical_only,
                    queue.snapshot().getFirst().origin(), "the row records its origin");
            // No intent held: the row must BLOCK pre-submit, not open and not become uncertain.
            assertEquals("blocked", queue.tick(),
                    "the historical-only row blocks pre-submit, so the tick reports blocked");
            var row = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.State.blocked, row.state());
            assertTrue(row.reason().startsWith("historical_evidence_required"),
                    "the block names the missing current proof: " + row.reason());
            assertEquals(List.of(), ledger.opened, "NOTHING was submitted, under either policy");
        }
    }

    @Test void aHeldRowStaysBlockedAndKeepsItsOriginAcrossARestart() throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        var ledger = new RecordingLedger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            var binding = bindingFor(ready);
            queue.enqueue(ready, binding);
            // No intent yet: the row blocks rather than opening.
            assertEquals("blocked", queue.tick());
            assertEquals(List.of(), ledger.opened, "nothing was submitted while blocked");
        }
        // A LATER cycle re-grants the intent from fresh evidence. The blocked row is re-admitted by
        // the collector/scheduler in production; here the same durable row is reloaded and the
        // intent is present, so it opens normally and only then.
        var resumed = new RecordingLedger();
        resumed.intents.add(bindingFor(ready).roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), resumed, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            var reloaded = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.Origin.historical_only, reloaded.origin(),
                    "the origin survived the restart, so the row still requires a current proof");
            assertEquals(SourceOpenerQueue.State.blocked, reloaded.state(),
                    "and it is still the blocked row, not silently re-queued");
        }
    }

    /**
     * A held row must NOT resume on a capability that carries no current authority.
     *
     * <p>The capability is genuinely new and for the exact same binding, but it is historical-only
     * and the ledger holds no intent, so nothing has re-established eligibility. The hold must
     * stand: re-admitting it would reintroduce the downgrade the hold exists to prevent.
     */
    @Test void aHeldRowDoesNotResumeWithoutCurrentAuthority() throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        assertTrue(ready.historicalOnly());
        var ledger = new RecordingLedger();   // holds NO intent
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            var binding = bindingFor(ready);
            queue.enqueue(ready, binding);
            assertEquals("blocked", queue.tick());
            assertEquals(SourceOpenerQueue.State.blocked, queue.snapshot().getFirst().state());
            // Re-offer the SAME capability and binding, still with no intent held.
            queue.enqueue(ready, binding);
            var still = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.State.blocked, still.state(),
                    "without current authority the hold stands, never re-queued");
            assertTrue(still.reason().startsWith(SourceOpenerQueue.HISTORICAL_EVIDENCE_REQUIRED));
            assertEquals(SourceOpenerQueue.Origin.historical_only, still.origin());
            // A further tick skips the blocked row entirely, so the queue reports idle and still
            // submits nothing: the hold is honoured rather than retried into the budget.
            assertEquals("idle", queue.tick());
            assertEquals(List.of(), ledger.opened, "nothing was ever submitted");
        }
    }

    /**
     * A capability for a DIFFERENT binding on the same round never resumes a held row.
     *
     * <p>The capability/binding pair is self-consistent here, so the earlier mismatch refusal does
     * not fire; what must stop it is the resume guard's exact-binding requirement.
     */
    @Test void aDifferentBindingForTheSameRoundNeverResumesAHeldRow() throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        var ledger = new RecordingLedger();
        ledger.intents.add(bindingFor(ready).roundId());   // intent IS held
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            var binding = bindingFor(ready);
            queue.enqueue(ready, binding);
            // Force the hold by removing the intent for this tick.
            ledger.intents.clear();
            assertEquals("blocked", queue.tick());
            assertEquals(SourceOpenerQueue.State.blocked, queue.snapshot().getFirst().state());
            // Intent returns, but the offered binding differs from the held one: same round id,
            // different pinned credential. The row must stay blocked.
            ledger.intents.add(binding.roundId());
            var divergent = new SourceOpenerQueue.Binding(binding.repo(), binding.number(),
                    binding.kind(), "a-different-credential", binding.version(),
                    binding.fingerprint(), binding.evidenceDigest(), binding.roundId(),
                    binding.eventAt(), binding.sourceId(), binding.pinJson(), "", "");
            assertNotEquals(binding, divergent);
            try { queue.enqueue(ready, divergent); } catch (IOException refused) { /* also fine */ }
            var still = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.State.blocked, still.state(),
                    "a different binding must never resume the held row");
            assertEquals(binding, still.binding(), "and the held binding is unchanged");
            assertEquals(List.of(), ledger.opened, "nothing was submitted");
        }
    }

    @Test void anOrdinaryRowIsUnaffectedByTheOriginGate() throws Exception {
        var seen = new ArrayList<String>();
        var collector = exemptCollector(seen);
        // No exemption: this proposal is unassigned, so it is simply refused, which proves the
        // origin gate is not what admits a row.
        assertTrue(collector.readyProposal(AMENDING, NOW).isEmpty());
        assertEquals("no_champion", collector.proposalRejection(AMENDING));
    }

    @Test void anOlderJournalWithoutOriginMetadataLoadsAsOrdinaryNeverHistorical()
            throws Exception {
        var collector = exemptCollector(new ArrayList<>());
        collector.exemptHistorical(AMENDING, proof(AMENDING));
        var ready = collector.readyProposal(AMENDING, NOW).orElseThrow();
        var ledger = new RecordingLedger();
        var binding = bindingFor(ready);
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            queue.enqueue(ready, binding);
        }
        // Rewrite the persisted journal as a v3 document, i.e. one with no origin metadata at all.
        Path journal = root.toRealPath().resolve("source-opener-v1.json");
        String saved = java.nio.file.Files.readString(journal);
        assertTrue(saved.contains("babycdf-opener/v5"),
                "a historical-only row is persisted as v5 so the origin cannot be lost silently");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var document = (com.fasterxml.jackson.databind.node.ArrayNode) mapper.readTree(saved);
        var downgraded = mapper.createArrayNode();
        downgraded.add("babycdf-opener/v3");
        downgraded.add(document.get(1));
        downgraded.add(document.get(2));
        downgraded.add(document.get(3));
        java.nio.file.Files.writeString(journal, mapper.writeValueAsString(downgraded));
        var reloaded = new RecordingLedger();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), reloaded, Duration.ofDays(21),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            assertEquals(SourceOpenerQueue.Origin.ordinary, queue.snapshot().getFirst().origin(),
                    "a journal without origin metadata loads as ordinary, never as historical");
            // Real assertions on the LOADED row, not a vacuous stub-set check: the state and the
            // binding survive, and the origin is the ordinary default.
            var loaded = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.State.queued, loaded.state(),
                    "the v3 document's row state is preserved on load");
            assertEquals(AMENDING, loaded.binding().number());
            assertEquals(SourceOpenerQueue.Origin.ordinary, loaded.origin());
        }
        // A v4 document (head retries, still no origin map) also loads as ordinary.
        var v4 = mapper.createArrayNode();
        v4.add("babycdf-opener/v4");
        v4.add(document.get(1));
        v4.add(document.get(2));
        v4.add(document.get(3));
        v4.add(mapper.createObjectNode());
        java.nio.file.Files.writeString(journal, mapper.writeValueAsString(v4));
        try (var queue = new SourceOpenerQueue(root.toRealPath(), new RecordingLedger(),
                Duration.ofDays(21), Clock.fixed(NOW, ZoneOffset.UTC))) {
            var loaded = queue.snapshot().getFirst();
            assertEquals(SourceOpenerQueue.Origin.ordinary, loaded.origin(),
                    "a v4 journal carries no origin map, so its rows load as ordinary");
            assertEquals(SourceOpenerQueue.State.queued, loaded.state());
        }
    }

    /** The binding the collector's capability describes, built the way the ledger adapter does. */
    static SourceOpenerQueue.Binding bindingFor(SourceEvidenceCollector.Ready ready) {
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, ready.number(),
                "proposal", "credential", 1, "f".repeat(64), SourceObservation.hash("body"),
                ready.roundId(), ready.eventAt(), ready.number(), ready.pinJson(), "", "");
    }

    // ---------- Consider 4: the withhold is a reasoned skip, not a failure ----------

    @Test void theHistoricalWithholdIsASkipThatDoesNotFailTheBatch() {
        var reason = IntakeBatchOutcome.SkipReason.HISTORICAL_EVIDENCE_CHANGED;
        assertEquals("historical_evidence_changed", reason.key(),
                "the key matches the literal the scheduler emits");
        // The only reason that maps to a FAILED batch outcome is EVIDENCE_FETCH_FAILED. A withheld
        // replay is a deliberate refusal on evidence that WAS read, so it must not be that.
        assertNotEquals(IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED, reason);
        var outcome = IntakeBatchOutcome.SourceOutcome.skipped(reason);
        assertEquals(IntakeBatchOutcome.SKIPPED, outcome.outcome(),
                "a reasoned withhold is SKIPPED, so the approved batch exit semantics are unchanged");
    }
}
