// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Production composition seam shared by the supported Intake entry points.
 *
 * <p>Builds the two independent opener actions from real configuration and real adapters: Action 1
 * is the existing {@link SourceOpenerScheduler} catalogue/open cycle, Action 2 is the delegated
 * vote registration over existing open topics.
 *
 * <p>Action 2 is strictly optional. When its configuration or authorization is absent or invalid,
 * this seam still returns a working composition whose vote action reports the reason, so Action 1
 * is never blocked by a delegation problem.
 */
public final class IntakeComposition implements AutoCloseable {
    static void explicitWorker(WorkerRole role) throws IOException {
        Objects.requireNonNull(role, "worker role required");
        WorkerRoleFactory.unavailable(role);
    }

    /** Set once at construction; non-final only so the vote action can capture this instance. */
    private IntakeActions actions;
    private final AutoCloseable rpc;
    private final String voteStatus;
    /**
     * Structured result of the most recent vote action, which {@link IntakeActions.Cycle} reduces
     * to summary strings. BATCH needs the per-round outcomes to feed its tallies; FULL and
     * INCREMENTAL keep using the strings and ignore this.
     */
    private volatile DelegatedVoteScanner.Result lastVoteResult = new DelegatedVoteScanner.Result(java.util.List.of());

    private IntakeComposition(IntakeActions actions, AutoCloseable rpc, String voteStatus) {
        this.actions = actions;
        this.rpc = rpc;
        this.voteStatus = voteStatus;
    }

    /** Per-round outcomes of the last vote cycle; empty when the vote action is disabled. */
    public DelegatedVoteScanner.Result lastVoteResult() { return lastVoteResult; }

    private IntakeComposition withActions(IntakeActions bound) {
        this.actions = Objects.requireNonNull(bound, "actions");
        return this;
    }

    /** Why Action 2 is or is not active, for honest startup narration. */
    public String voteStatus() { return voteStatus; }
    public IntakeActions actions() { return actions; }
    public IntakeActions.Cycle cycle() { return actions.cycle(); }

    static void runLifecycle(IntakeLifecycle lifecycle, IntakeLifecycleState state,
            IntakeActions.Catalogue catalogue, Intake.Pause pause, long interval,
            java.util.function.Consumer<String> log) throws IOException, InterruptedException {
        if (lifecycle == IntakeLifecycle.DEFAULT) throw new IllegalArgumentException("explicit lifecycle required");
        if (lifecycle == IntakeLifecycle.BATCH)
            throw new IllegalArgumentException("BATCH runs one bounded chunk through IntakeBatchDriver,"
                    + " not the FULL/INCREMENTAL checkpoint loop");
        if (lifecycle == IntakeLifecycle.INCREMENTAL) state.requireCompleted();
        else state.beginFull();
        do {
            log.accept(catalogue.cycle());
            if (lifecycle == IntakeLifecycle.FULL) { state.complete(); return; }
            pause.sleep(interval);
        } while (!Thread.currentThread().isInterrupted());
    }

    /**
     * Composes both actions. Action 1 is always wired. Action 2 is wired only when an explicit
     * identity configuration is present AND its mapping validates against the actual pinned
     * governor electorate read from the ledger before the service is constructed.
     */
    public static IntakeComposition configured(Map<String, String> environment, int port, String opener,
            String impl, String governorCid, String user, Path journal,
            SourceOpenerScheduler scheduler, Path amendmentManifest) {
        Objects.requireNonNull(scheduler, "catalogue scheduler required");
        return configured(environment, port, opener, impl, governorCid, user, journal,
                () -> scheduler.automaticCycle(amendmentManifest));
    }

    /** Same composition over an already-bound Action 1, so the wiring itself stays under test. */
    static IntakeComposition configured(Map<String, String> environment, int port, String opener,
            String impl, String governorCid, String user, Path journal, IntakeActions.Catalogue catalogue) {
        return configured(environment, opener, impl, governorCid, user, journal, catalogue,
                () -> new DelegatedVoteRpc(port, impl),
                () -> SourceEvidenceCollector.configured(environment, Clock.systemUTC()), Clock.systemUTC());
    }

    @FunctionalInterface interface RpcFactory { DelegatedVoteLedger.Rpc open() throws IOException; }
    @FunctionalInterface interface CollectorFactory { SourceEvidenceCollector open() throws IOException; }

    /**
     * Narrows the discovered open topics before they reach the scanner. BATCH supplies a
     * chunk-membership filter here; FULL and INCREMENTAL supply identity.
     */
    @FunctionalInterface interface TopicScope {
        DelegatedVoteScanner.Topics apply(DelegatedVoteScanner.Topics topics);
        static TopicScope all() { return topics -> topics; }
    }

    static IntakeComposition configured(Map<String, String> environment, String opener,
            String impl, String governorCid, String user, Path journal, IntakeActions.Catalogue catalogue,
            RpcFactory rpcFactory, CollectorFactory collectorFactory, Clock clock) {
        return configured(environment, opener, impl, governorCid, user, journal, catalogue,
                rpcFactory, collectorFactory, clock, TopicScope.all());
    }

