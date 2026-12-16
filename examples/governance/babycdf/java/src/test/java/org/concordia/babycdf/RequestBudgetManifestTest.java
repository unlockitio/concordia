// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
class RequestBudgetManifestTest extends AllEligibleSourceRoundsTest {
 @Test void referencedProposalsStayCollectedWhileUnrelatedNewSourceIsAdmitted()throws Exception {
  var credentials=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();for(long n=2000;n<2002;n++)credentials.add(credential(n,true,SourceEvidenceCollector.REPO));
  var requests=new ArrayList<String>();
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();requests.add(p);long n=AllEligibleSourceRoundsTest.number(p);String body;
   if(p.contains("/trees/")){long owner=Long.parseLong(p.substring(p.lastIndexOf('/')+1),16)-0x7EAD0000L;body="{\"truncated\":false,\"tree\":[{\"path\":\""+path(owner)+"\",\"type\":\"blob\",\"sha\":\""+blob(owner)+"\"}]}";}
   else if(p.endsWith("/comments"))body="[{\"id\":123,\"body\":\"amends:2000\",\"created_at\":\"2026-01-01T00:00:00Z\",\"updated_at\":\"2026-01-01T00:00:00Z\",\"issue_url\":\"https://api.github.com/repos/"+SourceEvidenceCollector.REPO+"/issues/"+n+"\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/issues/"+n+"#issuecomment-123\"},"+OpenerClassificationIsolationTest.openingVoteComments(n).substring(1);
   else if(p.endsWith("/events"))body="[]";
   else if(p.endsWith("/files"))body="[{\"filename\":\""+path(n)+"\",\"status\":\"added\",\"sha\":\""+blob(n)+"\"}]";
   else body="{\"number\":"+n+",\"state\":\"open\",\"merged_at\":null,\"body\":\"body\",\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head(n)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  var originalReady=collector.readyProposal(2000,NOW).orElseThrow();
  var originalPin=SourceOpenerLedger.pin(new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,2000,"proposal","c",1,"a".repeat(64),"a".repeat(64),originalReady.roundId(),originalReady.eventAt(),2000,originalReady.pinJson(),"",""));
  var snapshot=record("observation",record("number",integer(2000)),"pin",originalPin);
  var receipt=com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder().setContractId("original-receipt").setCreateArguments(record("sourceSnapshot",some(snapshot),"roundId",text(originalReady.roundId())).getRecord()).build();
  var rpc=new SourceOpenerLedger.Rpc(){public Instant now(){return NOW;}public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity){return entity.equals("SourceObservationCredential")?credentials:entity.equals("AgendaRoundReceipt")?List.of(receipt):List.of();}public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request){fail("no submissions expected");}};
  Path journal=Files.createDirectory(root.resolve("nonempty-manifest")).toRealPath();
  var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->List.of(),false);
  try(var opener=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proofs);var queue=new SourceOpenerQueue(journal,new SourceOpenerQueueTest.Ledger(){{landed=true;}})){
   Path manifest=journal.resolve("manifest.json");var json=new com.fasterxml.jackson.databind.ObjectMapper();var document=json.createObjectNode().put("scheme","babycdf-amendments/v1");var amendment=document.putArray("amendments").addObject().put("repo",SourceEvidenceCollector.REPO).put("evidenceId",123).put("declaration","amends:2000");
   for(long n:new long[]{2000,2001}){var side=amendment.putObject(n==2000?"original":"amending");side.put("number",n);side.put("pin",SourceObservation.hash(collector.readyProposal(n,NOW).orElseThrow().pinJson()));}
   Files.writeString(manifest,document.toString());
   var scheduler=new SourceOpenerScheduler(collector,opener,queue,Clock.fixed(NOW,ZoneOffset.UTC));
   scheduler.automaticCycle(manifest);requests.clear();credentials.add(credential(2002,true,SourceEvidenceCollector.REPO));scheduler.automaticCycle(manifest);
   assertTrue(queue.snapshot().stream().anyMatch(row->row.binding().number()==2002));
   for(long n:new long[]{2000,2001}){final long source=n;assertTrue(requests.stream().anyMatch(p->p.endsWith("/pulls/"+source)));}
   assertEquals(2,requests.stream().filter(p->p.endsWith("/issues/2002/comments")).count(),"unrelated proposal reads only selection and bound-route evidence, not amendment authorization");
   for(int index:new int[]{0,1}){
    var old=credentials.get(index);var args=old.getCreateArguments();var observation=IntakeLedger.field(args,"observation").getRecord();var revised=observation.toBuilder().clearFields();
    for(var field:observation.getFieldsList())revised.addFields(field.getLabel().equals("updatedAt")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setTimestamp(NOW.minusSeconds(index+1).getEpochSecond()*1_000_000L)).build():field);
    var changed=args.toBuilder().clearFields();for(var field:args.getFieldsList())changed.addFields(field.getLabel().equals("observation")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setRecord(revised)).build():field.getLabel().equals("fingerprint")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setText(SourceCatalogueDigest.digest(revised.build()))).build():field);
    credentials.set(index,old.toBuilder().setCreateArguments(changed).build());requests.clear();scheduler.automaticCycle(manifest);
    assertTrue(requests.stream().anyMatch(p->p.endsWith("/pulls/2000")));assertTrue(requests.stream().anyMatch(p->p.endsWith("/pulls/2001")));
   }
   requests.clear();Files.writeString(manifest,"{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[]}");scheduler.automaticCycle(manifest);
   assertEquals(6,requests.stream().filter(p->p.endsWith("/comments")).count(),"empty manifest performs only selection and bound-route evidence for three sources");
  }
 }
}
