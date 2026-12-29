// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/** Receipt-only collision classification, deliberately independent of verifiedOperation. */
final class SourceReceiptClassifier {
 private SourceReceiptClassifier() {}
 /* Pin policy:
  * different constructor: identity mismatch
  * ProposalPin head/files: divergence
  * DeliveryPin comment id/time: identity; commit/digest: divergence
  * BlockedPin reason: divergence (blocked_reason_changed)
  */
 static SourceOpenerQueue.Reconciliation classify(String party,SourceOpenerQueue.Binding b,
   Optional<Instant> deadline,EventOuterClass.CreatedEvent receipt,
   List<EventOuterClass.CreatedEvent> proposals,Optional<ValueOuterClass.Value> previousDigest)throws IOException {
  var r=receipt.getCreateArguments();
  var copied=SourceSnapshotWire.expand(IntakeLedger.field(r,"sourceSnapshot").getOptional().getValue().getRecord());
  var observation=IntakeLedger.field(copied,"observation").getRecord();
  var expected=SourceOpenerLedger.pin(b);var actual=IntakeLedger.field(copied,"pin");
  String url="https://github.com/"+b.repo()+(b.kind().equals("proposal")?"/pull/":"/issues/")+b.number();
  var fields=new ArrayList<String>();
  check(fields,"signatories",receipt.getSignatoriesList().equals(List.of(party)));
  check(fields,"opener",party.equals(IntakeLedger.field(r,"opener").getParty()));
  check(fields,"proposer",party.equals(IntakeLedger.field(r,"proposer").getParty()));
  check(fields,"snapshot.opener",party.equals(IntakeLedger.field(copied,"opener").getParty()));
  check(fields,"baseVersion",IntakeLedger.number(r,"baseVersion")==0);
  check(fields,"roundId",IntakeLedger.text(r,"roundId").equals(b.roundId()));
  check(fields,"snapshot.roundId",IntakeLedger.text(copied,"roundId").equals(b.roundId()));
  check(fields,"observation.kind",IntakeLedger.field(observation,"kind").getEnum().getConstructor().equals(b.kind().equals("proposal")?"SourceProposal":"SourceMilestone"));
  check(fields,"observation.number",IntakeLedger.number(observation,"number")==b.number());
  check(fields,"observation.sourceUrl",IntakeLedger.text(observation,"sourceUrl").equals(url));
  check(fields,"originalProposal",IntakeLedger.number(copied,"originalProposal")== (b.kind().equals("proposal")?b.number():Long.parseLong(b.amendmentOriginal())));
  check(fields,"previousRound",equal(IntakeLedger.field(copied,"previousRound"),SourceOpenerLedger.optionalText(b.previousRound())));
  check(fields,"pin.constructor",actual.hasVariant()&&actual.getVariant().getConstructor().equals(expected.getVariant().getConstructor()));
  if(actual.hasVariant()&&actual.getVariant().getConstructor().equals("DeliveryPin")&&expected.getVariant().getConstructor().equals("DeliveryPin")) {
   var a=actual.getVariant().getValue().getRecord();var e=expected.getVariant().getValue().getRecord();
   check(fields,"pin.voteCommentId",IntakeLedger.number(a,"voteCommentId")==IntakeLedger.number(e,"voteCommentId"));
   check(fields,"pin.voteCommentAt",equal(IntakeLedger.field(a,"voteCommentAt"),IntakeLedger.field(e,"voteCommentAt")));
  }
  String ours=normalize(expected).toString(),theirs=normalize(actual).toString();
  if(!fields.isEmpty())return new SourceOpenerQueue.Reconciliation(SourceOpenerQueue.ReceiptKind.identity_mismatch,null,"identity_mismatch",ours,theirs,fields);
  boolean pinChanged=!equal(expected,actual);
  boolean diverged=pinChanged||!IntakeLedger.text(copied,"fingerprint").equals(b.fingerprint())
   ||IntakeLedger.number(copied,"version")!=b.version()||!IntakeLedger.field(copied,"sourceCid").getContractId().equals(b.credentialCid())
   ||!IntakeLedger.text(copied,"evidenceDigest").equals(b.evidenceDigest())||!IntakeLedger.text(observation,"bodySha256").equals(b.evidenceDigest())
   ||!equal(IntakeLedger.field(r,"agenda"),SourceOpenerLedger.agenda(b));
  if(previousDigest.isPresent())diverged|=!equal(IntakeLedger.field(copied,"previousDigest"),previousDigest.get());
  if(proposals.size()>1)throw new IOException("duplicate active proposal for round");
  String closes="",cid="";boolean differentDeadline=false;
  if(!proposals.isEmpty()) {
   var p=proposals.getFirst();cid=p.getContractId();var actual_=ServiceLedgerValues.closesAt(p.getCreateArguments());
   // An External round keeps the source close time it was opened with; a later source closure is not a collision.
   if(SourceOpenerQueue.external(b))closes=actual_.map(Instant::toString).orElse("");
   else {
    Instant actualDeadline=actual_.orElseThrow(()->new IOException("active proposal lacks authoritative deadline"));
    closes=actualDeadline.toString();differentDeadline=deadline.isPresent()&&!deadline.get().equals(actualDeadline);
   }
  }
  var kind=diverged?SourceOpenerQueue.ReceiptKind.diverged:differentDeadline?SourceOpenerQueue.ReceiptKind.opened_elsewhere:SourceOpenerQueue.ReceiptKind.exact;
  String reason=pinChanged&&actual.getVariant().getConstructor().equals("BlockedPin")?"blocked_reason_changed":"";
  return new SourceOpenerQueue.Reconciliation(kind,new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),proposals.isEmpty(),cid,closes),reason,ours,theirs);
 }
 private static void check(List<String> fields,String field,boolean matches){if(!matches)fields.add(field);}
 private static boolean equal(ValueOuterClass.Value a,ValueOuterClass.Value b){return normalize(a).equals(normalize(b));}
 private static ValueOuterClass.Value normalize(ValueOuterClass.Value v){
  var b=v.toBuilder();
  if(v.hasRecord()){var r=v.getRecord().toBuilder().clearRecordId().clearFields();for(var f:v.getRecord().getFieldsList())r.addFields(f.toBuilder().setValue(normalize(f.getValue())));b.setRecord(r);}
  else if(v.hasVariant())b.setVariant(v.getVariant().toBuilder().clearVariantId().setValue(normalize(v.getVariant().getValue())));
  else if(v.hasEnum())b.setEnum(v.getEnum().toBuilder().clearEnumId());
  else if(v.hasOptional()&&v.getOptional().hasValue())b.setOptional(v.getOptional().toBuilder().setValue(normalize(v.getOptional().getValue())));
  else if(v.hasList()){var l=v.getList().toBuilder().clearElements();for(var e:v.getList().getElementsList())l.addElements(normalize(e));b.setList(l);}
  return b.build();
 }
}
