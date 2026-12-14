// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class RoundConsumerConfigurationTest {
    @Test void operatorCohortsAndUnknownModesAreRejectedBeforeConnections() {
        assertThrows(IOException.class, () -> RoundConsumerConfiguration.parse(new String[]{"--cohort"}));
        assertThrows(IOException.class, () -> RoundConsumerConfiguration.parse(new String[]{
                "--rounds", "6865", "owner", "a".repeat(64), "b".repeat(64),
                "governor", "user", "/unused", "start"}));
    }
}
