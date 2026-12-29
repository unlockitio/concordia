// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.EventOuterClass;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

class OpenerClassificationIsolationTest {
    static String openingVoteComments(long number) {
        String subject="https://api.github.com/repos/"+SourceEvidenceCollector.REPO+"/issues/"+number;
        String at="2026-01-02T00:00:00Z";
        return "[{\"id\":101,\"body\":\"/vote\",\"issue_url\":\""+subject+"\",\"created_at\":\""+at+"\",\"updated_at\":\""+at+"\"},"
                +"{\"id\":102,\"body\":\"## Vote created (#"+number+")\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+number+"#issuecomment-102\",\"issue_url\":\""+subject+"\",\"created_at\":\""+at+"\",\"updated_at\":\""+at+"\","
                +"\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}]";
    }
    @TempDir Path root;
    private static final String PKG = "a".repeat(64);
    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    @Test void absentCheckpointDoesNotGiveOpenerCatalogueClassificationAuthority() throws Exception {
        runBatch(false, false);
    }

    @Test void progressingCheckpointDoesNotGiveOpenerCatalogueClassificationAuthority() throws Exception {
        runBatch(true, false);
    }

    @Test void incompleteHistoryDoesNotIntroduceOpenerClassificationDependency() throws Exception {
        runBatch(false, true);
    }

    @Test void incompleteHistoryDuringProgressDoesNotIntroduceOpenerClassificationDependency() throws Exception {
        runBatch(true, true);
    }

