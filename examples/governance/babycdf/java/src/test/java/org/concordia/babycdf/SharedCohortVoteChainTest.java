// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SharedCohortVoteChainTest {
    @TempDir Path root;
    @Test void capturedManifestOpenerCreatedCidIsConsumedByRealVoteLedger() throws Exception {
        var opened = new SourceOpenerRealProofFixture(root.toRealPath());
        assertTrue(opened.attestWithDeadline());
        var manifest = opened.sharedManifest();
        var actual = opened.createdRows("AgendaProposal").getFirst();
        var binding = opened.openedRound();
        var wire = new DelegatedVoteServiceTest.Wire();
        var old = wire.rows.get(DelegatedVoteLedger.RULE + ":AgendaProposal").getFirst();
        var proposal = old.getCreateArguments().toBuilder().clearFields();
        for (var field : old.getCreateArguments().getFieldsList()) {
            var value = switch (field.getLabel()) {
                case "roundId" -> IntakeLedger.txt(binding.roundId());
                case "actionCid" -> IntakeLedger.field(actual.getCreateArguments(), "actionCid");
                case "sourceSnapshot" -> IntakeLedger.field(actual.getCreateArguments(), "sourceSnapshot");
                default -> field.getValue();
            };
            proposal.addFields(IntakeLedger.f(field.getLabel(), value));
        }
        wire.rows.put(DelegatedVoteLedger.RULE + ":AgendaProposal", new ArrayList<>(List.of(
                old.toBuilder().setContractId(actual.getContractId()).setCreateArguments(proposal).build())));
        var ballot = wire.rows.get(DelegatedVoteLedger.RULE + ":AgendaBallot").getFirst();
        var ballotArgs = ballot.getCreateArguments().toBuilder().clearFields();
        for (var field : ballot.getCreateArguments().getFieldsList()) ballotArgs.addFields(IntakeLedger.f(field.getLabel(),
                field.getLabel().equals("roundId") ? IntakeLedger.txt(binding.roundId())
                : field.getLabel().equals("actionCid") ? IntakeLedger.field(actual.getCreateArguments(), "actionCid") : field.getValue()));
        wire.rows.put(DelegatedVoteLedger.RULE + ":AgendaBallot", new ArrayList<>(List.of(ballot.toBuilder().setCreateArguments(ballotArgs).build())));
        var rpc = new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return wire.now(); }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity, String actor, Set<String> readers) {
                return wire.active(module, entity, actor, readers);
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
                var args = request.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
                assertEquals(actual.getContractId(), IntakeLedger.field(args, "proposalCid").getContractId());
                wire.submit(request);
                var receipts = wire.rows.get(DelegatedVoteLedger.MODULE + ":DelegatedVoteEvidence");
                var receipt = receipts.getFirst();
                var fields = receipt.getCreateArguments().toBuilder().clearFields();
                for (var field : receipt.getCreateArguments().getFieldsList()) fields.addFields(IntakeLedger.f(field.getLabel(),
                        field.getLabel().equals("proposalCid") ? DelegatedVoteServiceTest.cid(actual.getContractId())
                        : field.getLabel().equals("roundId") ? IntakeLedger.txt(binding.roundId()) : field.getValue()));
                receipts.set(0, receipt.toBuilder().setCreateArguments(fields).build());
            }
        };
        var ledger = new DelegatedVoteLedger("opener", "package", "user", rpc);
        var subject = ledger.subjectOf(proposal.build());
        var evidence = new AttributedVoteInputs.Evidence("https://github.com/" + SourceEvidenceCollector.REPO + "/pull/184#issuecomment-9", "9", subject.sha());
        var input = new GitVoteTableInputs.RoundInputs(binding.roundId(), AttributedVoteInputs.prepare(subject,
                "chain", wire.f.config, true, true, List.of(new AttributedVoteInputs.Observation("h1", AttributedVoteInputs.Choice.YES, evidence))));
        var service = new DelegatedVoteService(ledger, new DelegatedVoteJournal(root));
        try (var worker = new VoteImporterWorker(root.resolve("chain.progress"), manifest, source -> true,
                new VoteImporterWorker.Votes() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws java.io.IOException {
                return ledger.read("auth", actual.getContractId()).receipts().stream().anyMatch(receipt ->
                        receipt.proposalCid().equals(actual.getContractId()) && receipt.roundId().equals(binding.roundId())
                        && receipt.evidence().equals(evidence)) ? CatalogueWorkerProgress.Proof.APPLIED : CatalogueWorkerProgress.Proof.NOT_APPLIED;
            }
            public void importVotes(CatalogueGenerationView.Source source) throws java.io.IOException {
                assertEquals(binding.credentialCid(), source.contractId());
                var result = service.record("opener", "auth", actual.getContractId(), wire.f.config, input);
                assertEquals(DelegatedVoteService.Status.RECORDED, result.status(), result.reason());
                throw new java.io.IOException("crash after actual vote receipt before cursor completion");
            }
        })) { assertThrows(java.io.IOException.class, () -> worker.step(50)); }
        assertEquals(1, wire.submissions);
        try (var resumed = new VoteImporterWorker(root.resolve("chain.progress"), manifest, source -> true,
                new VoteImporterWorker.Votes() {
            public CatalogueWorkerProgress.Proof proof(CatalogueGenerationView.Source source) throws java.io.IOException {
                return ledger.read("auth", actual.getContractId()).receipts().isEmpty()
                        ? CatalogueWorkerProgress.Proof.NOT_APPLIED : CatalogueWorkerProgress.Proof.APPLIED;
            }
            public void importVotes(CatalogueGenerationView.Source source) { fail("completed vote must not resubmit"); }
        })) { resumed.step(50); }
        assertEquals(1, wire.submissions);
    }
}
