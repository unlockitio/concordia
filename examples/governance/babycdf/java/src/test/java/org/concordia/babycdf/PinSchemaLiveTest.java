package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;import java.time.*;import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class PinSchemaLiveTest {
 @TempDir Path root;
 static final ObjectMapper JSON=new ObjectMapper();
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 SourceEvidenceCollector collector(String path,String status,String previous){
  return new SourceEvidenceCollector(new SourceEvidenceFetch((u,e)->{
   String body;
   if(u.getPath().endsWith("files"))body=JSON.writeValueAsString(List.of(Map.of("filename",path,"status",status,"previous_filename",previous,"sha","b".repeat(40),"patch",""),Map.of("filename","proposals/qualifying.md","status","added","sha","b".repeat(40))));
   else if(u.getPath().contains("trees"))body=JSON.writeValueAsString(Map.of("truncated",false,"tree",List.of(Map.of("type","blob","path",path,"sha","b".repeat(40)),Map.of("type","blob","path","proposals/qualifying.md","sha","b".repeat(40)))));
   else body="{\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+"a".repeat(40)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }
 SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r){return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),r.kind(),"credential",1,"a".repeat(64),SourceObservation.hash(""),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","");}
 @Test void legitimateGitPathsAndStatusesSurviveQueueAndRestart()throws Exception {
  var paths=List.of("proposals/with spaces.md","proposals/café-日本.md","proposals/version..2.md","proposals/new.md",
   "proposals/"+"x".repeat(1024-"proposals/".length()),"proposals/"+"\uD83D\uDE00".repeat(400)+".md");
  int n=0;
  for(String path:paths){Path dir=Files.createDirectory(root.resolve("p"+n++)).toRealPath();
   var r=collector(path,"renamed","rfps/previous name-é.md").readyProposal(1,NOW).orElseThrow();
   try(var q=new SourceOpenerQueue(dir,new SourceOpenerQueueTest.Ledger())){assertDoesNotThrow(()->q.enqueue(r,binding(r)));}
   try(var q=new SourceOpenerQueue(dir,new SourceOpenerQueueTest.Ledger())){assertEquals(1,q.snapshot().size());}
  }
  for(String status:List.of("added","modified","renamed","copied","changed")){
   var r=collector("proposals/p",status,status.equals("renamed")?"proposals/previous.md":"").readyProposal(1,NOW).orElseThrow();
   try(var q=new SourceOpenerQueue(Files.createDirectory(root.resolve(status)).toRealPath(),new SourceOpenerQueueTest.Ledger())){assertDoesNotThrow(()->q.enqueue(r,binding(r)));}
  }
 }
 @Test void unsafePathsNeverBecomeReady()throws Exception {
  for(String path:List.of("proposals/../escape","proposals//empty","proposals/control\nname","proposals/./dot"))
   assertTrue(collector(path,"added","").readyProposal(1,NOW).isEmpty(),path);
 }
 @Test void damlBoundAndSurrogatesAreEnforcedBeforeReady()throws Exception {
  // Daml SourceAgenda.validPin bounds Text.length, which counts code points.
  String ok="proposals/"+"x".repeat(1024-"proposals/".length());
  assertEquals(1024,ok.codePointCount(0,ok.length()));
  assertTrue(SourceEvidence.safePinPath(ok));
  String supplementary="proposals/"+"\uD83D\uDE00".repeat(1024-"proposals/".length());
  assertEquals(1024,supplementary.codePointCount(0,supplementary.length()));
  assertTrue(supplementary.length()>1024&&SourceEvidence.safePinPath(supplementary),"long in chars, 1024 code points");
  // Unpaired surrogates cannot survive JSON transport, so only the pure guard can observe them.
  for(String bad:List.of("proposals/lone\uD83Dpath","proposals/lone\uDE00path","proposals/pair\uDE00\uD83Dswapped"))
   assertFalse(SourceEvidence.safePinPath(bad),"unpaired surrogate");
  for(String bad:List.of("proposals/"+"x".repeat(1030),"proposals/"+"\uD83D\uDE00".repeat(1020))){
   assertFalse(SourceEvidence.safePinPath(bad),bad.codePointCount(0,bad.length())+" code points");
   var c=collector(bad,"added","");assertTrue(c.readyProposal(1,NOW).isEmpty());assertEquals("unsafe_pin_path",c.proposalRejection(1));
  }
  var rejected=collector("proposals/p","renamed","rfps/"+"y".repeat(1030));
  assertTrue(rejected.readyProposal(1,NOW).isEmpty());assertEquals("unsafe_pin_path",rejected.proposalRejection(1));
 }
 @Test void overlongPathAtQueueIsSchemaRejection()throws Exception {
  var r=collector("proposals/p","added","").readyProposal(1,NOW).orElseThrow();var b=binding(r);
  String pin=JSON.writeValueAsString(List.of("a".repeat(40),List.of(List.of("proposals/"+"x".repeat(1030),"added","b".repeat(40),""))));
  var over=new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),pin,b.previousRound(),b.amendmentOriginal());
  try(var q=new SourceOpenerQueue(Files.createDirectory(root.resolve("overlong")).toRealPath(),new SourceOpenerQueueTest.Ledger())){
   var failure=assertThrows(SourceOpenerQueue.PinSchemaRejection.class,()->q.enqueue(r,over));
   assertEquals("proposal.file_path",failure.getMessage());
   assertTrue(q.snapshot().isEmpty(),"nothing may be latched");
  }
 }
 /** Many Daml-legal paths whose serialized pin exceeds the retained 131072-character bound. */
 SourceEvidenceCollector oversizeCollector(){
  var files=new ArrayList<Map<String,String>>();var tree=new ArrayList<Map<String,String>>();
  for(int i=0;i<200;i++){String p="proposals/"+"d".repeat(900)+"-"+i+".md";
   files.add(Map.of("filename",p,"status","added","sha","b".repeat(40)));tree.add(Map.of("type","blob","path",p,"sha","b".repeat(40)));}
  return new SourceEvidenceCollector(new SourceEvidenceFetch((u,e)->{String body;
   if(u.getPath().endsWith("files"))body=JSON.writeValueAsString(files);
   else if(u.getPath().contains("trees"))body=JSON.writeValueAsString(Map.of("truncated",false,"tree",tree));
   else if(u.getPath().endsWith("comments"))body=OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(u.getPath().split("/")[5]));
    else if(u.getPath().endsWith("events"))body="[]";
    else body="{\"number\":"+Long.parseLong(u.getPath().split("/")[5])+",\"state\":\"open\",\"merged_at\":null,\"body\":\"body\",\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+"a".repeat(40)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }
 @Test void oversizePinStopsBeforeReady()throws Exception {
  // Every path is individually Daml-legal; only the serialized pin exceeds the retained bound.
  var c=oversizeCollector();
  assertTrue(c.readyProposal(1,NOW).isEmpty());assertEquals("pin_too_large",c.proposalRejection(1));
 }
 @Test void mixedRootsBinaryAndManyFilesRemainPinned()throws Exception {
  var files=JSON.createArrayNode();var tree=new HashMap<String,String>();
  for(int i=0;i<1100;i++){String path=i==0?"proposals/p":"assets/image "+i+".png";
   files.addObject().put("filename",path).put("status","added").put("sha","b".repeat(40));tree.put(path,"b".repeat(40));}
  var p=SourceEvidence.proposal(1,"a".repeat(40),files,tree,true);
  assertTrue(p.eligible());assertEquals("ready",p.status());assertEquals(1100,p.files().size());
 }
 @Test void corruptStoredSchemaRemainsFatal()throws Exception {
  var r=collector("proposals/p","added","").readyProposal(1,NOW).orElseThrow();
  Path dir=Files.createDirectory(root.resolve("corrupt")).toRealPath();
  try(var q=new SourceOpenerQueue(dir,new SourceOpenerQueueTest.Ledger())){q.enqueue(r,binding(r));}
  Path file=dir.resolve("source-opener-v1.json");
  String journal=Files.readString(file);assertTrue(journal.contains("proposals/p"));
  Files.writeString(file,journal.replace("proposals/p","proposals/../escape"));
  assertThrows(java.io.IOException.class,()->new SourceOpenerQueue(dir,new SourceOpenerQueueTest.Ledger()));
 }
 /** Subject 2000 carries a path beyond the Daml code-point bound; the rest are legitimate. */
 static String badPath(long n){return "proposals/"+(n==2000?"x".repeat(1030)+".md":"p"+n+".md");}
 @Test void fullAndIncrementalCompleteWithUnsafeSourceAndGoodRounds()throws Exception {
  var credentials=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
  for(long n=2000;n<2004;n++)credentials.add(AllEligibleSourceRoundsTest.credential(n,true,SourceEvidenceCollector.REPO));
  var c=new SourceEvidenceCollector(new SourceEvidenceFetch((u,e)->{
   long n=AllEligibleSourceRoundsTest.number(u.getPath());String path=badPath(n);String body;
   if(u.getPath().endsWith("files"))body=JSON.writeValueAsString(List.of(Map.of("filename",path,"status","added","sha","b".repeat(40))));
   else if(u.getPath().contains("trees")){var tree=new ArrayList<Map<String,String>>();for(long k=2000;k<2004;k++)tree.add(Map.of("type","blob","path",badPath(k),"sha","b".repeat(40)));body=JSON.writeValueAsString(Map.of("truncated",false,"tree",tree));}
   else if(u.getPath().endsWith("comments"))body=OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(u.getPath().split("/")[5]));
    else if(u.getPath().endsWith("events"))body="[]";
    else body="{\"number\":"+Long.parseLong(u.getPath().split("/")[5])+",\"state\":\"open\",\"merged_at\":null,\"body\":\"body\",\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+"a".repeat(40)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  Path dir=Files.createDirectory(root.resolve("lifecycle")).toRealPath();var logs=new ArrayList<String>();
  var rpc=new SourceOpenerLedger.Rpc(){public Instant now(){return NOW;}public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m,String e){return e.equals("SourceObservationCredential")?credentials:List.of();}public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r){}};
  var proofs=new IntakeLedger("opener",AllEligibleSourceRoundsTest.PKG,AllEligibleSourceRoundsTest.PKG,"gov","user",dir,r->{},(p,m,e)->List.of(),false);
  var ledger=new SourceOpenerLedger("opener",AllEligibleSourceRoundsTest.PKG,"gov","user",rpc,proofs);
  var opened=new HashMap<String,SourceOpenerQueue.Proof>();
  var queueLedger=new SourceOpenerQueue.Ledger(){
   public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b){return Optional.ofNullable(opened.get(b.roundId()));}
   public boolean anyActiveRound(){return false;}public void validate(SourceOpenerQueue.Binding b){}
   public void open(SourceOpenerQueue.Binding b,int seconds){opened.put(b.roundId(),new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false));}
   public void openAt(SourceOpenerQueue.Binding b,Instant at){open(b,120);}
   public void openExternal(SourceOpenerQueue.Binding b,Optional<Instant> sourceClosedAt){open(b,120);}
  };
  try(var queue=new SourceOpenerQueue(dir,queueLedger)){
   var scheduler=new SourceOpenerScheduler(c,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),SourceOpenerScheduler.Scope.GENERIC,logs::add);
   var anchor=new IntakeLifecycleState.LedgerAnchor(){public String snapshot(){return "stable";}public void verify(String s){assertEquals("stable",s);}};
   var state=new IntakeLifecycleState(dir,"config",anchor);state.beginFull();
   IntakeActions.Catalogue catalogue=()->{String result;do{result=scheduler.automaticCycle(null);}while(result.equals("opened"));return result;};
   IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,catalogue,millis->fail(),30000,logs::add);
   state.requireCompleted();assertEquals(3,opened.size());assertEquals(3,queue.snapshot().size());
   assertTrue(logs.stream().anyMatch(s->s.contains("unsafe_pin_path=1")),logs.toString());
   assertTrue(logs.stream().anyMatch(s->s.contains("reason=unsafe_pin_path rule=proposal.file_path")&&s.contains("subject=2000")),logs.toString());
   assertThrows(InterruptedException.class,()->IntakeComposition.runLifecycle(IntakeLifecycle.INCREMENTAL,state,catalogue,millis->{throw new InterruptedException("bounded stop");},30000,logs::add));
   state.requireCompleted();assertEquals(3,opened.size());
   var r=collector("proposals/p","added","").readyProposal(9,NOW).orElseThrow();var b=binding(r);
   var bad=new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),"[]",b.previousRound(),b.amendmentOriginal());
   var admission=SourceOpenerScheduler.class.getDeclaredMethod("enqueueObserved",SourceEvidenceCollector.Ready.class,SourceOpenerQueue.Binding.class);admission.setAccessible(true);
   assertEquals("invalid_pin_schema",admission.invoke(scheduler,r,bad).toString());
   assertEquals(1,logs.stream().filter(s->s.contains("reason=invalid_pin_schema")&&s.contains("rule=proposal.tuple")&&s.contains("subject=9")).count());
   var mismatch=new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),"f".repeat(64),b.roundId(),b.eventAt(),b.sourceId(),b.pinJson(),b.previousRound(),b.amendmentOriginal());
   var fatal=assertThrows(java.lang.reflect.InvocationTargetException.class,()->admission.invoke(scheduler,r,mismatch));assertInstanceOf(java.io.IOException.class,fatal.getCause());
  }
 }
 @Test void unchangedAndRemovedStayUnready()throws Exception {
  for(String status:List.of("unchanged","removed"))assertTrue(collector("proposals/p",status,"").readyProposal(1,NOW).isEmpty());
 }
}
