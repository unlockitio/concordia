package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GitVoteTableInputsTest {
    @Test void actualCapturedCloseReportsThreeNamedChoices() throws Exception {
        var json = new ObjectMapper();
        var data = json.readTree(Files.readString(Path.of("../demo/fixtures/concordia/issue-540-comments.json"))).path("data");
        ArrayNode close = json.createArrayNode();
        for (var row : data) if (row.path("id").asLong() == 6792262767L) close.add(row);
        assertEquals(1, close.size());
        var pairs = new ArrayList<DelegatedIdentityConfig.Identity>();
        int i = 0;
        for (String handle : List.of("ali-abrar", "heslin-zenith", "jonathan-ieu", "unused1", "unused2", "unused3", "unused4"))
            pairs.add(new DelegatedIdentityConfig.Identity("fixture-party-" + ++i, handle));
        var config = new DelegatedIdentityConfig(pairs);
        var subject = new AttributedVoteInputs.Subject("canton-foundation/canton-dev-fund", 540, "milestone", "");
        var result = GitVoteTableInputs.extract(subject, "supplied-run", config, close, true);
        assertEquals(AttributedVoteInputs.Routing.PRESENT, result.routing());
        assertEquals(3, result.ballots().size());
        assertEquals(4, result.absentHandles().size());
        assertTrue(result.ballots().stream().allMatch(v -> v.choice() == AttributedVoteInputs.Choice.YES));
        assertEquals("6792262767", result.ballots().getFirst().evidence().commentOrVoteId());
        var now = java.time.Instant.parse("2026-11-23T12:00:00Z");
        var collector = new SourceEvidenceCollector(new SourceEvidenceFetch((u, e) -> { throw new AssertionError("offline"); },
                java.time.Clock.fixed(now, java.time.ZoneOffset.UTC)));
        var issue = json.readTree(Files.readString(Path.of("../demo/fixtures/concordia/issue-540.json"))).path("data");
        var events = json.readTree(Files.readString(Path.of("../demo/fixtures/concordia/issue-540-events.json"))).path("data");
        var batch = collector.milestone(540, now,
                new SourceEvidenceCollector.Capture(issue, now, true, "complete"),
                new SourceEvidenceCollector.Capture(data, now, true, "complete"),
                new SourceEvidenceCollector.Capture(events, now, true, "complete"), Map.of(), Map.of());
        byte[] legacy = batch.manifest();
        var requested = batch.entries().stream().filter(entry -> ((List<?>) entry.payload().get("result")).getFirst().equals("passed")).findFirst().orElseThrow();
        var selected = GitVoteTableInputs.extractRound(subject, "run", config, requested.roundId(), batch, data, true);
        assertEquals(requested.roundId(), selected.roundId());
        assertEquals(AttributedVoteInputs.Routing.PRESENT, selected.inputs().routing());
        assertEquals(3, selected.inputs().ballots().size());
        assertArrayEquals(legacy, batch.manifest());
        for (String replacement : List.of("ordinary unrelated comment", "## Vote created")) {
            var changed = data.deepCopy();
            for (var row : changed) if (row.path("id").asLong() == 6792262767L)
                ((ObjectNode) row).put("body", replacement);
            var rejected = GitVoteTableInputs.extractRound(subject, "run", config, requested.roundId(), batch, changed, true);
            assertEquals(AttributedVoteInputs.Routing.INVALID, rejected.inputs().routing());
            assertTrue(rejected.inputs().ballots().isEmpty());
            assertTrue(rejected.inputs().absentHandles().isEmpty());
        }
        for (String field : List.of("id", "type", "login")) {
            var spoofed = data.deepCopy();
            for (var row : spoofed) if (row.path("id").asLong() == 6792262767L) {
                var producer = (ObjectNode) row.path("user");
                if (field.equals("id")) producer.put(field, 1L);
                else producer.put(field, "wrong");
            }
            assertEquals(AttributedVoteInputs.Routing.INVALID,
                    GitVoteTableInputs.extractRound(subject, "run", config, requested.roundId(), batch, spoofed, true).inputs().routing());
        }
        assertEquals(AttributedVoteInputs.Routing.INVALID, GitVoteTableInputs.extract(subject, "run", config, data, true).routing());
        var failed = json.createArrayNode();
        for (var row : data) if (row.path("id").asLong() == 6469906731L) failed.add(row);
        assertEquals(1, failed.size());
        assertEquals(AttributedVoteInputs.Routing.INVALID, GitVoteTableInputs.extract(subject, "run", config, failed, true).routing());
        assertEquals(AttributedVoteInputs.Routing.INVALID,
                GitVoteTableInputs.extractRound(subject, "run", config, "missing-round", batch, data, true).inputs().routing());
        var proposal = new AttributedVoteInputs.Subject("canton-foundation/canton-dev-fund", 540, "proposal", "");
        assertEquals(AttributedVoteInputs.Routing.PRESENT, GitVoteTableInputs.extract(proposal, "run", config, close, true).routing());
        var malformed = close.deepCopy();
        ((ObjectNode) malformed.get(0)).put("body", malformed.get(0).path("body").asText().replace("In favor |", "Unsupported |"));
        assertEquals(AttributedVoteInputs.Routing.INVALID, GitVoteTableInputs.extract(subject, "run", config, malformed, true).routing());
        var duplicate = close.deepCopy();
        duplicate.add(close.get(0));
        assertEquals(AttributedVoteInputs.Routing.INVALID, GitVoteTableInputs.extract(subject, "run", config, duplicate, true).routing());
        ((ObjectNode) close.get(0)).remove("user");
        assertEquals(AttributedVoteInputs.Routing.INVALID, GitVoteTableInputs.extract(subject, "run", config, close, true).routing());
        assertEquals(AttributedVoteInputs.Routing.NONE, GitVoteTableInputs.extract(subject, "run", config, json.createArrayNode(), true).routing());
    }
}
