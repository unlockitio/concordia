// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Every eligible GitVote opens its own ExternalAuthority round, proven on the commands submitted by
 * the real collector, scheduler, queue and ledger adapter. Only GitHub and the ledger RPC are faked.
 */
class GitVoteIndependentOpeningTest {
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final String REPO = SourceEvidenceCollector.REPO;
    static final String OPENER = HistoricalSelectionIntegrityTest.OPENER;
    static final String PKG = "a".repeat(64);
    static final String HEAD = "a".repeat(40);
    static final String BODY = "source body";
    static final long PARENT = 184L;
    static final String FIRST_OPENED = "2026-03-01T10:01:00Z", FIRST_CLOSED = "2026-04-01T10:00:00Z";
    static final String SECOND_OPENED = "2026-05-01T10:01:00Z", SECOND_CLOSED = "2026-06-01T10:00:00Z";

    @TempDir Path root;
    final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
    final List<ValueOuterClass.Record> opened = new ArrayList<>();
    final List<String> logs = new ArrayList<>();
    final List<String> comments = new ArrayList<>();
    ValueOuterClass.Value observationWire;
    boolean champion = true;
    String ambiguousRound;
    boolean definiteRejection;
    final List<String> dispatches = new ArrayList<>();

    static String comment(long number, long id, String body, String at, boolean bot) {
        return "{\"id\":" + id + ",\"body\":\"" + body + "\",\"issue_url\":\"https://api.github.com/repos/" + REPO
                + "/issues/" + number + "\",\"html_url\":\"https://github.com/" + REPO + "/issues/" + number
                + "#issuecomment-" + id + "\",\"user\":" + (bot
                ? "{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}"
                : "{\"login\":\"champion\",\"type\":\"User\",\"id\":5}")
                + ",\"created_at\":\"" + at + "\",\"updated_at\":\"" + at + "\"}";
    }

    /** A vote command and the creation comment GitVote posts one minute later. */
    void vote(long number, long command, long creation, String openedAt) {
        comments.add(comment(number, command, "/vote", Instant.parse(openedAt).minusSeconds(60).toString(), false));
        comments.add(comment(number, creation, "## Vote created\\n\\nvoting on (#" + number + ")", openedAt, true));
    }

    void close(long number, long id, String at, String result) {
        comments.add(comment(number, id, "## Vote closed\\n\\nThe vote **" + result + "**!", at, true));
    }

    void cancel(long number, long id, String at) {
        comments.add(comment(number, id, "## Vote cancelled\\n\\ncancelled", at, true));
    }

    /** The two GitVotes of PR 270; the first one failed. */
    void proposal270(boolean secondClosed) {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        close(270, 7178466958L, FIRST_CLOSED, "failed");
        vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
        if (secondClosed) close(270, 7895085721L, SECOND_CLOSED, "passed");
    }

    static String round(long number, long creation) { return REPO + "/pull/" + number + "/vote/" + creation; }

    final class Harness implements AutoCloseable {
        final SourceOpenerLedger ledger;
        final SourceOpenerQueue queue;
        final SourceOpenerScheduler scheduler;

