// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

final class VoteImporterCli {
    private VoteImporterCli() { }
    static void configured(String[] args, Map<String, String> environment, RoundOpenerCli.Execution execution) throws Exception {
        RoundOpenerCli.configured(args, environment, (manifest, journal, ignored) -> execution.run(manifest, journal,
                new WorkerRoleFactory(WorkerRole.VOTE_IMPORTER, manifest.context().owner(), Set.of(),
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
        DelegatedVoteLedger.Rpc delegated(WorkerRoleFactory factory, int port, String impl) throws IOException;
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
            public DelegatedVoteRpc delegated(WorkerRoleFactory factory, int port, String impl) { return factory.delegated(port, impl); }
        });
    }
    static void live(String[] args, Map<String, String> environment,
            CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory, Connections connections) throws Exception {
        if (args.length != 13 || !args[0].equals("--cohort"))
            throw new IOException("BLOCKED: vote-importer requires --cohort; deprecated bundled Intake is unavailable for explicit roles");
        int port = Integer.parseInt(args[1]);
        String owner = args[2], impl = args[3], demo = args[4], governor = args[5], user = args[6];
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, governor, owner,
                demo, impl, args[9], Integer.parseInt(args[10]), Integer.parseInt(args[11]), args[12]);
        var clock = connections.clock();
        var lifecycle = IntakeLifecycle.configured(environment);
        try (var connection = connections.catalogue(port, owner, impl, demo, user, journal);
             var sources = factory.catalogue(owner, demo, impl, user, journal, connection.workerRpc());
             var rpc = factory.delegated(connections.delegated(factory, port, impl))) {
            sources.requireCohortContext(context);
            var config = DelegatedIdentityFile.configured(environment);
            if (!config.expectedGovernorCid().equals(governor)) throw new IOException("configured governor mismatch");
            config = IntakeComposition.validateAgainstLedger(rpc, owner, governor, config);
            var topicReader = new DelegatedVoteTopics(rpc, owner, config);
            var topics = topicReader.knownCohort(manifest);
            var votes = new DelegatedVoteJournal(journal);
            var ledger = new DelegatedVoteLedger(owner, owner, Set.of(), impl, user, rpc, votes);
            var collector = connections.collector(environment, clock);
            var evidence = new DelegatedVoteEvidence(collector, clock, config).journal(journal);
            var service = new DelegatedVoteService(ledger, votes);
            final var matchedConfig = config;
            var captures = new java.util.HashMap<String, GitVoteTableInputs.RoundInputs>();
            var scopedTopics = new java.util.HashMap<Long, java.util.List<DelegatedVoteScanner.Topic>>();
            try (var worker = new VoteImporterWorker(journal.resolve("vote-importer-" + manifest.identity() + ".progress"),
                    manifest, sources::currentCohortSource, new VoteImporterWorker.Votes() {
                public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws IOException {
                    var known = scopedTopics.get(source.number());
                    if (known == null) {
                        known = topics.open().stream().filter(topic -> topic.subject().number() == source.number()).toList();
                        scopedTopics.put(source.number(), known);
                    }
                    boolean any = false;
                    for (var topic : known) {
                        var captured = captures.get(topic.roundId());
                        if (captured == null) {
                            try { captured = evidence.round(topic); }
                            catch (SourceHttpFailure unavailable) { return CatalogueWorkerProgress.Proof.NOT_APPLIED; }
                            captures.put(topic.roundId(), captured);
                        }
                        if (captured.inputs().ballots().isEmpty()) return CatalogueWorkerProgress.Proof.NOT_APPLIED;
                        var snapshot = ledger.read(topic.authorizationCid(), topic.proposalCid());
                        for (var vote : captured.inputs().ballots()) {
                            boolean recorded = snapshot.receipts().stream().anyMatch(receipt ->
                                    receipt.proposalCid().equals(topic.proposalCid()) && receipt.roundId().equals(topic.roundId())
                                    && receipt.voter().equals(vote.party()) && receipt.authorizedDelegate().equals(owner)
                                    && receipt.governorCid().equals(governor) && receipt.digest().equals(matchedConfig.digest())
                                    && receipt.choice() == vote.choice() && receipt.evidence().equals(vote.evidence()));
                            if (!recorded) return CatalogueWorkerProgress.Proof.NOT_APPLIED;
                            any = true;
                        }
                    }
                    return any ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
                }
                public void importVotes(CatalogueGenerationView.Source source) throws IOException {
                    var known = topics.open().stream().filter(topic -> topic.subject().number() == source.number()).toList();
                    scopedTopics.put(source.number(), known);
                    for (var topic : known) {
                        GitVoteTableInputs.RoundInputs captured;
                        try { captured = evidence.round(topic); }
                        catch (SourceHttpFailure unavailable) { continue; }
                        captures.put(topic.roundId(), captured);
                        var result = service.record(owner, topic.authorizationCid(), topic.proposalCid(), matchedConfig, captured);
                        System.out.println("[VoteImporter] round=" + topic.roundId() + " status=" + result.status() + " reason=" + result.reason() + " capture=" + captured.inputs().reason());
                        if (result.status() == DelegatedVoteService.Status.UNCERTAIN)
                            throw new IOException("delegated vote uncertain; reconcile authoritative receipts");
                    }
                }
            })) {
                do {
                    captures.clear();
                    scopedTopics.clear();
                    try { worker.step(50); }
                    catch (IOException pending) {
                        if (pending.getMessage() == null || !pending.getMessage().startsWith("PENDING:")
                                || lifecycle != IntakeLifecycle.INCREMENTAL) throw pending;
                        System.out.println("[VoteImporter] " + pending.getMessage());
                    }
                    if (lifecycle != IntakeLifecycle.INCREMENTAL) return;
                    Thread.sleep(Intake.sourceInterval(environment));
                } while (!Thread.currentThread().isInterrupted());
            }
        }
    }
}
