// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.concordia.babycdf.SourceCatalogueCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end through the REAL {@link SourceOpenerQueue#tickScoped} and the REAL
 * {@link SourceOpenerLedger#classify}, over a fake ACS that returns version-1 credentials the way
 * the Ledger API really does: with the trailing {@code previousDigest} Optional OMITTED.
 *
 * <p>This is the fresh-network path that failed live. The queue-level tests use a fake Ledger, so
 * they cannot catch a defect inside the real adapter; this test can, and does.
 */
class RealTickElidedCredentialTest {
    @TempDir Path root;
    static final String PKG = SourceCatalogueLedgerTest.PKG;
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    static ValueOuterClass.Value party() { return ValueOuterClass.Value.newBuilder().setParty("opener").build(); }
    static ValueOuterClass.Value some(ValueOuterClass.Value v) {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();
    }
    static ValueOuterClass.Value none() {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder()).build();
    }
    static ValueOuterClass.Value cid(String v) { return ValueOuterClass.Value.newBuilder().setContractId(v).build(); }
    static EventOuterClass.CreatedEvent event(String id, String entity, ValueOuterClass.Value value) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(id)
                .setTemplateId(IntakeLedger.id(PKG, "Cap.Examples.BabyCdf.RuleVote", entity))
                .setCreateArguments(value.getRecord()).addSignatories("opener").addWitnessParties("opener").build();
    }

    /** Strips a label from a record, exactly as the Ledger API elides a trailing None. */
    private static EventOuterClass.CreatedEvent elide(EventOuterClass.CreatedEvent e, String label) {
        var args = e.getCreateArguments().toBuilder();
        for (int i = args.getFieldsCount() - 1; i >= 0; i--)
            if (args.getFields(i).getLabel().equals(label)) args.removeFields(i);
        return e.toBuilder().setCreateArguments(args).build();
    }

    @Test void realQueueAndRealAdapterOpenEveryRoundFromElidedVersionOneCredentials() throws Exception {
        root = root.toRealPath();
        String repo = SourceEvidenceCollector.REPO;
        String head = "a".repeat(40);
        String content = "concordia proposal body\n";
        String blob = EvidenceBundle.blob(content);
        var rows = new HashMap<String, List<EventOuterClass.CreatedEvent>>();
        var sent = new ArrayList<CommandServiceOuterClass.SubmitAndWaitRequest>();

        rows.put("AgendaGovernor", List.of(PrimaryRightsFixtures.governor(
                event("gov", "AgendaGovernor", record("opener", party())), "test-cdf",
                List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e"))));
        rows.put("RegisteredVotingRight", PrimaryRightsFixtures.rights("opener", "test-cdf",
                List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e"), NOW));

        var observations = new HashMap<Long, SourceObservation>();
        for (long number : new long[]{473, 475}) {
            observations.put(number, new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                    "https://github.com/" + repo + "/pull/" + number, "Subject " + number,
                    SourceObservation.hash("body"), "open", Instant.parse("2026-11-21T00:00:00Z"),
                    Instant.parse("2026-11-21T00:00:00Z"), null, "", false, SourceObservation.hash("body"), false));
        }
        // Issue the credentials through the real catalogue, then ELIDE the trailing previousDigest
        // from every one of them, which is exactly what a fresh ledger returns for version 1.
        var server = new SourceCatalogueLedgerTest.Server();
        try (var catalogue = new SourceCatalogueLedger("opener", PKG, "user", root, server)) {
            new JavaSourceIngestion(catalogue,
                    c -> new JavaSourceIngestion.Page(List.copyOf(observations.values()), "", true), s -> {}).cycle();
        }
        var credentials = server.active.stream()
                .filter(e -> e.getTemplateId().getEntityName().equals("SourceObservationCredential"))
                .map(e -> elide(e, "previousDigest")).toList();
        assertFalse(credentials.isEmpty(), "the catalogue must have issued credentials");
        for (var credential : credentials)
            assertTrue(credential.getCreateArguments().getFieldsList().stream()
                    .noneMatch(f -> f.getLabel().equals("previousDigest")), "previousDigest must be elided");
        rows.put("SourceObservationCredential", credentials);

        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((u, e) -> {
            String path = u.getPath();
            String body;
            if (path.endsWith("files"))
                body = "[{\"filename\":\"proposals/concordia-new.md\",\"status\":\"added\",\"sha\":\"" + blob + "\"}]";
            else if (path.contains("trees"))
                body = "{\"truncated\":false,\"tree\":[{\"path\":\"proposals/concordia-new.md\",\"type\":\"blob\",\"sha\":\"" + blob + "\"}]}";
            else if (path.contains("commits"))
                body = "{\"sha\":\"" + head + "\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
            else
                body = "{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + head + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(), "", "", Map.of());
        }, Clock.fixed(NOW, ZoneOffset.UTC)));

        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
                return rows.getOrDefault(entity, List.of());
            }
            void append(String entity, EventOuterClass.CreatedEvent value) {
                var list = new ArrayList<>(rows.getOrDefault(entity, List.of()));
                list.add(value);
                rows.put(entity, list);
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest command) throws java.io.IOException {
                sent.add(command);
                var args = command.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
                String round = IntakeLedger.text(args, "roundId");
                var source = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
                String credentialCid = IntakeLedger.field(source, "credentialCid").getContractId();
                var credential = rows.get("SourceObservationCredential").stream()
                        .filter(c -> c.getContractId().equals(credentialCid)).findFirst().orElseThrow();
                var credentialArgs = credential.getCreateArguments();
                var wire = IntakeLedger.field(credentialArgs, "observation");
                long number = round.endsWith("/473") ? 473 : 475;
                var copied = record("sourceCid", IntakeLedger.field(source, "credentialCid"), "opener", party(),
                        "observation", wire, "fingerprint", IntakeLedger.field(credentialArgs, "fingerprint"),
                        "version", integer(1), "previousDigest", none(),
                        "evidenceDigest", text(SourceObservation.hash("body")),
                        "pin", IntakeLedger.field(source, "pin"), "roundId", text(round),
                        "originalProposal", integer(number), "previousRound", IntakeLedger.field(source, "previousRound"));
                String suffix = "-" + sent.size();
                append("AgendaProposal", event("pending" + suffix, "AgendaProposal",
                        record("opener", party(), "proposer", IntakeLedger.field(args, "proposer"),
                                "actionCid", cid("action" + suffix), "roundId", text(round),
                                "closesAt", IntakeLedger.field(args, "closesAt"),"authority",IntakeLedger.field(args,"authority"),
                                "subject", record("url", text(observations.get(number).url()), "body",
                                        IntakeLedger.field(credentialArgs, "fingerprint")),
                                "sourceSnapshot", some(copied))));
                append("AgendaRoundReceipt", event("receipt" + suffix, "AgendaRoundReceipt",
                        record("opener", party(), "proposer", party(), "roundId", text(round),
                                "baseVersion", integer(0), "agenda", IntakeLedger.field(args, "agenda"),
                                "actionCid", cid("action" + suffix), "sourceSnapshot", some(copied))));
                append("AgendaAction", event("action" + suffix, "AgendaAction",
                        record("opener", party(), "baseVersion", integer(0),
                                "agenda", IntakeLedger.field(args, "agenda"), "sourceSnapshot", some(copied))));
            }
        };

        Path journal = Files.createDirectory(root.resolve("queue"));
        var logs = new ArrayList<String>();
        java.util.concurrent.Callable<IntakeLedger> proofs = () -> new IntakeLedger("opener", PKG, PKG, "gov", "user",
                journal, r -> fail("proof only"), (p, m, e) -> rows.getOrDefault(e, List.of()), false);

        try (var opener = new SourceOpenerLedger("opener", PKG, "gov", "user", rpc, proofs.call());
             var queue = new SourceOpenerQueue(journal, opener, Duration.ofDays(21),
                     Clock.fixed(NOW, ZoneOffset.UTC), logs::add)) {
            for (long number : new long[]{473, 475}) {
                var ready = collector.readyProposal(number, NOW).orElseThrow();
                queue.enqueue(ready, opener.bind(ready));
            }
            // Pre-fix: the real classify() threw "BLOCKED: malformed field previousDigest" here,
            // AFTER the first submission, and every later tick threw again.
            assertEquals("opened", queue.tickScoped(Set.of(
                    queue.snapshot().getFirst().binding().roundId())), "the first round must open");
            assertEquals("opened", queue.tick(), "the second round must open too");
            assertEquals(2, sent.size(), "exactly one submission per round");
            assertEquals(2, queue.snapshot().size());
            for (var row : queue.snapshot())
                assertEquals(SourceOpenerQueue.State.proven_open, row.state(),
                        "every round must be proven open from an elided version-1 credential");
            // A further tick must neither resubmit nor fail.
            assertEquals("proven-open", queue.tick());
            assertEquals(2, sent.size(), "no replay");
        }
    }
}
