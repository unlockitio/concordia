// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Sociable unit test of the REAL production replay path, with no fake pin supplier.
 *
 * <p>It wires the production {@link HistoricalDecisionReplay#ledgerPins} against an in-process
 * ledger double holding a valid successor {@code AgendaRoundReceipt}, captures and classifies real
 * JSON through the unchanged classifier, records through the existing opener-only
 * {@link ServiceLedgerRpc} guard, then exposes the ACTUALLY CREATED attestation to the REAL
 * {@link ResolverLedger} and asserts the closure it builds.
 *
 * <p>Honest tier: this is a tier-1 sociable UNIT test. Real production classes collaborate
 * in-process, but the ledger boundary is a double, so it is NOT a component test and proves nothing
 * about a live Canton ledger. No socket, no HTTP client, no ledger process.
 */
final class HistoricalReplayProductionPathTest {
    private static final String OPENER = "cdf";
    private static final String PKG = "b".repeat(64);
    private static final String GOVERNOR = "governor";
    private static final String AUTH = "authorization-1";
    private static final String DECIDER = "decider";
    private static final String CREDENTIAL = "credential-1";
    private static final List<String> MEMBERS = List.of("m1", "m2", "m3", "m4", "m5");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-05-01T00:00:00Z"), ZoneOffset.UTC);
    private static final long VERSION = 4;
    private static final String PREVIOUS = "b".repeat(64);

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
    private static ValueOuterClass.Value variant(String c, ValueOuterClass.Value inner) {
        return ValueOuterClass.Value.newBuilder().setVariant(
                ValueOuterClass.Variant.newBuilder().setConstructor(c).setValue(inner)).build();
    }
    private static ValueOuterClass.Value enumeration(String c) {
        return ValueOuterClass.Value.newBuilder().setEnum(
                ValueOuterClass.Enum.newBuilder().setConstructor(c)).build();
    }
    private static ValueOuterClass.Value record(Object... pairs) {
        var r = ValueOuterClass.Record.newBuilder();
        for (int i = 0; i < pairs.length; i += 2)
            r.addFields(IntakeLedger.f((String) pairs[i], (ValueOuterClass.Value) pairs[i + 1]));
        return ServiceLedgerValues.recordValue(r);
    }
    private static EventOuterClass.CreatedEvent created(String cid, ValueOuterClass.Value args) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid)
                .setCreateArguments(args.getRecord()).addSignatories(OPENER)
                .addWitnessParties(OPENER).build();
    }

    /**
     * In-process ledger double over the real ServiceLedgerRpc. Submitting
     * RecordHistoricalDecision actually CREATES the attestation, so the resolver later reads the
     * contract this run produced rather than a hand-written fixture.
     */
    private static final class Ledger extends ServiceLedgerRpc {
        final Map<String, List<EventOuterClass.CreatedEvent>> acs = new HashMap<>();
        final List<EventOuterClass.CreatedEvent> attestations = new ArrayList<>();
        final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();
        int created;
        Ledger() { super(OPENER, PKG); }

        @Override List<EventOuterClass.CreatedEvent> active(String entity) {
            return acs.getOrDefault(entity, List.of());
        }
        @Override List<EventOuterClass.CreatedEvent> active(String module, String entity) {
            if (module.equals(HistoricalDecisionLedger.HISTORICAL_MODULE)
                    && entity.equals(HistoricalDecisionLedger.ATTESTATION))
                return List.copyOf(attestations);
            return active(entity);
        }
        @Override java.time.Instant now() { return CLOCK.instant(); }
        @Override List<TransactionOuterClass.Transaction> history() { return List.of(); }

        @Override void submit(byte[] command) throws IOException {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
            // The real opener-only guard, not bypassed.
            if (!request.getCommands().getActAsList().equals(List.of(OPENER))
                    || request.getCommands().getReadAsCount() != 0)
                throw new IOException("BLOCKED: service authority differs from opener");
            sent.add(request);
            var exercise = request.getCommands().getCommands(0).getExercise();
            if (!exercise.getChoice().equals("RecordHistoricalDecision")) return;
            var argument = exercise.getChoiceArgument().getRecord();
            var evidence = IntakeLedger.field(argument, "evidence").getRecord();
            // Model the Daml choice: create the attestation the replay just authorized.
            attestations.add(created("attestation-" + (++created), record(
                    "opener", party(OPENER),
                    "members", IntakeLedger.field(argument, "members"),
                    "deciderParty", party(DECIDER),
                    "credentialCid", ServiceLedgerValues.cid(CREDENTIAL),
                    "evidence", ServiceLedgerValues.recordValue(evidence.toBuilder()),
                    "attestedAt", time(CLOCK.instant()))));
        }
    }

    /** The observation the captured JSON parses to, so capture and pin agree by construction. */
    private static SourceObservation capturedObservation() throws Exception {
        return SourceObservation.parse(HistoricalDecisionLedgerTest.mergedCapture(184).proposal(),
                true, CLOCK.instant());
    }

    /** A valid successor round: receipt + proposal + action, pinned at version 4. */
    private static Ledger successorRound() throws Exception {
        var ledger = new Ledger();
        var observation = capturedObservation();
        var encoded = SourceCatalogueCodec.observation(observation);
        String fingerprint = SourceCatalogueDigest.digest(encoded.getRecord(), VERSION, PREVIOUS);
        var snapshot = record("sourceCid", ServiceLedgerValues.cid("source"),
                "opener", party(OPENER), "observation", encoded,
                "fingerprint", text(fingerprint), "version", integer(VERSION),
                "previousDigest", optional(text(PREVIOUS)),
                "evidenceDigest", text(observation.bodySha256()),
                "pin", variant("ProposalPin", record("headCommit", text("c".repeat(40)), "files",
                        ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                                .addElements(record("path", text("proposals/concordia.md"),
                                        "status", text("added"), "blob", text("d".repeat(40)),
                                        "previousPath", text("")))).build())),
                "roundId", text("round"), "originalProposal", integer(184),
                "previousRound", optional(null));
        var agenda = variant("Grant", record("kind", text("proposal"),
                "url", text(observation.url()), "contentVersion", text(fingerprint)));
        var electorate = PrimaryRightsFixtures.electorate(MEMBERS);
        var closes = CLOCK.instant().plusSeconds(3600);
        var rights = ValueOuterClass.GenMap.newBuilder();
        var ballots = new ArrayList<EventOuterClass.CreatedEvent>();
        for (int i = 0; i < 5; i++) {
            var right = variant("RegisteredRight", ServiceLedgerValues.cid("right-" + i));
            rights.addEntries(ValueOuterClass.GenMap.Entry.newBuilder()
                    .setKey(party(MEMBERS.get(i))).setValue(right));
            ballots.add(created("ballot-" + i, record("opener", party(OPENER),
                    "voter", party(MEMBERS.get(i)), "roundId", text("round"),
                    "actionCid", ServiceLedgerValues.cid("action"), "closesAt", time(closes),
                    "consortiumId", text("cdf"), "right", right,
                    "vote", variant("Absent", ValueOuterClass.Value.getDefaultInstance()))));
        }
        ledger.acs.put("AgendaGovernor", List.of(created(GOVERNOR, record("opener", party(OPENER),
                "consortiumId", text("cdf"), "permanent", electorate))));
        ledger.acs.put("AgendaAction", List.of(created("action", record("opener", party(OPENER),
                "members", electorate, "agenda", agenda, "baseVersion", integer(0),
                "sourceSnapshot", optional(snapshot)))));
        ledger.acs.put("AgendaProposal", List.of(created("proposal", record(
                "opener", party(OPENER), "members", electorate, "roundId", text("round"),
                "actionCid", ServiceLedgerValues.cid("action"), "closesAt", time(closes),
                "sourceSnapshot", optional(snapshot), "consortiumId", text("cdf"),
                "primaryRights", ValueOuterClass.Value.newBuilder().setGenMap(rights).build(),
                "policy", enumeration("HistoricalDeciderV1")))));
        ledger.acs.put("AgendaBallot", ballots);
        // Every field AgendaRoundReceipt declares (RuleVote.daml:364-370), including agenda and
        // actionCid, so the production supplier reads a realistic receipt.
        ledger.acs.put("AgendaRoundReceipt", List.of(created("receipt", record(
                "opener", party(OPENER), "proposer", party(OPENER), "roundId", text("round"),
                "baseVersion", integer(0), "agenda", agenda,
                "actionCid", ServiceLedgerValues.cid("action"),
                "policy", enumeration("HistoricalDeciderV1"),
                "historicalIdentity", optional(record("deciderParty", party(DECIDER),
                        "deciderGithubId", integer(HistoricalDecisionInputs.DECIDER_GITHUB_ID),
                        "credentialCid", ServiceLedgerValues.cid(CREDENTIAL))),
                "voters", electorate, "sourceSnapshot", optional(snapshot)))));
        return ledger;
    }

    private static HistoricalDecisionReplay replay(Ledger ledger, List<String> lines) {
        var adapter = new HistoricalDecisionLedger(ledger, OPENER, PKG, AUTH, OPENER,
                Set.copyOf(MEMBERS));
        // The PRODUCTION pin supplier, reading the ledger. No fake Pins.
        return new HistoricalDecisionReplay(n -> HistoricalDecisionLedgerTest.mergedCapture(n),
                adapter, HistoricalDecisionReplay.ledgerPins(ledger, OPENER), List.of(184L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);
    }

    @Test void cohortAttestorRecordsAndRestartUsesDurableAttestation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var ledger = successorRound();
        var governorEvent = ledger.acs.get("AgendaGovernor").getFirst();
        ledger.acs.put("AgendaGovernor",List.of(governorEvent.toBuilder().setCreateArguments(governorEvent.getCreateArguments()
                .toBuilder().addFields(IntakeLedger.f("alternates",PrimaryRightsFixtures.electorate(List.of())))).build()));
        var pin = HistoricalDecisionReplay.ledgerPins(ledger, OPENER).pin(184);
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, GOVERNOR, OPENER,
                PKG, PKG, "proposals", 0, 50, "ALL");
        var checkpoint = new CatalogueGenerationView.Checkpoint("cp", 1, "d".repeat(64), false, true);
        var cohort = CatalogueGenerationView.capture(new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() { return checkpoint; }
            public CatalogueGenerationView.Page page(String token, int limit) {
                return new CatalogueGenerationView.Page(List.of(new CatalogueGenerationView.Source(184, "source", pin.fingerprint())), "");
            }
        }, 1).orElseThrow();
        var manifest = CatalogueCohortManifest.create(context, cohort);
        CatalogueCohortManifest.persist(root.resolve("shared-historical-cohort"), manifest);
        manifest = CatalogueCohortManifest.read(root.resolve("shared-historical-cohort"), context);
        var identity = new HistoricalOpeningConfig(DECIDER, CREDENTIAL, HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var progress = root.resolve("historical.progress");
        for (int run = 0; run < 2; run++) {
            try (var worker = new HistoricalAttestorWorker(progress, manifest, source -> true,
                    replay(ledger, new ArrayList<>()),
                    source -> HistoricalAttestorCli.historicalProof(ledger, source, OPENER, identity), null)) {
                worker.step(50);
            }
        }
        assertEquals(1, ledger.sent.size());
        assertEquals(1, ledger.attestations.size());
        var resolver = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "resolver");
        var command = CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(
                resolver.discover().getFirst().command());
        var closure = IntakeLedger.field(command.getCommands().getCommands(0).getExercise()
                .getChoiceArgument().getRecord(), "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor());
        assertEquals(ledger.attestations.getFirst().getContractId(), IntakeLedger.field(
                closure.getVariant().getValue().getRecord(), "attestationCid").getOptional().getValue().getContractId());
    }

    @Test void actualAttestorCliCreatesAttestationThroughProductionReplay(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var ledger = successorRound();
        var governorEvent = ledger.acs.get("AgendaGovernor").getFirst();
        ledger.acs.put("AgendaGovernor",List.of(governorEvent.toBuilder().setCreateArguments(governorEvent.getCreateArguments()
                .toBuilder().addFields(IntakeLedger.f("alternates",PrimaryRightsFixtures.electorate(List.of())))).build()));
        var pin = HistoricalDecisionReplay.ledgerPins(ledger, OPENER).pin(184);
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO,GOVERNOR,OPENER,PKG,PKG,"proposals",0,50,"ALL");
        var manifest = CatalogueCohortManifest.create(context,new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp",1,"d".repeat(64),false,true),List.of(new CatalogueGenerationView.Source(184,"source",pin.fingerprint()))));
        var file = root.resolve("cohort");
        CatalogueCohortManifest.persist(file,manifest);
        var server = new SourceCatalogueLedgerTest.Server() {
            public java.util.Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(StateServiceOuterClass.GetActiveContractsRequest request) {
                assertEquals(Set.of(OPENER),request.getEventFormat().getFiltersByPartyMap().keySet());
                return active.stream().map(event->StateServiceOuterClass.GetActiveContractsResponse.newBuilder().setActiveContract(
                        StateServiceOuterClass.ActiveContract.newBuilder().setCreatedEvent(event)).build()).iterator();
            }
        };
        var observation = SourceCatalogueCodec.observation(pin.observation());
        server.active.add(EventOuterClass.CreatedEvent.newBuilder().setContractId("source")
                .setTemplateId(IntakeLedger.id(PKG,SourceOpenerLedger.CREDENTIAL,"SourceObservationCredential"))
                .addSignatories(OPENER).addWitnessParties(OPENER).setCreateArguments(record("opener",party(OPENER),"repo",text(SourceEvidenceCollector.REPO),
                        "observation",observation,"version",integer(pin.version()),"fingerprint",text(pin.fingerprint()),"previousDigest",optional(text(pin.previousDigest()))).getRecord()).build());
        String[] args = {"--cohort","6865",OPENER,PKG,PKG,GOVERNOR,"user",root.toRealPath().toString(),file.toString(),"proposals","0","50","ALL"};
        var env = Map.of(HistoricalOpeningConfig.ENABLED,"true",HistoricalOpeningConfig.DECIDER_PARTY,DECIDER,
                HistoricalOpeningConfig.CREDENTIAL_CID,CREDENTIAL,HistoricalDecisionReplay.ENABLED,"true",
                HistoricalDecisionReplay.AUTHORIZATION_CID,AUTH,HistoricalDecisionReplay.DELEGATE,OPENER,"INTAKE_LIFECYCLE","batch");
        HistoricalAttestorCli.run(args,env,new HistoricalAttestorCli.Connections() {
            public Clock clock() { return CLOCK; }
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,java.nio.file.Path j) {
                return new SourceCatalogueLedger(o,d,i,u,j,server);
            }
            public ServiceLedgerRpc service(WorkerRoleFactory factory,int p,String o,String i) { return ledger; }
            public SourceEvidenceCollector collector(Map<String,String> environment,Clock clock) {
                return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
                    var capture = HistoricalDecisionLedgerTest.mergedCapture(184);
                    String body = uri.getPath().endsWith("events") ? capture.events().toString()
                            : uri.getPath().endsWith("comments") ? "[]" : capture.proposal().toString();
                    return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
                },CLOCK));
            }
        });
        assertEquals(1,ledger.sent.size());
        assertEquals(1,ledger.attestations.size());
    }

    @Test void productionPinsRecordASuccessorDecisionThatTheRealResolverThenSelects() throws Exception {
        var ledger = successorRound();
        var lines = new ArrayList<String>();

        assertEquals(1, replay(ledger, lines).step(),
                "the production pin supplier must select the successor round and record it");
        assertEquals(1, ledger.sent.size(), "exactly one RecordHistoricalDecision submission");
        assertEquals(1, ledger.attestations.size(), "and the attestation was actually created");

        // The recorded evidence is bound to the round's validated version-4 pin.
        var wire = IntakeLedger.field(ledger.sent.getFirst().getCommands().getCommands(0)
                .getExercise().getChoiceArgument().getRecord(), "evidence").getRecord();
        var observation = capturedObservation();
        String pinned = SourceCatalogueDigest.digest(
                SourceCatalogueCodec.observation(observation).getRecord(), VERSION, PREVIOUS);
        assertEquals(pinned, IntakeLedger.text(wire, "sourceFingerprint"));
        assertNotEquals(observation.fingerprint(), IntakeLedger.text(wire, "sourceFingerprint"),
                "and NOT the classifier's version-1 value");
        var decoded = HistoricalDecisionLedger.decode(wire);
        assertEquals(HistoricalDecisionCanonical.decisionDigestOf(decoded),
                IntakeLedger.text(wire, "decisionDigest"), "the digest is recomputed and binds");

        // Now the REAL ResolverLedger, over the attestation this run actually created.
        var resolver = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, "user-resolver");
        var candidate = resolver.discover().getFirst();
        var argument = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command())
                .getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
        var closure = IntakeLedger.field(argument, "closure");
        assertEquals("HistoricalClosure", closure.getVariant().getConstructor());
        var attestationCid = IntakeLedger.field(closure.getVariant().getValue().getRecord(),
                "attestationCid");
        assertTrue(attestationCid.getOptional().hasValue(),
                "the resolver must supply the attestation this replay created");
        assertEquals(ledger.attestations.getFirst().getContractId(),
                attestationCid.getOptional().getValue().getContractId(),
                "and it must be that exact contract id");
        assertEquals(0, IntakeLedger.field(argument, "ballotCids").getList().getElementsCount(),
                "a historical closure carries EMPTY ballot cids");
    }

    /**
     * A round pinning a DIFFERENT proposal must not supply this proposal's pin. Without the
     * proposal-number filter the supplier would bind an unrelated round's snapshot, so this is the
     * case that makes the selection itself load-bearing.
     */
    @Test void aRoundPinningAnotherProposalDoesNotSupplyThisPin() throws Exception {
        var ledger = successorRound();
        var ours = ledger.acs.get("AgendaRoundReceipt").getFirst();

        // A second, equally valid receipt for proposal 190, pinned at version 1.
        var otherSource = new SourceObservation(190, SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/190", "Proposal 190",
                SourceObservation.hash("other\nbody"), "closed",
                Instant.parse("2026-01-01T00:00:00.123456Z"), Instant.parse("2026-01-02T00:00:00Z"),
                null, "", false, SourceObservation.hash("other\nbody"), false);
        var otherEncoded = SourceCatalogueCodec.observation(otherSource);
        String otherFingerprint = SourceCatalogueDigest.digest(otherEncoded.getRecord(), 1, null);
        var otherSnapshot = record("sourceCid", ServiceLedgerValues.cid("source-190"),
                "opener", party(OPENER), "observation", otherEncoded,
                "fingerprint", text(otherFingerprint), "version", integer(1),
                "previousDigest", optional(null),
                "evidenceDigest", text(otherSource.bodySha256()),
                "pin", variant("ProposalPin", record("headCommit", text("e".repeat(40)), "files",
                        ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                                .addElements(record("path", text("proposals/other.md"),
                                        "status", text("added"), "blob", text("f".repeat(40)),
                                        "previousPath", text("")))).build())),
                "roundId", text("round-190"), "originalProposal", integer(190),
                "previousRound", optional(null));
        var otherAgenda = variant("Grant", record("kind", text("proposal"),
                "url", text(otherSource.url()), "contentVersion", text(otherFingerprint)));
        var otherReceipt = created("receipt-190", record(
                "opener", party(OPENER), "proposer", party(OPENER), "roundId", text("round-190"),
                "baseVersion", integer(0), "agenda", otherAgenda,
                "actionCid", ServiceLedgerValues.cid("action-190"),
                "policy", enumeration("HistoricalDeciderV1"),
                "historicalIdentity", optional(record("deciderParty", party(DECIDER),
                        "deciderGithubId", integer(HistoricalDecisionInputs.DECIDER_GITHUB_ID),
                        "credentialCid", ServiceLedgerValues.cid(CREDENTIAL))),
                "voters", PrimaryRightsFixtures.electorate(MEMBERS),
                "sourceSnapshot", optional(otherSnapshot)));
        // The unrelated receipt comes FIRST, so an unfiltered scan would pick it up.
        ledger.acs.put("AgendaRoundReceipt", List.of(otherReceipt, ours));

        var lines = new ArrayList<String>();
        assertEquals(1, replay(ledger, lines).step(),
                "our proposal still resolves against ITS OWN round, not the other one");
        var wire = IntakeLedger.field(ledger.sent.getFirst().getCommands().getCommands(0)
                .getExercise().getChoiceArgument().getRecord(), "evidence").getRecord();
        assertEquals(184L, IntakeLedger.number(wire, "number"));
        String pinned = SourceCatalogueDigest.digest(
                SourceCatalogueCodec.observation(capturedObservation()).getRecord(), VERSION, PREVIOUS);
        assertEquals(pinned, IntakeLedger.text(wire, "sourceFingerprint"),
                "bound to proposal 184's version-4 pin, never proposal 190's");
        assertNotEquals(otherFingerprint, IntakeLedger.text(wire, "sourceFingerprint"),
                "the unrelated round's fingerprint must never be attested here");
    }

    @Test void theProductionPinSupplierWithholdsWhenNoReceiptPinsTheProposal() throws Exception {
        var ledger = successorRound();
        ledger.acs.put("AgendaRoundReceipt", List.of());
        var lines = new ArrayList<String>();
        assertEquals(0, replay(ledger, lines).step());
        assertTrue(ledger.sent.isEmpty(), "nothing is recorded without an authoritative pin");
        assertTrue(lines.contains("[Historical] proposal=184 withheld=no_pinned_round"),
                () -> "expected the no-pin withhold, got " + lines);
    }

    @Test void theProductionPinSupplierFailsClosedOnAnAmbiguousPin() throws Exception {
        var ledger = successorRound();
        var receipt = ledger.acs.get("AgendaRoundReceipt").getFirst();
        ledger.acs.put("AgendaRoundReceipt", List.of(receipt,
                receipt.toBuilder().setContractId("receipt-duplicate").build()));
        var failure = assertThrows(IOException.class, () -> replay(ledger, new ArrayList<>()).step());
        assertEquals("BLOCKED: ambiguous pinned round for historical proposal 184",
                failure.getMessage(), "two pinning rounds is ambiguity, not a pin");
        assertTrue(ledger.sent.isEmpty());
    }

    @Test void theProductionPinSupplierRejectsAnInvalidSnapshot() throws Exception {
        var ledger = successorRound();
        var receipt = ledger.acs.get("AgendaRoundReceipt").getFirst();
        var fields = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < fields.getFieldsCount(); i++)
            if (fields.getFields(i).getLabel().equals("sourceSnapshot")) {
                var snapshot = fields.getFields(i).getValue().getOptional().getValue()
                        .getRecord().toBuilder();
                for (int j = 0; j < snapshot.getFieldsCount(); j++)
                    if (snapshot.getFields(j).getLabel().equals("fingerprint"))
                        snapshot.setFields(j, IntakeLedger.f("fingerprint", text("f".repeat(64))));
                fields.setFields(i, IntakeLedger.f("sourceSnapshot",
                        optional(ServiceLedgerValues.recordValue(snapshot))));
            }
        ledger.acs.put("AgendaRoundReceipt",
                List.of(receipt.toBuilder().setCreateArguments(fields).build()));
        // The EXISTING ServiceSourceSnapshot.validate rejects a fingerprint that is not the
        // recomputed digest, so the production supplier fails closed rather than binding it.
        var failure = assertThrows(IOException.class, () -> replay(ledger, new ArrayList<>()).step());
        assertEquals("BLOCKED: source fingerprint mismatch", failure.getMessage());
        assertTrue(ledger.sent.isEmpty());
    }
}
