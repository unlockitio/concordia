// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

final class CatalogueCaptureDeadline {
    private final long started;
    private final long budget;
    private final java.util.function.LongSupplier clock;
    CatalogueCaptureDeadline(long budget, java.util.function.LongSupplier clock) {
        this.started = clock.getAsLong();
        this.budget = budget;
        this.clock = clock;
    }
    long remaining() throws CatalogueCaptureWait {
        long remaining = budget - (clock.getAsLong() - started);
        if (remaining <= 0) throw new CatalogueCaptureWait();
        return remaining;
    }
    void check() throws CatalogueCaptureWait { remaining(); }
}
