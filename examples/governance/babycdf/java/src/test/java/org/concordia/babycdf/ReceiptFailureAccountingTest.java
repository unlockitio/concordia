package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A vote the ledger has confirmed must stay reported even when the LOCAL receipt write fails.
 * The outcome is still BLOCKED and nothing is resubmitted, but the confirmed observation must
 * appear in the per-voter accounting, or the following cycle would misclassify a newly cast vote
 * as merely already recorded. Drives the real service, never a hand-built outcome.
 */
class ReceiptFailureAccountingTest {
 /** Receipt writes always fail; intent recording keeps working, as in the Stage 5 fixture. */
 static final class FailingReceipts extends DelegatedVoteJournal {
  FailingReceipts(Path root){super(root);}
  @Override public void recordReceipt(String commandId,String ballotCid)throws IOException {
   throw new IOException("receipt device unavailable");
  }
 }
 Path journalDirectory()throws IOException {
  return Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")),"delegated-receipt-");
 }

 @Test void castConfirmedThenReceiptFailureStillReportsTheVoteAsNewlyRegistered()throws Exception {
  Path journal=journalDirectory();
  var wire=new DelegatedVoteServiceTest.Wire();
  var failing=new FailingReceipts(journal);
  var adapter=new DelegatedVoteLedger("opener","opener",Set.of(),"package","user",wire,failing);
  var service=new DelegatedVoteService(adapter,failing);
  var outcome=service.record("opener","auth","proposal",wire.f.config,
    wire.f.input("p1",AttributedVoteInputs.Choice.YES));
  // The protections are unchanged: BLOCKED, with the receipt-durability reason, one cast only.
  assertEquals(DelegatedVoteService.Status.BLOCKED,outcome.status());
  assertTrue(outcome.reason().contains("receipt not durable"),outcome.reason());
  assertEquals(1,wire.submissions,"the cast actually landed on the ledger");
  // The confirmed ledger observation must not be lost from the accounting.
  assertEquals(List.of("p1"),outcome.newlyRegisteredVoters(),"a confirmed cast is reported as new");
  assertTrue(outcome.previouslyRecordedVoters().isEmpty());
  assertEquals(List.of("p1"),outcome.recordedVoters());
  // Visible as registered_now=1 in this cycle, not as zero.
  var cycle=new DelegatedVoteScanner.Result(List.of(new DelegatedVoteScanner.TopicOutcome(
    "round",outcome.status(),outcome.reason(),outcome.recordedVoters(),1,List.of(),
    outcome.newlyRegisteredVoters(),outcome.previouslyRecordedVoters())));
  assertTrue(cycle.visibility().contains("votes_registered_now=1"),cycle.visibility());
  assertTrue(cycle.visibility().contains("votes_already_recorded=0"),cycle.visibility());

  // THE CYCLE AFTER: a working journal reconciles from the ledger receipt. The vote must not be
  // counted as new again, and must never be resubmitted.
  var afterRestart=new DelegatedVoteService(adapter,new DelegatedVoteJournal(journal));
  var next=afterRestart.record("opener","auth","proposal",wire.f.config,
    wire.f.input("p1",AttributedVoteInputs.Choice.YES));
  assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,next.status());
  assertTrue(next.newlyRegisteredVoters().isEmpty(),"the next cycle must not recount the vote as new");
  assertEquals(List.of("p1"),next.previouslyRecordedVoters());
  assertEquals(1,wire.submissions,"a lost receipt write must never cause a duplicate cast");
 }

 @Test void reconcileBranchReceiptFailureStillReportsThePreviouslyRecordedVote()throws Exception {
  Path journal=journalDirectory();
  var wire=new DelegatedVoteServiceTest.Wire();
  // First, land the vote with a working journal so a ledger receipt exists.
  var working=new DelegatedVoteJournal(journal);
  var adapter=new DelegatedVoteLedger("opener","opener",Set.of(),"package","user",wire,working);
  assertEquals(DelegatedVoteService.Status.RECORDED,
    new DelegatedVoteService(adapter,working).record("opener","auth","proposal",wire.f.config,
      wire.f.input("p1",AttributedVoteInputs.Choice.YES)).status());
  assertEquals(1,wire.submissions);
  // Now a fresh journal directory makes the local receipt absent while the ledger still holds
  // the vote, and receipt writes fail. This is the reconcile branch's failure path.
  Path lostJournal=journalDirectory();
  var failing=new FailingReceipts(lostJournal);
  var reconciling=new DelegatedVoteLedger("opener","opener",Set.of(),"package","user",wire,failing);
  var outcome=new DelegatedVoteService(reconciling,failing).record("opener","auth","proposal",
    wire.f.config,wire.f.input("p1",AttributedVoteInputs.Choice.YES));
  assertEquals(DelegatedVoteService.Status.BLOCKED,outcome.status());
  assertTrue(outcome.reason().contains("receipt not durable"),outcome.reason());
  // The ledger-confirmed vote is reported as previously recorded, never dropped to zero.
  assertEquals(List.of("p1"),outcome.previouslyRecordedVoters());
  assertTrue(outcome.newlyRegisteredVoters().isEmpty(),"nothing was cast in this pass");
  assertEquals(List.of("p1"),outcome.recordedVoters());
  assertEquals(1,wire.submissions,"the reconcile branch must never resubmit");
  var afterRestart=new DelegatedVoteService(reconciling,new DelegatedVoteJournal(lostJournal));
  var next=afterRestart.record("opener","auth","proposal",wire.f.config,
    wire.f.input("p1",AttributedVoteInputs.Choice.YES));
  assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,next.status());
  assertTrue(next.newlyRegisteredVoters().isEmpty(),"the following cycle must not count this vote as new");
  assertEquals(List.of("p1"),next.previouslyRecordedVoters());
  assertEquals(List.of("p1"),next.recordedVoters());
  assertEquals(1,wire.submissions,"a failed reconcile receipt write must never cause a duplicate cast");
 }

 @Test void receiptFailureNeverFabricatesAVoteThatDidNotLand()throws Exception {
  Path journal=journalDirectory();
  var wire=new DelegatedVoteServiceTest.Wire();
  // Intent persistence fails, so no RPC is attempted and nothing may be reported as registered.
  var refusing=new DelegatedVoteJournal(journal,(root,name,payload)->{throw new IOException("disk full");});
  var adapter=new DelegatedVoteLedger("opener","opener",Set.of(),"package","user",wire,refusing);
  var outcome=new DelegatedVoteService(adapter,refusing).record("opener","auth","proposal",
    wire.f.config,wire.f.input("p1",AttributedVoteInputs.Choice.YES));
  assertEquals(DelegatedVoteService.Status.BLOCKED,outcome.status());
  assertEquals(0,wire.submissions,"no RPC may be attempted when intent is not durable");
  assertTrue(outcome.newlyRegisteredVoters().isEmpty(),"an unlanded vote is never reported as registered");
  assertTrue(outcome.previouslyRecordedVoters().isEmpty());
  assertTrue(outcome.recordedVoters().isEmpty());
 }
}
