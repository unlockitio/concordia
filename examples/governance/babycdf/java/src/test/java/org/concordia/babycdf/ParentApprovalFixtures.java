package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import java.time.Instant;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * Fixture support for the parent-approval gate. A milestone round opens only once its parent
 * proposal is approved on the demo ledger, so any fixture that expects milestones to open must
 * publish an {@code ApprovedGrantProposal} for the parent the milestone credentials name.
 */
final class ParentApprovalFixtures {
 private ParentApprovalFixtures() {}

 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}

 /**
  * The approval's own source snapshot, which carries the approved proposal number. Ledger
  * timestamps hold microseconds, so a caller's finer-grained clock is truncated here rather than
  * rejected, keeping the fixture usable from tests that pin a nanosecond-precision instant.
  */
 static ValueOuterClass.Value snapshot(long proposalNumber,Instant instant)throws Exception {
  var at=instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
  var o=new SourceObservation(proposalNumber,SourceObservation.Kind.PROPOSAL,
    "https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber,"Parent "+proposalNumber,
    SourceObservation.hash("body"),"open",at,at,null,"",false,SourceObservation.hash("body"),false);
  return record("sourceCid",ValueOuterClass.Value.newBuilder().setContractId("credential-parent-"+proposalNumber).build(),
    "opener",party(),"observation",observation(o),"fingerprint",text("f".repeat(64)),"version",integer(1),
    "previousDigest",SourceOpenerLedger.none(),"evidenceDigest",text(SourceObservation.hash("body")),
    "pin",ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
      .setConstructor("ProposalPin").setValue(record("headCommit",text("a".repeat(40)),
        "files",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build()))).build(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
    "originalProposal",integer(proposalNumber),"previousRound",SourceOpenerLedger.none());
 }

 /** An ApprovedGrantProposal for one parent, exactly as the Executor creates it on execution. */
 static EventOuterClass.CreatedEvent approval(long proposalNumber,Instant at)throws Exception {
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("approved-"+proposalNumber)
    .addSignatories("opener").addWitnessParties("opener").setCreateArguments(record("opener",party(),
      "members",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build(),
      "proposal",record("kind",text("proposal"),
        "url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
        "contentVersion",text("f".repeat(64))),
      "sourceSnapshot",snapshot(proposalNumber,at)).getRecord()).build();
 }
}
