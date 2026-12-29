package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;import java.time.*;import java.util.*;import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Diagnostic opener logs stay exactly one line. Pins are rendered from protobuf text, which spans
 * several lines, and a BlockedPin reason is free source text that may contain newlines or control
 * characters, so a single log record must never be split or spoofed by source content.
 *
 * A milestone whose on-ledger predecessor disagrees with its lineage blocks only its own row, with
 * reason milestone_lineage_mismatch; it is never fatal for the queue.
 */
class SourceOpenerDiagnosticLineTest {
 @TempDir Path root;
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");

 /** Serves one recognized vote comment per milestone, so the collector yields a real capability. */
 static SourceEvidenceCollector collector() {
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();
   long number=0;var matcher=java.util.regex.Pattern.compile("/issues/(\\d+)").matcher(p);
   if(matcher.find())number=Long.parseLong(matcher.group(1));
   String body=p.endsWith("/comments")?"[{\"id\":"+(900000+number)+",\"issue_url\":\"https://api.github.com/repos/"
     +SourceEvidenceCollector.REPO+"/issues/"+number+"\",\"html_url\":\"https://github.com/"
     +SourceEvidenceCollector.REPO+"/issues/"+number+"#issuecomment-"+(900000+number)
     +"\",\"body\":\"/vote\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"}]"
     :p.endsWith("/events")?"[]"
     :p.contains("/commits")?"{\"sha\":\""+"a".repeat(40)+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}"
     :"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\"}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }
 /** A capability the queue accepts, with its matching milestone binding. */
 static SourceEvidenceCollector.Ready ready(long number)throws Exception {
  var ready=collector().collectMilestones(number,NOW).ready();
  assertEquals(1,ready.size(),"the fixture must yield exactly one capability for "+number);
  return ready.getFirst();
 }
 static SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r) {
  return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential-"+r.number(),1,
    "b".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184");
 }

 @Test void oneLineRendererEscapesNewlinesAndControlCharacters() {
  assertEquals("a\\nb",SourceOpenerQueue.oneLine("a\nb"));
  assertEquals("a\\r\\nb",SourceOpenerQueue.oneLine("a\r\nb"));
  assertEquals("a\\tb",SourceOpenerQueue.oneLine("a\tb"));
  assertEquals("a\\\\b",SourceOpenerQueue.oneLine("a\\b"));
  assertEquals("a\\u0000b",SourceOpenerQueue.oneLine("a\u0000b"));
  assertEquals("a\\u007fb",SourceOpenerQueue.oneLine("a\u007fb"));
  assertEquals("",SourceOpenerQueue.oneLine(null));
  // C1 controls and the Unicode separators also break or spoof a log line.
  assertEquals("a\\u0085b",SourceOpenerQueue.oneLine("a\u0085b"));
  assertEquals("a\\u0080b",SourceOpenerQueue.oneLine("a\u0080b"));
  assertEquals("a\\u009fb",SourceOpenerQueue.oneLine("a\u009fb"));
  assertEquals("a\\u2028b",SourceOpenerQueue.oneLine("a\u2028b"));
  assertEquals("a\\u2029b",SourceOpenerQueue.oneLine("a\u2029b"));
  // Ordinary non-ASCII text is preserved; only breaking characters are escaped.
  assertEquals("caf\u00e9",SourceOpenerQueue.oneLine("caf\u00e9"));
  for(String breaking:List.of("\u0085","\u2028","\u2029","\u0000","\u009f"))
   assertEquals(1,SourceOpenerQueue.oneLine("a"+breaking+"b").lines().count(),"must stay one line for "+breaking.codePointAt(0));
  // Protobuf text form, which is what a pin actually looks like.
  String pin="variant {\n  constructor: \"BlockedPin\"\n  value {\n    text: \"x\"\n  }\n}\n";
  String rendered=SourceOpenerQueue.oneLine(pin);
  assertEquals(1,rendered.lines().count(),rendered);
  assertFalse(rendered.contains("\n"),rendered);
  assertFalse(rendered.contains("\r"),rendered);
 }

 /** A ledger whose classify reports a diverged receipt carrying a multi-line pin and reason. */
 static class DivergedLedger implements SourceOpenerQueue.Ledger {
  SourceOpenerQueue.ReceiptKind kind=SourceOpenerQueue.ReceiptKind.diverged;
  String reason="blocked_reason_changed\ninjected=value";
  String expectedPin="variant {\n  constructor: \"BlockedPin\"\n  reason: \"first\\nsecond\"\n}";
  String receiptPin="variant {\n  constructor: \"DeliveryPin\"\n  commit: \"abc\"\n}";
  public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding b,Optional<Instant> deadline) {
   return Optional.of(new SourceOpenerQueue.Reconciliation(kind,
     new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false),reason,expectedPin,receiptPin,
     kind==SourceOpenerQueue.ReceiptKind.identity_mismatch?List.of("pin.voteCommentId"):List.of()));
  }
  public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b){return Optional.empty();}
  public boolean anyActiveRound(){return false;}
  public void validate(SourceOpenerQueue.Binding b){ }
  public void open(SourceOpenerQueue.Binding b,int seconds){ }
 }

 @Test void divergedLogIsASingleLineEvenWhenTheReasonContainsANewline()throws Exception {
  var ledger=new DivergedLedger();
  var capability=ready(7001);
  var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   queue.enqueue(capability,binding(capability));
   queue.tick();
  }
  var line=logs.stream().filter(l->l.contains("opened_elsewhere_diverged")).findFirst().orElseThrow(()->new AssertionError(logs.toString()));
  assertEquals(1,line.lines().count(),line);
  assertTrue(line.contains("expectedPin="),line);
  assertTrue(line.contains("receiptPin="),line);
  assertTrue(line.contains("\\n"),"newlines must be escaped, not dropped: "+line);
  assertFalse(line.contains("\n"),line);
  assertFalse(line.contains("\r"),line);
  for(String record:logs)assertEquals(1,record.lines().count(),record);
 }

 @Test void identityMismatchLogIsASingleLineEvenWhenTheReasonContainsANewline()throws Exception {
  var ledger=new DivergedLedger();
  ledger.kind=SourceOpenerQueue.ReceiptKind.identity_mismatch;
  var capability=ready(7002);
  var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   queue.enqueue(capability,binding(capability));
   queue.tick();
   assertEquals(1,queue.identityMismatches().size(),queue.snapshot().toString());
  }
  var line=logs.stream().filter(l->l.contains("IDENTITY MISMATCH")).findFirst().orElseThrow(()->new AssertionError(logs.toString()));
  assertEquals(1,line.lines().count(),line);
  assertTrue(line.contains("expectedPin="),line);
  assertTrue(line.contains("receiptPin="),line);
  assertTrue(line.contains("\\n"),"newlines must be escaped, not dropped: "+line);
  assertFalse(line.contains("\n"),line);
  for(String record:logs)assertEquals(1,record.lines().count(),record);
 }

 /** One milestone's predecessor is corrupt; the others are sound. */
 static class LineageLedger implements SourceOpenerQueue.Ledger {
  final Set<Long> corrupt;final Set<String> opened=new LinkedHashSet<>();
  LineageLedger(Set<Long> corrupt){this.corrupt=corrupt;}
  public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b)throws IOException {
   if(corrupt.contains(b.number()))throw new SourceOpenerQueue.LineageMismatch("milestone predecessor lineage mismatch");
   return b;
  }
  public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b) {
   return opened.contains(b.roundId())?Optional.of(new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false)):Optional.empty();
  }
  public boolean anyActiveRound(){return !opened.isEmpty();}
  public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){return false;}
  public void validate(SourceOpenerQueue.Binding b){ }
  public void openAt(SourceOpenerQueue.Binding b,Instant deadline){open(b,120);}
  public void open(SourceOpenerQueue.Binding b,int seconds){opened.add(b.roundId());}
 }

 @Test void oneCorruptedHeadBlocksOnlyItsOwnRowAndNeverWedgesTheQueue()throws Exception {
  // The corrupted row must sort FIRST, so a `return` in the catch starves the rows behind it.
  // ordered() sorts by eventAt, then kind, repo, number, sourceId, round: 7001 is the lowest
  // number, so the corrupted row is the one the opening loop reaches first on every tick.
  var ledger=new LineageLedger(Set.of(7001L));
  var corrupted=ready(7001);var first=ready(7002);var second=ready(7003);
  var bad=binding(corrupted);var good1=binding(first);var good2=binding(second);
  var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   for(var capability:List.of(corrupted,first,second))queue.enqueue(capability,binding(capability));
   assertEquals(bad.roundId(),queue.snapshot().getFirst().binding().roundId(),
     "the corrupted row must be first in queue order for this test to prove anything");
   // The corrupted row must not make tick() throw, and the sound rows must still progress.
   // The first tick must block the corrupted row AND still open a sound round, because the catch
   // continues the loop instead of returning. With a `return` this first tick opens nothing.
   // It also reports the failure, so an opened round never hides the blocked one.
   assertEquals("blocked",assertDoesNotThrow(queue::tick),
     "the first tick must report the corrupted row");
   assertEquals(Set.of(good1.roundId(),good2.roundId()),ledger.opened,"and still open every sound round");
   for(int i=0;i<4;i++)assertDoesNotThrow(queue::tick,"a corrupted head must never be fatal for the queue");
   var byRound=new HashMap<String,SourceOpenerQueue.Row>();
   for(var row:queue.snapshot())byRound.put(row.binding().roundId(),row);
   var blocked=byRound.get(bad.roundId());
   assertEquals(SourceOpenerQueue.State.blocked,blocked.state(),byRound.toString());
   assertEquals("milestone_lineage_mismatch",blocked.reason(),byRound.toString());
   for(var sound:List.of(good1,good2))
    assertNotEquals("milestone_lineage_mismatch",byRound.get(sound.roundId()).reason(),
      "a sound row must not inherit another row's lineage failure");
   // The point of the fix: the OTHER rows really open. A `return` instead of `continue` in the
   // catch would abandon the loop at the corrupted row and leave these two unopened, failing here.
   // The queue serializes submissions, so both sound rounds reaching the ledger proves the loop
   // carried on past the blocked row across ticks.
   assertEquals(Set.of(good1.roundId(),good2.roundId()),ledger.opened,
     "both sound rows must actually open despite the corrupted head: "+byRound);
   assertFalse(ledger.opened.contains(bad.roundId()),"the corrupted row must never be submitted");
   for(var sound:List.of(good1,good2)) {
    var state=byRound.get(sound.roundId()).state();
    assertTrue(state==SourceOpenerQueue.State.proven_open||state==SourceOpenerQueue.State.completed,
      "a sound row must reach a proven state, was "+state+" for "+sound.roundId());
   }
  }
 }

 /** Reports a changed predecessor first, then fails lineage, exercising the retryHead catch. */
 static final class UncertainLineageLedger implements SourceOpenerQueue.Ledger {
  boolean failLineage;int prepares;
  public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b)throws IOException {
   prepares++;
   if(failLineage)throw new SourceOpenerQueue.LineageMismatch("milestone predecessor lineage mismatch");
   return b;
  }
  public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b){return Optional.empty();}
  public boolean anyActiveRound(){return false;}
  public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){return false;}
  public void validate(SourceOpenerQueue.Binding b){ }
  public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {open(b,120);}
  public void open(SourceOpenerQueue.Binding b,int seconds)throws IOException {throw new IOException("lost ack");}
 }

 @Test void lineageMismatchDuringUncertainRetryBlocksOnlyThatRowAndIsNotFatal()throws Exception {
  // Drive the row to submission_uncertain, then make prepare() fail lineage so the retryHead path
  // takes the LineageMismatch catch rather than the tick() one.
  var ledger=new UncertainLineageLedger();
  var capability=ready(7004);
  var binding=binding(capability);
  var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   queue.enqueue(capability,binding);
   assertThrows(IOException.class,queue::tick,"the lost ack must surface once");
   assertEquals(SourceOpenerQueue.State.submission_uncertain,queue.snapshot().getFirst().state());
   ledger.failLineage=true;
   assertDoesNotThrow(queue::tick,"a lineage mismatch on the uncertain retry path must not be fatal");
   var row=queue.snapshot().getFirst();
   assertEquals(SourceOpenerQueue.State.blocked,row.state(),row.toString());
   assertEquals("milestone_lineage_mismatch",row.reason(),row.toString());
   // Blocked rows are never resubmitted or upgraded on later ticks.
   int before=ledger.prepares;
   assertDoesNotThrow(queue::tick);
   assertEquals(SourceOpenerQueue.State.blocked,queue.snapshot().getFirst().state());
   assertEquals(before,ledger.prepares,"a blocked row must not be prepared again");
  }
 }
}