        Harness(long number, boolean milestone, boolean merged) throws Exception {
            seed(number, milestone, merged);
            var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            var collector = new SourceEvidenceCollector(new SourceEvidenceFetch(
                    (uri, etag) -> new SourceEvidenceFetch.Response(200,
                            github(uri.getPath(), number, milestone, merged).getBytes(StandardCharsets.UTF_8),
                            "", "", Map.of()), clock));
            var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(), r -> {},
                    (p, m, e) -> reachable(e), false);
            ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proof);
            ledger.historicalIdentity(new HistoricalOpeningConfig("historical-decider", "credential-cid-1",
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21), clock);
            collector.historicalAllowlist(null);
            scheduler = new SourceOpenerScheduler(collector, ledger, queue, clock,
                    SourceOpenerScheduler.Scope.GENERIC, logs::add)
                    .openingSelection(new OpeningPolicySelection(collector.openingSource(), null));
        }

        /** The ordinary, non-draining opener run. */
        String run() throws Exception { return scheduler.automaticCycle(null); }
        /** A run that ignores collection watermarks, so a replay really reads the source again. */
        void replay() throws Exception { scheduler.fullCycle(null); }
        public void close() throws Exception { queue.close(); ledger.close(); }
    }

    String github(String path, long number, boolean milestone, boolean merged) {
        if (downOnRead) ledgerDown = true;
        if (path.contains("/trees/")) return "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\","
                + "\"type\":\"blob\",\"sha\":\"" + "b".repeat(40) + "\"}]}";
        if (path.endsWith("/files")) return "[{\"filename\":\"" + pinnedPath + "\",\"status\":\"added\",\"sha\":\""
                + "b".repeat(40) + "\"}]";
        if (path.endsWith("/events")) return "[]";
        if (path.endsWith("/comments")) return "[" + String.join(",", comments) + "]";
        String common = "\"number\":" + number + ",\"title\":\"Source " + number + "\",\"body\":\"" + BODY
                + "\",\"created_at\":\"2026-01-01T00:00:00Z\",\"updated_at\":\"2026-02-01T00:00:00Z\"";
        if (milestone) return "{" + common + ",\"state\":\"open\"}";
        return "{" + common + ",\"state\":\"" + (merged ? "closed" : "open") + "\",\"merged_at\":"
                + (merged ? "\"2026-07-01T00:00:00Z\"" : "null")
                + ",\"assignees\":[" + (champion ? "{\"login\":\"champion\"}" : "") + "],\"head\":{\"sha\":\"" + HEAD + "\"}}";
    }

    static SourceObservation observed(long number, boolean milestone, boolean closed) {
        return new SourceObservation(number,
                milestone ? SourceObservation.Kind.MILESTONE : SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + REPO + (milestone ? "/issues/" : "/pull/") + number, "Source " + number,
                SourceObservation.hash(BODY), closed ? "closed" : "open", Instant.parse("2026-02-01T00:00:00Z"), NOW,
                milestone ? PARENT : null, milestone ? "parent #" + PARENT : "", false, SourceObservation.hash(""), false);
    }

    void seed(long number, boolean milestone, boolean merged) throws Exception {
        observationWire = observation(observed(number, milestone, merged));
        rows.put("SourceObservationCredential", List.of(HistoricalSelectionIntegrityTest.event("credential",
                record("opener", HistoricalSelectionIntegrityTest.party(OPENER), "repo", text(REPO),
                        "observation", observationWire, "version", integer(1),
                        "fingerprint", text(SourceCatalogueDigest.digest(observationWire.getRecord())),
                        "previousDigest", SourceOpenerLedger.none()))));
        rows.put("AgendaGovernor", List.of(HistoricalSelectionIntegrityTest.withAlternates(PrimaryRightsFixtures.governor(
                HistoricalSelectionIntegrityTest.event("gov", record("opener", HistoricalSelectionIntegrityTest.party(OPENER))),
                "test-cdf", HistoricalSelectionIntegrityTest.PRIMARIES))));
        rows.put("RegisteredVotingRight", PrimaryRightsFixtures.rights(OPENER, "test-cdf",
                HistoricalSelectionIntegrityTest.PRIMARIES, NOW));
        if (milestone) rows.put("ApprovedGrantProposal", List.of(HistoricalSelectionIntegrityTest.event("approved",
                record("opener", HistoricalSelectionIntegrityTest.party(OPENER),
                        "proposal", record("kind", text("proposal"), "url", text("https://github.com/" + REPO + "/pull/" + PARENT)),
                        "sourceSnapshot", record("observation", observation(observed(PARENT, false, true)))))));
    }

    SourceOpenerLedger.Rpc rpc() {
        return new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) throws java.io.IOException {
                return reachable(entity);
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
                var command = request.getCommands().getCommands(0);
                if (command.hasCreate()) {
                    rows.put(HistoricalRoundBindingLedger.BINDING, List.of(HistoricalSelectionIntegrityTest.event("bound",
                            ValueOuterClass.Value.newBuilder().setRecord(command.getCreate().getCreateArguments()).build())));
                    return;
                }
                assertEquals("ProposeAgenda", command.getExercise().getChoice());
                var args = command.getExercise().getChoiceArgument().getRecord();
                String id = IntakeLedger.text(args, "roundId");
                dispatches.add(id);
                if (crash) throw new AssertionError("process died");
                if (raced) {
                    raced = false;
                    var winner = args.toBuilder();
                    for (int i = 0; i < winner.getFieldsCount(); i++) if (winner.getFields(i).getLabel().equals("roundId"))
                        winner.setFields(i, winner.getFields(i).toBuilder().setValue(text(id + "-winner")));
                    opened.add(winner.build());
                    commit(winner.build());
                    add("SourceRoundHead", "head", record("opener", HistoricalSelectionIntegrityTest.party(OPENER),
                            "number", integer(540), "latest", text(id + "-winner")));
                    throw new java.io.IOException("milestone must link latest round");
                }
                if (id.equals(ambiguousRound)) {
                    if (definiteRejection) {
                        var status = com.google.rpc.Status.newBuilder().setCode(io.grpc.Status.Code.DEADLINE_EXCEEDED.value())
                                .addDetails(com.google.protobuf.Any.pack(com.google.rpc.ErrorInfo.newBuilder()
                                        .setReason("REQUEST_DEADLINE_EXCEEDED").build())).build();
                        var trailers = new io.grpc.Metadata();
                        trailers.put(io.grpc.Metadata.Key.of("grpc-status-details-bin", io.grpc.Metadata.BINARY_BYTE_MARSHALLER), status.toByteArray());
                        // The production RPC wraps every status failure in this IOException.
                        throw new java.io.IOException("opener submission uncertain; proof only",
                                io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException(trailers));
                    }
                    lost = args;
                    throw new java.io.IOException("ambiguous submission");
                }
                opened.add(args);
                commit(args);
            }
        };
    }

    void add(String entity, String cid, ValueOuterClass.Value record) {
        var all = new ArrayList<>(rows.getOrDefault(entity, List.of()));
        all.add(HistoricalSelectionIntegrityTest.event(cid, record));
        rows.put(entity, all);
    }

    /** Receipt, action and proposal of the submitted round, kept beside those of every earlier one. */
    void commit(ValueOuterClass.Record args) throws java.io.IOException {
        int n = opened.size();
        var opener = HistoricalSelectionIntegrityTest.party(OPENER);
        var source = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
        var agenda = IntakeLedger.field(args, "agenda");
        var authority = IntakeLedger.field(args, "authority");
        var roundId = IntakeLedger.field(args, "roundId");
        var action = ValueOuterClass.Value.newBuilder().setContractId("action-" + n).build();
        var snapshot = RoundAuthorityCodec.optional(record("sourceCid", IntakeLedger.field(source, "credentialCid"),
                "opener", opener, "observation", observationWire, "fingerprint", IntakeLedger.field(source, "expectedFingerprint"),
                "version", IntakeLedger.field(source, "expectedVersion"), "previousDigest", SourceOpenerLedger.none(),
                "evidenceDigest", text(SourceObservation.hash(BODY)), "pin", IntakeLedger.field(source, "pin"),
                "roundId", roundId, "originalProposal", IntakeLedger.field(source, "originalProposal"),
                "previousRound", IntakeLedger.field(source, "previousRound")));
        add("AgendaRoundReceipt", "receipt-" + n, record("opener", opener, "proposer", opener, "roundId", roundId,
                "baseVersion", integer(0), "agenda", agenda, "actionCid", action, "authority", authority,
                "sourceSnapshot", snapshot));
        add("AgendaAction", "action-" + n, record("opener", opener, "baseVersion", integer(0), "agenda", agenda,
                "authority", authority, "sourceSnapshot", snapshot));
        var subject = agenda.getVariant().getValue().getRecord();
        add("AgendaProposal", "proposal-" + n, record("opener", opener, "proposer", opener, "actionCid", action,
                "subject", record("url", IntakeLedger.field(subject, "url"), "body", IntakeLedger.field(subject, "contentVersion")),
                "authority", authority, "sourceSnapshot", snapshot, "roundId", roundId,
                "closesAt", IntakeLedger.field(args, "closesAt")));
    }

    List<String> rounds() throws Exception {
        var out = new ArrayList<String>();
        for (var args : opened) out.add(IntakeLedger.text(args, "roundId"));
        return out;
    }

    void assertExternal(int index, String url, long creation, String openedAt, String closedAt) throws Exception {
        var args = opened.get(index);
        var closed = closedAt == null ? null : Instant.parse(closedAt);
        assertEquals(RoundAuthorityCodec.external(url, creation, Instant.parse(openedAt), closed),
                IntakeLedger.field(args, "authority"));
        assertEquals(Optional.ofNullable(closed), ServiceLedgerValues.closesAt(args));
        assertFalse(IntakeLedger.field(IntakeLedger.field(args, "source").getOptional().getValue().getRecord(),
                "previousRound").getOptional().hasValue(), "sibling votes carry no lineage");
    }

    @Test void aDefiniteRejectionDoesNotStopItsSiblingAndIsRetriedOncePerRun() throws Exception {
        proposal270(true);
        String rejected = round(270, 6645808910L), sibling = round(270, 7263065022L);
        ambiguousRound = rejected;
        definiteRejection = true;
        try (var harness = new Harness(270, false, false)) {
            assertEquals("blocked", harness.run());
            assertEquals(List.of(sibling), rounds());
            assertEquals(SourceOpenerQueue.State.queued, harness.queue.snapshot().getFirst().state());
            harness.replay();
            assertEquals(List.of(rejected, sibling, rejected), dispatches);
            ambiguousRound = null;
            assertEquals("opened", harness.run());
            harness.replay();
            assertEquals(List.of(rejected, sibling, rejected, rejected), dispatches);
            assertEquals(List.of(sibling, rejected), rounds());
        }
    }

    /** The real round-opener command over this fixture's GitHub and ledger. */
    void roundOpener(long number) throws Exception {
        seed(number, milestones, merged);
        var server = new SourceCatalogueLedgerTest.Server();
        for (var event : rows.get("SourceObservationCredential")) server.active.add(event.toBuilder()
                .setTemplateId(IntakeLedger.id(PKG, SourceOpenerLedger.CREDENTIAL, "SourceObservationCredential"))
                .clearWitnessParties().addWitnessParties(OPENER).build());
        if (!rights) rows.remove("RegisteredVotingRight");
        String[] args = {"--ledger", "6865", OPENER, PKG, PKG, "gov", "user", root.toRealPath().toString(),
                "proposals", "--batch", "3", "--size", "100"};
        if (milestones) {
            args = Arrays.copyOf(args, 10);
            args[8] = "milestones";
            args[9] = "--all";
        }
        RoundOpenerCli.run(args, Map.of(), new RoundOpenerCli.Connections() {
            public Clock clock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
            public SourceEvidenceCollector collector(Map<String, String> environment, Clock clock) {
                return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
                    if (revisedOnRead) server.active.clear();
                    return new SourceEvidenceFetch.Response(200,
                            github(uri.getPath(), number, milestones, merged).getBytes(StandardCharsets.UTF_8), "", "", Map.of());
                }, clock));
            }
            public SourceCatalogueLedger catalogue(int p, String o, String i, String d, String u, Path j) {
                return new SourceCatalogueLedger(o, d, i, u, j, server);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory, int p, String o, String i, String d, String gov, String u, Path j) {
                var proofs = new IntakeLedger(o, i, d, gov, u, j, r -> {}, (party, m, e) -> {
                    if (ledgerDown) throw new java.io.IOException("ledger unavailable");
                    return view(e);
                }, false);
                var rpc = rpc();
                return factory.opener(o, i, gov, u, new SourceOpenerLedger.Rpc() {
                    public Instant now() { return rpc.now(); }
                    public List<EventOuterClass.CreatedEvent> active(String m, String e) throws java.io.IOException {
                        if (ledgerDown) throw new java.io.IOException("ledger unavailable");
                        return rpc.active(m, e);
                    }
                    public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
                        if (ledgerDown) throw new java.io.IOException("ledger unavailable");
                        rpc.submit(request);
                    }
                }, proofs);
            }
        });
    }
    boolean rights = true, ledgerDown, merged, milestones;
    String pinnedPath = "proposals/p.md";
    /** The submission whose answer was lost; committing it later makes it land. */
    ValueOuterClass.Record lost;
    /** Field of the first vote's proposal the ledger reports wrongly, or null. */
    String tampered;
    static final List<String> TAMPERED = List.of("actionCid", "subject", "subjectBody", "sourceSnapshot", "opener",
            "proposer", "closesAt", "authority", "duplicate");

    /** The ledger fails from the first GitHub read of a run on, so after the batch chose its sources. */
    boolean downOnRead;
    List<EventOuterClass.CreatedEvent> reachable(String entity) throws java.io.IOException {
        if (ledgerDown) throw new java.io.IOException("ledger unavailable");
        return view(entity);
    }
    List<EventOuterClass.CreatedEvent> view(String entity) {
        var all = rows.getOrDefault(entity, List.of());
        if (tampered == null || !entity.equals("AgendaProposal")) return all;
        var out = new ArrayList<EventOuterClass.CreatedEvent>();
        for (var event : all) {
            var args = event.getCreateArguments().toBuilder();
            boolean target = args.getFieldsList().stream().anyMatch(f -> f.getValue().getText().equals(round(270, 6645808910L)));
            if (target && tampered.equals("duplicate")) out.add(event);
            else if (target) for (int i = 0; i < args.getFieldsCount(); i++)
                if (args.getFields(i).getLabel().equals(tampered.equals("subjectBody") ? "subject" : tampered))
                    args.setFields(i, args.getFields(i).toBuilder().setValue(wrong()));
            out.add(event.toBuilder().setCreateArguments(args).build());
        }
        return out;
    }
    ValueOuterClass.Value wrong() {
        String url = "https://github.com/" + REPO + "/pull/270";
        return switch (tampered) {
            case "actionCid" -> ValueOuterClass.Value.newBuilder().setContractId("wrong-action").build();
            case "subject" -> record("url", text("https://wrong.invalid"), "body", text("wrong"));
            case "subjectBody" -> record("url", text(url), "body", text("wrong-fingerprint"));
            case "sourceSnapshot" -> SourceOpenerLedger.none();
            case "authority" -> RoundAuthorityCodec.external(url, 999, Instant.parse(FIRST_OPENED), null);
            case "closesAt" -> RoundAuthorityCodec.optional(ValueOuterClass.Value.newBuilder().setTimestamp(1).build());
            default -> HistoricalSelectionIntegrityTest.party("wrong-party");
        };
    }
    /** Runs round-opener and returns what it printed; it must end non-zero exactly when told to. */
    String printed(boolean fails, String label) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var old = System.out;
        System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            if (fails) assertThrows(java.io.IOException.class, () -> roundOpener(milestones ? 540 : 270), label);
            else roundOpener(milestones ? 540 : 270);
        } finally { System.setOut(old); }
        return out.toString(StandardCharsets.UTF_8);
    }
    SourceOpenerQueue.State stored(String id) throws Exception {
        try (var harness = new Harness(270, false, false)) {
            return harness.queue.snapshot().stream().filter(r -> r.binding().roundId().equals(id)).findFirst().orElseThrow().state();
        }
    }

    /** One production batch over this fixture's GitHub and ledger, returning its exit code. */
    int batch(StringBuilder printed) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var old = System.out;
        System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        try (var harness = new Harness(270, false, false)) {
            // Port 1 and no delegation settings: nothing here can reach a real ledger.
            var config = new Intake.LifecycleConfig(1, OPENER, PKG, PKG, "gov", "user", root.toRealPath(), null,
                    "--automatic-source", Map.of(), Clock.fixed(NOW, ZoneOffset.UTC));
            var summary = Intake.batchDriver(config, new IntakeBatchConfig("proposals", 1, 50), harness.ledger, harness.queue,
                    harness.scheduler).run();
            System.out.println(summary.summaryLine());
            return summary.exitCode();
        } finally {
            System.setOut(old);
            printed.append(out.toString(StandardCharsets.UTF_8));
        }
    }

    @Test void batchRefusesATamperedRoundFromEveryStateAndOpensTheSibling() throws Exception {
        var base = root;
        String first = round(270, 6645808910L), sibling = round(270, 7263065022L);
        for (String from : List.of("new", "uncertain", "open")) for (String field : TAMPERED) {
            String label = from + " " + field;
            root = java.nio.file.Files.createDirectory(base.resolve("batch-" + from + "-" + field));
            rows.clear(); opened.clear(); comments.clear(); dispatches.clear();
            vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
            close(270, 7178466958L, FIRST_CLOSED, "failed");
            tampered = from.equals("uncertain") ? field : null;
            assertEquals(from.equals("uncertain") ? 2 : 0, batch(new StringBuilder()), label);
            if (from.equals("new")) root = java.nio.file.Files.createDirectory(root.resolve("fresh"));
            tampered = field;
            vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
            for (int run = 0; run < 2; run++) {
                var printed = new StringBuilder();
                int exit = batch(printed);
                String out = printed.toString();
                assertEquals(from.equals("open") ? 3 : 2, exit, label + out);
                assertTrue(out.contains("round=" + first + " outcome=" + (from.equals("open") ? "blocked"
                        : from.equals("new") ? "not_sent" : "submission_uncertain")), label + out);
                assertTrue(out.contains("round=" + sibling + " outcome=" + (run == 0 ? "opened" : "already_open")), label + out);
                assertTrue(out.contains("round=" + first + " reason=ledger_evidence_unreadable"), label + " run " + run + out);
                assertEquals(List.of(first, sibling), dispatches, label);
                if (from.equals("uncertain")) assertEquals(SourceOpenerQueue.State.submission_uncertain, stored(first), label);
                if (from.equals("new")) assertEquals(SourceOpenerQueue.State.queued, stored(first), label);
            }
            tampered = null;
            var recovered = new StringBuilder();
            assertEquals(0, batch(recovered), label + recovered);
            assertEquals(List.of(first, sibling), dispatches, label);
        }
    }

    @Test void batchReconcilesAnUncertainRoundWithNothingQueued() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        tampered = "sourceSnapshot";
        assertEquals(2, batch(new StringBuilder()));
        tampered = null;
        assertEquals(0, batch(new StringBuilder()), "the ledger proves the round now");
        assertEquals(1, dispatches.size());
    }

    @Test void batchFailsWhileTheLedgerIsUnavailableAndEveryRowRecovers() throws Exception {
        String open = round(270, 6645808910L), pending = round(270, 7263065022L);
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        close(270, 7178466958L, FIRST_CLOSED, "failed");
        assertEquals(0, batch(new StringBuilder()));
        vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
        ambiguousRound = pending;
        definiteRejection = true;
        assertEquals(2, batch(new StringBuilder()));
        ambiguousRound = null;
        for (int run = 0; run < 2; run++) {
            downOnRead = true;
            assertEquals(3, batch(new StringBuilder()), "outage during the run " + run);
            assertThrows(java.io.IOException.class, () -> batch(new StringBuilder()), "outage from the start " + run);
            downOnRead = false;
            ledgerDown = false;
            assertEquals(SourceOpenerQueue.State.proven_open, stored(open));
            assertEquals(SourceOpenerQueue.State.queued, stored(pending));
            assertEquals(List.of(open, pending), dispatches);
        }
        assertEquals(0, batch(new StringBuilder()));
        assertEquals(List.of(open, pending, pending), dispatches);
        assertEquals(List.of(open, pending), rounds());
    }

    @Test void anOpenRoundWithNoLedgerProofIsNotCountedAsOpen() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        roundOpener(270);
        var receipts = rows.remove("AgendaRoundReceipt");
        assertTrue(printed(true, "missing receipt").contains("opened=0 already-open=0"));
        assertEquals(3, batch(new StringBuilder()));
        rows.put("AgendaRoundReceipt", receipts);
        assertTrue(printed(false, "receipt back").contains("already-open=1"));
        assertEquals(1, dispatches.size());
    }

    @Test void roundOpenerRefusesATamperedRoundFromEveryStateAndOpensTheSibling() throws Exception {
        var base = root;
        String first = round(270, 6645808910L), sibling = round(270, 7263065022L);
        for (String from : List.of("new", "uncertain", "open")) for (String field : TAMPERED) {
            String label = from + " " + field;
            root = java.nio.file.Files.createDirectory(base.resolve(from + "-" + field));
            rows.clear(); opened.clear(); comments.clear(); dispatches.clear();
            tampered = null;
            vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
            close(270, 7178466958L, FIRST_CLOSED, "failed");
            if (from.equals("uncertain")) {
                tampered = field;
                printed(true, label);
                assertEquals(SourceOpenerQueue.State.submission_uncertain, stored(first), label);
            } else printed(false, label);
            if (from.equals("new")) root = java.nio.file.Files.createDirectory(root.resolve("fresh"));
            tampered = field;
            vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
            for (int run = 0; run < 2; run++) {
                String out = printed(true, label);
                assertTrue(out.lines().anyMatch(line -> line.contains("round=" + first + " ") && line.contains("reason=")), label + out);
                assertTrue(out.contains(run == 0 ? "opened=1 already-open=0" : "opened=0 already-open=1"), label + out);
                assertEquals(List.of(first, sibling), dispatches, label);
                assertEquals(SourceOpenerQueue.State.proven_open, stored(sibling), label);
                var state = stored(first);
                if (from.equals("uncertain")) assertEquals(SourceOpenerQueue.State.submission_uncertain, state, label);
                else if (from.equals("new")) assertNotEquals(SourceOpenerQueue.State.proven_open, state, label);
            }
            tampered = null;
            printed(false, label + " recovered");
            assertEquals(List.of(first, sibling), dispatches, label);
            assertEquals(SourceOpenerQueue.State.proven_open, stored(first), label);
        }
    }

    /** The catalogued source is replaced while round-opener reads it. */
    boolean revisedOnRead;

    @Test void roundOpenerFailsWhenTheSourceChangesDuringTheRunAndOpensItNextTime() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        revisedOnRead = true;
        assertThrows(java.io.IOException.class, () -> roundOpener(270));
        assertTrue(dispatches.isEmpty());
        revisedOnRead = false;
        roundOpener(270);
        assertEquals(List.of(round(270, 6645808910L)), dispatches);
    }

    @Test void roundOpenerFailsWhileTheLedgerIsUnavailableAndThenRecovers() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        rights = false;
        assertThrows(java.io.IOException.class, () -> roundOpener(270));
        rights = true;
        ledgerDown = true;
        for (int run = 0; run < 2; run++) assertThrows(java.io.IOException.class, () -> roundOpener(270), "run " + run);
        assertTrue(dispatches.isEmpty());
        ledgerDown = false;
        roundOpener(270);
        roundOpener(270);
        assertEquals(List.of(round(270, 6645808910L)), dispatches);
        assertEquals(dispatches, rounds());
    }

    @Test void roundOpenerFailsAfterAnUncertainSubmissionButStillOpensTheSibling() throws Exception {
        proposal270(true);
        ambiguousRound = round(270, 6645808910L);
        for (int run = 0; run < 2; run++) {
            assertThrows(java.io.IOException.class, () -> roundOpener(270), "run " + run);
            assertEquals(List.of(round(270, 7263065022L)), rounds());
        }
        assertEquals(2, dispatches.size(), "an uncertain vote is never resent");
    }

    @Test void roundOpenerFailsWhileAVoteIsNotSentAndNotForACancelledOrOpenOne() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        rights = false;
        assertThrows(java.io.IOException.class, () -> roundOpener(270));
        cancel(270, 7178466958L, FIRST_CLOSED);
        rights = true;
        roundOpener(270);
        assertTrue(dispatches.isEmpty());
        vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
        roundOpener(270);
        roundOpener(270);
        assertEquals(List.of(round(270, 7263065022L)), dispatches);
    }

    @Test void roundOpenerKeepsFailingForABlockedVote() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        roundOpener(270);
        var receipt = rows.get("AgendaRoundReceipt").getFirst();
        var tampered = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < tampered.getFieldsCount(); i++) if (tampered.getFields(i).getLabel().equals("baseVersion"))
            tampered.setFields(i, tampered.getFields(i).toBuilder().setValue(integer(7)));
        rows.put("AgendaRoundReceipt", List.of(receipt.toBuilder().setCreateArguments(tampered).build()));
        root = java.nio.file.Files.createDirectory(root.resolve("fresh-journal"));
        for (int run = 0; run < 2; run++) assertThrows(java.io.IOException.class, () -> roundOpener(270), "run " + run);
        assertEquals(1, dispatches.size());
    }

    @Test void aCrashAfterTheLatchStaysUncertainAndIsNeverResent() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        crash = true;
        try (var harness = new Harness(270, false, false)) {
            assertThrows(AssertionError.class, harness::run);
        }
        crash = false;
        try (var harness = new Harness(270, false, false)) {
            assertEquals("proof-pending", harness.run());
            assertEquals(SourceOpenerQueue.State.submission_uncertain, harness.queue.snapshot().getFirst().state());
            assertEquals(1, dispatches.size());
        }
    }
    boolean crash;

    @Test void aRoleRefusalLeavesTheVoteRetryable() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        try (var harness = new Harness(270, false, false)) {
            harness.ledger.guardWorker(new WorkerRoleFactory(WorkerRole.ROUND_OPENER, OPENER, Set.of(), Set.of("b".repeat(64))));
            assertEquals("blocked", harness.run());
            assertEquals(SourceOpenerQueue.State.queued, harness.queue.snapshot().getFirst().state());
            assertTrue(dispatches.isEmpty());
        }
        try (var harness = new Harness(270, false, false)) {
            harness.ledger.guardWorker(new WorkerRoleFactory(WorkerRole.ROUND_OPENER, OPENER, Set.of(), Set.of(PKG)));
            assertEquals("opened", harness.run());
            assertEquals(List.of(round(270, 6645808910L)), dispatches);
        }
    }

    @Test void anAmbiguousDispatchDoesNotStopItsSiblingOrGetResent() throws Exception {
        proposal270(true);
        ambiguousRound = round(270, 6645808910L);
        try (var harness = new Harness(270, false, false)) {
            try { harness.run(); } catch (java.io.IOException expected) { }
            assertEquals(List.of(round(270, 7263065022L)), rounds());
            try { harness.replay(); } catch (java.io.IOException expected) { }
            assertEquals(List.of(ambiguousRound, round(270, 7263065022L)), dispatches);
        }
    }

    @Test void renewalRecoversAQueuedVoteWithoutNewGitHubActivity() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        try (var harness = new Harness(270, false, false)) {
            var rights = rows.remove("RegisteredVotingRight");
            assertEquals("blocked", harness.run());
            assertEquals(SourceOpenerQueue.State.queued, harness.queue.snapshot().getFirst().state());
            assertTrue(dispatches.isEmpty());
            harness.scheduler.admit(IntakeIncrementalAdmit.NEW).admissionBoundary(270);
            rows.put("RegisteredVotingRight", rights);
            assertEquals("opened", harness.run());
            harness.run();
            assertEquals(List.of(round(270, 6645808910L)), dispatches);
            assertEquals(dispatches, rounds());
        }
    }

    @Test void expiredRightsDoNotLatchAnExternalSubmissionAndRenewalOpensBothVotes() throws Exception {
        proposal270(true);
        try (var harness = new Harness(270, false, false)) {
            var rights = rows.remove("RegisteredVotingRight");
            try { harness.run(); } catch (java.io.IOException expected) { }
            assertTrue(opened.isEmpty());
            assertTrue(harness.queue.snapshot().stream().noneMatch(row ->
                    row.state() == SourceOpenerQueue.State.submission_uncertain));
            rows.put("RegisteredVotingRight", rights);
            harness.replay();
            assertEquals(List.of(round(270, 6645808910L), round(270, 7263065022L)), rounds());
        }
    }

    @Test void bothClosedVotesOfOneProposalOpenInOneRunAndReplayOpensNothing() throws Exception {
        for (boolean merged : new boolean[]{false, true}) {
            var base = root;
            root = java.nio.file.Files.createDirectory(base.resolve("merged-" + merged));
            rows.clear(); opened.clear(); comments.clear();
            proposal270(true);
            try (var harness = new Harness(270, false, merged)) {
                harness.run();
                assertEquals(List.of(round(270, 6645808910L), round(270, 7263065022L)), rounds(), () -> logs.toString());
                assertExternal(0, "https://github.com/" + REPO + "/pull/270", 6645808910L, FIRST_OPENED, FIRST_CLOSED);
                assertExternal(1, "https://github.com/" + REPO + "/pull/270", 7263065022L, SECOND_OPENED, SECOND_CLOSED);
                harness.replay();
                assertEquals(2, opened.size(), "replay submits nothing");
            }
            root = base;
        }
    }

    @Test void anActiveSecondVoteOpensBesideTheClosedFirstWithoutACloseDate() throws Exception {
        proposal270(false);
        try (var harness = new Harness(270, false, false)) {
            harness.run();
            assertEquals(List.of(round(270, 6645808910L), round(270, 7263065022L)), rounds(), () -> logs.toString());
            assertExternal(1, "https://github.com/" + REPO + "/pull/270", 7263065022L, SECOND_OPENED, null);
            close(270, 7895085721L, SECOND_CLOSED, "passed");
            harness.replay();
            assertEquals(2, opened.size(), "a source closure after opening submits nothing");
        }
    }

    @Test void aVoteCreatedAfterTheFirstRoundOpenedStillOpens() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        close(270, 7178466958L, FIRST_CLOSED, "passed");
        try (var harness = new Harness(270, false, false)) {
            harness.run();
            assertEquals(List.of(round(270, 6645808910L)), rounds(), () -> logs.toString());
            vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
            harness.replay();
            assertEquals(List.of(round(270, 6645808910L), round(270, 7263065022L)), rounds(), () -> logs.toString());
        }
    }

    @Test void bothVotesOfOneMilestoneOpenInOneRun() throws Exception {
        vote(540, 100L, 101L, FIRST_OPENED);
        close(540, 102L, FIRST_CLOSED, "passed");
        vote(540, 200L, 201L, SECOND_OPENED);
        try (var harness = new Harness(540, true, false)) {
            harness.run();
            assertEquals(List.of(REPO + "/issues/540/comments/100/vote/101", REPO + "/issues/540/comments/200/vote/201"),
                    rounds(), () -> logs.toString());
            assertExternal(0, "https://github.com/" + REPO + "/issues/540", 101L, FIRST_OPENED, FIRST_CLOSED);
            assertExternal(1, "https://github.com/" + REPO + "/issues/540", 201L, SECOND_OPENED, null);
            harness.replay();
            assertEquals(2, opened.size(), "replay submits nothing");
        }
    }

    @Test void aVoteCancelledBeforeDiscoveryOpensNothingAndNeverGoesHistorical() throws Exception {
        for (boolean merged : new boolean[]{false, true}) {
            var base = root;
            root = java.nio.file.Files.createDirectory(base.resolve("cancelled-" + merged));
            rows.clear(); comments.clear();
            vote(91, 6881232000L, 6881232025L, FIRST_OPENED);
            cancel(91, 7379628061L, FIRST_CLOSED);
            try (var harness = new Harness(91, false, merged)) {
                harness.run();
                assertEquals(List.of(), rounds());
                assertFalse(rows.containsKey(HistoricalRoundBindingLedger.BINDING), "no historical fallback");
                assertTrue(harness.queue.snapshot().isEmpty());
            }
            root = base;
        }
    }

    @Test void trustedCancellationTerminatesOnlyTheNeverDispatchedVote() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        try (var harness = new Harness(270, false, false)) {
            var rights = rows.remove("RegisteredVotingRight");
            harness.run();
            assertEquals(SourceOpenerQueue.State.queued, harness.queue.snapshot().getFirst().state());
            var evidence = List.copyOf(comments);
            comments.clear();
            harness.replay();
            assertEquals(SourceOpenerQueue.State.queued, harness.queue.snapshot().getFirst().state());
            comments.addAll(evidence);
            cancel(270, 7379628061L, FIRST_CLOSED);
            rows.put("RegisteredVotingRight", rights);
            harness.replay();
            assertEquals("source_vote_cancelled", harness.queue.snapshot().getFirst().reason());
            assertTrue(dispatches.isEmpty());
        }
    }

    @Test void trustedCancellationDoesNotSettleAnAmbiguousDispatch() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        ambiguousRound = round(270, 6645808910L);
        try (var harness = new Harness(270, false, false)) {
            harness.run();
            cancel(270, 7379628061L, FIRST_CLOSED);
            harness.replay();
            assertEquals(SourceOpenerQueue.State.submission_uncertain, harness.queue.snapshot().getFirst().state());
            assertEquals(List.of(ambiguousRound), dispatches);
        }
    }

    @Test void aCancellationAfterOpeningIsLoggedAndChangesNothing() throws Exception {
        proposal270(false);
        try (var harness = new Harness(270, false, false)) {
            harness.run();
            var before = Map.copyOf(rows);
            var queued = harness.queue.snapshot();
            assertEquals(2, opened.size(), () -> logs.toString());
            cancel(270, 7895085721L, SECOND_CLOSED);
            harness.replay();
            assertEquals(2, opened.size());
            assertEquals(before, rows);
            assertEquals(queued, harness.queue.snapshot());
            assertTrue(logs.stream().anyMatch(line -> line.contains("source vote cancelled after opening round="
                    + round(270, 7263065022L))), () -> logs.toString());
        }
    }

    @Test void aMergedProposalWithoutGitVoteStillOpensOneHistoricalRound() throws Exception {
        champion = false;
        try (var harness = new Harness(150, false, true)) {
            harness.run();
            assertEquals(List.of(REPO + "/pull/150"), rounds(), () -> logs.toString());
            assertEquals(RoundAuthorityCodec.ATTESTED, RoundAuthorityCodec.of(opened.getFirst()));
            harness.replay();
            assertEquals(1, opened.size());
        }
    }

    static final String NATIVE = REPO + "/pull/270";

    /** Leaves one round of PR 270 that is not a GitVote round in the journal. */
    void nativeRow(boolean currentRevision, boolean submitted) throws Exception {
        var source = new SourceOpenerQueueTest();
        var ready = !currentRevision ? source.ready(270) : new SourceEvidenceCollector(new SourceEvidenceFetch(
                (uri, etag) -> new SourceEvidenceFetch.Response(200, github(uri.getPath(), 270, false, false)
                        .getBytes(StandardCharsets.UTF_8), "", "", Map.of()), Clock.fixed(NOW, ZoneOffset.UTC)))
                .readyProposal(270, NOW).orElseThrow();
        if (currentRevision) try (var harness = new Harness(270, false, false)) {
            harness.queue.enqueue(ready, harness.ledger.bind(ready));
            ambiguousRound = NATIVE;
            if (submitted) assertThrows(java.io.IOException.class, harness.queue::tick);
            ambiguousRound = null;
        } else {
            var ledger = new SourceOpenerQueueTest.Ledger();
            ledger.lose = true;
            try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21), Clock.fixed(NOW, ZoneOffset.UTC))) {
                queue.enqueue(ready, source.binding(ready));
                if (submitted) assertThrows(java.io.IOException.class, queue::tick);
            }
        }
        assertEquals(submitted ? SourceOpenerQueue.State.submission_uncertain : SourceOpenerQueue.State.queued, stored(NATIVE));
    }

    @Test void anOldUnsentNativeRowNeverHidesANewVoteAndFailsTheRunOnlyWithoutOne() throws Exception {
        nativeRow(false, false);
        for (int run = 0; run < 2; run++) printed(true, "no vote replaces the unsent round, run " + run);
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        for (int run = 0; run < 2; run++) {
            String out = printed(false, "run " + run);
            assertTrue(out.contains(run == 0 ? "opened=1 already-open=0" : "opened=0 already-open=1"), out);
        }
        assertEquals(List.of(round(270, 6645808910L)), dispatches);
    }

    @Test void anUncertainNativeRowNeverHidesANewVoteAndKeepsTheRunFailing() throws Exception {
        var base = root;
        for (boolean current : new boolean[] {false, true}) {
            String label = "current revision " + current;
            root = java.nio.file.Files.createDirectory(base.resolve("uncertain-" + current));
            rows.clear(); opened.clear(); comments.clear(); dispatches.clear();
            nativeRow(current, true);
            dispatches.clear();
            vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
            for (int run = 0; run < 2; run++) {
                String out = printed(true, label);
                assertTrue(out.contains(run == 0 ? "opened=1 already-open=0" : "opened=0 already-open=1"), label + out);
                assertEquals(List.of(round(270, 6645808910L)), dispatches, label + ": the uncertain round is never resent");
                assertEquals(SourceOpenerQueue.State.submission_uncertain, stored(NATIVE), label);
            }
        }
    }

    @Test void aNativeRowSettledByReconciliationDoesNotHideANewVote() throws Exception {
        nativeRow(true, true);
        opened.add(lost);
        commit(lost);
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        String out = printed(false, "settled");
        assertTrue(out.contains("opened=1"), out);
        assertEquals(SourceOpenerQueue.State.proven_open, stored(NATIVE));
        printed(false, "replay");
        assertEquals(List.of(NATIVE, round(270, 6645808910L)), dispatches);
    }

    @Test void aLedgerAttemptOfANativeRoundDoesNotHideANewVote() throws Exception {
        var base = root;
        for (String state : List.of("SourceAttemptLive", "SourceAttemptApproved", "SourceAttemptRejected", "ambiguous")) {
            root = java.nio.file.Files.createDirectory(base.resolve(state));
            rows.clear(); opened.clear(); comments.clear(); dispatches.clear();
            for (int i = 0; i < (state.equals("ambiguous") ? 2 : 1); i++) add("SourceAttemptLifecycle", "attempt-" + i,
                    record("opener", HistoricalSelectionIntegrityTest.party(OPENER), "number", integer(270), "kind", text("proposal"),
                            "latest", text(NATIVE), "state", ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder()
                                    .setConstructor(state.equals("ambiguous") ? "SourceAttemptLive" : state)).build()));
            vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
            for (int run = 0; run < 2; run++) printed(state.equals("ambiguous"), state);
            assertEquals(List.of(round(270, 6645808910L)), dispatches, state);
        }
    }

    @Test void anUnsettledVoteIsCountedAsWaitingAndOpensOnceItSettles() throws Exception {
        for (boolean openSibling : new boolean[] {false, true}) {
            if (openSibling) {
                vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
                close(270, 7178466958L, FIRST_CLOSED, "failed");
                printed(false, "sibling");
            }
            comments.add(comment(270, 7263065000L, "/vote", "2026-05-01T10:00:00Z", false));
            String out = printed(false, "waiting");
            assertTrue(out.contains("already-open=" + (openSibling ? 1 : 0) + " ineligible=0 waiting=1 held=0 failed=0"), out);
            var batch = new StringBuilder();
            assertEquals(0, batch(batch), batch.toString());
            assertTrue(batch.toString().contains(" gitvote_waiting=1"), batch.toString());
            comments.removeLast();
            assertFalse(printed(false, "nothing waits").contains("waiting=1"));
        }
        vote(270, 7263065000L, 7263065022L, SECOND_OPENED);
        assertTrue(printed(false, "settled").contains("opened=1 already-open=1"));
        assertEquals(List.of(round(270, 6645808910L), round(270, 7263065022L)), dispatches);
    }

    @Test void anInvalidPinOfAnEligibleVoteFailsUntilItIsCorrected() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        pinnedPath = "proposals/../p.md";
        for (int run = 0; run < 2; run++) {
            assertTrue(printed(true, "invalid pin").contains("waiting=0"));
            var out = new StringBuilder();
            assertEquals(3, batch(out), out.toString());
        }
        pinnedPath = "proposals/p.md";
        printed(false, "corrected");
        assertEquals(List.of(round(270, 6645808910L)), dispatches);
        pinnedPath = "proposals/../p.md";
        var out = new StringBuilder();
        assertEquals(0, batch(out), "an opened vote needs no new pin " + out);
    }

    @Test void anUnreadableEditHistoryFailsInsteadOfWaiting() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        comments.add(comment(270, 6645809000L, "a remark", FIRST_OPENED, false)
                .replace("\"updated_at\":\"" + FIRST_OPENED, "\"updated_at\":\"" + FIRST_CLOSED));
        assertTrue(printed(true, "edit history").contains("waiting=0"));
        var out = new StringBuilder();
        assertEquals(3, batch(out), out.toString());
        assertTrue(dispatches.isEmpty());
    }

    @Test void aHistoricalDecisionWithoutAConfiguredIdentityIsIneligibleNotFailed() throws Exception {
        merged = true;
        String out = printed(false, "no identity");
        assertTrue(out.contains("historical opening identity not configured subject=#270"), out);
        assertTrue(out.contains("ineligible=1"), out);
        assertTrue(dispatches.isEmpty());
    }

    @Test void aLaterFullRunStillReportsARoundBlockedEarlier() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        roundOpener(270);
        var receipt = rows.get("AgendaRoundReceipt").getFirst();
        var changed = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < changed.getFieldsCount(); i++) if (changed.getFields(i).getLabel().equals("baseVersion"))
            changed.setFields(i, changed.getFields(i).toBuilder().setValue(integer(7)));
        rows.put("AgendaRoundReceipt", List.of(receipt.toBuilder().setCreateArguments(changed).build()));
        root = java.nio.file.Files.createDirectory(root.resolve("fresh-journal"));
        for (int run = 0; run < 3; run++) try (var harness = new Harness(270, false, false)) {
            assertEquals("blocked", harness.scheduler.fullCycle(null), "run " + run);
        }
        logs.clear();
        try (var harness = new Harness(270, false, false)) { harness.run(); }
        assertTrue(logs.stream().anyMatch(line -> line.contains("blocked_rounds=1")), logs.toString());
        assertEquals(1, dispatches.size());
    }

    /** Another opener wins the milestone head while this process submits. */
    boolean raced;

    @Test void fullRetriesANativeMilestoneAfterAHeadChangeAndNeverSendsItTwice() throws Exception {
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        raced = true;
        try (var harness = new Harness(540, true, false)) {
            assertEquals("idle", harness.scheduler.fullCycle(null), () -> logs.toString());
            var row = harness.queue.snapshot().getFirst();
            assertFalse(SourceOpenerQueue.external(row.binding()));
            assertEquals("milestone already has a vote; comment retained as evidence", row.reason());
            assertEquals(1, dispatches.size());
        }
    }

    @Test void anIncrementalCycleReportsAPendingHeadRetry() throws Exception {
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        raced = true;
        try (var harness = new Harness(540, true, false)) {
            assertEquals("head-retry", harness.run());
            harness.run();
            assertEquals(1, dispatches.size());
        }
    }

    @Test void aMilestoneVoteWithAnUnusableCommandFailsButItsSiblingOpens() throws Exception {
        vote(540, 100L, 101L, FIRST_OPENED);
        close(540, 102L, FIRST_CLOSED, "passed");
        vote(540, 200L, 201L, SECOND_OPENED);
        comments.set(0, comments.getFirst().replace("/issues/540#", "/wrong/540#"));
        try (var harness = new Harness(540, true, false)) {
            assertEquals("blocked", harness.scheduler.fullCycle(null), () -> logs.toString());
            assertEquals(List.of(REPO + "/issues/540/comments/200/vote/201"), rounds());
            assertEquals(java.util.Set.of(540L), harness.scheduler.batchCycleOfKind(List.of(540L), null, true).unusable());
        }
    }

    static final String NATIVE_MILESTONE = REPO + "/issues/540/comments/100";

    SourceOpenerQueue.Row milestoneRow() throws Exception {
        try (var harness = new Harness(540, true, false)) {
            return harness.queue.snapshot().stream().filter(r -> r.binding().roundId().equals(NATIVE_MILESTONE)).findFirst().orElseThrow();
        }
    }

    @Test void roundOpenerRetiresAnUnsentNativeMilestoneOnceItsGitVoteOpened() throws Exception {
        milestones = true;
        comments.add(comment(540, 100L, "/vote", "2026-03-01T10:00:00Z", false));
        try (var harness = new Harness(540, true, false)) { harness.scheduler.batchCycleOfKind(List.of(540L), null, true); }
        assertEquals(SourceOpenerQueue.State.queued, milestoneRow().state());
        comments.add(comment(540, 101L, "## Vote created\\n\\nvoting on (#540)", FIRST_OPENED, true));
        for (int run = 0; run < 2; run++) printed(false, "run " + run);
        assertEquals(List.of(NATIVE_MILESTONE + "/vote/101"), dispatches);
        assertEquals("milestone already has a vote; comment retained as evidence", milestoneRow().reason());
    }

    @Test void roundOpenerOpensTheVoteOfAnUncertainNativeMilestoneAndKeepsFailing() throws Exception {
        milestones = true;
        comments.add(comment(540, 100L, "/vote", "2026-03-01T10:00:00Z", false));
        ambiguousRound = NATIVE_MILESTONE;
        printed(true, "lost answer");
        comments.add(comment(540, 101L, "## Vote created\\n\\nvoting on (#540)", FIRST_OPENED, true));
        for (int run = 0; run < 2; run++) printed(true, "run " + run);
        assertEquals(List.of(NATIVE_MILESTONE, NATIVE_MILESTONE + "/vote/101"), dispatches);
        assertEquals(SourceOpenerQueue.State.submission_uncertain, milestoneRow().state());
    }

    @Test void roundOpenerRetriesANativeMilestoneAfterAHeadChangeWithinTheRun() throws Exception {
        milestones = true;
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        raced = true;
        for (int run = 0; run < 2; run++) printed(false, "run " + run);
        assertEquals(1, dispatches.size());
    }

    @Test void malformedVoteEvidenceFailsInsteadOfLookingIneligible() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        comments.add(comments.getFirst());
        assertTrue(printed(true, "duplicate comment id").contains("ineligible=0 waiting=0"));
        var out = new StringBuilder();
        assertEquals(3, batch(out), out.toString());
        assertTrue(dispatches.isEmpty());
        try (var harness = new Harness(270, false, false)) {
            assertEquals("blocked", harness.scheduler.fullCycle(null));
        }
    }

    int milestoneBatch(StringBuilder printed) throws Exception {
        var old = System.out;
        var out = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        try (var harness = new Harness(540, true, false)) {
            var config = new Intake.LifecycleConfig(1, OPENER, PKG, PKG, "gov", "user", root.toRealPath(), null,
                    "--automatic-source", Map.of(), Clock.fixed(NOW, ZoneOffset.UTC));
            var summary = Intake.batchDriver(config, new IntakeBatchConfig("milestones", 1, 50), harness.ledger, harness.queue,
                    harness.scheduler).run();
            System.out.println(summary.summaryLine());
            return summary.exitCode();
        } finally {
            System.setOut(old);
            printed.append(out.toString(StandardCharsets.UTF_8));
        }
    }

    @Test void aBatchAcceptsANativeMilestoneReplacedByItsOpenGitVote() throws Exception {
        comments.add(comment(540, 100L, "/vote", "2026-03-01T10:00:00Z", false));
        try (var harness = new Harness(540, true, false)) { harness.scheduler.batchCycleOfKind(List.of(540L), null, true); }
        comments.add(comment(540, 101L, "## Vote created\\n\\nvoting on (#540)", FIRST_OPENED, true));
        for (int run = 0; run < 2; run++) {
            var out = new StringBuilder();
            assertEquals(0, milestoneBatch(out), "run " + run + out);
        }
        assertEquals(List.of(NATIVE_MILESTONE + "/vote/101"), dispatches);
    }

    @Test void aBatchContinuesAfterAHeadRetryAndNeverSendsTwice() throws Exception {
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        raced = true;
        var out = new StringBuilder();
        assertEquals(3, milestoneBatch(out), "the milestone was opened by someone else " + out);
        assertEquals("milestone already has a vote; comment retained as evidence", milestoneRow().reason());
        assertEquals(1, dispatches.size());
    }

    @Test void fullDoesNotCompleteOverAVoteThatWasNeverSent() throws Exception {
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        try (var harness = new Harness(270, false, false)) { harness.scheduler.batchCycleOfKind(List.of(270L), null, false); }
        comments.add(comment(270, 7263065000L, "/vote", "2026-05-01T10:00:00Z", false));
        try (var harness = new Harness(270, false, false)) {
            assertEquals("blocked", harness.scheduler.fullCycle(null), () -> logs.toString());
            assertTrue(logs.stream().anyMatch(line -> line.contains("unsent_rounds=1")), logs.toString());
        }
        assertTrue(dispatches.isEmpty());
        comments.removeLast();
        try (var harness = new Harness(270, false, false)) { harness.scheduler.fullCycle(null); }
        assertEquals(List.of(round(270, 6645808910L)), dispatches);
    }

    /** Removes one round's contract of this kind from the fake ledger. */
    void forget(String entity, String id) {
        rows.put(entity, rows.get(entity).stream().filter(event -> event.getCreateArguments().getFieldsList().stream()
                .noneMatch(f -> f.getLabel().equals("roundId") && f.getValue().getText().equals(id))).toList());
    }

    @Test void anUnreadableUncertainNativeRoundFailsTheRunWhileTheVoteOpens() throws Exception {
        nativeRow(true, true);
        opened.add(lost);
        commit(lost);
        rows.remove("AgendaAction");
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        for (int run = 0; run < 2; run++) {
            String out = printed(true, "run " + run);
            assertTrue(out.contains("reconciliation failed"), out);
            assertTrue(out.contains(run == 0 ? "opened=1" : "already-open=1"), out);
            assertEquals(SourceOpenerQueue.State.submission_uncertain, stored(NATIVE));
            assertEquals(List.of(NATIVE, round(270, 6645808910L)), dispatches);
        }
    }

    @Test void anOpenNativeRoundWithoutLedgerProofIsNeverCountedAsOpen() throws Exception {
        nativeRow(true, true);
        opened.add(lost);
        commit(lost);
        vote(270, 6645808000L, 6645808910L, FIRST_OPENED);
        printed(false, "both open");
        forget("AgendaRoundReceipt", NATIVE);
        for (int run = 0; run < 2; run++) {
            String out = printed(true, "run " + run);
            assertTrue(out.contains("opened=0 already-open=1"), out);
            var batch = new StringBuilder();
            assertEquals(3, batch(batch), batch.toString());
            assertTrue(batch.toString().contains("round=" + NATIVE + " outcome=blocked"), batch.toString());
        }
        assertEquals(List.of(NATIVE, round(270, 6645808910L)), dispatches);
    }

    @Test void contradictoryVotesForANativeMilestoneFailEveryLifecycleOnEveryRun() throws Exception {
        milestones = true;
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        raced = true;
        try (var harness = new Harness(540, true, false)) { harness.run(); }
        var second = rows.get("AgendaRoundReceipt").getFirst().getCreateArguments().toBuilder();
        for (int i = 0; i < second.getFieldsCount(); i++) if (second.getFields(i).getLabel().equals("roundId"))
            second.setFields(i, second.getFields(i).toBuilder().setValue(text(NATIVE_MILESTONE + "-second")));
        add("AgendaRoundReceipt", "second", ValueOuterClass.Value.newBuilder().setRecord(second).build());
        root = java.nio.file.Files.createDirectory(root.resolve("fresh-journal"));
        for (int run = 0; run < 2; run++) {
            printed(true, "run " + run);
            assertEquals("milestone receipt reconciliation required", milestoneRow().reason());
            var out = new StringBuilder();
            assertEquals(3, milestoneBatch(out), out.toString());
            try (var harness = new Harness(540, true, false)) { assertEquals("blocked", harness.scheduler.fullCycle(null)); }
        }
        assertEquals(1, dispatches.size());
    }

    @Test void aNativeRoundWhoseEvidenceConflictsIsNeverSentAndFailsEveryLifecycle() throws Exception {
        milestones = true;
        comments.add(comment(540, 100L, "/vote", FIRST_OPENED, false));
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var ready = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> new SourceEvidenceFetch.Response(200,
                github(uri.getPath(), 540, true, false).getBytes(StandardCharsets.UTF_8), "", "", Map.of()), clock))
                .collectMilestones(540, NOW).ready().getFirst();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), new SourceOpenerQueueTest.Ledger(), Duration.ofDays(21), clock)) {
            queue.enqueue(ready, new SourceOpenerQueue.Binding(REPO, 540, "milestone", "older", 1, "a".repeat(64),
                    SourceObservation.hash(BODY), ready.roundId(), ready.eventAt(), ready.sourceId(), ready.pinJson(), "", "999"));
        }
        for (int run = 0; run < 2; run++) {
            printed(true, "run " + run);
            var out = new StringBuilder();
            assertEquals(2, milestoneBatch(out), out.toString());
            assertTrue(out.toString().contains(" not_sent=1"), out.toString());
            try (var harness = new Harness(540, true, false)) {
                assertThrows(java.io.IOException.class, () -> harness.scheduler.fullCycle(null));
            }
        }
        assertEquals(SourceOpenerQueue.State.queued, milestoneRow().state());
        assertTrue(dispatches.isEmpty());
    }
}
