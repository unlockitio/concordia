// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

class WorkerRoleFactoryTest {
    static final String PKG = "a".repeat(64), ACTOR = "opener";
    @TempDir Path path;
    static WorkerRoleFactory factory(WorkerRole role) { return new WorkerRoleFactory(role, ACTOR, Set.of(), Set.of(PKG)); }

    @Test void actualHistoricalBindingAdapterAllowsOnlyRoundOpener() throws Exception {
        for (var role : WorkerRole.values()) {
            var rpc = new HistoricalRoundBindingLedgerTest.Rpc();
            var ledger = factory(role).binding(rpc, ACTOR, PKG, "user", HistoricalRoundBindingLedgerTest.identity());
            if (role == WorkerRole.ROUND_OPENER) {
                assertTrue(ledger.ensure("round", Set.of("member")).created());
                assertEquals(1, rpc.sent.size());
            } else {
                assertThrows(IOException.class, () -> ledger.ensure("round", Set.of("member")));
                assertEquals(0, rpc.sent.size(), role.toString());
            }
        }
    }

    @Test void actualOpenerAdapterAllowsProposalOnlyForRoundOpener() throws Exception {
        for (var role : WorkerRole.values()) {
            Path journal = Files.createDirectory(path.resolve(role.command()));
            var sample = SourceCatalogueCodecTest.sample();
            var proposal = new SourceObservation(184,SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/184",sample.title(),sample.bodySha256(),
                sample.state(),sample.updatedAt(),sample.observedAt(),null,"",false,sample.bodySha256(),false);
            var observation = observation(proposal);
            String fingerprint = SourceCatalogueDigest.digest(observation.getRecord());
            var credential = EventOuterClass.CreatedEvent.newBuilder().setContractId("credential").addSignatories(ACTOR)
                .setCreateArguments(record("opener",party(ACTOR),"repo",text(REPOSITORY),"observation",observation,
                    "version",integer(1),"fingerprint",text(fingerprint),"previousDigest",SourceOpenerLedger.none()).getRecord()).build();
            var members = List.of("primary-a","primary-b","primary-c","primary-d","primary-e");
            var governor = PrimaryRightsFixtures.governor(EventOuterClass.CreatedEvent.newBuilder().setContractId("gov")
                .addSignatories(ACTOR).setCreateArguments(record("opener",party(ACTOR)).getRecord()).build(),"test-cdf",members);
            Instant now = Instant.parse("2026-11-23T00:00:00Z");
            var rows = new HashMap<String,List<EventOuterClass.CreatedEvent>>();
            rows.put("SourceObservationCredential",List.of(credential)); rows.put("AgendaGovernor",List.of(governor));
            rows.put("RegisteredVotingRight",PrimaryRightsFixtures.rights(ACTOR,"test-cdf",members,now));
            var sent = new ArrayList<CommandServiceOuterClass.SubmitAndWaitRequest>();
            var rpc = new SourceOpenerLedger.Rpc() {
                public Instant now() { return now; }
                public List<EventOuterClass.CreatedEvent> active(String module,String entity) { return rows.getOrDefault(entity,List.of()); }
                public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) { sent.add(request); }
            };
            var proof = new IntakeLedger(ACTOR,PKG,PKG,"gov","user",journal,r->{},(p,m,e)->List.of(),false);
            try (var ledger = factory(role).opener(ACTOR,PKG,"gov","user",rpc,proof)) {
                String pin = "[\""+"b".repeat(40)+"\",[[\"proposals/x\",\"added\",\""+"c".repeat(40)+"\",\"\"]]]";
                var binding = new SourceOpenerQueue.Binding(REPOSITORY,184,"proposal","credential",1,fingerprint,
                    proposal.bodySha256(),"round",now,184,pin,"","");
                if (role == WorkerRole.ROUND_OPENER) { ledger.open(binding,120); assertEquals(1,sent.size()); }
                else { assertThrows(IOException.class,()->ledger.open(binding,120)); assertEquals(0,sent.size(),role.toString()); }
            }
        }
    }
    @Test void foreignRolesCannotReadThroughOpenerBeforeDownstream() throws Exception {
        for (var role : WorkerRole.values()) {
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            var rpc = new SourceOpenerLedger.Rpc() {
                public Instant now() { return Instant.EPOCH; }
                public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
                    reads.incrementAndGet(); return List.of();
                }
                public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) { fail("no submission"); }
            };
            var scoped = factory(role).openerRpc(rpc);
            if (role == WorkerRole.ROUND_OPENER) {
                assertTrue(scoped.active("Cap.Examples.BabyCdf.RuleVote", "AgendaRoundReceipt").isEmpty());
                assertEquals(1, reads.get());
            } else {
                assertThrows(IOException.class, () -> scoped.active("Cap.Examples.BabyCdf.RuleVote", "AgendaRoundReceipt"));
                assertEquals(0, reads.get());
            }
        }
    }

    @Test void roundOpenerAdministrativeChoiceDoesNotGrantCatalogueOwnership() throws Exception {
        var policy = new WorkerCapabilityPolicy(WorkerRole.ROUND_OPENER, ACTOR, Set.of(), Set.of(PKG));
        var checkpoint = IntakeLedger.id(PKG, "Cap.Examples.BabyCdf.SourceCatalogue", "SourceCheckpoint");
        var administrative = CommandsOuterClass.Commands.newBuilder().addActAs(ACTOR).addCommands(
            CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(checkpoint).setContractId("checkpoint").setChoice("RecordClosedWithoutVote"))).build();
        assertDoesNotThrow(() -> policy.authorize(administrative));
        var commit = administrative.toBuilder().setCommands(0, administrative.getCommands(0).toBuilder()
            .setExercise(administrative.getCommands(0).getExercise().toBuilder().setChoice("CommitBatch"))).build();
        assertThrows(IOException.class, () -> policy.authorize(commit));
        var create = CommandsOuterClass.Commands.newBuilder().addActAs(ACTOR).addCommands(
            CommandsOuterClass.Command.newBuilder().setCreate(CommandsOuterClass.CreateCommand.newBuilder()
                .setTemplateId(checkpoint))).build();
        assertThrows(IOException.class, () -> policy.authorize(create));
    }

    static ValueOuterClass.Value party(String value) { return ValueOuterClass.Value.newBuilder().setParty(value).build(); }

    @Test void scopedOpenerRpcRejectsVotesAttestationsAndUnknownTemplatesBeforeDelegate() {
        var sent = new ArrayList<CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return Instant.EPOCH; }
            public List<EventOuterClass.CreatedEvent> active(String module,String entity) { return List.of(); }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) { sent.add(request); }
        };
        var scoped = factory(WorkerRole.ROUND_OPENER).openerRpc(rpc);
        for (var operation : List.of(
                List.of("Cap.Examples.BabyCdf.DelegatedVote","ActiveIntakeAuthorization","RecordDelegatedVote"),
                List.of("Cap.Examples.BabyCdf.HistoricalDecider","ActiveHistoricalDeciderAuthorization","RecordHistoricalDecision"),
                List.of("unknown","NewTemplate","NewChoice"))) {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
                CommandsOuterClass.Commands.newBuilder().addActAs(ACTOR).addCommands(CommandsOuterClass.Command.newBuilder()
                    .setExercise(CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(PKG,operation.get(0),operation.get(1)))
                        .setContractId("cid").setChoice(operation.get(2))))).build();
            assertThrows(IOException.class,()->scoped.submit(request));
        }
        assertTrue(sent.isEmpty());
    }
}
