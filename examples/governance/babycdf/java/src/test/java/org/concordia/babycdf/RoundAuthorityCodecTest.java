// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class RoundAuthorityCodecTest {

    private static ValueOuterClass.Value variant(String constructor, ValueOuterClass.Value payload) {
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor(constructor).setValue(payload)).build();
    }

    private static ValueOuterClass.Value emptyRecord() {
        return ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.getDefaultInstance()).build();
    }

    @Test void everyKnownAuthorityRoundTripsAsAVariantWithATermsRecord() throws Exception {
        for (String authority : List.of(RoundAuthorityCodec.LEDGER, RoundAuthorityCodec.EXTERNAL,
                RoundAuthorityCodec.ATTESTED)) {
            var wire = authority.equals(RoundAuthorityCodec.EXTERNAL)
                    ? RoundAuthorityCodec.external("https://example.invalid", 101, java.time.Instant.EPOCH, null)
                    : RoundAuthorityCodec.encode(authority);
            assertTrue(wire.hasVariant());
            assertEquals(authority, wire.getVariant().getConstructor());
            assertTrue(wire.getVariant().getValue().hasRecord(), "each constructor carries a terms record");
            assertEquals(authority, RoundAuthorityCodec.decode(wire));
        }
    }

    /**
     * The ledger returns the variant with its variantId and the empty terms record with its
     * recordId populated (verbose mode), which the writer never sets. Decoding must accept that
     * shape for exactly the constructors the writer sends.
     */
    @Test void writerOutputDecodesFromTheLedgerReturnedShape() throws Exception {
        for (String[] pair : List.of(new String[] {RoundAuthorityCodec.LEDGER, "LedgerTerms"},
                new String[] {RoundAuthorityCodec.ATTESTED, "AttestedTerms"})) {
            var sent = RoundAuthorityCodec.encode(pair[0]);
            var module = ValueOuterClass.Identifier.newBuilder().setPackageId("p".repeat(64))
                    .setModuleName("Cap.Examples.BabyCdf.RuleVote");
            var returned = sent.toBuilder().setVariant(sent.getVariant().toBuilder()
                    .setVariantId(module.clone().setEntityName("RoundAuthority"))
                    .setValue(ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                            .setRecordId(module.clone().setEntityName(pair[1]))))).build();
            assertEquals(pair[0], RoundAuthorityCodec.decode(returned));
            assertTrue(ServiceLedgerValues.sameValue(sent, returned),
                    "the sent and returned authority must compare equal for lineage checks");
        }
    }

    @Test void anUnknownConstructorFailsClosed() {
        var failure = assertThrows(IOException.class,
                () -> RoundAuthorityCodec.decode(variant("SomethingElseV9", emptyRecord())));
        assertEquals("BLOCKED: unknown pinned round authority", failure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> RoundAuthorityCodec.encode("SomethingElseV9"));
        assertThrows(IllegalArgumentException.class, () -> RoundAuthorityCodec.encode(RoundAuthorityCodec.EXTERNAL),
                "an External round never opens without its source terms");
    }

    @Test void theRetiredEnumEncodingFailsClosed() {
        for (String retired : List.of("BallotQuorumV1", "HistoricalDeciderV1")) {
            var asEnum = ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder()
                    .setConstructor(retired)).build();
            assertThrows(IOException.class, () -> RoundAuthorityCodec.decode(asEnum));
            assertThrows(IOException.class, () -> RoundAuthorityCodec.decode(variant(retired, emptyRecord())));
        }
    }

    @Test void aKnownConstructorWithoutATermsRecordFailsClosed() {
        var unit = ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()).build();
        assertThrows(IOException.class, () -> RoundAuthorityCodec.decode(variant(RoundAuthorityCodec.LEDGER, unit)));
    }

    @Test void aRecordWithoutTheAuthorityFieldFailsClosedAndNeverDefaults() {
        var record = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("roundId", IntakeLedger.txt("round"))).build();
        assertThrows(IOException.class, () -> RoundAuthorityCodec.of(record));
    }

    @Test void theFieldIsReadFromARecordUnderTheAuthorityLabel() throws Exception {
        var record = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f(RoundAuthorityCodec.FIELD, RoundAuthorityCodec.encode(RoundAuthorityCodec.ATTESTED)))
                .build();
        assertEquals(RoundAuthorityCodec.ATTESTED, RoundAuthorityCodec.of(record));
    }
}
