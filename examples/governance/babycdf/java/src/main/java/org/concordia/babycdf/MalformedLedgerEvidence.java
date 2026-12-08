// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;

/**
 * A ledger value whose SHAPE is wrong: a duplicated or unusable record field, a wrong value type,
 * or evidence that contradicts its own template invariant.
 *
 * <p>Such a failure is DETERMINISTIC. Re-reading the same contract returns the same bytes, so a
 * bounded retry can only repeat it until the budget is gone. It is therefore distinguished from an
 * ordinary {@link IOException}, which here also covers genuinely transient conditions such as an
 * unavailable ACS, an exceeded stream bound or a lost acknowledgement, and keeps bounded retry.
 *
 * <p>This marks the shape of the evidence only. It never says whether a command was submitted, and
 * it never authorizes resubmission.
 */
final class MalformedLedgerEvidence extends IOException {
    MalformedLedgerEvidence(String message) { super(message); }
}
