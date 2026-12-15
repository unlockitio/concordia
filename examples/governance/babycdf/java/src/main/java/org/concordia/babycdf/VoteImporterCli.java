// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

final class VoteImporterCli {
    private VoteImporterCli() { }
    static void run(String[] args, Map<String, String> environment) throws Exception {
        run(args, environment, new Connections() {
            public SourceCatalogueLedger catalogue(int p, String o, String i, String d, String u, Path j) {
                return new SourceCatalogueLedger(p, o, i, d, u, j);
            }
            public DelegatedVoteLedger.Rpc delegated(WorkerRoleFactory factory, int port, String impl) {
                return factory.delegated(port, impl);
            }
        });
    }
    interface Connections {
        default void sleep(long millis) throws InterruptedException { Thread.sleep(millis); }
        default java.time.Clock clock() { return java.time.Clock.systemUTC(); }
        default SourceEvidenceCollector collector(Map<String, String> environment, java.time.Clock clock) throws IOException {
            return SourceEvidenceCollector.configured(environment, clock);
        }
        SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) throws IOException;
        DelegatedVoteLedger.Rpc delegated(WorkerRoleFactory factory, int port, String impl) throws IOException;
    }
    static void run(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        var configuration = RoundConsumerConfiguration.parse(args);
        var factory = configuration.factory(WorkerRole.VOTE_IMPORTER);
        var clock = connections.clock();
        try (var ownership = new ConsumerOwner(configuration.journal(), WorkerRole.VOTE_IMPORTER);
             var rpc = factory.delegated(connections.delegated(factory, configuration.port(), configuration.implementationPackage()))) {
            var config = DelegatedIdentityFile.configured(environment);
            if (!config.expectedGovernorCid().equals(configuration.governor())) throw new IOException("configured governor mismatch");
            var validated = IntakeComposition.validateAgainstLedger(rpc, configuration.owner(), configuration.governor(), config);
            var topics = new DelegatedVoteTopics(rpc, configuration.owner(), validated).committedRounds();
            var journal = new DelegatedVoteJournal(configuration.journal());
            var ledger = new DelegatedVoteLedger(configuration.owner(), configuration.owner(), Set.of(),
                    configuration.implementationPackage(), configuration.user(), rpc, journal).committedRoundSubjects();
            var evidence = new DelegatedVoteEvidence(connections.collector(environment, clock), clock, validated).journal(configuration.journal());
            var service = new DelegatedVoteService(ledger, journal);
            AgentPolling.run(configuration.watch() ? Intake.sourceInterval(environment) : 0, () -> {
                var discovered = topics.open();
                System.out.println("[VoteImporter] open-rounds=" + discovered.size());
                for (var topic : discovered) {
                    try {
                        var captured = evidence.round(topic);
                        var outcome = service.record(configuration.owner(), topic.authorizationCid(), topic.proposalCid(), validated, captured);
                        System.out.println("[VoteImporter] round=" + topic.roundId() + " status=" + outcome.status() + " reason=" + outcome.reason());
                    } catch (IOException held) {
                        System.out.println("[VoteImporter] round=" + topic.roundId() + " held=" + held.getMessage());
                    }
                }
            }, connections::sleep);
        }
    }
}
