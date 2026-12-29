// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Closure selection by pinned policy, over the REAL {@link ResolverLedger} and {@link Resolver}
 * with an in-process ledger double. Mocked unit tests: no ledger process and no socket, so no
 * component or end-to-end claim is made.
 */
final class HistoricalResolverClosureTest {
    private static final String OPENER = "cdf";
    private static final String PKG = "b".repeat(64);
    private static final List<String> MEMBERS = List.of("m1", "m2", "m3", "m4", "m5");
    private static final String GOVERNOR = "governor";

    private static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }
    private static ValueOuterClass.Value text(String t) { return IntakeLedger.txt(t); }
    private static ValueOuterClass.Value integer(long v) {
        return ValueOuterClass.Value.newBuilder().setInt64(v).build();
    }
    private static ValueOuterClass.Value time(Instant at) {
        return ValueOuterClass.Value.newBuilder().setTimestamp(Math.addExact(
                Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1000)).build();
    }
    private static ValueOuterClass.Value optional(ValueOuterClass.Value inner) {
        var opt = ValueOuterClass.Optional.newBuilder();
        if (inner != null) opt.setValue(inner);
        return ValueOuterClass.Value.newBuilder().setOptional(opt).build();
    }
    private static ValueOuterClass.Value variant(String constructor, ValueOuterClass.Value inner) {
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor(constructor).setValue(inner)).build();
    }
    private static ValueOuterClass.Value authority(String constructor) {
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor(constructor).setValue(ValueOuterClass.Value.newBuilder()
                        .setRecord(ValueOuterClass.Record.getDefaultInstance()))).build();
    }

    private static ValueOuterClass.Value enumeration(String constructor) {
        return ValueOuterClass.Value.newBuilder().setEnum(
                ValueOuterClass.Enum.newBuilder().setConstructor(constructor)).build();
    }
    private static ValueOuterClass.Value record(Object... pairs) {
        var record = ValueOuterClass.Record.newBuilder();
        for (int i = 0; i < pairs.length; i += 2)
            record.addFields(IntakeLedger.f((String) pairs[i], (ValueOuterClass.Value) pairs[i + 1]));
        return ServiceLedgerValues.recordValue(record);
    }

    /** In-process ledger double over the real ServiceLedgerRpc guard. */
    private static final class Ledger extends ServiceLedgerRpc {
        final Map<String, List<EventOuterClass.CreatedEvent>> acs = new HashMap<>();
        final Map<String, List<EventOuterClass.CreatedEvent>> historical = new HashMap<>();
        final List<byte[]> sent = new ArrayList<>();
        Instant clock = Instant.parse("2026-05-01T00:00:00Z");
        Ledger() { super(OPENER, PKG); }
        @Override List<EventOuterClass.CreatedEvent> active(String entity) { return acs.getOrDefault(entity, List.of()); }
        @Override List<EventOuterClass.CreatedEvent> active(String module, String entity) {
            return module.equals(HistoricalDecisionLedger.HISTORICAL_MODULE)
                    ? historical.getOrDefault(entity, List.of()) : active(entity);
        }
        @Override java.time.Instant now() { return clock; }
        @Override void submit(byte[] command) throws IOException {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
            if (!request.getCommands().getActAsList().equals(List.of(OPENER))
                    || request.getCommands().getReadAsCount() != 0)
                throw new IOException("BLOCKED: service authority differs from opener");
            sent.add(command);
        }
        @Override List<TransactionOuterClass.Transaction> history(String queryKey, long beginExclusive,
                java.util.function.Predicate<TransactionOuterClass.Transaction> keep) { return List.of(); }
    }

    private static EventOuterClass.CreatedEvent created(String cid, ValueOuterClass.Value arguments) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid)
                .setCreateArguments(arguments.getRecord()).build();
    }

    private static final Instant DECIDED = Instant.parse("2026-04-01T00:00:00Z");
    /** Sentinel meaning "bind the attestation to the round's own pinned fingerprint". */
    private static final String MATCHING = "matching";
    /** The opening-bound decider identity pinned on the round receipt. */
    private static final ResolverLedger.HistoricalIdentity IDENTITY =
            new ResolverLedger.HistoricalIdentity("decider",
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID, "credential-1");

    private static ValueOuterClass.Value identityValue(ResolverLedger.HistoricalIdentity identity) {
        return optional(record("deciderParty", party(identity.deciderParty()),
                "deciderGithubId", integer(identity.deciderGithubId()),
                "credentialCid", ServiceLedgerValues.cid(identity.credentialCid())));
    }

    /**
     * A real PROPOSAL observation, built with the production codec so the production validator is
     * satisfied by construction. The existing shared fixture is a milestone, so this mirrors it for
     * a pull request; nothing in the validator is relaxed to accommodate it.
     */
    private static SourceObservation proposalObservation() {
        return new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/184", "Proposal 184",
                SourceObservation.hash("raw\nbody"), "closed",
                Instant.parse("2026-01-01T00:00:00.123456Z"), Instant.parse("2026-01-02T00:00:00Z"),
                null, "", false, SourceObservation.hash("raw\nbody"), false);
    }

    /** Lineage of the pinned snapshot: initial v1, or a valid successor at version > 1. */
    record Lineage(long version, String previousDigest) {
        static Lineage initial() { return new Lineage(1, null); }
        static Lineage successor() { return new Lineage(4, "b".repeat(64)); }
    }

    /** Builds a round. Policy label is omitted entirely when {@code policy} is null. */
    private static Ledger round(String policy, boolean withAttestation, String attestationFingerprint,
            int yes) throws Exception {
        return round(policy, withAttestation, attestationFingerprint, yes, Lineage.initial(), IDENTITY);
    }

    private static Ledger round(String policy, boolean withAttestation, String attestationFingerprint,
            int yes, Lineage lineage, ResolverLedger.HistoricalIdentity attested) throws Exception {
        var ledger = new Ledger();
        var electorate = PrimaryRightsFixtures.electorate(MEMBERS);
        var source = proposalObservation();
        var observation = SourceCatalogueCodec.observation(source);
        // The fingerprint is the digest the production validator recomputes for THIS lineage, via
        // the versioned SourceCatalogueDigest, never SourceObservation.fingerprint()'s hardcoded
        // version-1 form. At version > 1 the two differ, which is exactly the point.
        String fingerprint = SourceCatalogueDigest.digest(observation.getRecord(),
                lineage.version(), lineage.previousDigest());
        var snapshot = record("sourceCid", ServiceLedgerValues.cid("source"), "opener", party(OPENER),
                "observation", observation, "fingerprint", text(fingerprint),
                "version", integer(lineage.version()),
                "previousDigest", lineage.previousDigest() == null
                        ? optional(null) : optional(text(lineage.previousDigest())),
                "evidenceDigest", text(source.bodySha256()),
                "pin", variant("ProposalPin", record("headCommit", text("c".repeat(40)), "files",
                        ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                                .addElements(record("path", text("proposals/concordia.md"),
                                        "status", text("added"), "blob", text("d".repeat(40)),
                                        "previousPath", text("")))).build())),
                "roundId", text("round"), "originalProposal", integer(184), "previousRound", optional(null));
        var agenda = variant("Grant", record("kind", text("proposal"),
                "url", text(source.url()), "contentVersion", text(fingerprint)));
        var rights = ValueOuterClass.GenMap.newBuilder();
        var ballots = new ArrayList<EventOuterClass.CreatedEvent>();
        var closes = ledger.clock.plusSeconds(3600);
        for (int i = 0; i < 5; i++) {
            var right = variant("RegisteredRight", ServiceLedgerValues.cid("right-" + i));
            rights.addEntries(ValueOuterClass.GenMap.Entry.newBuilder()
                    .setKey(party(MEMBERS.get(i))).setValue(right));
            ballots.add(created("ballot-" + i, record("opener", party(OPENER), "voter", party(MEMBERS.get(i)),
                    "roundId", text("round"), "actionCid", ServiceLedgerValues.cid("action"),
                    "closesAt", optional(time(closes)), "consortiumId", text("cdf"), "right", right,
                    "vote", i < yes ? variant("Voted", enumeration("Yes"))
                            : variant("Absent", ValueOuterClass.Value.getDefaultInstance()))));
        }
        ledger.acs.put("AgendaGovernor", List.of(created(GOVERNOR, record("opener", party(OPENER),
                "consortiumId", text("cdf"), "permanent", electorate))));
        ledger.acs.put("AgendaAction", List.of(created("action", record("opener", party(OPENER),
                "members", electorate, "agenda", agenda, "baseVersion", integer(0),
                "sourceSnapshot", optional(snapshot)))));
        var proposal = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("opener", party(OPENER)))
                .addFields(IntakeLedger.f("members", electorate))
                .addFields(IntakeLedger.f("roundId", text("round")))
                .addFields(IntakeLedger.f("actionCid", ServiceLedgerValues.cid("action")))
                .addFields(IntakeLedger.f("closesAt", optional(time(closes))))
                .addFields(IntakeLedger.f("sourceSnapshot", optional(snapshot)))
                .addFields(IntakeLedger.f("consortiumId", text("cdf")))
                .addFields(IntakeLedger.f("primaryRights",
                        ValueOuterClass.Value.newBuilder().setGenMap(rights).build()));
        if (policy != null) proposal.addFields(IntakeLedger.f(RoundAuthorityCodec.FIELD, authority(policy)));
        ledger.acs.put("AgendaProposal", List.of(EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("proposal").setCreateArguments(proposal).build()));
        ledger.acs.put("AgendaBallot", ballots);
        // The opening-bound decider identity lives on the ROUND RECEIPT, exactly as
        // AgendaRoundReceipt declares it (RuleVote.daml:364-370).
        ledger.acs.put("AgendaRoundReceipt", List.of(created("receipt", record(
                "opener", party(OPENER),
                "proposer", party(OPENER),
                "roundId", text("round"),
                "baseVersion", integer(0),
                RoundAuthorityCodec.FIELD, policy == null ? authority(RoundAuthorityCodec.LEDGER) : authority(policy),
                "historicalIdentity", identityValue(IDENTITY),
                "voters", electorate,
                "sourceSnapshot", optional(snapshot)))));
        if (withAttestation) {
            var evidence = HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, 184,
                    HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                    attested.deciderGithubId(), 9001L, "a".repeat(40),
                    attestationFingerprint.equals(MATCHING) ? fingerprint : attestationFingerprint);
            // A COMPLETE attestation: every field the Daml template carries, so an identity
            // mismatch is the only thing under test rather than an absent label.
            ledger.historical.put(HistoricalDecisionLedger.ATTESTATION,
                    List.of(created("attestation-184", record(
                            "opener", party(OPENER),
                            "members", electorate,
                            "deciderParty", party(attested.deciderParty()),
                            "credentialCid", ServiceLedgerValues.cid(attested.credentialCid()),
                            "evidence", wire(evidence),
                            "attestedAt", time(DECIDED)))));
        }
        return ledger;
    }

    private static ValueOuterClass.Value wire(HistoricalDecisionEvidence evidence) {
        return record("repo", text(evidence.repo()), "number", integer(evidence.number()),
                "outcome", enumeration(evidence.outcome() == HistoricalDecisionEvidence.Outcome.DECIDED_MERGED
                        ? "DecidedMerged" : "DecidedClosedUnmerged"),
                "decidedAt", time(evidence.decidedAt()),
                "deciderGithubId", integer(evidence.deciderGithubId()),
                "githubEventId", integer(evidence.githubEventId()),
                "mergeCommitSha", text(evidence.mergeCommitSha()),
                "sourceFingerprint", text(evidence.sourceFingerprint()),
                "decisionDigest", text(evidence.decisionDigest()));
    }

    private static ValueOuterClass.Record closureOf(Resolver.Candidate candidate) throws Exception {
        var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command());
        return request.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
    }

    private static ResolverLedger ledgerUnder(Ledger ledger) {
        return new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver");
    }

    @Test void anExternalRoundIsSkippedAndTheHistoricalRoundStillResolves() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var historical = ledger.acs.get("AgendaProposal").getFirst();
        var external = ValueOuterClass.Record.newBuilder();
        for (var field : historical.getCreateArguments().getFieldsList()) external.addFields(switch (field.getLabel()) {
            case "roundId" -> IntakeLedger.f("roundId", text("external"));
            case "closesAt" -> IntakeLedger.f("closesAt", optional(null));
            case RoundAuthorityCodec.FIELD -> IntakeLedger.f(RoundAuthorityCodec.FIELD, RoundAuthorityCodec.external(
                    "https://github.com/canton-foundation/canton-dev-fund/pull/184", 101, DECIDED, null));
            default -> field;
        });
        ledger.acs.put("AgendaProposal", List.of(EventOuterClass.CreatedEvent.newBuilder().setContractId("external")
                .setCreateArguments(external).build(), historical));
        var logs = new ArrayList<String>();
        var found = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver", logs::add).discover();
        assertEquals(1, found.size());
        assertEquals("proposal", IntakeLedger.field(closureOf(found.getFirst()), "proposalCid").getContractId());
        assertEquals(List.of("[Resolver] skipped round=external reason=external_authority_not_resolvable"), logs);
    }

    @Test void aHistoricalRoundSuppliesTheMatchingAttestationAndNoBallots() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var candidate = ledgerUnder(ledger).discover().getFirst();
        var argument = closureOf(candidate);
        var closure = IntakeLedger.field(argument, "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor());
        var attestation = closure.getVariant().getValue().getRecord();
        var cid = IntakeLedger.field(attestation, "attestationCid");
        assertTrue(cid.getOptional().hasValue(), "a matching attestation is supplied as Some");
        assertEquals("attestation-184", cid.getOptional().getValue().getContractId());
        assertEquals(0, IntakeLedger.field(argument, "ballotCids").getList().getElementsCount(),
                "a historical closure always takes an EMPTY ballot list");
    }

    @Test void aHistoricalRoundWithoutAttestationSuppliesNoneAndStillNoBallots() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, false, MATCHING, 0);
        var argument = closureOf(ledgerUnder(ledger).discover().getFirst());
        var closure = IntakeLedger.field(argument, "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor());
        assertFalse(IntakeLedger.field(closure.getVariant().getValue().getRecord(), "attestationCid")
                .getOptional().hasValue(), "missing evidence is None, never a ballot fallback");
        assertEquals(0, IntakeLedger.field(argument, "ballotCids").getList().getElementsCount());
    }

    @Test void anAttestationForAnotherSourceRevisionIsNotSupplied() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, "f".repeat(64), 0);
        var argument = closureOf(ledgerUnder(ledger).discover().getFirst());
        var closure = IntakeLedger.field(argument, "closure");
        assertFalse(IntakeLedger.field(closure.getVariant().getValue().getRecord(), "attestationCid")
                .getOptional().hasValue(),
                "an attestation bound to a different fingerprint must not resolve this round");
    }

    @Test void aHistoricalRoundIsSelectedEvenThoughOpeningCreatedFiveAbsentBallots() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        assertEquals(5, ledger.acs.get("AgendaBallot").size(), "the round really does carry five ballots");
        var closure = IntakeLedger.field(closureOf(ledgerUnder(ledger).discover().getFirst()), "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor(),
                "the pinned policy decides, never the ballot count");
    }

    @Test void aBallotRoundKeepsFiveSortedBallotsAndBallotClosure() throws Exception {
        var ledger = round(RoundAuthorityCodec.LEDGER, false, MATCHING, 3);
        var argument = closureOf(ledgerUnder(ledger).discover().getFirst());
        var closure = IntakeLedger.field(argument, "closure");
        assertEquals("BallotClosure", closure.getVariant().getConstructor());
        assertTrue(closure.getVariant().getValue().hasUnit(), "BallotClosure carries Unit, unchanged");
        var ballots = IntakeLedger.field(argument, "ballotCids").getList().getElementsList().stream()
                .map(ValueOuterClass.Value::getContractId).toList();
        assertEquals(5, ballots.size(), "the ballot path still submits exactly five ballots");
        assertEquals(ballots.stream().sorted().toList(), ballots, "and they stay sorted");
    }

    @Test void aRoundWithNoAuthorityLabelFailsClosed() throws Exception {
        var ledger = round(null, false, MATCHING, 3);
        assertThrows(IOException.class, () -> ledgerUnder(ledger).discover(),
                "an absent authority never defaults to the ledger count");
    }

    @Test void anUnknownPolicyFailsClosed() throws Exception {
        var ledger = round("SomethingElseV9", false, MATCHING, 3);
        var failure = assertThrows(IOException.class, () -> ledgerUnder(ledger).discover());
        assertEquals("BLOCKED: unknown pinned round authority", failure.getMessage());
    }

    @Test void anExternalAuthorityYieldsNoResolutionUntilItHasAClosure() throws Exception {
        var ledger = round(RoundAuthorityCodec.EXTERNAL, false, MATCHING, 3);
        assertTrue(ledgerUnder(ledger).discover().isEmpty());
        assertTrue(ledger.sent.isEmpty());
    }

    @Test void ambiguousAttestationsForTheSameRoundFailClosed() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var existing = ledger.historical.get(HistoricalDecisionLedger.ATTESTATION);
        var duplicate = existing.getFirst().toBuilder().setContractId("attestation-dup").build();
        ledger.historical.put(HistoricalDecisionLedger.ATTESTATION, List.of(existing.getFirst(), duplicate));
        assertEquals("BLOCKED: ambiguous historical attestation",
                assertThrows(IOException.class, () -> ledgerUnder(ledger).discover()).getMessage());
    }

    private static ValueOuterClass.Value attestationCid(Ledger ledger) throws Exception {
        var closure = IntakeLedger.field(closureOf(ledgerUnder(ledger).discover().getFirst()), "closure");
        return IntakeLedger.field(closure.getVariant().getValue().getRecord(), "attestationCid");
    }

    @Test void allThreeOpeningBoundIdentityFieldsMatchingSuppliesTheAttestation() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0, Lineage.initial(), IDENTITY);
        var cid = attestationCid(ledger);
        assertTrue(cid.getOptional().hasValue(),
                "a complete attestation matching deciderParty, deciderGithubId and credentialCid is supplied");
        assertEquals("attestation-184", cid.getOptional().getValue().getContractId());
    }

    @Test void aDifferentDeciderPartyWithholdsTheAttestation() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0, Lineage.initial(),
                new ResolverLedger.HistoricalIdentity("other-decider",
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, "credential-1"));
        assertFalse(attestationCid(ledger).getOptional().hasValue(),
                "RuleVote.daml:566 would refuse this attestation, so it must never be supplied");
    }

    @Test void aDifferentDeciderGithubIdWithholdsTheAttestation() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0, Lineage.initial(),
                new ResolverLedger.HistoricalIdentity("decider", 999_999L, "credential-1"));
        assertFalse(attestationCid(ledger).getOptional().hasValue(),
                "RuleVote.daml:567 compares evidence.deciderGithubId to the pinned identity");
    }

    @Test void aDifferentCredentialCidWithholdsTheAttestation() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0, Lineage.initial(),
                new ResolverLedger.HistoricalIdentity("decider",
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, "credential-other"));
        assertFalse(attestationCid(ledger).getOptional().hasValue(),
                "RuleVote.daml:568 compares attestation.credentialCid to the pinned identity");
    }

    @Test void aMissingPinnedIdentityFailsClosedAndNeverDowngradesToBallots() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var receipt = ledger.acs.get("AgendaRoundReceipt").getFirst();
        var fields = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < fields.getFieldsCount(); i++)
            if (fields.getFields(i).getLabel().equals("historicalIdentity"))
                fields.setFields(i, IntakeLedger.f("historicalIdentity", optional(null)));
        ledger.acs.put("AgendaRoundReceipt",
                List.of(receipt.toBuilder().setCreateArguments(fields).build()));
        assertEquals("BLOCKED: historical round has no pinned decider identity",
                assertThrows(IOException.class, () -> ledgerUnder(ledger).discover()).getMessage(),
                "an unpinned identity is a broken round, not an absent-evidence round");
    }

    @Test void aMissingReceiptForAHistoricalRoundFailsClosed() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        ledger.acs.put("AgendaRoundReceipt", List.of());
        assertEquals("BLOCKED: historical round receipt missing or ambiguous",
                assertThrows(IOException.class, () -> ledgerUnder(ledger).discover()).getMessage());
    }

    @Test void aMalformedPinnedIdentityFailsClosed() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var receipt = ledger.acs.get("AgendaRoundReceipt").getFirst();
        var fields = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < fields.getFieldsCount(); i++)
            if (fields.getFields(i).getLabel().equals("historicalIdentity"))
                fields.setFields(i, IntakeLedger.f("historicalIdentity",
                        identityValue(new ResolverLedger.HistoricalIdentity("decider", 0L, "credential-1"))));
        ledger.acs.put("AgendaRoundReceipt",
                List.of(receipt.toBuilder().setCreateArguments(fields).build()));
        assertEquals("BLOCKED: invalid pinned decider identity",
                assertThrows(IOException.class, () -> ledgerUnder(ledger).discover()).getMessage());
    }

    @Test void aNonInitialLineageSuppliesTheAttestationBoundToTheVersionedFingerprint() throws Exception {
        var lineage = Lineage.successor();
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0, lineage, IDENTITY);
        var cid = attestationCid(ledger);
        assertTrue(cid.getOptional().hasValue(),
                "a successor snapshot at version > 1 must still resolve on its own pinned fingerprint");

        // The versioned fingerprint genuinely differs from the hardcoded version-1 form, so this
        // case could not pass by accident if the resolver bound to the v1 digest.
        var observation = SourceCatalogueCodec.observation(proposalObservation());
        String versioned = SourceCatalogueDigest.digest(observation.getRecord(),
                lineage.version(), lineage.previousDigest());
        assertNotEquals(proposalObservation().fingerprint(), versioned,
                "version 4 with a predecessor must not digest to the version-1 value");
        assertEquals(versioned, SourceCatalogueDigest.digest(observation.getRecord(),
                lineage.version(), lineage.previousDigest()), "and the digest is deterministic");
    }

    /**
     * Grounded negative result: an "alternative valid verification value" fixture is NOT
     * constructible in production snapshot shape. {@code Verification} does have a second Daml
     * constructor, {@code ContentDigestChecked}, and SourceCatalogueDigest would map it to the
     * {@code content_digest_checked} token, but ServiceSourceSnapshot.validate calls the strict
     * SourceCatalogueCodec.observation decode, which refuses any verification other than
     * ObservedUnverified. So the only reachable non-initial-fingerprint axis is version > 1 with a
     * predecessor digest, which the lineage tests above cover.
     */
    @Test void anAlternativeVerificationConstructorIsRefusedBySnapshotValidation() throws Exception {
        var observation = SourceCatalogueCodec.observation(proposalObservation()).getRecord().toBuilder();
        for (int i = 0; i < observation.getFieldsCount(); i++)
            if (observation.getFields(i).getLabel().equals("verification"))
                observation.setFields(i, IntakeLedger.f("verification",
                        enumeration("ContentDigestChecked")));
        // The digest helper would accept it and emit the other token...
        assertNotEquals(SourceCatalogueDigest.digest(observation.build(), 1, null),
                proposalObservation().fingerprint(),
                "content_digest_checked is a different preimage from observed_unverified");
        // ...but the strict decode used by snapshot validation refuses it outright.
        assertEquals("invalid v2 source observation record",
                assertThrows(IOException.class,
                        () -> SourceCatalogueCodec.observation(observation.build())).getMessage(),
                "a non-ObservedUnverified observation cannot appear in a valid pinned snapshot");
    }

    @Test void aVersionOneFingerprintIsWithheldFromANonInitialRound() throws Exception {
        // The attestation carries the version-1 digest while the round pins the version-4 one.
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, proposalObservation().fingerprint(), 0,
                Lineage.successor(), IDENTITY);
        assertFalse(attestationCid(ledger).getOptional().hasValue(),
                "an attestation bound to the initial fingerprint must not resolve a successor round");
    }

    @Test void resolverStepRefusesANonUndecidedVerdictForMissingEvidence() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, false, MATCHING, 0);
        var transport = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver");
        var journal = Files.createTempDirectory(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "slice6-resolver");
        var candidates = transport.discover();
        // A historical round with no evidence must resolve to Undecided; a Decided verdict here is
        // a broken coupling to RuleVote.daml:544-546, not an outcome to narrate.
        var lying = new Resolver.Transport() {
            @Override public List<Resolver.Candidate> discover() { return candidates; }
            @Override public Instant now() { return ledger.clock; }
            @Override public Resolver.Resolution reconcile(Resolver.Candidate candidate) {
                return new Resolver.Resolution("DecidedYes", List.of(), "proof:1");
            }
            @Override public void submit(Resolver.Candidate candidate) { }
            @Override public String roundId(Resolver.Candidate candidate) { return "round"; }
        };
        var failure = assertThrows(IOException.class, () -> new Resolver(lying, journal, line -> { }).step());
        assertEquals("BLOCKED: missing historical evidence returned verdict DecidedYes", failure.getMessage());
    }

    @Test void resolverStepRefusesAnExecutionForMissingEvidence() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, false, MATCHING, 0);
        var candidates = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver").discover();
        var journal = Files.createTempDirectory(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "slice6-resolver");
        var lying = new Resolver.Transport() {
            @Override public List<Resolver.Candidate> discover() { return candidates; }
            @Override public Instant now() { return ledger.clock; }
            @Override public Resolver.Resolution reconcile(Resolver.Candidate candidate) {
                return new Resolver.Resolution("Undecided", List.of("execution-1"), "proof:1");
            }
            @Override public void submit(Resolver.Candidate candidate) { }
            @Override public String roundId(Resolver.Candidate candidate) { return "round"; }
        };
        var failure = assertThrows(IOException.class, () -> new Resolver(lying, journal, line -> { }).step());
        assertEquals("BLOCKED: missing historical evidence returned execution", failure.getMessage());
    }

    @Test void resolverNarratesRejectionForAnUndecidedHistoricalRound() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, false, MATCHING, 0);
        var candidates = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver").discover();
        var journal = Files.createTempDirectory(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "slice6-resolver");
        var lines = new ArrayList<String>();
        var honest = new Resolver.Transport() {
            @Override public List<Resolver.Candidate> discover() { return candidates; }
            @Override public Instant now() { return ledger.clock; }
            @Override public Resolver.Resolution reconcile(Resolver.Candidate candidate) {
                return new Resolver.Resolution("Undecided", List.of(), "proof:1");
            }
            @Override public void submit(Resolver.Candidate candidate) { }
            @Override public String roundId(Resolver.Candidate candidate) { return "round"; }
        };
        assertEquals(1, new Resolver(honest, journal, lines::add).step());
        assertTrue(lines.stream().anyMatch(l -> l.contains("REJECTED")
                        && l.contains("no recorded evidence supplied")),
                () -> "expected the REJECTED narration, got " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.contains("outcome=Undecided")));
    }

    private static final class Recording implements Resolver.Transport {
        final List<Resolver.Candidate> candidates;
        final Instant now;
        final List<Resolver.Candidate> submitted = new ArrayList<>();
        Recording(List<Resolver.Candidate> candidates, Instant now) { this.candidates = candidates; this.now = now; }
        @Override public List<Resolver.Candidate> discover() { return candidates; }
        @Override public Instant now() { return now; }
        @Override public Resolver.Resolution reconcile(Resolver.Candidate candidate) {
            return submitted.isEmpty() ? null : new Resolver.Resolution("DecidedYes", List.of(), "proof:1");
        }
        @Override public void submit(Resolver.Candidate candidate) { submitted.add(candidate); }
        @Override public String roundId(Resolver.Candidate candidate) { return "round"; }
    }

    private static java.nio.file.Path journal() throws IOException {
        return Files.createTempDirectory(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "resolver-early");
    }

    @Test void anAttestedHistoricalRoundResolvesBeforeClosesAtWithNoBallotsAndItsAttestation() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, MATCHING, 0);
        var candidate = ledgerUnder(ledger).discover().getFirst();
        assertTrue(ledger.clock.isBefore(candidate.closesAt()));
        assertTrue(Resolver.ready(candidate, ledger.clock));
        var transport = new Recording(List.of(candidate), ledger.clock);
        assertEquals(1, new Resolver(transport, journal(), line -> { }).step());
        assertEquals(1, transport.submitted.size());
        var argument = closureOf(transport.submitted.getFirst());
        assertEquals(0, IntakeLedger.field(argument, "ballotCids").getList().getElementsCount());
        var closure = IntakeLedger.field(argument, "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor());
        assertEquals("attestation-184", IntakeLedger.field(closure.getVariant().getValue().getRecord(),
                "attestationCid").getOptional().getValue().getContractId());
    }

    @Test void anUnattestedHistoricalRoundWaitsForClosesAt() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, false, MATCHING, 0);
        var candidate = ledgerUnder(ledger).discover().getFirst();
        assertFalse(Resolver.ready(candidate, ledger.clock));
        assertFalse(Resolver.ready(candidate, candidate.closesAt().minusNanos(1000)));
        var transport = new Recording(List.of(candidate), ledger.clock);
        assertEquals(0, new Resolver(transport, journal(), line -> { }).step());
        assertTrue(transport.submitted.isEmpty());
        assertTrue(Resolver.ready(candidate, candidate.closesAt()));
    }

    @Test void aMismatchedAttestationDoesNotMakeAHistoricalRoundReadyEarly() throws Exception {
        var ledger = round(RoundAuthorityCodec.ATTESTED, true, "f".repeat(64), 0);
        var candidate = ledgerUnder(ledger).discover().getFirst();
        assertFalse(Resolver.ready(candidate, ledger.clock));
        assertTrue(Resolver.ready(candidate, candidate.closesAt()));
    }

    @Test void anOpaqueCommandFollowsTheBallotRuleButStepStillFails() throws Exception {
        var closes = Instant.parse("2026-12-01T00:00:00Z");
        for (int yes = 0; yes <= 5; yes++) {
            var candidate = new Resolver.Candidate("proposal", GOVERNOR, OPENER, yes, closes, new byte[]{1});
            assertEquals(yes >= 3, Resolver.ready(candidate, closes.minusSeconds(1)));
            assertTrue(Resolver.ready(candidate, closes));
        }
        var candidate = new Resolver.Candidate("proposal", GOVERNOR, OPENER, 3, closes, new byte[]{1});
        var transport = new Recording(List.of(candidate), closes);
        assertThrows(IOException.class, () -> new Resolver(transport, journal(), line -> { }).step());
        assertTrue(transport.submitted.isEmpty());
    }

    @Test void ballotRoundReadinessStillNeedsThreeYesOrClosesAt() throws Exception {
        for (String policy : java.util.List.of(RoundAuthorityCodec.LEDGER)) {
            for (int yes = 0; yes <= 5; yes++) {
                var ledger = round(policy, true, MATCHING, yes);
                var candidate = ledgerUnder(ledger).discover().getFirst();
                assertEquals("BallotClosure", IntakeLedger.field(closureOf(candidate), "closure").getVariant().getConstructor());
                assertEquals(yes >= 3, Resolver.ready(candidate, ledger.clock));
                assertEquals(yes >= 3, Resolver.ready(candidate, candidate.closesAt().minusNanos(1000)));
                assertTrue(Resolver.ready(candidate, candidate.closesAt()));
            }
        }
    }
}
