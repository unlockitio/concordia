// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

final class RoundOpenerCli {
    private RoundOpenerCli() { }
    interface Connections {
        default Clock clock() { return Clock.systemUTC(); }
        default SourceEvidenceCollector collector(Map<String, String> environment, Clock clock) throws IOException {
            return SourceEvidenceCollector.configured(environment, clock);
        }
        SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) throws IOException;
        SourceOpenerLedger opener(WorkerRoleFactory factory, int port, String owner, String impl, String demo,
                String governor, String user, Path journal) throws IOException;
    }
    static void run(String[] args, Map<String, String> environment) throws Exception {
        run(args, environment, new Connections() {
            public SourceCatalogueLedger catalogue(int port, String owner, String impl, String demo, String user, Path journal) {
                return new SourceCatalogueLedger(port, owner, impl, demo, user, journal);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory, int port, String owner, String impl, String demo,
                    String governor, String user, Path journal) {
                return factory.opener(port, owner, impl, demo, governor, user, journal);
            }
        });
    }
    static void run(String[] args, Map<String, String> environment, Connections connections) throws Exception {
        if (args.length < 10 || !args[0].equals("--ledger"))
            throw new IOException("Use --ledger port owner impl demo governor user journal KIND --all or proposals --batch INDEX --size N; --cohort and --limit are retired");
        var selection = OpeningSelection.parse(args[8], Arrays.copyOfRange(args, 9, args.length));
        int port = Math.toIntExact(ProposalRange.positive(args[1]));
        if (port > 65535 || args[2].isBlank() || args[5].isBlank() || args[6].isBlank())
            throw new IllegalArgumentException("explicit round-opener configuration required");
        var journal = IntakeLedger.validateJournal(Path.of(args[7]));
        var factory = new WorkerRoleFactory(WorkerRole.ROUND_OPENER, args[2], Set.of(), Set.copyOf(java.util.List.of(args[3], args[4])));
        var clock = connections.clock();
        int opened = 0, held = 0, already = 0, ineligible = 0;
        try (var connection = connections.catalogue(port, args[2], args[3], args[4], args[6], journal);
             var sources = factory.catalogue(args[2], args[4], args[3], args[6], journal, connection.workerRpc());
             var opener = connections.opener(factory, port, args[2], args[3], args[4], args[5], args[6], journal);
             var queue = new SourceOpenerQueue(journal, opener, SourceOpenerQueue.votingWindow(environment), clock)) {
            var selected = LedgerOpeningSelection.capture(selection, sources::openingSources);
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
            if (selection.range() != null) {
                long present = selected.size();
                long missing = selection.range().last() - selection.range().first() + 1 - present;
                System.out.println("[RoundOpener] range=" + selection.range().first() + ".." + selection.range().last()
                        + " no catalogued source=" + missing);
            }
            for (var source : selected) {
                var previous = queue.snapshot().stream().filter(row -> row.binding().number() == source.number()
                        && row.binding().kind().equals(selection.kind().equals("proposals") ? "proposal" : "milestone")).toList();
                var uncertain = previous.stream().filter(row -> row.state() == SourceOpenerQueue.State.submission_uncertain)
                        .map(row -> row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
                if (!uncertain.isEmpty()) {
                    queue.tickScoped(uncertain);
                    held++;
                    System.out.println("[RoundOpener] source=" + source.number() + " reconciliation-only");
                    continue;
                }
                String lifecycle = opener.openingState(source.number(), selection.kind().equals("proposals") ? "proposal" : "milestone");
                if (Set.of("SourceAttemptLive", "SourceAttemptApproved", "SourceAttemptRejected").contains(lifecycle)) {
                    already++;
                    System.out.println("[RoundOpener] source=" + source.number() + " ledger-state=" + lifecycle);
                    continue;
                }
                if (previous.stream().anyMatch(row -> !matches(source, row.binding()))) {
                    held++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: original source identity changed");
                    continue;
                }
                if (!sources.currentCohortSource(source)) { held++; continue; }
                try {
                    scheduler.batchCycleOfKind(Set.of(source.number()), null, selection.kind().equals("milestones"));
                } catch (SourceHttpFailure unavailable) {
                    held++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: evidence unavailable");
                    continue;
                }
                if (!sources.currentCohortSource(source)) { held++; continue; }
                var rounds = queue.snapshot().stream().filter(row -> matches(source, row.binding()))
                        .map(row -> row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
                if (rounds.isEmpty()) {
                    ineligible++;
                    System.out.println("[RoundOpener] source=" + source.number() + " ineligible");
                    continue;
                }
                for (String round : rounds) {
                    String outcome = queue.tickScoped(Set.of(round));
                    if (outcome.equals("opened")) opened++;
                    else if (outcome.equals("proven-open")) already++;
                    else held++;
                    System.out.println("[RoundOpener] source=" + source.number() + " outcome=" + outcome);
                }
            }
        }
        System.out.println("[RoundOpener] opened=" + opened + " already-open=" + already + " ineligible=" + ineligible + " held=" + held);
    }
    private static boolean matches(CatalogueGenerationView.Source source, SourceOpenerQueue.Binding binding) {
        return binding.number() == source.number() && binding.credentialCid().equals(source.contractId())
                && binding.fingerprint().equals(source.fingerprint());
    }
}
