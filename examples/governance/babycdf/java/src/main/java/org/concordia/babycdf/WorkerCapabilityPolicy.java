// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandsOuterClass;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Application guard only: sharing a ledger party does not create distinct ledger ACLs. */
public final class WorkerCapabilityPolicy {
    private final WorkerRole role;
    private final String actor;
    private final Set<String> readAs;
    private final Set<String> packages;

    public WorkerCapabilityPolicy(WorkerRole role, String actor, Set<String> readAs, Set<String> packages) {
        this.role = Objects.requireNonNull(role, "worker role required");
        if (actor == null || actor.isBlank() || packages == null || packages.isEmpty()
                || packages.stream().anyMatch(p -> !p.matches("[0-9a-f]{64}")))
            throw new IllegalArgumentException("BLOCKED: explicit actor and deployed package pins required");
        this.actor = actor;
        this.readAs = Set.copyOf(readAs);
        if (role == WorkerRole.HISTORICAL_ATTESTOR && !this.readAs.isEmpty())
            throw new IllegalArgumentException("BLOCKED: historical attestor read scope must be empty");
        this.packages = Set.copyOf(packages);
    }

    void requirePackage(String requested) {
        if (!packages.contains(requested)) throw new IllegalArgumentException("BLOCKED: package pin differs from configured scope");
    }

    void requireActor(String requested) {
        if (!actor.equals(requested)) throw new IllegalArgumentException("BLOCKED: actor differs from configured read scope");
    }

    void authorizeRead(String requested, Set<String> readers) throws IOException {
        if (!actor.equals(requested) || !readAs.containsAll(readers))
            throw new IOException("BLOCKED: read scope differs from configured authority");
    }

    void authorizeParties(Set<String> parties) throws IOException {
        var permitted = new java.util.HashSet<>(readAs);
        permitted.add(actor);
        if (!parties.contains(actor) || !permitted.containsAll(parties))
            throw new IOException("BLOCKED: protobuf read scope differs from configured authority");
    }

    public void authorize(CommandsOuterClass.Commands commands) throws IOException {
        if (!commands.getActAsList().equals(List.of(actor))
                || !readAs.containsAll(commands.getReadAsList()) || commands.getCommandsCount() == 0)
            throw new IOException("BLOCKED: worker authority differs from configured scope");
        for (var command : commands.getCommandsList()) {
            String module, entity, choice, pkg;
            if (command.hasExercise()) {
                var exercise = command.getExercise();
                var id = exercise.getTemplateId();
                module = id.getModuleName(); entity = id.getEntityName(); pkg = id.getPackageId();
                choice = exercise.getChoice();
                if (choice.isBlank()) throw new IOException("BLOCKED: empty exercise choice");
            } else if (command.hasCreate()) {
                var id = command.getCreate().getTemplateId();
                module = id.getModuleName(); entity = id.getEntityName(); pkg = id.getPackageId(); choice = "";
            } else throw new IOException("BLOCKED: unknown worker command shape");
            if (!packages.contains(pkg) || !allows(module, entity, choice))
                throw new IOException("BLOCKED: " + role.command() + " cannot submit " + module + ":" + entity + ":" + choice);
        }
    }

    private boolean allows(String module, String entity, String choice) {
        return switch (role) {
            case CATALOGUER -> module.equals("Cap.Examples.BabyCdf.SourceCatalogue")
                    && entity.equals("SourceCheckpoint")
                    && Set.of("", "CommitBatch", "RecordClosedWithoutVote").contains(choice);
            case ROUND_OPENER -> (module.equals("Cap.Examples.BabyCdf.RuleVote")
                    && ((entity.equals("AgendaGovernor") && Set.of("ProposeAgenda", "ProposeAmendment").contains(choice))
                        || (entity.equals("HistoricalRoundBinding") && choice.isEmpty())))
                    || (module.equals("Cap.Examples.BabyCdf.SourceCatalogue")
                        && entity.equals("SourceCheckpoint") && choice.equals("RecordClosedWithoutVote"));
            case VOTE_IMPORTER -> module.equals("Cap.Examples.BabyCdf.DelegatedVote")
                    && entity.equals("ActiveIntakeAuthorization") && choice.equals("RecordDelegatedVote");
            case HISTORICAL_ATTESTOR -> module.equals("Cap.Examples.BabyCdf.HistoricalDecider")
                    && entity.equals("ActiveHistoricalDeciderAuthorization") && choice.equals("RecordHistoricalDecision");
            case RESOLVER -> module.equals("Cap.Examples.BabyCdf.RuleVote")
                    && entity.equals("AgendaGovernor") && choice.equals("ResolveAgenda");
            case EXECUTOR -> module.equals("Cap.Governance.ExecutableV1")
                    && entity.equals("Executable") && choice.equals("Executable_Execute");
            case REVIEWER -> false;
        };
    }

    @FunctionalInterface public interface Submission {
        void submit(CommandsOuterClass.Commands commands) throws IOException;
    }

    public Submission scoped(Submission downstream) {
        Objects.requireNonNull(downstream, "submission required");
        return commands -> { authorize(commands); downstream.submit(commands); };
    }
}
