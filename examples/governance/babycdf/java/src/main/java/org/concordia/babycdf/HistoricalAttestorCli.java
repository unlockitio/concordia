// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

final class HistoricalAttestorCli {
    private HistoricalAttestorCli() { }
    static void configured(String[] args, Map<String, String> environment, RoundOpenerCli.Execution execution) throws Exception {
        RoundOpenerCli.configured(args, environment, (manifest, journal, ignored) -> execution.run(manifest, journal,
                new WorkerRoleFactory(WorkerRole.HISTORICAL_ATTESTOR, manifest.context().owner(), Set.of(),
                        Set.copyOf(java.util.List.of(manifest.context().demoPackage(), manifest.context().implementationPackage())))));
    }
    static void run(String[] args, Map<String, String> environment, RoundOpenerCli.Execution execution) throws Exception {
        configured(args, environment, execution);
    }
    static void run(String[] args, Map<String, String> environment) throws Exception {
        consumer(args, environment, new Connections() {
            public SourceCatalogueLedger catalogue(int p, String o, String i, String d, String u, Path j) {
                return new SourceCatalogueLedger(p, o, i, d, u, j);
            }
            public ServiceLedgerRpc service(WorkerRoleFactory factory, int port, String owner, String impl) {
                return factory.service(port, owner, impl);
            }
        });
    }
    private static void consumer(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        var configuration = RoundConsumerConfiguration.parse(args);
        var factory = configuration.factory(WorkerRole.HISTORICAL_ATTESTOR);
        var identity = HistoricalOpeningConfig.configured(environment);
        if (identity == null) throw new IOException("explicit historical decider identity required");
        var clock = connections.clock();
        try (var ownership = new ConsumerOwner(configuration.journal(), WorkerRole.HISTORICAL_ATTESTOR);
             var rpc = connections.service(factory, configuration.port(), configuration.owner(), configuration.implementationPackage())) {
            var governors = rpc.active("AgendaGovernor").stream()
                    .filter(event -> event.getContractId().equals(configuration.governor())).toList();
            if (governors.size() != 1) throw new IOException("configured governor missing or ambiguous");
            var members = new java.util.HashSet<String>();
            for (var name : java.util.List.of("permanent", "alternates")) {
                var group = IntakeLedger.field(governors.getFirst().getCreateArguments(), name);
                for (var entry : IntakeLedger.field(group.getRecord(), "map").getGenMap().getEntriesList()) {
                    if (!entry.getKey().hasParty() || !members.add(entry.getKey().getParty()))
                        throw new IOException("malformed governor electorate");
                }
            }
            identity.requireDisjoint(configuration.owner(), members);
            var collector = connections.collector(environment, clock);
            var guarded = new ServiceLedgerRpc(configuration.owner(), configuration.implementationPackage()) {
                @Override java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module, String entity) throws IOException {
                    return rpc.active(module, entity);
                }
                @Override java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String entity) throws IOException {
                    return rpc.active(entity);
                }
                @Override void submit(byte[] command) throws IOException {
                    HistoricalConsumerJournal.beforeSubmit(configuration.journal(), command);
                    rpc.submit(command);
                }
            };
            if (!"true".equals(environment.get(HistoricalDecisionReplay.ENABLED)))
                throw new IOException("historical attestation must be explicitly enabled");
            AgentPolling.run(configuration.watch() ? Intake.sourceInterval(environment) : 0, () -> {
                HistoricalConsumerJournal.reconcile(configuration.journal(), rpc, configuration.owner(), members);
                var receipts = OpenRoundReceipts.linked(OpenRoundReceipts.validated(rpc.active("AgendaRoundReceipt"),
                        configuration.owner(), "HistoricalDeciderV1"), rpc.active("AgendaAction"));
                var bindings = rpc.active("HistoricalRoundBinding");
                for (var entry : receipts.entrySet()) {
                    try {
                        var expected = ServiceLedgerValues.optionalValue(entry.getValue(), "historicalIdentity");
                        if (!expected.getOptional().hasValue()) continue;
                        var pinned = expected.getOptional().getValue().getRecord();
                        var found = bindings.stream().filter(event -> {
                            try { return IntakeLedger.text(event.getCreateArguments(), "roundId").equals(entry.getKey()); }
                            catch (IOException invalid) { return false; }
                        }).toList();
                        if (found.size() != 1 || !ServiceLedgerValues.record(found.getFirst().getCreateArguments(), "deciderIdentity").equals(pinned)
                                || !ServiceLedgerValues.party(pinned, "deciderParty").equals(identity.deciderParty())
                                || IntakeLedger.number(pinned, "deciderGithubId") != identity.deciderGithubId()
                                || !IntakeLedger.field(pinned, "credentialCid").getContractId().equals(identity.credentialCid())) continue;
                        var snapshot = ServiceLedgerValues.optionalValue(entry.getValue(), "sourceSnapshot").getOptional().getValue().getRecord();
                        long number = IntakeLedger.number(ServiceLedgerValues.record(snapshot, "observation"), "number");
                        var source = new CatalogueGenerationView.Source(number,
                                IntakeLedger.field(snapshot, "sourceCid").getContractId(), IntakeLedger.text(snapshot, "fingerprint"));
                        if (historicalProof(rpc, source, configuration.owner(), identity) == CatalogueWorkerProgress.Proof.APPLIED) continue;
                        if (identity.allowlist() == null || identity.allowlist().contains(number)) {
                            var scopedPins = new ServiceLedgerRpc(configuration.owner(), configuration.implementationPackage()) {
                                @Override java.util.List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String entity) throws IOException {
                                    if (!entity.equals("AgendaRoundReceipt")) return rpc.active(entity);
                                    return rpc.active(entity).stream().filter(event -> {
                                        try { return IntakeLedger.text(event.getCreateArguments(), "roundId").equals(entry.getKey()); }
                                        catch (IOException invalid) { return false; }
                                    }).toList();
                                }
                            };
                            var replay = HistoricalDecisionReplay.configured(environment, guarded, configuration.owner(),
                                    configuration.implementationPackage(), members, collector, clock, System.out::println,
                                    HistoricalDecisionReplay.ledgerPins(scopedPins, configuration.owner()));
                            replay.selectedStep(java.util.List.of(number));
                        }
                    } catch (IOException | RuntimeException held) {
                        System.out.println("[HistoricalAttestor] round=" + entry.getKey() + " held=" + held.getMessage());
                    }
                }
                HistoricalConsumerJournal.reconcile(configuration.journal(), rpc, configuration.owner(), members);
                System.out.println("[HistoricalAttestor] historical-rounds=" + receipts.size());
            }, connections::sleep);
        }
    }
    interface Connections {
        default void sleep(long millis) throws InterruptedException { Thread.sleep(millis); }
        default java.time.Clock clock() { return java.time.Clock.systemUTC(); }
        default SourceEvidenceCollector collector(Map<String, String> environment, java.time.Clock clock) throws IOException {
            return SourceEvidenceCollector.configured(environment, clock);
        }
        SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) throws IOException;
        ServiceLedgerRpc service(WorkerRoleFactory factory, int port, String owner, String impl) throws IOException;
    }
    static void run(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        if (args.length > 0 && args[0].equals("--rounds")) {
            consumer(args, environment, connections);
            return;
        }
        configured(args, environment, (manifest, journal, factory) -> live(args, environment, manifest, journal, factory, connections));
    }
    private static void live(String[] args, Map<String, String> environment,
            CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory) throws Exception {
        live(args, environment, manifest, journal, factory, new Connections() {
            public SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) {
                return new SourceCatalogueLedger(port, owner, impl, demo, user, journal);
            }
            public ServiceLedgerRpc service(WorkerRoleFactory factory, int port, String owner, String impl) { return factory.service(port, owner, impl); }
        });
    }
    static void live(String[] args, Map<String, String> environment,
            CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory, Connections connections) throws Exception {
        if (args.length != 13 || !args[0].equals("--cohort"))
            throw new IOException("BLOCKED: historical-attestor requires --cohort; deprecated bundled Intake is unavailable for explicit roles");
        int port = Integer.parseInt(args[1]);
        String owner = args[2], impl = args[3], demo = args[4], governor = args[5], user = args[6];
        if (port < 1 || port > 65535 || owner.isBlank() || governor.isBlank() || user.isBlank())
            throw new IllegalArgumentException("explicit historical-attestor configuration required");
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, governor, owner,
                demo, impl, args[9], Integer.parseInt(args[10]), Integer.parseInt(args[11]), args[12]);
        var clock = connections.clock();
        var identity = HistoricalOpeningConfig.configured(environment);
        if (identity == null) throw new IOException("explicit historical decider identity required");
        var lifecycle = IntakeLifecycle.configured(environment);
        try (var connection = connections.catalogue(port, owner, impl, demo, user, journal);
             var sources = factory.catalogue(owner, demo, impl, user, journal, connection.workerRpc());
             var rpc = connections.service(factory, port, owner, impl)) {
            sources.requireCohortContext(context);
            var governorRows = rpc.active("AgendaGovernor").stream()
                    .filter(event -> event.getContractId().equals(governor)).toList();
            if (governorRows.size() != 1) throw new IOException("configured governor missing or ambiguous");
            var members = new java.util.HashSet<String>();
            for (var name : java.util.List.of("permanent", "alternates")) {
                var group = IntakeLedger.field(governorRows.getFirst().getCreateArguments(), name);
                for (var entry : IntakeLedger.field(group.getRecord(), "map").getGenMap().getEntriesList()) {
                    if (!entry.getKey().hasParty() || !members.add(entry.getKey().getParty()))
                        throw new IOException("malformed governor electorate");
                }
            }
            identity.requireDisjoint(owner, members);
            var collector = connections.collector(environment, clock);
            var ledgerPins = HistoricalDecisionReplay.ledgerPins(rpc, owner);
            var cohortSources = manifest.cohort().page(context.batchIndex(), context.batchSize());
            HistoricalDecisionReplay.Pins pins = number -> {
                var member = cohortSources.stream().filter(source -> source.number() == number).findFirst().orElse(null);
                if (member == null) return null;
                var pin = ledgerPins.pin(number);
                return pin != null && pin.fingerprint().equals(member.fingerprint()) ? pin : null;
            };
            var replay = HistoricalDecisionReplay.configured(environment, rpc, owner, impl, members,
                    collector, clock, System.out::println, pins);
            if (replay == null) throw new IOException("historical attestation must be explicitly enabled");
            try (var worker = new HistoricalAttestorWorker(journal.resolve("historical-attestor-" + manifest.identity() + ".progress"),
                    manifest, sources::currentCohortSource, replay,
                    source -> historicalProof(rpc, source, owner, identity), identity.allowlist())) {
                do {
                    worker.step(50);
                    if (lifecycle != IntakeLifecycle.INCREMENTAL) return;
                    Thread.sleep(Intake.sourceInterval(environment));
                } while (!Thread.currentThread().isInterrupted());
            }
        }
    }

    static CatalogueWorkerProgress.Proof historicalProof(ServiceLedgerRpc rpc, CatalogueGenerationView.Source source,
            String owner, HistoricalOpeningConfig identity) throws IOException {
        boolean found = false;
        for (var event : rpc.active(HistoricalDecisionLedger.HISTORICAL_MODULE, HistoricalDecisionLedger.ATTESTATION)) {
            var record = event.getCreateArguments();
            var evidence = HistoricalDecisionLedger.decode(IntakeLedger.field(record, "evidence").getRecord());
            if (evidence.number() != source.number() || !evidence.sourceFingerprint().equals(source.fingerprint())) continue;
            if (found || !ServiceLedgerValues.party(record, "opener").equals(owner)
                    || !ServiceLedgerValues.party(record, "deciderParty").equals(identity.deciderParty())
                    || !IntakeLedger.field(record, "credentialCid").getContractId().equals(identity.credentialCid())
                    || evidence.deciderGithubId() != identity.deciderGithubId())
                throw new IOException("historical attestation identity conflict");
            found = true;
        }
        return found ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
    }
}
