// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

public final class Resolver {
    public record Candidate(String proposalCid, String governorCid, String opener,
            int primaryYes, Instant closesAt, byte[] command) {
        public Candidate {
            command = command.clone();
        }
        @Override public byte[] command() { return command.clone(); }
    }
    public record Resolution(String verdict, List<String> executions, String exerciseProof) {
        public Resolution { executions = List.copyOf(executions); }
    }
    public interface Transport {
        List<Candidate> discover() throws IOException;
        Instant now() throws IOException;
        Resolution reconcile(Candidate candidate) throws IOException;
        void submit(Candidate candidate) throws IOException;
        default String roundId(Candidate candidate) throws IOException { return candidate.proposalCid(); }
    }
    private final Transport transport;
    private final ServiceOperationJournal journal;
    private final java.util.function.Consumer<String> log;
    private String heartbeat;

    public Resolver(Transport transport, java.nio.file.Path journal) {
        this(transport, journal, System.out::println);
    }

    public Resolver(Transport transport, java.nio.file.Path journal, java.util.function.Consumer<String> log) {
        this.transport = java.util.Objects.requireNonNull(transport);
        this.journal = new ServiceOperationJournal(journal);
        this.log = java.util.Objects.requireNonNull(log);
    }

    public static void main(String[] args) throws Exception {
        boolean health = args.length == 9 && args[0].equals("health");
        if (args.length == 9) args = java.util.Arrays.copyOfRange(args, 1, args.length);
        if (args.length != 8) throw new IllegalArgumentException("usage: Resolver PORT OPENER IMPL GOVERNOR USER JOURNAL ATTEMPTS INTERVAL_MILLIS");
        int port = Integer.parseInt(args[0]);
        if (!args[4].endsWith("-resolver")) throw new IllegalArgumentException("dedicated Resolver user required");
        try (var rpc = new ServiceLedgerRpc(port, args[1], args[2])) {
            var ledger = new ResolverLedger(rpc, args[1], args[2], args[3], args[4]);
            var readiness = new ServiceReadiness(java.nio.file.Path.of(args[5]), args[1] + ":" + args[2] + ":" + args[3] + ":" + args[4]);
            if (health) { readiness.requireCompleted(); ledger.discover(); return; }
            readiness.reset();
            var service = new Resolver(ledger, java.nio.file.Path.of(args[5]));
            ServiceLoop.run(Integer.parseInt(args[6]), Long.parseLong(args[7]), () -> readiness.cycle(service::step));
        }
    }

    static boolean ready(int primaryYes, Instant now, Instant closesAt) {
        if (primaryYes < 0 || primaryYes > 5) throw new IllegalArgumentException("invalid primary YES count");
        return primaryYes >= 3 || !now.isBefore(closesAt);
    }

    static boolean ready(Candidate candidate, Instant now) throws IOException {
        com.daml.ledger.api.v2.ValueOuterClass.Value attestation;
        try { attestation = historicalAttestation(candidate); }
        catch (com.google.protobuf.InvalidProtocolBufferException opaque) { attestation = null; }
        if (attestation == null) return ready(candidate.primaryYes(), now, candidate.closesAt());
        return attestation.hasOptional() && attestation.getOptional().hasValue() && attestation.getOptional().getValue().hasContractId() || !now.isBefore(candidate.closesAt());
    }

    public Resolution resolve(Candidate candidate) throws IOException {
        String id = ServiceOperationJournal.resolveIdentity(candidate.proposalCid(), candidate.governorCid(), candidate.opener());
        var observed = transport.reconcile(candidate);
        if (observed != null) return observed;
        if (!ready(candidate, transport.now())) return null;
        if (!journal.recordIntent(id, candidate.command())) {
            observed = transport.reconcile(candidate);
            if (observed == null) throw new IOException("BLOCKED: existing resolve intent without exercise-result proof; no replay");
            journal.recordReceipt(id, observed.exerciseProof());
            return observed;
        }
        IOException submission = null;
        try { transport.submit(candidate); }
        catch (IOException uncertain) { submission = uncertain; }
        observed = transport.reconcile(candidate);
        if (observed == null) throw new IOException("BLOCKED: resolution lacks exercise-result proof; no replay", submission);
        journal.recordReceipt(id, observed.exerciseProof());
        return observed;
    }

