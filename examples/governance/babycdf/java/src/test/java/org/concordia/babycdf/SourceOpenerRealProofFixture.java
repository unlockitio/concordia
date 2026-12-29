// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * Real {@link SourceOpenerLedger} and {@link SourceOpenerQueue} over a fake ledger, driven until a
 * round is actually opened and an {@code AgendaProposal} with {@code closesAt} is active.
 *
 * <p>Built from the same wiring as {@code SourceOpenerRealMilestoneRestartTest}: the opener's own
 * submission creates the receipt, the linked action and the active proposal, so the proof path runs
 * against adapter-produced state rather than hand-written expectations.
 */
final class SourceOpenerRealProofFixture {
    private static final String PKG="a".repeat(64);
    private static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
    private static final Duration WINDOW=Duration.ofDays(21);
    private final Path root;
    private long sourceNumber = 184;
    SourceOpenerRealProofFixture sourceNumber(long number) { sourceNumber = number; return this; }
    private final Map<String,List<EventOuterClass.CreatedEvent>> rows=new HashMap<>();
    private final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent=new ArrayList<>();
    private SourceOpenerQueue.Binding opened;
    /** Opens the evidence's GitVote round instead of the plain capability. */
    private boolean openVote;
    private Instant persistedDeadline;
    /** Codec-encoded observation and its digests, shared by the credential and the snapshot. */
    private ValueOuterClass.Value wire;
    private String fingerprint;
    private String bodyDigest;

    SourceOpenerRealProofFixture(Path root) { this.root=root; }

    SourceOpenerLedger.Rpc rpc() {
        return new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module,String entity) {
                return rows.getOrDefault(entity,List.of());
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException {
                sent.add(request);
                var exercise=request.getCommands().getCommands(0).getExercise();
                var args=exercise.getChoiceArgument().getRecord();
                String round=IntakeLedger.text(args,"roundId");
                ValueOuterClass.Value pin;
                ValueOuterClass.Value previousRound;
                long number;
                if (exercise.getChoice().equals("ProposeAmendment")) {
                    var relation=IntakeLedger.field(args,"relation").getRecord();
                    pin=IntakeLedger.field(relation,"amendingPin");
                    previousRound=SourceOpenerLedger.none();
                    number=IntakeLedger.number(relation,"amendingNumber");
                    add("SourceAmendmentRound",event("relation-"+sent.size(),record("opener",party(),
                            "roundId",text(round),"relation",IntakeLedger.field(args,"relation"))));
                } else if (exercise.getChoice().equals("ProposeAgenda")) {
                    var source=IntakeLedger.field(args,"source").getOptional().getValue().getRecord();
                    pin=IntakeLedger.field(source,"pin");
                    previousRound=IntakeLedger.field(source,"previousRound");
                    number=IntakeLedger.number(source,"originalProposal");
                } else {
                    throw new IOException("unexpected choice: "+exercise.getChoice());
                }
                // The submitted source record carries no observation field, so the snapshot reuses
                // the codec-encoded observation this fixture registered, as the milestone restart
                // test does. Hand-building the observation record is what failed before.
                var sourceCredential=rows.get("SourceObservationCredential").stream().filter(e->{try{return IntakeLedger.number(IntakeLedger.field(e.getCreateArguments(),"observation").getRecord(),"number")==number;}catch(IOException invalid){return false;}}).findFirst().orElseThrow();
                var sourceArguments=sourceCredential.getCreateArguments();
                var snapshot=record("sourceCid",cid(sourceCredential.getContractId()),"opener",party(),
                        "observation",IntakeLedger.field(sourceArguments,"observation"),
                        "fingerprint",IntakeLedger.field(sourceArguments,"fingerprint"),
                        "version",integer(1),"previousDigest",SourceOpenerLedger.none(),
                        "evidenceDigest",text(bodyDigest),
                        "pin",pin,"roundId",text(round),
                        "originalProposal",integer(number),
                        "previousRound",previousRound);
                String action="action-"+sent.size()+(sourceNumber==184?"":"-"+sourceNumber);
                add("AgendaRoundReceipt",event("receipt-"+sent.size(),record("opener",party(),"proposer",party(),
                        "roundId",text(round),"baseVersion",integer(0),"agenda",IntakeLedger.field(args,"agenda"),
                        "actionCid",cid(action),"sourceSnapshot",some(snapshot))));
                add("AgendaAction",event(action,record("opener",party(),"baseVersion",integer(0),
                        "agenda",IntakeLedger.field(args,"agenda"),"sourceSnapshot",some(snapshot))));
                // Active proposal with the authoritative closesAt the opener submitted.
                add("AgendaProposal",event("proposal-"+sent.size(),record("opener",party(),
                        "proposer",IntakeLedger.field(args,"proposer"),"actionCid",cid(action),
                        "subject",record("url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+number),"body",IntakeLedger.field(sourceArguments,"fingerprint")),
                        "sourceSnapshot",some(snapshot),"roundId",text(round),
                        "closesAt",IntakeLedger.field(args,"closesAt"),"authority",IntakeLedger.field(args,"authority"))));
            }
        };
    }

