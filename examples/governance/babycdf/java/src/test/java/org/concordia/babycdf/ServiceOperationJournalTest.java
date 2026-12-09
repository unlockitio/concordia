// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class ServiceOperationJournalTest {
    @TempDir Path root;

    @Test void restartNeverAuthorizesSecondTransmission() throws Exception {
        var payload = "exact command".getBytes(StandardCharsets.UTF_8);
        var id = ServiceOperationJournal.resolveIdentity("proposal", "governor", "opener");
        assertTrue(new ServiceOperationJournal(root).recordIntent(id, payload));
        assertFalse(new ServiceOperationJournal(root).recordIntent(id, payload));
        assertThrows(java.io.IOException.class, () -> new ServiceOperationJournal(root)
                .recordIntent(id, "changed command".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void identitiesSeparateRolesAndAuthorities() {
        var resolve = ServiceOperationJournal.resolveIdentity("cid", "gov", "opener");
        assertNotEquals(resolve, ServiceOperationJournal.executeIdentity("cid", "opener"));
        assertNotEquals(resolve, ServiceOperationJournal.resolveIdentity("cid", "other", "opener"));
        assertNotEquals(resolve, ServiceOperationJournal.resolveIdentity("cid", "gov", "other"));
        assertEquals(ServiceOperationJournal.executeIdentity("cid", "opener"),
                ServiceOperationJournal.executeIdentity("cid", "opener"));
    }

    @Test void receiptRequiresExistingIntentAndCannotChange() throws Exception {
        var journal = new ServiceOperationJournal(root);
        var id = ServiceOperationJournal.executeIdentity("execution", "opener");
        assertThrows(java.io.IOException.class, () -> journal.recordReceipt(id, "proof"));
        assertTrue(journal.recordIntent(id, new byte[]{1}));
        journal.recordReceipt(id, "actual exercise result");
        journal.recordReceipt(id, "actual exercise result");
        assertThrows(java.io.IOException.class, () -> journal.recordReceipt(id, "other result"));
    }
}
