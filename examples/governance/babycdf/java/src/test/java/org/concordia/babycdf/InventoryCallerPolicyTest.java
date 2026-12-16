package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;import com.daml.ledger.api.v2.*;import java.nio.file.*;import java.time.*;import java.util.*;import static org.junit.jupiter.api.Assertions.*;
class InventoryCallerPolicyTest {
 @TempDir Path root;
 @Test void actualCallerPolicyGenericEnrichesNonallowlistedDemoDoesNot()throws Exception{
  // The integrated demo now opens a round for every generically eligible catalogued source, so
  // both supported callers derive GENERIC. The curated STATIC_DEMO scope remains available for
  // explicit curated use, but no live caller selects it.
  assertEquals(SourceOpenerScheduler.Scope.GENERIC,SourceOpenerScheduler.callerScope("--automatic-source"));assertEquals(SourceOpenerScheduler.Scope.GENERIC,SourceOpenerScheduler.callerScope("--integrated-demo"));
  assertThrows(IllegalArgumentException.class,()->SourceOpenerScheduler.callerScope("--unknown-caller"));
  for(String caller:List.of("--automatic-source","--integrated-demo")){
   Path journal=Files.createDirectory(root.resolve(caller.substring(2))).toRealPath();var credential=DemoInventoryScaleTest.credential(2000,true);var calls=new java.util.concurrent.atomic.AtomicInteger();String pkg="a".repeat(64);
   var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{calls.incrementAndGet();String body=uri.getPath().endsWith("comments")?OpenerClassificationIsolationTest.openingVoteComments(2000):uri.getPath().endsWith("events")?"[]":uri.getPath().endsWith("files")?"[]":uri.getPath().contains("trees")?"{\"truncated\":false,\"tree\":[]}":"{\"number\":2000,\"state\":\"open\",\"merged_at\":null,\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+"b".repeat(40)+"\"}}";return new SourceEvidenceFetch.Response(200,body.getBytes(),"","",Map.of());},Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC)));
   var rpc=new SourceOpenerLedger.Rpc(){public Instant now(){return Instant.EPOCH;}public List<EventOuterClass.CreatedEvent> active(String m,String e){return e.equals("SourceObservationCredential")?List.of(credential):List.of();}public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){fail("ineligible files must not open");}};
   var proof=new IntakeLedger("opener",pkg,pkg,"gov","user",journal,r->{},(p,m,e)->List.of(),false);
   try(var ledger=new SourceOpenerLedger("opener",pkg,"gov","user",rpc,proof);var queue=new SourceOpenerQueue(journal,ledger)){assertEquals("idle",new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC),SourceOpenerScheduler.callerScope(caller)).automaticCycle(null));}
   // Both callers now enrich the same way: the credential is collected, and the ineligible files
   // still prevent any opening (the Rpc above fails the test if a submit is attempted).
   assertEquals(7,calls.get());
  }
  String intake=Files.readString(Path.of("src/main/java/org/concordia/babycdf/Intake.java"));
  // Every scheduler caller must derive its scope from the actual invocation, never a hardcoded Scope.
  int constructions=intake.split("new SourceOpenerScheduler\\(",-1).length-1;
  // Scope is derived either straight from the invocation argument or from the lifecycle config
  // that carries it; a hardcoded Scope constant would leave a construction unaccounted for.
  int derived=intake.split("SourceOpenerScheduler.callerScope\\(args\\[0\\]\\)",-1).length-1
          +intake.split("SourceOpenerScheduler.callerScope\\(config.caller\\(\\)\\)",-1).length-1;
  assertEquals(constructions,derived);
  assertEquals(1,constructions);
  assertFalse(intake.contains("if(args.length==10 && args[0].equals(\"--integrated-demo\"))"));
  assertFalse(intake.contains("if((args.length==9||args.length==11) && args[0].equals(\"--automatic-source\"))"));
  assertThrows(IllegalArgumentException.class,()->Intake.main(new String[]{"--automatic-source"}));
  // The config field itself must come from the invocation, never a literal.
  assertTrue(intake.contains("Path.of(args[7]),manifest,args[0],environment"));
 }
}
