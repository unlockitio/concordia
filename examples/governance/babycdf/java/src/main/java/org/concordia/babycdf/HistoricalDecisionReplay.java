// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Production replay entrypoint: captures the configured historical proposals, classifies them with
 * the approved rules and records the surviving decisions through {@link HistoricalDecisionLedger}.
 *
 * <p>It is OFF unless explicitly configured, following the existing explicit-configuration
 * convention of {@code INTAKE_GOVERNOR_CID}: no ambient default, no implied eligibility and no
 * discovery of its own. {@link #configured} returns null when the feature is not switched on, so an
 * unconfigured deployment behaves exactly as it does today.
 *
 * <p>This slice deliberately stops at recording attestations. It does NOT open a historical round,
 * pin a round binding or assign a decider identity; those remain separate, later work, and nothing
 * here claims a round can be resolved from an attestation alone.
 */
public final class HistoricalDecisionReplay {
    static final String ENABLED = "BABYCDF_HISTORICAL_REPLAY_ENABLED";
    static final String AUTHORIZATION_CID = "BABYCDF_HISTORICAL_AUTHORIZATION_CID";
    static final String DELEGATE = "BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE";
    static final String PROPOSALS = "BABYCDF_HISTORICAL_PROPOSALS";
    static final String CUTOFF = "BABYCDF_HISTORICAL_CUTOFF";

    /** Approved strict cutoff: a decision at or after this instant is out of scope. */
    static final Instant APPROVED_CUTOFF = Instant.parse("2026-04-28T00:00:00Z");

    /**
     * The authoritative pin a replayed decision must be bound to: the lineage-correct fingerprint
     * validated out of the round's own snapshot, plus the canonical observation that snapshot
     * pinned. Supplied by the caller, which reads it from the ledger.
     */
    @FunctionalInterface
    public interface Pins {
        /** Returns the validated pin for a proposal number, or null when no round pins it. */
        Pin pin(long number) throws IOException;
    }

    /** A validated authoritative pin. {@code observation} is the pinned canonical observation. */
    public record Pin(long version, String previousDigest, String fingerprint,
            SourceObservation observation) {
        public Pin {
            if (fingerprint == null || !fingerprint.matches("[0-9a-f]{64}") || observation == null
                    || version < 1 || (version == 1) != (previousDigest == null)
                    || (previousDigest != null && !previousDigest.matches("[0-9a-f]{64}")))
                throw new IllegalArgumentException("BLOCKED: invalid authoritative source pin");
        }
    }

    private final HistoricalDecisionInputs.Source source;
    private final HistoricalDecisionLedger ledger;
    private final Pins pins;
    private final List<Long> proposals;
    private final Instant cutoff;
    private final java.time.Clock clock;
    private final Consumer<String> log;

    HistoricalDecisionReplay(HistoricalDecisionInputs.Source source, HistoricalDecisionLedger ledger,
            Pins pins, List<Long> proposals, Instant cutoff, java.time.Clock clock, Consumer<String> log) {
        if (source == null || ledger == null || pins == null || proposals == null
                || cutoff == null || clock == null || log == null)
            throw new IllegalArgumentException("BLOCKED: explicit historical replay configuration required");
        this.source = source; this.ledger = ledger; this.pins = pins; this.cutoff = cutoff;
        this.proposals = List.copyOf(proposals); this.clock = clock; this.log = log;
    }

    /**
     * Builds the replay only when it is explicitly enabled and completely configured. Returns null
     * when {@value #ENABLED} is absent or not {@code "true"}; throws when it is enabled but the
     * rest of the configuration is missing or malformed, so a half-configured deployment fails
     * closed instead of silently replaying nothing.
     */
    static HistoricalDecisionReplay configured(Map<String, String> env, ServiceLedgerRpc rpc,
            String opener, String impl, Set<String> members, SourceEvidenceCollector collector,
            java.time.Clock clock, Consumer<String> log, Pins pins) throws IOException {
        if (!"true".equals(env.get(ENABLED))) return null;
        String authorization = env.get(AUTHORIZATION_CID);
        String delegate = env.get(DELEGATE);
        if (authorization == null || authorization.isBlank() || delegate == null || delegate.isBlank())
            throw new IOException("BLOCKED: historical replay requires an explicit authorization contract and delegate");
        var filter = env.get(PROPOSALS);
        var numbers = filter == null || filter.isBlank() ? List.<Long>of() : proposals(filter);
        Instant cutoff = configuredCutoff(env);
        return new HistoricalDecisionReplay(collector.historicalSource(),
                new HistoricalDecisionLedger(rpc, opener, impl, authorization, delegate, members),
                pins, numbers, cutoff, clock, log);
    }

    /**
     * Production pin supplier: reads the round that pins a proposal from the ledger and validates
     * the snapshot through the EXISTING {@link ServiceSourceSnapshot#validate} and
     * {@link SourceCatalogueDigest} path, so the lineage, the recomputed digest and the agenda
     * contentVersion are all checked by production code rather than re-implemented here.
     *
     * <p>A proposal with no pinning round yields null, which the caller reports as a withhold. A
     * proposal pinned by MORE THAN ONE round fails closed: ambiguity is not a pin, and there is no
     * version-1 fallback for a round that is known to pin a successor.
     */
    /**
     * The effective historical cutoff: the approved boundary, or a narrower configured one.
     *
     * <p>Extracted so replay and historical OPENING share one ceiling rule rather than each parsing
     * the value. A later cutoff would widen the approved historical window, so only a narrower one
     * is accepted; the approved boundary is a ceiling, never a default to be raised.
     */
    static Instant configuredCutoff(Map<String, String> env) throws IOException {
        String configured = env == null ? null : env.get(CUTOFF);
        if (configured == null || configured.isBlank()) return APPROVED_CUTOFF;
        Instant cutoff;
        try { cutoff = Instant.parse(configured); }
        catch (RuntimeException malformed) { throw new IOException("BLOCKED: malformed historical cutoff"); }
        if (cutoff.isAfter(APPROVED_CUTOFF))
            throw new IOException("BLOCKED: historical cutoff exceeds the approved boundary");
        return cutoff;
    }

    static Pins ledgerPins(ServiceLedgerRpc rpc, String opener) {
        return number -> {
            ValueOuterClass.Record found = null;
            for (var event : rpc.active("AgendaRoundReceipt")) {
                var receipt = event.getCreateArguments();
                if (!ServiceLedgerValues.party(receipt, "opener").equals(opener)) continue;
                var optional = ServiceLedgerValues.optionalValue(receipt, "sourceSnapshot");
                if (!optional.getOptional().hasValue() || !optional.getOptional().getValue().hasRecord())
                    continue;
                var snapshot = optional.getOptional().getValue().getRecord();
                var observation = ServiceLedgerValues.record(snapshot, "observation");
                if (IntakeLedger.number(observation, "number") != number) continue;
                if (found != null)
                    throw new IOException("BLOCKED: ambiguous pinned round for historical proposal " + number);
                found = receipt;
            }
            if (found == null) return null;
            var snapshot = ServiceLedgerValues.optionalValue(found, "sourceSnapshot")
                    .getOptional().getValue().getRecord();
            var agenda = ServiceLedgerValues.value(found, "agenda");
            // Existing production validation: lineage, recomputed digest, contentVersion agreement
            // and evidenceDigest are all enforced here, not restated.
            ServiceSourceSnapshot.validate(opener, agenda,
                    ServiceLedgerValues.optionalValue(found, "sourceSnapshot"),
                    IntakeLedger.text(found, "roundId"));
            long version = IntakeLedger.number(snapshot, "version");
            String previous = null;
            var previousValue = ServiceLedgerValues.optionalValue(snapshot, "previousDigest");
            if (previousValue.getOptional().hasValue()) {
                var inner = previousValue.getOptional().getValue();
                if (!inner.hasText()) throw new IOException("BLOCKED: malformed pinned previous digest");
                previous = inner.getText();
            }
            return new Pin(version, previous, IntakeLedger.text(snapshot, "fingerprint"),
                    SourceCatalogueCodec.observation(ServiceLedgerValues.record(snapshot, "observation")));
        };
    }

    /**
     * Binds a classified decision to the round's AUTHORITATIVE current pin, or withholds it.
     *
     * <p>The classifier is unchanged and always produces the initial, version-1 fingerprint. That
     * is correct for a round pinned at version 1 and wrong for a successor, so the fingerprint is
     * not taken on trust and is never blindly replaced either. Instead the captured observation is
     * re-derived and compared against the pinned canonical observation field by field, over exactly
     * the approved canonical digest preimage. Only when every canonical field agrees is the decision
     * rebound to the pin's own lineage, by RECOMPUTING the fingerprint from the captured observation
     * at the pinned {@code (version, previousDigest)} and requiring it to equal the validated pinned
     * fingerprint. The evidence is then rebuilt through the existing
     * {@link HistoricalDecisionEvidence#of} factory, which recomputes decisionDigest, so the digest
     * always matches the bound fingerprint.
     *
     * <p>Any disagreement is a {@code source_snapshot_mismatch} withhold with no attestation. A
     * missing or ambiguous pin fails closed in the supplier; there is NO version-1 fallback for a
     * known successor round.
     */
    private HistoricalDecisionEvidence bindToPin(HistoricalDecisionEvidence decided,
            HistoricalDecisionInputs.Capture capture, Instant observedAt) throws IOException {
        var pin = pins.pin(decided.number());
        if (pin == null) {
            log.accept("[Historical] proposal=" + decided.number() + " withheld=no_pinned_round");
            return null;
        }
        var pinned = pin.observation();
        // Derived from the SAME capture the classifier just used; never re-read.
        var captured = observationOf(capture, observedAt);
        if (captured == null || !canonicallyEqual(captured, pinned)) {
            log.accept("[Historical] proposal=" + decided.number() + " withheld=source_snapshot_mismatch");
            return null;
        }
        // Recompute, never substitute: the captured observation must itself digest to the pinned
        // fingerprint at the pinned lineage. A blind replacement would attest a fingerprint the
        // capture does not support.
        String recomputed;
        try { recomputed = captured.fingerprint(pin.version(), pin.previousDigest()); }
        catch (RuntimeException invalid) {
            log.accept("[Historical] proposal=" + decided.number() + " withheld=source_snapshot_mismatch");
            return null;
        }
        if (!recomputed.equals(pin.fingerprint())) {
            log.accept("[Historical] proposal=" + decided.number() + " withheld=source_snapshot_mismatch");
            return null;
        }
        if (recomputed.equals(decided.sourceFingerprint())) return decided;
        // Existing signed factory: it recomputes decisionDigest over the other fields, so the
        // digest and the bound fingerprint can never disagree.
        return HistoricalDecisionEvidence.of(decided.repo(), decided.number(), decided.outcome(),
                decided.decidedAt(), decided.deciderGithubId(), decided.githubEventId(),
                decided.mergeCommitSha(), recomputed);
    }

    /**
     * Derives the observation from an ALREADY-TAKEN capture through the unchanged approved parse
     * path. It performs no I/O, so the bytes compared against the pin are exactly the bytes the
     * classifier saw.
     */
    private static SourceObservation observationOf(HistoricalDecisionInputs.Capture capture,
            Instant observedAt) {
        try {
            if (capture == null || !capture.complete()) return null;
            return SourceObservation.parse(capture.proposal(), true, observedAt);
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    /**
     * Equality over exactly the fields the approved canonical preimage covers
     * (SourceObservationCanonical.serialize): number, kind, title, url, bodySha256, state,
     * updatedAt, parentPR and linkEvidence. {@code observedAt}, {@code merged}, {@code truncated}
     * and {@code observedDigest} are deliberately excluded because they are observation-time
     * metadata outside the digest preimage, and the ledger decode does not reconstruct them.
     */
    static boolean canonicallyEqual(SourceObservation captured, SourceObservation pinned) {
        return captured.number() == pinned.number() && captured.kind() == pinned.kind()
                && captured.title().equals(pinned.title()) && captured.url().equals(pinned.url())
                && captured.bodySha256().equals(pinned.bodySha256())
                && captured.state().equals(pinned.state())
                && captured.updatedAt().equals(pinned.updatedAt())
                && java.util.Objects.equals(captured.parentPR(), pinned.parentPR())
                && captured.linkEvidence().equals(pinned.linkEvidence());
    }

    /** Explicit optional target filter; malformed supplied filters fail closed. */
    static List<Long> proposals(String configured) throws IOException {
        if (configured == null || configured.isBlank())
            throw new IOException("BLOCKED: historical replay requires an explicit proposal list");
        var numbers = new ArrayList<Long>();
        for (String part : configured.split(",", -1)) {
            String trimmed = part.trim();
            if (!trimmed.matches("[1-9][0-9]{0,8}"))
                throw new IOException("BLOCKED: invalid historical proposal number");
            long number = Long.parseLong(trimmed);
            if (numbers.contains(number))
                throw new IOException("BLOCKED: duplicate historical proposal number");
            numbers.add(number);
        }
        if (numbers.size() > 500) throw new IOException("BLOCKED: historical proposal bound exceeded");
        return List.copyOf(numbers);
    }

    /**
     * One replay cycle: capture, classify, record. Every exclusion is narrated with its reason, so
     * a skipped proposal is visible rather than silently absent. Returns the number of attestations
     * that exist for the configured proposals after this cycle, newly created or already recorded.
     */
    public int step() throws IOException {
        int recorded = 0;
        for (int offset = 0; offset < proposals.size(); offset += 50)
            recorded += step(proposals.subList(offset, Math.min(offset + 50, proposals.size())));
        return recorded;
    }

    static List<Long> selectedChunk(Map<String,String> environment, List<Long> catalogue) throws IOException {
        String filter = environment.get(PROPOSALS);
        var selected = filter == null ? List.copyOf(catalogue)
                : filter.isBlank() ? List.<Long>of() : proposals(filter).stream().sorted().toList();
        var batch = new IntakeBatchConfig("proposals",
                Integer.parseInt(environment.getOrDefault(IntakeBatchConfig.INDEX,"1")),
                Integer.parseInt(environment.getOrDefault(IntakeBatchConfig.SIZE,"1")));
        if (selected.isEmpty()) return List.of();
        long offset = (long)(batch.index()-1)*batch.size();
        if (offset >= selected.size()) throw new IOException("historical batch index outside catalogue partition");
        return List.copyOf(selected.subList((int)offset,Math.min((int)offset+batch.size(),selected.size())));
    }

    /** Both CLI and batch callback use the same bounded subchunk execution. */
    public int selectedStep(List<Long> selected) throws IOException {
        if(selected==null || selected.size()>1000 || selected.stream().distinct().count()!=selected.size())
            throw new IOException("BLOCKED: invalid historical selected membership");
        int recorded=0;
        for(int offset=0;offset<selected.size();offset+=50)
            recorded+=step(selected.subList(offset,Math.min(offset+50,selected.size())));
        return recorded;
    }

    /** Processes only the caller's selected catalogue chunk, never an implicit full sweep. */
    public int step(List<Long> selected) throws IOException {
        if (selected == null || selected.size() > 50 || selected.stream().distinct().count() != selected.size()
                || selected.stream().anyMatch(number -> number == null || number < 1))
            throw new IOException("BLOCKED: invalid historical replay chunk");
        var observedAt = clock.instant();
        var bound = new ArrayList<HistoricalDecisionEvidence>();
        for (long number : selected) {
            // EXACTLY ONE capture per proposal per cycle. The same capture feeds the
            // unchanged classifier AND the pin comparison, so there is no window in which a second
            // read could legitimize a decision the first read does not support.
            HistoricalDecisionInputs.Capture capture;
            try {
                capture = source.capture(number);
            } catch (IOException | RuntimeException unavailable) {
                log.accept("[Historical] proposal=" + number + " skipped=capture_unavailable");
                continue;
            }
            // Unchanged approved classifier, over that one capture.
            var result = HistoricalDecisionInputs.classify(capture, cutoff, observedAt);
            if (result.skipped().isPresent()) {
                var skip = result.skipped().get();
                log.accept("[Historical] proposal=" + number + " skipped=" + skip.reason());
                continue;
            }
            var rebound = bindToPin(result.evidence().orElseThrow(), capture, observedAt);
            if (rebound != null) bound.add(rebound);
        }
        var outcome = ledger.record(bound);
        for (var skip : outcome.skipped())
            log.accept("[Historical] proposal=" + skip.number() + " not_recorded=" + skip.reason());
        for (var recorded : outcome.recorded())
            log.accept("[Historical] proposal=" + recorded.number() + " attestation=" + recorded.contractId()
                    + (recorded.created() ? " recorded=new" : " recorded=existing"));
        return outcome.recorded().size();
    }
}
