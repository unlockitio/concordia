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
        if (args.length > 0 && args[0].equals("--selection")) {
            finite(args, environment, connections);
            return;
        }
        configured(args, environment, (manifest, journal, factory) -> live(args, environment, manifest, journal, factory, connections));
    }
    static void run(String[] args, Map<String, String> environment, Execution execution) throws Exception {
        configured(args, environment, execution);
    }
    static void run(String[] args, Map<String, String> environment) throws Exception {
        if (args.length > 0 && args[0].equals("--selection")) {
            finite(args, environment);
            return;
        }
        run(args, environment, (manifest, journal, factory) -> live(args, environment, manifest, journal, factory));
    }

    private static void finite(String[] args, Map<String, String> environment) throws Exception {
        finite(args, environment, new Connections() {
            public SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) {
                return new SourceCatalogueLedger(port, owner, impl, demo, user, journal);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory, int port, String owner, String impl, String demo,
                    String governor, String user, Path journal) {
                return factory.opener(port, owner, impl, demo, governor, user, journal);
            }
        });
    }

    private static void finite(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        if (args.length != 11 || !java.util.Set.of("proposals", "milestones").contains(args[9]))
            throw new IOException("explicit finite selection required");
        int limit = args[10].equals("all") ? Integer.MAX_VALUE : Integer.parseInt(args[10]);
        if (limit < 1) throw new IOException("positive opening limit required");
        var selectionJournal = IntakeLedger.validateJournal(Path.of(args[7]));
        String selectionMarker = "babycdf-selection-v1-" + SourceObservation.hash(Path.of(args[8]).toAbsolutePath().normalize().toString());
        byte[] selection = String.join("\n", java.util.Arrays.copyOfRange(args, 2, args.length))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var selectionPath = selectionJournal.resolve(selectionMarker);
        if (java.nio.file.Files.exists(selectionPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(IntakeLedger.readMarker(selectionPath), selection))
                throw new IOException("BLOCKED: retry must preserve original selection and opening limit");
        } else IntakeLedger.recordSelectionMarker(selectionJournal, selectionMarker, selection);
        var capture = args.clone();
        capture[0] = "capture";
        capture = java.util.Arrays.copyOf(capture, 13);
        capture[10] = "0"; capture[11] = "1"; capture[12] = "ALL";
        connections.capture(capture);
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO, args[5], args[2],
                args[4], args[3], args[9], 0, 1, "ALL");
        var manifest = CatalogueCohortManifest.read(Path.of(args[8]), context);
        String manifestMarker = "babycdf-selection-v1-" + SourceObservation.hash(selectionMarker + ":manifest");
        byte[] manifestIdentity = manifest.identity().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var manifestPath = selectionJournal.resolve(manifestMarker);
        if (java.nio.file.Files.exists(manifestPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (!java.util.Arrays.equals(IntakeLedger.readMarker(manifestPath), manifestIdentity))
                throw new IOException("BLOCKED: captured selection identity changed");
        } else IntakeLedger.recordSelectionMarker(selectionJournal, manifestMarker, manifestIdentity);
        var journal = IntakeLedger.validateJournal(Path.of(args[7]));
        var factory = new WorkerRoleFactory(WorkerRole.ROUND_OPENER, args[2], Set.of(),
                Set.copyOf(java.util.List.of(args[3], args[4])));
        var clock = connections.clock();
        int opened = 0, resumed = 0, reserved = 0, skipped = 0, held = 0, failed = 0;
        try (var connection = connections.catalogue(Integer.parseInt(args[1]), args[2], args[3], args[4], args[6], journal);
             var sources = factory.catalogue(args[2], args[4], args[3], args[6], journal, connection.workerRpc());
             var opener = connections.opener(factory, Integer.parseInt(args[1]), args[2], args[3], args[4], args[5], args[6], journal);
             var queue = new SourceOpenerQueue(journal, opener, SourceOpenerQueue.votingWindow(environment), clock)) {
            var collector = connections.collector(environment, clock);
            var scheduler = new SourceOpenerScheduler(collector, opener, queue, clock, SourceOpenerScheduler.Scope.GENERIC);
            var historical = HistoricalOpeningConfig.configured(environment);
            if (historical != null) {
                opener.historicalIdentity(historical);
                var cutoff = HistoricalDecisionReplay.configuredCutoff(environment);
                collector.historicalCutoff(cutoff); collector.historicalAllowlist(historical.allowlist());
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
            for (var source : manifest.cohort().sources()) {
                if ((long) opened + resumed + reserved >= limit) break;
                int existingSelectionProofs = 0;
                for (var row : queue.snapshot()) {
                    if (row.binding().number() == source.number()
                            && row.binding().credentialCid().equals(source.contractId())
                            && row.binding().fingerprint().equals(source.fingerprint())
                            && opener.proof(row.binding(), queue.persistedDeadline(row.binding().roundId())).isPresent()) existingSelectionProofs++;
                }
                if (existingSelectionProofs > 0) { resumed += existingSelectionProofs; continue; }
                int uncertain = (int) queue.snapshot().stream().filter(row -> row.binding().number() == source.number()
                        && row.state() == SourceOpenerQueue.State.submission_uncertain).count();
                if (uncertain > 0) {
                    var uncertainRounds = queue.snapshot().stream().filter(row -> row.binding().number() == source.number()
                            && row.state() == SourceOpenerQueue.State.submission_uncertain)
                            .map(row -> row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
                    queue.tickScoped(uncertainRounds);
                    int remaining = (int) queue.snapshot().stream().filter(row -> uncertainRounds.contains(row.binding().roundId())
                            && row.state() == SourceOpenerQueue.State.submission_uncertain).count();
                    reserved += remaining; resumed += uncertain - remaining; held += remaining > 0 ? 1 : 0;
                    continue;
                }
                if (!sources.currentCohortSource(source)) { held++; continue; }
                try {
                    var selectedContext = new CatalogueCohortManifest.Context(context.repository(), context.governor(), context.owner(),
                            context.demoPackage(), context.implementationPackage(), context.batchKind(), 0, 1, context.filterScope());
                    var selected = CatalogueCohortManifest.create(selectedContext,
                            new CatalogueGenerationView.Cohort(manifest.cohort().checkpoint(), java.util.List.of(source)));
                    int submitted;
                    try (var worker = new RoundOpenerWorker(journal.resolve("round-opener-" + selected.identity() + ".progress"),
                            selected, sources::currentCohortSource, scheduler, queue, opener, null)
                            .administrativeProof(sources::closedCohortDisposition)
                            .openingBudget(limit == Integer.MAX_VALUE ? 50 : limit - opened - resumed - reserved)) {
                        worker.step(1);
                        submitted = worker.newOpenings();
                    }
                    int proven = 0;
                    for (var row : queue.snapshot()) {
                        if (row.binding().number() != source.number()
                                || !row.binding().credentialCid().equals(source.contractId())
                                || !row.binding().fingerprint().equals(source.fingerprint())) continue;
                        if (opener.proof(row.binding(), queue.persistedDeadline(row.binding().roundId())).isPresent()) proven++;
                    }
                    if (proven > 0) { opened += submitted; skipped += Math.max(0, proven - submitted); }
                    else if (sources.closedCohortDisposition(source)) skipped++;
                    else held++;
                } catch (IOException failure) {
                    failed++;
                    for (var row : queue.snapshot()) {
                        if (row.binding().number() == source.number()
                                && row.binding().credentialCid().equals(source.contractId())
                                && row.binding().fingerprint().equals(source.fingerprint())
                                && row.state() != SourceOpenerQueue.State.submission_uncertain
                                && opener.proof(row.binding(), queue.persistedDeadline(row.binding().roundId())).isPresent()) resumed++;
                    }
                    System.out.println("[RoundOpener] source=" + source.number() + " failed=" + failure.getMessage());
                }
                if (queue.snapshot().stream().anyMatch(row -> row.binding().number() == source.number()
                        && row.state() == SourceOpenerQueue.State.submission_uncertain)) reserved++;
            }
        }
        System.out.println("[RoundOpener] opened=" + opened + " resumed=" + resumed + " uncertain-reservations=" + reserved + " skipped=" + skipped + " held=" + held
                + " failed=" + failed + " shortfall=" + (limit == Integer.MAX_VALUE ? held + failed : Math.max(0, limit - opened - resumed)));
        if (failed > 0) throw new IOException("finite opening selection has failed sources; preserve selection identity for reconciliation");
    }
    interface Connections {
        default void capture(String[] args) throws Exception { CatalogueCohortCli.main(args); }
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
