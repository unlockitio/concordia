// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueCaptureIsolationTest extends AllEligibleSourceRoundsTest {
    @Test void failedCaptureDoesNotStarveHealthySourceAndBoundStopsUnreached() throws Exception {
        var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for(long n=1;n<=4;n++) rows.add(credential(n,true,SourceEvidenceCollector.REPO));
        var logs=new ArrayList<String>();
        var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
            throw new IOException("ordinary capture not expected");
        },java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC)));
        var scheduler=scheduler(rows,Files.createDirectory(root.resolve("mixed")).toRealPath(),logs,collector);
        var reached=new ArrayList<Long>();
        var handled=new ArrayList<Long>();
        scheduler.catalogueRouting(n->{reached.add(n);if(n==1)throw new IOException("unavailable");
            return new HistoricalDecisionInputs.Capture(null,null,null,false, null);},
            (n,capture)->{handled.add(n);return IntakeBatchOutcome.SkipReason.CLOSED_WITHOUT_VOTE;});
        scheduler.batchCycleOfKind(List.of(1L,2L,3L,4L),null,false);
        assertEquals(List.of(1L,2L,3L,4L),reached);
        assertEquals(List.of(2L,3L,4L),handled);
        lastQueue.close();
        logs.clear();reached.clear();
        var stopped=scheduler(rows,Files.createDirectory(root.resolve("stopped")).toRealPath(),logs,collector).evidenceFailureBound(1);
        stopped.catalogueRouting(n->{reached.add(n);throw new IOException("unavailable");},
                (n,capture)->{throw new AssertionError("must not route failed capture");});
        stopped.batchCycleOfKind(List.of(1L,2L,3L,4L),null,false);
        assertEquals(List.of(1L),reached);
        assertTrue(logs.stream().anyMatch(line->line.contains("unreached")));
        lastQueue.close();
    }
}
