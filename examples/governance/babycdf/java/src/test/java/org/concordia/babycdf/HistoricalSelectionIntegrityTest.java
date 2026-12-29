// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.daml.ledger.api.v2.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * Behavioural coverage of the two integrity properties, driven through the REAL
 * {@link SourceOpenerScheduler#automaticCycle} rather than a helper.
 *
 * <p>The GitHub boundary is the only thing replaced: a scripted {@link SourceEvidenceFetch} serves
 * the same endpoints the production collector calls, so the classifier, the champion gate, the
 * selection, the binding and the queue are all the real implementations. No network is used.
 *
 * <p>Property 1 (TOCTOU): selection classifies the capture taken before collection, while the round
 * binds a later re-read. If the proposal changes in between, including a change only in events or
 * comments that leaves every observation field identical, the historical policy must be withdrawn
 * and the champion rule must apply again.
 *
 * <p>Property 2 (no stale exemption): a cycle that selects historical and then fails must not leave
 * an exemption behind. A second cycle in which the proposal classifies ordinary must enforce the
 * champion requirement and must not open under the historical policy.
 */
class HistoricalSelectionIntegrityTest {

    @TempDir Path root;
    static final ObjectMapper JSON = new ObjectMapper();
    static final String OPENER = "opener";
    static final String DECIDER = "historical-decider";
    static final String CREDENTIAL = "credential-cid-1";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final long PROPOSAL = 197L;
    /**
     * The externally approved opening allowlist for this fixture. Opening is gated on it in
     * addition to classifier eligibility, so the subject under test is declared approved here.
     */
    static final java.util.Set<Long> APPROVED = java.util.Set.of(PROPOSAL);
    static final String SHA = "a".repeat(40);
    static final List<String> PRIMARIES =
            List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e");
    static final List<String> ALTERNATES = List.of("alt-a", "alt-b");

    /** Mutable script for one proposal, so a cycle can observe a changed proposal. */
    static final class Github {
        String mergedAt = "2026-04-27T23:59:59Z";
        long deciderId = HistoricalDecisionInputs.DECIDER_GITHUB_ID;
        int assignees = -1;          // negative: field absent entirely
        String extraEvent = "";      // e.g. a reopened event
        String extraComment = "";    // e.g. a trusted GitVote closure
        boolean failPulls = false;
        /** Files endpoint body, when set; otherwise one added proposal Markdown file. */
        String files = null;
        /** When true, the files endpoint fails, leaving the files evidence incomplete. */
        boolean filesUnavailable = false;
        /**
         * Body served to the collector's uncached {@code fresh()} re-read, when set: snapshot B.
         *
         * <p>Keyed off the head-tree fetch rather than a read count. The production order is
         * selection capture, then the collection's cached {@code /pulls} read, files, head tree,
         * and only then the uncached re-read, so "after the tree has been fetched" identifies it
         * exactly and does not depend on how many times anything else was read.
         */
        String freshOverride = null;
        boolean treeFetched = false;
        /** When true, a reopen event appears from the second events read onwards. */
        boolean reopenAfterFirstEventsRead = false;
        /** Assignee count reported ONLY by the uncached fresh() re-read, when non-negative. */
        int freshAssignees = -2;
        /** When true, a trusted GitVote closure appears from the second comments read onwards. */
        boolean closureAfterFirstCommentsRead = false;
        int commentsReads = 0;
        /** When true, an ETag revalidation is answered 304 so the cached body is reused. */
        boolean revalidateTo304 = false;
        String etagFor(String path) { return revalidateTo304 ? "\"etag-" + path.hashCode() + "\"" : ""; }
        int eventsReads = 0;
        int pullReads = 0;
        final List<String> seen = new ArrayList<>();

        String assigneesFragment() {
            if (assignees < 0) return "";
            var logins = new ArrayList<String>();
            for (int i = 0; i < assignees; i++) logins.add("{\"login\":\"champion" + i + "\"}");
            return "\"assignees\":[" + String.join(",", logins) + "],";
        }

        String pull() {
            return "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal " + PROPOSAL + "\""
                    + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                    + "/pull/" + PROPOSAL + "\",\"state\":\"" + (mergedAt==null&&assignees>0?"open":"closed") + "\",\"body\":\"proposal body\""
                    + ",\"updated_at\":\"2026-04-20T10:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"merged_at\":" + (mergedAt == null ? "null" : "\"" + mergedAt + "\"")
                    + ",\"merge_commit_sha\":\"" + SHA + "\""
                    + ",\"merged_by\":" + (deciderId <= 0 ? "null"
                            : "{\"id\":" + deciderId + ",\"login\":\"hythloda\"}") + ","
                    + assigneesFragment() + "\"head\":{\"sha\":\"" + SHA + "\"}}";
        }

        String events() {
            if(mergedAt==null)return "[]";
            var rows = new ArrayList<String>();
            rows.add("{\"id\":900100,\"event\":\"merged\",\"created_at\":\"" + mergedAt
                    + "\",\"actor\":{\"id\":" + deciderId + ",\"login\":\"hythloda\"}}");
            rows.add("{\"id\":900101,\"event\":\"closed\",\"created_at\":\"" + mergedAt
                    + "\",\"actor\":{\"id\":" + deciderId + ",\"login\":\"hythloda\"}}");
            if (!extraEvent.isEmpty()) rows.add(extraEvent);
            return "[" + String.join(",", rows) + "]";
        }

        String comments() { return mergedAt==null&&assignees>0&&extraComment.isEmpty()
                ? OpenerClassificationIsolationTest.openingVoteComments(PROPOSAL)
                : extraComment.isEmpty() ? "[]" : "[" + extraComment + "]"; }

        SourceEvidenceCollector collector() {
            return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
                String p = uri.getPath();
                seen.add(p);
                String body;
                if (p.contains("/trees/")) {
                    treeFetched = true;
                }
                if (p.contains("/trees/"))
                    body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\""
                            + ",\"type\":\"blob\",\"sha\":\"" + "b".repeat(40) + "\"}]}";
                else if (p.endsWith("/files") && filesUnavailable)
                    return new SourceEvidenceFetch.Response(500, new byte[0], "", "", Map.of());
                else if (p.endsWith("/files"))
                    body = files != null ? files : "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""
                            + "b".repeat(40) + "\"}]";
                else if (p.endsWith("/events")) {
                    eventsReads++;
                    if (reopenAfterFirstEventsRead && eventsReads > 1)
                        extraEvent = "{\"id\":900102,\"event\":\"reopened\""
                                + ",\"created_at\":\"2026-05-01T00:00:00Z\""
                                + ",\"actor\":{\"id\":" + deciderId + "}}";
                    body = events();
                }
                else if (p.endsWith("/comments")) {
                    commentsReads++;
                    if (closureAfterFirstCommentsRead && commentsReads > 1)
                        extraComment = "{\"id\":7,\"body\":\"## Vote closed\\n\\nresult\""
                                + ",\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\""
                                + ",\"id\":106591916},\"created_at\":\"2026-04-27T00:00:00Z\""
                                + ",\"updated_at\":\"2026-04-27T00:00:00Z\"}";
                    body = comments();
                }
                else {
                    if (failPulls) throw new java.io.IOException("pulls unavailable");
                    // The collector's uncached fresh() re-read is the SECOND /pulls/<n> read of a
                    // collection, so serving a different body there models snapshot B exactly.
                    pullReads++;
                    boolean isFreshReread = treeFetched;
                    if (freshOverride != null && isFreshReread) body = freshOverride;
                    else if (freshAssignees > -2 && isFreshReread) {
                        int keep = assignees;
                        assignees = freshAssignees;
                        body = pull();
                        assignees = keep;
                    }
                    else body = pull();
                }
                // An ETag plus a 304 on revalidation, exactly as GitHub behaves. This is what
                // makes a cached re-read return the ORIGINAL body: without it a re-read silently
                // re-requests and the ABA hole cannot be demonstrated at all.
                if (etag != null && !etag.isEmpty() && revalidateTo304)
                    return new SourceEvidenceFetch.Response(304, new byte[0], etag, "", Map.of());
                return new SourceEvidenceFetch.Response(200,
                        body.getBytes(java.nio.charset.StandardCharsets.UTF_8), etagFor(p), "",
                        Map.of());
            }, Clock.fixed(NOW, ZoneOffset.UTC)));
        }
    }

    final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
    /** The canonical observation wire seeded on the credential; reused when committing a round. */
    ValueOuterClass.Value observationWire;
    final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();
    boolean failOpen = false;

    static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }

    static EventOuterClass.CreatedEvent event(String cid, ValueOuterClass.Value record) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).addSignatories(OPENER)
                .setCreateArguments(record.getRecord()).build();
    }

    /** Governor carrying the full seven-member electorate the strict decode requires. */
    void seedLedger() throws Exception {
        var observation = new SourceObservation(PROPOSAL, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + PROPOSAL,
                "Proposal " + PROPOSAL, SourceObservation.hash("proposal body"), "closed",
                Instant.parse("2026-04-20T10:00:00Z"), NOW, null, "", false,
                SourceObservation.hash(""), false);
        var wire = observation(observation);
        observationWire = wire;
        String fingerprint = SourceCatalogueDigest.digest(wire.getRecord());
        rows.put("SourceObservationCredential", List.of(event("credential",
                record("opener", party(OPENER), "repo", text(SourceEvidenceCollector.REPO),
                        "observation", wire, "version", integer(1), "fingerprint", text(fingerprint),
                        "previousDigest", SourceOpenerLedger.none()))));
        var governor = PrimaryRightsFixtures.governor(event("gov", record("opener", party(OPENER))),
                "test-cdf", PRIMARIES);
        rows.put("AgendaGovernor", List.of(withAlternates(governor)));
        rows.put("RegisteredVotingRight",
                PrimaryRightsFixtures.rights(OPENER, "test-cdf", PRIMARIES, NOW));
    }

    /** Adds the alternates set the production governor carries, so the strict decode is satisfied. */
    static EventOuterClass.CreatedEvent withAlternates(EventOuterClass.CreatedEvent governor) {
        var builder = governor.getCreateArguments().toBuilder();
        boolean present = builder.getFieldsList().stream()
                .anyMatch(f -> f.getLabel().equals("alternates"));
        if (!present) {
            var map = ValueOuterClass.GenMap.newBuilder();
            for (String a : ALTERNATES) map.addEntries(ValueOuterClass.GenMap.Entry.newBuilder()
                    .setKey(party(a)).setValue(ValueOuterClass.Value.newBuilder()
                            .setUnit(com.google.protobuf.Empty.getDefaultInstance())));
            builder.addFields(IntakeLedger.f("alternates", ServiceLedgerValues.recordValue(
                    ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("map",
                            ValueOuterClass.Value.newBuilder().setGenMap(map).build())))));
        }
        return governor.toBuilder().setCreateArguments(builder).build();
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
                if (command.hasCreate()) rows.put(HistoricalRoundBindingLedger.BINDING, List.of(
                        event("bound", ValueOuterClass.Value.newBuilder()
                                .setRecord(command.getCreate().getCreateArguments()).build())));
                if (command.hasExercise()) {
                    if (failOpen) throw new java.io.IOException("opening submission failed");
                    // The round the opener just proposed becomes durable, exactly as the existing
                    // proof fixture models it, so the queue can reconcile its receipt and action.
                    var args = command.getExercise().getChoiceArgument().getRecord();
                    try { commitRound(args); }
                    catch (Exception malformed) { throw new java.io.IOException("fixture", malformed); }
                }
            }
        };
    }

    /** Makes the proposed round durable: receipt, action and active proposal for this round id. */
    void commitRound(ValueOuterClass.Record args) throws Exception {
        String roundId = IntakeLedger.text(args, "roundId");
        var snapshot = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
        String fingerprint = IntakeLedger.text(snapshot, "expectedFingerprint");
        var fullSnapshot = record("sourceCid", ValueOuterClass.Value.newBuilder()
                        .setContractId("credential").build(), "opener", party(OPENER),
                "observation", observationWire, "fingerprint", text(fingerprint),
                "version", integer(1), "previousDigest", SourceOpenerLedger.none(),
                "evidenceDigest", text(SourceObservation.hash("proposal body")),
                "pin", IntakeLedger.field(snapshot, "pin"), "roundId", text(roundId),
                "originalProposal", integer(PROPOSAL), "previousRound", SourceOpenerLedger.none());
        var some = ValueOuterClass.Value.newBuilder().setOptional(
                ValueOuterClass.Optional.newBuilder().setValue(fullSnapshot)).build();
        rows.put("AgendaRoundReceipt", List.of(event("receipt", record("opener", party(OPENER),
                "proposer", party(OPENER), "roundId", text(roundId), "baseVersion", integer(0),
                "agenda", IntakeLedger.field(args, "agenda"), "actionCid",
                ValueOuterClass.Value.newBuilder().setContractId("action").build(),
                "sourceSnapshot", some))));
        rows.put("AgendaAction", List.of(event("action", record("opener", party(OPENER),
                "baseVersion", integer(0), "agenda", IntakeLedger.field(args, "agenda"),
                "sourceSnapshot", some))));
        rows.put("AgendaProposal", List.of(event("proposal", record("opener", party(OPENER),
                "proposer", party(OPENER), "actionCid", ValueOuterClass.Value.newBuilder()
                        .setContractId("action").build(),
                "subject", record("url", text("https://github.com/" + SourceEvidenceCollector.REPO
                        + "/pull/" + PROPOSAL), "body", text(fingerprint)),
                "sourceSnapshot", some, "roundId", text(roundId),
                "closesAt", IntakeLedger.field(args, "closesAt"),"authority",IntakeLedger.field(args,"authority")))));
    }

    /** The policy enum of every ProposeAgenda this cycle submitted. */
    List<String> openedPolicies() throws Exception {
        var out = new ArrayList<String>();
        for (var request : sent) {
            var command = request.getCommands().getCommands(0);
            if (!command.hasExercise()) continue;
            out.add(IntakeLedger.field(command.getExercise().getChoiceArgument().getRecord(), "authority")
                    .getVariant().getConstructor());
        }
        return out;
    }

    boolean bindingSubmitted() {
        return sent.stream().anyMatch(r -> r.getCommands().getCommands(0).hasCreate());
    }

    /**
     * A harness holding ONE ledger, queue and scheduler, so several cycles run against the SAME
     * process-lived historical state. A fresh instance per cycle would not test the maps at all.
     */
    @Test void catalogueOnlyRoutingBypassesRealOpeningAndQueueCommands() throws Exception {
        var github=new Github();
        github.assignees=1;
        github.mergedAt=null;
        var collector=github.collector();
        try(var harness=new Harness(collector,null)) {
            harness.scheduler.catalogueRouting(number->IntakeBatchOutcome.SkipReason.CLOSED_WITHOUT_VOTE);
            harness.run();
            assertTrue(harness.queue.snapshot().isEmpty());
            assertTrue(sent.isEmpty(),"catalogue-only routing must submit no ProposeAgenda, CastVote or Resolve command");
        }
    }

    @Test void realBatchDriverRoutesMixedSnapshotsWithoutOpeningAdministrativeOrPendingSources() throws Exception {
        var scenarios=List.of("ordinary","waiting","historical","gitvote","administrative","existing","incomplete");
        var base=root;
        for(String scenario:scenarios) {
            root=java.nio.file.Files.createDirectory(base.resolve(scenario));
            rows.clear();sent.clear();
            var github=new Github();
            github.assignees=scenario.equals("ordinary")?1:0;
            if(!scenario.equals("historical")) github.mergedAt=null;
            if(scenario.equals("gitvote")) github.extraComment="{\"id\":7,\"body\":\"## Vote closed\\n\\nresult\",\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}";
            var collector=github.collector();
            if(scenario.equals("gitvote")) assertEquals(CatalogueLifecycle.Route.GITVOTE,
                    CatalogueLifecycle.classify(collector.historicalCapture(PROPOSAL),
                            NOW,false).route());
            try(var harness=new Harness(collector,scenario.equals("historical")?selectionOver(collector):null)) {
                if(Set.of("administrative","existing","incomplete").contains(scenario)) {
                    var proposal=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(github.pull());
                    proposal.put("merged_at",(String)null);
                    var events=JSON.readTree("[{\"id\":1,\"event\":\"closed\",\"actor\":{\"id\":2},\"created_at\":\"2026-05-01T00:00:00Z\"}]");
                    var capture=new HistoricalDecisionInputs.Capture(proposal,events,JSON.readTree("[]"),!scenario.equals("incomplete"), null);
                    var stored=SourceObservation.parse(proposal,true,NOW);
                    var annotations=new ArrayList<String>();
                    harness.scheduler.catalogueRouting(number->CatalogueLifecycle.route(number,stored,capture,
                            NOW,scenario.equals("existing"),
                            (n,digest)->annotations.add(digest)));
                }
                var catalogue=new IntakeBatchDriver.Catalogue() {
                    public List<Long> inventory(String kind){return List.of(PROPOSAL);}
                    public Map<Long,Instant> sourceUpdates(){return Map.of(PROPOSAL,NOW);}
                    public Map<Long,Long> milestoneParents(){return Map.of();}
                    public Map<Long,SourceOpenerLedger.ParentState> parentStates(Set<Long> parents){return Map.of();}
                };
                var queueView=new IntakeBatchDriver.Queue() {
                    public List<SourceOpenerQueue.Row> snapshot(){return harness.queue.snapshot();}
                    public String tick(Set<String> scope)throws java.io.IOException{return harness.queue.tickScoped(scope);}
                };
                var driver=new IntakeBatchDriver(new IntakeBatchConfig("proposals",1,1),catalogue,
                        numbers->harness.scheduler.batchCycleOfKind(numbers,null,false).skips(),queueView,
                        numbers->new DelegatedVoteScanner.Result(List.of()),ignored->{});
                var result=driver.run();
                assertTrue(result.complete(),scenario);
                if(scenario.equals("ordinary")||scenario.equals("historical")) {
                    assertEquals(1,result.count(IntakeBatchOutcome.OPENED),scenario);
                    int before=sent.size();
                    driver.run();
                    assertEquals(before,sent.size(),"same chunk must reconcile without duplicate opening: "+scenario);
                } else {
                    assertTrue(sent.isEmpty(),"no opening/vote/resolve commands for "+scenario);
                    assertTrue(harness.queue.snapshot().isEmpty(),scenario);
                }
                if(scenario.equals("administrative"))assertEquals(0,result.count(IntakeBatchOutcome.OPENED));
                if(scenario.equals("historical")) {
                    var historicalLedger=new HistoricalDecisionLedgerTest.Ledger();
                    var adapter=new HistoricalDecisionLedger(historicalLedger, "user", HistoricalDecisionLedgerTest.OPENER,
                            HistoricalDecisionLedgerTest.PKG,"authorization-1",HistoricalDecisionLedgerTest.OPENER,
                            HistoricalDecisionLedgerTest.MEMBERS);
                    var captured=HistoricalDecisionLedgerTest.mergedCapture(PROPOSAL);
                    var pinned=SourceObservation.parse(captured.proposal(),true,NOW);
                    var replay=new HistoricalDecisionReplay(number->captured,adapter,
                            number->new HistoricalDecisionReplay.Pin(1,null,pinned.fingerprint(),pinned),List.of(),
                            Clock.fixed(NOW,ZoneOffset.UTC),ignored->{});
                    assertEquals(1,replay.step(List.of(PROPOSAL)));
                    assertEquals(1,replay.step(List.of(PROPOSAL)));
                    assertEquals(1,historicalLedger.sent.size());
                }
                if(scenario.equals("gitvote")) {
                    var votes=new DelegatedVoteCompositionTest();
                    votes.root=java.nio.file.Files.createDirectory(root.resolve("votes"));
                    var wire=votes.wire("proposal",PROPOSAL);
                    var rpc=votes.transport(wire,votes.round("proposal",PROPOSAL));
                    try(var composition=IntakeComposition.configured(votes.environment(),"opener","package","g","user",
                            votes.root.toRealPath(),()->"batch",()->rpc,()->votes.collector(PROPOSAL,false,false),
                            Clock.fixed(DelegatedVoteCompositionTest.AT,ZoneOffset.UTC))) {
                        var cycle=composition.cycle();
                        assertFalse(cycle.votesFailed(),cycle.votesFailure());
                        assertEquals("votes recorded=1",cycle.votes());
                        assertEquals(1,wire.submissions);
                        assertEquals("votes already_recorded=1",composition.cycle().votes());
                        assertEquals(1,wire.submissions);
                    }
                }
            }
        }
        root=base;
    }

    @Test void catalogueCaptureFailureIsIsolatedButLedgerFailureRemainsFatal() throws Exception {
        var github=new Github();github.assignees=1;github.mergedAt=null;
        var collector=github.collector();
        try(var harness=new Harness(collector,null)) {
            harness.scheduler.catalogueRouting(number->{throw new java.io.IOException("capture unavailable");},
                    (number,capture)->{throw new AssertionError("failed capture must not reach ledger routing");});
            assertNull(harness.run());
            assertTrue(sent.isEmpty());
            harness.scheduler.catalogueRouting(number->new HistoricalDecisionInputs.Capture(null,null,null,false, null),
                    (number,capture)->{throw new java.io.IOException("ledger unavailable");});
            assertNotNull(harness.run(),"ledger failure must not become a benign evidence skip");
        }
    }

    final class Harness implements AutoCloseable {
        final SourceOpenerLedger ledger;
        final SourceOpenerQueue queue;
        final SourceOpenerScheduler scheduler;
        final SourceEvidenceCollector collector;

        Harness(SourceEvidenceCollector collector, HistoricalPolicySelection selection)
                throws Exception {
            this.collector = collector;
            seedLedger();
            var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(), r -> {},
                    (p, m, e) -> rows.getOrDefault(e, List.of()), false);
            ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proof);
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                    Clock.fixed(NOW, ZoneOffset.UTC));
            // Opening is gated on the externally approved list as well as eligibility.
            collector.historicalAllowlist(APPROVED);
            scheduler = new SourceOpenerScheduler(collector, ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC), SourceOpenerScheduler.Scope.GENERIC, m -> {})
                    .historicalSelection(selection);
        }

        /** One real automaticCycle; the throw of a failed opening is returned, never swallowed. */
        Exception run() {
            try { scheduler.automaticCycle(null); return null; }
            catch (Exception failure) { return failure; }
        }

        public void close() throws Exception { queue.close(); ledger.close(); }
    }

    /** The collector's own selection seam, so A and B come from the same scripted transport. */
    HistoricalPolicySelection selectionOver(SourceEvidenceCollector collector) {
        return new HistoricalPolicySelection(collector.historicalSource(),
                 APPROVED);
    }

    /** One real automaticCycle over the scripted GitHub and the ledger double. */
    String cycle(Github github, SourceEvidenceCollector collector) throws Exception {
        seedLedger();
        var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(), r -> {},
                (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proof);
                var queue = new SourceOpenerQueue(root.toRealPath(), ledger, Duration.ofDays(21),
                        Clock.fixed(NOW, ZoneOffset.UTC))) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            collector.historicalAllowlist(APPROVED);
            var scheduler = new SourceOpenerScheduler(collector, ledger, queue,
                    Clock.fixed(NOW, ZoneOffset.UTC), SourceOpenerScheduler.Scope.GENERIC, logs::add)
                    .historicalSelection(new HistoricalPolicySelection(collector.historicalSource(),
                             APPROVED));
            return scheduler.automaticCycle(null);
        }
    }

    @Test void contradictoryGitVoteUrlCannotOpenOrBindHistoricalIdentity() throws Exception {
        var github = new Github();
        github.assignees=1;
        github.extraComment=OpenerClassificationIsolationTest.openingVoteComments(PROPOSAL)
                .replace("/pull/"+PROPOSAL+"#issuecomment-102", "/pull/999#issuecomment-102");
        // The script stores individual comment rows, not their surrounding array.
        github.extraComment=github.extraComment.substring(1,github.extraComment.length()-1);
        cycle(github,github.collector());
        assertEquals(List.of(),openedPolicies());
        assertFalse(bindingSubmitted());
        assertTrue(sent.isEmpty());
    }

    @Test void unresolvedVoteCommandCannotBindHistoricalIdentityOrOpen() throws Exception {
        var github = new Github();
        github.extraComment="{\"id\":6,\"body\":\"/vote\",\"issue_url\":\"https://api.github.com/repos/"+SourceEvidenceCollector.REPO+"/issues/"+PROPOSAL+"\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+PROPOSAL+"#issuecomment-6\",\"created_at\":\"2026-04-01T00:00:00Z\",\"updated_at\":\"2026-04-01T00:00:00Z\"}";
        cycle(github,github.collector());
        assertEquals(List.of(),openedPolicies());
        assertFalse(bindingSubmitted());
        assertTrue(sent.isEmpty());
        github.mergedAt=null;
        github.assignees=1;
        cycle(github,github.collector());
        assertEquals(List.of(),openedPolicies());
        assertFalse(bindingSubmitted());
        assertTrue(sent.isEmpty());
    }

    @Test void historicalOpeningIsIdenticalBeforeAtAndAfterTheDecisionCutoff() throws Exception {
        for (String merged : List.of("2026-04-27T23:59:59Z", "2026-04-28T00:00:00Z", "2026-04-29T00:00:00Z")) {
            rows.clear(); sent.clear();
            root = java.nio.file.Files.createTempDirectory(root, "cutoff-");
            var github = new Github();
            github.mergedAt = merged;
            cycle(github, github.collector());
            assertEquals(List.of(HistoricalPolicySelection.HISTORICAL), openedPolicies());
            assertTrue(bindingSubmitted());
        }
    }

    @Test void anUnassignedHistoricalProposalOpensUnderTheHistoricalPolicy() throws Exception {
        var github = new Github();
        var cycle = cycle(github, github.collector());
        assertNotNull(cycle);
        assertTrue(bindingSubmitted(), "a historical round must bind its decider identity");
        assertEquals(List.of(HistoricalPolicySelection.HISTORICAL), openedPolicies(),
                "the unassigned pre-cutoff proposal opens as a replay");
    }

    /**
     * An assignee present on the BOUND snapshot, and only there, returns the round to the ordinary
     * ballot policy. Driven entirely through the production collector transport: the cached reads
     * serve the unassigned historical proposal, the single uncached re-read serves an assigned one.
     */
    @Test void anAssigneeAppearingOnTheBoundSnapshotWaitsWithoutOpening()
            throws Exception {
        var github = new Github();
        github.freshAssignees = 1;   // only the fresh() re-read reports an assignee
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertFalse(openedPolicies().contains(HistoricalPolicySelection.HISTORICAL),
                "a championed bound snapshot must not open as a replay");
        assertFalse(bindingSubmitted(), "no decider identity may be bound");
        assertFalse(collector.historicallyExempt(PROPOSAL),
                "the exemption is withdrawn once the bound snapshot has a champion");
        // A changed bound snapshot cannot reuse the earlier opening proof.
        assertEquals(List.of(), openedPolicies(),
                "changed bound evidence waits rather than opening under a fallback policy");
    }

    /**
     * A trusted GitVote closure comment appearing on the later, coherent reads withdraws the replay
     * even though the proposal document, and therefore its observation fingerprint, is identical.
     *
     * <p>Nothing may open: the capability was minted only because the champion gate was waived, so
     * refusing it is the only safe outcome. This is the Required-1 property.
     */
    @Test void aTrustedClosureOnTheBoundReadsRefusesTheCapabilityEntirely() throws Exception {
        var github = new Github();
        github.closureAfterFirstCommentsRead = true;
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "a withdrawn unchampioned capability must open NOTHING, under either policy");
        assertFalse(bindingSubmitted());
        assertEquals(0, sent.size(), "nothing at all is submitted for this proposal");
        assertFalse(collector.historicallyExempt(PROPOSAL));
    }

    @Test void aFailedHistoricalCycleLeavesNoExemptionForAnOrdinarySecondCycle() throws Exception {
        var github = new Github();
        var collector = github.collector();
        failOpen = true;
        try (var harness = new Harness(collector, selectionOver(collector))) {
            // CYCLE 1: historical, and the opening submission fails. The failure must be REACHED,
            // not assumed: an exemption granted without an attempted opening would prove nothing.
            var failure = harness.run();
            assertNotNull(failure, "cycle one must actually reach the failing opening boundary");
            assertTrue(sent.stream().anyMatch(r -> r.getCommands().getCommands(0).hasExercise()),
                    "cycle one must have attempted the ProposeAgenda that then failed");
            assertTrue(collector.historicallyExempt(PROPOSAL),
                    "cycle one selected historical, so the exemption exists at this point");
            // Specific, unambiguous first-cycle state: exactly one queued row, historical-only,
            // with intent held for that exact round.
            var rowsAfterOne = harness.queue.snapshot();
            assertEquals(1, rowsAfterOne.size(), "cycle one queued exactly one row");
            var firstRow = rowsAfterOne.getFirst();
            assertEquals(SourceOpenerQueue.Origin.historical_only, firstRow.origin(),
                    "the row records that its capability came from the historical exemption");
            assertEquals(PROPOSAL, firstRow.binding().number());
            assertTrue(harness.ledger.historicalSelected(firstRow.binding().roundId()),
                    "intent is held for exactly that round after cycle one");

            // CYCLE 2, SAME scheduler and ledger: the proposal is now ordinary and unassigned.
            failOpen = false;
            sent.clear();
            github.mergedAt = null;
            harness.run();
            assertFalse(collector.historicallyExempt(PROPOSAL),
                    "the second cycle must withdraw the proposal-level exemption");
            assertEquals("no_complete_ready_pin", collector.proposalRejection(PROPOSAL),
                    "closed unmerged sources are withheld before collection");
            for (var row : harness.queue.snapshot())
                assertFalse(harness.ledger.historicalSelected(row.binding().roundId()),
                        "no round may retain historical intent after the ordinary cycle");
            // The historical-only row must be BLOCKED, never downgraded to an ordinary opening.
            // Exact state, not a negation: the opening was attempted and its acknowledgement was
            // lost, so the row is submission_uncertain and the no-resubmission rule governs it.
            for (var row : harness.queue.snapshot())
                if (row.origin() == SourceOpenerQueue.Origin.historical_only)
                    assertEquals(SourceOpenerQueue.State.submission_uncertain, row.state(),
                            "the failed opening leaves the row submission_uncertain");
            assertFalse(openedPolicies().contains(HistoricalPolicySelection.HISTORICAL),
                    "the second cycle must not open under the historical policy");
            assertFalse(bindingSubmitted(), "no decider identity is bound on the ordinary cycle");
        }
    }

    @Test void anIncompleteCaptureOnTheSecondCycleAlsoRevokesTheExemption() throws Exception {
        var github = new Github();
        var collector = github.collector();
        cycle(github, collector);
        assertTrue(collector.historicallyExempt(PROPOSAL), "cycle one selected historical");
        // Cycle two cannot read the proposal at all.
        sent.clear();
        github.failPulls = true;
        try { cycle(github, collector); } catch (Exception tolerated) { /* evidence failure */ }
        assertFalse(collector.historicallyExempt(PROPOSAL),
                "an unavailable capture must revoke the exemption, never inherit it");
        assertFalse(openedPolicies().contains(HistoricalPolicySelection.HISTORICAL));
    }

    @Test void anAssignedOrdinaryProposalIsNeverSelectedHistoricalAndStillNeedsItsChampion()
            throws Exception {
        var github = new Github();
        github.mergedAt = null;       // ordinary
        github.assignees = 0;         // present but empty: no champion
        var collector = github.collector();
        cycle(github, collector);
        assertFalse(collector.historicallyExempt(PROPOSAL));
        assertEquals("no_complete_ready_pin", collector.proposalRejection(PROPOSAL));
        assertEquals(List.of(), openedPolicies(), "an unchampioned ordinary proposal opens nothing");
    }

    /**
     * ABA: the initial capture (A) and a later independent capture (C) are identical, while the
     * UNCACHED re-read the pin is built from (B) differs.
     *
     * <p>The scripted transport serves the cached {@code /pulls/<n>} reads one body and the single
     * {@code fresh()} re-read a different one, which is exactly the production collector's own
     * sequence. A proof derived from C would match the selection proof and authorise an opening on
     * a snapshot nothing supports, so nothing may open here under EITHER policy.
     */
    @Test void anAbaSnapshotWhereOnlyTheUncachedRereadDiffersOpensNothing() throws Exception {
        var github = new Github();
        // The fresh() re-read, and only it, reports an assigned and unmerged proposal: the bound
        // snapshot is therefore ordinary and unchampioned-exempt evidence does not describe it.
        github.freshOverride = "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal " + PROPOSAL
                + "\",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                + "/pull/" + PROPOSAL + "\",\"state\":\"open\",\"body\":\"proposal body\""
                + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"merged_at\":null"
                + ",\"merge_commit_sha\":null,\"merged_by\":null"
                + ",\"head\":{\"sha\":\"" + "d".repeat(40) + "\"}}";
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "an unsupported bound snapshot must open NOTHING, under either policy");
        assertFalse(bindingSubmitted(), "no decider identity may be bound");
        assertFalse(collector.historicallyExempt(PROPOSAL),
                "the exemption must be revoked, never carried on an unsupported snapshot");
    }

    /**
     * The withdrawal path must REFUSE an exemption-minted capability, not reuse it as an ordinary
     * one. A Ready minted while the champion gate was waived carries no champion, so enqueuing it
     * after withdrawal would open an unchampioned proposal under the ballot policy.
     */
    @Test void aWithdrawnHistoricalCapabilityIsRefusedRatherThanOpenedAsABallot() throws Exception {
        var github = new Github();
        // Events gain a reopen only on the LATER reads, so the bound snapshot no longer classifies
        // historical while the proposal document itself stays unchanged and unassigned.
        github.reopenAfterFirstEventsRead = true;
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "a withdrawn unchampioned capability must not open as a ballot round");
        assertFalse(bindingSubmitted());
        assertEquals(0, sent.size(), "nothing at all is submitted for this proposal");
    }

    /**
     * The scheduler's own refusal guard, exercised directly.
     *
     * <p>The collector normally refuses an unsupported capability upstream, so the scheduler guard
     * is defence in depth. Here the SELECTION proof is deliberately made to disagree with the
     * bound-snapshot proof while the collector still mints the unchampioned capability, which is
     * exactly the state the guard exists for: the capability must be refused and NOTHING may open,
     * under either policy. Without the guard the Ready would be enqueued and an unchampioned
     * proposal would open as a ballot round.
     */
    @Test void theSchedulerRefusesAnUnchampionedCapabilityWhoseProofsDisagree() throws Exception {
        var github = new Github();
        var collector = github.collector();
        // A selection that classifies historical but whose proof can never equal the bound one,
        // because its capture carries a different (still pre-cutoff, still approved) merge time.
        var divergent = new HistoricalPolicySelection(number -> {
            var shifted = new Github();
            shifted.mergedAt = "2026-04-26T00:00:00Z";
            return new HistoricalDecisionInputs.Capture(JSON.readTree(shifted.pull()),
                    JSON.readTree(shifted.events()), JSON.readTree(shifted.comments()), true, null);
        },  APPROVED);
        try (var harness = new Harness(collector, divergent)) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "disagreeing proofs must open NOTHING, never an ordinary ballot round");
        assertFalse(bindingSubmitted(), "no decider identity may be bound");
        assertEquals(0, sent.size(), "nothing at all is submitted for this proposal");
        assertFalse(collector.historicallyExempt(PROPOSAL), "the exemption is revoked");
    }

    /**
     * The bound proof must be derived from the snapshot the pin was built from, and must still
     * carry the pinned head. If the collector re-read a DIFFERENT document the identity would not
     * be the one being bound, so the capability must be refused.
     */
    @Test void aCollectorHeadChangeDuringTheBoundRecheckRefusesTheCapability() throws Exception {
        var github = new Github();
        // The uncached re-read reports a different head, so the pin and the classified document
        // disagree: collection cannot produce an executable pin for this snapshot at all.
        github.freshOverride = "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal\""
                + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                + "/pull/" + PROPOSAL + "\",\"state\":\"closed\",\"body\":\"proposal body\""
                + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                + ",\"created_at\":\"2026-01-01T00:00:00Z\""
                + ",\"merged_at\":\"2026-04-27T23:59:59Z\",\"merge_commit_sha\":\""
                + SHA + "\",\"merged_by\":{\"id\":"
                + HistoricalDecisionInputs.DECIDER_GITHUB_ID + ",\"login\":\"hythloda\"}"
                + ",\"head\":{\"sha\":\"" + "e".repeat(40) + "\"}}";
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(), "a moved head must open nothing");
        assertEquals(0, sent.size());
        assertFalse(collector.historicallyExempt(PROPOSAL));
    }

    /**
     * The true ABA case: the bound snapshot (B) carries the SAME head as the cached one (A), so
     * collection succeeds and a pin is produced, but B is NOT historical while A is.
     *
     * <p>This is the only shape that distinguishes "classify the document the pin was built from"
     * from "re-read the cached document". A cached re-read would classify A, agree with the
     * selection proof, and open a replay on a snapshot that does not support one. Nothing may open.
     */
    @Test void aBoundSnapshotThatIsNoLongerHistoricalAtTheSameHeadOpensNothing() throws Exception {
        var github = new Github();
        // Same head, so the pin is still executable; merged_at removed, so B is ordinary.
        github.freshOverride = "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal " + PROPOSAL
                + "\",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                + "/pull/" + PROPOSAL + "\",\"state\":\"closed\",\"body\":\"proposal body\""
                + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"merged_at\":null"
                + ",\"merge_commit_sha\":null,\"merged_by\":null"
                + ",\"head\":{\"sha\":\"" + SHA + "\"}}";
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "a bound snapshot that is not historical must open nothing, under either policy");
        assertFalse(bindingSubmitted(), "no decider identity may be bound");
        assertEquals(0, sent.size(), "nothing at all is submitted");
        assertFalse(collector.historicallyExempt(PROPOSAL), "the exemption is revoked");
    }

    /**
     * The ABA hole under REAL cache semantics: an ETag revalidation answered 304 makes a cached
     * re-read return the original body (A), while the uncached {@code fresh()} read the pin is
     * built from returns B.
     *
     * <p>This is the shape that distinguishes classifying the bound document from re-reading the
     * cached one: with a cached re-read the verdict would be A's, which agrees with the selection
     * proof, and a replay would open on a snapshot that does not support it.
     */
    @Test void anAbaHoleUnderEtagRevalidationStillOpensNothing() throws Exception {
        var github = new Github();
        github.revalidateTo304 = true;
        github.freshOverride = "{\"number\":" + PROPOSAL + ",\"title\":\"Proposal " + PROPOSAL
                + "\",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO
                + "/pull/" + PROPOSAL + "\",\"state\":\"closed\",\"body\":\"proposal body\""
                + ",\"updated_at\":\"2026-04-20T10:00:00Z\""
                + ",\"created_at\":\"2026-01-01T00:00:00Z\",\"merged_at\":null"
                + ",\"merge_commit_sha\":null,\"merged_by\":null"
                + ",\"head\":{\"sha\":\"" + SHA + "\"}}";
        var collector = github.collector();
        try (var harness = new Harness(collector, selectionOver(collector))) {
            harness.run();
        }
        assertEquals(List.of(), openedPolicies(),
                "the bound snapshot is not historical, so nothing may open");
        assertEquals(0, sent.size());
        assertFalse(collector.historicallyExempt(PROPOSAL));
    }

    final List<String> logs = new ArrayList<>();

    static String fileRows(String... pathStatus) {
        var rows = new ArrayList<String>();
        for (int i = 0; i < pathStatus.length; i += 2)
            rows.add("{\"filename\":\"" + pathStatus[i] + "\",\"status\":\"" + pathStatus[i + 1]
                    + "\",\"sha\":\"" + "b".repeat(40) + "\"}");
        return "[" + String.join(",", rows) + "]";
    }

    String summary() {
        return logs.stream().filter(line -> line.startsWith("[Intake] catalogue summary"))
                .reduce((first, second) -> second).orElseThrow();
    }

    void assertNotAProposalChange(boolean historical, String files) throws Exception {
        var proposal = new Github();
        if (!historical) { proposal.mergedAt = null; proposal.assignees = 1; }
        cycle(proposal, proposal.collector());
        assertEquals(List.of(historical ? HistoricalPolicySelection.HISTORICAL : RoundAuthorityCodec.EXTERNAL),
                openedPolicies(), "control: the same route opens a proposal file");
        int baseline = proposal.seen.size();
        sent.clear(); logs.clear();
        root = java.nio.file.Files.createDirectory(root.resolve("not-a-proposal"));
        var github = new Github();
        if (!historical) { github.mergedAt = null; github.assignees = 1; }
        github.files = files;
        cycle(github, github.collector());
        assertTrue(openedPolicies().isEmpty(), "no round opens on either route");
        assertFalse(bindingSubmitted());
        assertTrue(summary().contains("not_a_proposal_change=1"), summary());
        assertTrue(logs.stream().anyMatch(line -> line.contains("reason=not_a_proposal_change")), logs.toString());
        assertEquals(1, github.seen.stream().filter(p -> p.endsWith("/files")).count(), "files fetched once");
        assertTrue(github.seen.size() <= baseline, "no extra GitHub request: " + github.seen);
    }

    @Test void theProposalChangeGateRefusesTheBallotRoute() throws Exception {
        assertNotAProposalChange(false, fileRows("proposals/_template.md", "modified"));
    }

    @Test void theProposalChangeGateRefusesTheHistoricalRoute() throws Exception {
        assertNotAProposalChange(true, fileRows(".github/pull_request_template.md", "added",
                "proposals/_template.md", "added"));
    }

    @Test void aRemovedOnlyProposalFileOpensNoRound() throws Exception {
        assertNotAProposalChange(false, fileRows("proposals/x.md", "removed"));
    }

    @Test void malformedFilesEvidenceFailsClosedWithoutDefinitiveExclusion() throws Exception {
        for (boolean historical : List.of(false, true))
            for (String files : List.of("[{\"filename\":\"proposals/x.md\",\"sha\":\"" + "b".repeat(40) + "\"}]",
                    "[{\"status\":\"added\",\"sha\":\"" + "b".repeat(40) + "\"}]")) {
                sent.clear(); logs.clear();
                var github = new Github();
                if (!historical) { github.mergedAt = null; github.assignees = 1; }
                github.files = files;
                cycle(github, github.collector());
                assertTrue(openedPolicies().isEmpty(), files);
                assertFalse(summary().contains("not_a_proposal_change"), summary());
                assertTrue(summary().contains("no_complete_ready_pin=1"), summary());
            }
    }

    @Test void malformedPinFieldsNeverBecomeDefinitiveExclusions() throws Exception {
        for (boolean historical : List.of(false, true))
            for (String files : List.of(
                    "[{\"filename\":\"proposals/_template.md\",\"status\":\"modified\"}]",
                    "[{\"filename\":\"proposals/_template.md\",\"status\":\"modified\",\"sha\":\"invalid\"}]",
                    fileRows("proposals/_template.md", "renamed"))) {
                sent.clear(); logs.clear();
                root = java.nio.file.Files.createDirectory(root.resolve("malformed-" + historical + "-" + files.length()));
                var github = new Github();
                if (!historical) { github.mergedAt = null; github.assignees = 1; }
                github.files = files;
                cycle(github, github.collector());
                assertTrue(openedPolicies().isEmpty(), files);
                assertFalse(logs.stream().anyMatch(line -> line.contains("not_a_proposal_change")), logs.toString());
                assertTrue(summary().contains("no_complete_ready_pin=1"), summary());
            }
    }

    @Test void unsafeRenameSourceKeepsTheUnsafePathReason() throws Exception {
        for (boolean historical : List.of(false, true)) {
            sent.clear(); logs.clear();
            root = java.nio.file.Files.createDirectory(root.resolve("unsafe-previous-" + historical));
            var github = new Github();
            if (!historical) { github.mergedAt = null; github.assignees = 1; }
            github.files = "[{\"filename\":\"proposals/_template.md\",\"status\":\"renamed\",\"previous_filename\":\"proposals/../x.md\",\"sha\":\""
                    + "b".repeat(40) + "\"}]";
            cycle(github, github.collector());
            assertTrue(openedPolicies().isEmpty());
            assertFalse(logs.stream().anyMatch(line -> line.contains("not_a_proposal_change")), logs.toString());
            assertTrue(summary().contains("unsafe_pin_path=1"), summary());
        }
    }

    @Test void unavailableFilesEvidenceFailsClosedWithoutDefinitiveExclusion() throws Exception {
        for (boolean historical : List.of(false, true)) {
            sent.clear(); logs.clear();
            root = java.nio.file.Files.createDirectory(root.resolve("files-unavailable-" + historical));
            var github = new Github();
            if (!historical) { github.mergedAt = null; github.assignees = 1; }
            github.filesUnavailable = true;
            cycle(github, github.collector());
            assertTrue(openedPolicies().isEmpty());
            assertFalse(logs.stream().anyMatch(line -> line.contains("not_a_proposal_change")), logs.toString());
            assertTrue(summary().contains("no_complete_ready_pin=1"), summary());
        }
    }

    @Test void anAmendmentWithAGitVoteOpensAsAnExternalRound() throws Exception {
        var github = new Github();
        github.mergedAt = null;
        github.assignees = 1;
        github.files = fileRows("proposals/p.md", "modified");
        cycle(github, github.collector());
        assertEquals(List.of(RoundAuthorityCodec.EXTERNAL), openedPolicies());
    }

    @Test void aMergedAmendmentWithoutAGitVoteKeepsTheHistoricalRoute() throws Exception {
        var github = new Github();
        github.files = fileRows("proposals/p.md", "modified");
        cycle(github, github.collector());
        assertEquals(List.of(HistoricalPolicySelection.HISTORICAL), openedPolicies());
    }

    @Test void aManifestAmendmentWithoutAGitVoteKeepsTheHistoricalRoute() throws Exception {
        long original = 184L;
        var amending = new Github();
        var source = new Github();
        source.mergedAt = null;
        source.assignees = 1;
        String repo = SourceEvidenceCollector.REPO, blob = "b".repeat(40);
        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String p = uri.getPath();
            long number = p.contains("/" + original) ? original : PROPOSAL;
            String declaration = "{\"id\":123,\"body\":\"amends:184\",\"created_at\":\"2026-01-01T00:00:00Z\""
                    + ",\"updated_at\":\"2026-01-01T00:00:00Z\",\"issue_url\":\"https://api.github.com/repos/" + repo
                    + "/issues/" + number + "\",\"html_url\":\"https://github.com/" + repo + "/issues/" + number
                    + "#issuecomment-123\"}";
            String body;
            if (p.contains("/trees/")) body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/p.md\""
                    + ",\"type\":\"blob\",\"sha\":\"" + blob + "\"}]}";
            else if (p.endsWith("/files")) body = fileRows("proposals/p.md", "modified");
            else if (p.endsWith("/events")) body = number == original ? "[]" : amending.events();
            else if (p.endsWith("/comments")) body = "[" + declaration + (number == original
                    ? "," + OpenerClassificationIsolationTest.openingVoteComments(original).substring(1) : "]");
            else body = number == original ? source.pull().replace("\"number\":" + PROPOSAL, "\"number\":" + original)
                    .replace("/pull/" + PROPOSAL, "/pull/" + original) : amending.pull();
            return new SourceEvidenceFetch.Response(200,
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
        var file = List.of(new SourceEvidence.FilePin("proposals/p.md", "modified", blob, ""));
        var manifest = root.resolve("amendments.json");
        java.nio.file.Files.writeString(manifest, "{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[{\"repo\":\""
                + repo + "\",\"evidenceId\":123,\"original\":{\"number\":184,\"pin\":\""
                + VerifiedAmendment.pin(new SourceEvidence.Proposal(original, SHA, file, true, "ready"))
                + "\"},\"amending\":{\"number\":" + PROPOSAL + ",\"pin\":\""
                + VerifiedAmendment.pin(new SourceEvidence.Proposal(PROPOSAL, SHA, file, true, "ready"))
                + "\"},\"declaration\":\"amends:184\"}]}");
        try (var harness = new Harness(collector, selectionOver(collector))) {
            var wire = observation(new SourceObservation(original, SourceObservation.Kind.PROPOSAL,
                    "https://github.com/" + repo + "/pull/184", "Proposal", SourceObservation.hash("proposal body"),
                    "open", Instant.parse("2026-04-20T10:00:00Z"), NOW, null, "", false, SourceObservation.hash(""), false));
            var credentials = new ArrayList<>(rows.get("SourceObservationCredential"));
            credentials.add(event("credential-184", record("opener", party(OPENER), "repo", text(repo),
                    "observation", wire, "version", integer(1), "fingerprint",
                    text(SourceCatalogueDigest.digest(wire.getRecord())), "previousDigest", SourceOpenerLedger.none())));
            rows.put("SourceObservationCredential", credentials);
            harness.scheduler.automaticCycle(manifest);
            assertEquals(List.of(HistoricalPolicySelection.HISTORICAL), openedPolicies());
            var opened = sent.getLast().getCommands().getCommands(0).getExercise();
            assertEquals("ProposeAgenda", opened.getChoice());
            assertEquals(repo + "/pull/" + PROPOSAL, IntakeLedger.text(opened.getChoiceArgument().getRecord(), "roundId"));
            assertTrue(harness.queue.snapshot().stream().anyMatch(row ->
                    row.binding().roundId().equals(repo + "/pull/184/vote/102")), "the original keeps its own GitVote round");
        }
    }

    @Test void anExistingRoundNeverHidesALaterGitVoteFromTheOpener() throws Exception {
        var source = new OpeningReopenRevoteTest();
        source.issue453Intervals();
        var pull = (com.fasterxml.jackson.databind.node.ObjectNode) source.pull("open", null);
        pull.put("html_url", "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/453");
        var capture = new HistoricalDecisionInputs.Capture(pull, source.events, source.comments, true, null);
        assertNull(CatalogueLifecycle.route(453, SourceObservation.parse(pull, true, OpeningReopenRevoteTest.NOW), capture,
                OpeningReopenRevoteTest.NOW, true, (number, digest) -> fail("a voted source is never catalogue-only")));
    }

    @Test void anOrdinaryChampionedProposalWithAGitVoteOpensAsAnExternalRound() throws Exception {
        var github = new Github();
        github.mergedAt = null;
        github.assignees = 1;
        var collector = github.collector();
        cycle(github, collector);
        assertEquals(List.of(RoundAuthorityCodec.EXTERNAL), openedPolicies(),
                "an ordinary championed proposal opens its GitVote as an External round");
        assertFalse(bindingSubmitted(), "an ordinary round binds no decider identity");
    }
}
