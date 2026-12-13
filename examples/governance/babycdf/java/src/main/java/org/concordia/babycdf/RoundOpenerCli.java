// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

final class RoundOpenerCli {
    private RoundOpenerCli() { }
    @FunctionalInterface interface Execution {
        void run(CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory) throws Exception;
    }
    static void configured(String[] args, Map<String, String> environment, Execution execution) throws Exception {
        if (args.length != 13 || !args[0].equals("--cohort"))
            throw new IOException("BLOCKED: round-opener requires --cohort; deprecated bundled Intake is unavailable for explicit roles");
        int port = Integer.parseInt(args[1]);
        if (port < 1 || port > 65535 || args[2].isBlank() || args[5].isBlank() || args[6].isBlank())
            throw new IllegalArgumentException("explicit round-opener configuration required");
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, args[5], args[2],
                args[4], args[3], args[9], Integer.parseInt(args[10]), Integer.parseInt(args[11]), args[12]);
        var manifest = CatalogueCohortManifest.read(Path.of(args[8]), context);
        var journal = IntakeLedger.validateJournal(Path.of(args[7]));
        execution.run(manifest, journal, new WorkerRoleFactory(WorkerRole.ROUND_OPENER, args[2], Set.of(),
                Set.copyOf(java.util.List.of(args[3], args[4]))));
    }
    static void run(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        configured(args, environment, (manifest, journal, factory) -> live(args, environment, manifest, journal, factory, connections));
    }
    static void run(String[] args, Map<String, String> environment, Execution execution) throws Exception {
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
        SourceOpenerLedger opener(WorkerRoleFactory factory, int port, String owner, String impl, String demo,
                String governor, String user, Path journal) throws IOException;
    }
    private static void live(String[] args, Map<String, String> environment,
            CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory) throws Exception {
        live(args, environment, manifest, journal, factory, new Connections() {
            public SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) {
                return new SourceCatalogueLedger(port, owner, impl, demo, user, journal);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory, int port, String owner, String impl, String demo,
                    String governor, String user, Path journal) {
                return factory.opener(port, owner, impl, demo, governor, user, journal);
            }
        });
    }
    static void live(String[] args, Map<String, String> environment,
            CatalogueCohortManifest.Manifest manifest, Path journal, WorkerRoleFactory factory, Connections connections) throws Exception {
        if (args.length != 13 || !args[0].equals("--cohort"))
            throw new IOException("BLOCKED: round-opener requires --cohort port owner impl demo governor user journal manifest kind batch-index batch-size filter; deprecated bundled Intake is unavailable for explicit roles");
        int port = Integer.parseInt(args[1]);
        String owner = args[2], impl = args[3], demo = args[4], governor = args[5], user = args[6];
        if (port < 1 || port > 65535 || owner.isBlank() || governor.isBlank() || user.isBlank())
            throw new IllegalArgumentException("explicit round-opener configuration required");
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, governor, owner,
                demo, impl, args[9], Integer.parseInt(args[10]), Integer.parseInt(args[11]), args[12]);
        var lifecycle = IntakeLifecycle.configured(environment);
        try (var connection = connections.catalogue(port, owner, impl, demo, user, journal);
             var sources = factory.catalogue(owner, demo, impl, user, journal, connection.workerRpc());
             var opener = connections.opener(factory, port, owner, impl, demo, governor, user, journal);
             var queue = new SourceOpenerQueue(journal, opener, SourceOpenerQueue.votingWindow(environment), connections.clock())) {
            sources.requireCohortContext(context);
            var clock = connections.clock();
            var collector = connections.collector(environment, clock);
            var scheduler = new SourceOpenerScheduler(collector, opener, queue, clock, SourceOpenerScheduler.Scope.GENERIC);
            var historical = HistoricalOpeningConfig.configured(environment);
            if (historical != null) {
                opener.historicalIdentity(historical);
                var cutoff = HistoricalDecisionReplay.configuredCutoff(environment);
                collector.historicalCutoff(cutoff);
                collector.historicalAllowlist(historical.allowlist());
                scheduler.historicalSelection(new HistoricalPolicySelection(collector.historicalSource(), cutoff, historical.allowlist()));
            }
            scheduler.catalogueRouting(collector::historicalCapture, (number, captured) -> {
                var stored = sources.items(Set.of(number)).get(number);
                if (stored == null || !stored.observation().state().equals("closed")) return null;
                boolean existing = opener.hasRoundOrHistoricalDecision(number)
                        || queue.snapshot().stream().anyMatch(row -> row.binding().number() == number);
                return CatalogueLifecycle.route(number, stored.observation(), captured,
                        HistoricalDecisionReplay.configuredCutoff(environment), clock.instant(), existing,
                        sources::recordClosedWithoutVote);
            });
            try (var worker = new RoundOpenerWorker(journal.resolve("round-opener-" + manifest.identity() + ".progress"),
                    manifest, sources::currentCohortSource, scheduler, queue, opener, null)
                    .administrativeProof(sources::closedCohortDisposition)) {
                do {
                    worker.step(50);
                    if (lifecycle != IntakeLifecycle.INCREMENTAL) return;
                    Thread.sleep(Intake.sourceInterval(environment));
                } while (!Thread.currentThread().isInterrupted());
            }
        }
    }
}
