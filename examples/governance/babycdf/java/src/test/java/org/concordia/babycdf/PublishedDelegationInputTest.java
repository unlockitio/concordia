// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PublishedDelegationInputTest {
    @TempDir Path directory;
    Map<String,String> published(String digest) throws Exception {
        var rows=new ArrayList<DelegatedIdentityConfig.Identity>();
        for(int i=0;i<7;i++) rows.add(new DelegatedIdentityConfig.Identity("party"+i,"handle"+i));
        String actual=new DelegatedIdentityConfig(rows).digest();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        Files.writeString(directory.resolve("delegated-identities.json"),json.writeValueAsString(
                Map.of("identities",rows,"configDigest",digest==null?actual:digest)));
        Files.writeString(directory.resolve("delegated-governor"),"governor\n");
        return Map.of("INTAKE_DELEGATED_IDENTITY_FILE",directory.resolve("delegated-identities.json").toString(),
                "INTAKE_GOVERNOR_CID_FILE",directory.resolve("delegated-governor").toString());
    }
    @Test void publishedFilesLoadAndDigestIsVerified() throws Exception {
        var config=DelegatedIdentityFile.configured(published(null));
        assertEquals("governor",config.expectedGovernorCid());
        assertEquals(7,config.identities().size());
        assertThrows(java.io.IOException.class,()->DelegatedIdentityFile.configured(published("0".repeat(64))));
    }
    @Test void stalePinAndMissingFilesFailClosed() throws Exception {
        var environment=new HashMap<>(published(null));
        environment.put("INTAKE_GOVERNOR_CID","foreign");
        assertThrows(java.io.IOException.class,()->DelegatedIdentityFile.configured(environment));
        environment.remove("INTAKE_GOVERNOR_CID");
        environment.put("INTAKE_GOVERNOR_CID_FILE",directory.resolve("missing").toString());
        assertThrows(java.io.IOException.class,()->DelegatedIdentityFile.configured(environment));
    }
    @Test void stalePublishedPinBlocksOnlyDelegatedFactoryAction() throws Exception {
        var environment=published(null);
        Files.writeString(directory.resolve("delegated-governor"),"stale-governor\n");
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        try(var composition=IntakeComposition.configured(environment,"opener","impl","governor","user",directory.toRealPath(),
                ()->{calls.incrementAndGet();return "catalogued";},
                ()->{fail("stale pin must be rejected before RPC");return null;},
                ()->{fail("stale pin must not collect vote evidence");return null;},java.time.Clock.systemUTC())) {
            var cycle=composition.cycle();
            assertFalse(cycle.catalogueFailed());
            assertTrue(cycle.votesFailed());
            assertTrue(composition.voteStatus().contains("running governor"));
            assertEquals(1,calls.get());
        }
    }
    @Test void incrementalPublishedFactoryRecordsExistingGithubVoteAndReconcilesRestart() throws Exception {
        var fixture=new DelegatedVoteCompositionTest(); fixture.root=directory;
        var legacy=fixture.environment();
        var identities=DelegatedIdentityFile.configured(legacy);
        var document=new com.fasterxml.jackson.databind.ObjectMapper();
        Path identity=Path.of(legacy.get(DelegatedIdentityFile.PATH));
        Files.writeString(identity,document.writeValueAsString(Map.of("identities",identities.identities(),"configDigest",identities.digest())));
        Path pin=directory.resolve("delegated-governor"); Files.writeString(pin,"g\n");
        var environment=Map.of(DelegatedIdentityFile.PATH,identity.toString(),"INTAKE_GOVERNOR_CID_FILE",pin.toString(),
                "INTAKE_LIFECYCLE","incremental");
        var wire=fixture.wire("proposal",701); var rpc=fixture.transport(wire,fixture.round("proposal",701));
        for(int restart=0;restart<2;restart++) {
            try(var composition=IntakeComposition.configured(environment,"opener","package","g","user",directory.toRealPath(),
                    ()->"catalogued",()->rpc,()->fixture.collector(701,false,false),
                    java.time.Clock.fixed(DelegatedVoteCompositionTest.AT,java.time.ZoneOffset.UTC))) {
                assertFalse(composition.cycle().votesFailed());
            }
        }
        assertEquals(1,wire.submissions);
    }
    @Test void fullFactoryDoesNotOpenDelegationAdapters() throws Exception {
        var environment=published(null);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var full=new HashMap<>(environment);full.put("INTAKE_LIFECYCLE","full");
        try(var composition=IntakeComposition.configured(full,"opener","impl","governor","user",directory.toRealPath(),
                ()->{calls.incrementAndGet();return "catalogued";},
                ()->{fail("FULL must not open delegated RPC");return null;},
                ()->{fail("FULL must not construct vote evidence");return null;},java.time.Clock.systemUTC())) {
            assertFalse(composition.cycle().catalogueFailed());
            assertEquals(1,calls.get());
        }
    }
}
