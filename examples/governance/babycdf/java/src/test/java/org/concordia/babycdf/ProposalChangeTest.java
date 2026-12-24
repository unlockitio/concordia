// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProposalChangeTest {
    static List<String> file(String path,String status) { return List.of(path,status,"b".repeat(40),status.equals("renamed")?"proposals/previous.md":""); }
    @Test void maintenancePullRequestsDoNotQualify() {
        assertFalse(SourceEvidenceCollector.proposalChange(List.of(file(".github/pull_request_template.md","added"),file("proposals/_template.md","added"))),"#1");
        for(int number:List.of(133,258))assertFalse(SourceEvidenceCollector.proposalChange(List.of(file("proposals/_template.md","modified"))),"#"+number);
        var renamed=new ArrayList<List<String>>();
        renamed.add(file("proposals/2026-03-Certora-daml_package_analyzer_proposal .md","renamed"));
        for(int i=1;i<33;i++)renamed.add(file("proposals/renamed-"+i+".md","renamed"));
        assertFalse(SourceEvidenceCollector.proposalChange(renamed),"#385: renamed remains excluded regardless of whitespace changes");
    }
    @Test void addedProposalsAndAmendmentsQualify() {
        for(String path:List.of("proposals/PartyLayer-Wallet-SDK.md","proposals/2026-02-Development-Fund-Proposal-ISS-based-BFT.md","rfps/security-assurance-incident-readiness/x.md","proposals/X.MD","proposals/sub/x.md"))
            assertTrue(SourceEvidenceCollector.proposalChange(List.of(file(path,"added"))),path);
        assertTrue(SourceEvidenceCollector.proposalChange(List.of(file("proposals/2026-02-DA-ISS-based-BFT.md","modified"),file("rfps/security-assurance-incident-readiness/2026-08-RFP-23-Financial-Privacy-Inc-TEE-covalidator.md","modified"))),"#1002");
        assertTrue(SourceEvidenceCollector.proposalChange(List.of(file("proposals/amendment.md","modified"))));
    }
    @Test void excludedStatusesTemplatesAndNonMarkdown() {
        for(String status:List.of("removed","renamed","copied","changed","unchanged"))assertFalse(SourceEvidenceCollector.proposalChange(List.of(file("proposals/x.md",status))),status);
        for(String path:List.of("proposals/image.png","proposals/TEMPLATE.MD","rfps/sub/Proposal-Template.md","other/x.md"))assertFalse(SourceEvidenceCollector.proposalChange(List.of(file(path,"added"))),path);
        assertFalse(SourceEvidenceCollector.proposalChange(List.of()));
    }
    @Test void pathBoundariesAreExact() {
        for(String path:List.of("xproposals/a.md","docs/proposals/a.md"))assertFalse(SourceEvidenceCollector.proposalChange(List.of(file(path,"added"))),path);
        for(String path:List.of("proposals/ 2026-04-x.md","proposals/a .md"))assertTrue(SourceEvidenceCollector.proposalChange(List.of(file(path,"added"))),path);
    }
    @Test void malformedRowsNeverProduceDefinitiveExclusion() {
        assertNull(SourceEvidenceCollector.proposalChange(null));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(List.of("proposals/x.md",""))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(file("proposals/x.md",""))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(file("proposals/x.md","added"),file("proposals/y.md","unknown"))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(List.of("proposals/_template.md","modified","",""))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(List.of("proposals/_template.md","modified","invalid",""))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(List.of("proposals/_template.md","renamed","b".repeat(40),""))));
        assertNull(SourceEvidenceCollector.proposalChange(List.of(List.of("proposals/_template.md","renamed","b".repeat(40),"proposals/../x.md"))));
    }
    @Test void skipReasonIsRecognized() {
        assertEquals("not_a_proposal_change",IntakeBatchOutcome.SkipReason.NOT_A_PROPOSAL_CHANGE.key());
        assertEquals(IntakeBatchOutcome.SkipReason.NOT_A_PROPOSAL_CHANGE,SourceOpenerScheduler.skipReason("not_a_proposal_change"));
    }
}
