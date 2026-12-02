package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Stage 5 intake: two independent opener actions, stable command identity, durable restart
 * recovery and the production transport shape. No live or external call is made; the transport is
 * a loopback fake.
 */
class DelegatedVoteStage5Test {
    static final String SHA = "a".repeat(40);
    static final java.time.Instant NOW = java.time.Instant.parse("2026-01-01T00:00:00Z");

    static Path journalDirectory() throws IOException {
        Path root = Files.createTempDirectory("babycdf-vote-journal");
        Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        return root.toRealPath();
    }

    static DelegatedIdentityConfig config() {
        var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 7; i++) identities.add(new DelegatedIdentityConfig.Identity("p" + i, "h" + i));
        return new DelegatedIdentityConfig(identities, "g")
                .validateElectorate(Set.of("p1", "p2", "p3", "p4", "p5", "p6", "p7"));
    }

    static AttributedVoteInputs.Ballot ballot(String party, AttributedVoteInputs.Choice choice) {
        var subject = new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA);
        return new AttributedVoteInputs.Ballot(subject, "h" + party.substring(1), party, choice,
                new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/1#issuecomment-9", "9", SHA));
    }

    // ---- stable command identity -------------------------------------------------

    @Test void commandIdentityIsStableAcrossPassesAndIndependentOfRunIdentity() {
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        String first = DelegatedVoteCommand.commandId("auth", "round", vote);
        String second = DelegatedVoteCommand.commandId("auth", "round", vote);
        assertEquals(first, second, "same grant, round, voter and evidence must reuse the identity");
        assertTrue(first.matches("babycdf-vote-v1-[0-9a-f]{64}"));
    }

    @Test void commandIdentityBindsAuthorizationRoundVoterChoiceAndEvidence() {
        var base = ballot("p1", AttributedVoteInputs.Choice.YES);
        String id = DelegatedVoteCommand.commandId("auth", "round", base);
        assertNotEquals(id, DelegatedVoteCommand.commandId("other", "round", base));
        assertNotEquals(id, DelegatedVoteCommand.commandId("auth", "round2", base));
        assertNotEquals(id, DelegatedVoteCommand.commandId("auth", "round", ballot("p2", AttributedVoteInputs.Choice.YES)));
        assertNotEquals(id, DelegatedVoteCommand.commandId("auth", "round", ballot("p1", AttributedVoteInputs.Choice.NO)));
        var otherEvidence = new AttributedVoteInputs.Ballot(base.subject(), base.handle(), base.party(), base.choice(),
                new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/1#issuecomment-10", "10", SHA));
        assertNotEquals(id, DelegatedVoteCommand.commandId("auth", "round", otherEvidence));
    }

    @Test void commandIdentityRejectsIncompleteScope() {
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        assertThrows(IllegalArgumentException.class, () -> DelegatedVoteCommand.commandId("", "round", vote));
        assertThrows(IllegalArgumentException.class, () -> DelegatedVoteCommand.commandId("auth", "", vote));
    }

    // ---- production transport contract -------------------------------------------

    @Test void productionCommandCarriesStableIdentityVerboseActorAndAuthorizedReadScope() throws Exception {
        var sent = new ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var queried = new ArrayList<List<String>>();
        var rpc = new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e, String delegate, Set<String> readAs) {
                var parties = new ArrayList<String>(); parties.add(delegate); parties.addAll(readAs);
                queried.add(parties); return List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) { sent.add(r); }
        };
        var adapter = new DelegatedVoteLedger("opener", "package", "user", rpc);
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        adapter.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round");
        assertEquals(1, sent.size());
        var commands = sent.getFirst().getCommands();
        assertEquals(List.of("opener"), commands.getActAsList(), "the opener acts only as itself");
        assertEquals(DelegatedVoteCommand.commandId("auth", "round", vote), commands.getCommandId());
        var exercise = commands.getCommands(0).getExercise();
        assertEquals("RecordDelegatedVote", exercise.getChoice());
        assertEquals("auth", exercise.getContractId());
        assertEquals("Cap.Examples.BabyCdf.DelegatedVote", exercise.getTemplateId().getModuleName());
        assertEquals("ActiveIntakeAuthorization", exercise.getTemplateId().getEntityName());
    }

    @Test void repeatedProductionCastsOfTheSameVoteReuseOneCommandIdentity() throws Exception {
        var sent = new ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var adapter = new DelegatedVoteLedger("opener", "package", "user", new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e, String d, Set<String> r) { return List.of(); }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) { sent.add(r); }
        });
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        adapter.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round");
        adapter.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round");
        assertEquals(2, sent.size());
        assertEquals(sent.get(0).getCommands().getCommandId(), sent.get(1).getCommands().getCommandId());
    }

    @Test void nonOpenerDelegateRequiresExplicitlyAuthorizedOpenerVisibility() {
        var rpc = new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e, String d, Set<String> r) { return List.of(); }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) {}
        };
        assertThrows(IllegalArgumentException.class,
                () -> new DelegatedVoteLedger("opener", "other", Set.of(), "package", "user", rpc));
        assertDoesNotThrow(() -> new DelegatedVoteLedger("opener", "other", Set.of("opener"), "package", "user", rpc));
    }

    // ---- durable restart recovery -------------------------------------------------

    @Test void lostAcknowledgementOnALandedCastReconcilesWithoutResubmitting() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var voteJournal = new DelegatedVoteJournal(journal);
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, voteJournal);
        var lossy = new LosingLedger(adapter);
        var first = new DelegatedVoteService(lossy, voteJournal);
        var outcome = first.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteService.Status.UNCERTAIN, outcome.status());
        assertEquals(1, lossy.attempts, "exactly one transmission attempt");
        assertEquals(1, wire.submissions, "the cast actually landed before the acknowledgement was lost");
        // A fresh service instance models the restart: the in-memory latch is gone.
        var afterRestart = new DelegatedVoteService(lossy, voteJournal);
        var recovered = afterRestart.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED, recovered.status(),
                "recovery reconciles from the durable ledger receipt, not from a local latch");
        assertEquals(1, lossy.attempts, "no resubmission after restart");
        assertEquals(1, wire.submissions, "zero additional casts");
    }

    @Test void lostAcknowledgementWithNoLandedCastStaysUncertainAcrossRestart() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var unreachable = new UnreachableSubmit(wire);
        var voteJournal = new DelegatedVoteJournal(journal);
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", unreachable, voteJournal);
        var first = new DelegatedVoteService(adapter, voteJournal);
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,
                first.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());
        assertEquals(1, unreachable.attempts);
        assertEquals(0, wire.submissions, "nothing landed on the ledger");
        // Restart: the durable intent without a matching receipt must block blind retry.
        var afterRestart = new DelegatedVoteService(adapter, voteJournal);
        var recovered = afterRestart.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteService.Status.UNCERTAIN, recovered.status(),
                "a durable intent without a receipt must stay uncertain after restart");
        assertTrue(recovered.reason().contains("no resubmission"));
        assertEquals(1, unreachable.attempts, "absence of a contract never proves the submission failed");
    }

    @Test void restartAfterMatchingRecordAddsNoFurtherCast() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var voteJournal = new DelegatedVoteJournal(journal);
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, voteJournal);
        var service = new DelegatedVoteService(adapter, voteJournal);
        assertEquals(DelegatedVoteService.Status.RECORDED,
                service.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());
        assertEquals(1, wire.submissions);
        var afterRestart = new DelegatedVoteService(adapter, voteJournal);
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,
                afterRestart.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());
        assertEquals(1, wire.submissions, "a matching record produces zero additional casts");
    }

    @Test void journalWriteFailureAfterSuccessfulCastNeverDuplicatesOnRestart() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var failing = new FailingReceipts(journal);
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, failing);
        var service = new DelegatedVoteService(adapter, failing);
        var outcome = service.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteService.Status.BLOCKED, outcome.status());
        assertTrue(outcome.reason().contains("receipt not durable"));
        assertEquals(1, wire.submissions, "the cast actually succeeded");
        // Restart with a working journal: the ledger receipt reconciles, no second cast.
        var afterRestart = new DelegatedVoteService(adapter, new DelegatedVoteJournal(journal));
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,
                afterRestart.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());
        assertEquals(1, wire.submissions, "a lost receipt write must not cause a duplicate cast");
    }

    @Test void intentPersistenceFailureMeansNoSubmissionHappened() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var refusing = new DelegatedVoteJournal(journal, (root, name, payload) -> { throw new IOException("disk full"); });
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, refusing);
        var service = new DelegatedVoteService(adapter, refusing);
        var outcome = service.record("opener", "auth", "proposal", wire.f.config, wire.f.input("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteService.Status.BLOCKED, outcome.status());
        assertEquals(0, wire.submissions, "no RPC may be attempted when intent is not durable");
    }

    @Test void anExistingDurableIntentNeverAuthorizesASecondTransmission() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var voteJournal = new DelegatedVoteJournal(journal);
        var adapter = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, voteJournal);
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        adapter.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round");
        assertEquals(1, wire.submissions);
        // The identical command now has a durable intent: the transport must refuse to send again.
        var refused = assertThrows(DelegatedVoteLedger.OutstandingIntent.class,
                () -> adapter.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round"));
        assertTrue(refused.getMessage().contains("no resubmission"));
        assertEquals(1, wire.submissions, "command-ID deduplication is not a licence to transmit twice");
    }

    @Test void twoCoordinatedInstancesTransmitExactlyOnceDespiteBothSeeingNoIntent() throws Exception {
        Path journal = journalDirectory();
        var wire = new DelegatedVoteServiceTest.Wire();
        var vote = ballot("p1", AttributedVoteInputs.Choice.YES);
        // Two independent service instances over one shared journal directory, as after a restart
        // overlap or a mistakenly doubled runner. Both observe no intent before either writes.
        var journalA = new DelegatedVoteJournal(journal);
        var journalB = new DelegatedVoteJournal(journal);
        String commandId = DelegatedVoteCommand.commandId("auth", "round", vote);
        assertFalse(journalA.hasIntent(commandId));
        assertFalse(journalB.hasIntent(commandId));
        var adapterA = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, journalA);
        var adapterB = new DelegatedVoteLedger("opener", "opener", Set.of(), "package", "user", wire, journalB);
        adapterA.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round");
        assertThrows(DelegatedVoteLedger.OutstandingIntent.class,
                () -> adapterB.cast("opener", "auth", "c1", "proposal", "bp1", vote, "round"));
        assertEquals(1, wire.submissions, "exclusive intent creation arbitrates: exactly one transmission");
    }

    @Test void journalRefusesConflictingPayloadAndNeverOverwritesAReceipt() throws Exception {
        var voteJournal = new DelegatedVoteJournal(journalDirectory());
        String id = DelegatedVoteCommand.commandId("auth", "round", ballot("p1", AttributedVoteInputs.Choice.YES));
        assertEquals(DelegatedVoteJournal.Outcome.RECORDED, voteJournal.recordIntent(id, new byte[] { 1, 2, 3 }));
        assertEquals(DelegatedVoteJournal.Outcome.EXISTING, voteJournal.recordIntent(id, new byte[] { 1, 2, 3 }));
        assertThrows(IOException.class, () -> voteJournal.recordIntent(id, new byte[] { 9 }));
        voteJournal.recordReceipt(id, "ballot-1");
        assertTrue(voteJournal.hasReceipt(id));
        assertThrows(IOException.class, () -> voteJournal.recordReceipt(id, "ballot-2"));
    }

    // ---- two independent actions --------------------------------------------------

    @Test void catalogueContinuesWhenDelegationIsMissingOrInvalid() {
        var actions = new IntakeActions(() -> "opened", () -> { throw new IOException("no active delegation"); });
        var cycle = actions.cycle();
        assertEquals("opened", cycle.catalogue(), "cataloguing is not gated by delegation");
        assertFalse(cycle.catalogueFailed());
        assertTrue(cycle.votesFailed());
        assertTrue(cycle.summary().contains("catalogue=opened"));
    }

    @Test void voteRegistrationContinuesWhenCataloguingFails() {
        var actions = new IntakeActions(() -> { throw new IOException("source unavailable"); },
                () -> new DelegatedVoteScanner.Result(List.of(
                        new DelegatedVoteScanner.TopicOutcome("round", DelegatedVoteService.Status.RECORDED, "", List.of("p1")))));
        var cycle = actions.cycle();
        assertTrue(cycle.catalogueFailed());
        assertFalse(cycle.votesFailed(), "an opening failure must not starve vote registration");
        assertTrue(cycle.votes().contains("recorded=1"));
    }

    @Test void bothActionsFailIndependentlyWithoutMaskingEachOther() {
        var actions = new IntakeActions(() -> { throw new IOException("catalogue down"); },
                () -> { throw new IOException("votes down"); });
        var cycle = actions.cycle();
        assertEquals("catalogue down", cycle.catalogueFailure());
        assertEquals("votes down", cycle.votesFailure());
    }

    // ---- scanning existing open topics -------------------------------------------

    @Test void scanRecordsVotesAcrossProposalsAndMilestonesWithoutAFixedList() throws Exception {
        var topics = List.of(
                new DelegatedVoteScanner.Topic("p-a", "round-a", "auth", new AttributedVoteInputs.Subject("org/repo", 184, "proposal", SHA)),
                new DelegatedVoteScanner.Topic("p-b", "round-b", "auth", new AttributedVoteInputs.Subject("org/repo", 473, "proposal", SHA)),
                new DelegatedVoteScanner.Topic("p-c", "round-c", "auth", new AttributedVoteInputs.Subject("org/repo", 999, "milestone", SHA)));
        var ledger = new MultiTopicLedger(topics);
        var scanner = new DelegatedVoteScanner(() -> topics, this::present,
                new DelegatedVoteService(ledger), config(), "opener");
        var byRound = DelegatedVoteScanner.byRound(scanner.cycle());
        assertEquals(3, byRound.size(), "every open topic is scanned, not a hardcoded subject");
        for (String round : List.of("round-a", "round-b", "round-c")) {
            assertEquals(DelegatedVoteService.Status.RECORDED, byRound.get(round).status(), round);
            assertEquals(List.of("p1"), byRound.get(round).recordedVoters(), round);
            assertEquals(1, ledger.receipts.get(round).size(), round + " has exactly one durable receipt");
        }
        assertEquals(List.of("round-a/p1", "round-b/p1", "round-c/p1"), ledger.casts, "exactly one cast per round");
        // A second cycle reconciles with zero additional casts.
        var repeat = DelegatedVoteScanner.byRound(scanner.cycle());
        for (String round : List.of("round-a", "round-b", "round-c"))
            assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED, repeat.get(round).status(), round);
        assertEquals(3, ledger.casts.size(), "repeat scan adds no further casts");
    }

    @Test void oneFailingTopicDoesNotStarveASucceedingOne() throws Exception {
        var topics = List.of(
                new DelegatedVoteScanner.Topic("p-a", "round-a", "auth", new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA)),
                new DelegatedVoteScanner.Topic("p-b", "round-b", "auth", new AttributedVoteInputs.Subject("org/repo", 2, "proposal", SHA)));
        var ledger = new MultiTopicLedger(topics);
        var scanner = new DelegatedVoteScanner(() -> topics,
                topic -> { if (topic.roundId().equals("round-a")) throw new IOException("capture unavailable"); return present(topic); },
                new DelegatedVoteService(ledger), config(), "opener");
        var byRound = DelegatedVoteScanner.byRound(scanner.cycle());
        assertEquals(DelegatedVoteService.Status.BLOCKED, byRound.get("round-a").status());
        assertEquals("capture unavailable", byRound.get("round-a").reason());
        // round-b genuinely succeeded rather than merely differing in its failure reason.
        assertEquals(DelegatedVoteService.Status.RECORDED, byRound.get("round-b").status());
        assertEquals(List.of("p1"), byRound.get("round-b").recordedVoters());
        assertEquals(List.of("round-b/p1"), ledger.casts, "only the healthy topic cast");
        assertEquals(0, ledger.receipts.get("round-a").size());
        assertEquals(1, ledger.receipts.get("round-b").size());
    }

    @Test void anUncertainVoteDoesNotBlockAnIndependentTopicAcrossCyclesOrRestart() throws Exception {
        Path journal = journalDirectory();
        var topics = List.of(
                new DelegatedVoteScanner.Topic("p-a", "round-a", "auth", new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA)),
                new DelegatedVoteScanner.Topic("p-b", "round-b", "auth", new AttributedVoteInputs.Subject("org/repo", 2, "proposal", SHA)));
        var ledger = new MultiTopicLedger(topics);
        var voteJournal = new DelegatedVoteJournal(journal);
        // round-a loses its acknowledgement without landing; round-b is healthy.
        var flaky = new FlakyRound(ledger, "round-a", voteJournal);
        var service = new DelegatedVoteService(flaky, voteJournal);
        var scanner = new DelegatedVoteScanner(() -> topics, this::present, service, config(), "opener");
        var first = DelegatedVoteScanner.byRound(scanner.cycle());
        assertEquals(DelegatedVoteService.Status.UNCERTAIN, first.get("round-a").status());
        assertEquals(DelegatedVoteService.Status.RECORDED, first.get("round-b").status(),
                "an uncertain vote in round-a must not block independent round-b");
        assertEquals(List.of("round-b/p1"), ledger.casts);

        var second = DelegatedVoteScanner.byRound(scanner.cycle());
        assertEquals(DelegatedVoteService.Status.UNCERTAIN, second.get("round-a").status(), "round-a stays protected");
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED, second.get("round-b").status());
        assertEquals(1, flaky.attempts, "round-a is never retried blindly");
        assertEquals(List.of("round-b/p1"), ledger.casts, "round-b produced no duplicate");

        // Restart: a fresh service over the same durable journal keeps both properties.
        var restarted = new DelegatedVoteScanner(() -> topics, this::present,
                new DelegatedVoteService(flaky, new DelegatedVoteJournal(journal)), config(), "opener");
        var after = DelegatedVoteScanner.byRound(restarted.cycle());
        assertEquals(DelegatedVoteService.Status.UNCERTAIN, after.get("round-a").status(),
                "durable intent without receipt still blocks resubmission after restart");
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED, after.get("round-b").status());
        assertEquals(1, flaky.attempts, "zero retries for round-a across restart");
        assertEquals(List.of("round-b/p1"), ledger.casts, "zero duplicates for round-b across restart");
    }

    @Test void invalidCaptureRegistersNothingAndAbsenceIsNeverAnAbstention() throws Exception {
        var topic = new DelegatedVoteScanner.Topic("p-a", "round-a", "auth", new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA));
        var ledger = new MultiTopicLedger(List.of(topic));
        var invalid = new DelegatedVoteScanner(() -> List.of(topic),
                t -> new GitVoteTableInputs.RoundInputs(t.roundId(),
                        AttributedVoteInputs.prepare(t.subject(), "scan", config(), true, false, List.of())),
                new DelegatedVoteService(ledger), config(), "opener");
        assertEquals(DelegatedVoteService.Status.BLOCKED, invalid.cycle().outcomes().getFirst().status());
        assertTrue(ledger.casts.isEmpty(), "an invalid capture never produces a synthetic cast");
        assertTrue(ledger.receipts.get("round-a").isEmpty());

        var none = new DelegatedVoteScanner(() -> List.of(topic),
                t -> new GitVoteTableInputs.RoundInputs(t.roundId(),
                        AttributedVoteInputs.prepare(t.subject(), "scan", config(), false, true, List.of())),
                new DelegatedVoteService(ledger), config(), "opener");
        assertEquals(DelegatedVoteService.Status.NO_PARTICIPANTS, none.cycle().outcomes().getFirst().status());
        assertTrue(ledger.casts.isEmpty(), "non-voters stay absent; no invented abstention");
    }

    @Test void scanIsBoundedAndRejectsDuplicateRounds() {
        var topic = new DelegatedVoteScanner.Topic("p-a", "round-a", "auth", new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA));
        var ledger = new MultiTopicLedger(List.of(topic));
        var duplicate = new DelegatedVoteScanner(() -> List.of(topic, topic), this::present,
                new DelegatedVoteService(ledger), config(), "opener");
        assertThrows(IOException.class, duplicate::cycle);
        var oversized = new DelegatedVoteScanner(() -> List.of(topic, topic), this::present,
                new DelegatedVoteService(ledger), config(), "opener", 1);
        assertThrows(IOException.class, oversized::cycle);
    }

    // ---- configuration discovery ---------------------------------------------------

    @Test void identityConfigurationIsFileBackedAndFailsClosed() throws Exception {
        Path directory = journalDirectory();
        Path file = directory.resolve("identities.json");
        var rows = new StringBuilder("{\"identities\":[");
        for (int i = 1; i <= 7; i++) rows.append(i > 1 ? "," : "").append("{\"party\":\"p").append(i).append("\",\"handle\":\"h").append(i).append("\"}");
        Files.writeString(file, rows.append("]}").toString());
        var loaded = DelegatedIdentityFile.configured(Map.of(
                DelegatedIdentityFile.PATH, file.toString(), DelegatedIdentityFile.GOVERNOR, "governor-cid"));
        assertEquals(7, loaded.identities().size());
        assertEquals("governor-cid", loaded.expectedGovernorCid());
        assertEquals(config().digest(), loaded.digest(), "mapping digest is configuration-derived, not hardcoded");

        assertThrows(IOException.class, () -> DelegatedIdentityFile.configured(Map.of(DelegatedIdentityFile.GOVERNOR, "g")));
        assertThrows(IOException.class, () -> DelegatedIdentityFile.configured(Map.of(DelegatedIdentityFile.PATH, file.toString())));
        assertThrows(IOException.class, () -> DelegatedIdentityFile.configured(Map.of(
                DelegatedIdentityFile.PATH, directory.resolve("absent.json").toString(), DelegatedIdentityFile.GOVERNOR, "g")));
    }

    @Test void malformedOrDuplicateOrIncompleteMappingsFailClosed() throws Exception {
        Path directory = journalDirectory();
        Path malformed = Files.writeString(directory.resolve("bad.json"), "{ not json");
        assertThrows(IOException.class, () -> DelegatedIdentityFile.configured(Map.of(
                DelegatedIdentityFile.PATH, malformed.toString(), DelegatedIdentityFile.GOVERNOR, "g")));

        var six = new StringBuilder("{\"identities\":[");
        for (int i = 1; i <= 6; i++) six.append(i > 1 ? "," : "").append("{\"party\":\"p").append(i).append("\",\"handle\":\"h").append(i).append("\"}");
        Path short6 = Files.writeString(directory.resolve("six.json"), six.append("]}").toString());
        assertThrows(IllegalArgumentException.class, () -> DelegatedIdentityFile.configured(Map.of(
                DelegatedIdentityFile.PATH, short6.toString(), DelegatedIdentityFile.GOVERNOR, "g")));

        var duplicate = new StringBuilder("{\"identities\":[");
        for (int i = 1; i <= 7; i++) duplicate.append(i > 1 ? "," : "").append("{\"party\":\"p").append(i).append("\",\"handle\":\"H1\"}");
        Path repeated = Files.writeString(directory.resolve("dup.json"), duplicate.append("]}").toString());
        assertThrows(IllegalArgumentException.class, () -> DelegatedIdentityFile.configured(Map.of(
                DelegatedIdentityFile.PATH, repeated.toString(), DelegatedIdentityFile.GOVERNOR, "g")),
                "case-insensitively duplicate handles must fail closed");
    }

    @Test void authorizationIsDiscoveredByTemplateAndGovernorPinNotByHardcodedContractId() throws Exception {
        var wire = new DelegatedVoteServiceTest.Wire();
        var topics = new DelegatedVoteTopics(wire, "opener", config());
        assertEquals(Optional.of("auth"), topics.authorization());
        var mismatched = new DelegatedVoteTopics(wire, "opener",
                new DelegatedIdentityConfig(config().identities(), "other-governor")
                        .validateElectorate(Set.of("p1", "p2", "p3", "p4", "p5", "p6", "p7")));
        assertEquals(Optional.empty(), mismatched.authorization(),
                "a governor pin mismatch discovers no authorization and records nothing");
        assertTrue(mismatched.open().isEmpty());
    }

    @Test void openTopicsExcludeClosedRoundsAndCarryTheLedgerPinnedSubject() throws Exception {
        var wire = new DelegatedVoteServiceTest.Wire();
        var open = new DelegatedVoteTopics(wire, "opener", config()).open();
        assertEquals(1, open.size());
        assertEquals("round", open.getFirst().roundId());
        assertEquals(new AttributedVoteInputs.Subject("org/repo", 1, "proposal", SHA), open.getFirst().subject(),
                "the subject comes from the ledger pin, not a fixture");

        var closed = new ClockShiftedWire(wire, NOW.plusSeconds(3600));
        assertTrue(new DelegatedVoteTopics(closed, "opener", config()).open().isEmpty(),
                "closed topics receive no casts");
    }

    // ---- production composition through the actual factory -------------------------

    @Test void compositionFactoryLeavesCataloguingUnblockedWhenDelegationIsNotConfigured() throws Exception {
        Path journal = journalDirectory();
        var catalogued = new ArrayList<String>();
        try (var composition = IntakeComposition.configured(Map.of(), 1, "opener", "a".repeat(64), "g", "user",
                journal, () -> { catalogued.add("cycle"); return "opened"; })) {
            assertTrue(composition.voteStatus().contains("not configured"));
            var cycle = composition.cycle();
            assertEquals("opened", cycle.catalogue(), "Action 1 runs through the real composition");
            assertFalse(cycle.catalogueFailed());
            assertTrue(cycle.votesFailed(), "Action 2 is withheld, not faked");
            assertEquals(1, catalogued.size());
        }
    }

    @Test void compositionFactoryRejectsAGovernorPinThatDiffersFromTheRunningGovernor() throws Exception {
        Path journal = journalDirectory();
        Path identities = writeIdentities(journal, 7, false);
        var catalogued = new ArrayList<String>();
        try (var composition = IntakeComposition.configured(
                Map.of(DelegatedIdentityFile.PATH, identities.toString(), DelegatedIdentityFile.GOVERNOR, "configured-g"),
                1, "opener", "a".repeat(64), "running-g", "user", journal,
                () -> { catalogued.add("cycle"); return "opened"; })) {
            assertTrue(composition.voteStatus().startsWith("unavailable"));
            assertTrue(composition.voteStatus().contains("governor"));
            var cycle = composition.cycle();
            assertFalse(cycle.catalogueFailed(), "a governor pin mismatch must not block cataloguing");
            assertTrue(cycle.votesFailed());
        }
    }

    @Test void compositionValidatesTheMappingAgainstTheActualPinnedGovernorElectorate() throws Exception {
        var wire = new DelegatedVoteServiceTest.Wire();
        // The ledger governor carries p1..p7; the matching configuration validates.
        var validated = IntakeComposition.validateAgainstLedger(wire, "opener", "g", config());
        assertEquals(DelegatedIdentityConfig.ElectorateCheck.MATCHED, validated.electorateCheck());

        var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 6; i++) identities.add(new DelegatedIdentityConfig.Identity("p" + i, "h" + i));
        identities.add(new DelegatedIdentityConfig.Identity("stranger", "h7"));
        var foreign = new DelegatedIdentityConfig(identities, "g");
        assertThrows(IllegalArgumentException.class,
                () -> IntakeComposition.validateAgainstLedger(wire, "opener", "g", foreign),
                "a mapping that does not match the pinned electorate must never reach a cast path");
        assertThrows(IOException.class,
                () -> IntakeComposition.validateAgainstLedger(wire, "opener", "absent-governor", config()));
    }

    static Path writeIdentities(Path directory, int count, boolean duplicateHandles) throws IOException {
        var rows = new StringBuilder("{\"identities\":[");
        for (int i = 1; i <= count; i++)
            rows.append(i > 1 ? "," : "").append("{\"party\":\"p").append(i)
                    .append("\",\"handle\":\"").append(duplicateHandles ? "H1" : "h" + i).append("\"}");
        return Files.writeString(directory.resolve("identities-" + count + duplicateHandles + ".json"),
                rows.append("]}").toString());
    }

    // ---- helpers -------------------------------------------------------------------

    private GitVoteTableInputs.RoundInputs present(DelegatedVoteScanner.Topic topic) {
        String path = topic.subject().kind().equals("proposal") ? "/pull/" : "/issues/";
        var evidence = new AttributedVoteInputs.Evidence(
                "https://github.com/" + topic.subject().repository() + path + topic.subject().number() + "#issuecomment-9", "9", SHA);
        return new GitVoteTableInputs.RoundInputs(topic.roundId(), AttributedVoteInputs.prepare(topic.subject(), "scan", config(), true, true,
                List.of(new AttributedVoteInputs.Observation("h1", AttributedVoteInputs.Choice.YES, evidence))));
    }

    /**
     * Valid multi-topic ledger: every scanned round has a real snapshot whose electorate, ballots
     * and consents validate, so a successful scan genuinely reaches RECORDED and casts are counted.
     */
    static final class MultiTopicLedger implements DelegatedVoteService.Ledger {
        final DelegatedIdentityConfig config = config();
        final List<String> casts = new ArrayList<>();
        final Map<String, List<DelegatedVoteService.Receipt>> receipts = new LinkedHashMap<>();
        final Map<String, List<DelegatedVoteService.Ballot>> ballots = new LinkedHashMap<>();
        private final Map<String, AttributedVoteInputs.Subject> subjects = new LinkedHashMap<>();
        MultiTopicLedger(List<DelegatedVoteScanner.Topic> topics) {
            for (var topic : topics) {
                subjects.put(topic.proposalCid(), topic.subject());
                ballots.put(topic.roundId(), new ArrayList<>(List.of(
                        new DelegatedVoteService.Ballot("b-" + topic.roundId() + "-p1", "opener", "p1",
                                topic.roundId(), "action-" + topic.roundId(), NOW.plusSeconds(60), null))));
                receipts.put(topic.roundId(), new ArrayList<>());
            }
        }
        private String roundOf(String proposalCid) {
            for (var entry : subjects.entrySet()) if (entry.getKey().equals(proposalCid)) return roundFor(proposalCid);
            throw new IllegalStateException("unknown proposal");
        }
        private String roundFor(String proposalCid) { return "round-" + proposalCid.substring(proposalCid.length() - 1); }
        public DelegatedVoteService.Snapshot read(String authorizationCid, String proposalCid) {
            String round = roundOf(proposalCid);
            var identities = config.identities();
            var consentIds = new ArrayList<String>();
            var consents = new ArrayList<DelegatedVoteService.Consent>();
            for (int i = 1; i <= 7; i++) {
                consentIds.add("c" + i);
                consents.add(new DelegatedVoteService.Consent("c" + i, "opener", "p" + i, "opener", "g",
                        config.digest(), identities, NOW.minusSeconds(1), NOW.plusSeconds(120)));
            }
            return new DelegatedVoteService.Snapshot(NOW,
                    new DelegatedVoteService.Governor("g", "opener", Set.of("p1", "p2", "p3", "p4", "p5"), Set.of("p6", "p7")),
                    new DelegatedVoteService.Authorization(authorizationCid, "opener", "opener", "g", config.digest(),
                            identities, consentIds, NOW.minusSeconds(1), NOW.plusSeconds(120)),
                    consents,
                    new DelegatedVoteService.Proposal(proposalCid, "opener", round, "action-" + round,
                            NOW.plusSeconds(60), Set.of("p1", "p2", "p3", "p4", "p5"), subjects.get(proposalCid)),
                    List.copyOf(ballots.get(round)), List.copyOf(receipts.get(round)));
        }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote) throws IOException {
            cast(d, a, c, p, b, vote, roundOf(p));
        }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote, String round) {
            casts.add(round + "/" + vote.party());
            var rounds = ballots.get(round);
            rounds.removeIf(x -> x.voter().equals(vote.party()));
            rounds.add(new DelegatedVoteService.Ballot(b, "opener", vote.party(), round, "action-" + round,
                    NOW.plusSeconds(60), vote.choice()));
            receipts.get(round).add(new DelegatedVoteService.Receipt("r-" + round + "-" + vote.party(), "opener",
                    vote.party(), "opener", "g", p, config.digest(), round, b, vote.choice(), vote.evidence()));
        }
    }

    /** Transmits, then loses the acknowledgement, exactly once per command. */
    static final class LosingLedger implements DelegatedVoteService.Ledger {
        private final DelegatedVoteLedger inner;
        int attempts;
        LosingLedger(DelegatedVoteLedger inner) { this.inner = inner; }
        public DelegatedVoteService.Snapshot read(String a, String p) throws IOException { return inner.read(a, p); }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote) throws IOException {
            cast(d, a, c, p, b, vote, "");
        }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote, String round) throws IOException {
            attempts++;
            inner.cast(d, a, c, p, b, vote, round);
            throw new IOException("lost acknowledgement");
        }
    }

    /** Records intents normally but always fails the receipt write. */
    static final class FailingReceipts extends DelegatedVoteJournal {
        FailingReceipts(Path root) { super(root, (r, n, p) -> IntakeLedger.recordDelegatedVoteMarker(r, n, p)); }
        @Override public void recordReceipt(String commandId, String ballotCid) throws IOException {
            throw new IOException("receipt journal unavailable");
        }
    }

    /** One named round loses its acknowledgement without landing; all other rounds behave normally. */
    static final class FlakyRound implements DelegatedVoteService.Ledger {
        private final MultiTopicLedger inner;
        private final String failing;
        private final DelegatedVoteJournal journal;
        int attempts;
        FlakyRound(MultiTopicLedger inner, String failing, DelegatedVoteJournal journal) {
            this.inner = inner; this.failing = failing; this.journal = journal;
        }
        public DelegatedVoteService.Snapshot read(String a, String p) throws IOException { return inner.read(a, p); }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote) throws IOException {
            cast(d, a, c, p, b, vote, "");
        }
        public void cast(String d, String a, String c, String p, String b, AttributedVoteInputs.Ballot vote, String round) throws IOException {
            if (round.equals(failing)) {
                attempts++;
                // Durable intent exists, but nothing reached the ledger.
                journal.recordIntent(DelegatedVoteCommand.commandId(a, round, vote), new byte[] { 1 });
                throw new IOException("DEADLINE_EXCEEDED");
            }
            inner.cast(d, a, c, p, b, vote, round);
        }
    }

    /** Accepts the submission call but never reaches the ledger, so nothing lands. */
    static final class UnreachableSubmit implements DelegatedVoteLedger.Rpc {
        private final DelegatedVoteLedger.Rpc inner;
        int attempts;
        UnreachableSubmit(DelegatedVoteLedger.Rpc inner) { this.inner = inner; }
        public java.time.Instant now() { return inner.now(); }
        public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e, String d, Set<String> r) throws IOException {
            return inner.active(m, e, d, r);
        }
        public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) throws IOException {
            attempts++;
            throw new IOException("DEADLINE_EXCEEDED");
        }
    }

    /** Same ledger contents, observed at a later ledger time. */
    static final class ClockShiftedWire implements DelegatedVoteLedger.Rpc {
        private final DelegatedVoteLedger.Rpc inner;
        private final java.time.Instant now;
        ClockShiftedWire(DelegatedVoteLedger.Rpc inner, java.time.Instant now) { this.inner = inner; this.now = now; }
        public java.time.Instant now() { return now; }
        public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m, String e, String d, Set<String> r) throws IOException {
            return inner.active(m, e, d, r);
        }
        public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) throws IOException { inner.submit(r); }
    }
}
