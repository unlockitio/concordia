// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCapabilityPolicyTest {
    private static final String PKG = "a".repeat(64);
    private record Operation(WorkerRole owner, String module, String entity, String choice) {}
    private static final java.util.List<Operation> OPERATIONS = java.util.List.of(
        new Operation(WorkerRole.CATALOGUER, "Cap.Examples.BabyCdf.SourceCatalogue", "SourceCheckpoint", ""),
        new Operation(WorkerRole.CATALOGUER, "Cap.Examples.BabyCdf.SourceCatalogue", "SourceCheckpoint", "CommitBatch"),
        new Operation(WorkerRole.CATALOGUER, "Cap.Examples.BabyCdf.SourceCatalogue", "SourceCheckpoint", "RecordClosedWithoutVote"),
        new Operation(WorkerRole.ROUND_OPENER, "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor", "ProposeAgenda"),
        new Operation(WorkerRole.ROUND_OPENER, "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor", "ProposeAmendment"),
        new Operation(WorkerRole.VOTE_IMPORTER, "Cap.Examples.BabyCdf.DelegatedVote", "ActiveIntakeAuthorization", "RecordDelegatedVote"),
        new Operation(WorkerRole.HISTORICAL_ATTESTOR, "Cap.Examples.BabyCdf.HistoricalDecider", "ActiveHistoricalDeciderAuthorization", "RecordHistoricalDecision"),
        new Operation(WorkerRole.RESOLVER, "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor", "ResolveAgenda"),
        new Operation(WorkerRole.EXECUTOR, "Cap.Governance.ExecutableV1", "Executable", "Executable_Execute"),
        new Operation(WorkerRole.ROUND_OPENER, "Cap.Examples.BabyCdf.RuleVote", "HistoricalRoundBinding", "")
    );
    private static CommandsOuterClass.Command command(Operation operation) {
        var id = IntakeLedger.id(PKG, operation.module(), operation.entity());
        if (operation.choice().isEmpty()) return CommandsOuterClass.Command.newBuilder().setCreate(
                CommandsOuterClass.CreateCommand.newBuilder().setTemplateId(id)).build();
        return CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(id).setContractId("contract").setChoice(operation.choice())).build();
    }
    private static CommandsOuterClass.Commands request(Operation operation) {
        return CommandsOuterClass.Commands.newBuilder().addActAs("actor").addCommands(command(operation)).build();
    }
    private static WorkerCapabilityPolicy policy(WorkerRole role) {
        return new WorkerCapabilityPolicy(role, "actor", role == WorkerRole.HISTORICAL_ATTESTOR ? Set.of() : Set.of("visible"), Set.of(PKG));
    }
    @Test void actualCommandMatrixRejectsEveryCrossRoleSubmission() throws Exception {
        for (var role : WorkerRole.values()) for (var operation : OPERATIONS) {
            var calls = new AtomicInteger();
            var submission = policy(role).scoped(commands -> calls.incrementAndGet());
            if (role == operation.owner() || (role == WorkerRole.ROUND_OPENER
                        && operation.module().equals("Cap.Examples.BabyCdf.SourceCatalogue")
                        && operation.entity().equals("SourceCheckpoint")
                        && operation.choice().equals("RecordClosedWithoutVote"))) {
                submission.submit(request(operation));
                assertEquals(1, calls.get(), role + " " + operation);
            } else {
                assertThrows(IOException.class, () -> submission.submit(request(operation)), role + " " + operation);
                assertEquals(0, calls.get());
            }
        }
    }
    @Test void indirectCompositionCannotSmuggleAnUnauthorizedCommandInABatch() {
        var calls = new AtomicInteger();
        var submission = policy(WorkerRole.CATALOGUER).scoped(commands -> calls.incrementAndGet());
        var mixed = request(OPERATIONS.getFirst()).toBuilder().addCommands(command(OPERATIONS.get(3))).build();
        assertThrows(IOException.class, () -> forward(submission, mixed));
        assertEquals(0, calls.get());
    }
    private static void forward(WorkerCapabilityPolicy.Submission submission, CommandsOuterClass.Commands commands) throws IOException {
        submission.submit(commands);
    }
    @Test void unknownCommandsAndAuthorityChangesDenyBeforeSubmission() {
        var calls = new AtomicInteger();
        var submission = policy(WorkerRole.RESOLVER).scoped(commands -> calls.incrementAndGet());
        var valid = request(OPERATIONS.get(7));
        for (var invalid : java.util.List.of(
                valid.toBuilder().clearActAs().addActAs("voter").build(),
                valid.toBuilder().addActAs("opener").build(),
                valid.toBuilder().addReadAs("ungranted").build(),
                valid.toBuilder().clearCommands().build(),
                valid.toBuilder().clearCommands().addCommands(CommandsOuterClass.Command.getDefaultInstance()).build(),
                request(new Operation(WorkerRole.RESOLVER, "unknown", "AgendaGovernor", "ResolveAgenda")),
                request(new Operation(WorkerRole.RESOLVER, "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor", "Unknown")),
                valid.toBuilder().clearCommands().addCommands(command(OPERATIONS.get(7)).toBuilder().setExercise(
                    command(OPERATIONS.get(7)).getExercise().toBuilder().setTemplateId(IntakeLedger.id("b".repeat(64),
                        "Cap.Examples.BabyCdf.RuleVote", "AgendaGovernor")))).build()))
            assertThrows(IOException.class, () -> submission.submit(invalid));
        assertEquals(0, calls.get());
    }
    @Test void explicitRolesNeverRunDeprecatedBundledIntake() {
        for (var role : WorkerRole.values()) {
            if (role == WorkerRole.CATALOGUER) {
                var failure = assertThrows(IllegalArgumentException.class,
                        () -> Intake.main(new String[]{"--worker-role", role.command(), "--integrated-demo"}));
                assertTrue(failure.getMessage().contains("cataloguer"));
            } else {
                var failure = assertThrows(IOException.class, () -> Intake.main(new String[]{"--worker-role", role.command(), "--integrated-demo"}));
                assertTrue(failure.getMessage().contains((role == WorkerRole.ROUND_OPENER || role == WorkerRole.HISTORICAL_ATTESTOR || role == WorkerRole.VOTE_IMPORTER)
                        ? "deprecated bundled Intake is unavailable" : "not extracted yet"));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> Intake.main(new String[]{"--worker-role", "unknown"}));
        assertThrows(IllegalArgumentException.class, () -> Intake.main(new String[]{"--worker-role"}));
    }
}
