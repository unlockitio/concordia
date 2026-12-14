// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.*;
import java.util.Arrays;

final class HistoricalConsumerJournal {
    private HistoricalConsumerJournal() { }
    static void reconcile(Path journal, ServiceLedgerRpc rpc, String owner, java.util.Set<String> members) throws IOException {
        try (var files = Files.list(journal)) {
            for (var file : files.filter(p -> p.getFileName().toString().matches("babycdf-historical-consumer-v1-[0-9a-f]{64}[.]intent")).toList()) {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("invalid historical intent path");
                byte[] payload = IntakeLedger.readMarker(file);
                String[] parts = new String(payload, java.nio.charset.StandardCharsets.US_ASCII).split("\n", -1);
                if (parts.length != 2) throw new IOException("invalid historical intent");
                byte[] command;
                try { command = java.util.Base64.getDecoder().decode(parts[1]); }
                catch (IllegalArgumentException invalid) { throw new IOException("invalid historical intent encoding", invalid); }
                if (!parts[0].equals(SourceObservation.hash(java.util.HexFormat.of().formatHex(command))))
                    throw new IOException("historical intent checksum mismatch");
                var request = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
                if (!file.getFileName().toString().equals("babycdf-historical-consumer-v1-" + SourceObservation.hash(request.getCommands().getCommandId()) + ".intent")
                        || !request.getCommands().getActAsList().equals(java.util.List.of(owner))
                        || request.getCommands().getReadAsCount() != 0 || request.getCommands().getCommandsCount() != 1)
                    throw new IOException("historical intent identity mismatch");
                var exercise = request.getCommands().getCommands(0).getExercise();
                if (!exercise.getChoice().equals("RecordHistoricalDecision")
                        || !exercise.getTemplateId().getModuleName().equals(HistoricalDecisionLedger.HISTORICAL_MODULE)
                        || !exercise.getTemplateId().getEntityName().equals(HistoricalDecisionLedger.AUTHORIZATION)
                        || exercise.getContractId().isBlank())
                    throw new IOException("historical intent command mismatch");
                if (!ServiceLedgerValues.parties(exercise.getChoiceArgument().getRecord(), "members").equals(members))
                    throw new IOException("historical intent electorate mismatch");
                var expected = HistoricalDecisionLedger.decode(IntakeLedger.field(exercise.getChoiceArgument().getRecord(), "evidence").getRecord());
                var matches = new java.util.ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
                for (var event : rpc.active(HistoricalDecisionLedger.HISTORICAL_MODULE, HistoricalDecisionLedger.ATTESTATION)) {
                    var record = event.getCreateArguments();
                    var evidence = HistoricalDecisionLedger.decode(ServiceLedgerValues.record(record, "evidence"));
                    if (!evidence.repo().equals(expected.repo()) || evidence.number() != expected.number()) continue;
                    if (!evidence.equals(expected) || !ServiceLedgerValues.party(record, "opener").equals(owner)
                            || !ServiceLedgerValues.parties(record, "members").equals(members))
                        throw new IOException("historical reconciliation authority/evidence mismatch");
                    matches.add(event);
                }
                if (matches.size() > 1) throw new IOException("ambiguous historical reconciliation");
                if (matches.size() == 1) {
                    if (matches.getFirst().getContractId().isBlank()) throw new IOException("historical completion contract missing");
                    String receipt = file.getFileName().toString().replace(".intent", ".receipt");
                    String contract = matches.getFirst().getContractId();
                    if (contract.chars().anyMatch(Character::isWhitespace)) throw new IOException("invalid historical completion contract");
                    String body = "babycdf-historical-completion/v1\n" + parts[0] + "\n" + contract + "\n" + expected.decisionDigest() + "\n";
                    byte[] completion = (body + SourceObservation.hash(body) + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    Path target = journal.resolve(receipt);
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        if (!Arrays.equals(IntakeLedger.readMarker(target), completion)) throw new IOException("historical completion mismatch");
                    } else IntakeLedger.recordHistoricalMarker(journal, receipt, completion);
                }
            }
        }
    }
    static void beforeSubmit(Path journal, byte[] command) throws IOException {
        var request = com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
        String marker = "babycdf-historical-consumer-v1-" + SourceObservation.hash(
                request.getCommands().getCommandId()) + ".intent";
        String digest = SourceObservation.hash(java.util.HexFormat.of().formatHex(command));
        byte[] payload = (digest + "\n" + java.util.Base64.getEncoder().encodeToString(command))
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        Path existing = journal.resolve(marker);
        if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            if (!Arrays.equals(IntakeLedger.readMarker(existing), payload))
                throw new IOException("historical intent checksum/binding mismatch");
            throw new IOException("historical intent uncertain; reconcile authoritative attestation, no resubmission");
        }
        try { IntakeLedger.recordHistoricalMarker(journal, marker, payload); }
        catch (FileAlreadyExistsException raced) {
            throw new IOException("historical intent already owned; no resubmission", raced);
        }
    }
}
