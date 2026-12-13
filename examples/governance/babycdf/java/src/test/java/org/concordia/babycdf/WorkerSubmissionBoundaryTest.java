// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerSubmissionBoundaryTest {
    private static final String PKG = "a".repeat(64);
    private static WorkerCapabilityPolicy policy() {
        return new WorkerCapabilityPolicy(WorkerRole.CATALOGUER, "actor", Set.of(), Set.of(PKG));
    }
    private static CommandServiceOuterClass.SubmitAndWaitRequest resolver() {
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
            CommandsOuterClass.Commands.newBuilder().addActAs("actor").addCommands(
                CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                    .setTemplateId(IntakeLedger.id(PKG,"Cap.Examples.BabyCdf.RuleVote","AgendaGovernor"))
                    .setContractId("governor").setChoice("ResolveAgenda")))).build();
    }
    @Test void roleConfigurationCannotEnterLegacyComposition() {
        assertThrows(IllegalArgumentException.class, () -> IntakeComposition.configured(
            java.util.Map.of("INTAKE_WORKER_ROLE", "cataloguer"), "actor", PKG, "governor", "user",
            null, () -> "must not run", () -> { throw new AssertionError("must not open RPC"); },
            () -> { throw new AssertionError("must not collect evidence"); }, java.time.Clock.systemUTC()));
    }
    @Test void delegatedTransportRejectsCrossRoleCommandBeforeRpc() throws Exception {
        try (var rpc = new DelegatedVoteRpc(1, PKG, policy())) {
            var failure = assertThrows(IOException.class, () -> rpc.submit(resolver()));
            assertTrue(failure.getMessage().contains("cataloguer cannot submit"));
        }
    }
    @Test void serviceTransportRejectsIndirectCrossRoleCommandBeforeRpc() throws Exception {
        try (var rpc = new ServiceLedgerRpc(1, "actor", PKG, policy())) {
            var failure = assertThrows(IOException.class, () -> rpc.submit(resolver().toByteArray()));
            assertTrue(failure.getMessage().contains("cataloguer cannot submit"));
        }
    }
}
