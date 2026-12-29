// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import java.time.*;import java.util.*;import java.io.IOException;
/** Bounded continuous inventory scheduler, separate from ballots/reviewer/journey. */
public final class SourceOpenerScheduler {
 private final SourceEvidenceCollector collector;private final SourceOpenerLedger ledger;private final SourceOpenerQueue queue;private final Clock clock;
 public enum Scope { GENERIC,STATIC_DEMO }
 @FunctionalInterface interface CatalogueRouting { IntakeBatchOutcome.SkipReason catalogueOnly(long number)throws IOException; }
 @FunctionalInterface interface CatalogueCapture { HistoricalDecisionInputs.Capture capture(long number)throws IOException; }
 @FunctionalInterface interface CapturedCatalogueRouting { IntakeBatchOutcome.SkipReason route(long number,HistoricalDecisionInputs.Capture capture)throws IOException; }
 private CatalogueCapture catalogueCapture;
 private CapturedCatalogueRouting capturedCatalogueRouting;
 void catalogueRouting(CatalogueCapture capture,CapturedCatalogueRouting routing){catalogueCapture=Objects.requireNonNull(capture);capturedCatalogueRouting=Objects.requireNonNull(routing);}
 private CatalogueRouting catalogueRouting=number->null;
 void catalogueRouting(CatalogueRouting routing){this.catalogueRouting=Objects.requireNonNull(routing);}
 private final Scope scope;
 private java.util.function.Consumer<String> log=System.out::println;
 SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,java.util.function.Consumer<String> log){this(collector,ledger,queue,clock);this.log=Objects.requireNonNull(log);}
 /** accepted when this cycle admitted the round, already_known when an identical row existed. */
 private enum Admission { accepted,already_known,conflict,invalid_pin_schema }
 private Admission enqueueObserved(SourceEvidenceCollector.Ready ready,SourceOpenerQueue.Binding binding)throws IOException {
  var attempt=ledger == null ? ready : ledger.attemptCapability(ready);
  if(!attempt.roundId().equals(ready.roundId())) {
   if(ready.historicalOnly())ledger.selectHistorical(attempt.roundId(),ready.historicalProof());
   ready=attempt; binding=ledger.bind(attempt);
  }
  final var selectedBinding=binding;
  boolean known=queue.snapshot().stream().anyMatch(row->row.binding().roundId().equals(selectedBinding.roundId()));
  try{queue.enqueue(ready,binding);return known?Admission.already_known:Admission.accepted;}
  catch(SourceOpenerQueue.RoundEvidenceConflict conflict){log.accept("[Intake] skipped round="+binding.roundId()+" subject="+binding.number()+" reason=round_evidence_conflict "+conflict.getMessage());return Admission.conflict;}
  catch(SourceOpenerQueue.PinSchemaRejection invalid){log.accept("[Intake] skipped round="+binding.roundId()+" subject="+binding.number()+" reason=invalid_pin_schema rule="+invalid.getMessage());return Admission.invalid_pin_schema;}
 }
 /** Whether this round was submitted, or is recorded as opened by anyone. */
 private boolean sent(String round) {
  return queue.snapshot().stream().anyMatch(row->row.binding().roundId().equals(round)
    &&row.state()!=SourceOpenerQueue.State.queued&&row.state()!=SourceOpenerQueue.State.blocked);
 }
 private void unusable(long number,String reason,Set<Long> unusable) {
  unusable.add(number);
  log.accept("[Intake] eligible round cannot be queued subject=#"+number+" reason="+reason);
 }
 /** Sources of the latest cycle whose eligible round could not be queued: a failure, whatever the skip reason. */
 private Set<Long> unusableSources=Set.of();
 private static final Set<String> UNREADABLE=Set.of("incomplete_capture","malformed_capture","invalid_comment_identity","mutable_comment_evidence","wrong_comment_subject","invalid_event_evidence","contradictory_source","missing_source_head",
   "opening_capture_unavailable","edit_history_unavailable","edit_history_inconsistent");
 private static final Set<String> UNSETTLED=Set.of("unresolved_vote_command","ambiguous_vote_trigger","ambiguous_gitvote_interval");
 /** Separates evidence that was not fully read, a vote that has not settled, and evidence that opens nothing. */
 private static IntakeBatchOutcome.SkipReason withheldVote(OpeningPolicySelection.Selection selection) {
  boolean waits=selection.route()==OpeningPolicySelection.Route.WAIT;
  if(waits&&UNREADABLE.contains(selection.reason()))return IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED;
  return waits&&UNSETTLED.contains(selection.reason())?IntakeBatchOutcome.SkipReason.GITVOTE_WAITING
    :IntakeBatchOutcome.SkipReason.HISTORICAL_EVIDENCE_CHANGED;
 }
 /** An opened GitVote round keeps the evidence and amendment commitment it was opened with. */
 private boolean submitted(SourceEvidenceCollector.Ready round) {
  return round.external()&&queue.snapshot().stream().anyMatch(row->row.binding().roundId().equals(round.roundId())&&row.state()!=SourceOpenerQueue.State.queued);
 }
 /** A GitVote cancelled after its round opened is reported only: the ledger round and its siblings stay as they are. */
 private void reportCancelled(long number,String kind,OpeningPolicySelection.Selection selection)throws IOException {
   for(var vote:selection.intervals())if(vote.cancelledAt()!=null)for(var row:queue.snapshot()) {
    if(row.binding().number()!=number||!row.binding().kind().equals(kind)||SourceOpenerQueue.externalVote(row.binding())!=vote.creationId())continue;
    if(queue.cancelQueuedExternal(row.binding().roundId()))
     log.accept("[Intake] source vote cancelled before dispatch round="+row.binding().roundId());
    else if(row.state()==SourceOpenerQueue.State.submission_uncertain)
     log.accept("[Intake] source vote cancelled; reconciliation pending round="+row.binding().roundId());
    else if(row.state()!=SourceOpenerQueue.State.blocked)
     log.accept(SourceOpenerQueue.oneLine("[Intake] source vote cancelled after opening round="+row.binding().roundId()
       +" cancelledAt="+vote.cancelledAt()+"; the ledger round is unchanged"));
   }
  }
  /** Sources catalogued between progress logs. A reporting granularity, never a scope restriction. */
 static final int INVENTORY_CHUNK=50;
 /** Hard safety bound aligned with the opener queue bound; larger inventories fail closed. */
 static final int INVENTORY_HARD_BOUND=1000;
 private static void skipped(Map<String,Integer> counts,String reason){counts.merge(reason,1,Integer::sum);}
 /**
  * One network evidence call, with the stop, the bound and the per-source reason handled centrally.
  *
  * <p>Every GitHub-backed collector call inside {@code automaticCycle} goes through this. Three
  * rounds of review found the same class of defect in hand-placed guards: a stop checked once
  * before a loop instead of before every call, a {@code success()} reset missing on one path, a
  * failure reason later overwritten by a benign skip. Those are not three bugs, they are one bug
  * repeated, so the guard, the reset and the reason now live in a single place that every caller
  * must pass through.
  *
  * <p>Returns empty when the call was not made (already stopped) or failed. The caller sees only
  * "I have a value" or "I do not", and keeps its own domain logic.
  */
 @FunctionalInterface interface EvidenceCall<T> { T fetch()throws IOException; }
 private <T> Optional<T> fetchEvidence(long source,EvidenceFailures failures,
   Map<Long,IntakeBatchOutcome.SkipReason> perSource,Map<String,Integer> skips,EvidenceCall<T> call) {
  // CHECKED BEFORE EVERY CALL, not once per loop: a failure inside a loop arms the stop, and the
  // next iteration must not spend a request.
  if(failures.stopped()){failures.unreached(source);return Optional.empty();}
  try {
   T value=call.fetch();
   // RESET ON EVERY SUCCESS, so an alternating fail/success pattern never reaches the bound.
   failures.success();
   return Optional.ofNullable(value);
  }
  catch(IOException failure) {
   recordReason(perSource,source,IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED);
   skipped(skips,"evidence_fetch_failed");
   failures.failure(source,failure);
   return Optional.empty();
  }
 }
 /**
  * Records a per-source skip reason, never downgrading a failure.
  *
  * <p>A reason that maps to a FAILED batch outcome, {@code EVIDENCE_FETCH_FAILED} today, must
  * survive any later benign skip such as {@code AMENDMENT_OUTSIDE_CHUNK}. Without this a source
  * whose evidence could not be read is reported as {@code SKIPPED}, which is not a failed outcome,
  * so a batch that read nothing could exit 0 instead of 3. Precedence is enforced HERE, in the one
  * place reasons are written, rather than at each of the call sites.
  */
 private static void recordReason(Map<Long,IntakeBatchOutcome.SkipReason> perSource,long source,
   IntakeBatchOutcome.SkipReason reason) {
  if(perSource==null)return;
  var existing=perSource.get(source);
  if(existing!=null&&failureReason(existing)&&!failureReason(reason))return;
  perSource.put(source,reason);
 }
 /** Whether a skip reason denotes a real failure rather than a benign skip. */
 private static boolean failureReason(IntakeBatchOutcome.SkipReason reason) {
  return reason==IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED;
 }
 /**
  * Consecutive GitHub EVIDENCE failures tolerated in one cycle before collection stops.
  *
  * <p>A single unreachable source must not abort the whole cycle, which is what an escaping
  * {@code IOException} from the collection loops used to do: one fetch failure reported the entire
  * chunk blocked. A source that fails is recorded against ITSELF and the loop continues. The bound
  * exists so a provider-wide outage still costs a bounded number of requests instead of one failed
  * request per catalogued source.
  *
  * <p>This is a CONSECUTIVE-failure stopping condition for a provider-wide outage, NOT a per-cycle
  * cap on failed sources. A success resets the counter, so an intermittent fault pattern such as
  * fail, fail, success, repeated, never trips it and can fail many sources in one cycle. That is
  * deliberate: those failures are per-source conditions, each already isolated and reported, and
  * one unreachable source among healthy ones must not stop the cycle. What the bound prevents is
  * paying one failed request per catalogued source when the provider is down for everything.
  */
 static final int EVIDENCE_FAILURE_BOUND=3;
 private int evidenceFailureBound=EVIDENCE_FAILURE_BOUND;
 /** Test seam for the bound; production keeps {@link #EVIDENCE_FAILURE_BOUND}. */
 SourceOpenerScheduler evidenceFailureBound(int bound) {
  if(bound<1)throw new IllegalArgumentException("evidence failure bound must be positive");
  this.evidenceFailureBound=bound;return this;
 }
 /** Hard cap on one evidence diagnostic, so a single failure cannot flood or wrap a log record. */
 static final int EVIDENCE_DIAGNOSTIC_MAX=200;
 /**
  * Bounded one-line cause diagnostic for an evidence failure.
  *
  * <p>Only exception TYPE simple names are emitted, outermost first, plus the already-sanitized
  * message of a {@link GitHubFetchFailure}. The cause MESSAGE of anything else is deliberately
  * absent: a transport exception quotes request headers, a URL or a host, and the authorization
  * header is among them. The type chain is what actually discriminates DNS from connect, TLS and
  * timeout, and a class name is code identity rather than request content.
  */
 static String evidenceDiagnostic(IOException failure) {
  var types=new StringBuilder();
  // An EvidenceTransportFailure already carries the reduced type chain and has no cause by
  // construction, so its own chain is read instead of walking (there is nothing to walk).
  if(failure instanceof EvidenceTransportFailure carrier)types.append(carrier.chain());
  else {
   var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());
   for(Throwable walk=failure;walk!=null&&types.length()<EVIDENCE_DIAGNOSTIC_MAX;walk=walk.getCause()) {
    if(!seen.add(walk))break;
    if(!types.isEmpty())types.append("<-");
    types.append(walk.getClass().getSimpleName());
   }
  }
  // safeSummary yields the message ONLY for GitHubFetchFailure, whose text is a fixed Code/Message
  // enum pair plus header values it accepted only as 1..18 digits, and "transport" for anything
  // else. FetchDiagnosticsR2Test proves hostile header values never reach that text.
  String line="cause="+types+" status="+evidenceStatus(failure);
  if(line.length()>EVIDENCE_DIAGNOSTIC_MAX)line=line.substring(0,EVIDENCE_DIAGNOSTIC_MAX);
  return SourceOpenerQueue.oneLine(line);
 }
 /**
  * The sanitized status for a failure, naming a rejected credential where production can prove one.
  *
  * <p>{@link GitHubFetchFailure#safeSummary} covers every CLASSIFIED failure. It cannot cover an
  * evidence-path 401: {@code SourceEvidenceFetch.pages} returns that status in a {@code Partial}
  * and the collection then fails in the uncached re-read with a fixed-string {@code IOException},
  * so the status is lost before the scheduler sees it. An operator reading only
  * {@code status=transport} cannot tell a rejected token from a network fault, which is the whole
  * point of this diagnostic. The fixed re-read string is therefore named explicitly.
  *
  * <p>This reads the exception only; it changes no transport, retry or suspension behaviour.
  */
 static String evidenceStatus(IOException failure) {
  String summary=GitHubFetchFailure.safeSummary(failure);
  if(!GitHubFetchFailure.Code.transport.name().equals(summary))return summary;
  // The single fixed string SourceEvidenceFetch.fresh uses for any non-200 re-read, which is the
  // only way an evidence-path 401, 404 or 5xx reaches a caller.
  if(failure.getMessage()!=null&&failure.getMessage().matches("opening (metadata|events|comments) http_[0-9]{3}"))return failure.getMessage().substring(failure.getMessage().lastIndexOf(' ')+1);
   return "uncached evidence reread failed".equals(failure.getMessage())?"uncached_reread_rejected":summary;
 }
 /**
  * Why further requests this cycle are pointless, or null when the failure only counts to the bound.
  *
  * <p>A suspension, a rate limit and a credential rejection are provider-wide: the next source
  * would fail the same way, so burning requests or quota on it is waste. These stop collection at
  * once and do NOT count toward the consecutive bound.
  */
 private String evidenceStop(IOException failure) {
  // PRIMARY SIGNAL: the fetch's own state, not the exception shape.
  //
  // SourceEvidenceFetch arms `suspended`/`blockedUntil` from SourceHttpFailure BEFORE it throws
  // (SourceEvidenceFetch.java:144-146 in fresh, :176-178 in pages), and exposes the combined state
  // through requestsAvailable(). That is what production actually sets, so asking the fetch is
  // truthful where inspecting the thrown object is not: a 401 is NOT thrown as a
  // GitHubFetchFailure at all (fresh() classifies only 403/429 at :143; a 401 falls through to the
  // generic "uncached evidence reread failed" IOException at :148), and every throw site passes an
  // EMPTY body, so GitHubFetchFailure.Message is always `none` and a rate-limited 403 can never be
  // recognised from the message enum.
  if(!collector.requestsAvailable())
   // SourceHttpFailure suspends unconditionally for 401 (:40) and for 403/429 without valid retry
   // evidence (:44, :59); otherwise it arms a bounded delay. Both mean "stop now": the difference
   // is reported, not acted on differently.
   return failure instanceof GitHubFetchFailure fetch&&fetch.code==GitHubFetchFailure.Code.http_401
     ?"auth":"suspended";
  // SECONDARY SIGNAL, for the statuses that do arrive classified. A 403 or 429 that left requests
  // available means a bounded Retry-After delay was armed rather than a suspension, but further
  // sources would still queue behind the provider's limit, so stopping is correct and cheap.
  if(failure instanceof GitHubFetchFailure fetch)return switch(fetch.code) {
   case http_401->"auth";
   case http_403,http_429->"suspended";
   default->null;
  };
  // The fixed string awaitRate()/fresh()/pages() use once suspension or backoff is already armed.
  return "evidence backoff".equals(failure.getMessage())?"suspended":null;
 }
 /** Per-cycle evidence-failure accounting: the bound, the stop reason and the uncollected sources. */
 private static final class EvidenceFailures {
  private final int bound;private final java.util.function.Consumer<String> log;
  /** Classifier for "further requests are pointless"; reads the live fetch state, so not static. */
  private final java.util.function.Function<IOException,String> classify;
  private int total,consecutive,unreached;private String stop;
  /** Sources this cycle did not collect, so none of them may record a collection watermark. */
  private final Set<Long> notCollected=new LinkedHashSet<>();
  EvidenceFailures(int bound,java.util.function.Consumer<String> log,
    java.util.function.Function<IOException,String> classify){
   this.bound=bound;this.log=log;this.classify=classify;
  }
  boolean stopped(){return stop!=null;}
  boolean any(){return total>0||unreached>0;}
  boolean excluded(long number){return notCollected.contains(number);}
  void success(){consecutive=0;}
  /** One source the cycle never reached because collection had already stopped. */
  void unreached(long number){unreached++;notCollected.add(number);}
  /** Records one per-source failure and decides whether collection may continue. */
  void failure(long number,IOException cause) {
   total++;notCollected.add(number);
   String immediate=classify.apply(cause);
   log.accept("[Intake] evidence failed subject="+number+" "+evidenceDiagnostic(cause)
     +(immediate==null?"":" stop="+immediate));
   if(immediate!=null){stop=immediate;return;}
   if(++consecutive>=bound)stop="bound";
  }
  String stopToken(){return stop==null?"none":stop;}
 }
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock){this(collector,ledger,queue,clock,Scope.GENERIC);}
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,Scope scope){this.collector=collector;this.ledger=ledger;this.queue=queue;this.clock=clock;this.scope=Objects.requireNonNull(scope);}
 /** Explicit scope with an observable catalogue log, so progress and skip counts stay testable. */
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,Scope scope,java.util.function.Consumer<String> log){this(collector,ledger,queue,clock,scope);this.log=Objects.requireNonNull(log);}
 // The integrated demo opens a round for every generically eligible catalogued source. The
 // repository identity, pin, lineage, capability and proof guards are unchanged; only the
 // curated proposal/milestone allowlist is gone. STATIC_DEMO remains for explicit curated use.
 static Scope callerScope(String command){return switch(command){case "--integrated-demo"->Scope.GENERIC;case "--automatic-source"->Scope.GENERIC;default->throw new IllegalArgumentException("unknown automatic caller");};}
 public String automaticCycle(java.nio.file.Path manifest)throws IOException {return automaticCycle(manifest,false,null,null,false);}
 public String fullCycle(java.nio.file.Path manifest)throws IOException {return automaticCycle(manifest,true,null,null,false);}
 /**
  * Admission mode for an unrestricted INCREMENTAL cycle.
  *
  * <p>This FIELD defaults to {@link IntakeIncrementalAdmit#ALL}, which is the pre-batch behaviour,
  * so FULL, BATCH and every existing caller that never calls {@link #admit} are unaffected. That is
  * deliberately NOT the same as the configuration default: an unset
  * {@code INTAKE_INCREMENTAL_ADMIT} parses to {@link IntakeIncrementalAdmit#NONE}
  * ({@code IntakeIncrementalAdmit.configured}), and production always passes the parsed mode in.
  * Only an INCREMENTAL run configured with {@code none} or {@code new} withholds admission.
  */
 private IntakeIncrementalAdmit admit=IntakeIncrementalAdmit.ALL;
 /**
  * Historical policy selection, or null when no historical opening is configured. Null is the
  * default and the ordinary ballot path, so every existing caller behaves exactly as before.
  */
 private OpeningPolicySelection openingSelection;
 /**
  * Proposals currently selected as historical, each mapped to the PROOF its selection was bound to.
  *
  * <p>A map, not a number set: the proof is what the final re-check compares against, and dropping
  * the entry is how a failed or newly-ordinary cycle loses its exemption instead of inheriting one.
  */
 private final Map<Long,OpeningPolicySelection.Proof> historicalNumbers=new HashMap<>();
 public SourceOpenerScheduler openingSelection(OpeningPolicySelection selection) {
  this.openingSelection=Objects.requireNonNull(selection);return this;
 }
 /** Compatibility seam: only capture and allowlist are used, never decision classification. */
 public SourceOpenerScheduler historicalSelection(HistoricalPolicySelection selection) {
  this.openingSelection=selection==null?null:new OpeningPolicySelection(selection::captured,selection.allowlist());return this;
 }
 /** Selects the INCREMENTAL admission mode for this scheduler. */
 public SourceOpenerScheduler admit(IntakeIncrementalAdmit mode){this.admit=Objects.requireNonNull(mode,"admit mode");return this;}
 /**
  * The durable PR-number admission boundary for {@code admit=new}; -1 when none is in force.
  *
  * <p>A number STRICTLY GREATER than this is new and may open; anything at or below it is old and
  * belongs to the batches. Supplied by {@code Intake.incrementalStart} from
  * {@link IntakeLifecycleState}, so the scheduler never decides durability for itself.
  */
 private long admissionBoundary=-1;
 /**
  * Sets the boundary {@code admit=new} decides against.
  *
  * <p>Fails closed on a negative value, because -1 is the internal "no boundary" marker: silently
  * accepting it would turn {@code new} into {@code all} on the whole catalogue. Under
  * {@code admit=new} a cycle with no boundary set admits nothing new, so a wiring mistake costs
  * missed openings, never a 3500-request recollection.
  */
 public SourceOpenerScheduler admissionBoundary(long boundary){
  if(boundary<0)throw new IllegalArgumentException("admission boundary must not be negative");
  this.admissionBoundary=boundary;return this;
 }
 /**
  * True when this cycle must narrow the inventories instead of admitting every eligible source.
  *
  * <p>Restricted (BATCH) and draining (FULL) cycles are never affected: a batch exists precisely to
  * open rounds, and FULL is the cold catalogue pass. Only an unrestricted non-draining cycle, which
  * is INCREMENTAL, consults the mode. Both {@code none} and {@code new} narrow; they differ only in
  * how wide the narrowed set is, which {@link #admissibleNumber(long,Set)} decides.
  */
 private boolean admissionWithheld(boolean drain,Set<Long> restriction){
  return !drain&&restriction==null&&!admit.admitsEveryEligibleSource();
 }
 /**
  * Whether a narrowed cycle may own this source NUMBER.
  *
  * <p>A known row is always ownable, so maintenance under {@code new} is identical to {@code none}.
  * Under {@code new} a number beyond the boundary is additionally ownable: that is the whole of the
  * "is this new?" test, and it is answered from LEDGER data alone, before any GitHub request, so an
  * old proposal without a journal row still costs zero requests.
  *
  * <p>The boundary is NOT consulted under {@code none}, and an unset boundary admits nothing, so a
  * missing boundary can never widen admission.
  */
 private boolean admissibleNumber(long number,Set<Long> known){
  return known.contains(number)||beyondBoundary(number);
 }
 /** True when {@code admit=new} is in force with a boundary and this number lies beyond it. */
 private boolean beyondBoundary(long number){
  return admit.admitsByBoundary()&&admissionBoundary>=0&&number>admissionBoundary;
 }
 /**
  * How many approved-parent milestones ONE {@code admit=new} cycle may newly admit.
  *
  * <p>Ten, matching {@link VerdictRefreshPolicy#MAX_REFRESHES_PER_CYCLE}, and for the same reason:
  * each admission costs three GitHub requests, so an uncapped clause would let a single approval of
  * a widely-referenced parent turn one cycle into hundreds of requests. The remainder is not
  * dropped, it waits for the next cycle, and because the order is deterministic the deferral is a
  * delay rather than a lottery.
  */
 static final int MAX_APPROVED_PARENT_ADMISSIONS_PER_CYCLE=10;
 /**
  * Whether a narrowed cycle may open this ROUND, the backstop at each enqueue site.
  *
  * <p>Round-level, because one KNOWN milestone number can still produce a new round id. Under
  * {@code none} only an already-known round is openable, which preserves that withholding exactly.
  * Under {@code new} a round on a number beyond the boundary is openable even when it is new,
  * including a second round on a new number, because such a round is itself new.
  */
 private boolean admissibleRound(long number,String roundId,Set<String> knownRounds){
  return knownRounds.contains(roundId)||beyondBoundary(number);
 }
 /** One batch collection: the tick result plus why each chunk source produced no openable round. */
 public record BatchCollection(String tick,Map<Long,IntakeBatchOutcome.SkipReason> skips,Set<Long> unusable) {
  public BatchCollection {skips=Map.copyOf(skips);unusable=Set.copyOf(unusable);}
 }
 /**
  * Collects and admits ONE CHUNK of the catalogue. It does NOT drain.
  *
  * <p>The chunk restricts both inventories before any evidence request, so a batch issues no
  * GitHub request for a source outside its chunk.
  *
  * <p>Draining is deliberately NOT done here. The scheduler's own drain loop
  * ({@code do{tick()}while("opened")}) is unbounded and unscoped: it would tick over the whole
  * journal, so it could open a row outside the chunk, and a stale out-of-chunk {@code queued} row
  * would raise "queued evidence needs collector revalidation" and abort the batch. The bounded,
  * chunk-scoped drain in {@link IntakeBatchDriver} is the only drain for a batch.
  *
  * <p>AMENDMENT REFERENCES: a batch opens an amendment round only when every manifest entry is
  * chunk-closed. Otherwise it opens no amendment round this cycle and counts
  * {@code amendment_outside_chunk}, because the manifest bytes must stay authentic: see the
  * comment at the manifest-restriction site.
  */
 public BatchCollection batchCycle(Collection<Long> chunk,java.nio.file.Path manifest)throws IOException {
  return batchCycleOfKind(chunk,manifest,false);
 }
 /** Batch collection over one kind; {@code milestonesOnly} suppresses proposal amendment parsing. */
 public BatchCollection batchCycleOfKind(Collection<Long> chunk,java.nio.file.Path manifest,boolean milestonesOnly)throws IOException {
  var restriction=Set.copyOf(chunk);
  var skips=new LinkedHashMap<Long,IntakeBatchOutcome.SkipReason>();
  unusableSources=Set.of();
  String tick=automaticCycle(manifest,false,restriction,skips,milestonesOnly);
  return new BatchCollection(tick,skips,unusableSources);
 }
 /** Bounded reason-string to batch skip-reason mapping; an unknown reason is an incomplete pin. */
 static IntakeBatchOutcome.SkipReason skipReason(String reason) {
  if(reason==null)return IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN;
  for(var candidate:IntakeBatchOutcome.SkipReason.values())if(candidate.key().equals(reason))return candidate;
  return IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN;
 }
 private String automaticCycle(java.nio.file.Path manifest,boolean drain,Set<Long> restriction,
   Map<Long,IntakeBatchOutcome.SkipReason> perSource,boolean milestonesOnly)throws IOException {
  for(var c:queue.commitments().entrySet())ledger.restoreCommitment(c.getKey(),c.getValue());
  var proposals=scope==Scope.STATIC_DEMO?ledger.demoInventory("proposal"):ledger.inventory("proposal");var milestones=scope==Scope.STATIC_DEMO?ledger.demoInventory("milestone"):ledger.inventory("milestone");var pins=new HashMap<Long,SourceEvidence.Proposal>();
  if(restriction!=null) {
   // Restrict BEFORE any collection: a source outside the chunk costs zero GitHub requests.
   proposals=proposals.stream().filter(restriction::contains).toList();
   milestones=milestones.stream().filter(restriction::contains).toList();
  }
  // INCREMENTAL with admit=none maintains only what the journal already knows, so the inventories
  // are narrowed to sources that ALREADY have a journal row, HERE, before any collection, for the
  // same reason the chunk restriction above is applied here: a source this cycle will not open must
  // cost zero evidence requests AND record no collection watermark. Recording one would mark the
  // source unchanged, so a later switch to admit=all, or a later FULL, would skip it until its
  // GitHub updated_at happened to move. On a fresh journal this also avoids collecting the whole
  // catalogue (about 3500 requests) only to withhold every source of it.
  //
  // admit=new narrows in the SAME place and keeps every one of those properties; it merely widens
  // the ownable set to include numbers beyond the durable admission boundary. That test reads the
  // catalogue NUMBER only, which inventory() already supplies, so an old proposal is still declined
  // before any request. A created_at boundary could not do this: the catalogue observation has no
  // created_at, so deciding by creation time would cost one /pulls/<n> request per old proposal per
  // cycle, which is precisely the recollection this narrowing exists to prevent.
  boolean withheld=admissionWithheld(drain,restriction);
  // Membership is by ROUND, taken from the queue's own persisted bindings, never parsed out of a
  // round identifier. The number set used for the restriction comes from those same bindings.
  var knownRounds=withheld?queue.snapshot().stream().map(row->row.binding().roundId()).collect(java.util.stream.Collectors.toSet()):Set.<String>of();
  // Withheld sources are kept BY KIND, because the summary line reports proposal and milestone
  // skips in two separate buckets. One combined set reported every withheld milestone under
  // skipped_proposals and left skipped_milestones at "none", so a withheld-milestone cycle named
  // the wrong kind in its only operator-visible accounting.
  var withheldSources=new java.util.TreeSet<Long>();
  var withheldMilestoneSources=new java.util.TreeSet<Long>();
  // The numbers a withheld cycle may own: exactly those already carrying a journal row. Empty for
  // every other mode, where it is unused. This doubles as the amendment restriction below, which is
  // why it is computed once here rather than re-derived.
  var knownNumbers=withheld
    ?queue.snapshot().stream().map(row->row.binding().number()).collect(java.util.stream.Collectors.toSet())
    :Set.<Long>of();
  // LATE APPROVAL, admit=new only. A milestone at or below the boundary is "old" by number, so the
  // clause above withholds it forever, however late its parent is approved: approval happens on the
  // LEDGER and never moves the milestone's GitHub updated_at, so no watermark or boundary signal
  // ever reconsiders it. That left the only route a manual `run-demo.sh batch milestones <i>`.
  //
  // So a second, independent admission clause: a milestone is admitted when its catalogued parentPR
  // is APPROVED on the ledger, it has no journal row, and no round is already open for it. It is
  // ADDITIVE and milestone-only; nothing here widens what a proposal may do, and nothing narrows
  // what the boundary already admits.
  //
  // COST, stated honestly rather than favourably.
  //
  // GitHub: detection costs ZERO requests. Every input is ledger data: milestoneParents(),
  // parentStates(), the queue snapshot for knownNumbers, and `updates` for ordering and the
  // watermark term. A newly admitted milestone then costs 3 requests, once.
  //
  // LEDGER: this is NOT free, and an earlier version of this comment wrongly claimed it was. The
  // hoisted parentStates() is asked about every catalogued parent, so under admit=new it performs
  // its FOUR bounded scans on any cycle where some milestone records a parent. The S4 gate below
  // reuses this same map, so the four scans are paid once per cycle and not twice; but the gate on
  // its own used to scope the set to not-yet-unchanged milestones, and parentStates(empty) returns
  // an empty map after ZERO reads, so a steady-state cycle that previously did no approval read now
  // does four. Plus at most ONE further bounded receipt scan, taken lazily, only when a candidate
  // actually exists. Per admit=new cycle: 1 milestoneParents + 4 parentStates + 0..1 receipt.
  //
  // That is the price of answering "is any parent approved?" at all, and it is bounded, per-cycle
  // and independent of the inventory size. A skip optimisation was considered and deliberately NOT
  // added: it would make admission depend on watermark state in a second place and buy back only a
  // constant. admit=none and admit=all do not enter this block, so their read counts are unchanged.
  // Read here rather than further down because the approved-parent clause below needs both: the
  // journal for its watermark test and the catalogue updated_at for its ordering. These TWO reads
  // (collectionJournal and sourceUpdates) are genuinely the same reads as before, merely earlier in
  // the method, and no caller, mode or watermark semantics change with the position.
  //
  // That is NOT true of milestoneParents/parentStates further down, which are a different matter:
  // under admit=new those are hoisted AND widened to every catalogued parent, which costs four
  // bounded scans on cycles that previously made none. The cost note at the clause below states
  // that honestly; do not read this comment as covering it.
  var watermarks=queue.collectionJournal();var updates=ledger.sourceUpdates();
  var approvedParentAdmitted=new java.util.LinkedHashSet<Long>();
  int approvedParentDeferred=0;
  Map<Long,Long> hoistedParents=null;Map<Long,SourceOpenerLedger.ParentState> hoistedParentStates=null;
  if(withheld&&admit.admitsByBoundary()) {
   // FAIL OPEN around the HOISTED reads too, not only around the already-open read.
   //
   // This is an availability fix. These two reads exist for an OPTIONAL admission feature, but
   // hoisting them put them on the REQUIRED path: an over-bounds or unavailable ACS read of
   // SourceObservationCredential or of the four parentStates templates would abort every admit=new
   // cycle, taking known-row maintenance, vote registration and verdict refresh with it. Before this
   // feature the gate's own parentStates was scoped to the milestones it actually gates and often
   // read nothing at all in steady state, so the hoist could only ever ADD ways to fail.
   //
   // On failure: admit nothing, say so once, leave hoistedParents/hoistedParentStates null. The S4
   // gate below then takes its ORIGINAL path, reading parentStates scoped to the milestones it
   // gates, and if THAT read fails it propagates exactly as it did before this feature existed. The
   // gate is never skipped and no parent is ever treated as approved because a read failed.
   try {
    hoistedParents=ledger.milestoneParents();
    // Every parent any catalogued milestone names, deliberately a SUPERSET of what the S4 gate below
    // needs: the gate runs over the NARROWED inventory, so a superset guarantees every lookup it
    // makes is present, while parentStates performs the same four scans either way.
    var referencedParents=new HashSet<Long>();
    for(long number:milestones){Long parent=hoistedParents.get(number);if(parent!=null)referencedParents.add(parent);}
    hoistedParentStates=ledger.parentStates(referencedParents);
   }
   catch(IOException|RuntimeException unavailable) {
    log.accept(SourceOpenerQueue.oneLine("[Intake] approved-parent admission unavailable: reason="
      +unavailable.getClass().getSimpleName()+"; nothing admitted this cycle"));
    // Both must be null together: a half-populated hoist would let the gate below reuse a parent map
    // without the state map it was derived from.
    hoistedParents=null;hoistedParentStates=null;
   }
   if(hoistedParents!=null) {
   // Candidates: old by number, no journal row, not already watermarked, parent APPROVED.
   //
   // The WATERMARK term is load-bearing, not tidiness. An approved-parent milestone can be
   // collected completely and still produce NO journal row: no recognized /vote comment yet, or the
   // round was refused as invalid_pin_schema or round_evidence_conflict. A complete capture advances
   // the watermark, so without this term that milestone stays a candidate on every later cycle: it
   // would be narrated as admitted, consume one of the cap slots, and then be skipped as unchanged
   // by the collection loop below. Ten such milestones would starve every newer approved milestone
   // for good, and the admitted=/deferred= counts would describe work that never happened.
   //
   // Excluding them changes nothing else, because the collection loop already skips `unchanged`
   // numbers, so a watermarked candidate could never have been collected by this clause anyway. In
   // particular the documented REJECTED-then-reapproved permanence is untouched: it rests on that
   // same collection-loop skip, not on this filter.
   var candidates=new ArrayList<Long>();
   for(long number:milestones) {
    if(knownNumbers.contains(number)||beyondBoundary(number))continue;
    if(watermarks.unchanged(number,updates.get(number)))continue;
    Long parent=hoistedParents.get(number);
    if(parent==null)continue;
    if(hoistedParentStates.get(parent)!=SourceOpenerLedger.ParentState.APPROVED)continue;
    candidates.add(number);
   }
   // The already-open read is LAZY: a cycle with no candidate never performs it.
   if(!candidates.isEmpty()) {
    // FAIL OPEN, exactly as informational lineage does below. This read is an ADMISSION FILTER, so
    // an unavailable or over-bounds ACS must never abort a cycle that would otherwise maintain every
    // known row: letting the IOException escape would take down proposal maintenance, milestone
    // maintenance, vote registration and verdict refresh along with it, to decide whether to open
    // one extra milestone. On failure this cycle admits NOTHING and says so once; the next cycle
    // retries, because nothing was watermarked and no row was created.
    //
    // S3 reconciliation remains the authority on not double-opening, so skipping this filter costs
    // at most some requests on a milestone that turns out to be open already, never a double open.
    //
    // RuntimeException is caught for the same reason lineage catches it: a malformed ACS row can
    // raise one from a protobuf accessor. The exception MESSAGE is deliberately never logged, only
    // the TYPE: a decoder message can quote attacker-influenced source content, while the type is a
    // fixed, useful category.
    Set<Long> alreadyOpen=null;
    try{alreadyOpen=ledger.openedMilestoneNumbers();}
    catch(IOException|RuntimeException unavailable) {
     log.accept(SourceOpenerQueue.oneLine("[Intake] approved-parent admission unavailable: reason="
       +unavailable.getClass().getSimpleName()+"; nothing admitted this cycle"));
    }
    // The ordinary aggregate line is deliberately NOT emitted on the failure path. "admitted=0
    // deferred=0" would read as "there was nothing to admit", which is the opposite of what
    // happened: there were candidates and the check could not be made. The notice above is the
    // whole report for this cycle, so exactly one line explains it.
    if(alreadyOpen!=null) {
     candidates.removeIf(alreadyOpen::contains);
    // Deterministic, oldest first by (updated_at, number), the same order the batch partition uses.
    // A missing updated_at sorts last rather than throwing, and the number breaks every tie, so the
    // sequence is TOTAL: the same inventory always defers the same milestones to the next cycle.
    candidates.sort(Comparator.<Long,Instant>comparing(number->updates.get(number),
      Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Comparator.naturalOrder()));
    for(long number:candidates) {
     if(approvedParentAdmitted.size()>=MAX_APPROVED_PARENT_ADMISSIONS_PER_CYCLE){approvedParentDeferred++;continue;}
     approvedParentAdmitted.add(number);
     log.accept(SourceOpenerQueue.oneLine("[Intake] admitted milestone=#"+number
       +" parent=#"+hoistedParents.get(number)+" reason=parent_approved"));
    }
    log.accept(SourceOpenerQueue.oneLine("[Intake] approved-parent admission admitted="+approvedParentAdmitted.size()
      +" deferred="+approvedParentDeferred+" cap="+MAX_APPROVED_PARENT_ADMISSIONS_PER_CYCLE
      +(approvedParentDeferred>0?"; the deferred milestones wait for the next cycle, oldest first by (updated_at, number)":"")));
    }
   }
    }
  }
  // The numbers this cycle may own: every known row, plus (under admit=new) every catalogued
  // number beyond the boundary. Under admit=none this is exactly the known-row set, unchanged.
  // Known rows are kept whole, not intersected with this cycle's inventories, because this set is
  // also the amendment ownable set below and a manifest may name a known row of the other kind.
  var knownAdmissible=withheld
    ?java.util.stream.Stream.concat(java.util.stream.Stream.concat(knownNumbers.stream(),approvedParentAdmitted.stream()),
      java.util.stream.Stream.concat(proposals.stream(),milestones.stream()).filter(this::beyondBoundary))
      .collect(java.util.stream.Collectors.toSet())
    :Set.<Long>of();
  if(withheld) {
   for(long number:proposals)if(!knownAdmissible.contains(number))withheldSources.add(number);
   for(long number:milestones)if(!knownAdmissible.contains(number))withheldMilestoneSources.add(number);
   proposals=proposals.stream().filter(knownAdmissible::contains).toList();
   milestones=milestones.stream().filter(knownAdmissible::contains).toList();
  }
  if(proposals.size()>INVENTORY_HARD_BOUND||milestones.size()>INVENTORY_HARD_BOUND)
   throw new IOException("catalogued source inventory exceeds the opener safety bound of "+INVENTORY_HARD_BOUND+"; partition the inventory");
  var proposalSkips=new LinkedHashMap<String,Integer>();var milestoneSkips=new LinkedHashMap<String,Integer>();
  byte[] manifestBytes=null;
  if(manifest!=null){if(java.nio.file.Files.isSymbolicLink(manifest)||!java.nio.file.Files.isRegularFile(manifest)||java.nio.file.Files.size(manifest)>131072)throw new IOException("invalid amendment manifest file");manifestBytes=java.nio.file.Files.readAllBytes(manifest);}
  String manifestDigest=manifestBytes==null?"none":SourceEvidence.digest(manifestBytes);
  boolean manifestChanged=!watermarks.manifestUnchanged(manifestDigest);
  var manifestSources=new HashSet<Long>();
  // A batch rewrites the manifest down to its chunk-closed entries BEFORE anything parses it.
  // VerifiedAmendment.parse requires a ready pin for BOTH sides of every entry it sees
  // (VerifiedAmendment.java:26-27) and those pins come from this chunk only, so a straddling or
  // wholly-outside entry would make parse throw and abort the batch. Dropping such entries here
  // keeps parse strict for FULL and INCREMENTAL while a batch merely skips what it cannot own.
  int amendmentsOutsideChunk=0;
  // EVERY amending-side number named by the raw manifest, whether or not its entry is chunk-closed.
  // These may never open as PLAIN proposals: ledger.bind gives amendmentOriginal="" and validate
  // accepts it, so the round would open through ProposeAgenda; a later FULL binding the same
  // roundId WITH the amendment lineage then hits RoundEvidenceConflict
  // (SourceOpenerQueue.java:267-268), which is only logged, leaving the amendment round blocked
  // for good behind a round of the wrong kind.
  var manifestAmendingSides=new HashSet<Long>();
  if(manifestBytes!=null){
   var document=new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder().enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(manifestBytes);
   if(document==null||!document.path("amendments").isArray())throw new IOException("invalid amendment manifest");
   for(var amendment:document.path("amendments")){
    var numbers=new ArrayList<Long>();
    for(String side:List.of("original","amending")){
     var number=amendment.path(side).path("number");if(!number.isIntegralNumber()||!number.canConvertToLong()||number.longValue()<1)throw new IOException("invalid amendment reference");
     numbers.add(number.longValue());
    }
    // Only the amending side is reserved. An ORIGINAL inside the chunk whose amendment lies
    // outside is still legitimately a plain proposal: it IS the original, and FULL binds it the
    // same way, so no conflict can arise.
    manifestAmendingSides.add(numbers.get(1));
    // A milestone batch owns no proposal pin, so it never parses a proposal amendment at all.
    //
    // F1: the chunk-closed rule applies to a WITHHELD cycle too, with the known-row numbers acting
    // as the restriction. Without this, admit=none narrowed `proposals` (and therefore `pins`) to
    // known rows but left manifestBytes set, so once the manifest digest changed
    // VerifiedAmendment.parse threw "invalid checked amendment manifest" on the first entry whose
    // side had no ready pin (VerifiedAmendment.java:27), and Intake failed the cycle every cycle.
    // The restriction is the set of numbers this cycle may own, whichever mode produced it.
    Set<Long> ownable=restriction!=null?restriction:withheld?knownAdmissible:null;
    if(ownable!=null&&(milestonesOnly||!ownable.containsAll(numbers)))amendmentsOutsideChunk++;
    else manifestSources.addAll(numbers);
   }
   if(amendmentsOutsideChunk>0){
    // The manifest BYTES are never rewritten. parse() stamps SourceEvidence.digest(bytes) into the
    // durable amendment commitment, so a chunk-trimmed manifest would record a digest that FULL
    // could never reproduce and the later proof would read as "commitment mismatch". A batch that
    // cannot own every entry therefore opens NO amendment round this cycle and reports the skip;
    // the batch holding all of an entry's sides, or FULL, opens it with the authentic digest.
    manifestSources.clear();
    manifestBytes=null;
   }
  }
  // When no manifest is parsed, no amending side may open at all. When one IS parsed, the parsed
  // amended set already covers its entries and this reservation is redundant but harmless.
  // Mutable, because a manifest may ALSO be dropped later, after collection, when a side turns out
  // to have no ready pin (an unchampioned proposal). The reservation must cover that case too, or
  // the amending side would fall through and open as a plain proposal.
  var reservedAmending=new HashSet<Long>(manifestBytes==null?manifestAmendingSides:Set.<Long>of());
  // The dropped entries are always reported, even when none of their amending sides is ready
  // enough to reach the enqueue loop below.
  //
  // F1: this aggregate counter is REUSED for a withheld (admit=none) cycle rather than given a new
  // reason. It means exactly "the manifest was dropped because not every entry was wholly ownable
  // by this cycle", which is precisely what happened; only the restriction differs (a chunk for
  // BATCH, the known-row set for admit=none). A new constant would add a term to every batch
  // summary line for a condition batches cannot reach, and would split one fact across two names.
  // Per-SOURCE attribution is separate and does use the admit reason, because for an individual
  // source the actionable fact is the admission mode, not the manifest.
  if(amendmentsOutsideChunk>0)skipped(proposalSkips,"amendment_outside_chunk");
  // A row held ONLY for want of current historical evidence must be re-collected, or the hold
  // would never be revisited and the row would be stuck for good. This is the liveness half of the
  // safe resume: re-collection produces a genuinely new capability, and the queue still decides
  // whether that capability carries authority. Every other blocked reason stays terminal and is
  // deliberately NOT re-collected here.
  var needsValidation=queue.snapshot().stream()
    .filter(row->row.state()==SourceOpenerQueue.State.queued
      ||row.state()==SourceOpenerQueue.State.submission_uncertain
      ||(row.state()==SourceOpenerQueue.State.blocked
        &&row.reason().startsWith(SourceOpenerQueue.HISTORICAL_EVIDENCE_REQUIRED)))
    .map(row->row.binding().number()).collect(java.util.stream.Collectors.toSet());
  // Every withheld source is still REPORTED, per-source and in the aggregate, so a cycle that
  // opens nothing new is honest about what it declined rather than silently narrow.
  for(long number:withheldSources) {
   skipped(proposalSkips,"incremental_admit_disabled");
   recordReason(perSource,number,IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED);
  }
  // A withheld MILESTONE is a milestone skip. Counting it here is not a double count: the narrowing
  // above removed exactly these numbers from `milestones`, so none of them can reach the
  // approved-parent gate below, which is the only other site reporting this reason for a milestone.
  for(long number:withheldMilestoneSources) {
   skipped(milestoneSkips,"incremental_admit_disabled");
   recordReason(perSource,number,IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED);
  }
  var unchanged=new HashSet<Long>();
  // A batch never watermark-skips a chunk source. The driver's drain submits only rows that this
  // process collected, because tick() demands collector revalidation for a queued row
  // (SourceOpenerQueue.java:380, verifiedThisProcess is process-local and empty after restart).
  // Skipping a chunk source would leave its row queued but unverified, so the batch could neither
  // open it nor report it honestly. FULL and INCREMENTAL keep their existing behaviour.
  if(!drain&&restriction==null)for(var update:updates.entrySet())if(!needsValidation.contains(update.getKey())&&watermarks.unchanged(update.getKey(),update.getValue()))unchanged.add(update.getKey());
  if(manifestChanged)unchanged.removeAll(proposals);
  unchanged.removeAll(manifestSources);
  int collected=0;
  int acceptedForOpening=0,alreadyKnown=(int)queue.snapshot().stream().filter(row->unchanged.contains(row.binding().number())).count();
  log.accept("[Intake] catalogue inventory proposals="+proposals.size()+" milestones="+milestones.size());
  var ready=new HashMap<Long,SourceEvidenceCollector.Ready>();
  // Per-source evidence isolation for BOTH loops below. Only a GitHub EVIDENCE fetch failure is
  // isolated here; a ledger, journal or catalogue failure still propagates and still ends the
  // cycle, so the catalogue_single_writer and INCREMENTAL fatal/deferral semantics are untouched.
  // Rounds each source is known to be eligible for, and the sources whose eligible round cannot be queued.
  var eligibleRounds=new HashMap<Long,List<String>>();var unusable=new java.util.TreeSet<Long>();unusableSources=unusable;
  var evidenceFailures=new EvidenceFailures(evidenceFailureBound,log,this::evidenceStop);
  int seenProposals=0;
  // Historical state is process-lived, so it must be invalidated for EVERY proposal this cycle
  // considers, including the ones the watermark skips below. Without this a proposal selected by an
  // earlier cycle keeps its exemption while being skipped as unchanged, and a later cycle that does
  // collect it would inherit a verdict nothing re-established. Selection re-grants it immediately
  // after, from fresh evidence, so a genuinely historical proposal is unaffected.
  {
   for(long number:proposals) {
    queue.withdrawVerification(number);
    collector.withdrawHistorical(number);
    historicalNumbers.remove(number);
   }
   // ROUND-level intent is cleared too, for every round this process has queued. The proposal-level
   // withdrawal above cannot reach it: ledger intent is keyed by round id and the later code only
   // clears the round it is about to bind, so a cycle that produces NO capability for a proposal
   // would otherwise leave the previous cycle's round intent in place. Selection re-grants it from
   // fresh evidence, so a still-historical round is unaffected.
   for(var row:queue.snapshot())ledger.withdrawHistorical(row.binding().roundId());
  }
  for(long number:proposals){if(unchanged.contains(number))continue;
   collected++;
   // HISTORICAL POLICY SELECTION, before collection and therefore before the champion gate.
   //
   // Order is the whole point: the champion gate inside readyProposal refuses an unassigned
   // proposal before a pin exists, and a Foundation-era proposal has no assignee, so eligibility
   // must be settled first or the approved replay could never open. Selection is grounded in the
   // opening matrix, not decision eligibility; ballot proposals keep their champion requirement.
   //
   // Null selection means no historical opening identity is configured; matrix checks still apply.
   // Missing identity never turns a historical candidate into an ordinary opening.
   // The evidence stop governs the SELECTION request too. Selection runs before the collection
   // fetch, and it issues its own capture, so without this check an armed stop would still spend
   // three requests per remaining proposal: the stop exists precisely to stop spending them. The
   // source is recorded unreached, exactly as fetchEvidence records it, so no watermark advances.
   if(evidenceFailures.stopped()){evidenceFailures.unreached(number);collected--;continue;}
   if(catalogueCapture!=null) {
    var captured=fetchEvidence(number,evidenceFailures,perSource,proposalSkips,()->catalogueCapture.capture(number));
    if(captured.isEmpty()){collected--;continue;}
    var disposition=capturedCatalogueRouting.route(number,captured.get());
    if(disposition!=null){recordReason(perSource,number,disposition);collected--;continue;}
   } else {
    var disposition=catalogueRouting.catalogueOnly(number);
    if(disposition!=null){recordReason(perSource,number,disposition);collected--;continue;}
   }
   {
    // State from any earlier cycle is dropped FIRST, so a proposal that no longer classifies
    // historical cannot keep an exemption granted by a cycle whose collection or opening failed.
    collector.withdrawHistorical(number);
    historicalNumbers.remove(number);
    collector.requireOpeningMatrix();
    var selected=fetchEvidence(number,evidenceFailures,perSource,proposalSkips,
      ()->(openingSelection==null?new OpeningPolicySelection(collector.openingSource(),null):openingSelection).selectCaptured(number));
    if(selected.isEmpty()){collected--;continue;}
    var chosen=selected.get();
    reportCancelled(number,"proposal",chosen);
    if(chosen.route()==OpeningPolicySelection.Route.WAIT||chosen.route()==OpeningPolicySelection.Route.NO_OPEN) {
      var withheldReason=withheldVote(chosen);
      if(withheldReason==IntakeBatchOutcome.SkipReason.GITVOTE_WAITING)skipped(proposalSkips,"gitvote_waiting");
      if(withheldReason==IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED)unusable.add(number);
      recordReason(perSource,number,withheldReason);
      log.accept(SourceOpenerQueue.oneLine("[Intake] opening withheld subject=#"+number+" reason="+chosen.reason()));
     continue;
    }
    if(chosen.route()==OpeningPolicySelection.Route.HISTORICAL&&openingSelection==null) {
     log.accept("[Intake] historical opening identity not configured subject=#"+number);
     continue;
    }
     String base=SourceEvidenceCollector.REPO+"/pull/"+number;
     eligibleRounds.put(number,chosen.route()==OpeningPolicySelection.Route.HISTORICAL?List.of(base)
       :chosen.eligible().stream().map(vote->base+"/vote/"+vote.creationId()).toList());
     if(chosen.route()==OpeningPolicySelection.Route.HISTORICAL) {
      collector.exemptHistorical(number,chosen.proof());
     historicalNumbers.put(number,chosen.proof());
     log.accept(SourceOpenerQueue.oneLine("[Intake] historical policy selected subject=#"+number
       +" policy="+HistoricalPolicySelection.HISTORICAL+"; champion requirement exempt for this replay only"));
    }
    else if(!chosen.reason().equals("not_a_grant")&&!chosen.reason().equals("trusted_gitvote"))
     log.accept(SourceOpenerQueue.oneLine("[Intake] historical policy not selected subject=#"+number
       +" reason="+chosen.reason()+"; ordinary ballot and champion requirement apply"));
   }
   // The stop, the bound, the reset and the failure reason all live in fetchEvidence. Only the
   // GitHub fetch goes through it: retainEvidence below is a journal write and stays fatal,
   // because a durability failure is not a per-source condition.

    IntakeBatchOutcome.SkipReason catalogueReason=null;
    if(!historicalNumbers.containsKey(number)&&catalogueCapture==null) {
     if(catalogueCapture!=null) {
      var captured=fetchEvidence(number,evidenceFailures,perSource,proposalSkips,()->catalogueCapture.capture(number));
      if(captured.isEmpty()){collected--;continue;}
      // Ledger reads and writes deliberately remain outside fetchEvidence: failures stay fatal.
      catalogueReason=capturedCatalogueRouting.route(number,captured.get());
     } else catalogueReason=null;
    }
    if(catalogueReason!=null) {
     recordReason(perSource,number,catalogueReason);
     log.accept("[Intake] subject=#"+number+" catalogue lifecycle handled; no new round");
     collected--;continue;
    }
    var fetched=fetchEvidence(number,evidenceFailures,perSource,proposalSkips,
     ()->collector.readyProposal(number,clock.instant()));
   if(fetched.isEmpty()){collected--;continue;}
   Optional<SourceEvidenceCollector.Ready> result=fetched.get();
   var batch=collector.lastProposalBatch(number);if(batch!=null)queue.retainEvidence(batch);if(result.isPresent()){var r=result.get();ready.put(number,r);var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.pinJson());var files=new ArrayList<SourceEvidence.FilePin>();for(var f:json.get(1))files.add(new SourceEvidence.FilePin(f.get(0).asText(),f.get(1).asText(),f.get(2).asText(),f.get(3).asText()));pins.put(number,new SourceEvidence.Proposal(number,json.get(0).asText(),files,true,"ready"));}
   else {
    // No capability was produced, so no snapshot was pinned and nothing re-established this
    // proposal's eligibility. Any exemption granted earlier in this cycle is revoked here: leaving
    // it would let a later cycle, or a later stage, act on a verdict no bound snapshot supports.
    collector.withdrawHistorical(number);
    historicalNumbers.remove(number);
    String reason=collector.proposalRejection(number);skipped(proposalSkips,reason);recordReason(perSource,number,skipReason(reason));
     if((Set.of("no_complete_ready_pin","pin_too_large","unsafe_pin_path").contains(reason)||reason.equals("historical_evidence_changed")&&eligibleRounds.getOrDefault(number,List.of()).stream().anyMatch(round->round.contains("/vote/")))
       &&!eligibleRounds.getOrDefault(number,List.of()).stream().allMatch(this::sent))unusable(number,reason,unusable);
     if(reason.equals("pin_too_large")||reason.equals("unsafe_pin_path")||reason.equals("not_a_proposal_change"))log.accept("[Intake] skipped round="+SourceEvidenceCollector.REPO+"/pull/"+number+" subject="+number+" reason="+reason+" rule="+(reason.equals("pin_too_large")?"pin.max_length_131072":reason.equals("not_a_proposal_change")?"proposal.changed_file":"proposal.file_path"));}
   if(++seenProposals%INVENTORY_CHUNK==0||seenProposals==proposals.size())log.accept("[Intake] catalogue "+seenProposals+"/"+proposals.size()+" proposals");}
  List<VerifiedAmendment> amendments=List.of();
  // CHAMPION + AMENDMENTS: VerifiedAmendment.parse requires a ready pin for BOTH sides of every
  // entry it sees, and an unchampioned proposal has no ready pin. Parsing such a manifest would
  // throw "invalid checked amendment manifest" and abort the WHOLE cycle, exactly as the F1 bug
  // did for a withheld cycle. So a manifest naming a side this cycle holds no ready pin for is
  // DROPPED here, before parse, and its amending sides stay reserved by the block below: they are
  // skipped rather than opened as plain proposals, so the amendment round remains openable once a
  // champion exists. The manifest bytes are never rewritten, for the digest reason stated above.
  if(manifestBytes!=null&&!manifestSources.isEmpty()&&!manifestSources.stream().allMatch(pins::containsKey)){
   // Name the sides, so the drop is not silent. Without this the operator sees an amendment that
   // never opens and no statement of which side was not ready, or why.
   var notReady=manifestSources.stream().filter(number->!pins.containsKey(number)).sorted().toList();
   var reasons=new ArrayList<String>();
   for(long number:notReady)reasons.add(number+"="+collector.proposalRejection(number));
   log.accept("[Intake] amendment manifest dropped; no ready pin for "+String.join(",",reasons)
     +"; no amendment round opens this cycle and the amending sides are not opened as plain proposals");
   manifestSources.clear();
   manifestBytes=null;
   // The amending sides stay reserved, so none of them opens as a plain proposal below. The
   // per-source REASON is not set here: a side with no ready pin was already counted in the
   // collection loop with its own specific reason (no_champion for an unchampioned proposal), and
   // overwriting it would hide why the amendment could not be processed.
   reservedAmending.addAll(manifestAmendingSides);
  }
  if(manifestBytes!=null&&(!ready.isEmpty()||manifestChanged)){byte[] bytes=manifestBytes;
   // observedSourceIds fetches /issues/<n>/comments (SourceEvidenceCollector.java:63-64), so this
   // authorization is NETWORK-backed and must obey the stop like every other evidence request.
   // Once stopped it is DEFERRED, not failed: no amendment round opens this cycle and the manifest
   // is simply reconsidered next cycle.
   //
   // The reservation is unaffected, which is what makes deferral safe. reservedAmending is
   // populated before this block (from manifestAmendingSides when no manifest is parsed) and again
   // if the manifest is dropped, and it is consumed by the ready loop below. Parsing only widens
   // the `amended` set; it never populates the reservation. So an amending side still cannot open
   // as a plain proposal in a cycle that defers or fails authorization.
   // Source IDs must be collector-observed comment IDs; arbitrary manifest IDs cannot self-authorize.
   // Each read goes through fetchEvidence, so the stop is re-checked BEFORE EVERY source: a failure
   // on one side arms the stop and the remaining sides then cost no request at all.
   var sourceIds=new HashSet<Long>();
   boolean authorized=true;
   for(long number:manifestSources) {
    var ids=fetchEvidence(number,evidenceFailures,perSource,proposalSkips,
      ()->collector.observedSourceIds(number));
    if(ids.isEmpty()){authorized=false;continue;}
    sourceIds.addAll(ids.get());
   }
   if(authorized)amendments=VerifiedAmendment.parse(bytes,pins,sourceIds);
   else {
    // Not authorized, whether because collection had already stopped, because a read failed, or
    // because the stop was armed part way through. The manifest must NOT be parsed on partial
    // evidence: a missing comment id would read as "this id cannot self-authorize" and throw,
    // failing the whole cycle for what is really a per-source fetch failure.
    //
    // The amending sides stay reserved in every one of those cases, so none of them can open as a
    // plain proposal and the amendment round stays openable on a later cycle.
    reservedAmending.addAll(manifestAmendingSides);
    log.accept("[Intake] amendment manifest authorization incomplete; no amendment round opens this"
      +" cycle and the amending sides are not opened as plain proposals");
   }
  }
  var scopeJson=new com.fasterxml.jackson.databind.ObjectMapper();
  if(scope==Scope.STATIC_DEMO)ready.entrySet().removeIf(e->{try{boolean out=!ConcordiaDemoScope.proposal(e.getKey(),SourceEvidenceCollector.REPO,scopeJson.readTree(e.getValue().pinJson()));if(out)skipped(proposalSkips,"outside_curated_demo_scope");return out;}catch(IOException invalid){skipped(proposalSkips,"unreadable_pin");return true;}});
  // Both sides must be inside the chunk; an amendment straddling the boundary is skipped here.
  // Both sides must be inside whatever this cycle may own; an amendment straddling the boundary is
  // skipped here. Under admit=none the ownable set is the known-row numbers, so a manifest entry
  // whose amending side has not opened yet is dropped rather than parsed.
  if(restriction!=null)amendments=amendments.stream()
    .filter(a->restriction.contains(a.original())&&restriction.contains(a.amending())).toList();
  else if(withheld)amendments=amendments.stream()
    .filter(a->knownAdmissible.contains(a.original())&&knownAdmissible.contains(a.amending())).toList();
  var amended=amendments.stream().map(VerifiedAmendment::amending).collect(java.util.stream.Collectors.toSet());
  for(var amendment:amendments){if(!ready.containsKey(amendment.amending())||ready.get(amendment.amending()).historicalOnly())continue;
   // readyAmendment calls readyProposal internally (SourceEvidenceCollector.java:67), so it issues
   // GitHub requests and goes through fetchEvidence like every other network surface. The stop is
   // re-checked per amendment: an EARLIER amendment can arm it, and the later ones must not fetch.
   var fetchedAmendment=fetchEvidence(amendment.amending(),evidenceFailures,perSource,proposalSkips,
     ()->collector.readyAmendment(amendment,clock.instant()));
   if(fetchedAmendment.isEmpty())continue;
   java.util.Optional<SourceEvidenceCollector.Ready> capability=fetchedAmendment.get();
   var batch=collector.lastProposalBatch(amendment.amending());if(batch!=null)queue.retainEvidence(batch);if(capability.isPresent())for(var round:capability.get().rounds()){if(submitted(round)){alreadyKnown++;continue;}var binding=ledger.bindAmendment(round,amendment);
   if(withheld&&!admissibleRound(amendment.amending(),binding.roundId(),knownRounds)){
    skipped(proposalSkips,"incremental_admit_disabled");
    recordReason(perSource,amendment.amending(),IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED);
    continue;
   }
   queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));var admission=enqueueObserved(round,binding);if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema){skipped(proposalSkips,"invalid_pin_schema");recordReason(perSource,amendment.amending(),IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA);if(!sent(binding.roundId()))unusable(amendment.amending(),"invalid_pin_schema",unusable);}else if(admission==Admission.conflict){skipped(proposalSkips,"round_evidence_conflict");recordReason(perSource,amendment.amending(),IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT);if(SourceOpenerQueue.external(binding))unusable(amendment.amending(),"round_evidence_conflict",unusable);}}}
  // Informational lineage, computed ONCE per cycle from one bounded receipt read, and only when
  // this cycle actually enqueues a proposal. Lazy on purpose: a cycle with nothing to report
  // performs no read at all, so an idle cycle costs nothing extra. Zero GitHub requests either
  // way, because the ready pins are already in hand.
  //
  // This decides NOTHING. It runs after bind and enqueue, never before, so it cannot influence
  // admission, the binding, the round id, the queue state or any watermark. Delete it and every
  // opening decision in this method is byte-identical.
  List<SourceLineage.Receipt> lineageReceipts=null;boolean lineageRead=false;
  for(var r:ready.values()){
   // An amendment without any GitVote replays its historical decision like every other proposal.
   if(amended.contains(r.number())&&!r.historicalOnly())continue;
   // A reserved amending side is skipped rather than opened as a plain proposal, so the amendment
   // round stays openable later instead of being permanently blocked by an evidence conflict.
   if(reservedAmending.contains(r.number())){
    // The label must name the REAL cause. "amendment_outside_chunk" is only true when a chunk
    // exists, which is BATCH; in FULL and INCREMENTAL there is no chunk, and the manifest was
    // dropped because some side had no ready pin. Those are different facts and get different
    // reasons, so a reader is not told about a chunk that does not exist.
    // The literal keys are spelled out so the emitter audit in IntakeBatchOutcomeTest can find
    // them in this source, as it does for every other reason.
    skipped(proposalSkips,restriction!=null?"amendment_outside_chunk":"amendment_side_not_ready");
    var reason=restriction!=null?IntakeBatchOutcome.SkipReason.AMENDMENT_OUTSIDE_CHUNK
      :IntakeBatchOutcome.SkipReason.AMENDMENT_SIDE_NOT_READY;
    recordReason(perSource,r.number(),reason);
    continue;
   }
   var proposalBinding=ledger.bind(r);
   // TOCTOU / ABA CLOSE, decided from the capability the collector minted.
   //
   // The proof on the Ready was derived from the snapshot the executable pin was actually built
   // from, so it binds B rather than a third capture that might merely equal the initial one. The
   // earlier selection proof is still required to match, so the verdict cannot have been swapped
   // between selection and collection either.
   ledger.withdrawHistorical(proposalBinding.roundId());
   var intent=historicalNumbers.get(r.number());
   if(r.championed()&&intent!=null&&!r.historicalOnly()) {
    // The BOUND snapshot has a champion, so this round needs no exemption and must not replay: the
    // historical verdict came from an earlier snapshot that no longer describes what is pinned.
    // Dropped before the historical branch, so a stale intent can never outrank the bound evidence.
    collector.withdrawHistorical(r.number());
    historicalNumbers.remove(r.number());
    intent=null;
    log.accept(SourceOpenerQueue.oneLine("[Intake] historical selection withdrawn subject=#"+r.number()
      +" round="+proposalBinding.roundId()
      +" reason=bound_snapshot_championed; opening under the ordinary ballot policy"));
   }
   if(r.historicalOnly()) {
    // This capability exists ONLY because the champion gate was waived. It is therefore openable
    // only as a historical replay: if the bound snapshot's own proof is absent or disagrees with
    // the selection proof, the capability is REFUSED. It must never fall through and be enqueued
    // as an ordinary ballot round, which would open an unchampioned proposal.
    var bound=r.historicalProof();
    if(intent==null||bound==null||!intent.matches(bound)) {
     collector.withdrawHistorical(r.number());
     historicalNumbers.remove(r.number());
     skipped(proposalSkips,"historical_evidence_changed");
     // A reasoned withhold, so the batch exit semantics are unchanged: the evidence was read and
     // found not to support a replay. EVIDENCE_FETCH_FAILED would claim a transport failure.
     recordReason(perSource,r.number(),IntakeBatchOutcome.SkipReason.HISTORICAL_EVIDENCE_CHANGED);
     log.accept(SourceOpenerQueue.oneLine("[Intake] historical capability refused subject=#"+r.number()
       +" round="+proposalBinding.roundId()
       +" reason=bound_snapshot_unsupported; nothing opens for this proposal this cycle"
       +" and the champion requirement applies again"));
     continue;
    }
    ledger.selectHistorical(proposalBinding.roundId(),bound);
   }
   // Admission withheld: this round is neither known nor new, so opening it is a batch's job. The
   // evidence stays collected and the source is reported, never silently dropped.
   for(var round:r.rounds()) {
   var roundBinding=round==r?proposalBinding:ledger.bind(round);
   if(withheld&&!admissibleRound(r.number(),roundBinding.roundId(),knownRounds)){
    skipped(proposalSkips,"incremental_admit_disabled");
    recordReason(perSource,r.number(),IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED);
    continue;
   }
   var admission=enqueueObserved(round,roundBinding);if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema){skipped(proposalSkips,"invalid_pin_schema");recordReason(perSource,r.number(),IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA);if(!sent(roundBinding.roundId()))unusable(r.number(),"invalid_pin_schema",unusable);}else if(admission==Admission.conflict){skipped(proposalSkips,"round_evidence_conflict");recordReason(perSource,r.number(),IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT);if(SourceOpenerQueue.external(roundBinding))unusable(r.number(),"round_evidence_conflict",unusable);}
   // Informational only, and only for a proposal this cycle actually took on. Reported for an
   // accepted OR already-known row, because the operator wants the relation stated for the round
   // that is open, not only on the single cycle that first enqueued it.
   if(admission==Admission.accepted||admission==Admission.already_known) {
    if(!lineageRead){lineageRead=true;try{lineageReceipts=ledger.lineageReceipts();}
     // Fail OPEN, and say so once. Lineage is informational, so an unavailable receipt read must
     // never stop a cycle that opens rounds; but silently reporting no relation would be
     // indistinguishable from genuinely having none, so the degradation is stated once per cycle
     // rather than per proposal. RuntimeException is caught too: a malformed row can raise one
     // from a protobuf accessor, and an informational line must not turn that into a failed cycle.
     //
     // The exception MESSAGE is deliberately not logged. The IOExceptions on this path carry fixed
     // strings, but a RuntimeException does not: NumberFormatException echoes its input, and a
     // decoder message can quote a field value, so the text is partly attacker-influenced source
     // content. The exception TYPE is a fixed, useful category and is all that is emitted.
     catch(IOException|RuntimeException unavailable){lineageReceipts=List.of();
      log.accept(SourceOpenerQueue.oneLine("[Intake] LINEAGE unavailable: reason="
        +unavailable.getClass().getSimpleName()
        +"; no relation is reported this cycle and opening is unaffected"));}}
    var report=SourceLineage.relations(r.number(),SourceLineage.paths(pins.get(r.number()).files()),lineageReceipts);
    if(report.present())log.accept(SourceOpenerQueue.oneLine(SourceLineage.line(r.number(),report)));
   }}}
  int seenMilestones=0;int eligibleMilestones=0;
  var completeMilestones=new HashSet<Long>();
  // The parent gate runs off two bounded ledger reads, BEFORE any milestone GitHub request, so a
  // milestone whose parent is not approved on the demo ledger costs zero GitHub requests. The
  // parent number comes from the catalogue credential (Observation.parentPR), never from an issue
  // body, so no collection is needed to learn it.
  // REUSED when the approved-parent clause above already read them, so the four parentStates scans
  // are paid ONCE per cycle rather than twice: its parent set is a superset of this gate's, and
  // parentStates costs the same four scans for either set.
  //
  // Note honestly what the reuse does and does not buy. It prevents a SECOND set of scans in the
  // same cycle; it does not make the clause free. Scoped by this gate alone the set is often empty
  // and parentStates(empty) reads nothing, so under admit=new a steady-state cycle now pays four
  // bounded scans where it previously paid none. See the cost note at the clause above.
  //
  // Under admit=none and admit=all nothing was hoisted and these are read here exactly as before,
  // with the same scoping, so those modes keep their previous read count.
  var milestoneParents=hoistedParents!=null?hoistedParents:ledger.milestoneParents();
  var gated=new HashMap<Long,SourceOpenerLedger.ParentState>();
  var parentStates=hoistedParentStates!=null?hoistedParentStates
    :ledger.parentStates(milestones.stream().filter(number->!unchanged.contains(number))
    .map(milestoneParents::get).filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
  for(long number:milestones){if(unchanged.contains(number))continue;
   Long parent=milestoneParents.get(number);
   var state=parent==null?SourceOpenerLedger.ParentState.ABSENT:parentStates.get(parent);
   if(state!=SourceOpenerLedger.ParentState.APPROVED)gated.put(number,state);
  }
  for(var entry:gated.entrySet()){skipped(milestoneSkips,switch(entry.getValue()) {
   case PENDING->"parent_pending";
   case ABSENT->"parent_absent";
   case REJECTED->"parent_rejected";
   case APPROVED->throw new IllegalStateException("an approved parent is never a skip");
  });
   // Defence in depth: BATCH pre-filters to approved parents, but a parent can change state
   // between the partition read and this gate, so the gate still decides and still reports.
   recordReason(perSource,entry.getKey(),entry.getValue().skipReason());}
  for(long number:milestones){if(unchanged.contains(number)||gated.containsKey(number))continue;
   collected++;
   var fetchedMilestone=fetchEvidence(number,evidenceFailures,perSource,milestoneSkips,
     ()->collector.collectMilestones(number,clock.instant()));
   if(fetchedMilestone.isEmpty()){collected--;continue;}
   SourceEvidenceCollector.MilestoneCollection collection=fetchedMilestone.get();
   queue.retainEvidence(collection.batch());ledger.retainMilestoneEvidence(collection.batch());
   if(collection.batch().gaps().isEmpty())completeMilestones.add(number);
   queue.withdrawExternal(number);
   if(collection.votes()!=null)reportCancelled(number,"milestone",collection.votes());
    if(collection.votes()!=null&&collection.votes().route()==OpeningPolicySelection.Route.BALLOT)for(var vote:collection.votes().eligible()) {
     String round=SourceEvidenceCollector.REPO+"/issues/"+number+"/comments/"+vote.commandId()+"/vote/"+vote.creationId();
     if(collection.ready().stream().noneMatch(capability->capability.roundId().equals(round))&&!sent(round)){completeMilestones.remove(number);unusable(number,"vote_command_unusable",unusable);}
    }
    if(collection.votes()!=null&&collection.ready().isEmpty()) {
    // An unsettled GitVote reading stays retryable; a cancelled one is final until the issue changes.
    if(collection.votes().route()==OpeningPolicySelection.Route.WAIT)completeMilestones.remove(number);
     var withheldReason=withheldVote(collection.votes());
     skipped(milestoneSkips,withheldReason.key());
     if(withheldReason==IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED)unusable.add(number);
     recordReason(perSource,number,withheldReason);
     log.accept(SourceOpenerQueue.oneLine("[Intake] opening withheld subject=#"+number+" reason="+collection.votes().reason()));
   }
   else if(collection.ready().isEmpty()){skipped(milestoneSkips,"no_recognized_milestone_vote_comment");recordReason(perSource,number,IntakeBatchOutcome.SkipReason.NO_RECOGNIZED_MILESTONE_VOTE_COMMENT);}
   for(var capability:collection.ready()){var binding=ledger.bind(capability);
    // The approved-parent admission must reach the enqueue site too. This backstop is round-level
    // and a newly admitted milestone has no known round id and no number beyond the boundary, so
    // without this term the milestone would be collected (three requests) and then withheld here:
    // the clause would cost requests and open nothing, which is the opposite of the intent.
    if(withheld&&!approvedParentAdmitted.contains(number)&&!admissibleRound(number,binding.roundId(),knownRounds)){
     skipped(milestoneSkips,"incremental_admit_disabled");
     recordReason(perSource,number,IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED);
     // F2: a KNOWN milestone number can still yield a NEW round id, when a newer vote command
     // appears on the same issue. That round is withheld here, but the number was collected
     // completely, so completeMilestones would advance its watermark and the new round would stay
     // invisible to a later admit=all cycle until the issue's updated_at moved again. Withdraw the
     // number from the complete set: the collection happened, but the accounting of it does not get
     // to claim the source is finished while one of its rounds was declined.
     completeMilestones.remove(number);
     continue;
    }
    if(scope==Scope.GENERIC||ConcordiaDemoScope.milestone(binding.repo(),Long.parseLong(binding.amendmentOriginal()))){eligibleMilestones++;var admission=enqueueObserved(capability,binding);if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema){skipped(milestoneSkips,"invalid_pin_schema");recordReason(perSource,number,IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA);if(!sent(binding.roundId()))unusable(number,"invalid_pin_schema",unusable);}else if(admission==Admission.conflict){skipped(milestoneSkips,"round_evidence_conflict");recordReason(perSource,number,IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT);if(SourceOpenerQueue.external(binding))unusable(number,"round_evidence_conflict",unusable);}}
    else skipped(milestoneSkips,"outside_curated_demo_scope");}
   if(++seenMilestones%INVENTORY_CHUNK==0||seenMilestones==milestones.size())log.accept("[Intake] catalogue "+seenMilestones+"/"+milestones.size()+" milestones");}
  // "Complete" here means ONLY "this cycle finished deciding about every proposal", which is what
  // the SHARED manifest watermark records. It is not a claim that every proposal produced evidence.
  //
  // A no_champion source deliberately produces NO batch, so a null batch alone cannot mean
  // incomplete: otherwise ONE unchampioned PR in the inventory would hold the manifest watermark
  // back for good. On a fresh journal the stored manifest is "unknown"
  // (SourceCollectionJournal.java:56), so manifestChanged would stay true every cycle, and the
  // `if(manifestChanged)unchanged.removeAll(proposals)` above would then void EVERY per-source
  // watermark on every cycle. Every championed PR would be recollected (4 requests) and retained
  // again, which is exactly the unbounded growth this task set out to remove, reached by a longer
  // route. A mixed inventory is the normal demo state, so this is the common case, not a corner.
  //
  // A no_champion decision is final for this cycle and costs one request, so it is COMPLETE for
  // the shared signal. It still gets no PER-SOURCE watermark; that is the loop further down, which
  // keeps the source visible so it opens as soon as it gains a champion.
  boolean completeProposals=true;
  for(long number:proposals)if(!unchanged.contains(number)&&!evidenceFailures.excluded(number)){
   var batch=collector.lastProposalBatch(number);
   if(batch==null&&collector.proposalRejection(number).equals("no_champion"))continue;
   if(batch==null||!batch.gaps().isEmpty())completeProposals=false;
  }
  // C4: the manifest watermark is a SHARED signal meaning "manifest changed, recollect every
  // proposal". A batch only ever sees its own chunk, so recording it here would consume that
  // signal on INCREMENTAL's behalf and the proposals outside this chunk would never be
  // recollected. Only an unrestricted cycle may advance it.
  // An evidence failure means this cycle did NOT finish deciding about every proposal, so the
  // shared manifest watermark must not advance either: consuming it here would stop the proposals
  // this cycle could not read from being recollected after the manifest changed.
  if(evidenceFailures.any())completeProposals=false;
  if(completeProposals&&restriction==null)watermarks.manifest(manifestDigest);
  // A proposal skipped for no_champion must stay VISIBLE. Assignment happens on GitHub and nothing
  // here establishes that it moves the PR's updated_at, so advancing this watermark could mark the
  // source unchanged and the round would never open once a champion appeared. The skip is treated
  // exactly like a retryable parent gate.
  //
  // COST of that retry: readyProposal reads the assignees from the FIRST /pulls/<n> response and
  // stops there, so an unchampioned proposal costs ONE request per cycle under admit=all, not the
  // four a full collection makes. Under admit=none it costs ZERO, because a source with no journal
  // row is never collected. Under admit=new the cost splits by age: an unchampioned NEW proposal
  // (number beyond the boundary) costs the same ONE request per cycle, while an unchampioned OLD
  // one costs ZERO, because it is narrowed out before collection exactly as under none.
  // Nothing is retained for it either, which is what keeps the repeated
  // re-read safe: the evidence manifest hashes the collection timestamps, so retaining a batch on
  // every cycle would grow the journal until retainEvidence refused at 1000 files and then EVERY
  // cycle would fail, championed sources included.
  for(long number:proposals)if(!unchanged.contains(number)&&updates.containsKey(number)){
   // A source whose evidence fetch failed, or that this cycle never reached, must stay retryable:
   // it is excluded here exactly as a gated PENDING parent is. Without this exclusion a failure
   // after an earlier successful cycle would watermark the source from the STALE batch that
   // lastProposalBatch still holds, marking it unchanged and hiding it until its GitHub
   // updated_at happened to move again.
   if(evidenceFailures.excluded(number))continue;
   var batch=collector.lastProposalBatch(number);
   if(batch!=null&&batch.gaps().isEmpty()&&!collector.proposalRejection(number).equals("no_champion"))
    watermarks.collected(number,updates.get(number));
  }
  for(long number:completeMilestones)if(updates.containsKey(number)&&!evidenceFailures.excluded(number))watermarks.collected(number,updates.get(number));
  // Approval happens on the ledger, so a gated milestone's GitHub updated_at never changes when its
  // parent is approved. Advancing the watermark for a PENDING or ABSENT parent would mark the source
  // unchanged forever and it would never be reconsidered, so those watermarks must stay put. A
  // REJECTED parent is permanent, so its watermark may advance and stop the source being re-read.
  for(var entry:gated.entrySet())
   if(!entry.getValue().retryable()&&updates.containsKey(entry.getKey()))watermarks.collected(entry.getKey(),updates.get(entry.getKey()));
  // tick() performs the proof-backed transitions, so "opened" can only be counted after it, and
  // only as the transitions made in this cycle. FULL drains without recollection;
  // automaticCycle retains its single-tick return contract. The queue caps head retries per round.
  var openBeforeTick=queue.snapshot().stream()
    .filter(row->row.state()==SourceOpenerQueue.State.proven_open)
    .map(row->row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
  String tick;int opened=0;
  long total=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.queued).count();
  if(restriction!=null) {
   // A batch does not tick here at all. Ticking even once would consider the whole journal and
   // could submit an out-of-chunk row or raise on a stale one. IntakeBatchDriver drains instead,
   // bounded and scoped to the chunk's rounds.
   tick=queue.snapshot().stream().anyMatch(row->row.state()==SourceOpenerQueue.State.queued)?"collected":"idle";
  }
  else do{tick=queue.tick();if(tick.equals("opened")){opened++;if(drain)log.accept("[Intake] opening "+opened+"/"+total);}}while(drain&&(tick.equals("opened")||tick.equals("head-retry")));
  long provenOpen=queue.snapshot().stream()
    .filter(row->row.state()==SourceOpenerQueue.State.proven_open)
    .filter(row->!openBeforeTick.contains(row.binding().roundId())).count();
  log.accept("[Intake] catalogue summary seen="+(proposals.size()+milestones.size())
    +" eligible="+(ready.size()+eligibleMilestones)
    +" accepted_for_opening="+acceptedForOpening+" already_known="+alreadyKnown
    +" collected="+collected+" unchanged_skipped="+unchanged.size()
    +" opened="+provenOpen
    +(withheld?" admit="+admit.key():"")
    +" no_champion="+proposalSkips.getOrDefault("no_champion",0)
    +" parent_pending="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.PENDING).count()
    +" parent_absent="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.ABSENT).count()
    +" parent_rejected="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.REJECTED).count()
    +" skipped_proposals="+(proposalSkips.isEmpty()?"none":proposalSkips.toString())
    +" skipped_milestones="+(milestoneSkips.isEmpty()?"none":milestoneSkips.toString()));
  // One aggregate per cycle, printed only when evidence actually failed, so an untouched healthy
  // cycle keeps its existing output byte-identical.
  long blocked=queue.snapshot().stream().filter(SourceOpenerQueue::needsAttention).count();
  long uncertain=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.submission_uncertain).count();
  long unsent=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.queued).count();
  if(blocked>0)log.accept("[Intake] blocked_rounds="+blocked+" need attention");
  if(uncertain>0)log.accept("[Intake] uncertain_rounds="+uncertain+" await reconciliation");
  if(unsent>0&&restriction==null)log.accept("[Intake] unsent_rounds="+unsent);
  // FULL never completes over a blocked or unsent round, an eligible round it could not queue, or a source it could not read.
  if(drain&&(blocked>0||unsent>0||!unusable.isEmpty()||evidenceFailures.any())&&!tick.equals("proof-pending"))tick="blocked";
  if(evidenceFailures.any())log.accept("[Intake] evidence_failures="+evidenceFailures.total
    +" unreached="+evidenceFailures.unreached+" stopped="+evidenceFailures.stopToken());
  return tick;
 }
 public String cycleAmendments(List<VerifiedAmendment> inventory)throws IOException {
  if(inventory.size()>50)throw new IOException("amendment inventory bound");
   collector.requireOpeningMatrix();
   for(var amendment:inventory){queue.withdrawVerification(amendment.amending());collector.withdrawHistorical(amendment.amending());}
  for(var amendment:inventory){var ready=collector.readyAmendment(amendment,clock.instant());if(ready.isPresent()){for(var round:ready.get().rounds()){if(submitted(round))continue;var binding=ledger.bindAmendment(round,amendment);queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));queue.enqueue(round,binding);}}}
  return queue.tick();
 }
 /**
  * WARNING: this public entry point BYPASSES THE PARENT APPROVAL GATE. It opens milestone rounds
  * from the supplied inventory without consulting {@code ledger.milestoneParents()} or
  * {@code ledger.parentStates(...)}, so it can open a milestone whose parent proposal is not
  * APPROVED on the ledger. {@code automaticCycle} (FULL, INCREMENTAL and BATCH) applies that gate;
  * this method does not.
  *
  * <p>It has NO CALLERS anywhere in this repository, production or test. It is retained
  * deliberately rather than removed. Do not wire it into a lifecycle without adding the gate.
  */
 public String cycleMilestones(List<Long> inventory)throws IOException {
  if(inventory.size()>50)throw new IOException("milestone inventory bound");
  for(long number:inventory){var collection=collector.collectMilestones(number,clock.instant());
   // S2 runtime cannot establish historical trigger-body and explicit commit proof
   // automatically; retain diagnostic evidence without manufacturing Ready.
   queue.retainEvidence(collection.batch());ledger.retainMilestoneEvidence(collection.batch());
   for(var ready:collection.ready())queue.enqueue(ready,ledger.bind(ready));
  }
  return queue.tick();
 }
 /**
  * WARNING: this public entry point BYPASSES THE PARENT APPROVAL GATE for the milestones it is
  * given, exactly as {@link #cycleMilestones} does: no {@code parentStates} read runs, so a
  * milestone whose parent is not APPROVED can be opened. {@code automaticCycle} applies that gate;
  * this method does not.
  *
  * <p>It has NO CALLERS anywhere in this repository, production or test. It is retained
  * deliberately rather than removed. Do not wire it into a lifecycle without adding the gate.
  */
 public String cycleInventory(List<Long> proposals,List<Long> milestones,List<VerifiedAmendment> amendments)throws IOException {
  if(proposals.size()+milestones.size()+amendments.size()>50)throw new IOException("total inventory bound");
   collector.requireOpeningMatrix();
   for(var amendment:amendments){queue.withdrawVerification(amendment.amending());collector.withdrawHistorical(amendment.amending());}
  var amended=amendments.stream().map(VerifiedAmendment::amending).collect(java.util.stream.Collectors.toSet());
  for(var amendment:amendments){var ready=collector.readyAmendment(amendment,clock.instant());if(ready.isPresent()){for(var round:ready.get().rounds()){if(submitted(round))continue;var binding=ledger.bindAmendment(round,amendment);queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));queue.enqueue(round,binding);}}}
  for(long number:proposals.stream().sorted().toList())if(!amended.contains(number))enqueueProposal(number);
  for(long number:milestones.stream().sorted().toList()){var collection=collector.collectMilestones(number,clock.instant());queue.retainEvidence(collection.batch());ledger.retainMilestoneEvidence(collection.batch());for(var ready:collection.ready())queue.enqueue(ready,ledger.bind(ready));}
  return queue.tick();
 }
 private void enqueueProposal(long number)throws IOException {
  queue.withdrawVerification(number);
  collector.withdrawHistorical(number);
  for(var row:queue.snapshot())if(row.binding().number()==number)ledger.withdrawHistorical(row.binding().roundId());
  collector.requireOpeningMatrix();
  var selection=(openingSelection==null?new OpeningPolicySelection(collector.openingSource(),null):openingSelection).select(number);
  if(selection.route()==OpeningPolicySelection.Route.WAIT||selection.route()==OpeningPolicySelection.Route.NO_OPEN)return;
  if(selection.route()==OpeningPolicySelection.Route.HISTORICAL) {
   if(openingSelection==null)return;
   collector.exemptHistorical(number,selection.proof());
  }
  var ready=collector.readyProposal(number,clock.instant());
  if(ready.isEmpty())return;
  var capability=ready.get();
  var binding=ledger.bind(capability);
  if(capability.historicalOnly()) {
   if(selection.proof()==null||!selection.proof().matches(capability.historicalProof()))return;
   ledger.selectHistorical(binding.roundId(),capability.historicalProof());
  }
  for(var round:capability.rounds())enqueueObserved(round,round==capability?binding:ledger.bind(round));
 }
 public String cycle(List<Long> inventory)throws IOException {
  if(inventory.size()>50||inventory.stream().distinct().count()!=inventory.size())throw new IOException("bounded unique source inventory required");
  for(long number:inventory.stream().sorted().toList()) {
   enqueueProposal(number);
  }
  return queue.tick();
 }
 @FunctionalInterface public interface Sleeper {void sleep(long millis)throws InterruptedException;}
 public void poll(List<Long> inventory,int attempts,long intervalMillis,Sleeper sleeper,java.util.function.Consumer<String> log)throws Exception {
  if(attempts<1||attempts>10000||intervalMillis<30000||intervalMillis>3600000)throw new IllegalArgumentException("bounded source polling required");
  for(int i=0;i<attempts;i++){log.accept(cycle(inventory));if(i+1<attempts)sleeper.sleep(intervalMillis);}
 }
}
