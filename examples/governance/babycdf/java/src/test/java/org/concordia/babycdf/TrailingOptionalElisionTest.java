// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Ledger API normal form ELIDES a declared trailing Optional field that is None, so the field
 * is ABSENT from the record rather than present with an empty optional. Reading such a field with
 * the strict accessor rejected valid version-1 evidence on a fresh ledger.
 *
 * <p>These tests use the actual protobuf {@code Value}/{@code Record} types, not a hand-rolled
 * stand-in, and pin the accepted shapes against the SourceObservationCredential ensure clause:
 * {@code if version == 1 then previousDigest == None else maybe False validDigest previousDigest}.
 */
class TrailingOptionalElisionTest {
    private static final String DIGEST = "a".repeat(64);

    private static ValueOuterClass.Value text(String value) {
        return ValueOuterClass.Value.newBuilder().setText(value).build();
    }
    private static ValueOuterClass.Value integer(long value) {
        return ValueOuterClass.Value.newBuilder().setInt64(value).build();
    }
    private static ValueOuterClass.Value none() {
        return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();
    }
    private static ValueOuterClass.Value some(ValueOuterClass.Value inner) {
        return ValueOuterClass.Value.newBuilder()
                .setOptional(ValueOuterClass.Optional.newBuilder().setValue(inner)).build();
    }
    private static ValueOuterClass.Record record(Object... fields) {
        var record = ValueOuterClass.Record.newBuilder();
        for (int i = 0; i < fields.length; i += 2)
            record.addFields(ValueOuterClass.RecordField.newBuilder()
                    .setLabel((String) fields[i]).setValue((ValueOuterClass.Value) fields[i + 1]));
        return record.build();
    }
    /** Exactly what the Ledger API returns for a version-1 credential: previousDigest is absent. */
    private static ValueOuterClass.Record elidedVersionOne() {
        return record("opener", ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                "repo", text("canton-foundation/canton-dev-fund"), "observation", text("observation"),
                "fingerprint", text(DIGEST), "version", integer(1));
    }

    @Test void absentTrailingOptionalIsReadAsNone() throws Exception {
        var value = IntakeLedger.optionalField(elidedVersionOne(), "previousDigest");
        assertTrue(value.hasOptional(), "an elided trailing Optional must decode as an optional");
        assertFalse(value.getOptional().hasValue(), "an elided trailing Optional must decode as None");
    }

    @Test void versionOneWithElidedPreviousDigestIsAccepted() throws Exception {
        assertNull(IntakeLedger.credentialPreviousDigest(elidedVersionOne(), 1));
    }

    @Test void versionOneWithExplicitNoneIsAccepted() throws Exception {
        var explicit = elidedVersionOne().toBuilder().addFields(ValueOuterClass.RecordField.newBuilder()
                .setLabel("previousDigest").setValue(none())).build();
        assertNull(IntakeLedger.credentialPreviousDigest(explicit, 1));
    }

    @Test void versionTwoWithSomeDigestIsAccepted() throws Exception {
        var v2 = record("version", integer(2), "previousDigest", some(text(DIGEST)));
        assertEquals(DIGEST, IntakeLedger.credentialPreviousDigest(v2, 2));
    }

    /** The Daml ensure clause forbids a missing predecessor on a revision, so None must fail. */
    @Test void versionTwoWithNoneIsRejected() {
        var elided = record("version", integer(2));
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(elided, 2));
        var explicit = record("version", integer(2), "previousDigest", none());
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(explicit, 2));
    }

    /** Mirrors the Daml rule in the other direction: version 1 may not carry a predecessor. */
    @Test void versionOneWithSomeIsRejected() {
        var v1 = record("version", integer(1), "previousDigest", some(text(DIGEST)));
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(v1, 1));
    }

    @Test void badHexPreviousDigestIsRejected() {
        for (String bad : List.of("z".repeat(64), DIGEST.substring(0, 63), DIGEST + "a", "A".repeat(64))) {
            var v2 = record("version", integer(2), "previousDigest", some(text(bad)));
            assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(v2, 2),
                    "must reject previousDigest=" + bad);
        }
    }

    @Test void wrongTypeIsStillRejected() {
        var notOptional = record("version", integer(1), "previousDigest", text(DIGEST));
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.optionalField(notOptional, "previousDigest"));
        var notText = record("version", integer(2), "previousDigest", some(integer(7)));
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(notText, 2));
    }

    @Test void duplicatedFieldIsStillRejected() {
        var duplicated = record("version", integer(1), "previousDigest", none(), "previousDigest", none());
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.optionalField(duplicated, "previousDigest"));
    }

    @Test void fieldWithoutAValueIsStillRejected() {
        var missing = ValueOuterClass.Record.newBuilder()
                .addFields(ValueOuterClass.RecordField.newBuilder().setLabel("previousDigest")).build();
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.optionalField(missing, "previousDigest"));
    }

    @Test void invalidVersionIsRejected() {
        var zero = record("version", integer(0));
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.credentialPreviousDigest(zero, 0));
    }

    /** A deterministic shape failure must be distinguishable from a transient IOException. */
    @Test void malformedEvidenceIsAnIOExceptionSubtype() {
        assertTrue(IOException.class.isAssignableFrom(MalformedLedgerEvidence.class));
        var transientFailure = new IOException("ACS unavailable");
        assertFalse(transientFailure instanceof MalformedLedgerEvidence);
    }
}
