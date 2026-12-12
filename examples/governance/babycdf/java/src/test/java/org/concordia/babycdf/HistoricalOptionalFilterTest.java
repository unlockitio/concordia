// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HistoricalOptionalFilterTest {
    private Map<String,String> enabled() {
        return new HashMap<>(Map.of(HistoricalOpeningConfig.ENABLED,"true",
                HistoricalOpeningConfig.DECIDER_PARTY,"decider",
                HistoricalOpeningConfig.CREDENTIAL_CID,"credential"));
    }

    @Test void absentFilterSelectsCatalogueCandidates() throws Exception {
        var config=HistoricalOpeningConfig.configured(enabled());
        var selection=new HistoricalPolicySelection(number -> null,
                HistoricalDecisionReplay.APPROVED_CUTOFF,config.allowlist());
        assertTrue(selection.allowlisted(104));
        assertTrue(selection.allowlisted(198));
    }

    @Test void explicitEmptyFilterSelectsNothing() throws Exception {
        var env=enabled(); env.put(HistoricalDecisionReplay.PROPOSALS,"");
        var config=HistoricalOpeningConfig.configured(env);
        var selection=new HistoricalPolicySelection(number -> null,
                HistoricalDecisionReplay.APPROVED_CUTOFF,config.allowlist());
        assertFalse(selection.allowlisted(104));
    }

    @Test void explicitFilterRemainsNarrow() throws Exception {
        var env=enabled(); env.put(HistoricalDecisionReplay.PROPOSALS,"104");
        assertEquals(Set.of(104L),HistoricalOpeningConfig.configured(env).allowlist());
    }

    @Test void catalogueChunksAdvancePastSkippedCandidates() throws Exception {
        var env=enabled();
        assertEquals(java.util.List.of(1L),HistoricalDecisionReplay.selectedChunk(env,java.util.List.of(1L,2L,3L)));
        env.put(IntakeBatchConfig.INDEX,"2");
        assertEquals(java.util.List.of(2L),HistoricalDecisionReplay.selectedChunk(env,java.util.List.of(1L,2L,3L)));
        env.put(IntakeBatchConfig.INDEX,"3");
        assertEquals(java.util.List.of(3L),HistoricalDecisionReplay.selectedChunk(env,java.util.List.of(1L,2L,3L)));
    }

    @Test void explicitEmptyNeverFallsBackToCatalogue() throws Exception {
        var env=enabled(); env.put(HistoricalDecisionReplay.PROPOSALS,"");
        assertTrue(HistoricalDecisionReplay.selectedChunk(env,java.util.List.of(104L)).isEmpty());
    }

    @Test void replayEnabledDoesNotHijackNormalBatchDispatch() throws Exception {
        assertFalse(Intake.historicalReplay(new String[]{"--integrated-demo"},
                Map.of(HistoricalDecisionReplay.ENABLED,"true")));
        assertThrows(java.io.IOException.class,()->Intake.historicalReplay(
                new String[]{"--historical-replay"},Map.of()));
        assertThrows(IllegalArgumentException.class,()->Intake.historicalReplay(
                new String[]{"--historical-replay"},Map.of(HistoricalDecisionReplay.ENABLED,"true")));
    }

    @Test void malformedFilterFailsClosed() {
        var env=enabled(); env.put(HistoricalDecisionReplay.PROPOSALS,"104,broken");
        assertThrows(java.io.IOException.class,()->HistoricalOpeningConfig.configured(env));
    }
}
