// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

/** Byte parity against digests produced by the Daml canonical encoding. Offline only. */
class HistoricalDecisionCanonicalTest {
 private static HistoricalDecisionEvidence.Outcome outcome(String encoded) {
  return encoded.equals("merged") ? HistoricalDecisionEvidence.Outcome.DECIDED_MERGED
    : HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED;
 }
 @Test void javaDigestMatchesDamlGoldenDigests()throws Exception {
  var cases=new ObjectMapper().readTree(getClass().getResourceAsStream("/historical-decision-digests.json")).path("cases");
  assertEquals(5,cases.size());
  for(var row:cases) {
   var evidence=HistoricalDecisionEvidence.of(row.path("repo").asText(),row.path("number").asLong(),
     outcome(row.path("outcome").asText()),Instant.parse(row.path("decidedAt").asText()),
     row.path("deciderGithubId").asLong(),row.path("githubEventId").asLong(),
     row.path("mergeCommitSha").asText(),row.path("sourceFingerprint").asText());
   assertEquals(row.path("decisionDigest").asText(),evidence.decisionDigest(),row.path("name").asText());
   assertEquals(evidence.decisionDigest(),HistoricalDecisionCanonical.decisionDigestOf(evidence));
  }
 }
 @Test void encodingPinsSchemeOrderAndSixDigitFraction() {
  var evidence=HistoricalDecisionEvidence.of("canton-foundation/canton-dev-fund",197,
    HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,Instant.parse("2026-04-27T23:59:59Z"),
    51727488L,123456L,"0123456789abcdef0123456789abcdef01234567","1".repeat(64));
  assertEquals("[\"babycdf-historical-decision-v1\",\"canton-foundation/canton-dev-fund\",197,\"merged\","
    +"\"2026-04-27T23:59:59.000000Z\",51727488,123456,"
    +"\"0123456789abcdef0123456789abcdef01234567\",\""+"1".repeat(64)+"\"]",evidence.canonical());
 }
 @Test void digestIgnoresDecisionDigestFieldAndSeparatesFieldBoundaries() {
  var a=HistoricalDecisionEvidence.of("repo1",23,HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED,
    Instant.parse("2026-01-02T00:00:00Z"),51727488L,5L,"","2".repeat(64));
  var b=HistoricalDecisionEvidence.of("repo12",3,HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED,
    Instant.parse("2026-01-02T00:00:00Z"),51727488L,5L,"","2".repeat(64));
  assertNotEquals(a.decisionDigest(),b.decisionDigest());
  var tampered=new HistoricalDecisionEvidence(a.repo(),a.number(),a.outcome(),a.decidedAt(),
    a.deciderGithubId(),a.githubEventId(),a.mergeCommitSha(),a.sourceFingerprint(),"3".repeat(64));
  assertEquals(a.decisionDigest(),HistoricalDecisionCanonical.decisionDigestOf(tampered));
  var swapped=HistoricalDecisionEvidence.of(a.repo(),a.number(),a.outcome(),a.decidedAt(),
    a.deciderGithubId(),a.githubEventId(),a.mergeCommitSha(),"4".repeat(64));
  assertNotEquals(a.decisionDigest(),swapped.decisionDigest());
 }
 @Test void outcomeAndMergeShaInvariantsAreEnforced() {
  assertThrows(IllegalArgumentException.class,()->HistoricalDecisionEvidence.of("repo",1,
    HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,Instant.parse("2026-01-01T00:00:00Z"),
    51727488L,1L,"","1".repeat(64)));
  assertThrows(IllegalArgumentException.class,()->HistoricalDecisionEvidence.of("repo",1,
    HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,Instant.parse("2026-01-01T00:00:00Z"),
    51727488L,1L,"0123456789ABCDEF0123456789ABCDEF01234567","1".repeat(64)));
  assertEquals("closed-unmerged",HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED.encoded());
 }
}
