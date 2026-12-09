package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

class ReviewerSkipVisibilityTest {
 static EventOuterClass.CreatedEvent snapshotField(EventOuterClass.CreatedEvent event,String name,ValueOuterClass.Value value)throws Exception {
  var args=event.getCreateArguments().toBuilder();
  for(int i=0;i<args.getFieldsCount();i++)if(args.getFields(i).getLabel().equals("sourceSnapshot")) {
   var snapshot=args.getFields(i).getValue().getOptional().getValue().getRecord().toBuilder();
   for(int j=0;j<snapshot.getFieldsCount();j++)if(snapshot.getFields(j).getLabel().equals(name))snapshot.setFields(j,snapshot.getFields(j).toBuilder().setValue(value));
   args.setFields(i,args.getFields(i).toBuilder().setValue(ReviewerAllRoundsTest.some(ValueOuterClass.Value.newBuilder().setRecord(snapshot).build())));
  }
  return event.toBuilder().setCreateArguments(args).build();
 }
 static EventOuterClass.CreatedEvent subjectUrl(EventOuterClass.CreatedEvent event,String url) {
  var args=event.getCreateArguments().toBuilder();
  for(int i=0;i<args.getFieldsCount();i++)if(args.getFields(i).getLabel().equals("subject")) {
   var subject=args.getFields(i).getValue().getRecord().toBuilder();
   for(int j=0;j<subject.getFieldsCount();j++)if(subject.getFields(j).getLabel().equals("url"))subject.setFields(j,subject.getFields(j).toBuilder().setValue(text(url)));
   args.setFields(i,args.getFields(i).toBuilder().setValue(ValueOuterClass.Value.newBuilder().setRecord(subject).build()));
  }
  return event.toBuilder().setCreateArguments(args).build();
 }
 void assertSole(EventOuterClass.CreatedEvent event,String reason,boolean fatal)throws Exception {
  var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(path->{throw new AssertionError("rejected row must not fetch");});
  review.visibilityLog(logs::add);
  var ledger=ReviewerAllRoundsTest.gateway(List.of(event));
  for(int i=0;i<2;i++) {
   if(fatal)assertThrows(IOException.class,()->review.cycle(ledger));
   else assertEquals("IDLE",review.cycle(ledger).path("status").asText());
  }
  assertEquals(1,logs.size(),"same skip must be change-only: "+logs);
  assertTrue(logs.get(0).contains("seen=1"),logs.toString());
  assertTrue(logs.get(0).contains("reviewed=0"),logs.toString());
  assertTrue(logs.get(0).contains(reason+"=1"),logs.toString());
 }
 @Test void soleNoSnapshotIsCountedWithoutTurningItFatal()throws Exception {
  var event=ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO);
  var args=event.getCreateArguments().toBuilder();
  for(int i=0;i<args.getFieldsCount();i++)if(args.getFields(i).getLabel().equals("sourceSnapshot"))args.setFields(i,args.getFields(i).toBuilder().setValue(ReviewerAllRoundsTest.none()));
  assertSole(event.toBuilder().setCreateArguments(args).build(),"no_snapshot",false);
 }
 @Test void soleForeignSubjectStillFailsClosedAndIsCounted()throws Exception {
  assertSole(subjectUrl(ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO),"https://github.com/foreign/repo/pull/2000"),"foreign_repository",true);
 }
 @Test void foreignObservationIsClassifiedBeforeConstructorFailureEscapes()throws Exception {
  var event=ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO);
  var snapshot=IntakeLedger.field(event.getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
  var observation=IntakeLedger.field(snapshot,"observation").getRecord().toBuilder();
  for(int i=0;i<observation.getFieldsCount();i++)if(observation.getFields(i).getLabel().equals("sourceUrl"))observation.setFields(i,observation.getFields(i).toBuilder().setValue(text("https://github.com/foreign/repo/pull/2000")));
  assertSole(snapshotField(event,"observation",ValueOuterClass.Value.newBuilder().setRecord(observation).build()),"foreign_repository",true);
 }
 @Test void soleBrokenLineageStillThrowsAndIsCounted()throws Exception {
  assertSole(snapshotField(ReviewerAllRoundsTest.round(7000,2000L,ConcordiaDemoScope.REPO),"originalProposal",integer(999)),"lineage_mismatch",true);
 }
 @Test void soleInvalidPinStillThrowsAndIsCounted()throws Exception {
  var pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("ProposalPin").setValue(record("headCommit",text("invalid"),"files",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build()))).build();
  assertSole(snapshotField(ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO),"pin",pin),"invalid_pin",true);
 }
 @Test void mixedSkippedAndValidRowsHaveSpecificCounts()throws Exception {
  var valid=ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO);
  var foreign=subjectUrl(ReviewerAllRoundsTest.round(2001,null,ConcordiaDemoScope.REPO),"https://github.com/foreign/repo/pull/2001");
  var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(ReviewerAllRoundsTest.api(Set.of(2000L),new ArrayList<>()));review.visibilityLog(logs::add);
  var result=review.cycle(ReviewerAllRoundsTest.gateway(List.of(valid,foreign)));
  assertEquals("partial",result.path("status").asText());
  assertTrue(logs.get(0).contains("reviewed=1"),logs.toString());
  assertTrue(logs.get(0).contains("foreign_repository=1"),logs.toString());
 }
}
