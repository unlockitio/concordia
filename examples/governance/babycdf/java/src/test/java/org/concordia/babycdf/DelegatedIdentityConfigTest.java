package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class DelegatedIdentityConfigTest {
    private static List<DelegatedIdentityConfig.Identity> identities() {
        var result = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 7; i++) result.add(new DelegatedIdentityConfig.Identity("party" + i, "person" + i));
        return result;
    }
    @Test void sevenDistinctIdentitiesAndExplicitElectorateCheck() {
        var config = new DelegatedIdentityConfig(identities());
        assertEquals(DelegatedIdentityConfig.ElectorateCheck.PENDING_LEDGER_CHECK, config.electorateCheck());
        assertEquals(DelegatedIdentityConfig.ElectorateCheck.MATCHED,
                config.validateElectorate(Set.of("party1", "party2", "party3", "party4", "party5", "party6", "party7")).electorateCheck());
        assertThrows(IllegalArgumentException.class, () -> config.validateElectorate(Set.of("other")));
        assertThrows(IllegalArgumentException.class, () -> new DelegatedIdentityConfig(identities().subList(0, 6)));
        var duplicate = identities();
        duplicate.set(6, new DelegatedIdentityConfig.Identity("party1", "another"));
        assertThrows(IllegalArgumentException.class, () -> new DelegatedIdentityConfig(duplicate));
        duplicate.set(6, new DelegatedIdentityConfig.Identity("party7", "PERSON1"));
        assertThrows(IllegalArgumentException.class, () -> new DelegatedIdentityConfig(duplicate));
    }
    @Test void independentlyAssertedDamlVector() {
        var pairs = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 7; i++) pairs.add(new DelegatedIdentityConfig.Identity(
                "delegated-voter-" + i, i == 1 ? "café😀" : "handle-" + i));
        assertEquals("d4df0afd0c94025d8d1c4dba3d5be5a2de6f2263e442929f8158c37ac2218fa3",
                new DelegatedIdentityConfig(pairs).digest());
    }
    @Test void orderingDoesNotChangeDigestOrPartyText() {
        var original = identities();
        original.set(0, new DelegatedIdentityConfig.Identity("party1 ", "person1"));
        var reverse = new ArrayList<>(original);
        Collections.reverse(reverse);
        var config = new DelegatedIdentityConfig(original);
        assertEquals(config.digest(), new DelegatedIdentityConfig(reverse).digest());
        assertEquals("party1 ", config.partyForHandle("PERSON1").orElseThrow());
        assertNotEquals(config.digest(), new DelegatedIdentityConfig(identities()).digest());
    }
}
