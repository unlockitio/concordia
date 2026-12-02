// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ServiceSourceSnapshotTest {
    @Test void architectureAndMissingSourceNeverReachExecution() {
        var architecture = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor("Architecture").setValue(ValueOuterClass.Value.getDefaultInstance())).build();
        var none = ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();
        assertThrows(java.io.IOException.class, () -> ServiceSourceSnapshot.validate("opener", architecture, none, "round"));
        var grant = architecture.toBuilder().setVariant(architecture.getVariant().toBuilder().setConstructor("Grant")).build();
        assertThrows(java.io.IOException.class, () -> ServiceSourceSnapshot.validate("opener", grant, none, "round"));
    }
}