    private void runBatch(boolean progressing, boolean incomplete) throws Exception {
        var fixture = new SourceOpenerRealProofFixture(root.toRealPath()).sourceNumber(4);
        fixture.initialize();
        var credentials = new ArrayList<EventOuterClass.CreatedEvent>();
        for (long number = 1; number <= 3; number++) {
            var observation = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                    "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + number,
                    "proposal", SourceObservation.hash(""), number == 3 ? "closed" : "open",
                    NOW.minusSeconds(172800), NOW, null, "", false, SourceObservation.hash(""), false);
            var wire = observation(observation);
            credentials.add(EventOuterClass.CreatedEvent.newBuilder().setContractId("credential-" + number)
                    .addSignatories("opener").addWitnessParties("opener")
                    .setTemplateId(IntakeLedger.id(PKG, SourceOpenerLedger.CREDENTIAL, "SourceObservationCredential"))
                    .setCreateArguments(record("opener", party("opener"), "repo", text(SourceEvidenceCollector.REPO),
                            "observation", wire, "version", integer(1),
                            "fingerprint", text(SourceCatalogueDigest.digest(wire.getRecord())),
                            "previousDigest", SourceOpenerLedger.none()).getRecord()).build());
        }
        for (var event : fixture.createdRows("SourceObservationCredential")) credentials.add(event.toBuilder()
                .setTemplateId(IntakeLedger.id(PKG, SourceOpenerLedger.CREDENTIAL, "SourceObservationCredential"))
                .addWitnessParties("opener").build());
        var server = new SourceCatalogueLedgerTest.Server();
        server.active.addAll(credentials);
        if (progressing) server.active.add(EventOuterClass.CreatedEvent.newBuilder().setContractId("checkpoint")
                .addSignatories("opener").addWitnessParties("opener")
                .setTemplateId(IntakeLedger.id(PKG, "Cap.Examples.BabyCdf.SourceCatalogue", "SourceCheckpoint"))
                .setCreateArguments(record("opener", party("opener"), "repo", text(SourceEvidenceCollector.REPO),
                        "schema", text(SourceObservationCanonical.SCHEME), "highWater", integer(50),
                        "generation", integer(2), "phase", constructor("FullSweep"), "pageToken", text("next"),
                        "inProgress", bool(true), "completedFullGeneration", integer(1),
                        "overlapsSinceFull", integer(0), "scanFingerprint", text("")).getRecord()).build());
        try (var ledger = new SourceCatalogueLedger("opener", PKG, PKG, "user", root.toRealPath(), server)) {
            var failure = assertThrows(java.io.IOException.class, () -> ledger.recordClosedWithoutVote(3, "d".repeat(64)));
            assertEquals("catalogue disposition requires complete catalogue", failure.getMessage());
        }
        var submitted = new ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var requested = new ArrayList<String>();
        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            String path = uri.getPath();
            requested.add(path);
            boolean closed = path.contains("/3/") || path.endsWith("/3");
            String body;
            if (path.endsWith("events")) {
                if (closed && incomplete) return new SourceEvidenceFetch.Response(503, new byte[0], "", "", Map.of());
                body = closed ? "[{\"id\":3,\"event\":\"closed\",\"actor\":{\"id\":7},\"created_at\":\"2026-02-01T00:00:00Z\"}]" : "[]";
            } else if (path.endsWith("comments")) body = path.contains("/4/") ? openingVoteComments(4) : "[]";
            else if (path.endsWith("files")) body = "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\"" + "c".repeat(40) + "\"}]";
            else if (path.contains("trees")) body = "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\"" + "c".repeat(40) + "\"}]}";
            else {
                boolean champion = path.endsWith("/4");
                body = "{\"number\":" + (closed ? 3 : champion ? 4 : path.endsWith("/2") ? 2 : 1)
                        + ",\"html_url\":\"https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + (closed ? 3 : champion ? 4 : path.endsWith("/2") ? 2 : 1)
                        + "\",\"title\":\"proposal\",\"body\":\"\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"state\":\"" + (closed ? "closed" : "open") + "\",\"merged\":false,\"merged_at\":null,"
                        + "\"created_at\":\"2026-01-01T00:00:00Z\",\"closed_at\":"
                        + (closed ? "\"2026-02-01T00:00:00Z\"" : "null") + ",\"assignees\":"
                        + (champion ? "[{\"login\":\"champion\"}]" : "[]")
                        + ",\"head\":{\"sha\":\"" + "b".repeat(40) + "\"}}";
            }
            return new SourceEvidenceFetch.Response(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));
        var captured = collector.historicalCapture(3);
        assertEquals(incomplete ? CatalogueLifecycle.Route.WAIT : CatalogueLifecycle.Route.CLOSED_WITHOUT_VOTE,
                CatalogueLifecycle.classify(captured, NOW, false).route());
        String[] args = {"--ledger", "6865", "opener", PKG, PKG, "gov", "user", root.toRealPath().toString(),
                "proposals", "--batch", "1", "--size", "50"};
        org.junit.jupiter.api.function.Executable run = () -> RoundOpenerCli.run(args, Map.of("INTAKE_LIFECYCLE", "batch"), new RoundOpenerCli.Connections() {
            public Clock clock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
            public SourceEvidenceCollector collector(Map<String, String> environment, Clock clock) { return collector; }
            public SourceCatalogueLedger catalogue(int p, String o, String i, String d, String u, Path j) {
                return new SourceCatalogueLedger(o, d, i, u, j, server);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory, int p, String o, String i, String d, String g, String u, Path j) {
                var proofs = new IntakeLedger(o, i, d, g, u, j, r -> {}, (party, module, entity) ->
                        entity.equals("SourceObservationCredential") ? credentials : fixture.createdRows(entity), false);
                var delegate = fixture.rpc();
                var rpc = new SourceOpenerLedger.Rpc() {
                    public Instant now() { return NOW; }
                    public List<EventOuterClass.CreatedEvent> active(String module, String entity) throws java.io.IOException {
                        return entity.equals("SourceObservationCredential") ? credentials : delegate.active(module, entity);
                    }
                    public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
                        submitted.add(request);
                        delegate.submit(request);
                    }
                };
                return factory.opener(o, i, g, u, rpc, proofs);
            }
        });
        // Unavailable evidence for one source never stops a later one, and the run still fails.
        if (incomplete) assertThrows(java.io.IOException.class, run);
        else assertDoesNotThrow(run);
        assertEquals(0, server.sends, "opener must never mutate catalogue classification");
        assertEquals(1, submitted.size(), "only the later eligible source may submit any command");
        assertEquals("ProposeAgenda", submitted.getFirst().getCommands().getCommands(0).getExercise().getChoice());
        assertTrue(requested.stream().anyMatch(path -> path.endsWith("/4")), "later source must be processed");
        assertEquals(1, fixture.createdRows("AgendaProposal").size());
        assertEquals(1, fixture.createdRows("AgendaRoundReceipt").size());
        assertTrue(IntakeLedger.text(fixture.createdRows("AgendaRoundReceipt").getFirst().getCreateArguments(), "roundId").endsWith("/pull/4/vote/102"));
        assertTrue(fixture.createdRows("CatalogueDisposition").isEmpty());
    }

    private static com.daml.ledger.api.v2.ValueOuterClass.Value party(String value) {
        return com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty(value).build();
    }
}
