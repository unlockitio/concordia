package org.concordia.babycdf;
import com.daml.ledger.api.v2.EventOuterClass;
import java.util.Locale;

/** Presentation categories only; callers retain the original decoder and failure semantics. */
final class ReviewerSkipReason {
 private ReviewerSkipReason(){}
 static String rejected(EventOuterClass.CreatedEvent event,Exception failure) {
  try {
   var args=event.getCreateArguments();
   String url=IntakeLedger.text(IntakeLedger.field(args,"subject").getRecord(),"url");
   if(foreign(url))return "foreign_repository";
   var snapshot=IntakeLedger.field(args,"sourceSnapshot");
   if(snapshot.hasOptional()&&snapshot.getOptional().hasValue()) {
    var observation=IntakeLedger.field(snapshot.getOptional().getValue().getRecord(),"observation").getRecord();
    if(foreign(IntakeLedger.text(observation,"sourceUrl")))return "foreign_repository";
   }
  }catch(Exception ignored){ }
  String message=String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
  if(message.contains("lineage")||message.contains("original identity")||message.contains("previous round"))return "lineage_mismatch";
  if(message.contains("pin")||message.contains("immutable head")||message.contains("blob")||message.contains("tree")||message.contains("delivery"))return "invalid_pin";
  return "invalid_or_unavailable_round";
 }
 private static boolean foreign(String url) {
  return url.startsWith("https://github.com/")&&!url.startsWith("https://github.com/"+ConcordiaDemoScope.REPO+"/");
 }
}
