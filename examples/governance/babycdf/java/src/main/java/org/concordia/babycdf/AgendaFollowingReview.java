package org.concordia.babycdf;
import com.daml.ledger.api.v2.EventOuterClass;import com.fasterxml.jackson.databind.node.*;import java.util.*;import java.io.IOException;import java.nio.charset.*;
/** Read-only exact-agenda evaluation. */
public final class AgendaFollowingReview {
 private Set<String> currentContracts=Set.of();
 private IntegratedReviewOutput history;
 void history(IntegratedReviewOutput history){this.history=Objects.requireNonNull(history);}
 // Change-only Reviewer visibility: the Reviewer now follows every opened round, so per-cycle
 // counts are the only way to see what it actually covered. No secrets and no raw bodies.
 private final IntakeLogState visibility=new IntakeLogState();
 private final Map<String,Integer> skippedRows=new TreeMap<>();
 private int roundsSeen;
 private void skipped(String reason){skippedRows.merge(reason,1,Integer::sum);}
 private void reportVisibility(ArrayNode reviews){
  String line=visibilityLine(roundsSeen,reviews);
  if(!skippedRows.isEmpty()){
   var counts=new TreeMap<String,Integer>();counts.putAll(skippedRows);
   for(var row:reviews){String status=row.path("status").asText("");if(status.equals("UNEVALUATED_PENDING")||status.equals("INCONCLUSIVE"))counts.merge(row.path("reason").asText("unspecified"),1,Integer::sum);}
   line=line.substring(0,line.indexOf(" skipped="))+" skipped="+counts;
  }
  visibility.observed(line,visibilityLog);
 }
 private java.util.function.Consumer<String> visibilityLog=System.err::println;
 void visibilityLog(java.util.function.Consumer<String> sink){this.visibilityLog=Objects.requireNonNull(sink);}
 static String visibilityLine(int seen,com.fasterxml.jackson.databind.node.ArrayNode reviews) {
  int reviewed=0,held=0;var skips=new TreeMap<String,Integer>();
  for(var row:reviews){
   String status=row.path("status").asText("");
   if(status.equals("UNEVALUATED_PENDING")||status.equals("INCONCLUSIVE")){held++;skips.merge(row.path("reason").asText("unspecified"),1,Integer::sum);}
   else reviewed++;
  }
  return "[Reviewer] rounds seen="+seen+" reviewed="+reviewed+" held="+held+" skipped="+(skips.isEmpty()?"none":skips.toString());
 }
 /**
  * This cycle's lineage view, derived from the agenda events already read for the cycle.
  *
  * <p>Read-only and informational: it names other proposal rounds that pinned a path this
  * round also pins. It is NOT the amendment mechanism, changes no verdict, and is never published.
  *
  * <p>ASYMMETRY, stated plainly. Intake reads active {@code AgendaRoundReceipt} contracts; the
  * Reviewer has no receipt access and reads active {@code AgendaProposal} contracts, which carry
  * the SAME {@code sourceSnapshot} and therefore the same {@code ProposalPin} paths. A receipt
  * outlives its proposal, so Intake can see an earlier round whose proposal has been archived
  * while the Reviewer cannot. Both sides run the identical {@link SourceLineage} rule over the
  * paths they can see; the visible SET differs because their ledger access differs. The relations
  * the Reviewer reports are therefore a subset, never a different rule, and it never invents one.
  */
 private List<SourceLineage.Receipt> lineage=List.of();
 private final Advisory.Api api;private final Map<String,EvidenceBundle> cache=new HashMap<>();private final SupplementalAssessment supplemental;private final java.util.function.LongSupplier clock;private long cycleStarted;private boolean boundedCycle;
 private void checkDeadline()throws IOException{ReviewDeadline.check();if(boundedCycle&&clock.getAsLong()-cycleStarted>=java.time.Duration.ofSeconds(60).toNanos())throw new IOException("cycle deadline exceeded");}
 private com.fasterxml.jackson.databind.JsonNode evidence(String path)throws IOException,InterruptedException{checkDeadline();var value=api.get(path);checkDeadline();return value;}
 public AgendaFollowingReview(Advisory.Api api){this(api,null);}
 public AgendaFollowingReview(Advisory.Api api,SupplementalAssessment supplemental){this(api,supplemental,System::nanoTime);}
 AgendaFollowingReview(Advisory.Api api,SupplementalAssessment supplemental,java.util.function.LongSupplier clock){this.api=api;this.supplemental=supplemental;this.clock=Objects.requireNonNull(clock);}
 public ObjectNode cycle(Reviewer.LedgerRuleGateway ledger)throws Exception {
  skippedRows.clear();roundsSeen=0;
  try(var deadline=new ReviewDeadline(clock)){ReviewDeadline.check();return boundedCycle(ledger.cycleSnapshot());}
  catch(InterruptedException|java.io.InterruptedIOException canceled){Thread.currentThread().interrupt();throw new InterruptedException("review canceled");}
  catch(Exception failure){reportVisibility(Advisory.JSON.createArrayNode());throw failure;}
 }
 private ObjectNode boundedCycle(Reviewer.LedgerRuleGateway ledger)throws Exception {
  cycleStarted=clock.getAsLong();boundedCycle=true;var events=new ArrayList<>(ledger.agendaEvents());
  // Lineage from the events ALREADY read for this cycle: no extra ledger query, and zero GitHub
  // requests. Computed before the per-round loop so every round sees the same view.
  lineage=lineageOf(events);roundsSeen=events.size();var current=new HashSet<String>();events.forEach(e->current.add(e.getContractId()));currentContracts=Set.copyOf(current);if(history!=null){if(events.size()>24)Collections.rotate(events,-Math.floorMod(history.currentRotation(),events.size()));if(!events.isEmpty())history.advanceCurrentRotation(Math.min(24,events.size()));for(var event:events){try{history.remember(event);}catch(Exception failure){skipped(ReviewerSkipReason.rejected(event,failure));throw failure;}}var historical=new ArrayList<EventOuterClass.CreatedEvent>();for(var event:history.knownRounds())if(!current.contains(event.getContractId())&&!history.terminal(event.getContractId()))historical.add(event);if(!historical.isEmpty()){Collections.rotate(historical,-Math.floorMod(history.rotation(),historical.size()));int position=Math.min(24,events.size());events.addAll(position,historical);history.advanceRotation(Math.min(32-Math.min(24,current.size()),historical.size()));}}roundsSeen=events.size();if(events.size()<=1){try{var result=singleCycle(ledger,events);checkDeadline();reportVisibility((ArrayNode)result.path("reviews"));return result;}catch(Exception failure){if(!events.isEmpty())skipped(ReviewerSkipReason.rejected(events.getFirst(),failure));throw failure;}}
  var merged=Advisory.JSON.createObjectNode().put("status","evaluated").put("ledger_submission","none: read-only integrated agenda following");var reviews=merged.putArray("reviews");var errors=merged.putArray("errors");var rules=ledger.activeRules();var registries=ledger.registryEvents();long started=cycleStarted;long budget=java.time.Duration.ofSeconds(60).toNanos();int count=0;var seenContracts=new HashSet<String>();
  for(var event:events){
   if(history!=null&&history.terminal(event.getContractId())&&!current.contains(event.getContractId()))continue;
   if(!seenContracts.add(event.getContractId())){reviews.addObject().put("round_id",event.getContractId()).put("status","UNEVALUATED_PENDING").put("reason","duplicate_agenda_contract");merged.put("status","partial");continue;}
   if(++count>32||ReviewDeadline.remaining(budget)<=0||clock.getAsLong()-started>=budget){reviews.addObject().put("round_id",event.getContractId()).put("status","UNEVALUATED_PENDING").put("reason","cycle_budget_exhausted");merged.put("status","partial");continue;}
   var snapshot=new Reviewer.LedgerRuleGateway(){public List<Reviewer.EffectiveRule> activeRules(){return rules;}public List<EventOuterClass.CreatedEvent> registryEvents(){return registries;}public boolean registryBacked(){return ledger.registryBacked();}public List<EventOuterClass.CreatedEvent> agendaEvents(){return List.of(event);}public String roundOutcome(IntegratedAgendaSnapshot agenda)throws Exception{return ledger.roundOutcome(agenda);}};
   try{var result=singleCycle(snapshot,List.of(event));if(clock.getAsLong()-started>=budget){reviews.addObject().put("round_id",event.getContractId()).put("status","UNEVALUATED_PENDING").put("reason","cycle_deadline_exceeded");merged.put("status","partial");continue;}for(var item:result.path("reviews"))reviews.add(item);if("partial".equals(result.path("status").asText()))merged.put("status","partial");for(String field:List.of("rule_version","rule_id","rule_document_sha256","rule_ref"))if(result.has(field)&&!merged.has(field))merged.set(field,result.get(field));}
   catch(Exception invalid){if(invalid instanceof InterruptedException||invalid instanceof java.io.InterruptedIOException||Thread.currentThread().isInterrupted()){Thread.currentThread().interrupt();throw new InterruptedException("review canceled");}errors.addObject().put("contract_id",event.getContractId()).put("category",invalid instanceof IntegrationStageFailure f?f.stage.name():"invalid_or_unavailable_round");reviews.addObject().put("round_id",event.getContractId()).put("status","UNEVALUATED_PENDING").put("reason",ReviewerSkipReason.rejected(event,invalid));merged.put("status","partial");}
  }
  if(reviews.isEmpty()&&errors.isEmpty())merged.put("status","IDLE").put("reason","no source agenda pending");reportVisibility(reviews);return merged;
 }
 /**
  * Proposal rounds visible this cycle, reduced to number, round and pinned paths.
  *
  * <p>A malformed or non-proposal event is skipped, never fatal: lineage is informational, so one
  * unreadable row must not fail a review cycle. Milestones are excluded by {@code kind}.
  */
 private static List<SourceLineage.Receipt> lineageOf(List<EventOuterClass.CreatedEvent> events) {
  var out=new ArrayList<SourceLineage.Receipt>();
  for(var event:events)try {
   var agenda=IntegratedAgendaSnapshot.decode(event);
   if(agenda==null||!agenda.kind().equals("proposal")||agenda.files().isEmpty())continue;
   var paths=new java.util.LinkedHashSet<String>();
   for(var file:agenda.files())if(file.path()!=null&&!file.path().isBlank())paths.add(file.path());
   if(!paths.isEmpty())out.add(new SourceLineage.Receipt(agenda.number(),agenda.round(),true,paths));
  }catch(Exception malformed){ /* informational only: skip this row */ }
  return List.copyOf(out);
 }
 private ObjectNode singleCycle(Reviewer.LedgerRuleGateway ledger,List<EventOuterClass.CreatedEvent> cycleEvents)throws Exception {
  var result=Advisory.JSON.createObjectNode();var reviews=result.putArray("reviews");result.putArray("errors");result.put("ledger_submission","none: read-only integrated agenda following");
  var agendas=new ArrayList<IntegratedAgendaSnapshot>();for(var event:cycleEvents){var decoded=IntegratedAgendaSnapshot.decode(event);if(decoded!=null)agendas.add(decoded);else skipped("no_snapshot");}
  if(agendas.isEmpty())return result.put("status","IDLE").put("reason","no source agenda pending");
  if(agendas.size()!=1)throw new IOException("ambiguous pending Concordia source agendas");var agenda=agendas.getFirst();String outcome;
  try{outcome=ledger.roundOutcome(agenda);}catch(Exception unavailable){outcome="UNKNOWN";}
  if(Set.of("DecidedYes","DecidedNo","Undecided","Lapsed").contains(outcome)){if(history!=null&&!currentContracts.contains(agenda.cid()))history.terminal(agenda.cid(),outcome);return result.put("status","IDLE").put("reason","terminal_ledger_decision").put("round_id",agenda.round()).put("ledger_outcome",outcome);}
  if(!"PENDING".equals(outcome)){reviews.addObject().put("round_id",agenda.round()).put("status","INCONCLUSIVE").put("reason","ledger_decision_unknown");return result.put("status","partial");}
  Reviewer.EffectiveRule rule;try{rule=ActivatedRuleSelection.select(ledger,agenda);}catch(Exception unavailable){throw new IntegrationStageFailure(IntegrationStageFailure.Stage.rule_selection);}
  RuleDocument.announceActive(rule,System.err);
  result.put("rule_version",rule.version()).put("rule_contract_id",rule.contractId()).put("rule_id",rule.ruleId()).put("rule_document_sha256",rule.ruleRef()==null?"":rule.ruleRef().sha256()).put("rule_ref",rule.ruleRef()==null?"":rule.ruleRef().location()).put("status","evaluated");var item=reviews.addObject().put("number",agenda.number()).put("agenda_contract_id",agenda.cid()).put("round_id",agenda.round()).put("url",agenda.url()).put("revision",agenda.fingerprint()).put("rule_version_evaluated",rule.version()).put("rule_contract_id",rule.contractId());// Informational lineage for this round, from the same shared helper Intake uses. Added before
  // the findings so it is present whatever the verdict, and it never participates in one.
  var lineageReport=SourceLineage.relations(agenda.number(),
    agenda.files().stream().map(IntegratedAgendaSnapshot.File::path).collect(java.util.stream.Collectors.toSet()),lineage);
  if(lineageReport.present())item.put("lineage",SourceLineage.sentence(lineageReport));
  var findings=item.putArray("findings");
  if(agenda.blocked()||rule.ruleFailure()!=null){item.put("pinned",false).put("status","INCONCLUSIVE");findings.addObject().put("status","insufficient_evidence").put("detail","blocked/unknown immutable evidence or rule");return result;}
  String key=agenda.url()+":"+(agenda.delivery()==null?agenda.head()+":"+agenda.files():agenda.delivery().toString());EvidenceBundle bundle=cache.get(key);
  if(bundle==null){String selectedHead=agenda.delivery()==null?agenda.head():agenda.delivery().commit();var selectedFiles=new ArrayList<>(agenda.files());
   if(agenda.delivery()!=null){var commit=evidence("repos/"+ConcordiaDemoScope.REPO+"/commits/"+selectedHead);if(!commit.path("sha").asText().equals(selectedHead))throw new IOException("delivery commit mismatch");var declaredTime=commit.path("commit").path("committer").path("date").asText();if(declaredTime.isEmpty()||java.time.Instant.parse(declaredTime).isAfter(agenda.delivery().triggerAt()))throw new IOException("delivery commit after trigger");var treeEvidence=evidence("repos/"+ConcordiaDemoScope.REPO+"/git/trees/"+selectedHead+"?recursive=1");if(treeEvidence.path("truncated").asBoolean(true))throw new IOException("delivery tree incomplete");for(var node:treeEvidence.path("tree"))if(node.path("type").asText().equals("blob")&&node.path("path").asText().matches("(?:proposals|rfps|daml|docs)/.*\\.(?:md|daml)"))selectedFiles.add(new IntegratedAgendaSnapshot.File(node.path("path").asText(),node.path("sha").asText()));if(selectedFiles.isEmpty())throw new IOException("no bounded delivery evidence");}
   var tree=evidence("repos/"+ConcordiaDemoScope.REPO+"/git/trees/"+selectedHead+"?recursive=1");if(tree.path("truncated").asBoolean(true))throw new IOException("incomplete pinned tree");var offered=new ArrayList<EvidenceBundle.File>();var expected=new HashSet<String>();int total=0;
   for(var file:selectedFiles){boolean member=false;for(var node:tree.path("tree"))if(node.path("path").asText().equals(file.path())&&node.path("sha").asText().equals(file.blob())&&node.path("type").asText().equals("blob"))member=true;if(!member)throw new IOException("pin not in immutable head tree");var blob=evidence("repos/"+ConcordiaDemoScope.REPO+"/git/blobs/"+file.blob());if(!blob.path("encoding").asText().equals("base64")||blob.path("truncated").asBoolean())throw new IOException("invalid pinned blob encoding");byte[] bytes=Base64.getMimeDecoder().decode(blob.path("content").asText());total+=bytes.length;if(total>EvidenceBundle.MAX_EVIDENCE_BYTES)throw new IOException("immutable evidence bound");String text=StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();if(text.indexOf('\0')>=0)throw new IOException("binary immutable evidence");if(!EvidenceBundle.blob(text).equals(file.blob()))throw new IOException("immutable blob digest mismatch");offered.add(new EvidenceBundle.File(file.path(),file.blob(),bytes.length,text));expected.add(file.path());}
   bundle=EvidenceBundle.proposal(agenda.url(),selectedHead,offered,expected,true);if(!bundle.completeness()||!bundle.verified(selectedHead))throw new IOException("immutable evidence bundle mismatch");checkDeadline();if(cache.size()<64)cache.put(key,bundle);
  }
  item.put("kind",agenda.delivery()==null?"proposal_pr":"milestone_issue").put("pinned",true).put("supplemental_valid",true).put("head_commit",bundle.headSha()).put("body_sha256",agenda.digest()).put("rule_document_sha256",rule.ruleRef()==null?"":rule.ruleRef().sha256()).put("evidence_identity",bundle.cacheIdentity());item.set("evidence_bundle",Advisory.JSON.valueToTree(bundle));boolean proposalAbsenceEligible=agenda.delivery()==null&&bundle.completeness()&&bundle.verified(agenda.head());item.put("head_consistent",proposalAbsenceEligible).put("absence_eligible",proposalAbsenceEligible).put("immutable_snapshot_verified",true).put("complete",bundle.completeness());for(var clause:rule.clauses())findings.add(clause.requiredPhrases().isEmpty()&&clause.forbiddenPhrases().isEmpty()&&!"PRESENCE_REQUIRED".equals(clause.kind())?Advisory.finding(bundle.evidenceText(),true,clause):ClauseCheck.evaluate(clause,bundle.evidenceText(),true,bundle,proposalAbsenceEligible));
  if(supplemental!=null){checkDeadline();item.put("_supplemental_text",bundle.evidenceText());supplemental.assessCycle(reviews,rule,"review-proposal-or-milestone","ledger_effective_rule");checkDeadline();if("run_budget_exhausted".equals(item.path("supplemental_assessment").path("exact").path("reason").asText())){item.put("status","UNEVALUATED_PENDING").put("reason","provider_budget_exhausted");result.put("status","partial");}}else Advisory.stripBundleContents(item);return result;
 }
}
