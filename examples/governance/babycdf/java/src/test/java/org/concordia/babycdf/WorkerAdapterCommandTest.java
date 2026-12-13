// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerAdapterCommandTest {
    static final String PKG="a".repeat(64);
    @TempDir Path path;
    static CommandsOuterClass.Commands command(String module,String entity,String choice) {
        return CommandsOuterClass.Commands.newBuilder().addActAs("opener").addCommands(
            CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(IntakeLedger.id(PKG,module,entity)).setContractId("cid").setChoice(choice))).build();
    }
    static List<CommandsOuterClass.Commands> forbidden() {
        return List.of(command("Cap.Examples.BabyCdf.RuleVote","AgendaGovernor","ProposeAgenda"),
            command("Cap.Examples.BabyCdf.DelegatedVote","ActiveIntakeAuthorization","RecordDelegatedVote"),
            command("Cap.Examples.BabyCdf.HistoricalDecider","ActiveHistoricalDeciderAuthorization","RecordHistoricalDecision"),
            command("unknown","NewTemplate","NewChoice"),
            CommandsOuterClass.Commands.newBuilder().addActAs("opener").addCommands(CommandsOuterClass.Command.newBuilder()
                .setCreate(CommandsOuterClass.CreateCommand.newBuilder().setTemplateId(
                    IntakeLedger.id(PKG,"Cap.Examples.BabyCdf.RuleVote","HistoricalRoundBinding")))).build());
    }
    @Test void actualCatalogueAdapterRejectsForeignCommandsWithoutCallingRpc() throws Exception {
        var server=new SourceCatalogueLedgerTest.Server();
        var factory=new WorkerRoleFactory(WorkerRole.CATALOGUER,"opener",Set.of(),Set.of(PKG));
        try(var ledger=factory.catalogue("opener",PKG,"user",path,server)) {
            ledger.checkpoint(); assertEquals(1,server.sends);
            for(var command:forbidden()) assertThrows(IOException.class,()->ledger.submitScoped(
                CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.newBuilder().setCommands(command).build()));
            assertEquals(1,server.sends);
        }
    }
    @Test void actualOpenerAdapterRejectsVoteAttestationAndNewTemplateBeforeRpc() throws Exception {
        var sent=new ArrayList<CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc=new SourceOpenerLedger.Rpc() {
            public Instant now(){return Instant.EPOCH;}
            public List<EventOuterClass.CreatedEvent> active(String module,String entity){return List.of();}
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request){sent.add(request);}
        };
        var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",path,r->{},(p,m,e)->List.of(),false);
        var factory=new WorkerRoleFactory(WorkerRole.ROUND_OPENER,"opener",Set.of(),Set.of(PKG));
        try(var ledger=factory.opener("opener",PKG,"gov","user",rpc,proof)) {
            ledger.submitScoped(CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(forbidden().getFirst()).build());
            assertEquals(1,sent.size());
            for(var command:forbidden().subList(1,4)) assertThrows(IOException.class,()->ledger.submitScoped(
                CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(command).build()));
            assertEquals(1,sent.size());
        }
    }
}
