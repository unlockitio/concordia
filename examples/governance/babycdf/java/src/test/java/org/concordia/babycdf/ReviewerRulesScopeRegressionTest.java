package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewerRulesScopeRegressionTest {
 @Test void v1MissingAuditStillHoldsAfterOrdinarySourceScopeWidens()throws Exception {
  var event=ReviewerAllRoundsTest.round(2000,null,ConcordiaDemoScope.REPO);
  var rulePath=Path.of("../rules/rule-v1.json");
  var ref=new RuleDocument.Ref("rules/rule-v1.json",null,RuleDocument.sha(Files.readAllBytes(rulePath)));
  var resolved=RuleDocument.runtime(ref);
  assertTrue(resolved.verified());assertEquals(1,resolved.version());
  var ledger=new Reviewer.LedgerRuleGateway(){
   public List<Reviewer.EffectiveRule> activeRules(){return List.of(new Reviewer.EffectiveRule("architecture-v1","architecture-review",1,resolved.clauses(),ref,null));}
   public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> agendaEvents(){return List.of(event);}
   public String roundOutcome(IntegratedAgendaSnapshot agenda){return "PENDING";}
  };
  var result=new AgendaFollowingReview(ReviewerAllRoundsTest.api(Set.of(2000L),new ArrayList<>())).cycle(ledger);
  var review=result.path("reviews").get(0);
  assertTrue(review.path("pinned").asBoolean());
  assertEquals(1,review.path("rule_version_evaluated").asInt());
  assertEquals(Recommendation.Verdict.HOLD,Recommendation.verdict(review.path("findings")));
 }
 @Test void rootRulesPinAndArchitectureSubjectSeparationRemainConservative()throws Exception {
  String root="[\""+ConcordiaDemoScope.ROOT_HEAD+"\",[[\"proposals/concordia.md\",\"added\",\""+ConcordiaDemoScope.ROOT_BLOB+"\",\"\"]]]";
  assertTrue(ConcordiaDemoScope.proposal(184,ConcordiaDemoScope.REPO,Advisory.JSON.readTree(root)));
  assertFalse(ConcordiaDemoScope.proposal(184,ConcordiaDemoScope.REPO,Advisory.JSON.readTree(root.replace(ConcordiaDemoScope.ROOT_HEAD,"a".repeat(40)))));
  assertFalse(ConcordiaDemoScope.proposal(184,ConcordiaDemoScope.REPO,Advisory.JSON.readTree(root.replace(ConcordiaDemoScope.ROOT_BLOB,"b".repeat(40)))));
  var result=Advisory.JSON.createObjectNode().put("rule_version",1).put("rule_id","architecture-review").put("rule_contract_id","architecture-v1");
  var row=result.putArray("reviews").addObject().put("kind","proposal_pr").put("number",184).put("url","https://github.com/"+ConcordiaDemoScope.REPO+"/pull/184").put("pinned",true).put("revision",ConcordiaDemoScope.ROOT_BLOB);
  row.putArray("findings").addObject().put("status","insufficient_evidence");
  assertEquals(Recommendation.Verdict.HOLD,Recommendation.verdict(row.path("findings")));
  result.putArray("open_agendas").addObject().put("round_id","architecture-v1").put("subject_url",row.path("url").asText()).put("subject_body","Architecture proposal-blob:"+"a".repeat(40));
  var lines=Recommendation.lines(result,new HashSet<>());
  assertEquals(1,lines.size());assertTrue(lines.get(0).contains("BLOCKED"),lines.toString());assertFalse(lines.get(0).contains("APPROVE"));
 }
}
