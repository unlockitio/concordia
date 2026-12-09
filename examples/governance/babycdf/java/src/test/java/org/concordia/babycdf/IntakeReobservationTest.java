package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
class IntakeReobservationTest {
    @TempDir Path root;
    @Test void unchangedSourceAfterFullAndAdapterRestart() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath());
        assertDoesNotThrow(()->fixture.reobserveAfterFull(false));
    }
    @Test void equivalentSourceWithRenewedCredentialAfterFullAndAdapterRestart() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath());
        assertDoesNotThrow(()->fixture.reobserveAfterFull(true));
    }
}
