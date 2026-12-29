// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.nio.file.Path;import java.time.*;import java.util.*;import java.io.IOException;import java.util.concurrent.TimeUnit;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/** Production Ledger API adapter; all reads bounded, no receipt/head archive operation. */
public final class SourceOpenerLedger implements SourceOpenerQueue.Ledger,AutoCloseable {
 static final String RULE="Cap.Examples.BabyCdf.RuleVote",CREDENTIAL="Cap.Examples.BabyCdf.SourceObservationCredential";
 interface Rpc {List<EventOuterClass.CreatedEvent> active(String module,String entity)throws IOException;void submit(CommandServiceOuterClass.SubmitAndWaitRequest request)throws IOException;Instant now();
   /** Refuses a command this worker may not submit, before the round is marked as possibly sent. */
   default void authorize(CommandsOuterClass.Commands commands)throws IOException {}}
 private final String party,impl,governor,user;private Rpc rpc;private final ManagedChannel channel;private final IntakeLedger proofLedger;
 public SourceOpenerLedger(int port,String party,String impl,String demo,String governor,String user,Path journal) {
  if(!impl.matches("[0-9a-f]{64}")||party.isBlank()||governor.isBlank())throw new IllegalArgumentException("explicit opener ledger configuration required");
  this.party=party;this.impl=impl;this.governor=governor;this.user=user;
  channel=NettyChannelBuilder.forAddress("127.0.0.1",port).usePlaintext().maxInboundMessageSize(20_000_000).build();
  proofLedger=new IntakeLedger(port,party,impl,demo,governor,user,journal);
  rpc=new Rpc(){public Instant now(){return Instant.now();}
   public List<EventOuterClass.CreatedEvent> active(String module,String entity)throws IOException {
    try {var service=StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS);long offset=service.getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();
     var filters=TransactionFilterOuterClass.Filters.newBuilder().addCumulative(TransactionFilterOuterClass.CumulativeFilter.newBuilder().setTemplateFilter(TransactionFilterOuterClass.TemplateFilter.newBuilder().setTemplateId(IntakeLedger.id(IntakeLedger.IMPL_PACKAGE_NAME,module,entity))));
     var stream=service.getActiveContracts(StateServiceOuterClass.GetActiveContractsRequest.newBuilder().setActiveAtOffset(offset).setEventFormat(TransactionFilterOuterClass.EventFormat.newBuilder().putFiltersByParty(party,filters.build()).setVerbose(true)).build());
     var out=new ArrayList<EventOuterClass.CreatedEvent>();int count=0,bytes=0;
     while(stream.hasNext()){var row=stream.next();bytes+=row.getSerializedSize();if(++count>10000||bytes>20_000_000||row.hasIncompleteAssigned()||row.hasIncompleteUnassigned())throw new SourceOpenerQueue.LedgerUnavailable("bounded opener ACS unavailable");
      if(row.hasActiveContract()){var e=row.getActiveContract().getCreatedEvent();IntakeLedger.verifyActiveEvent(e,IntakeLedger.id(impl,module,entity),party);if("Cap.Examples.BabyCdf.Rights".equals(module)&&"RegisteredVotingRight".equals(entity)){
        var fields=e.getCreateArguments().getFieldsList();
        var members=fields.stream().filter(f->"member".equals(f.getLabel())).toList();
        var issuers=fields.stream().filter(f->"cdf".equals(f.getLabel())).toList();
        if(members.size()!=1||issuers.size()!=1||!members.get(0).getValue().hasParty()||!issuers.get(0).getValue().hasParty()
          ||!party.equals(issuers.get(0).getValue().getParty())||party.equals(members.get(0).getValue().getParty())
          ||e.getSignatoriesCount()!=2||!new java.util.HashSet<>(e.getSignatoriesList()).equals(java.util.Set.of(party,members.get(0).getValue().getParty())))throw new IOException("foreign registered-right signatory");
       }else if(!e.getSignatoriesList().equals(List.of(party)))throw new IOException("foreign opener signatory");out.add(e);}}
     return out;
    }catch(io.grpc.StatusRuntimeException failure){throw new SourceOpenerQueue.LedgerUnavailable("opener ACS unavailable");}
   }
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request)throws IOException {try{CommandServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS).submitAndWait(request);}catch(io.grpc.StatusRuntimeException failure){System.err.println("Automatic source submission status="+failure.getStatus().getCode().name());throw new IOException("opener submission uncertain; proof only",failure);}}
  };
 }
 SourceOpenerLedger(String party,String impl,String governor,String user,Rpc rpc,IntakeLedger proofLedger){this.party=party;this.impl=impl;this.governor=governor;this.user=user;this.rpc=rpc;this.proofLedger=proofLedger;channel=null;}
 void guardWorker(WorkerRoleFactory factory) { rpc=factory.openerRpc(rpc); }
 void submitScoped(CommandServiceOuterClass.SubmitAndWaitRequest request)throws IOException {rpc.submit(request);}
 static ValueOuterClass.Value none(){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();}
 static ValueOuterClass.Value optionalText(String s){return s.isEmpty()?none():ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(text(s))).build();}
 static ValueOuterClass.Value pin(SourceOpenerQueue.Binding b)throws IOException {
  var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(b.pinJson());
  if(b.kind().equals("milestone")&&json.isObject()){
    if(json.path("version").asInt()!=1||!json.path("constructor").asText().equals("BlockedPin")||!json.path("reason").isTextual()||json.path("reason").asText().isEmpty()||json.path("reason").asText().length()>512)throw new IOException("invalid blocked milestone pin");
    return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("BlockedPin").setValue(record("reason",text(json.path("reason").asText())))).build();
   }
   if(b.kind().equals("milestone"))return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("DeliveryPin").setValue(record("deliveryCommit",text(json.get(0).asText()),"issueDigest",text(json.get(1).asText()),"voteCommentId",integer(json.get(2).asLong()),"voteCommentAt",timestamp(Instant.parse(json.get(3).asText()))))).build();
  if(!json.isArray()||json.size()!=2||!json.get(0).asText().matches("[0-9a-f]{40}")||!json.get(1).isArray())throw new IOException("invalid queue pin");
  var files=ValueOuterClass.List.newBuilder();for(var f:json.get(1)){if(!f.isArray()||f.size()!=4||!f.get(2).asText().matches("[0-9a-f]{40}")||f.get(1).asText().equals("removed"))throw new IOException("invalid queue file pin");files.addElements(record("path",text(f.get(0).asText()),"blob",text(f.get(2).asText())));}
  if(files.getElementsCount()==0)throw new IOException("empty queue pin");
  return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("ProposalPin").setValue(record("headCommit",text(json.get(0).asText()),"files",ValueOuterClass.Value.newBuilder().setList(files).build()))).build();
 }
 static ValueOuterClass.Value source(SourceOpenerQueue.Binding b)throws IOException {return record("credentialCid",ValueOuterClass.Value.newBuilder().setContractId(b.credentialCid()).build(),"expectedFingerprint",text(b.fingerprint()),"expectedVersion",integer(b.version()),"pin",pin(b),"originalProposal",integer(b.kind().equals("milestone")?Long.parseLong(b.amendmentOriginal()):b.number()),"previousRound",optionalText(b.previousRound()));}
 static ValueOuterClass.Value agenda(SourceOpenerQueue.Binding b){return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor(b.kind().equals("proposal")?"Grant":"Milestone").setValue(record("kind",text(b.kind()),"url",text("https://github.com/"+b.repo()+(b.kind().equals("proposal")?"/pull/":"/issues/")+b.number()),"contentVersion",text(b.fingerprint())))).build();}
 /**
  * Rounds this process selected as historical, by round id. Populated by the scheduler from
  * {@link HistoricalPolicySelection} BEFORE the champion gate, so the opening path only consults a
  * decision already made and never classifies anything itself.
  */
 private final Map<String,OpeningPolicySelection.Proof> historicalRounds=new HashMap<>();
 /** Null unless an explicit approved decider identity is configured; null means ballot-only. */
 private HistoricalRoundBindingLedger bindings;
 /**
  * Marks a round historical, bound to the PROOF its selection was made from.
  *
  * <p>Not a boolean set: a round whose opening failed would otherwise stay marked and reopen later
  * under a policy its current evidence no longer supports. {@link #withdrawHistorical} clears the
  * intent whenever the proposal classifies ordinary, so a retry carries the same evidence identity
  * or none at all.
  */
 public void selectHistorical(String roundId,OpeningPolicySelection.Proof proof) {
  if(roundId!=null&&!roundId.isBlank()&&proof!=null)historicalRounds.put(roundId,proof);
 }
 /** Clears any historical intent for this round. */
 public void withdrawHistorical(String roundId){if(roundId!=null)historicalRounds.remove(roundId);}
 /** True when this round currently carries historical intent; test and diagnostic seam. */
 boolean historicalSelected(String roundId){return historicalRounds.containsKey(roundId);}
 /** The proof this round's historical intent is bound to, or null. */
 OpeningPolicySelection.Proof historicalProof(String roundId){return historicalRounds.get(roundId);}
 /** Current historical intent for this round; the queue refuses to open a historical-only row without it. */
 public boolean historicalIntentHeld(String roundId){return historicalRounds.containsKey(roundId);}
 /** Installs the configured historical decider identity; absent configuration leaves ballot-only. */
 public void historicalIdentity(HistoricalOpeningConfig identity) {
  bindings=identity==null?null:new HistoricalRoundBindingLedger(rpc,party,impl,user,identity);
 }
 /**
  * The pinned governor's permanent-plus-alternate electorate, read from the ledger rather than
  * configured, so the disjointness check cannot be satisfied by a narrower supplied set.
  */
 private Set<String> electorate()throws IOException {
  var rows=rpc.active(RULE,"AgendaGovernor").stream().filter(e->e.getContractId().equals(governor)).toList();
  if(rows.size()!=1)throw new IOException("BLOCKED: pinned governor missing or ambiguous");
  var arguments=rows.getFirst().getCreateArguments();
  // STRICT decode of BOTH member sets through the existing canonical party reader. An earlier
  // version caught IOException per set, which meant a malformed governor silently produced a
  // smaller or empty electorate and the decider could hide inside the set that failed to decode.
  // Both sets must now decode or this fails closed, before any binding or proposal is submitted.
  var permanent=ServiceLedgerValues.parties(arguments,"permanent");
  var alternates=ServiceLedgerValues.parties(arguments,"alternates");
  if(permanent.size()!=5)throw new IOException("BLOCKED: pinned governor permanent electorate must be five");
  if(alternates.size()!=2)throw new IOException("BLOCKED: pinned governor alternates must be two");
  var members=new HashSet<String>(permanent);
  // Disjoint sets: a party counted twice would shrink the electorate the decider is checked
  // against, so an overlap is a malformed governor rather than a merge to be absorbed.
  for(String alternate:alternates)
   if(!members.add(alternate))throw new IOException("BLOCKED: pinned governor member sets overlap");
  if(members.size()!=7)throw new IOException("BLOCKED: pinned governor electorate must be seven");
  return Set.copyOf(members);
 }
 private final Map<String,VerifiedAmendment> amendments=new HashMap<>();
 private final Map<String,SourceOpenerQueue.AmendmentCommitment> commitments=new HashMap<>();
 public SourceOpenerQueue.AmendmentCommitment commitment(String round)throws IOException {var c=commitments.get(round);if(c==null)throw new IOException("amendment commitment unavailable");return c;}
 public void restoreCommitment(String round,SourceOpenerQueue.AmendmentCommitment c)throws IOException {var old=commitments.putIfAbsent(round,c);if(old!=null&&!old.equals(c))throw new IOException("amendment commitment conflict");}
 /**
  * An amended proposal with several GitVotes has one External receipt per vote. The earliest vote
  * stands for the original, because a later vote can never change that choice. Any other set of
  * receipts is returned unchanged, so the caller's uniqueness check still applies.
  */
 private static List<EventOuterClass.CreatedEvent> earliestVote(List<EventOuterClass.CreatedEvent> receipts)throws IOException {
  if(receipts.size()<2)return receipts;
  EventOuterClass.CreatedEvent earliest=null;long lowest=Long.MAX_VALUE;
  for(var receipt:receipts) {
   String creation=safe(receipt,"roundId").replaceFirst("^.*/vote/","");
   if(!RoundAuthorityCodec.of(receipt.getCreateArguments()).equals(RoundAuthorityCodec.EXTERNAL)||!creation.matches("[1-9][0-9]{0,17}"))return receipts;
   if(Long.parseLong(creation)<lowest){lowest=Long.parseLong(creation);earliest=receipt;}
  }
  return List.of(earliest);
 }
 public SourceOpenerQueue.Binding bindAmendment(SourceEvidenceCollector.Ready ready,VerifiedAmendment verified)throws IOException {
  if(verified.amending()!=ready.number())throw new IOException("amendment source mismatch");
  var b=bind(ready);amendments.put(b.roundId(),verified);
  var matches=new ArrayList<EventOuterClass.CreatedEvent>();
   for(var receipt:rpc.active(RULE,"AgendaRoundReceipt"))
    if(matchesOriginal(receipt,verified))matches.add(receipt);
   var originals=earliestVote(matches);
   if(originals.size()!=1)throw new IOException("unique active original receipt required");String originalRound=IntakeLedger.text(originals.getFirst().getCreateArguments(),"roundId");
  var originalSnapshot=IntakeLedger.field(originals.getFirst().getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
  String originalEncoded=Base64.getEncoder().encodeToString(normalized(IntakeLedger.field(originalSnapshot,"pin")).toByteArray());String amendingEncoded=Base64.getEncoder().encodeToString(normalized(pin(b)).toByteArray());
  var c=new SourceOpenerQueue.AmendmentCommitment(verified.repo(),verified.original(),verified.amending(),originalRound,originalEncoded,amendingEncoded,verified.manifestDigest(),verified.evidenceId());restoreCommitment(b.roundId(),c);
  return new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),b.pinJson(),"",Long.toString(verified.original()));
 }
 private IntakePlan plan(SourceOpenerQueue.Binding b)throws IOException {return IntakePlan.bound(new IntakeSource("source-"+b.number(),b.kind().equals("proposal")?IntakeSource.AgendaConstructor.Grant:IntakeSource.AgendaConstructor.Milestone,b.kind(),"https://github.com/"+b.repo()+(b.kind().equals("proposal")?"/pull/":"/issues/")+b.number(),b.fingerprint(),IntakeSource.Evidence.CURATED_UNVERIFIED),b.roundId(),agenda(b),source(b));}
 public List<Long> demoInventory(String kind)throws IOException {
  if(!Set.of("proposal","milestone").contains(kind))throw new IOException("invalid inventory kind");var selected=new TreeSet<Long>();var seen=new HashSet<Long>();var rows=rpc.active(CREDENTIAL,"SourceObservationCredential");long bytes=0;
  for(var event:rows){bytes+=event.getSerializedSize();if(seen.size()>=10000||bytes>20_000_000)throw new IOException("bounded opener ACS unavailable");var credential=CanonicalSourceCredential.decode(event,party);var o=credential.observation();if(!seen.add(o.number()))throw new IntegrationStageFailure(IntegrationStageFailure.Stage.credential_decode);if(o.kind()==(kind.equals("proposal")?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE)&&ConcordiaDemoScope.candidate(ConcordiaDemoScope.REPO,o.kind(),o.number()))selected.add(o.number());}
  if(selected.size()>50)throw new IntegrationStageFailure(IntegrationStageFailure.Stage.inventory_scope_limit);return List.copyOf(selected);
 }
 /**
  * Demo-ledger approval state of a milestone's parent proposal. A milestone round may only open
  * once the parent is {@link #APPROVED}, which means an {@code ApprovedGrantProposal} created by
  * the Executor exists on this ledger. A merged or approved pull request on GitHub is not an
  * approval here, and is never consulted.
  */
 public enum ParentState {
  /** An ApprovedGrantProposal for the parent exists on the ledger; the milestone may open. */
  APPROVED(null,null),
  /** A parent round is open, or resolved affirmatively but not yet executed; retry later. */
  PENDING(IntakeBatchOutcome.PARENT_PENDING,IntakeBatchOutcome.SkipReason.PARENT_PENDING),
  /** A parent round exists but was resolved no, lapsed or undecided; never retried. */
  REJECTED(IntakeBatchOutcome.PARENT_REJECTED,IntakeBatchOutcome.SkipReason.PARENT_REJECTED),
  /** No parent round exists on the ledger, or no parent is recorded; retry later. */
  ABSENT(IntakeBatchOutcome.PARENT_ABSENT,IntakeBatchOutcome.SkipReason.PARENT_ABSENT);
  private final IntakeBatchOutcome outcome;private final IntakeBatchOutcome.SkipReason reason;
  ParentState(IntakeBatchOutcome outcome,IntakeBatchOutcome.SkipReason reason){this.outcome=outcome;this.reason=reason;}
  /** Batch outcome for a gated source; APPROVED is not a gate result and has none. */
  public IntakeBatchOutcome outcome(){if(outcome==null)throw new IllegalStateException("approved parent is not a skip");return outcome;}
  /** Bounded scheduler skip reason; APPROVED is not a gate result and has none. */
  public IntakeBatchOutcome.SkipReason skipReason(){if(reason==null)throw new IllegalStateException("approved parent is not a skip");return reason;}
  /** Retryable gates must never advance a collection watermark; REJECTED may. */
  public boolean retryable(){return this==PENDING||this==ABSENT;}
 }
 /** Catalogued milestone number to recorded parent proposal number; milestones without one are absent. */
 public Map<Long,Long> milestoneParents()throws IOException {
  var parents=new HashMap<Long,Long>();long bytes=0;int seen=0;
  for(var event:rpc.active(CREDENTIAL,"SourceObservationCredential")){
   bytes+=event.getSerializedSize();if(++seen>10000||bytes>20_000_000)throw new IOException("bounded opener ACS unavailable");
   var observation=CanonicalSourceCredential.decode(event,party).observation();
   if(observation.kind()!=SourceObservation.Kind.MILESTONE)continue;
   Long parent=observation.parentPR();
   if(parent!=null&&parent<1)throw new IOException("invalid milestone parent proposal");
   if(parent!=null&&parents.put(observation.number(),parent)!=null)throw new IOException("duplicate source number key");
  }
  return Map.copyOf(parents);
 }
 /** Exact proposal number carried by a source snapshot field, or null when it is not a proposal. */
 private static Long proposalNumber(ValueOuterClass.Value field)throws IOException {
  var value=field;
  if(value.hasOptional()){if(!value.getOptional().hasValue())return null;value=value.getOptional().getValue();}
  if(!value.hasRecord())return null;
  var observation=IntakeLedger.field(value.getRecord(),"observation");
  if(!observation.hasRecord())return null;
  var kind=IntakeLedger.field(observation.getRecord(),"kind");
  if(!kind.hasEnum()||!kind.getEnum().getConstructor().equals("SourceProposal"))return null;
  long number=IntakeLedger.number(observation.getRecord(),"number");
  return number>0?number:null;
 }
 /**
  * Counts the receipt reads made by {@link #lineageReceipts} ALONE.
  *
  * <p>Test seam, and a narrow one: the queue's own reconciliation reads the same template once per
  * queued row, so a total read count cannot distinguish "lineage read once per cycle" from
  * "lineage read once per proposal". This counter is incremented only on the lineage path, so the
  * per-cycle claim is measurable. Never consulted by production logic.
  */
 private int lineageReads;
 int lineageReads(){return lineageReads;}
 /**
  * Active proposal round receipts, reduced to what informational lineage needs.
  *
  * <p>ONE bounded ACS read, for the whole cycle, through the same {@code rpc.active} path every
  * other receipt read uses, so it inherits the existing event, byte and signatory bounds. It is
  * deliberately NOT folded into {@link #parentStates}: that read is keyed by parent number and
  * extracts round outcomes, so widening it would change a gate that decides whether milestones
  * open. Lineage decides nothing, so it gets its own read and cannot perturb the gate.
  *
  * <p>Milestones and anything without a usable {@code ProposalPin} are dropped HERE, so the pure
  * helper never has to know about Daml shapes. A malformed or unreadable receipt is skipped rather
  * than thrown: lineage is informational, so one bad ACS row must never stop a cycle that opens
  * rounds. Costs zero GitHub requests.
  */
 public List<SourceLineage.Receipt> lineageReceipts()throws IOException {
  lineageReads++;
  var out=new ArrayList<SourceLineage.Receipt>();
  for(var event:rpc.active(RULE,"AgendaRoundReceipt")) {
   // EVERY per-row step is inside the try, including the roundId read. safe() swallows IOException
   // but a malformed row can still raise a RuntimeException from the protobuf accessors, and one
   // bad row must cost only itself: outside the try it would abort the whole read and lose the
   // relations of every other round.
   try {
    String round=safe(event,"roundId");
    if(round.isEmpty())continue;
    var optional=IntakeLedger.field(event.getCreateArguments(),"sourceSnapshot");
    if(!optional.hasOptional()||!optional.getOptional().hasValue()||!optional.getOptional().getValue().hasRecord())continue;
    var snapshot=optional.getOptional().getValue().getRecord();
    Long number=proposalNumber(optional);
    // Not a proposal (a milestone, or an architecture round with no source): never lineage.
    if(number==null)continue;
    var pin=IntakeLedger.field(snapshot,"pin");
    if(!pin.hasVariant()||!pin.getVariant().getConstructor().equals("ProposalPin")
      ||!pin.getVariant().getValue().hasRecord())continue;
    var paths=new LinkedHashSet<String>();
    for(var file:IntakeLedger.field(pin.getVariant().getValue().getRecord(),"files").getList().getElementsList()) {
     if(!file.hasRecord())continue;
     String path=IntakeLedger.text(file.getRecord(),"path");
     if(!path.isBlank())paths.add(path);
    }
    if(paths.isEmpty())continue;
    out.add(new SourceLineage.Receipt(number,round,true,paths));
   }catch(IOException|RuntimeException malformed){ /* informational only: skip this row, never fail the cycle */ }
  }
  return List.copyOf(out);
 }
 /** True when an execution outcome is a resolved affirmative vote, per the Executor contract. */
 private static boolean affirmative(ValueOuterClass.Value outcome) {
  if(!outcome.hasOptional()||!outcome.getOptional().hasValue())return false;
  var value=outcome.getOptional().getValue();
  return value.hasVariant()&&value.getVariant().getConstructor().equals("AV_Bool")
    &&value.getVariant().getValue().hasBool()&&value.getVariant().getValue().getBool();
 }
 /** Parent approval state of one proposal number. */
 public ParentState parentState(long parent)throws IOException {return parentStates(Set.of(parent)).get(parent);}
 /**
  * Approval state of every requested parent proposal, from four bounded ledger reads and no GitHub
  * request. Matching is exact on the proposal number carried by the contract's own source snapshot,
  * never on a URL substring or title.
  *
  * <p>The four reads are separate calls at separate offsets, so the ledger may advance between
  * them. They are therefore issued in LIFECYCLE ORDER, oldest stage first: receipts, proposals,
  * executions, approvals. A round only ever moves forward through that sequence, so a later stage
  * is read at a later moment than the earlier stage it replaces, and concurrent progress can only
  * make a parent look MORE advanced, never make an advancing parent look terminal.
  *
  * <p>That ordering closes the window because each transition is one atomic Daml choice.
  * {@code ProposeAgenda} creates the proposal and its receipt together, so a receipt seen first
  * means its proposal already existed. {@code ResolveAgenda} archives the proposal and creates the
  * execution together. {@code Executable_Execute} is a consuming choice
  * ({@code cap-governance/interfaces/executable/daml/Cap/Governance/ExecutableV1.daml:46}, declared
  * {@code choice}, not {@code nonconsuming}), and its BabyCDF implementation creates the approval in
  * the same transaction ({@code impl/daml/Cap/Examples/BabyCdf/RuleVote.daml:388}). Consuming the
  * execution and creating the approval are therefore atomic, so an execution absent from the third
  * read has already produced the approval the fourth read observes.
  * REJECTED therefore rests on positive evidence: a Grant receipt
  * observed BEFORE the later reads, with no proposal, no affirmative execution and no approval
  * found after it. Absence alone at one instant never yields REJECTED, because a parent whose
  * receipt does not yet exist is ABSENT, which is retryable.
  */
 public Map<Long,ParentState> parentStates(Set<Long> parents)throws IOException {
  for(long parent:parents)if(parent<1)throw new IOException("invalid parent proposal number");
  if(parents.isEmpty())return Map.of();
  // 1. Receipts first. A receipt is the durable record of a round that was opened, and it is
  // created atomically with its proposal, so reading it first can only understate progress.
  var resolved=new HashSet<Long>();
  for(var event:rpc.active(RULE,"AgendaRoundReceipt")) {
   var args=event.getCreateArguments();
   Long number=proposalNumber(IntakeLedger.field(args,"sourceSnapshot"));
   if(number==null||!parents.contains(number))continue;
   var agenda=IntakeLedger.field(args,"agenda");
   if(agenda.hasVariant()&&agenda.getVariant().getConstructor().equals("Grant"))resolved.add(number);
  }
  // 2. Then active proposals: a round still open has no verdict yet.
  var pending=new HashSet<Long>();
  for(var event:rpc.active(RULE,"AgendaProposal")) {
   Long number=proposalNumber(IntakeLedger.field(event.getCreateArguments(),"sourceSnapshot"));
   if(number!=null&&parents.contains(number))pending.add(number);
  }
  // 3. Then affirmative executions: resolved yes, awaiting the Executor.
  for(var event:rpc.active(RULE,"AgendaExecution")) {
   var args=event.getCreateArguments();
   Long number=proposalNumber(IntakeLedger.field(args,"sourceSnapshot"));
   if(number==null||!parents.contains(number))continue;
   var agenda=IntakeLedger.field(args,"agenda");
   if(!agenda.hasVariant()||!agenda.getVariant().getConstructor().equals("Grant"))continue;
   if(affirmative(IntakeLedger.field(args,"outcome")))pending.add(number);
  }
  // 4. Approvals last, the newest stage, so an approval created during this scan is still seen.
  var approved=new HashSet<Long>();var malformed=new HashSet<Long>();
  for(var event:rpc.active(RULE,"ApprovedGrantProposal")) {
   var args=event.getCreateArguments();
   Long number=proposalNumber(IntakeLedger.field(args,"sourceSnapshot"));
   if(number==null||!parents.contains(number))continue;
   // An approval whose own subject disagrees with its snapshot is never evidence of approval, and
   // never fatal for the cycle: that parent is held ABSENT so every other milestone keeps running.
   var subject=IntakeLedger.field(args,"proposal");
   String url="https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+number;
   if(!subject.hasRecord()||!IntakeLedger.text(subject.getRecord(),"kind").equals("proposal")
     ||!url.equals(IntakeLedger.text(subject.getRecord(),"url"))) {
    if(malformed.add(number))System.err.println("[Intake] parent approval subject mismatch parent="+number
      +" expected="+url+"; treated as parent_absent, never as approved");
    continue;
   }
   approved.add(number);
  }
  var rejected=new HashSet<Long>();
  for(var event:rpc.active(RULE,"SourceAttemptLifecycle")) {
   var record=event.getCreateArguments();
   if(!IntakeLedger.text(record,"kind").equals("proposal"))continue;
   long number=IntakeLedger.number(record,"number");
   if(!parents.contains(number))continue;
   String lifecycle=IntakeLedger.field(record,"state").getEnum().getConstructor();
   if(lifecycle.equals("SourceAttemptRejected"))rejected.add(number);
   else if(lifecycle.equals("SourceAttemptLive")||lifecycle.equals("SourceAttemptApproved"))pending.add(number);
  }
  var states=new HashMap<Long,ParentState>();
  for(long parent:parents)states.put(parent,
    malformed.contains(parent)&&!approved.contains(parent)?ParentState.ABSENT
    :approved.contains(parent)?ParentState.APPROVED
    :pending.contains(parent)?ParentState.PENDING
    :rejected.contains(parent)?ParentState.REJECTED:ParentState.ABSENT);
  return Map.copyOf(states);
 }
 public boolean hasRoundOrHistoricalDecision(long number)throws IOException {
   for(var event:rpc.active(RULE,"AgendaRoundReceipt")) {
    var snapshot=IntakeLedger.field(event.getCreateArguments(),"sourceSnapshot");
    if(snapshot.hasOptional()&&snapshot.getOptional().hasValue()) {
     var value=snapshot.getOptional().getValue();
     if(!value.hasRecord()) throw new IOException("malformed existing round snapshot");
     var observation=ServiceLedgerValues.record(value.getRecord(),"observation");
     if(IntakeLedger.number(observation,"number")==number)return true;
    }
   }
   for(var event:rpc.active(HistoricalDecisionLedger.HISTORICAL_MODULE,HistoricalDecisionLedger.ATTESTATION)) {
    var evidence=ServiceLedgerValues.record(event.getCreateArguments(),"evidence");
    if(IntakeLedger.number(evidence,"number")==number)return true;
   }
   return parentState(number)!=ParentState.ABSENT;
  }
  public Map<Long,Instant> sourceUpdates()throws IOException {
  var updates=new HashMap<Long,Instant>();long bytes=0;int seen=0;
  for(var event:rpc.active(CREDENTIAL,"SourceObservationCredential")){
   bytes+=event.getSerializedSize();if(++seen>10000||bytes>20_000_000)throw new IOException("bounded opener ACS unavailable");
   var observation=CanonicalSourceCredential.decode(event,party).observation();
   if(updates.put(observation.number(),observation.updatedAt())!=null)throw new IOException("duplicate source number key");
  }return Map.copyOf(updates);
 }
 public List<Long> inventory(String kind)throws IOException {
  if(!Set.of("proposal","milestone").contains(kind))throw new IOException("invalid inventory kind");
  var numbers=new TreeSet<Long>();long bytes=0;int seen=0;
  for(var e:rpc.active(CREDENTIAL,"SourceObservationCredential")){bytes+=e.getSerializedSize();
   if(++seen>10000||bytes>20_000_000)throw new IOException("bounded opener ACS unavailable");
   var o=CanonicalSourceCredential.decode(e,party).observation();if(o.kind()==(kind.equals("proposal")?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE))numbers.add(o.number());}
  // Return the complete bounded ACS inventory; scheduler restrictions precede its queue bound.
  return List.copyOf(numbers);
 }
 public void retainMilestoneEvidence(SourceEvidenceCollector.Batch batch)throws IOException {
  for(var e:batch.entries())if(!e.type().equals("command")&&!e.type().equals("label"))throw new IOException("unexpected milestone evidence type");
  // Read-only validation of latest head/receipt integrity; never archives either.
  for(var head:rpc.active(RULE,"SourceRoundHead")){
   long number=IntakeLedger.number(head.getCreateArguments(),"number");String latest=IntakeLedger.text(head.getCreateArguments(),"latest");
   var receipts=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(r->latest.equals(safe(r,"roundId"))).toList();
   if(receipts.size()!=1)throw new IOException("dangling milestone head/reset; reconciliation blocked");
   var copied=IntakeLedger.field(receipts.getFirst().getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
   var observation=IntakeLedger.field(copied,"observation").getRecord();
   if(!IntakeLedger.field(copied,"opener").getParty().equals(party)||!IntakeLedger.field(observation,"kind").getEnum().getConstructor().equals("SourceMilestone")||IntakeLedger.number(observation,"number")!=number)throw new IOException("foreign milestone head receipt");
  }
 }
 public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding b,Optional<Instant> deadline)throws IOException {
  if(b.kind().equals("proposal")&&!b.amendmentOriginal().isEmpty())return SourceOpenerQueue.Ledger.super.classify(b,deadline);
  var receipts=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();
  if(receipts.isEmpty())return Optional.empty();
  if(receipts.size()!=1)throw new IOException("duplicate opener receipt");
  var proposals=rpc.active(RULE,"AgendaProposal").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();
  var credentials=rpc.active(CREDENTIAL,"SourceObservationCredential").stream().filter(e->e.getContractId().equals(b.credentialCid())).toList();
  // previousDigest is the DECLARED TRAILING Optional of SourceObservationCredential, so the
  // Ledger API elides it on every version-1 credential. Reading it raw rejected the valid None
  // and failed this reconciliation AFTER the round had already been submitted. The template
  // lineage rule is still enforced, so no malformed credential becomes acceptable here.
  Optional<ValueOuterClass.Value> previous=Optional.empty();
  if(credentials.size()==1){var credential=credentials.getFirst().getCreateArguments();
   IntakeLedger.credentialPreviousDigest(credential,IntakeLedger.number(credential,"version"));
   previous=Optional.of(IntakeLedger.optionalField(credential,"previousDigest"));}
  var result=SourceReceiptClassifier.classify(party,b,deadline,receipts.getFirst(),proposals,previous);
  return Optional.of(result);
 }
 public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b)throws IOException {
   return proof(b,Optional.empty());}
   /** True when the pinned governor FULL was bound to is active and visible to this opener. */
   public boolean governorActive()throws IOException {
    var rows=rpc.active(RULE,"AgendaGovernor").stream().filter(e->e.getContractId().equals(governor)).toList();
    if(rows.size()>1)throw new IOException("ambiguous pinned governor");
    if(rows.isEmpty())return false;
    var found=rows.getFirst();
    if(!found.getSignatoriesList().equals(List.of(party)))throw new IOException("foreign governor signatories");
    return IntakeLedger.field(found.getCreateArguments(),"opener").getParty().equals(party);
   }
   public boolean receiptExists(SourceOpenerQueue.Binding b)throws IOException {return receiptExists(b,Optional.empty());}
   /**
    * Existence of the authoritative round receipt. When the caller supplies the persisted closing
    * deadline, the full {@link #proof} path runs, which also verifies an active proposal's subject
    * and authoritative deadline. Without one, only receipt presence is checked, because an active
    * proposal carries no deadline provenance here and {@code proof} would refuse by design.
    */
   public boolean receiptExists(SourceOpenerQueue.Binding b,Optional<java.time.Instant> persistedDeadline)throws IOException {
    if(persistedDeadline.isPresent())return proof(b,persistedDeadline).isPresent();
    var found=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();
    if(found.size()>1)throw new IOException("duplicate opener receipt");
    return !found.isEmpty();
  }
  public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b,Optional<java.time.Instant> expectedDeadline)throws IOException {
  var receipts=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();if(receipts.size()>1)throw new IOException("duplicate opener receipt");
  if(receipts.isEmpty())return Optional.empty();
  if(b.kind().equals("proposal")&&!b.amendmentOriginal().isEmpty()) {
   var relations=rpc.active("Cap.Examples.BabyCdf.SourceAgenda","SourceAmendmentRound").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();
   if(relations.size()!=1)throw new IOException("amendment durable relation missing/conflicting");
   var relation=IntakeLedger.field(relations.getFirst().getCreateArguments(),"relation").getRecord();
   var expected=commitment(b.roundId());
   if(!IntakeLedger.text(relation,"originalRound").equals(expected.originalRound())||!IntakeLedger.text(relation,"manifestDigest").equals(expected.manifestDigest())||IntakeLedger.number(relation,"evidenceId")!=expected.evidenceId())throw new IOException("amendment durable commitment mismatch");
   var expectedAmending=pin(b);if(!Base64.getEncoder().encodeToString(normalized(IntakeLedger.field(relation,"amendingPin")).toByteArray()).equals(expected.amendingPin())||!normalized(IntakeLedger.field(relation,"amendingPin")).equals(normalized(expectedAmending)))throw new IOException("amending pin swapped");
   var originalRows=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->expected.originalRound().equals(safe(e,"roundId"))).toList();if(originalRows.size()!=1)throw new IOException("original receipt missing/reset");
   var originalSnapshot=IntakeLedger.field(originalRows.getFirst().getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
   if(!Base64.getEncoder().encodeToString(normalized(IntakeLedger.field(relation,"originalPin")).toByteArray()).equals(expected.originalPin())||!normalized(IntakeLedger.field(relation,"originalPin")).equals(normalized(IntakeLedger.field(originalSnapshot,"pin"))))throw new IOException("original pin swapped");
   if(IntakeLedger.number(relation,"originalNumber")!=expected.original()||IntakeLedger.number(relation,"amendingNumber")!=expected.amending()||IntakeLedger.number(relation,"originalNumber")!=Long.parseLong(b.amendmentOriginal())||IntakeLedger.number(relation,"amendingNumber")!=b.number()||!IntakeLedger.text(relation,"repo").equals(b.repo()))throw new IOException("amendment durable identity mismatch");
  }
  var request=new Intake.Request("queue",party,"automatic",b.roundId(),"source-"+b.number(),120,0);
  var operation=proofLedger.verifiedOperation(request,plan(b)).orElseThrow(()->new IOException("receipt lacks linked action proof"));
  var activeProposals=rpc.active(RULE,"AgendaProposal").stream().filter(e->b.roundId().equals(safe(e,"roundId"))).toList();
   if(activeProposals.size()>1)throw new IOException("duplicate active proposal for round");
   boolean active=!activeProposals.isEmpty();
   if(active){
    var proposal=activeProposals.get(0);
    proofLedger.verifyActiveProposal(proposal,operation,request,plan(b));
    var subject=IntakeLedger.field(proposal.getCreateArguments(),"subject").getRecord();
    String expectedUrl="https://github.com/"+b.repo()+(b.kind().equals("proposal")?"/pull/":"/issues/")+b.number();
    if(!expectedUrl.equals(IntakeLedger.text(subject,"url"))||!b.fingerprint().equals(IntakeLedger.text(subject,"body")))throw new IOException("active proposal subject mismatch");
    var closesAt=ServiceLedgerValues.closesAt(proposal.getCreateArguments());
    if(SourceOpenerQueue.external(b)) {
     if(!RoundAuthorityCodec.of(proposal.getCreateArguments()).equals(RoundAuthorityCodec.EXTERNAL))throw new IOException("active proposal is not an external round");
     // The pinned terms must be exactly this vote, closed exactly when the round says it closed.
     var terms=RoundAuthorityCodec.external(expectedUrl,SourceOpenerQueue.externalVote(b),b.eventAt(),closesAt.orElse(null));
     if(!ServiceLedgerValues.sameValue(terms,IntakeLedger.field(proposal.getCreateArguments(),RoundAuthorityCodec.FIELD)))throw new IOException("active proposal source vote mismatch");
     return Optional.of(new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false,proposal.getContractId(),closesAt.map(Instant::toString).orElse("")));
    }
    if(expectedDeadline.isEmpty())throw new IOException("active proposal deadline provenance unavailable");
    var deadline=closesAt.orElseThrow(()->new IOException("active proposal lacks authoritative deadline"));
    if(!deadline.equals(expectedDeadline.get()))throw new IOException("active proposal persisted deadline mismatch");
    return Optional.of(new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false,proposal.getContractId(),deadline.toString()));
   }
  return Optional.of(new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),!active));
 }
 private static ValueOuterClass.Value normalized(ValueOuterClass.Value v){
  var b=v.toBuilder();if(v.hasRecord()){var r=v.getRecord().toBuilder().clearRecordId().clearFields();for(var f:v.getRecord().getFieldsList())r.addFields(f.toBuilder().setValue(normalized(f.getValue())));b.setRecord(r);}else if(v.hasVariant())b.setVariant(v.getVariant().toBuilder().clearVariantId().setValue(normalized(v.getVariant().getValue())));else if(v.hasList()){var l=v.getList().toBuilder().clearElements();for(var e:v.getList().getElementsList())l.addElements(normalized(e));b.setList(l);}return b.build();
 }
 private static String safe(EventOuterClass.CreatedEvent e,String label){try{return IntakeLedger.text(e.getCreateArguments(),label);}catch(IOException invalid){return "";}}
 /**
  * Counts the receipt reads made by {@link #openedMilestoneNumbers} ALONE.
  *
  * <p>Test seam, and a narrow one, for the same reason {@link #lineageReads} exists: the queue's
  * reconciliation and the parent gate read the same template in the same cycle, so a TOTAL read
  * count cannot distinguish "the admission filter read once" from "the admission filter did not run
  * and something else read twice". Laziness is only provable against a counter scoped to this one
  * call. Never consulted by production logic.
  */
 private int openedMilestoneReads;
 int openedMilestoneReads(){return openedMilestoneReads;}
 /**
  * Milestone NUMBERS this ledger already attests a round receipt for, from ONE bounded receipt
  * read and no GitHub request.
  *
  * <p>Exists for the approved-parent admission clause of {@code admit=new}, which must decide
  * "is this milestone already open?" BEFORE any collection. {@link #milestoneAlreadyOpened} cannot
  * answer that: it takes a {@link SourceOpenerQueue.Binding}, which only exists after the three
  * evidence requests have already been spent, so using it would make the admission decision cost
  * exactly what the decision is supposed to avoid.
  *
  * <p>Deliberately NARROWER than {@link #milestoneAlreadyOpened}: it reports presence only. The
  * duplicate-receipt refusal and the receipt-less active proposal refusal stay where they are, on
  * the opening path, because this read informs an ADMISSION filter and a filter must not be able to
  * fail a cycle over a reconciliation condition that the opening path already handles. A malformed
  * agenda is skipped here for the same reason.
  *
  * <p>Called LAZILY, only on a cycle that has at least one approved-parent candidate, so an idle
  * cycle performs no read at all. S3 reconciliation remains the authority on not double-opening;
  * this only keeps the common case from paying requests to rediscover it.
  *
  * <p>This method still THROWS when the ACS is unavailable or exceeds its bounds, exactly like every
  * other read here. The caller is required to fail OPEN around it: the scheduler catches both
  * {@code IOException} and {@code RuntimeException}, admits no approved-parent milestone for that
  * cycle and logs one notice, because an admission filter must never abort a cycle that would
  * otherwise maintain every known row. Keeping the throw here rather than swallowing it inside
  * leaves that policy where it is visible, and leaves this method honest about having read nothing.
  */
 public Set<Long> openedMilestoneNumbers()throws IOException {
  openedMilestoneReads++;
  var opened=new HashSet<Long>();
  String prefix="https://github.com/"+SourceEvidenceCollector.REPO+"/issues/";
  for(var receipt:rpc.active(RULE,"AgendaRoundReceipt")) {
   try {
    var agenda=IntakeLedger.field(receipt.getCreateArguments(),"agenda");
    if(!agenda.hasVariant()||!agenda.getVariant().getConstructor().equals("Milestone"))continue;
    var subject=agenda.getVariant().getValue();
    if(!subject.hasRecord())continue;
    String url=IntakeLedger.text(subject.getRecord(),"url");
    if(!url.startsWith(prefix))continue;
    String tail=url.substring(prefix.length());
    if(!tail.matches("[1-9][0-9]{0,18}"))continue;
    opened.add(Long.parseLong(tail));
   }catch(IOException|RuntimeException malformed){ /* admission filter only: never fail the cycle */ }
  }
  return Set.copyOf(opened);
 }
 public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b)throws IOException {
  if(!b.previousRound().isEmpty()) {
   for(var event:rpc.active(RULE,"SourceAttemptLifecycle")) {
    var record=event.getCreateArguments();
    if(IntakeLedger.number(record,"number")==b.number()&&IntakeLedger.text(record,"kind").equals("milestone")
       &&IntakeLedger.field(record,"opener").getParty().equals(party)
       &&IntakeLedger.text(record,"latest").equals(b.previousRound())
       &&IntakeLedger.field(record,"state").getEnum().getConstructor().equals("SourceAttemptRetryable"))return false;
   }
  }
  String url="https://github.com/"+b.repo()+"/issues/"+b.number();
  int matches=0;
  for(var receipt:rpc.active(RULE,"AgendaRoundReceipt")) {
   var agenda=IntakeLedger.field(receipt.getCreateArguments(),"agenda");
   if(!agenda.hasVariant())throw new IOException("receipt agenda unavailable");
   if(!agenda.getVariant().getConstructor().equals("Milestone"))continue;
   var subject=agenda.getVariant().getValue();
   if(!subject.hasRecord())throw new IOException("milestone receipt subject unavailable");
   if(url.equals(IntakeLedger.text(subject.getRecord(),"url")))matches++;
  }
  if(matches>1){System.err.println("[Intake] BLOCKED milestone="+url+" existingVotes="+matches+"; reconciliation required; no automatic changes");throw new SourceOpenerQueue.MilestoneConflict("multiple votes already exist for milestone; reconciliation required");}
  if(matches>0)return true;
  for(var proposal:rpc.active(RULE,"AgendaProposal")) {
   var subject=IntakeLedger.field(proposal.getCreateArguments(),"subject");
   if(!subject.hasRecord())throw new IOException("proposal subject unavailable");
   if(url.equals(IntakeLedger.text(subject.getRecord(),"url")))throw new SourceOpenerQueue.MilestoneConflict("milestone proposal without receipt; reconciliation required");
  }
  return false;
 }
 public boolean anyActiveRound()throws IOException {return !rpc.active(RULE,"AgendaProposal").isEmpty();}
 String openingState(long number,String kind)throws IOException {
  var matches=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
  for(var event:rpc.active(RULE,"SourceAttemptLifecycle")) {
   var record=event.getCreateArguments();
   if(IntakeLedger.number(record,"number")==number&&IntakeLedger.text(record,"kind").equals(kind)
      &&IntakeLedger.field(record,"opener").getParty().equals(party))matches.add(event);
  }
  if(matches.size()>1)throw new IOException("ambiguous source attempt lifecycle");
  return matches.isEmpty()?"":IntakeLedger.field(matches.getFirst().getCreateArguments(),"state").getEnum().getConstructor();
 }
 SourceEvidenceCollector.Ready attemptCapability(SourceEvidenceCollector.Ready ready)throws IOException {
  if(ready.external())return ready;
  var rows=rpc.active(RULE,"SourceAttemptLifecycle").stream().filter(event->{try{return IntakeLedger.number(event.getCreateArguments(),"number")==ready.number()
    && IntakeLedger.text(event.getCreateArguments(),"kind").equals(ready.kind())
    && IntakeLedger.field(event.getCreateArguments(),"opener").getParty().equals(party);}catch(IOException invalid){throw new java.io.UncheckedIOException(invalid);}}).toList();
  if(rows.size()>1)throw new IOException("ambiguous source attempt lifecycle");
  if(rows.isEmpty())return ready;
  var state=rows.getFirst().getCreateArguments();
  String status=IntakeLedger.field(state,"state").getEnum().getConstructor();
  if(!status.equals("SourceAttemptRetryable"))return ready;
  String previous=IntakeLedger.text(state,"latest");
  return ready.forAttempt(ready.roundId()+"/retry/"+SourceObservation.hash(previous),previous);
 }
 public SourceOpenerQueue.Binding bind(SourceEvidenceCollector.Ready ready)throws IOException {
  var candidates=rpc.active(CREDENTIAL,"SourceObservationCredential").stream().filter(e->{try{
   var record=e.getCreateArguments();var source=SourceCatalogueCodec.observation(IntakeLedger.field(record,"observation").getRecord());
   return source.number()==ready.number()&&source.kind()==(ready.kind().equals("proposal")?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE)
     &&IntakeLedger.field(record,"opener").getParty().equals(party)&&IntakeLedger.text(record,"repo").equals(SourceEvidenceCollector.REPO);
  }catch(IOException bad){return false;}}).toList();
  if(candidates.size()!=1)throw new IOException("exact registered source unavailable");var e=candidates.getFirst();var r=e.getCreateArguments();var observation=SourceCatalogueCodec.observation(IntakeLedger.field(r,"observation").getRecord());
  String previous=ready.attemptPrevious(),original="";
  if(ready.kind().equals("milestone")){if(observation.parentPR()==null)throw new IOException("milestone original proposal missing");original=Long.toString(observation.parentPR());}
  if(ready.kind().equals("milestone")&&!ready.external()){var heads=rpc.active(RULE,"SourceRoundHead").stream().filter(h->{try{return IntakeLedger.number(h.getCreateArguments(),"number")==ready.number();}catch(IOException bad){return false;}}).toList();if(heads.size()>1)throw new IOException("duplicate milestone head");if(!heads.isEmpty())previous=IntakeLedger.text(heads.getFirst().getCreateArguments(),"latest");retainMilestoneEvidence(new SourceEvidenceCollector.Batch(List.of(),List.of(),Instant.EPOCH,Instant.EPOCH));}
  return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,ready.number(),ready.kind(),e.getContractId(),IntakeLedger.number(r,"version"),IntakeLedger.text(r,"fingerprint"),observation.bodySha256(),ready.roundId(),ready.eventAt(),ready.sourceId(),ready.pinJson(),previous,original);
 }
 public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b)throws IOException {
  if(!b.kind().equals("milestone")||SourceOpenerQueue.external(b))return b;
  retainMilestoneEvidence(new SourceEvidenceCollector.Batch(List.of(),List.of(),Instant.EPOCH,Instant.EPOCH));
  var heads=rpc.active(RULE,"SourceRoundHead").stream().filter(h->{try{return IntakeLedger.number(h.getCreateArguments(),"number")==b.number();}catch(IOException invalid){return false;}}).toList();if(heads.size()>1)throw new IOException("duplicate milestone head");String previous=heads.isEmpty()?"":IntakeLedger.text(heads.getFirst().getCreateArguments(),"latest");
  if(!previous.isEmpty()){
   var receipts=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->previous.equals(safe(e,"roundId"))).toList();
   if(receipts.size()!=1)throw new IOException("milestone predecessor missing/conflicting");
   var prior=SourceSnapshotWire.expand(IntakeLedger.field(receipts.getFirst().getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord());
   var observation=IntakeLedger.field(prior,"observation").getRecord();
   // A corrupted predecessor is this row's problem alone. Raising LineageMismatch instead of a bare
   // IOException lets the queue block only this round, so one bad head cannot wedge the whole queue.
   if(IntakeLedger.number(prior,"originalProposal")!=Long.parseLong(b.amendmentOriginal())||IntakeLedger.number(observation,"number")!=b.number()||!IntakeLedger.field(observation,"kind").getEnum().getConstructor().equals("SourceMilestone"))throw new SourceOpenerQueue.LineageMismatch("milestone predecessor lineage mismatch");
  }
  return new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),b.pinJson(),previous,b.amendmentOriginal());
 }
 public void validate(SourceOpenerQueue.Binding b)throws IOException {
  var rows=rpc.active(CREDENTIAL,"SourceObservationCredential").stream().filter(e->e.getContractId().equals(b.credentialCid())).toList();if(rows.size()!=1)throw new IOException("pinned credential archived/revised");
  var r=rows.getFirst().getCreateArguments();var o=IntakeLedger.field(r,"observation");var observed=SourceCatalogueCodec.observation(o.getRecord());  // Same trailing-Optional elision as classify(); the shared helper also enforces the
  // template lineage rule, so a credential contradicting its own version is rejected here.
  String prior=IntakeLedger.credentialPreviousDigest(r,IntakeLedger.number(r,"version"));
  if(!IntakeLedger.text(r,"repo").equals(b.repo())||!IntakeLedger.field(r,"opener").getParty().equals(party)||observed.number()!=b.number()||observed.kind()!=(b.kind().equals("proposal")?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE)
    ||IntakeLedger.number(r,"version")!=b.version()||!IntakeLedger.text(r,"fingerprint").equals(b.fingerprint())||!observed.bodySha256().equals(b.evidenceDigest())||!SourceCatalogueDigest.digest(o.getRecord(),b.version(),prior).equals(b.fingerprint()))throw new IOException("exact credential evidence mismatch");
  pin(b);if(b.kind().equals("proposal")&&!b.previousRound().isEmpty()) {
   boolean retry=false;
   for(var event:rpc.active(RULE,"SourceAttemptLifecycle")) {
    var record=event.getCreateArguments();
    if(IntakeLedger.number(record,"number")==b.number()&&IntakeLedger.text(record,"kind").equals("proposal")
       &&IntakeLedger.field(record,"opener").getParty().equals(party)
       &&IntakeLedger.text(record,"latest").equals(b.previousRound())
       &&IntakeLedger.field(record,"state").getEnum().getConstructor().equals("SourceAttemptRetryable"))retry=true;
   }
   if(!retry)throw new IOException("proposal predecessor is not the latest retryable ledger attempt");
  }
  if(b.kind().equals("milestone")&&!SourceOpenerQueue.external(b)){var heads=rpc.active(RULE,"SourceRoundHead").stream().filter(h->{try{return IntakeLedger.number(h.getCreateArguments(),"number")==b.number();}catch(IOException invalid){return false;}}).toList();String latest=heads.isEmpty()?"":IntakeLedger.text(heads.getFirst().getCreateArguments(),"latest");if(heads.size()>1||!latest.equals(b.previousRound()))throw new IOException("milestone latest head changed/reset");retainMilestoneEvidence(new SourceEvidenceCollector.Batch(List.of(),List.of(),Instant.EPOCH,Instant.EPOCH));}
  if(rpc.active(RULE,"AgendaGovernor").stream().noneMatch(e->e.getContractId().equals(governor)&&party.equals(e.getSignatories(0))))throw new IOException("governor unavailable");
 }
 public void open(SourceOpenerQueue.Binding b,int seconds)throws IOException {
  if(seconds!=120)throw new IOException("automatic window must be120");
   openAt(b,rpc.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(seconds));
  }
  public void validateWindow(SourceOpenerQueue.Binding b,java.time.Instant deadline)throws IOException {
  var governors=rpc.active("Cap.Examples.BabyCdf.RuleVote","AgendaGovernor").stream().filter(e->e.getContractId().equals(governor)).toList();
  if(governors.size()!=1)throw new IOException("BLOCKED: governor unavailable for primary credential coverage");
  PrimaryRights.references(governors.getFirst(),rpc.active("Cap.Examples.BabyCdf.Rights","RegisteredVotingRight"),party,rpc.now(),deadline);
 }
 private static boolean amendment(SourceOpenerQueue.Binding b){return b.kind().equals("proposal")&&!b.amendmentOriginal().isEmpty();}
  private static boolean matchesOriginal(EventOuterClass.CreatedEvent receipt,VerifiedAmendment verified) {
   try {
    var args=receipt.getCreateArguments();
    var snapshot=IntakeLedger.field(args,"sourceSnapshot").getOptional().getValue().getRecord();
    if(IntakeLedger.number(IntakeLedger.field(snapshot,"observation").getRecord(),"number")!=verified.original())return false;
    String subject="https://github.com/"+verified.repo()+"/pull/"+verified.original();
    if(args.getFieldsList().stream().anyMatch(f->f.getLabel().equals("agenda"))) {
     var agenda=IntakeLedger.field(args,"agenda").getVariant();
     if(!agenda.getConstructor().equals("Grant")||!subject.equals(IntakeLedger.text(agenda.getValue().getRecord(),"url")))return false;
    } else if(safe(receipt,"roundId").contains("/vote/")&&!safe(receipt,"roundId").startsWith(verified.repo()+"/pull/"+verified.original()+"/vote/"))return false;
    var originalPin=IntakeLedger.field(snapshot,"pin");var fieldsPin=originalPin.getVariant().getValue().getRecord();var filePins=new ArrayList<SourceEvidence.FilePin>();for(var file:IntakeLedger.field(fieldsPin,"files").getList().getElementsList())filePins.add(new SourceEvidence.FilePin(IntakeLedger.text(file.getRecord(),"path"),"modified",IntakeLedger.text(file.getRecord(),"blob"),""));
   // S2 pin commits statuses as well. A receipt without matching full pin metadata
   // cannot establish the checked original; do not silently weaken the commitment.
   String receiptHead=IntakeLedger.text(fieldsPin,"headCommit");
   if(!receiptHead.equals(verified.originalProposal().head())||!VerifiedAmendment.pin(verified.originalProposal()).equals(verified.originalPin()))return false;
   var expectedFiles=verified.originalProposal().files().stream().map(f->f.path()+":"+f.blob()).sorted().toList();var receiptFiles=filePins.stream().map(f->f.path()+":"+f.blob()).sorted().toList();if(!expectedFiles.equals(receiptFiles))return false;
   return true;
   }catch(IOException invalid){return false;}
  }

 /** ProposeAmendment arguments: those of ProposeAgenda plus the verified relation to the original. */
 private ValueOuterClass.Value amendmentArguments(SourceOpenerQueue.Binding b,ValueOuterClass.Value args)throws IOException {
   var verified=amendments.get(b.roundId());if(verified==null)throw new IOException("verified amendment must be restored, never journal assertion");
   var committed=commitment(b.roundId());
    var originals=rpc.active(RULE,"AgendaRoundReceipt").stream().filter(e->committed.originalRound().equals(safe(e,"roundId"))).toList();
    if(originals.size()!=1||!matchesOriginal(originals.getFirst(),verified))throw new IOException("committed original receipt missing or mismatched");
    var original=originals.getFirst();
    var snapshot=IntakeLedger.field(original.getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
    if(!committed.originalPin().equals(Base64.getEncoder().encodeToString(normalized(IntakeLedger.field(snapshot,"pin")).toByteArray())))throw new IOException("committed original pin changed");
    var relation=record("repo",text(b.repo()),"originalNumber",integer(verified.original()),"amendingNumber",integer(b.number()),"originalRound",text(IntakeLedger.text(original.getCreateArguments(),"roundId")),"originalPin",IntakeLedger.field(snapshot,"pin"),"amendingPin",pin(b),"manifestDigest",text(verified.manifestDigest()),"evidenceId",integer(verified.evidenceId()));
   var fields=args.getRecord().toBuilder();for(int i=0;i<fields.getFieldsCount();i++)if(fields.getFields(i).getLabel().equals("source"))fields.setFields(i,fields.getFields(i).toBuilder().setValue(source(b)));
   fields.addFields(ValueOuterClass.RecordField.newBuilder().setLabel("relation").setValue(relation));return ValueOuterClass.Value.newBuilder().setRecord(fields).build();
 }
 /**
  * Opens one GitVote as an ExternalAuthority round. The rights are checked at the current time: the
  * source fixes the close time, if there is one, so no ledger deadline or voting window applies.
  */
 public void openExternal(SourceOpenerQueue.Binding b,Optional<Instant> sourceClosedAt)throws IOException {
   prepareExternal(b,sourceClosedAt).submit();
  }
  public SourceOpenerQueue.ExternalDispatch prepareExternal(SourceOpenerQueue.Binding b,Optional<Instant> sourceClosedAt)throws IOException {
  long creation=SourceOpenerQueue.externalVote(b);
  if(creation==0L)throw new IOException("round is not an external source vote");
  validate(b);
  var governors=rpc.active(RULE,"AgendaGovernor").stream().filter(e->e.getContractId().equals(governor)).toList();
  if(governors.size()!=1)throw new IOException("BLOCKED: governor unavailable for primary credential coverage");
  var now=rpc.now();
  var primaryRights=PrimaryRights.references(governors.getFirst(),rpc.active("Cap.Examples.BabyCdf.Rights","RegisteredVotingRight"),party,now,now);
  String url="https://github.com/"+b.repo()+(b.kind().equals("proposal")?"/pull/":"/issues/")+b.number();
  var args=record("primaryRights",primaryRights,"proposer",ValueOuterClass.Value.newBuilder().setParty(party).build(),"roundId",text(b.roundId()),"agenda",agenda(b),"baseVersion",integer(0),
    "closesAt",RoundAuthorityCodec.optional(sourceClosedAt.map(RoundAuthorityCodec::time).orElse(null)),"source",RoundAuthorityCodec.optional(source(b)),
    RoundAuthorityCodec.FIELD,RoundAuthorityCodec.external(url,creation,b.eventAt(),sourceClosedAt.orElse(null)));
  var command=CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(impl,RULE,"AgendaGovernor")).setContractId(governor).setChoice(amendment(b)?"ProposeAmendment":"ProposeAgenda").setChoiceArgument(amendment(b)?amendmentArguments(b,args):args));
  var request=CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder().setUserId(user).addActAs(party).setCommandId("babycdf-auto-"+SourceOpenerQueue.digest(b)).addCommands(command)).build();
   rpc.authorize(request.getCommands());
   return ()->{
    try{submitScoped(request);}
    catch(IOException|io.grpc.StatusRuntimeException failure){
     if(definiteExternalRejection(failure))throw new SourceOpenerQueue.DefiniteExternalRejection();
     throw failure;
    }
   };
 }
 private static boolean definiteExternalRejection(Throwable failure) {
   try {
    var trailers=io.grpc.Status.trailersFromThrowable(failure);
    if(trailers==null||io.grpc.Status.fromThrowable(failure).getCode()!=io.grpc.Status.Code.DEADLINE_EXCEEDED)return false;
    var bytes=trailers.get(io.grpc.Metadata.Key.of("grpc-status-details-bin",io.grpc.Metadata.BINARY_BYTE_MARSHALLER));
    if(bytes==null)return false;
    var status=com.google.rpc.Status.parseFrom(bytes);
    if(status==null||status.getCode()!=io.grpc.Status.Code.DEADLINE_EXCEEDED.value())return false;
    var details=status.getDetailsList().stream().filter(d->d.is(com.google.rpc.ErrorInfo.class)).toList();
    return details.size()==1&&details.getFirst().unpack(com.google.rpc.ErrorInfo.class).getReason().equals("REQUEST_DEADLINE_EXCEEDED");
   }catch(com.google.protobuf.InvalidProtocolBufferException|IllegalArgumentException malformed){return false;}
  }
  public void openAt(SourceOpenerQueue.Binding b,java.time.Instant deadline)throws IOException {
   if(deadline==null||!deadline.equals(deadline.truncatedTo(java.time.temporal.ChronoUnit.MICROS))||!rpc.now().isBefore(deadline))throw new IOException("invalid/expired absolute voting deadline");
   validate(b);
  var governors=rpc.active("Cap.Examples.BabyCdf.RuleVote","AgendaGovernor").stream().filter(e->e.getContractId().equals(governor)).toList();
  if(governors.size()!=1)throw new IOException("BLOCKED: governor unavailable for primary credential coverage");
  var primaryRights=PrimaryRights.references(governors.getFirst(),rpc.active("Cap.Examples.BabyCdf.Rights","RegisteredVotingRight"),party,rpc.now(),deadline);
  // The round's pinned outcome policy. Ballot unless this round was SELECTED as historical before
  // the champion gate ran; the selection itself is never made here. A historical round needs its
  // HistoricalRoundBinding committed first, because ProposeAgenda fetches it by (opener, roundId).
  String policy=HistoricalPolicySelection.BALLOT;
  if(historicalRounds.containsKey(b.roundId())) {
   if(bindings==null)throw new IOException("BLOCKED: historical round selected without a configured decider identity");
   if(!b.kind().equals("proposal"))throw new IOException("BLOCKED: only a grant proposal may replay a historical decision");
   // The intent must still be bound to the evidence identity the round is being opened for. A
   // proposal number that no longer matches the recorded proof is a stale intent, not a replay.
   var intent=historicalRounds.get(b.roundId());
   if(intent.number()!=b.number()||!intent.head().equals(new com.fasterxml.jackson.databind.ObjectMapper().readTree(b.pinJson()).path(0).asText()))
    throw new IOException("BLOCKED: historical intent does not match this round's proposal");
   // Created or reused BEFORE the opening submission. This is two transactions, not one: the Daml
   // template exposes no choice that creates the binding and opens the round together, so the
   // intermediate state is a committed binding with no round, which the key-scoped reuse above
   // reconciles exactly rather than duplicating.
   bindings.ensure(b.roundId(),electorate());
   policy=HistoricalPolicySelection.HISTORICAL;
  }
  var args=record("primaryRights",primaryRights,"proposer",ValueOuterClass.Value.newBuilder().setParty(party).build(),"roundId",text(b.roundId()),"agenda",agenda(b),"baseVersion",integer(0),"closesAt",RoundAuthorityCodec.optional(timestamp(deadline)),"source",ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(source(b))).build(),RoundAuthorityCodec.FIELD,RoundAuthorityCodec.encode(policy));
  boolean amendment=amendment(b);String choice=amendment?"ProposeAmendment":"ProposeAgenda";if(amendment)args=amendmentArguments(b,args);
  var command=CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(impl,RULE,"AgendaGovernor")).setContractId(governor).setChoice(choice).setChoiceArgument(args));
  submitScoped(CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder().setUserId(user).addActAs(party).setCommandId("babycdf-auto-"+SourceOpenerQueue.digest(b)).addCommands(command)).build());
 }
 public void close(){proofLedger.close();if(channel!=null)channel.shutdownNow();}
}