    private static boolean missingHistoricalEvidence(Candidate candidate) throws IOException {
        var attestation = historicalAttestation(candidate);
        return attestation != null && attestation.hasOptional() && !attestation.getOptional().hasValue();
    }

    private static com.daml.ledger.api.v2.ValueOuterClass.Value historicalAttestation(Candidate candidate) throws IOException {
        var request = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command());
        if (request.getCommands().getCommandsCount() != 1) return null;
        var exercise = request.getCommands().getCommands(0).getExercise();
        if (!exercise.getChoice().equals("ResolveAgenda") || !exercise.getChoiceArgument().hasRecord()) return null;
        if (exercise.getChoiceArgument().getRecord().getFieldsCount() == 0) return null;
        var closure = IntakeLedger.field(exercise.getChoiceArgument().getRecord(), "closure");
        if (!closure.hasVariant() || !closure.getVariant().getConstructor().equals("HistoricalClosure"))
            return null;
        // RuleVote.daml declares `HistoricalClosure with attestationCid`, and a Daml variant with a
        // field block is a RECORD on the wire, exactly as the EvidencePin constructors are read
        // elsewhere. The attestation therefore lives under its own label, and a declared trailing
        // None may be elided, which optionalField resolves to None. A bare Optional is the older
        // encoding and states the same fact, so both are accepted and neither is inferred.
        var value = closure.getVariant().getValue();
        return value.hasRecord()
                ? IntakeLedger.optionalField(value.getRecord(), "attestationCid") : value;
    }

    public int step() throws IOException {
        for (byte[] intent : journal.intents("resolve")) {
            var request = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(intent);
            var commands = request.getCommands();
            if (commands.getCommandsCount() != 1 || !commands.getCommands(0).hasExercise() || commands.getActAsCount() != 1)
                throw new IOException("BLOCKED: malformed persisted resolve command");
            var exercise = commands.getCommands(0).getExercise();
            if (!exercise.getChoice().equals("ResolveAgenda") || !exercise.getChoiceArgument().hasRecord())
                throw new IOException("BLOCKED: unsupported persisted resolve command");
            String proposal = ServiceLedgerValues.contract(exercise.getChoiceArgument().getRecord(), "proposalCid");
            var pending = new Candidate(proposal, exercise.getContractId(), commands.getActAs(0), 0, Instant.MAX, intent);
            var proof = transport.reconcile(pending);
            if (proof == null) throw new IOException("BLOCKED: persisted resolve intent unresolved; no replay");
            journal.recordReceipt(commands.getCommandId(), proof.exerciseProof());
        }
        var candidates = transport.discover();
        if (candidates.size() > 10000) throw new IOException("BLOCKED: resolver candidate bound exceeded");
        var now = transport.now();
        long readyCount = 0;
        for (var candidate : candidates) if (ready(candidate, now)) readyCount++;
        String status = "[Resolver] open=" + candidates.size() + " ready=" + readyCount;
        if (!status.equals(heartbeat)) { log.accept(status); heartbeat = status; }
        int resolved = 0;
        for (var candidate : candidates) {
            String round = transport.roundId(candidate);
            // Read the closure once, before resolving: a malformed command must fail
            // here, never after a successful reconcile has already produced an outcome.
            boolean historicalWithoutEvidence = missingHistoricalEvidence(candidate);
            var resolution = resolve(candidate);
            if (resolution != null) {
                log.accept("[Resolver] round=" + round + " outcome=" + resolution.verdict());
                if (historicalWithoutEvidence) {
                    // RuleVote.daml:544-546 resolves absent evidence to Undecided without
                    // execution. Any other verdict here is a broken coupling, not a result
                    // to narrate silently.
                    if (!resolution.verdict().equals("Undecided"))
                        throw new IOException("BLOCKED: missing historical evidence returned verdict " + resolution.verdict());
                    if (!resolution.executions().isEmpty()) throw new IOException("BLOCKED: missing historical evidence returned execution");
                    log.accept("[Resolver] round=" + round + " REJECTED: no recorded evidence supplied for the public Foundation outcome replayed and attested by synthetic demo parties; no member votes counted; no execution");
                }
                resolved++;
            }
        }
        return resolved;
    }
}
