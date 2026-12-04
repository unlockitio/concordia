// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.List;

public final class Executor {
    public record Candidate(String executableCid, String opener, byte[] command) {
        public Candidate { command = command.clone(); }
        @Override public byte[] command() { return command.clone(); }
    }
    public record Execution(List<String> created, String exerciseProof) {
        public Execution { created = List.copyOf(created); }
    }
    public interface Transport {
        List<Candidate> discover() throws IOException;
        void verifyResolutionLineage(Candidate candidate) throws IOException;
        Execution reconcile(Candidate candidate) throws IOException;
        void submit(Candidate candidate) throws IOException;
        default String effect(Candidate candidate, Execution execution) throws IOException { return "created=" + execution.created().size(); }
    }
    private final Transport transport;
    private final ServiceOperationJournal journal;
    private final java.util.function.Consumer<String> log;
    private String heartbeat;

    public Executor(Transport transport, java.nio.file.Path journal) {
        this(transport, journal, System.out::println);
    }

    public Executor(Transport transport, java.nio.file.Path journal, java.util.function.Consumer<String> log) {
        this.transport = java.util.Objects.requireNonNull(transport);
        this.journal = new ServiceOperationJournal(journal);
        this.log = java.util.Objects.requireNonNull(log);
    }

    public static void main(String[] args) throws Exception {
        boolean health = args.length == 10 && args[0].equals("health");
        if (args.length == 10) args = java.util.Arrays.copyOfRange(args, 1, args.length);
        if (args.length != 9) throw new IllegalArgumentException("usage: Executor PORT OPENER IMPL GOVERNOR USER JOURNAL EXECUTABLE_PACKAGE ATTEMPTS INTERVAL_MILLIS");
        int port = Integer.parseInt(args[0]);
        if (!args[4].endsWith("-executor")) throw new IllegalArgumentException("dedicated Executor user required");
        try (var rpc = new ServiceLedgerRpc(port, args[1], args[2])) {
            var ledger = new ExecutorLedger(rpc, args[1], args[2], args[3], args[4], args[6]);
            var readiness = new ServiceReadiness(java.nio.file.Path.of(args[5]), args[1] + ":" + args[2] + ":" + args[3] + ":" + args[4]);
            if (health) { readiness.requireCompleted(); ledger.discover(); return; }
            readiness.reset();
            var service = new Executor(ledger, java.nio.file.Path.of(args[5]));
            ServiceLoop.run(Integer.parseInt(args[7]), Long.parseLong(args[8]), () -> readiness.cycle(service::step));
        }
    }

    public Execution execute(Candidate candidate) throws IOException {
        transport.verifyResolutionLineage(candidate);
        String id = ServiceOperationJournal.executeIdentity(candidate.executableCid(), candidate.opener());
        var observed = transport.reconcile(candidate);
        if (observed != null) return observed;
        if (!journal.recordIntent(id, candidate.command())) {
            observed = transport.reconcile(candidate);
            if (observed == null) throw new IOException("BLOCKED: existing execute intent without exercise-result proof; no replay");
            journal.recordReceipt(id, observed.exerciseProof());
            return observed;
        }
        IOException submission = null;
        try { transport.submit(candidate); }
        catch (IOException uncertain) { submission = uncertain; }
        observed = transport.reconcile(candidate);
        if (observed == null) throw new IOException("BLOCKED: execution lacks exercise-result proof; no replay", submission);
        journal.recordReceipt(id, observed.exerciseProof());
        return observed;
    }

    public int step() throws IOException {
        for (byte[] intent : journal.intents("execute")) {
            var request = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(intent);
            var commands = request.getCommands();
            if (commands.getCommandsCount() != 1 || !commands.getCommands(0).hasExercise() || commands.getActAsCount() != 1)
                throw new IOException("BLOCKED: malformed persisted execute command");
            var exercise = commands.getCommands(0).getExercise();
            if (!exercise.getChoice().equals("Executable_Execute")) throw new IOException("BLOCKED: unsupported persisted execute command");
            var pending = new Candidate(exercise.getContractId(), commands.getActAs(0), intent);
            transport.verifyResolutionLineage(pending);
            var proof = transport.reconcile(pending);
            if (proof == null) throw new IOException("BLOCKED: persisted execute intent unresolved; no replay");
            journal.recordReceipt(commands.getCommandId(), proof.exerciseProof());
        }
        var candidates = transport.discover();
        if (candidates.size() > 10000) throw new IOException("BLOCKED: executor candidate bound exceeded");
        String status = "[Executor] pending=" + candidates.size();
        if (!status.equals(heartbeat)) { log.accept(status); heartbeat = status; }
        int executed = 0;
        for (var candidate : candidates) {
            var execution = execute(candidate);
            if (execution != null) {
                log.accept("[Executor] executable=" + candidate.executableCid() + " effect=" + transport.effect(candidate, execution));
                executed++;
            }
        }
        return executed;
    }
}
