package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class RuleTextS5Test {
 @Test void groundedRulesAndExpectedOutcomes()throws Exception{
  String text=Files.readString(Path.of("../demo/fixtures/pr184-concordia.md"));assertEquals(28024,text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);assertEquals("f591787a772848e4537aba5d8ba02be1764647da",EvidenceBundle.blob(text));
  String terms="Each customer counts once per milestone, whether it uses the software directly or through an integration.";
  for(int version:List.of(1,2)){
   var rules=RuleDocument.parse(Files.readAllBytes(Path.of("../rules/rule-v"+version+".json")));assertTrue(rules.verified());
   for(var clause:rules.clauses()){
    var finding=clause.requiredPhrases().isEmpty()&&clause.forbiddenPhrases().isEmpty()?Advisory.finding(text,true,clause):ClauseCheck.evaluate(clause,text,true,false);
    assertEquals("insufficient_evidence",finding.path("status").asText(),clause.id());
    assertEquals("insufficient_evidence",ClauseCheck.evaluate(clause,terms,false).path("status").asText());
   }
   var adoption=rules.clauses().stream().filter(c->c.id().equals("qualifying-adoption")).findFirst().orElseThrow();
   var finding=version==1?ClauseCheck.evaluate(adoption,terms,true,false):Advisory.finding(terms,true,adoption);
   assertEquals(version==1?"fail":"pass",finding.path("status").asText());
  }
  assertEquals(RuleVerdict.Verdict.INCONCLUSIVE,RuleVerdict.parse("{\"verdicts\":[{\"id\":\"c\",\"verdict\":\"PASS\",\"rationale\":\"invented\",\"quotes\":[\"invented unsupported quotation\"]}]}",List.of("c"),text).exact().overall());
 }
}
