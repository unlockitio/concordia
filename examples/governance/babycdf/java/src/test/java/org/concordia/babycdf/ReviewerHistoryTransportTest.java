package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
class ReviewerHistoryTransportTest {
 static final String PKG="a".repeat(64),MODULE="Cap.Examples.BabyCdf.RuleVote";
 static EventOuterClass.CreatedEvent proposal()throws Exception {
  var now=Instant.parse("2026-11-23T00:00:00Z");var observation=new SourceObservation(475,SourceObservation.Kind.PROPOSAL,"https://github.com/"+ConcordiaDemoScope.REPO+"/pull/475","Concordia",SourceObservation.hash("body"),"closed",now,now,null,"",false,SourceObservation.hash("body"),false);var o=observation(observation);String fingerprint=SourceCatalogueDigest.digest(o.getRecord());
  var pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("ProposalPin").setValue(record("headCommit",text("b".repeat(40)),"files",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder().addElements(record("path",text("proposals/concordia-new.md"),"blob",text("c".repeat(40))))).build()))).build();
  var snapshot=record("sourceCid",ValueOuterClass.Value.newBuilder().setContractId("credential").build(),"opener",party(),"observation",o,"fingerprint",text(fingerprint),"version",integer(1),"previousDigest",none(),"evidenceDigest",text(observation.bodySha256()),"pin",pin,"roundId",text("round"),"originalProposal",integer(475),"previousRound",none());
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("proposal").setTemplateId(IntakeLedger.id(PKG,MODULE,"AgendaProposal")).addSignatories("opener").addWitnessParties("opener").setCreateArguments(record("opener",party(),"roundId",text("round"),"subject",record("url",text(observation.url()),"body",text(fingerprint)),"sourceSnapshot",some(snapshot)).getRecord()).build();
 }
 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}
 static ValueOuterClass.Value none(){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();}
 static ValueOuterClass.Value some(ValueOuterClass.Value value){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(value)).build();}
 static EventOuterClass.Event resolution(String cid,String outcome){
  var verdict=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor(outcome.startsWith("Decided")?"Decided":outcome).setValue(outcome.startsWith("Decided")?ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor(outcome.substring(7))).build():ValueOuterClass.Value.getDefaultInstance())).build();
  return EventOuterClass.Event.newBuilder().setExercised(EventOuterClass.ExercisedEvent.newBuilder().setContractId("governor").setTemplateId(IntakeLedger.id(PKG,MODULE,"AgendaGovernor")).setChoice("ResolveAgenda").addActingParties("opener").setChoiceArgument(record("proposalCid",ValueOuterClass.Value.newBuilder().setContractId(cid).build())).setExerciseResult(record("verdict",verdict))).build();
 }
 @Test void productionHistoryPagesAboveThousandAndDecodesTerminalProof()throws Exception {
  for(String outcome:List.of("DecidedYes","DecidedNo","Undecided","Lapsed"))run(outcome,"proposal",false,false,outcome);
 }
 @Test void missingWrongRoundConflictingMalformedAndPrunedStayUnknown()throws Exception {
  run("DecidedYes","another-round",false,false,"UNKNOWN");run("invalid","proposal",false,false,"UNKNOWN");run("DecidedYes","proposal",true,false,"UNKNOWN");run("DecidedYes","proposal",false,true,"UNKNOWN");run("missing","proposal",false,false,"UNKNOWN");
 }
 static void run(String outcome,String cid,boolean conflict,boolean pruned,String expected)throws Exception {
  var created=proposal();var agenda=IntegratedAgendaSnapshot.decode(created);var pages=new java.util.concurrent.atomic.AtomicInteger();
  var server=io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forPort(0).addService(new StateServiceGrpc.StateServiceImplBase(){
   public void getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest request,StreamObserver<StateServiceOuterClass.GetLedgerEndResponse> response){response.onNext(StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(2001).build());response.onCompleted();}
   public void getActiveContracts(StateServiceOuterClass.GetActiveContractsRequest request,StreamObserver<StateServiceOuterClass.GetActiveContractsResponse> response){response.onCompleted();}
  }).addService(new UpdateServiceGrpc.UpdateServiceImplBase(){
   public void getUpdates(UpdateServiceOuterClass.GetUpdatesRequest request,StreamObserver<UpdateServiceOuterClass.GetUpdatesResponse> response){
    pages.incrementAndGet();if(pruned){response.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());return;}
    assertTrue(request.getEndInclusive()-request.getBeginExclusive()<=1000);assertEquals(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS,request.getUpdateFormat().getIncludeTransactions().getTransactionShape());
    var tx=TransactionOuterClass.Transaction.newBuilder().setOffset(request.getEndInclusive()).setUpdateId("update-"+request.getEndInclusive());
    if(request.getBeginExclusive()==0)tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(created));
    if(request.getEndInclusive()==2001&&!outcome.equals("missing")){tx.addEvents(resolution(cid,outcome));if(conflict)tx.addEvents(resolution(cid,"DecidedNo"));}
    response.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(tx).build());response.onCompleted();
   }
  }).build().start();
  try{var gateway=new Reviewer.LocalSandboxGateway(server.getPort(),"opener",PKG);assertEquals("UNKNOWN",gateway.roundOutcome(agenda));if(!pruned){assertEquals("UNKNOWN",gateway.roundOutcome(agenda));assertEquals(expected,gateway.roundOutcome(agenda));assertEquals(3,pages.get());}}
  finally{server.shutdownNow();server.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);}
 }
}
