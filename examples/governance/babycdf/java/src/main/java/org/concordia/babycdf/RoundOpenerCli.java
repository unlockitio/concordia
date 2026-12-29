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
        int opened = 0, held = 0, already = 0, ineligible = 0, waiting = 0, failed = 0;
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
                // Opening configuration is independent of historical decision eligibility.
                collector.historicalAllowlist(historical.allowlist());
                scheduler.openingSelection(new OpeningPolicySelection(collector.openingSource(), historical.allowlist()));
            }
            if (selection.range() != null) {
                long present = selected.size();
                long missing = selection.range().last() - selection.range().first() + 1 - present;
                System.out.println("[RoundOpener] range=" + selection.range().first() + ".." + selection.range().last()
                        + " no catalogued source=" + missing);
            }
            for (var source : selected) try {
                var previous = queue.snapshot().stream().filter(row -> row.binding().number() == source.number()
                        && row.binding().kind().equals(selection.kind().equals("proposals") ? "proposal" : "milestone")).toList();
                // These restrictions hold back rounds that are not GitVote rounds, never the search for new votes.
                var natives = previous.stream().filter(row -> !SourceOpenerQueue.external(row.binding())).toList();
                var restricted = natives.stream().filter(row -> row.state() == SourceOpenerQueue.State.submission_uncertain
                        || !matches(source, row.binding())).map(row -> row.binding().roundId())
                        .collect(java.util.stream.Collectors.toSet());
                boolean nativeAllowed = true, nativeFailed = false, attempted = false;
                var uncertain = previous.stream().filter(row -> row.state() == SourceOpenerQueue.State.submission_uncertain)
                        .map(row -> row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
                if (!uncertain.isEmpty()) try {
                    queue.tickScoped(uncertain);
                } catch (IOException | RuntimeException failure) {
                    nativeFailed = true;
                    System.out.println("[RoundOpener] source=" + source.number() + " reconciliation failed: " + failure.getClass().getSimpleName());
                }
                try {
                    String lifecycle = opener.openingState(source.number(), selection.kind().equals("proposals") ? "proposal" : "milestone");
                    if (Set.of("SourceAttemptLive", "SourceAttemptApproved", "SourceAttemptRejected").contains(lifecycle)) {
                        attempted = true;
                        nativeAllowed = false;
                        System.out.println("[RoundOpener] source=" + source.number() + " ledger-state=" + lifecycle);
                    }
                } catch (IOException | RuntimeException failure) {
                    nativeAllowed = false;
                    nativeFailed = true;
                    System.out.println("[RoundOpener] source=" + source.number() + " ledger attempt unreadable: " + failure.getClass().getSimpleName());
                }
                if (!sources.currentCohortSource(source)) {
                    held++;
                    failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: source changed during this run");
                    continue;
                }
                IntakeBatchOutcome.SkipReason skip;
                boolean unusable = false;
                try {
                    // The scheduler records a failed GitHub read as a skip reason instead of throwing it.
                    var collection = scheduler.batchCycleOfKind(Set.of(source.number()), null, selection.kind().equals("milestones"));
                    skip = collection.skips().get(source.number());
                    unusable = collection.unusable().contains(source.number());
                } catch (SourceHttpFailure failure) {
                    skip = IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED;
                }
                if (skip == IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED) {
                    held++;
                    failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: evidence unavailable");
                    continue;
                }
                if (!sources.currentCohortSource(source)) {
                    held++;
                    failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: source changed during this run");
                    continue;
                }
                var rounds = queue.snapshot().stream().filter(row -> matches(source, row.binding())
                                || row.binding().number() == source.number() && SourceOpenerQueue.external(row.binding()))
                        .map(row -> row.binding().roundId()).collect(java.util.stream.Collectors.toSet());
                var votes = queue.snapshot().stream().filter(row -> row.binding().number() == source.number()
                                && SourceOpenerQueue.external(row.binding())).map(row -> row.binding().roundId())
                        .collect(java.util.stream.Collectors.toSet());
                if (unusable) {
                    held++;
                    failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: eligible round has unusable evidence");
                }
                boolean waits = skip == IntakeBatchOutcome.SkipReason.GITVOTE_WAITING;
                if (waits) {
                    waiting++;
                    System.out.println("[RoundOpener] source=" + source.number() + " waiting for a settled GitVote");
                }
                // Held rounds are reconciled only. A later native round of the current revision is not one of them.
                var heldRounds = new java.util.HashSet<String>();
                for (var row : queue.snapshot()) if (row.binding().number() == source.number() && !SourceOpenerQueue.external(row.binding())
                        && row.binding().kind().equals(selection.kind().equals("proposals") ? "proposal" : "milestone")
                        && (!nativeAllowed || restricted.contains(row.binding().roundId()))) heldRounds.add(row.binding().roundId());
                rounds.removeAll(heldRounds);
                // GitVote rounds go first, so a native round they replace is retired instead of failing the run.
                for (String round : rounds.stream().sorted(java.util.Comparator.comparing((String id) -> !votes.contains(id))
                        .thenComparing(java.util.Comparator.naturalOrder())).toList()) try {
                    String outcome;
                    // The queue caps head retries per round.
                    do outcome = queue.tickScoped(Set.of(round)); while (outcome.equals("head-retry"));
                    if (outcome.equals("opened")) opened++;
                    else if (outcome.equals("proven-open")) already++;
                    else held++;
                    if (unresolved(queue, round, outcome)) failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " outcome=" + outcome);
                } catch (IOException | RuntimeException failure) {
                    held++;
                    failed++;
                    System.out.println("[RoundOpener] source=" + source.number() + " round=" + SourceOpenerQueue.oneLine(round)
                            + " failed: " + failure.getClass().getSimpleName());
                }
                // An unsent held round that a GitVote or a later round replaced is retired. It is never sent: the collector no longer confirms it.
                boolean replaced = !votes.isEmpty() || queue.snapshot().stream().anyMatch(row -> rounds.contains(row.binding().roundId())
                        && row.state() == SourceOpenerQueue.State.proven_open);
                if (replaced) for (var row : queue.snapshot())
                    if (heldRounds.contains(row.binding().roundId()) && row.state() == SourceOpenerQueue.State.queued) try {
                        queue.tickScoped(Set.of(row.binding().roundId()));
                    } catch (IOException | RuntimeException failure) {
                        nativeFailed = true;
                        System.out.println("[RoundOpener] source=" + source.number() + " round=" + SourceOpenerQueue.oneLine(row.binding().roundId())
                                + " failed: " + failure.getClass().getSimpleName());
                    }
                if (restricted.stream().anyMatch(heldRounds::contains)) {
                    held++;
                    System.out.println("[RoundOpener] source=" + source.number() + " held: earlier round is reconciled only");
                }
                if (attempted) already++;
                boolean live = attempted;
                nativeFailed |= !queue.unprovenOpen(heldRounds).isEmpty() || queue.snapshot().stream()
                        .filter(row -> heldRounds.contains(row.binding().roundId()))
                        // The ledger already holds this source's attempt, so an unsent round has nothing left to open.
                        .filter(row -> !live || restricted.contains(row.binding().roundId()) || row.state() != SourceOpenerQueue.State.queued)
                        .anyMatch(row -> unresolved(queue, row.binding().roundId(), ""));
                if (nativeFailed) failed++;
                if (rounds.isEmpty() && heldRounds.isEmpty() && !waits && !attempted && !unusable && !nativeFailed) {
                    ineligible++;
                    System.out.println("[RoundOpener] source=" + source.number() + " ineligible");
                }
            } catch (IOException | RuntimeException failure) {
                // One source never stops the others; the run still fails below.
                held++;
                failed++;
                System.out.println("[RoundOpener] source=" + source.number() + " failed: " + failure.getClass().getSimpleName()
                        + " " + SourceOpenerQueue.oneLine(String.valueOf(failure.getMessage())));
            }
        }
        System.out.println("[RoundOpener] opened=" + opened + " already-open=" + already + " ineligible=" + ineligible + " waiting=" + waiting + " held=" + held + " failed=" + failed);
        if (failed > 0) throw new IOException("round-opener finished with " + failed + " unresolved failure(s)");
    }
    /** Whether this round still needs opening or attention. A cancelled, replaced or completed one does not. */
    private static boolean unresolved(SourceOpenerQueue queue, String round, String outcome) {
        if (outcome.equals("blocked") || outcome.equals("proof-pending")) return true;
        var row = queue.snapshot().stream().filter(r -> r.binding().roundId().equals(round)).findFirst().orElseThrow();
        return switch (row.state()) {
            case queued, submission_uncertain -> true;
            case blocked -> SourceOpenerQueue.needsAttention(row);
            default -> false;
        };
    }
    private static boolean matches(CatalogueGenerationView.Source source, SourceOpenerQueue.Binding binding) {
        return binding.number() == source.number() && binding.credentialCid().equals(source.contractId())
                && binding.fingerprint().equals(source.fingerprint());
    }
}
