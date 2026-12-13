// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;

/** A generation cannot yet be captured without mixing checkpoints. */
public final class CatalogueCaptureWait extends IOException {
    public CatalogueCaptureWait() {
        super("WAIT: catalogue generation is incomplete or changed; no manifest published");
    }
}
