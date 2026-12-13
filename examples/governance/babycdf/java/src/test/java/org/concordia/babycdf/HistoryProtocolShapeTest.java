// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class HistoryProtocolShapeTest {
 @Test void checkpointIsDistinctFromUnsetAndUnsupportedUpdates() {
  assertEquals("UPDATE_NOT_SET",UpdateServiceOuterClass.GetUpdatesResponse.getDefaultInstance().getUpdateCase().name());
  assertEquals("EVENT_NOT_SET",EventOuterClass.Event.getDefaultInstance().getEventCase().name());
  assertNotNull(UpdateServiceOuterClass.GetUpdatesResponse.getDescriptor().findFieldByName("offset_checkpoint"));
 }
}
