// SPDX-License-Identifier: Apache-2.0
package org.concordia.api;

import org.junit.jupiter.api.Test;
import static org.concordia.api.Interfaces.*;
import static org.junit.jupiter.api.Assertions.*;

class AuthoritativeInterfacesTest {
    @Test void selectorsNameAuthoritativePackages() {
        assertEquals("cap-governance-execution-v1:Cap.Governance.ExecutionV1:ExternalAction", Kind.resolve("governance", "external-actions").selector);
        assertEquals("cap-governance-voting-v1:Cap.Governance.VotingV1:Voting", Kind.resolve("governance", "voting").selector);
        assertEquals("cap-governance-vote-v1:Cap.Governance.VoteV1:VoteRecord", Kind.VOTE_RECORD.selector);
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> Kind.resolve("governance", "vote-topics"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> Kind.resolve("governance", "executables"));
    }
}
