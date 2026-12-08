package org.concordia.babycdf;
import com.fasterxml.jackson.databind.node.ObjectNode;import java.nio.file.*;import java.io.IOException;import java.util.*;
/** Publish text successfully before advancing the existing merged preview state. */
final class IntegratedReviewOutput {
 @FunctionalInterface interface Sink {void emit(ObjectNode result)throws Exception;}
 private final Path path;private final Set<String> emitted;
 private final Map<String,com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> rounds=new LinkedHashMap<>();
 private final Map<String,ObjectNode> assessments=new LinkedHashMap<>();
 private final Map<String,String> terminalRounds=new LinkedHashMap<>();private int rotation,currentRotation;private boolean schedulingDirty;
 int currentRotation(){return currentRotation;}
 void advanceCurrentRotation(int count){currentRotation=(currentRotation+count)%65536;schedulingDirty=true;}
 int rotation(){return rotation;}
 void advanceRotation(int count){rotation=(rotation+count)%65536;schedulingDirty=true;}
 boolean terminal(String cid){return terminalRounds.containsKey(cid);}
 void terminal(String cid,String outcome)throws IOException{if(!rounds.containsKey(cid)||!Set.of("DecidedYes","DecidedNo","Undecided","Lapsed").contains(outcome))throw new IOException("invalid terminal round binding");String old=terminalRounds.putIfAbsent(cid,outcome);if(old!=null&&!old.equals(outcome))throw new IOException("conflicting terminal history");schedulingDirty=true;}
 List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> knownRounds(){return List.copyOf(rounds.values());}
 List<ObjectNode> assessments(){return assessments.values().stream().map(ObjectNode::deepCopy).toList();}
 IntegratedReviewOutput(Path path)throws IOException {
  this.path=path==null?null:path.toAbsolutePath().normalize();if(path!=null&&(!path.toAbsolutePath().normalize().getParent().equals(Path.of(".").toRealPath())||Files.isSymbolicLink(path)))throw new IOException("state file must be direct local file");
  emitted=new HashSet<>();
  if(this.path!=null&&Files.exists(this.path)){
   if(Files.size(this.path)>8_000_000)throw new IOException("review history bound exceeded");
   var data=Advisory.JSON.readTree(Files.readString(this.path));
   if(data.path("schema").asInt()==1){emitted.addAll(Advisory.loadState(this.path));System.err.println("[Reviewer] legacy identity-only state: prior round history unavailable");}
   else if(data.path("schema").asInt()==2&&data.path("identities").isArray()&&data.path("rounds").isArray()&&data.path("assessments").isArray()){
    if(data.has("rotation")){if(!data.path("rotation").isInt()||data.path("rotation").asInt()<0||data.path("rotation").asInt()>=65536)throw new IOException("invalid history rotation");rotation=data.path("rotation").asInt();}
     if(data.has("currentRotation")){if(!data.path("currentRotation").isInt()||data.path("currentRotation").asInt()<0||data.path("currentRotation").asInt()>=65536)throw new IOException("invalid current rotation");currentRotation=data.path("currentRotation").asInt();}
    for(var key:data.path("identities"))if(!key.isTextual()||key.asText().isBlank()||!emitted.add(key.asText()))throw new IOException("invalid review history identity");
    for(var value:data.path("rounds")){try{var event=com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.parseFrom(Base64.getDecoder().decode(value.asText()));var agenda=IntegratedAgendaSnapshot.decode(event);if(agenda==null||rounds.putIfAbsent(agenda.cid(),event)!=null||rounds.size()>256)throw new IOException("invalid review round history");}catch(Exception invalid){throw new IOException("invalid review round history",invalid);}}
    if(data.has("terminal")){if(!data.path("terminal").isObject())throw new IOException("invalid terminal history");var entries=data.path("terminal").fields();while(entries.hasNext()){var entry=entries.next();terminal(entry.getKey(),entry.getValue().asText());}schedulingDirty=false;}
    for(var value:data.path("assessments")){if(!value.isObject()||!value.path("key").isTextual()||!value.path("review").isObject()||assessments.putIfAbsent(value.path("key").asText(),(ObjectNode)value.path("review"))!=null||assessments.size()>2048)throw new IOException("invalid assessment history");var row=value.path("review");if(!value.path("key").asText().equals(assessmentKey(row))||!rounds.containsKey(row.path("agenda_contract_id").asText())||!row.path("findings").isArray()||row.path("findings").isEmpty()||!row.path("pinned").isBoolean()||!row.path("evidence_identity").isTextual())throw new IOException("assessment history binding mismatch");var agenda=IntegratedAgendaSnapshot.decode(rounds.get(row.path("agenda_contract_id").asText()));if(!agenda.round().equals(row.path("round_id").asText())||!agenda.url().equals(row.path("url").asText())||!agenda.fingerprint().equals(row.path("revision").asText()))throw new IOException("assessment snapshot binding mismatch");}
   }else throw new IOException("unsupported or malformed review history state");
  }
 }
 static String identity(ObjectNode result)throws IOException {
  var stable=Advisory.JSON.createObjectNode();for(String name:List.of("status","reason","rule_id","rule_version","rule_document_sha256","rule_ref"))if(result.has(name))stable.set(name,result.get(name));var reviews=stable.putArray("reviews");
  for(var item:result.path("reviews")){var row=reviews.addObject();for(String name:List.of("round_id","number","url","revision","evidence_identity","rule_version_evaluated","rule_document_sha256","pinned","status","reason"))if(item.has(name))row.set(name,item.get(name));row.set("findings",item.path("findings"));
   // Fresh clause diagnostics versus unavailable_cached are not assessment identity.
   if(item.has("supplemental_assessment")){row.set("assessment",item.path("supplemental_assessment").path("exact"));}
  }
  var errors=stable.putArray("errors");var ordered=new ArrayList<com.fasterxml.jackson.databind.JsonNode>();result.path("errors").forEach(ordered::add);ordered.sort(Comparator.comparing((com.fasterxml.jackson.databind.JsonNode error)->error.path("contract_id").asText()).thenComparing(error->error.path("category").asText()));for(var error:ordered)errors.addObject().put("contract_id",error.path("contract_id").asText()).put("category",error.path("category").asText());
  return SourceObservation.hash(Advisory.JSON.writeValueAsString(stable));
 }
 private static String assessmentKey(com.fasterxml.jackson.databind.JsonNode row)throws IOException {
  for(String field:List.of("agenda_contract_id","round_id","rule_contract_id"))if(!row.path(field).isTextual()||row.path(field).asText().isBlank())throw new IOException("missing assessment identity");
  if(!row.path("rule_version_evaluated").canConvertToInt()||row.path("rule_version_evaluated").asInt()<1)throw new IOException("invalid assessment version");
  return SourceObservation.hash(row.path("agenda_contract_id").asText()+":"+row.path("round_id").asText()+":"+row.path("rule_contract_id").asText()+":"+row.path("rule_version_evaluated").asInt());
 }
 void remember(com.daml.ledger.api.v2.EventOuterClass.CreatedEvent event)throws IOException {
  var agenda=IntegratedAgendaSnapshot.decode(event);if(agenda==null)return;var previous=rounds.get(agenda.cid());if(previous!=null&&!previous.equals(event))throw new IOException("conflicting known round snapshot");if(terminalRounds.containsKey(agenda.cid()))throw new IOException("terminal round unexpectedly active");if(previous==null&&rounds.size()>=256)throw new IOException("known round bound exceeded");rounds.putIfAbsent(agenda.cid(),event);
 }
 boolean publish(ObjectNode result,Sink sink)throws Exception {
  ReviewDeadline.check();String identity=identity(result);if(emitted.contains(identity)&&!schedulingDirty)return false;
  var staged=new HashSet<>(emitted);staged.add(identity);if(!emitted.contains(identity))sink.emit(result);ReviewDeadline.check();
  var next=new LinkedHashMap<>(assessments);
  for(var row:result.path("reviews"))if(row.has("agenda_contract_id")&&row.has("rule_version_evaluated")&&row.path("findings").isArray()&&row.path("pinned").asBoolean()&&row.has("evidence_identity")){
   String key=assessmentKey(row);if(!rounds.containsKey(row.path("agenda_contract_id").asText()))throw new IOException("unknown assessment round");next.putIfAbsent(key,((ObjectNode)row).deepCopy());if(next.size()>2048)throw new IOException("assessment history bound exceeded");
  }
  if(path!=null){var data=Advisory.JSON.createObjectNode().put("schema",2).put("rotation",rotation).put("currentRotation",currentRotation);var terminals=data.putObject("terminal");terminalRounds.forEach(terminals::put);var keys=data.putArray("identities");staged.stream().sorted().forEach(keys::add);var savedRounds=data.putArray("rounds");for(var event:rounds.values())savedRounds.add(Base64.getEncoder().encodeToString(event.toByteArray()));var saved=data.putArray("assessments");next.forEach((key,row)->saved.addObject().put("key",key).set("review",row));if(Advisory.JSON.writeValueAsBytes(data).length>8_000_000)throw new IOException("review history bound exceeded");Advisory.saveStateDocument(path,data);}
  assessments.clear();assessments.putAll(next);emitted.clear();emitted.addAll(staged);schedulingDirty=false;return true;
 }
}
