package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PersistentDelegatedVoteServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");
    private static final List<DelegatedIdentityConfig.Identity> IDENTITIES = java.util.stream.IntStream.range(0, 7)
            .mapToObj(i -> new DelegatedIdentityConfig.Identity("party" + i, "handle" + i)).toList();
    private static final Set<String> PERMANENT = Set.of("party0", "party1", "party2", "party3", "party4");
    private static final Set<String> ALTERNATES = Set.of("party5", "party6");
    private static final DelegatedIdentityConfig CONFIG = new DelegatedIdentityConfig(IDENTITIES, "governor")
            .validateElectorate(new HashSet<>(IDENTITIES.stream().map(DelegatedIdentityConfig.Identity::party).toList()));
    private static final AttributedVoteInputs.Subject SUBJECT = new AttributedVoteInputs.Subject("owner/repo", 1, "proposal", "");
    private static final AttributedVoteInputs.Evidence EVIDENCE = new AttributedVoteInputs.Evidence(
            "https://github.com/owner/repo/issues/1#issuecomment-1", "1", "");

    private static final class Fake implements DelegatedVoteService.Ledger {
        Instant now = NOW;
        Instant credentialExpiry = NOW.plusSeconds(60);
        String credentialDelegate = "delegate";
        int invalidCredential = -1;
        boolean missing;
        boolean missingGrant;
        Instant grantExpiry = NOW.plusSeconds(600);
        int casts;
        final List<DelegatedVoteService.Receipt> receipts = new ArrayList<>();
        public DelegatedVoteService.Snapshot read(String authorization, String proposal) {
            var consents = IDENTITIES.stream().map(i -> new DelegatedVoteService.Consent("c" + i.party(),
                    "opener", i.party(), credentialDelegate, "governor", CONFIG.digest(), IDENTITIES,
                    NOW.minusSeconds(60), i.party().equals("party" + invalidCredential) ? NOW : credentialExpiry)).toList();
            if (missing) consents = consents.subList(0, 6);
            var grant = new DelegatedVoteService.Authorization("grant", "opener", "delegate", "governor", CONFIG.digest(),
                    IDENTITIES, IDENTITIES.stream().map(i -> "c" + i.party()).toList(), NOW.minusSeconds(60), grantExpiry);
            if (missingGrant) grant = null;
            var ballot = new DelegatedVoteService.Ballot("ballot", "opener", "party0", "round", "action",
                    NOW.plusSeconds(300), receipts.isEmpty() ? null : AttributedVoteInputs.Choice.YES);
            return new DelegatedVoteService.Snapshot(now,
                    new DelegatedVoteService.Governor("governor", "opener", PERMANENT, ALTERNATES), grant, consents,
                    new DelegatedVoteService.Proposal("proposal", "opener", "round", "action", NOW.plusSeconds(300), PERMANENT, SUBJECT),
                    List.of(ballot), List.copyOf(receipts));
        }
        public void cast(String actor, String authorization, String consent, String proposal, String ballot, AttributedVoteInputs.Ballot vote) {
            assertEquals("delegate", actor);
            casts++;
            receipts.add(new DelegatedVoteService.Receipt("receipt", "opener", vote.party(), "delegate", "governor",
                    "proposal", CONFIG.digest(), "round", "ballot", vote.choice(), vote.evidence()));
        }
    }
    private static GitVoteTableInputs.RoundInputs input(String pass) {
        return new GitVoteTableInputs.RoundInputs("round", AttributedVoteInputs.prepare(SUBJECT, pass, CONFIG, true, true,
                List.of(new AttributedVoteInputs.Observation("handle0", AttributedVoteInputs.Choice.YES, EVIDENCE))));
    }
    @Test void cohortImporterUsesAuthoritativeVoteReceiptsAcrossRestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var ledger = new Fake();
        var context = new CatalogueCohortManifest.Context("owner/repo", "governor", "opener",
                "a".repeat(64), "b".repeat(64), "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "c".repeat(64), false, true),
                List.of(new CatalogueGenerationView.Source(1, "credential", "d".repeat(64)))));
        for (int run = 0; run < 2; run++) {
            var service = new DelegatedVoteService(ledger, new DelegatedVoteJournal(root));
            try (var worker = new VoteImporterWorker(root.resolve("importer.progress"), manifest, source -> true,
                    new VoteImporterWorker.Votes() {
                public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) {
                    return ledger.receipts.stream().anyMatch(receipt -> receipt.proposalCid().equals("proposal")
                            && receipt.voter().equals("party0") && receipt.evidence().equals(EVIDENCE))
                            ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
                }
                public void importVotes(CatalogueGenerationView.Source source) {
                    assertEquals(1, source.number());
                    assertEquals(DelegatedVoteService.Status.RECORDED,
                            service.record("delegate", "grant", "proposal", CONFIG, input("cohort")).status());
                }
            })) { worker.step(50); }
        }
        assertEquals(1, ledger.casts);
        assertEquals(1, ledger.receipts.size());
    }

    @Test void configuredDelegateActsAsItselfAndGrantSurvivesPassAndServiceRestart() {
        var ledger = new Fake();
        assertEquals(DelegatedVoteService.Status.RECORDED, new DelegatedVoteService(ledger)
                .record("delegate", "grant", "proposal", CONFIG, input("first-pass")).status());
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED, new DelegatedVoteService(ledger)
                .record("delegate", "grant", "proposal", CONFIG, input("different-pass")).status());
        assertEquals(1, ledger.casts);
    }
    @Test void collectiveRequiresAllSevenSignaturesAndEveryIndividualRequiresItsDelegate() {
        for (String entity : List.of("ActiveIntakeAuthorization", "DelegatedVoteConsent")) {
            var wire = new DelegatedVoteServiceTest.Wire();
            var rows = wire.rows.get(DelegatedVoteLedger.MODULE + ":" + entity);
            rows.set(0, rows.getFirst().toBuilder().clearSignatories().addSignatories("opener").build());
            var service = new DelegatedVoteService(new DelegatedVoteLedger("opener", "package", "user", wire));
            assertEquals(DelegatedVoteService.Status.BLOCKED, service.record("opener", "auth", "proposal",
                    wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());
            assertEquals(0, wire.submissions);
        }
    }
    @Test void expiryOfAnyOneOfSevenCredentialsBlocksTheCast() {
        for (int credential = 0; credential < 7; credential++) {
            var ledger = new Fake(); ledger.invalidCredential = credential;
            assertEquals(DelegatedVoteService.Status.BLOCKED, new DelegatedVoteService(ledger)
                    .record("delegate", "grant", "proposal", CONFIG, input("pass")).status());
            assertEquals(0, ledger.casts);
        }
    }
    @Test void receiptScopeConflictsNeverResubmit() {
        for (int mismatch = 0; mismatch < 3; mismatch++) {
            var ledger = new Fake(); var service = new DelegatedVoteService(ledger);
            assertEquals(DelegatedVoteService.Status.RECORDED, service.record("delegate", "grant", "proposal", CONFIG, input("first")).status());
            var r = ledger.receipts.getFirst();
            ledger.receipts.set(0, new DelegatedVoteService.Receipt(r.cid(), r.opener(), r.voter(),
                    mismatch == 0 ? "wrong" : r.authorizedDelegate(), mismatch == 1 ? "wrong" : r.governorCid(),
                    mismatch == 2 ? "wrong" : r.proposalCid(), r.digest(), r.roundId(), r.ballotCid(), r.choice(), r.evidence()));
            assertEquals(DelegatedVoteService.Status.BLOCKED, service.record("delegate", "grant", "proposal", CONFIG, input("second")).status());
            assertEquals(1, ledger.casts);
        }
    }
    @Test void externallyPinnedGovernorCannotBeReplacedBySelfConsistentGrant() {
        var ledger = new Fake();
        var replaced = new DelegatedIdentityConfig(IDENTITIES, "different-governor")
                .validateElectorate(new HashSet<>(IDENTITIES.stream().map(DelegatedIdentityConfig.Identity::party).toList()));
        assertEquals(CONFIG.digest(), replaced.digest());
        assertEquals(DelegatedVoteService.Status.BLOCKED, new DelegatedVoteService(ledger)
                .record("delegate", "grant", "proposal", replaced, input("pass")).status());
        assertEquals(0, ledger.casts);
    }
    @Test void otherDelegateRequiresExplicitVisibilityAndNeverActsAsOpener() throws Exception {
        var sent = new ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc = new DelegatedVoteLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module, String entity, String delegate, Set<String> readAs) {
                assertEquals("delegate", delegate); assertEquals(Set.of("opener"), readAs); return List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) { sent.add(request); }
        };
        assertThrows(IllegalArgumentException.class, () -> new DelegatedVoteLedger("opener", "delegate", Set.of(), "package", "user", rpc));
        var adapter = new DelegatedVoteLedger("opener", "delegate", Set.of("opener"), "package", "user", rpc);
        adapter.cast("delegate", "grant", "cparty0", "proposal", "ballot", input("pass").inputs().ballots().getFirst());
        assertEquals(List.of("delegate"), sent.getFirst().getCommands().getActAsList());
        assertEquals(List.of("opener"), sent.getFirst().getCommands().getReadAsList());
        assertThrows(java.io.IOException.class, () -> adapter.cast("opener", "grant", "cparty0", "proposal", "ballot", input("pass").inputs().ballots().getFirst()));
    }
    @Test void everyCredentialMustBePresentUnexpiredAndBoundToDelegate() {
        for (int invalid = 0; invalid < 6; invalid++) {
            var ledger = new Fake();
            if (invalid == 0) ledger.missing = true;
            if (invalid == 1) ledger.credentialExpiry = NOW;
            if (invalid == 2) ledger.credentialDelegate = "other";
            if (invalid == 3) ledger.now = NOW.minusSeconds(61);
            if (invalid == 4) ledger.missingGrant = true;
            if (invalid == 5) ledger.grantExpiry = NOW;
            assertEquals(DelegatedVoteService.Status.BLOCKED, new DelegatedVoteService(ledger)
                    .record("delegate", "grant", "proposal", CONFIG, input("pass")).status());
            assertEquals(0, ledger.casts);
        }
    }
}
