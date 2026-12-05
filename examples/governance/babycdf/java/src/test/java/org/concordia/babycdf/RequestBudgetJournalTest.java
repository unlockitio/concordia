// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
class RequestBudgetJournalTest {
 @TempDir Path root;
 @Test void unknownOldJournalCollectsOnceAndWatermarkSurvivesRestart()throws Exception {
  var time=Instant.parse("2026-11-23T00:00:00Z");
  var journal=new SourceCollectionJournal(root.toRealPath(),"collection.json");
  assertFalse(journal.unchanged(1,time));journal.collected(1,time);
  var restarted=new SourceCollectionJournal(root.toRealPath(),"collection.json");
  assertTrue(restarted.unchanged(1,time));assertFalse(restarted.unchanged(1,time.plusSeconds(1)));assertFalse(restarted.unchanged(2,time));
 }
 @Test void manifestIdentityAndObservationSurviveRestart()throws Exception {
  var at=Instant.parse("2026-11-23T00:00:00Z");var journal=new SourceCollectionJournal(root.toRealPath(),"manifest.json");
  assertFalse(journal.manifestUnchanged("none"));journal.manifest("a".repeat(64));journal.collected(1,at,at);
  var restart=new SourceCollectionJournal(root.toRealPath(),"manifest.json");assertTrue(restart.manifestUnchanged("a".repeat(64)));assertFalse(restart.manifestUnchanged("b".repeat(64)));assertEquals(at,restart.observed(1));
 }
 @Test void malformedAndDuplicateWatermarksAreFatal()throws Exception {
  for(String value:new String[]{"{}","[\"babycdf-source-collection/v1\",{\"1\":\"invalid\"}]","[\"babycdf-source-collection/v1\",{\"1\":\"2026-11-23T00:00:00Z\",\"1\":\"2026-11-23T00:00:00Z\"}]"}){
   Files.writeString(root.resolve("collection.json"),value);
   assertThrows(java.io.IOException.class,()->new SourceCollectionJournal(root.toRealPath(),"collection.json"));
  }
 }
}
