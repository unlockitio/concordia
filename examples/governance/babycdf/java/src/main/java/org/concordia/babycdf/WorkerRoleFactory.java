// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/** Explicit workers use this factory; deprecated bundled constructors are not a worker fallback. */
final class WorkerRoleFactory {
    private final WorkerCapabilityPolicy policy;
    private final WorkerRole role;
    WorkerRoleFactory(WorkerRole role, String actor, Set<String> readAs, Set<String> packages) {
        this.role = Objects.requireNonNull(role);
        policy = new WorkerCapabilityPolicy(role, actor, readAs, packages);
    }
    WorkerCapabilityPolicy.Submission submission(WorkerCapabilityPolicy.Submission downstream) {
        return policy.scoped(downstream);
    }
    static void unavailable(WorkerRole role) throws IOException {
        Objects.requireNonNull(role, "worker role required");
        throw new IOException("BLOCKED: " + role.command()
                + " worker is not extracted yet; deprecated bundled Intake is unavailable for explicit roles");
    }
    SourceCatalogueLedger catalogue(String actor, String pkg, String user, Path journal, SourceCatalogueLedger.Rpc rpc) {
        return catalogue(actor,pkg,pkg,user,journal,rpc);
    }
    SourceCatalogueLedger catalogue(String actor, String demoPackage, String implPackage, String user, Path journal, SourceCatalogueLedger.Rpc rpc) {
        policy.requirePackage(demoPackage);
        policy.requirePackage(implPackage);
        policy.requireActor(actor);
        Objects.requireNonNull(rpc);
        var scoped = new SourceCatalogueLedger.Rpc() {
            public long end() throws IOException { return rpc.end(); }
            public java.util.Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(StateServiceOuterClass.GetActiveContractsRequest request) throws IOException { policy.authorizeParties(request.getEventFormat().getFiltersByPartyMap().keySet()); return rpc.active(request); }
            public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws IOException {
                policy.authorize(request.getCommands());
                for(var command:request.getCommands().getCommandsList()) {
                    var id=command.hasCreate()?command.getCreate().getTemplateId():command.getExercise().getTemplateId();
                    if(!id.getPackageId().equals(demoPackage)) throw new IOException("BLOCKED: catalogue command package pin mismatch");
                }
                policy.authorizeParties(request.getTransactionFormat().getEventFormat().getFiltersByPartyMap().keySet());
                return rpc.submit(request);
            }
            public java.util.Iterator<UpdateServiceOuterClass.GetUpdatesResponse> updates(UpdateServiceOuterClass.GetUpdatesRequest request) throws IOException { policy.authorizeParties(request.getUpdateFormat().getIncludeTransactions().getEventFormat().getFiltersByPartyMap().keySet()); return rpc.updates(request); }
            public java.util.Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(CommandCompletionServiceOuterClass.CompletionStreamRequest request) throws IOException { policy.authorizeParties(Set.copyOf(request.getPartiesList())); return rpc.completions(request); }
        };
        return new SourceCatalogueLedger(actor, demoPackage, implPackage, user, journal, scoped);
    }
    CatalogueWorker cataloguer(String actor, String demoPackage, String implPackage, String user,
            Path journal, SourceCatalogueLedger.Rpc rpc, JavaSourceIngestion.Discovery discovery,
            java.util.function.Consumer<String> log) {
        return new CatalogueWorker(catalogue(actor, demoPackage, implPackage, user, journal, rpc), discovery, log);
    }
    CatalogueWorker cataloguer(int port, String actor, String demoPackage, String implPackage,
            String user, Path journal, JavaSourceIngestion.Discovery discovery,
            java.util.function.Consumer<String> log) {
        policy.requireActor(actor);
        policy.requirePackage(demoPackage);
        policy.requirePackage(implPackage);
        var connection = new SourceCatalogueLedger(port, actor, implPackage, demoPackage, user, journal);
        try {
            var worker = cataloguer(actor, demoPackage, implPackage, user, journal,
                    connection.workerRpc(), discovery, log);
            return worker.connection(connection);
        } catch (RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }
    SourceOpenerLedger opener(int port, String actor, String impl, String demo, String governor,
            String user, Path journal) {
        policy.requireActor(actor);
        policy.requirePackage(impl);
        policy.requirePackage(demo);
        var ledger = new SourceOpenerLedger(port, actor, impl, demo, governor, user, journal);
        ledger.guardWorker(this);
        return ledger;
    }
    SourceOpenerLedger.Rpc openerRpc(SourceOpenerLedger.Rpc rpc) {
        Objects.requireNonNull(rpc);
        return new SourceOpenerLedger.Rpc() {
            public java.util.List<EventOuterClass.CreatedEvent> active(String module, String entity) throws IOException {
                if (role != WorkerRole.ROUND_OPENER)
                    throw new IOException("BLOCKED: only round-opener may use opener inventory");
                return rpc.active(module, entity);
            }
            public java.time.Instant now() { return rpc.now(); }
            public void authorize(CommandsOuterClass.Commands commands) throws IOException { policy.authorize(commands); }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException { policy.authorize(request.getCommands()); rpc.submit(request); }
        };
    }
    SourceOpenerLedger opener(String actor, String pkg, String governor, String user,
            SourceOpenerLedger.Rpc rpc, IntakeLedger proof) {
        policy.requireActor(actor);
        return new SourceOpenerLedger(actor, pkg, governor, user, openerRpc(rpc), proof);
    }
    HistoricalRoundBindingLedger binding(SourceOpenerLedger.Rpc rpc, String actor, String pkg,
            String user, HistoricalOpeningConfig identity) {
        policy.requireActor(actor);
        return new HistoricalRoundBindingLedger(openerRpc(rpc), actor, pkg, user, identity);
    }
    DelegatedVoteLedger.Rpc delegated(DelegatedVoteLedger.Rpc rpc) {
        var known = new java.util.HashMap<String, String>();
        var activeKnown = new java.util.HashSet<String>();
        return new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return rpc.now(); }
            public java.util.List<EventOuterClass.CreatedEvent> active(String module, String entity, String actor, Set<String> readers) throws IOException {
                policy.authorizeRead(actor, readers);
                var rows = rpc.active(module, entity, actor, readers);
                if (module.equals(DelegatedVoteLedger.RULE) && entity.equals("AgendaProposal")) {
                    for (var event : rows) {
                        String round = IntakeLedger.text(event.getCreateArguments(), "roundId");
                        if (!event.getContractId().isBlank()) {
                            known.put(event.getContractId(), round);
                            activeKnown.add(event.getContractId());
                        }
                    }
                }
                return rows;
            }
            public java.util.List<EventOuterClass.CreatedEvent> knownProposals(Set<String> rounds, String actor, Set<String> readers) throws IOException {
                policy.authorizeRead(actor, readers);
                var rows = rpc.knownProposals(rounds, actor, readers);
                for (var event : rows) {
                    String round = IntakeLedger.text(event.getCreateArguments(), "roundId");
                    if (!rounds.contains(round) || event.getContractId().isBlank())
                        throw new IOException("out-of-cohort proposal lookup");
                    known.put(event.getContractId(), round);
                }
                return rows;
            }
            public java.util.List<EventOuterClass.CreatedEvent> proposal(String cid, String actor, Set<String> readers) throws IOException {
                policy.authorizeRead(actor, readers);
                String round = known.get(cid);
                if (round == null) throw new IOException("proposal not discovered in validated cohort");
                var rows = activeKnown.contains(cid) ? rpc.proposal(cid, actor, readers)
                        : rpc.knownProposals(Set.of(round), actor, readers);
                for (var event : rows)
                    if (!round.equals(IntakeLedger.text(event.getCreateArguments(), "roundId")))
                        throw new IOException("discovered proposal round changed");
                return rows.stream().filter(event -> event.getContractId().equals(cid)).toList();
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException {
                policy.authorize(request.getCommands()); rpc.submit(request);
            }
            public void close() { rpc.close(); }
        };
    }
    DelegatedVoteRpc delegated(io.grpc.ManagedChannel channel, String pkg, boolean ledgerClock) {
        policy.requirePackage(pkg);
        return new DelegatedVoteRpc(channel, pkg, ledgerClock, policy);
    }
    DelegatedVoteRpc delegated(int port, String pkg) { policy.requirePackage(pkg); return new DelegatedVoteRpc(port, pkg, policy); }
    ServiceLedgerRpc service(int port, String actor, String pkg) { policy.requireActor(actor); policy.requirePackage(pkg); return new ServiceLedgerRpc(port, actor, pkg, policy); }
}