    private void add(String entity,EventOuterClass.CreatedEvent created) {
        var existing=new ArrayList<>(rows.getOrDefault(entity,List.of()));
        existing.add(created);
        rows.put(entity,existing);
    }

    private String url() { return "https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+sourceNumber; }

    private SourceEvidenceCollector.Ready ready;
    private SourceEvidenceCollector collector;

    SourceEvidenceCollector.Ready ready() throws Exception {
        if (ready!=null) return ready;
        String sha="b".repeat(40), blob="c".repeat(40);
        var fetch=new SourceEvidenceFetch((uri,etag)->{
            String body=uri.getPath().endsWith("comments") ? OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(uri.getPath().split("/")[5])) : uri.getPath().endsWith("events") ? "[]" : uri.getPath().endsWith("files")
                    ? "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""+blob+"\"}]"
                    : uri.getPath().contains("trees")
                    ? "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\""+blob+"\"}]}"
                    : "{\"number\":"+Long.parseLong(uri.getPath().split("/")[5])+",\"state\":\"open\",\"merged_at\":null,\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+sha+"\"}}";
            return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
        },Clock.fixed(NOW,ZoneOffset.UTC));
        collector=new SourceEvidenceCollector(fetch);
        if(openVote)collector.requireOpeningMatrix();
        ready=collector.readyProposal(sourceNumber,NOW).orElseThrow();
        return ready;
    }