    static IntakeComposition configured(Map<String, String> environment, String opener,
            String impl, String governorCid, String user, Path journal, IntakeActions.Catalogue catalogue,
            RpcFactory rpcFactory, CollectorFactory collectorFactory, Clock clock, TopicScope scope) {
        if (environment.containsKey("INTAKE_WORKER_ROLE"))
            throw new IllegalArgumentException("BLOCKED: explicit worker roles cannot use deprecated bundled composition");
        Objects.requireNonNull(catalogue, "catalogue action required");
        Objects.requireNonNull(scope, "topic scope required");
        if (IntakeLifecycle.configured(environment) == IntakeLifecycle.FULL) {
            String reason = "disabled during FULL catalogue lifecycle";
            return new IntakeComposition(new IntakeActions(catalogue, disabled(reason)), null, reason);
        }
        if (environment.get(DelegatedIdentityFile.PATH) == null) {
            String reason = "not configured (" + DelegatedIdentityFile.PATH + " unset)";
            return new IntakeComposition(new IntakeActions(catalogue, disabled(reason)), null, reason);
        }
        DelegatedVoteLedger.Rpc rpc = null;
        try {
            var config = DelegatedIdentityFile.configured(environment);
            if (!config.expectedGovernorCid().equals(governorCid))
                throw new IOException("configured governor pin differs from the running governor");
            rpc = rpcFactory.open();
            // Validate the mapping against the actual pinned governor electorate BEFORE building
            // the service: a mapping that does not match the ledger never reaches a cast path.
            var validated = validateAgainstLedger(rpc, opener, governorCid, config);
            var topics = new DelegatedVoteTopics(rpc, opener, validated);
            var voteJournal = new DelegatedVoteJournal(journal);
            var ledger = new DelegatedVoteLedger(opener, opener, Set.of(), impl, user, rpc, voteJournal);
            var collector = collectorFactory.open();
            var evidence = new DelegatedVoteEvidence(collector, clock, validated).journal(journal).gating(journal,topics::sourceUpdates).interval(Long.parseLong(environment.getOrDefault("INTAKE_POLL_MILLIS","1000"))).sourceInterval(Intake.sourceInterval(environment));
            var service = new DelegatedVoteService(ledger, voteJournal);
            // The scope only narrows WHICH open rounds are in scope. Each topic still carries the
            // live ledger proposal that DelegatedVoteTopics discovered, so votes keep binding to
            // the ledger's AgendaProposal and never to one of our stored pins.
            var scanner = new DelegatedVoteScanner(scope.apply(topics), evidence, service, validated, opener);
            var composition = new IntakeComposition(null, closeable(rpc), "configured (electorate matched)");
            return composition.withActions(new IntakeActions(catalogue, () -> {
                var result = scanner.cycle();
                composition.lastVoteResult = result;
                return result;
            }));
        } catch (IOException | RuntimeException unavailable) {
            if (rpc != null) closeResource(closeable(rpc));
            // Action 1 continues regardless; only delegated registration is withheld.
            String reason = "unavailable: " + describe(unavailable);
            return new IntakeComposition(new IntakeActions(catalogue, disabled(reason)), null, reason);
        }
    }

    /**
     * Reads the actual pinned governor and checks the configured mapping against its permanent and
     * alternate parties. Fails closed when the governor is missing, ambiguous or foreign.
     */
    static DelegatedIdentityConfig validateAgainstLedger(DelegatedVoteLedger.Rpc rpc, String opener,
            String governorCid, DelegatedIdentityConfig config) throws IOException {
        var rows = rpc.active(DelegatedVoteLedger.RULE, "AgendaGovernor", opener, Set.of()).stream()
                .filter(event -> event.getContractId().equals(governorCid)).toList();
        if (rows.size() != 1) throw new IOException("pinned governor missing or ambiguous");
        var governor = rows.getFirst();
        if (!governor.getSignatoriesList().equals(java.util.List.of(opener)))
            throw new IOException("foreign governor signatories");
        var arguments = governor.getCreateArguments();
        if (!IntakeLedger.field(arguments, "opener").getParty().equals(opener))
            throw new IOException("governor opener mismatch");
        var electorate = new java.util.HashSet<String>();
        electorate.addAll(parties(arguments, "permanent"));
        electorate.addAll(parties(arguments, "alternates"));
        // Throws when the mapping does not match the ledger electorate exactly.
        return config.validateElectorate(electorate);
    }

    private static Set<String> parties(com.daml.ledger.api.v2.ValueOuterClass.Record record, String name) throws IOException {
        var map = IntakeLedger.field(IntakeLedger.field(record, name).getRecord(), "map");
        if (!map.hasGenMap()) throw new IOException("expected governor party set");
        var result = new java.util.HashSet<String>();
        for (var entry : map.getGenMap().getEntriesList())
            if (!entry.getKey().hasParty() || !result.add(entry.getKey().getParty()))
                throw new IOException("malformed governor party set");
        return result;
    }

    private static IntakeActions.Votes disabled(String reason) {
        return () -> { throw new IOException("delegated vote registration " + reason); };
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static AutoCloseable closeable(DelegatedVoteLedger.Rpc rpc) {
        return rpc instanceof AutoCloseable resource ? resource : () -> {};
    }
    private static void closeResource(AutoCloseable resource) {
        try { resource.close(); }
        catch (Exception failure) { throw new IllegalStateException("delegated transport close failed", failure); }
    }
    @Override public void close() { if (rpc != null) closeResource(rpc); }
}
