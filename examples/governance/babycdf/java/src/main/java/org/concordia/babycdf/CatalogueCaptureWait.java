// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;

/** Catalogue writer coordination timed out without acquiring ownership. */
public final class CatalogueCaptureWait extends IOException {
    public CatalogueCaptureWait() {
        super("WAIT: catalogue writer ownership unavailable");
    }
}
