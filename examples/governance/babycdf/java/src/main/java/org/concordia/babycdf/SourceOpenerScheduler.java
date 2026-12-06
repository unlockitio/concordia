// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import java.time.*;import java.util.*;import java.io.IOException;
/** Bounded continuous inventory scheduler, separate from ballots/reviewer/journey. */
public final class SourceOpenerScheduler {
 private final SourceEvidenceCollector collector;private final SourceOpenerLedger ledger;private final SourceOpenerQueue queue;private final Clock clock;
 public enum Scope { GENERIC,STATIC_DEMO }
 private final Scope scope;
 private java.util.function.Consumer<String> log=System.out::println;
 SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,java.util.function.Consumer<String> log){this(collector,ledger,queue,clock);this.log=Objects.requireNonNull(log);}
 /** accepted when this cycle admitted the round, already_known when an identical row existed. */
 private enum Admission { accepted,already_known,conflict,invalid_pin_schema }
 private Admission enqueueObserved(SourceEvidenceCollector.Ready ready,SourceOpenerQueue.Binding binding)throws IOException {
  boolean known=queue.snapshot().stream().anyMatch(row->row.binding().roundId().equals(binding.roundId()));
  try{queue.enqueue(ready,binding);return known?Admission.already_known:Admission.accepted;}
  catch(SourceOpenerQueue.RoundEvidenceConflict conflict){log.accept("[Intake] skipped round="+binding.roundId()+" subject="+binding.number()+" reason=round_evidence_conflict "+conflict.getMessage());return Admission.conflict;}
  catch(SourceOpenerQueue.PinSchemaRejection invalid){log.accept("[Intake] skipped round="+binding.roundId()+" subject="+binding.number()+" reason=invalid_pin_schema rule="+invalid.getMessage());return Admission.invalid_pin_schema;}
 }
 /** Sources catalogued between progress logs. A reporting granularity, never a scope restriction. */
 static final int INVENTORY_CHUNK=50;
 /** Hard safety bound aligned with the opener queue bound; larger inventories fail closed. */
 static final int INVENTORY_HARD_BOUND=1000;
 private static void skipped(Map<String,Integer> counts,String reason){counts.merge(reason,1,Integer::sum);}
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock){this(collector,ledger,queue,clock,Scope.GENERIC);}
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,Scope scope){this.collector=collector;this.ledger=ledger;this.queue=queue;this.clock=clock;this.scope=Objects.requireNonNull(scope);}
 /** Explicit scope with an observable catalogue log, so progress and skip counts stay testable. */
 public SourceOpenerScheduler(SourceEvidenceCollector collector,SourceOpenerLedger ledger,SourceOpenerQueue queue,Clock clock,Scope scope,java.util.function.Consumer<String> log){this(collector,ledger,queue,clock,scope);this.log=Objects.requireNonNull(log);}
 // The integrated demo opens a round for every generically eligible catalogued source. The
 // repository identity, pin, lineage, capability and proof guards are unchanged; only the
 // curated proposal/milestone allowlist is gone. STATIC_DEMO remains for explicit curated use.
 static Scope callerScope(String command){return switch(command){case "--integrated-demo"->Scope.GENERIC;case "--automatic-source"->Scope.GENERIC;default->throw new IllegalArgumentException("unknown automatic caller");};}
 public String automaticCycle(java.nio.file.Path manifest)throws IOException {return automaticCycle(manifest,false);}
 public String fullCycle(java.nio.file.Path manifest)throws IOException {return automaticCycle(manifest,true);}
 private String automaticCycle(java.nio.file.Path manifest,boolean drain)throws IOException {
  for(var c:queue.commitments().entrySet())ledger.restoreCommitment(c.getKey(),c.getValue());
  var proposals=scope==Scope.STATIC_DEMO?ledger.demoInventory("proposal"):ledger.inventory("proposal");var milestones=scope==Scope.STATIC_DEMO?ledger.demoInventory("milestone"):ledger.inventory("milestone");var pins=new HashMap<Long,SourceEvidence.Proposal>();
  if(proposals.size()>INVENTORY_HARD_BOUND||milestones.size()>INVENTORY_HARD_BOUND)
   throw new IOException("catalogued source inventory exceeds the opener safety bound of "+INVENTORY_HARD_BOUND+"; partition the inventory");
  var proposalSkips=new LinkedHashMap<String,Integer>();var milestoneSkips=new LinkedHashMap<String,Integer>();
  byte[] manifestBytes=null;
  if(manifest!=null){if(java.nio.file.Files.isSymbolicLink(manifest)||!java.nio.file.Files.isRegularFile(manifest)||java.nio.file.Files.size(manifest)>131072)throw new IOException("invalid amendment manifest file");manifestBytes=java.nio.file.Files.readAllBytes(manifest);}
  String manifestDigest=manifestBytes==null?"none":SourceEvidence.digest(manifestBytes);
  var watermarks=queue.collectionJournal();var updates=ledger.sourceUpdates();
  boolean manifestChanged=!watermarks.manifestUnchanged(manifestDigest);
  var manifestSources=new HashSet<Long>();
  if(manifestBytes!=null){
   var document=new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder().enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(manifestBytes);
   if(document==null||!document.path("amendments").isArray())throw new IOException("invalid amendment manifest");
   for(var amendment:document.path("amendments"))for(String side:List.of("original","amending")){
    var number=amendment.path(side).path("number");if(!number.isIntegralNumber()||!number.canConvertToLong()||number.longValue()<1)throw new IOException("invalid amendment reference");
    manifestSources.add(number.longValue());
   }
  }
  var needsValidation=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.queued||row.state()==SourceOpenerQueue.State.submission_uncertain).map(row->row.binding().number()).collect(java.util.stream.Collectors.toSet());
  var unchanged=new HashSet<Long>();
  if(!drain)for(var update:updates.entrySet())if(!needsValidation.contains(update.getKey())&&watermarks.unchanged(update.getKey(),update.getValue()))unchanged.add(update.getKey());
  if(manifestChanged)unchanged.removeAll(proposals);
  unchanged.removeAll(manifestSources);
  int collected=0;
  int acceptedForOpening=0,alreadyKnown=(int)queue.snapshot().stream().filter(row->unchanged.contains(row.binding().number())).count();
  log.accept("[Intake] catalogue inventory proposals="+proposals.size()+" milestones="+milestones.size());
  var ready=new HashMap<Long,SourceEvidenceCollector.Ready>();
  int seenProposals=0;
  for(long number:proposals){if(unchanged.contains(number))continue;collected++;var result=collector.readyProposal(number,clock.instant());var batch=collector.lastProposalBatch(number);if(batch!=null)queue.retainEvidence(batch);if(result.isPresent()){var r=result.get();ready.put(number,r);var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.pinJson());var files=new ArrayList<SourceEvidence.FilePin>();for(var f:json.get(1))files.add(new SourceEvidence.FilePin(f.get(0).asText(),f.get(1).asText(),f.get(2).asText(),f.get(3).asText()));pins.put(number,new SourceEvidence.Proposal(number,json.get(0).asText(),files,true,"ready"));}
   else {String reason=collector.proposalRejection(number);skipped(proposalSkips,reason);if(reason.equals("pin_too_large")||reason.equals("unsafe_pin_path"))log.accept("[Intake] skipped round="+SourceEvidenceCollector.REPO+"/pull/"+number+" subject="+number+" reason="+reason+" rule="+(reason.equals("pin_too_large")?"pin.max_length_131072":"proposal.file_path"));}
   if(++seenProposals%INVENTORY_CHUNK==0||seenProposals==proposals.size())log.accept("[Intake] catalogue "+seenProposals+"/"+proposals.size()+" proposals");}
  List<VerifiedAmendment> amendments=List.of();
  if(manifestBytes!=null&&(!ready.isEmpty()||manifestChanged)){byte[] bytes=manifestBytes;
   // Source IDs must be collector-observed comment IDs; arbitrary manifest IDs cannot self-authorize.
   var sourceIds=new HashSet<Long>();for(long number:manifestSources)sourceIds.addAll(collector.observedSourceIds(number));amendments=VerifiedAmendment.parse(bytes,pins,sourceIds);}
  var scopeJson=new com.fasterxml.jackson.databind.ObjectMapper();
  if(scope==Scope.STATIC_DEMO)ready.entrySet().removeIf(e->{try{boolean out=!ConcordiaDemoScope.proposal(e.getKey(),SourceEvidenceCollector.REPO,scopeJson.readTree(e.getValue().pinJson()));if(out)skipped(proposalSkips,"outside_curated_demo_scope");return out;}catch(IOException invalid){skipped(proposalSkips,"unreadable_pin");return true;}});
  var amended=amendments.stream().map(VerifiedAmendment::amending).collect(java.util.stream.Collectors.toSet());
  for(var amendment:amendments){if(!ready.containsKey(amendment.amending()))continue;var capability=collector.readyAmendment(amendment,clock.instant());var batch=collector.lastProposalBatch(amendment.amending());if(batch!=null)queue.retainEvidence(batch);if(capability.isPresent()){var binding=ledger.bindAmendment(capability.get(),amendment);queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));var admission=enqueueObserved(capability.get(),binding);if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema)skipped(proposalSkips,"invalid_pin_schema");else if(admission==Admission.conflict)skipped(proposalSkips,"round_evidence_conflict");}}
  for(var r:ready.values())if(!amended.contains(r.number())){var admission=enqueueObserved(r,ledger.bind(r));if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema)skipped(proposalSkips,"invalid_pin_schema");else if(admission==Admission.conflict)skipped(proposalSkips,"round_evidence_conflict");}
  int seenMilestones=0;int eligibleMilestones=0;
  var completeMilestones=new HashSet<Long>();
  // The parent gate runs off two bounded ledger reads, BEFORE any milestone GitHub request, so a
  // milestone whose parent is not approved on the demo ledger costs zero GitHub requests. The
  // parent number comes from the catalogue credential (Observation.parentPR), never from an issue
  // body, so no collection is needed to learn it.
  var milestoneParents=ledger.milestoneParents();
  var gated=new HashMap<Long,SourceOpenerLedger.ParentState>();
  var parentStates=ledger.parentStates(milestones.stream().filter(number->!unchanged.contains(number))
    .map(milestoneParents::get).filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
  for(long number:milestones){if(unchanged.contains(number))continue;
   Long parent=milestoneParents.get(number);
   var state=parent==null?SourceOpenerLedger.ParentState.ABSENT:parentStates.get(parent);
   if(state!=SourceOpenerLedger.ParentState.APPROVED)gated.put(number,state);
  }
  for(var entry:gated.entrySet())skipped(milestoneSkips,switch(entry.getValue()) {
   case PENDING->"parent_pending";
   case ABSENT->"parent_absent";
   case REJECTED->"parent_rejected";
   case APPROVED->throw new IllegalStateException("an approved parent is never a skip");
  });
  for(long number:milestones){if(unchanged.contains(number)||gated.containsKey(number))continue;collected++;var collection=collector.collectMilestones(number,clock.instant());queue.retainEvidence(collection.batch());ledger.retainMilestoneEvidence(collection.batch());
   if(collection.batch().gaps().isEmpty())completeMilestones.add(number);
   if(collection.ready().isEmpty())skipped(milestoneSkips,"no_recognized_milestone_vote_comment");
   for(var capability:collection.ready()){var binding=ledger.bind(capability);
    if(scope==Scope.GENERIC||ConcordiaDemoScope.milestone(binding.repo(),Long.parseLong(binding.amendmentOriginal()))){eligibleMilestones++;var admission=enqueueObserved(capability,binding);if(admission==Admission.accepted)acceptedForOpening++;else if(admission==Admission.already_known)alreadyKnown++;else if(admission==Admission.invalid_pin_schema)skipped(milestoneSkips,"invalid_pin_schema");else if(admission==Admission.conflict)skipped(milestoneSkips,"round_evidence_conflict");}
    else skipped(milestoneSkips,"outside_curated_demo_scope");}
   if(++seenMilestones%INVENTORY_CHUNK==0||seenMilestones==milestones.size())log.accept("[Intake] catalogue "+seenMilestones+"/"+milestones.size()+" milestones");}
  boolean completeProposals=true;
  for(long number:proposals)if(!unchanged.contains(number)){
   var batch=collector.lastProposalBatch(number);if(batch==null||!batch.gaps().isEmpty())completeProposals=false;
  }
  if(completeProposals)watermarks.manifest(manifestDigest);
  for(long number:proposals)if(!unchanged.contains(number)&&updates.containsKey(number)){
   var batch=collector.lastProposalBatch(number);
   if(batch!=null&&batch.gaps().isEmpty())watermarks.collected(number,updates.get(number));
  }
  for(long number:completeMilestones)if(updates.containsKey(number))watermarks.collected(number,updates.get(number));
  // Approval happens on the ledger, so a gated milestone's GitHub updated_at never changes when its
  // parent is approved. Advancing the watermark for a PENDING or ABSENT parent would mark the source
  // unchanged forever and it would never be reconsidered, so those watermarks must stay put. A
  // REJECTED parent is permanent, so its watermark may advance and stop the source being re-read.
  for(var entry:gated.entrySet())
   if(!entry.getValue().retryable()&&updates.containsKey(entry.getKey()))watermarks.collected(entry.getKey(),updates.get(entry.getKey()));
  // tick() performs the proof-backed transitions, so "opened" can only be counted after it, and
  // only as the transitions made in this cycle. FULL drains without recollection;
  // automaticCycle retains its single-tick return contract.
  var openBeforeTick=queue.snapshot().stream()
    .filter(row->row.state()==SourceOpenerQueue.State.proven_open)
    .map(row->row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
  String tick;int opened=0;
  long total=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.queued).count();
  do{tick=queue.tick();if(tick.equals("opened")){opened++;if(drain)log.accept("[Intake] opening "+opened+"/"+total);}}while(drain&&tick.equals("opened"));
  long provenOpen=queue.snapshot().stream()
    .filter(row->row.state()==SourceOpenerQueue.State.proven_open)
    .filter(row->!openBeforeTick.contains(row.binding().roundId())).count();
  log.accept("[Intake] catalogue summary seen="+(proposals.size()+milestones.size())
    +" eligible="+(ready.size()+eligibleMilestones)
    +" accepted_for_opening="+acceptedForOpening+" already_known="+alreadyKnown
    +" collected="+collected+" unchanged_skipped="+unchanged.size()
    +" opened="+provenOpen
    +" parent_pending="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.PENDING).count()
    +" parent_absent="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.ABSENT).count()
    +" parent_rejected="+gated.values().stream().filter(s->s==SourceOpenerLedger.ParentState.REJECTED).count()
    +" skipped_proposals="+(proposalSkips.isEmpty()?"none":proposalSkips.toString())
    +" skipped_milestones="+(milestoneSkips.isEmpty()?"none":milestoneSkips.toString()));
  return tick;
 }
 public String cycleAmendments(List<VerifiedAmendment> inventory)throws IOException {
  if(inventory.size()>50)throw new IOException("amendment inventory bound");
  for(var amendment:inventory){var ready=collector.readyAmendment(amendment,clock.instant());if(ready.isPresent()){var binding=ledger.bindAmendment(ready.get(),amendment);queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));queue.enqueue(ready.get(),binding);}}
  return queue.tick();
 }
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
 public String cycleInventory(List<Long> proposals,List<Long> milestones,List<VerifiedAmendment> amendments)throws IOException {
  if(proposals.size()+milestones.size()+amendments.size()>50)throw new IOException("total inventory bound");
  var amended=amendments.stream().map(VerifiedAmendment::amending).collect(java.util.stream.Collectors.toSet());
  for(var amendment:amendments){var ready=collector.readyAmendment(amendment,clock.instant());if(ready.isPresent()){var binding=ledger.bindAmendment(ready.get(),amendment);queue.commitAmendment(binding.roundId(),ledger.commitment(binding.roundId()));queue.enqueue(ready.get(),binding);}}
  for(long number:proposals.stream().sorted().toList())if(!amended.contains(number)){var ready=collector.readyProposal(number,clock.instant());if(ready.isPresent())queue.enqueue(ready.get(),ledger.bind(ready.get()));}
  for(long number:milestones.stream().sorted().toList()){var collection=collector.collectMilestones(number,clock.instant());queue.retainEvidence(collection.batch());ledger.retainMilestoneEvidence(collection.batch());for(var ready:collection.ready())queue.enqueue(ready,ledger.bind(ready));}
  return queue.tick();
 }
 public String cycle(List<Long> inventory)throws IOException {
  if(inventory.size()>50||inventory.stream().distinct().count()!=inventory.size())throw new IOException("bounded unique source inventory required");
  for(long number:inventory.stream().sorted().toList()) {
   var ready=collector.readyProposal(number,clock.instant());if(ready.isPresent())queue.enqueue(ready.get(),ledger.bind(ready.get()));
  }
  return queue.tick();
 }
 @FunctionalInterface public interface Sleeper {void sleep(long millis)throws InterruptedException;}
 public void poll(List<Long> inventory,int attempts,long intervalMillis,Sleeper sleeper,java.util.function.Consumer<String> log)throws Exception {
  if(attempts<1||attempts>10000||intervalMillis<30000||intervalMillis>3600000)throw new IllegalArgumentException("bounded source polling required");
  for(int i=0;i<attempts;i++){log.accept(cycle(inventory));if(i+1<attempts)sleeper.sleep(intervalMillis);}
 }
}