    /** Opens a round through the real queue, leaving an active proposal with a persisted deadline. */
    private void open() throws Exception {
        if (opened!=null) return;
        initialize();
        var evidence=openVote?ready().rounds().getFirst():ready();
        execute(evidence);
    }
    void initialize() throws Exception {
        ready();
        // bind() copies evidenceDigest from the credential observation's bodySha256, and
        // Ready.matches() requires it to equal the collector's own body digest, so both must come
        // from the same fetched body ("body" in the fixture transport above).
        // The fixture transport serves no issue "body" field for a pull, so the collector's body
        // digest is the empty-body hash, exactly as SourceOpenerQueueTest's own binding uses.
        bodyDigest=SourceObservation.hash("");
        var observation=new SourceObservation(sourceNumber,SourceObservation.Kind.PROPOSAL,url(),"proposal",
                bodyDigest,"open",NOW.minusSeconds(172800),NOW,null,"",false,bodyDigest,false);
        wire=observation(observation);
        fingerprint=SourceCatalogueDigest.digest(wire.getRecord());
        rows.put("SourceObservationCredential",List.of(event("credential",record("opener",party(),
                "repo",text(SourceEvidenceCollector.REPO),"observation",wire,"version",integer(1),
                "fingerprint",text(fingerprint),"previousDigest",SourceOpenerLedger.none()))));
        rows.put("AgendaGovernor",List.of(PrimaryRightsFixtures.governor(event("gov",record("opener",party())),
                "test-cdf",List.of("primary-a","primary-b","primary-c","primary-d","primary-e"))));
        rows.put("RegisteredVotingRight",PrimaryRightsFixtures.rights("opener","test-cdf",
                List.of("primary-a","primary-b","primary-c","primary-d","primary-e"),NOW));
    }
    private void execute(SourceEvidenceCollector.Ready evidence) throws Exception {
        var rpc=rpc();
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try (var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proofs);
             var queue=new SourceOpenerQueue(root,ledger,WINDOW,Clock.fixed(NOW,ZoneOffset.UTC))) {
            var binding=ledger.bind(evidence);
            queue.enqueue(evidence,binding);
            queue.tickScoped(java.util.Set.of(binding.roundId()));
            opened=queue.snapshot().getFirst().binding();
            persistedDeadline=queue.persistedDeadline(opened.roundId()).orElse(null);
        }
    }

    /** Attestation through the deadline-bound proof path: the active-proposal branch runs. */
    boolean attestWithDeadline() throws Exception {
        open();
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try (var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs)) {
            if (persistedDeadline==null) throw new IOException("fixture did not persist a deadline");
            return ledger.receiptExists(opened,Optional.of(persistedDeadline));
        }
    }

    /** The old path: no deadline provenance, so the active-proposal branch refuses. */
    boolean attestWithoutDeadline() throws Exception {
        open();
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try (var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs)) {
            return ledger.proof(opened).isPresent();
        }
    }

    /** Governor visibility on this fake ledger, for the empty-anchor case. */
    boolean governorActive(boolean present) throws Exception {
        open();
        if (!present) rows.put("AgendaGovernor",List.of());
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try (var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs)) {
            return ledger.governorActive();
        }
    }

    /** Comments served for the amending proposal; when set, each of its GitVotes is opened. */
    private String amendingVotes;
    SourceOpenerRealProofFixture amendedVotes(String comments) throws Exception { amendingVotes=comments; return amended(); }
    List<CommandServiceOuterClass.SubmitAndWaitRequest> submissions() { return List.copyOf(sent); }

    SourceOpenerRealProofFixture amended() throws Exception {
        String head="b".repeat(40), blob="c".repeat(40), repo=SourceEvidenceCollector.REPO;
        var file=new SourceEvidence.FilePin("proposals/p.md","added",blob,"");
        var original=new SourceEvidence.Proposal(184,head,List.of(file),true,"ready");
        var amending=new SourceEvidence.Proposal(475,head,List.of(file),true,"ready");
        String manifest="{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[{\"repo\":\""+repo
                +"\",\"evidenceId\":123,\"original\":{\"number\":184,\"pin\":\""+VerifiedAmendment.pin(original)
                +"\"},\"amending\":{\"number\":475,\"pin\":\""+VerifiedAmendment.pin(amending)
                +"\"},\"declaration\":\"amends:184\"}]}";
        var verified=VerifiedAmendment.parse(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Map.of(184L,original,475L,amending),Set.of(123L)).getFirst();
        var fetch=new SourceEvidenceFetch((uri,etag)->{
            String body=uri.getPath().endsWith("comments") ? amendingVotes!=null ? amendingVotes : OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(uri.getPath().split("/")[5])) : uri.getPath().endsWith("events") ? "[]" : uri.getPath().endsWith("files")
                    ? "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""+blob+"\"}]"
                    : uri.getPath().contains("trees")
                    ? "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\""+blob+"\"}]}"
                    : "{\"number\":"+Long.parseLong(uri.getPath().split("/")[5])+",\"state\":\"open\",\"merged_at\":null,\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head+"\"}}";
            return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
        },Clock.fixed(NOW,ZoneOffset.UTC));
        var amendingCollector=new SourceEvidenceCollector(fetch);
        if(amendingVotes!=null)amendingCollector.requireOpeningMatrix();
        var evidence=amendingCollector.readyAmendment(verified,NOW).orElseThrow();
        bodyDigest=SourceObservation.hash("");
        wire=observation(new SourceObservation(475,SourceObservation.Kind.PROPOSAL,
                "https://github.com/"+repo+"/pull/475","proposal",bodyDigest,"open",
                NOW.minusSeconds(172800),NOW,null,"",false,bodyDigest,false));
        fingerprint=SourceCatalogueDigest.digest(wire.getRecord());
        rows.put("SourceObservationCredential",List.of(event("credential",record("opener",party(),
                "repo",text(repo),"observation",wire,"version",integer(1),"fingerprint",text(fingerprint),
                "previousDigest",SourceOpenerLedger.none()))));
        rows.put("AgendaGovernor",List.of(PrimaryRightsFixtures.governor(event("gov",record("opener",party())),
                "test-cdf",List.of("primary-a","primary-b","primary-c","primary-d","primary-e"))));
        rows.put("RegisteredVotingRight",PrimaryRightsFixtures.rights("opener","test-cdf",
                List.of("primary-a","primary-b","primary-c","primary-d","primary-e"),NOW));
        var originalBinding=new SourceOpenerQueue.Binding(repo,184,"proposal","old",1,"a".repeat(64),
                "a".repeat(64),"original-round",NOW,184,evidence.pinJson(),"","");
        String originalRound=amendingVotes==null?"original-round":repo+"/pull/184/vote/200";
        var matchingReceipt=event("original-receipt",record("opener",party(),"roundId",text(originalRound),
                "authority",RoundAuthorityCodec.external("https://github.com/"+repo+"/pull/184",200,NOW,null),
                "sourceSnapshot",some(record("observation",record("number",integer(184)),"pin",SourceOpenerLedger.pin(originalBinding)))));
        var originalReceipts=new ArrayList<EventOuterClass.CreatedEvent>();
        if(amendingVotes!=null){
            String earlierRound=repo+"/pull/184/vote/100";
            var earlier=new SourceOpenerQueue.Binding(repo,184,"proposal","old",1,"a".repeat(64),
                    "a".repeat(64),earlierRound,NOW,184,"[\""+"0".repeat(40)+"\""+evidence.pinJson().substring(43),"","");
            originalReceipts.add(event("earlier-receipt",record("opener",party(),"roundId",text(earlierRound),
                    "authority",RoundAuthorityCodec.external("https://github.com/"+repo+"/pull/184",100,NOW,null),
                    "sourceSnapshot",some(record("observation",record("number",integer(184)),"pin",SourceOpenerLedger.pin(earlier))))));
        }
        originalReceipts.add(matchingReceipt);
        rows.put("AgendaRoundReceipt",List.copyOf(originalReceipts));
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try (var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs);
             var queue=new SourceOpenerQueue(root,ledger,WINDOW,Clock.fixed(NOW,ZoneOffset.UTC))) {
            for(var round:amendingVotes==null?List.of(evidence):evidence.rounds()) {
                opened=ledger.bindAmendment(round,verified);
                queue.commitAmendment(opened.roundId(),ledger.commitment(opened.roundId()));
                queue.enqueue(round,opened);
            }
            String result=queue.tick();
            if (queue.snapshot().getFirst().state()!=SourceOpenerQueue.State.proven_open)
                throw new IOException("amended round did not open: "+result+" "+queue.snapshot());
        }
        return this;
    }

    SourceOpenerQueue.Binding openedRound() { return opened; }
    SourceEvidenceCollector collector() throws Exception { ready(); return collector; }
    java.util.List<EventOuterClass.CreatedEvent> createdRows(String entity) {
        return java.util.List.copyOf(rows.getOrDefault(entity, java.util.List.of()));
    }

    Intake.CatalogueState restartedCatalogueState(boolean productionOrdering) throws Exception {
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{
            throw new AssertionError("restart must not submit");
        },(p,m,e)->rows.getOrDefault(e,List.of()),false);
        var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs);
        var queue=new SourceOpenerQueue(root,ledger,WINDOW,Clock.fixed(NOW,ZoneOffset.UTC));
        try {
            if (productionOrdering) runProductionRestoration(ledger,queue);
            var state=Intake.catalogueState(ledger,queue);
            var bindings=state.rows();
            var attested=new HashMap<SourceOpenerQueue.Binding,Boolean>();
            var failures=new HashMap<SourceOpenerQueue.Binding,IOException>();
            for (var row:bindings) {
                try { attested.put(row.binding(),state.attested(row.binding())); }
                catch (IOException failure) { failures.put(row.binding(),failure); }
            }
            return new Intake.CatalogueState() {
                public List<SourceOpenerQueue.Row> rows() { return bindings; }
                public boolean attested(SourceOpenerQueue.Binding binding) throws IOException {
                    if (failures.containsKey(binding)) throw failures.get(binding);
                    return attested.getOrDefault(binding,false);
                }
                public boolean governorActive() { return false; }
            };
        } finally {
            queue.close();
            ledger.close();
        }
    }

    private void runProductionRestoration(SourceOpenerLedger opener,SourceOpenerQueue queue) throws Exception {
        var source=java.nio.file.Files.readString(Path.of("src/main/java/org/concordia/babycdf/Intake.java"));
        int method=source.indexOf("static LifecycleAdapters liveAdapters(");
        int start=source.indexOf("queue=new SourceOpenerQueue(",method);
        start=source.indexOf(';',start)+1;
        int end=source.indexOf("var ingestion=",start);
        if (method<0 || start<=0 || end<start) throw new IOException("liveAdapters ordering boundary unavailable");
        String name="RestartOrdering";
        var directory=java.nio.file.Files.createTempDirectory(root,"ordering-");
        var javaFile=directory.resolve(name+".java");
        java.nio.file.Files.writeString(javaFile,"package org.concordia.babycdf; public class "+name
                +" { public static void apply(SourceOpenerLedger opener, SourceOpenerQueue queue) throws Exception {"
                +source.substring(start,end)+"} }");
        var compiler=javax.tools.ToolProvider.getSystemJavaCompiler();
        int result=compiler.run(null,null,null,"-classpath",System.getProperty("java.class.path"),
                "-d",directory.toString(),javaFile.toString());
        if (result!=0) throw new IOException("production ordering compilation failed: "+result);
        var classFile=directory.resolve("org/concordia/babycdf/"+name+".class");
        var type=java.lang.invoke.MethodHandles.lookup().defineHiddenClass(java.nio.file.Files.readAllBytes(classFile),true).lookupClass();
        type.getDeclaredMethod("apply",SourceOpenerLedger.class,SourceOpenerQueue.class).invoke(null,opener,queue);
    }

    SourceOpenerQueue.Binding reobserveAfterFull(boolean renew) throws Exception {
        openVote=true;
        open();
        var anchor=Intake.ledgerAnchor(restartedCatalogueState(true));
        var lifecycle=new IntakeLifecycleState(root,"restart-test",anchor);
        IntakeComposition.runLifecycle(IntakeLifecycle.FULL,lifecycle,()->"proven-open",millis->{},30000,line->{});
        var observation=SourceCatalogueCodec.observation(wire.getRecord());
        var ingestionLedger=new JavaSourceIngestionTest.Ledger();
        new JavaSourceIngestion(ingestionLedger,checkpoint->new JavaSourceIngestion.Page(List.of(observation),"",true),line->{}).completeSweep();
        var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",root,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
        try(var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc(),proofs);
            var queue=new SourceOpenerQueue(root,ledger,WINDOW,Clock.fixed(NOW,ZoneOffset.UTC))) {
            lifecycle.requireCompleted();
            new JavaSourceIngestion(ingestionLedger,checkpoint->new JavaSourceIngestion.Page(List.of(observation),"",true),line->{}).completeSweep();
            var credential=rows.get("SourceObservationCredential").getFirst();
            rows.put("SourceObservationCredential",List.of(renew?credential.toBuilder().setContractId("renewed-credential").build():credential));
            var rebound=ledger.bind(ready().rounds().getFirst());
            if(!SourceOpenerQueue.differingFields(opened,rebound).equals(renew?List.of("credentialCid"):List.of()))
                throw new AssertionError("unexpected restart binding fields");
            var other=new SourceObservation(185,observation.kind(),"https://github.com/"+SourceEvidenceCollector.REPO+"/pull/185",
                observation.title(),observation.bodySha256(),observation.state(),observation.updatedAt(),observation.observedAt(),null,"",false,bodyDigest,false);
            var otherWire=SourceCatalogueCodec.observation(other);
            add("SourceObservationCredential",event("other-credential",record("opener",party(),"repo",text(SourceEvidenceCollector.REPO),
                "observation",otherWire,"version",integer(1),"fingerprint",text(SourceCatalogueDigest.digest(otherWire.getRecord())),"previousDigest",SourceOpenerLedger.none())));
            var logs=new ArrayList<String>();
            var scheduler=new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
            var votes=new java.util.concurrent.atomic.AtomicInteger();
            var actions=new IntakeActions(()->scheduler.automaticCycle(null),()->{
                votes.incrementAndGet();return new DelegatedVoteScanner.Result(List.of());
            });
            var original=queue.snapshot().getFirst();
            var cycle=actions.cycle();
            if(cycle.catalogueFailed())throw new IOException(cycle.catalogueFailure());
            if(votes.get()!=1)throw new AssertionError("delegated action did not run");
            if(!queue.snapshot().stream().filter(r->r.binding().roundId().equals(opened.roundId())).findFirst().orElseThrow().equals(original))throw new AssertionError("opened row replaced");
            if(queue.snapshot().stream().noneMatch(r->r.binding().number()==185&&r.state()==SourceOpenerQueue.State.proven_open))throw new AssertionError("independent round did not open");
            // The catalogue now also reports inventory size, chunk progress and a skip summary on
            // the same log consumer. Those lines are progress, not conflicts, so the conflict
            // assertions below select the diagnostics only. An opened GitVote round is identified by
            // its vote, so a renewed credential is not a conflict and neither case reports one.
            //
            // Informational LINEAGE lines are excluded for the same reason, and this fixture does
            // emit one: proposal 185 is added below with the same pinned path as 184, so it is
            // genuinely related to it. That is a statement about shared files, not a conflict, and
            // the conflict assertions stay exactly as strict.
            var conflicts=logs.stream().filter(line->!line.startsWith("[Intake] catalogue ")
                &&!line.startsWith("[Intake] LINEAGE ")).toList();
            if(!conflicts.isEmpty())throw new AssertionError("opened vote conflicted: "+conflicts);
            if(sent.size()!=2)throw new AssertionError("opened vote was resubmitted: "+sent.size());
            return rebound;
        }
    }

    private static ValueOuterClass.Value party() { return ValueOuterClass.Value.newBuilder().setParty("opener").build(); }
    private static ValueOuterClass.Value cid(String id) { return ValueOuterClass.Value.newBuilder().setContractId(id).build(); }
    private static ValueOuterClass.Value some(ValueOuterClass.Value value) {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(value)).build();
    }
    private static EventOuterClass.CreatedEvent event(String id,ValueOuterClass.Value record) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(id).addSignatories("opener")
                .setCreateArguments(record.getRecord()).build();
    }
}
