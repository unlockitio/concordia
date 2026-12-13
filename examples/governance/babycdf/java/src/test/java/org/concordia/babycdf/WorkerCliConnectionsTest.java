// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCliConnectionsTest {
    @TempDir Path root;
    @Test void openerCliCreatesReceiptThroughInjectedGuardedConnections() throws Exception {
        String pkg = "a".repeat(64);
        var fixture = new SourceOpenerRealProofFixture(root.toRealPath());
        fixture.initialize();
        var credential = fixture.createdRows("SourceObservationCredential").getFirst();
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO,"gov","opener",pkg,pkg,"proposals",0,50,"ALL");
        var manifest = CatalogueCohortManifest.create(context,new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp",1,"d".repeat(64),false,true),List.of(
                        new CatalogueGenerationView.Source(184,credential.getContractId(),IntakeLedger.text(credential.getCreateArguments(),"fingerprint")))));
        Path file = root.resolve("cli-cohort");
        CatalogueCohortManifest.persist(file,manifest);
        String[] args = {"--cohort", "6865", "opener", pkg, pkg, "gov", "user", root.toRealPath().toString(),
                file.toString(), "proposals", "0", "50", "ALL"};
        var server = new SourceCatalogueLedgerTest.Server();
        for (var event : fixture.createdRows("SourceObservationCredential")) server.active.add(event.toBuilder()
                .setTemplateId(IntakeLedger.id(pkg, SourceOpenerLedger.CREDENTIAL, "SourceObservationCredential"))
                .addWitnessParties("opener").build());
        var effectsBefore = fixture.createdRows("AgendaProposal").size();
        RoundOpenerCli.run(args, Map.of("INTAKE_LIFECYCLE", "batch"), new RoundOpenerCli.Connections() {
            public java.time.Clock clock() { return java.time.Clock.fixed(java.time.Instant.parse("2026-11-23T00:00:00Z"), java.time.ZoneOffset.UTC); }
            public SourceEvidenceCollector collector(Map<String,String> environment, java.time.Clock clock) throws java.io.IOException {
                try { return fixture.collector(); } catch (Exception failure) { throw new java.io.IOException(failure); }
            }
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) {
                return new SourceCatalogueLedger(o,d,i,u,j,server);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory,int p,String o,String i,String d,String g,String u,Path j) {
                var proofs = new IntakeLedger(o,i,d,g,u,j,r->{},(party,module,entity)->fixture.createdRows(entity),false);
                return factory.opener(o,i,g,u,fixture.rpc(),proofs);
            }
        });
        assertEquals(0,effectsBefore);
        assertEquals(1, fixture.createdRows("AgendaProposal").size());
        assertEquals(1, fixture.createdRows("AgendaRoundReceipt").size());
        assertEquals(manifest,CatalogueCohortManifest.read(file,context));
    }

    @Test void contextRejectionPrecedesEveryConnectionFactory() throws Exception {
        String pkg = "a".repeat(64);
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, "gov", "owner",
                pkg, pkg, "proposals", 0, 50, "ALL");
        var manifest = CatalogueCohortManifest.create(context, new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp", 1, "b".repeat(64), false, true), List.of()));
        Path file = root.resolve("cohort");
        CatalogueCohortManifest.persist(file, manifest);
        String[] args = {"--cohort", "6865", "owner", pkg, pkg, "wrong-governor", "user", root.toRealPath().toString(),
                file.toString(), "proposals", "0", "50", "ALL"};
        assertThrows(java.io.IOException.class, () -> RoundOpenerCli.run(args, Map.of(), new RoundOpenerCli.Connections() {
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) { fail("catalogue reached"); return null; }
            public SourceOpenerLedger opener(WorkerRoleFactory f,int p,String o,String i,String d,String g,String u,Path j) { fail("opener reached"); return null; }
        }));
        assertThrows(java.io.IOException.class, () -> VoteImporterCli.run(args, Map.of(), new VoteImporterCli.Connections() {
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) { fail("catalogue reached"); return null; }
            public DelegatedVoteRpc delegated(WorkerRoleFactory f,int p,String i) { fail("delegated reached"); return null; }
        }));
        assertThrows(java.io.IOException.class, () -> HistoricalAttestorCli.run(args, Map.of(), new HistoricalAttestorCli.Connections() {
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) { fail("catalogue reached"); return null; }
            public ServiceLedgerRpc service(WorkerRoleFactory f,int p,String o,String i) { fail("service reached"); return null; }
        }));
    }
}
