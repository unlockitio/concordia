// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.regex.*;

/** End-to-end read-only evidence collector. Never submits or opens an agenda. */
public final class SourceEvidenceCollector {
 /** Collector-issued opening evidence capability. Never Jackson-deserialized. */
 public static final class Ready {
  private final long number;private final String round,head,pin,bodyDigest;
  private VerifiedAmendment amendment;
  private String kind="proposal";private long sourceId;private String original="";
  public String kind(){return kind;}public long sourceId(){return sourceId==0?number:sourceId;}public String original(){return original;}
  private final Instant at;
  /**
   * Whether the snapshot this capability pins carries at least one assignee.
   *
   * <p>Decided on the BOUND snapshot, not on the first response, so a caller never has to ask the
   * champion question again or guess which capture answered it.
   */
  private boolean championed;
  /**
   * The historical proof the BOUND snapshot itself supports, or null when none was needed.
   *
   * <p>Non-null exactly when this capability was minted for the historical opening route. Such a
   * capability is ONLY openable as a historical replay: the caller must honour this proof or refuse
   * the capability, because the ordinary champion gate was deliberately not satisfied.
   */
  private OpeningPolicySelection.Proof historicalProof;
  private Ready(long number,String round,String head,String pin,String bodyDigest,Instant at){this.number=number;this.round=round;this.head=head;this.pin=pin;this.bodyDigest=bodyDigest;this.at=at;}
  public long number(){return number;}public String roundId(){return round;}public String pinJson(){return pin;}public Instant eventAt(){return at;}
  private String attemptPrevious="";
  String attemptPrevious(){return attemptPrevious;}
  Ready forAttempt(String attempt,String previous) {
   var result=new Ready(number,attempt,head,pin,bodyDigest,at);
   result.attemptPrevious=previous;
   result.kind=kind;result.sourceId=sourceId;result.original=original;result.amendment=amendment;
   result.championed=championed;result.historicalProof=historicalProof;return result;
  }
  private List<OpeningPolicySelection.GitVoteInterval> votes=List.of();
  private boolean external;private Instant sourceClosedAt;
  /** True when this capability opens one GitVote as an ExternalAuthority round. */
  boolean external(){return external;}
  /** Close time of that GitVote, or null while it is active and for every other round. */
  Instant sourceClosedAt(){return sourceClosedAt;}
  /** The rounds this evidence opens: one per eligible GitVote, or this capability when it has none. */
  List<Ready> rounds() {
   if(votes.isEmpty())return List.of(this);
   var out=new ArrayList<Ready>();for(var vote:votes)out.add(forVote(vote,revoteRound(number,vote.creationId())));return List.copyOf(out);
  }
  private Ready forVote(OpeningPolicySelection.GitVoteInterval vote,String voteRound) {
   var result=new Ready(number,voteRound,head,pin,bodyDigest,vote.createdAt());
   result.kind=kind;result.sourceId=sourceId;result.original=original;result.championed=championed;result.amendment=amendment;
   result.external=true;result.sourceClosedAt=vote.closedAt();return result;
  }
  /** True when the pinned snapshot has a champion, so this capability is ordinarily openable. */
  public boolean championed(){return championed;}
  /** The bound-snapshot historical proof, or null. Non-null implies historical-only opening. */
  public OpeningPolicySelection.Proof historicalProof(){return historicalProof;}
  /** True when this capability exists ONLY because of the historical exemption. */
  public boolean historicalOnly(){return historicalProof!=null;}
  boolean matches(SourceOpenerQueue.Binding b){return b.repo().equals(REPO)&&b.number()==number&&b.kind().equals(kind)&&b.roundId().equals(round)&&b.pinJson().equals(pin)&&b.evidenceDigest().equals(bodyDigest)&&b.eventAt().equals(at)&&(kind.equals("milestone")?!b.amendmentOriginal().isEmpty():(amendment==null?b.amendmentOriginal().isEmpty():b.amendmentOriginal().equals(Long.toString(amendment.original()))));}
 }
 /** {@code votes} is null when the issue carries no GitVote comment at all. */
 public record MilestoneCollection(Batch batch,List<Ready> ready,OpeningPolicySelection.Selection votes){
  public MilestoneCollection{ready=List.copyOf(ready);}
  public MilestoneCollection(Batch batch,List<Ready> ready){this(batch,ready,null);}
 }
 static String milestoneVoteRound(long number,long command,long creation){return REPO+"/issues/"+number+"/comments/"+command+"/vote/"+creation;}
 public List<Ready> readyMilestones(long number,Instant asOf)throws IOException {return collectMilestones(number,asOf).ready();}
 public MilestoneCollection collectMilestones(long number,Instant asOf)throws IOException {
  var issue=object("/issues/"+positive(number));var comments=array("/issues/"+number+"/comments?per_page=100");var events=array("/issues/"+number+"/events?per_page=100");
  var proofs=Map.<String,SourceEvidence.CommitProof>of();
  var batch=milestone(number,asOf,issue,comments,events,proofs,Map.of());var out=new ArrayList<Ready>();
  // Eligibility is a recognized milestone vote command on the observed issue, not an issue-number
  // range. The commentSource lineage check and the BlockedPin policy below are unchanged.
  for(var entry:batch.entries())if(entry.type().equals("command")&&java.util.stream.StreamSupport.stream(comments.data().spliterator(),false).anyMatch(c->c.path("id").asLong()==entry.numericId()&&commentSource(c,number)&&SourceEvidence.milestoneVoteCommand(c.path("body").asText()))){
   String pin;try{pin="pinned".equals(entry.payload().get("pin_status"))?json.writeValueAsString(List.of(entry.payload().get("delivery_commit"),entry.payload().get("issue_digest"),entry.numericId(),entry.at().toString())):json.writeValueAsString(Map.of("version",1,"constructor","BlockedPin","reason","Delivery evidence incomplete; opening based on current observed milestone comment only"));}catch(Exception invalid){throw new IOException("invalid milestone pin");}
   var ready=new Ready(number,entry.roundId(),"",pin,SourceObservation.hash(issue.data().path("body").asText()),entry.at());ready.kind="milestone";ready.sourceId=entry.numericId();out.add(ready);
  }
  // A milestone with any GitVote comment opens one External round per eligible vote and never falls
  // back to a ledger round. Without one, the recognized command keeps its ledger round.
  if(java.util.stream.StreamSupport.stream(comments.data().spliterator(),false).noneMatch(c->c.path("body").asText().startsWith("## Vote ")))return new MilestoneCollection(batch,out);
  var votes=comments.complete()?OpeningPolicySelection.gitVotes(number,comments.data(),edits(comments),true)
    :new OpeningPolicySelection.Selection(OpeningPolicySelection.Route.WAIT,"incomplete_capture",null);
  if(votes.route()==OpeningPolicySelection.Route.NO_OPEN&&votes.intervals().isEmpty())return new MilestoneCollection(batch,out);
  var rounds=new ArrayList<Ready>();
  if(votes.route()==OpeningPolicySelection.Route.BALLOT)for(var vote:votes.eligible())for(var command:out)
   if(command.sourceId()==vote.commandId())rounds.add(command.forVote(vote,milestoneVoteRound(number,vote.commandId(),vote.creationId())));
  return new MilestoneCollection(batch,rounds,votes);
 }
 public record VoteCapture(Batch batch,JsonNode comments,boolean complete) {}
 public VoteCapture voteCapture(AttributedVoteInputs.Subject subject,String round,Instant asOf)throws IOException {
  if(!subject.repository().equals(REPO))throw new IOException("unsupported vote repository");
  var issue=object("/issues/"+positive(subject.number()));
  var comments=array("/issues/"+subject.number()+"/comments?per_page=100");
  var events=array("/issues/"+subject.number()+"/events?per_page=100");
  return voteCapture(subject,round,asOf,issue,comments,events);
 }
 VoteCapture voteCapture(AttributedVoteInputs.Subject subject,String round,Instant asOf,Capture issue,Capture comments,Capture events) {
  var batch=milestone(subject.number(),asOf,issue,comments,events,Map.of(),Map.of());
  boolean complete=issue.complete()&&comments.complete()&&events.complete()&&batch.gaps().isEmpty();
  if(subject.kind().equals("proposal")) {
   // Proposal opening identity does not contain a command ID. Only a unique captured
   // command interval can bind it; multiple historical commands are ambiguous.
   String base=Pattern.quote(subject.repository()+"/pull/"+subject.number());
   var revote=Pattern.compile(base+"/vote/([1-9][0-9]*)(?:/retry/[0-9a-f]{64})?").matcher(round);
   var entry=revote.matches()?revoteEntry(batch.entries(),comments.data(),Long.parseLong(revote.group(1)))
     :round.matches(base+"(?:/retry/[0-9a-f]{64})?")&&batch.entries().size()==1?batch.entries().getFirst():null;
   if(entry==null)
    return new VoteCapture(new Batch(List.of(),List.of("ambiguous proposal vote interval"),asOf,batch.retrievedAt()),comments.data(),false);
   var rebound=new SourceEvidence.Entry(entry.at(),entry.type(),entry.repo(),entry.number(),entry.numericId(),round,entry.supersedes(),entry.payload());
   batch=new Batch(List.of(rebound),batch.gaps(),batch.replayAsOf(),batch.retrievedAt());
  }
  return new VoteCapture(batch,comments.data(),complete);
 }
 static String revoteRound(long number,long creation){return REPO+"/pull/"+number+"/vote/"+creation;}
 private static SourceEvidence.Entry revoteEntry(List<SourceEvidence.Entry> entries,JsonNode comments,long creation) {
  if(entries.isEmpty())return null;
  var last=entries.stream().max(Comparator.comparing(SourceEvidence.Entry::at).thenComparingLong(SourceEvidence.Entry::numericId)).orElseThrow();
  var created=java.util.stream.StreamSupport.stream(comments.spliterator(),false).filter(c->c.path("id").asLong()==creation).toList();
  if(created.size()!=1||!trustedBot(created.getFirst())||!created.getFirst().path("body").asText().startsWith("## Vote created"))return null;
  Instant at=time(created.getFirst(),"created_at");
  boolean later=java.util.stream.StreamSupport.stream(comments.spliterator(),false).anyMatch(c->c.path("id").asLong()!=creation&&trustedBot(c)
    &&c.path("body").asText().startsWith("## Vote created")&&!time(c,"created_at").isBefore(at));
  boolean earlierPassed=java.util.stream.StreamSupport.stream(comments.spliterator(),false).anyMatch(c->trustedBot(c)
    &&c.path("body").asText().startsWith("## Vote closed")&&time(c,"created_at").isBefore(at)
    &&(c.path("body").asText().contains("**passed**")||!(c.path("body").asText().contains("**failed**")||c.path("body").asText().toLowerCase(Locale.ROOT).contains("not pass"))));
  if(later||earlierPassed||at.isBefore(last.at())||Duration.between(last.at(),at).compareTo(Duration.ofMinutes(5))>0)return null;
  return last;
 }
 /** Actual captured issue comments for a subject; GitVote closure tables are parsed from these. */
 public JsonNode voteComments(long number)throws IOException {
  var comments=array("/issues/"+positive(number)+"/comments?per_page=100");
  return comments.complete()?comments.data():null;
 }
 /**
  * Read-only historical capture of one proposal: the pull-request metadata plus the issue events
  * and comments of the same number, through the existing bounded pagination, cache, pacing and
  * target restrictions. No new transport, endpoint family or client: {@link #object} and
  * {@link #array} are the same seams every other collection uses.
  *
  * <p>Completeness is the CONJUNCTION of all three captures. A partial page set, a deadline, a
  * backoff, an HTTP failure or a pagination cycle therefore yields {@code complete=false}, which
  * the classifier turns into a reason-carrying {@code incomplete_capture} skip. It never attests a
  * decision from a capture that is not known to be whole.
  */
 public HistoricalDecisionInputs.Capture historicalCapture(long number)throws IOException {
  var proposal=object("/pulls/"+positive(number));
  var events=array("/issues/"+number+"/events?per_page=100");
  var comments=array("/issues/"+number+"/comments?per_page=100");
  var edits=edits(comments);
  return new HistoricalDecisionInputs.Capture(proposal.data(),events.data(),comments.data(),
    proposal.complete()&&events.complete()&&comments.complete()&&CommentEditHistory.retrieved(edits),edits);
 }
 /** Capture seam bound to this collector; one reason-carrying skip per unavailable proposal. */
 public HistoricalDecisionInputs.Source historicalSource(){return this::historicalCapture;}
  HistoricalDecisionInputs.Source openingSource(){return number->{
   var proposal=object("/pulls/"+positive(number));
   if(!proposal.complete())throw new IOException("opening metadata "+proposal.status());
   var events=array("/issues/"+number+"/events?per_page=100");
   if(!events.complete())throw new IOException("opening events "+events.status());
   var comments=array("/issues/"+number+"/comments?per_page=100");
   if(!comments.complete())throw new IOException("opening comments "+comments.status());
   var edits=edits(comments);
   if(CommentEditHistory.failed(edits))throw new IOException("opening comment edit history unavailable");
   return new HistoricalDecisionInputs.Capture(proposal.data(),events.data(),comments.data(),true,edits);
  };}
 public Set<Long> observedSourceIds(long number)throws IOException {
  var comments=array("/issues/"+positive(number)+"/comments?per_page=100");if(!comments.complete())throw new IOException("amendment source comments incomplete");var ids=new HashSet<Long>();for(var c:comments.data())if(commentSource(c,number)&&time(c,"created_at").equals(time(c,"updated_at"))&&c.path("body").asText().matches("(?s).*\\bamends:[1-9][0-9]*\\b.*"))ids.add(c.path("id").asLong());return Set.copyOf(ids);
 }
 /**
  * An amendment capability. The historical champion exemption NEVER applies here.
  *
  * <p>The historical policy is grant-only: a replayed decision concerns a Foundation grant
  * proposal, and the Daml opening gate refuses any other agenda. An amendment opens through
  * {@code ProposeAmendment}, not the historical branch, so a capability minted under the exemption
  * must not reach it: the amendment path binds and enqueues directly and never passes the
  * historical-only guard the ordinary proposal loop applies. Such a capability is therefore refused
  * here, and the exemption is withdrawn so nothing downstream can act on it.
  */
 public Optional<Ready> readyAmendment(VerifiedAmendment amendment,Instant asOf)throws IOException {
  if(openingMatrixRequired) {
   withdrawHistorical(amendment.amending());
   var selection=OpeningPolicySelection.classify(amendment.amending(),historicalCapture(amendment.amending()));
   if(selection.route()!=OpeningPolicySelection.Route.BALLOT)return Optional.empty();
  }
  var ready=readyProposal(amendment.amending(),asOf);if(ready.isEmpty())return ready;
  if(ready.get().historicalOnly()) {
   // Unchampioned and only admissible as a replay, which an amendment can never be. Refuse rather
   // than hand back a capability the amendment path would open as an ordinary ballot round.
   lastProposalBatches.remove(amendment.amending());
   withdrawHistorical(amendment.amending());
   proposalRejections.put(amendment.amending(),"no_champion");
   return Optional.empty();
  }
  var pin=json.readTree(ready.get().pinJson());var files=new ArrayList<SourceEvidence.FilePin>();for(var f:pin.get(1))files.add(new SourceEvidence.FilePin(f.get(0).asText(),f.get(1).asText(),f.get(2).asText(),f.get(3).asText()));
  if(!VerifiedAmendment.pin(new SourceEvidence.Proposal(amendment.amending(),pin.get(0).asText(),files,true,"ready")).equals(amendment.amendingPin()))throw new IOException("amendment current pin changed");
  ready.get().amendment=amendment;return ready;
 }
 /**
  * Proposal numbers exempt from the champion requirement because they were SELECTED as historical
  * before this gate runs. Empty by default, so an unconfigured deployment keeps the champion rule
  * for every proposal and the ordinary ballot path is byte-identical.
  *
  * <p>The exemption covers the champion/assignee requirement ONLY. It is not a membership right, it
  * grants no vote, and it leaves the primary-rights checks and the milestone parent gate untouched.
  */
 private final Map<Long,OpeningPolicySelection.Proof> historicalExemptions=new HashMap<>();
 /**
  * Grants the exemption for one proposal, bound to the PROOF the selection was made from.
  *
  * <p>Deliberately not a boolean. A per-number flag would survive a cycle whose collection or
  * opening failed and would then exempt a proposal whose evidence has since changed, which is the
  * stale-exemption defect. The proof is re-checked against the final capture, and
  * {@link #withdrawHistorical} clears it the moment the proposal classifies ordinary, incomplete or
  * unavailable, so a retry is only honoured for the SAME still-valid evidence identity.
  */
 public void exemptHistorical(long number,OpeningPolicySelection.Proof proof) {
  if(number>0&&proof!=null&&proof.number()==number)historicalExemptions.put(number,proof);
 }
 /** Revokes any exemption for this proposal. Called on every non-historical outcome. */
 public void withdrawHistorical(long number){historicalExemptions.remove(number);}
 /** The proof this proposal is currently exempt under, or null when it is not exempt. */
 OpeningPolicySelection.Proof historicalExemption(long number){return historicalExemptions.get(number);}
 /** True when this proposal currently holds an evidence-bound exemption; false by default. */
 boolean historicallyExempt(long number){return historicalExemptions.containsKey(number);}
 /**
  * The uncached {@code fresh()} proposal capture each collection pinned, by number.
  *
  * <p>This is snapshot B: the document the executable pin was actually built from. It is retained
  * so the bound-snapshot eligibility re-check classifies exactly those bytes instead of re-reading
  * the cached body, which would be snapshot A and would reopen the ABA hole.
  */
 private final Map<Long,Capture> lastBoundProposal=new HashMap<>();
  private boolean openingMatrixRequired;
  void requireOpeningMatrix(){openingMatrixRequired=true;}
 private final Map<Long,Batch> lastProposalBatches=new HashMap<>();
 private final Map<Long,String> proposalRejections=new HashMap<>();
 String proposalRejection(long number){return proposalRejections.getOrDefault(number,"no_complete_ready_pin");}
 public Batch lastProposalBatch(long number){return lastProposalBatches.get(number);}
 public Optional<Ready> readyProposal(long number,Instant asOf)throws IOException {
  proposalRejections.remove(number);
  // CHAMPION SHORT-CIRCUIT, before the rest of the collection.
  //
  // A proposal opens a vote round only if it has a champion: at least one GitHub assignee. The
  // assignees are already in the FIRST /pulls/<n> response, so an unchampioned proposal is refused
  // here before files/tree capture. Scheduler route selection separately reads comments/events; a full collection makes
  // (/pulls/<n>, /pulls/<n>/files, /git/trees/<head>, and the uncached fresh() re-read).
  //
  // Stopping here also means NO evidence batch is produced for this number, so nothing is retained
  // for it. That matters: the evidence manifest hashes asOf and retrievedAt, so under a real clock
  // every recollection would write a new evidence-<hash>.json, and SourceOpenerQueue.retainEvidence
  // refuses at 1000 files. Retaining evidence for a source that is re-read every cycle and never
  // opens would therefore fill the journal and then fail EVERY cycle, championed sources included.
  //
  // TRADE-OFF, deliberate: the more specific reason no longer wins for an unchampioned proposal.
  // An unchampioned PR that ALSO has an unsafe pin path reports no_champion, not unsafe_pin_path,
  // because the gate now runs before the files are fetched. Nobody has picked the proposal up, so
  // the pin problem is not yet actionable; it is reported as soon as the PR gains a champion.
  var first=object("/pulls/"+positive(number));
  // An INCOMPLETE first capture proves nothing about assignees. A 5xx, a rate-limit backoff or a
  // partial read all yield an empty or truncated body, and counting zero champions on that would
  // report a transport failure as "nobody has picked this up", which is a different and misleading
  // fact. Fall through to the full collection instead: it records the batch with its gaps, so the
  // source is reported with the existing incomplete-capture reason (no_complete_ready_pin) and the
  // cycle is correctly NOT complete for the manifest watermark.
  // HISTORICAL EXEMPTION, grant-only and historical-only. A merged proposal with proven absence
  // opening needs no assignee; the decision cutoff is not consulted. Requiring a champion makes the
  // historical route unopenable. Eligibility is decided by the exemption supplied to this collector,
  // which is grounded in the opening matrix and settled BEFORE this gate; an ordinary
  // proposal is unaffected and still needs its champion.
  if(first.complete()&&champions(first.data())<1&&!historicallyExempt(number)) {
   // No batch is recorded for this number, so the caller retains NOTHING for it. Any batch from an
   // earlier cycle is dropped too, so a stale one cannot be re-retained every cycle.
   lastProposalBatches.remove(number);
   proposalRejections.put(number,"no_champion");return Optional.empty();
  }
  // The first response is handed on, so a championed proposal is NOT fetched twice: the full
  // collection reuses it and the request count for a championed source is unchanged.
  var batch=proposal(number,asOf,first);lastProposalBatches.put(number,batch);if(!batch.gaps().isEmpty()||batch.entries().size()!=1)return Optional.empty();
   // PROPOSAL CHANGE GATE, for the ballot and the historical route alike, on the files list this
   // collection already fetched. Only a complete, well-formed list may exclude; anything else
   // keeps the existing incomplete-pin refusal.

  var entry=batch.entries().getFirst();
  for(var f:entry.payload().get("files")instanceof List<?> l?l:List.of())
   if(f instanceof List<?> row&&row.size()==4&&(!SourceEvidence.safePinPath(String.valueOf(row.get(0)))
    ||(!String.valueOf(row.get(3)).isEmpty()&&!SourceEvidence.safePinPath(String.valueOf(row.get(3)))))){
    proposalRejections.put(number,"unsafe_pin_path");return Optional.empty();}
   var change="partial_files".equals(entry.payload().get("pin_status"))?null:proposalChange(entry.payload().get("files"));
   if(change==null)return Optional.empty();
   if(!change){proposalRejections.put(number,"not_a_proposal_change");return Optional.empty();}
  if(!Boolean.TRUE.equals(entry.payload().get("eligible"))||!"ready".equals(entry.payload().get("pin_status")))return Optional.empty();
  String pin;try{pin=json.writeValueAsString(List.of(entry.payload().get("head"),entry.payload().get("files")));}catch(Exception invalid){throw new IOException("invalid ready proposal pin");}
  if(pin.length()>131072){proposalRejections.put(number,"pin_too_large");return Optional.empty();}
  // CHAMPION RE-CHECK on the snapshot the round would actually bind, with the same exemption.
  //
  // The short-circuit above judged the FIRST response; the pin is built from the uncached fresh()
  // re-read. If the assignee was removed in between, the snapshot that would be bound has no
  // champion, so the safe behaviour is to refuse: never open a round for a proposal that is
  // unchampioned at the moment its evidence was pinned. The reverse race is harmless, because a
  // proposal that gains an assignee simply opens on a later cycle.
  //
  // This costs no request: the count comes from the fresh() response the pin was built from.
  boolean championed=entry.payload().get("champions") instanceof Integer champions&&champions>=1;
  if(!championed&&!historicallyExempt(number)) {
   proposalRejections.put(number,"no_champion");return Optional.empty();
  }
  // THE BOUND SNAPSHOT'S OWN ELIGIBILITY, re-decided here and carried on the capability.
  //
  // The exemption that let an unchampioned proposal through was granted from an EARLIER capture.
  // The pin above is built from the uncached re-read, so this is the only place that holds the
  // snapshot the round will actually bind. Eligibility is therefore re-established against THIS
  // snapshot, from the same fetched content plus a coherent fresh events/comments read, and the
  // verdict is stamped onto the Ready. A caller can then never reuse an exemption-minted
  // capability as an ordinary one: an unchampioned Ready carries historical=true or it does not
  // exist. No third capture is taken by the caller; a championed
  // proposal without historical intent follows its own ballot-route re-check.
  String round=entry.roundId();var votes=List.<OpeningPolicySelection.GitVoteInterval>of();
  if(!historicallyExempt(number)&&openingMatrixRequired) {
    var boundProposal=lastBoundProposal.get(number);
    var events=array("/issues/"+number+"/events?per_page=100");
    var comments=array("/issues/"+number+"/comments?per_page=100");
    var boundEdits=edits(comments);
    var route=OpeningPolicySelection.classify(number,new HistoricalDecisionInputs.Capture(
      boundProposal.data(),events.data(),comments.data(),boundProposal.complete()&&events.complete()&&comments.complete()&&CommentEditHistory.retrieved(boundEdits),boundEdits));
    if(route.route()!=OpeningPolicySelection.Route.BALLOT) {
     proposalRejections.put(number,"historical_evidence_changed");return Optional.empty();
    }
    votes=route.eligible();
    if(route.intervals().size()>1)round=revoteRound(number,route.intervals().getLast().creationId());
   }
   var capability=new Ready(number,round,String.valueOf(entry.payload().get("head")),pin,
    String.valueOf(entry.payload().get("body_digest")),entry.at());
  capability.championed=championed;capability.votes=votes;
  if(historicallyExempt(number)) {
   // Revalidate the selected historical route even when the source has a champion.
   var bound=boundHistoricalProof(number,entry,asOf,lastBoundProposal.get(number));
   if(bound==null) {
    // The bound snapshot does not support a replay: refuse the capability outright rather than
    // handing back one the caller might open as an ordinary round without a champion.
    lastProposalBatches.remove(number);
    withdrawHistorical(number);
    // The real taxonomy reason, so the batch reports a reasoned withhold (SKIPPED, exit unchanged)
    // rather than an invented key that would fall back to NO_COMPLETE_READY_PIN.
    proposalRejections.put(number,IntakeBatchOutcome.SkipReason.HISTORICAL_EVIDENCE_CHANGED.key());
    return Optional.empty();
   }
   capability.historicalProof=bound;
  }
  return Optional.of(capability);
 }
 /**
  * Historical eligibility of the snapshot a capability actually pins, or null when unsupported.
  *
  * <p>This is the ABA close. The exemption was granted from an initial capture (A); the pin is
  * built from the uncached re-read (B); a later independent capture (C) can equal A while B differs
  * from both. Classifying C therefore proves nothing about B. Here the proposal document is the
  * EXACT one the executable pin was derived from, so the identity in the returned proof is B's own.
  *
  * <p>The events and comments are read fresh and must be coherent with that proposal: they can
  * change while the pull request itself is untouched, which is precisely how a trusted GitVote
  * closure or a reopen arrives. Any incoherence, any incomplete read and any classifier skip yields
  * null, which the caller turns into a refused capability rather than an ordinary opening.
  *
  * <p>The head is re-confirmed against the pinned head: if the collector's own re-read has moved on,
  * the identity is no longer the one being bound and the capability is refused.
  */
 private OpeningPolicySelection.Proof boundHistoricalProof(long number,
   SourceEvidence.Entry entry,Instant asOf,Capture boundProposal) {
  try {
   // The proposal document is the EXACT one the executable pin was derived from: the uncached
   // fresh() re-read captured during this collection, handed in by the caller. It is never
   // re-fetched here, because `object()` serves the CACHED body, which is snapshot A; classifying
   // that would reintroduce the ABA hole this method exists to close.
   if(boundProposal==null||!boundProposal.complete())return null;
   String pinnedHead=String.valueOf(entry.payload().get("head"));
   if(!pinnedHead.equals(boundProposal.data().path("head").path("sha").asText()))return null;
   var bound=boundProposal;
   var events=array("/issues/"+number+"/events?per_page=100");
   var comments=array("/issues/"+number+"/comments?per_page=100");
   if(!events.complete()||!comments.complete())return null;
   var edits=edits(comments);
   if(!CommentEditHistory.retrieved(edits))return null;
   var capture=new HistoricalDecisionInputs.Capture(bound.data(),events.data(),comments.data(),true,edits);
   // Preserve the scheduler's optional filter on the final evidence-bound re-check.
   var selection=new OpeningPolicySelection(ignored->capture,historicalAllowlist);
   var decided=selection.select(number);
   if(decided.route()!=OpeningPolicySelection.Route.HISTORICAL)return null;
   return decided.proof();
  }catch(IOException|RuntimeException unavailable){return null;}
 }
 /**
  * The externally approved opening allowlist used by the bound-snapshot re-check. Empty by
  * default, so an unconfigured or unapproved deployment treats every proposal as ordinary.
  */
 private Set<Long> historicalAllowlist=Set.of();
 /** Installs the approved allowlist; it is never derived, widened or inferred here. */
 public void historicalAllowlist(Set<Long> approved){
  this.historicalAllowlist=approved==null?null:Set.copyOf(approved);
 }
 private static final Set<String> FILE_STATUSES=Set.of("added","removed","modified","renamed","copied","changed","unchanged");
 /** Returns null for malformed evidence, never a definitive exclusion. */
 static Boolean proposalChange(Object files) {
  if(!(files instanceof List<?> rows))return null;
  boolean change=false;
  for(var f:rows) {
   if(!(f instanceof List<?> row)||row.size()!=4||!(row.get(0)instanceof String path)||!(row.get(1)instanceof String status)
     ||path.isEmpty()||!FILE_STATUSES.contains(status)||!(row.get(2)instanceof String blob)||!blob.matches("[0-9a-f]{40}")
      ||!(row.get(3)instanceof String previous)||(status.equals("renamed")&&previous.isEmpty())
      ||(!previous.isEmpty()&&!SourceEvidence.safePinPath(previous)))return null;
   String base=path.substring(path.lastIndexOf('/')+1).toLowerCase(Locale.ROOT);
   // Modified includes amendments. Renamed never counts, even with content changes. Copied and
   // changed do not establish the explicitly required added or modified proposal text.
   change|=(status.equals("added")||status.equals("modified"))&&(path.startsWith("proposals/")||path.startsWith("rfps/"))
     &&base.endsWith(".md")&&!base.contains("template");
  }
  return change;
 }
 public static final String REPO="canton-foundation/canton-dev-fund";
 private static final String ROOT="https://api.github.com/repos/"+REPO;
 private final SourceEvidenceFetch fetch;
 private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
 public record Capture(JsonNode data,Instant retrievedAt,boolean complete,String status) {}
 public record Batch(List<SourceEvidence.Entry> entries,List<String> gaps,Instant replayAsOf,Instant retrievedAt) {
  public Batch {entries=List.copyOf(entries);gaps=List.copyOf(gaps);}
  public byte[] manifest(){return SourceEvidence.manifest(replayAsOf,retrievedAt,entries);}
 }
 public SourceEvidenceCollector(SourceEvidenceFetch fetch){this.fetch=Objects.requireNonNull(fetch);}
 boolean requestsAvailable(){return fetch.requestsAvailable();}
 /** Runtime credential provisioning is explicit and uses the existing file-backed helper. */
 public static SourceEvidenceCollector configured(Map<String,String> env,Clock clock)throws IOException {
  // Production enables the bounded Retry-After retry: a GitHub secondary rate limit names an
  // authoritative short wait, and abandoning the whole collection instead of waiting it out cost a
  // cycle for no reason. The wait uses the real-clock pause below; tests inject their own.
  var github=IntakeGitHub.configured(env);
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch(github.evidenceTransport(),clock,
    reset->{
     while(clock.instant().isBefore(reset))try{Thread.sleep(Math.min(1000,Math.max(1,java.time.Duration.between(clock.instant(),reset).toMillis())));}
     catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("evidence retry wait interrupted",interrupted);}
    },System.out::println,true));
  collector.editHistory(new CommentEditHistory(github.graphqlTransport()));
  return collector;
 }
 private CommentEditHistory editHistory=new CommentEditHistory(null);
 void editHistory(CommentEditHistory history){editHistory=Objects.requireNonNull(history);}
 private JsonNode edits(Capture comments){return comments.complete()?editHistory.capture(comments.data()):json.createObjectNode();}
 private Capture object(String path)throws IOException {
  var pages=fetch.pages(ROOT+path,1,1,Duration.ofSeconds(10));
  if(pages.pages().isEmpty())return new Capture(json.nullNode(),Instant.EPOCH,false,pages.status());
  var p=pages.pages().getFirst();return new Capture(json.readTree(p.body()),p.retrievedAt(),pages.status().equals("complete"),pages.status());
 }
 private Capture array(String path)throws IOException {
  var pages=fetch.pages(ROOT+path,20,20,Duration.ofSeconds(60));var rows=json.createArrayNode();Instant retrieved=Instant.EPOCH;
  for(var p:pages.pages()){if(!java.net.URI.create(p.source()).getPath().equals(java.net.URI.create(ROOT+path).getPath()))throw new IOException("evidence pagination changed endpoint");var data=json.readTree(p.body());if(!data.isArray())throw new IOException("invalid evidence array");data.forEach(rows::add);retrieved=p.retrievedAt();}
  return new Capture(rows,retrieved,pages.status().equals("complete"),pages.status());
 }
 public Batch proposal(long number,Instant asOf)throws IOException {
  return proposal(number,asOf,null);
 }
 /**
  * Collects a proposal, optionally reusing a {@code /pulls/<n>} response the caller already has.
  *
  * <p>{@code prefetched} exists so the champion short-circuit in {@link #readyProposal} can decide
  * from the first response without making a championed proposal pay for a second one. When it is
  * null the method fetches the metadata itself, which is the original behaviour.
  */
 Batch proposal(long number,Instant asOf,Capture prefetched)throws IOException {
  var metadata=prefetched!=null?prefetched:object("/pulls/"+positive(number));var files=array("/pulls/"+number+"/files?per_page=100");
  String head=metadata.data().path("head").path("sha").asText();
  Capture tree=head.matches("[0-9a-f]{40}")?object("/git/trees/"+head+"?recursive=1"):new Capture(json.nullNode(),Instant.EPOCH,false,"missing_head");
  var reread=fetch.fresh(ROOT+"/pulls/"+number);
  var current=json.readTree(reread.body());
  if(!head.equals(current.path("head").path("sha").asText())) {
    lastBoundProposal.put(number,new Capture(current,reread.retrievedAt(),false,"head_changed"));
    return proposal(number,asOf,new Capture(current,reread.retrievedAt(),false,"head_changed"),new Capture(files.data(),files.retrievedAt(),false,"head_changed"),tree);
  }
  // Retained as the BOUND snapshot: the pin below is derived from exactly this document.
  var confirmed=new Capture(current,reread.retrievedAt(),metadata.complete(),"uncached_head_confirmed");
  lastBoundProposal.put(number,confirmed);
  return proposal(number,asOf,confirmed,files,tree);
 }
 /** Trusted offline Capture seam; caller establishes capture provenance/completeness.
  * Failed/partial inputs are nonauthoritative and cannot produce ready pins. */
 public Batch proposal(long number,Instant asOf,Capture metadata,Capture files,Capture tree) {
  var gaps=new ArrayList<String>();var rows=new ArrayList<SourceEvidence.Entry>();
  String head=metadata.data().path("head").path("sha").asText();var membership=new TreeMap<String,String>();
  boolean complete=metadata.complete()&&files.complete()&&tree.complete()&&!tree.data().path("truncated").asBoolean(true);
  for(var node:tree.data().path("tree"))if(node.path("type").asText().equals("blob"))membership.put(node.path("path").asText(),node.path("sha").asText());
  var proposal=SourceEvidence.proposal(number,head,files.data(),membership,complete);
  if(!complete)gaps.add("incomplete metadata/files/head tree; no executable pin");
   boolean validFiles=files.data().isArray();
   var paths=new HashSet<String>();
   for(var file:files.data()) {
    validFiles&=file.isObject()&&file.path("filename").isTextual()&&!file.path("filename").asText().isEmpty()
      &&paths.add(file.path("filename").asText())&&file.path("status").isTextual()&&FILE_STATUSES.contains(file.path("status").asText())
       &&file.path("sha").isTextual()&&file.path("sha").asText().matches("[0-9a-f]{40}")
       &&(file.path("previous_filename").isMissingNode()||file.path("previous_filename").isTextual())
       &&(!file.path("status").asText().equals("renamed")||!file.path("previous_filename").asText("").isEmpty());
   }
   if(!validFiles)gaps.add("malformed files evidence; no executable pin");
  Instant at=time(metadata.data(),"created_at");
  if(!at.isAfter(asOf)) {
   var payload=new TreeMap<String,Object>();payload.put("body_digest",SourceObservation.hash(metadata.data().path("body").asText("")));payload.put("eligible",proposal.eligible());payload.put("pin_status",proposal.status());payload.put("head",head);
   payload.put("files",proposal.files().stream().map(f->List.of(f.path(),f.status(),f.blob(),f.previousPath())).toList());
   // CHAMPION: the assignee count on the snapshot this pin is built from, which is the uncached
    // fresh() re-read. readyProposal already refused an unchampioned proposal from the FIRST
    // response, so this value exists to re-check the bound snapshot and catch an assignee removed
    // in between. Only the COUNT is kept: a login is personal data that would otherwise reach the
    // durable evidence manifest, and the rule needs nothing beyond "has at least one assignee".
    payload.put("champions",champions(metadata.data()));
    payload.put("vote_result","unresolved");payload.put("amendment","unproven");
   payload.put("provider_state",metadata.data().path("state").asText());payload.put("merged_is_vote",false);
   payload.put("source_retrievals",List.of(List.of("metadata",metadata.retrievedAt().toString(),metadata.status()),List.of("files",files.retrievedAt().toString(),files.status()),List.of("tree",tree.retrievedAt().toString(),tree.status())));
   rows.add(new SourceEvidence.Entry(at,"proposal",REPO,number,number,REPO+"/pull/"+number,"",payload));
  }
  return new Batch(rows,gaps,asOf,max(metadata.retrievedAt(),files.retrievedAt(),tree.retrievedAt()));
 }
 public Batch milestone(long number,Instant asOf)throws IOException {
  var issue=object("/issues/"+positive(number));var comments=array("/issues/"+number+"/comments?per_page=100");var events=array("/issues/"+number+"/events?per_page=100");
  return milestone(number,asOf,issue,comments,events,Map.of(),Map.of());
 }
 public Batch milestone(long number,Instant asOf,Capture issue,Capture comments,Capture events,
       Map<String,SourceEvidence.CommitProof> commits,Map<String,SourceEvidence.CommitProof> historicalBranches) {
  var gaps=new ArrayList<String>();var rows=new ArrayList<SourceEvidence.Entry>();var parsed=new ArrayList<SourceEvidence.Comment>();
  var byId=new HashMap<Long,JsonNode>();
  for(var c:comments.data()) {long id=c.path("id").asLong();if(id<=0||byId.put(id,c)!=null)throw new IllegalArgumentException("duplicate/invalid evidence source ID");
   if(!commentSource(c,number)) {gaps.add("foreign or malformed comment source");continue;}
   parsed.add(new SourceEvidence.Comment(id,c.path("body").asText(),time(c,"created_at"),time(c,"updated_at"),false));}
  var labels=new ArrayList<SourceEvidence.LabelEvent>();for(var e:events.data())if(e.path("event").asText().equals("labeled"))labels.add(new SourceEvidence.LabelEvent(e.path("id").asLong(),e.path("label").path("name").asText(),time(e,"created_at")));
  boolean complete=issue.complete()&&comments.complete()&&events.complete();
  if(!complete)gaps.add("partial issue/comments/events; trigger enumeration incomplete");
  if(!issue.data().isObject()||!issue.data().path("body").isTextual()||!comments.data().isArray())return new Batch(List.of(),gaps,asOf,max(issue.retrievedAt(),comments.retrievedAt(),events.retrievedAt()));
  var triggers=SourceEvidence.milestoneTriggers(REPO,number,issue.data().path("body").asText(),time(issue.data(),"updated_at"),parsed,labels,asOf);
  for(var trigger:triggers) {
   var payload=new TreeMap<String,Object>();payload.put("trigger_status",trigger.status());payload.put("enumeration_complete",complete);
   payload.put("issue_digest",trigger.bodyDigest());payload.put("source_comment_id",trigger.id());
    payload.put("opening_policy","recognized-milestone-comment/v1");
    payload.put("opening_delivery_enrichment","not_requested_by_opener");
    payload.put("opening_basis","current_comment_observation");
    payload.put("opening_observed_issue_digest",SourceObservation.hash(issue.data().path("body").asText()));
   var delivery=complete?SourceEvidence.delivery(trigger,parsed,commits,historicalBranches)
     :new SourceEvidence.Delivery("",trigger.bodyDigest(),"blocked_pin","incomplete issue/comments/events capture");
   payload.put("pin_status",delivery.status());payload.put("delivery_commit",delivery.commit());payload.put("pin_reason",delivery.reason());
   JsonNode command=byId.get(trigger.id());boolean editedCommand=command!=null&&!time(command,"created_at").equals(time(command,"updated_at"));
   payload.put("command_uncertainty",editedCommand?"edited_command_history_unknown":"observed_command_not_authorized");
   payload.put("body_uncertainty",trigger.bodyDigest().isEmpty()?"historical_body_unknown":"observed_body");
   payload.put("author_login",command==null?"":command.path("user").path("login").asText());payload.put("author_authorized",false);
   payload.put("source_retrievals",List.of(List.of("issue",issue.retrievedAt().toString(),issue.status()),List.of("comments",comments.retrievedAt().toString(),comments.status()),List.of("events",events.retrievedAt().toString(),events.status())));
   var result=editedCommand?unresolved():trustedResult(trigger,triggers,byId,asOf,comments.complete());
   payload.put("result_uncertainty",editedCommand?"edited_trigger_unknown":"interval_inferred_not_explicit_link");
   payload.put("result",List.of(result.status(),result.favor(),result.against(),result.abstain(),result.notVoted(),result.percent(),result.at().toString(),result.sourceId()));
   rows.add(new SourceEvidence.Entry(trigger.at(),trigger.type(),REPO,number,trigger.id(),trigger.roundId(),"",payload));
  }
  return new Batch(rows,gaps,asOf,max(issue.retrievedAt(),comments.retrievedAt(),events.retrievedAt()));
 }
 private static boolean commentSource(JsonNode c,long number) {
  return c.path("issue_url").asText().equals(ROOT+"/issues/"+number)
    && c.path("html_url").asText().equals("https://github.com/"+REPO+"/issues/"+number+"#issuecomment-"+c.path("id").asLong());
 }
 private static boolean trustedBot(JsonNode c) {
  // GitVote app identity, not body text or human-chosen display name.
  return c.path("user").path("type").asText().equals("Bot") && c.path("user").path("login").asText().equals("git-vote[bot]")
   && c.path("user").path("id").asLong()==106591916L;
 }
 private static SourceEvidence.Result unresolved(){return new SourceEvidence.Result("unresolved",0,0,0,0,"",Instant.EPOCH,0);}
 private static SourceEvidence.Result trustedResult(SourceEvidence.Trigger trigger,List<SourceEvidence.Trigger> triggers,Map<Long,JsonNode> comments,Instant asOf,boolean complete) {
  if(!complete)return unresolved();
  JsonNode command=comments.get(trigger.id());
  if(command!=null&&!time(command,"created_at").equals(time(command,"updated_at")))return unresolved();
  if(comments.values().stream().anyMatch(c->!time(c,"created_at").isAfter(asOf)&&!time(c,"created_at").equals(time(c,"updated_at"))
      &&Math.abs(Duration.between(trigger.at(),time(c,"created_at")).getSeconds())<=300))return unresolved();
  Instant next=triggers.stream().filter(t->t.at().isAfter(trigger.at())).map(SourceEvidence.Trigger::at).min(Comparator.naturalOrder()).orElse(Instant.MAX);
  var interval=comments.values().stream().filter(c->trustedBot(c)&&!time(c,"created_at").isBefore(trigger.at())&&time(c,"created_at").isBefore(next)&&!time(c,"created_at").isAfter(asOf))
   .sorted(Comparator.comparing((JsonNode c)->time(c,"created_at")).thenComparingLong(c->c.path("id").asLong())).toList();
  var created=interval.stream().filter(c->c.path("body").asText().startsWith("## Vote created")
    && c.path("body").asText().contains("(#"+trigger.number()+")")).toList();
  if(created.size()!=1 || !time(created.getFirst(),"created_at").equals(time(created.getFirst(),"updated_at")))return unresolved();
  // A unique, immediately following app creation anchors the interval. Long gaps or
  // concurrent commands are ambiguous; never associate solely by result title.
  if(Duration.between(trigger.at(),time(created.getFirst(),"created_at")).compareTo(Duration.ofMinutes(5))>0)return unresolved();
  if(triggers.stream().anyMatch(t->t.id()!=trigger.id()&&t.at().equals(trigger.at())))return unresolved();
  var closes=interval.stream().filter(c->c.path("body").asText().startsWith("## Vote closed")).toList();
  if(closes.isEmpty())return new SourceEvidence.Result("open",0,0,0,0,"",time(created.getFirst(),"created_at"),created.getFirst().path("id").asLong());
  if(closes.size()!=1 || !time(closes.getFirst(),"created_at").equals(time(closes.getFirst(),"updated_at")))return unresolved();
  var close=closes.getFirst();String body=close.path("body").asText();
  var counts=Pattern.compile("(?m)^\\|\\s*(\\d+)\\s*\\|\\s*(\\d+)\\s*\\|\\s*(\\d+)\\s*\\|\\s*(\\d+)\\s*\\|\\s*$").matcher(body);
  var percent=Pattern.compile("In favor: `([0-9.]+)%`").matcher(body);
  if(!counts.find()||!percent.find())return unresolved();
  String status=body.contains("**passed**")?"passed":body.toLowerCase(Locale.ROOT).contains("not pass")||body.contains("**failed**")?"failed":"unresolved";
  try{return SourceEvidence.correlate(trigger.id(),List.of(new SourceEvidence.ResultEvidence(trigger.id(),new SourceEvidence.Result(status,Long.parseLong(counts.group(1)),Long.parseLong(counts.group(2)),Long.parseLong(counts.group(3)),Long.parseLong(counts.group(4)),percent.group(1),time(close,"created_at"),close.path("id").asLong()))));}
  catch(RuntimeException malformed){return unresolved();}
 }
 /** Trusted-input legacy test value only; runtime amendment output requires VerifiedAmendment. */
 record Amendment(long proposal,long original,String manifestDigest,long evidenceId,String declaration) {}
 public static SourceEvidence.Entry amendmentEntry(VerifiedAmendment verified,Instant at) {
  return new SourceEvidence.Entry(at,"proposal",verified.repo(),verified.amending(),verified.evidenceId(),verified.repo()+"/pull/"+verified.amending(),"",
   Map.of("amends_original",verified.original(),"original_pin",verified.originalPin(),"amending_pin",verified.amendingPin(),"source_id",verified.evidenceId()));
 }
 static SourceEvidence.Entry amendmentEntry(Amendment amendment,Map<Long,SourceEvidence.Proposal> proposals,byte[] checkedManifest,Instant at) {
  if(!amendment(amendment,proposals,checkedManifest))throw new IllegalArgumentException("unverified amendment manifest");
  return new SourceEvidence.Entry(at,"proposal",REPO,amendment.proposal(),amendment.evidenceId(),REPO+"/pull/"+amendment.proposal(),"",
    Map.of("amends_original",amendment.original(),"checked_manifest_sha256",amendment.manifestDigest(),"source_id",amendment.evidenceId()));
 }
 static boolean amendment(Amendment a,Map<Long,SourceEvidence.Proposal> proposals,byte[] checkedManifest) {
  return a.proposal()>0&&a.original()>0&&a.proposal()!=a.original()&&a.evidenceId()>0&&a.declaration().equals("amends:"+a.original())
   &&proposals.containsKey(a.proposal())&&proposals.containsKey(a.original())&&proposals.get(a.proposal()).eligible()&&proposals.get(a.original()).eligible()
   &&a.manifestDigest().equals(SourceEvidence.digest(checkedManifest));
 }
 public static List<SourceEvidence.Entry> appendCorrection(List<SourceEvidence.Entry> prior,SourceEvidence.Entry correction,String expectedPreviousDigest) {
  if(!correction.type().equals("correction")||!correction.supersedes().equals(expectedPreviousDigest)||!expectedPreviousDigest.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("invalid correction identity");
  var previous=prior.stream().filter(e->e.roundId().equals(correction.roundId())).max(Comparator.comparing(SourceEvidence.Entry::at).thenComparingLong(SourceEvidence.Entry::numericId)).orElseThrow();
  String actual=entryDigest(previous);
  if(!actual.equals(expectedPreviousDigest))throw new IllegalArgumentException("correction supersedes digest mismatch");
  if(prior.stream().anyMatch(e->e.type().equals("correction")&&e.supersedes().equals(expectedPreviousDigest)))throw new IllegalArgumentException("correction fork");
  if(!previous.repo().equals(correction.repo())||previous.number()!=correction.number()||correction.at().isBefore(previous.at()))throw new IllegalArgumentException("correction changes round identity");
  var out=new ArrayList<>(prior);out.add(correction);return List.copyOf(out);
 }
 public static String entryDigest(SourceEvidence.Entry entry) {return SourceEvidence.digest(SourceEvidence.manifest(Instant.EPOCH,Instant.EPOCH,List.of(entry)));}
 /**
  * Number of champions a pull-request response declares: its GitHub ASSIGNEES.
  *
  * <p>Counted from {@code assignees} when GitHub supplies that array, which it does for the
  * {@code /pulls/<n>} response, and otherwise from the legacy single {@code assignee} object. Only
  * entries that actually identify a user are counted, so a malformed or null element is not a
  * champion. A missing field means zero champions, never "unknown": an unassigned proposal is
  * exactly the case the gate must refuse, so absence must read as absence.
  */
 static int champions(JsonNode pull) {
  if(pull==null)return 0;
  var assignees=pull.path("assignees");
  if(assignees.isArray()) {
   int count=0;
   for(var assignee:assignees)if(assignee.isObject()&&assignee.path("login").isTextual()
     &&!assignee.path("login").asText().isBlank())count++;
   return count;
  }
  var single=pull.path("assignee");
  return single.isObject()&&single.path("login").isTextual()&&!single.path("login").asText().isBlank()?1:0;
 }
 private static long positive(long n){if(n<1)throw new IllegalArgumentException("invalid source number");return n;}
 private static Instant time(JsonNode n,String field){try{return Instant.parse(n.path(field).asText());}catch(RuntimeException bad){throw new IllegalArgumentException("missing evidence timestamp");}}
 private static Instant max(Instant... times){return Arrays.stream(times).max(Comparator.naturalOrder()).orElse(Instant.EPOCH);}
}
