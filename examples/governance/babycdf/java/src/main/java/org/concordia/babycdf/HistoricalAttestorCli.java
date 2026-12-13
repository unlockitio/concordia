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
        run(args, environment, (manifest, journal, factory) -> live(args, environment, manifest, journal, factory));
    }
    interface Connections {
        default java.time.Clock clock() { return java.time.Clock.systemUTC(); }
        default SourceEvidenceCollector collector(Map<String, String> environment, java.time.Clock clock) throws IOException {
            return SourceEvidenceCollector.configured(environment, clock);
        }
        SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) throws IOException;
        ServiceLedgerRpc service(WorkerRoleFactory factory, int port, String owner, String impl) throws IOException;
    }
    static void run(String[] args, Map<String, String> environment, Connections connections) throws Exception {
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
