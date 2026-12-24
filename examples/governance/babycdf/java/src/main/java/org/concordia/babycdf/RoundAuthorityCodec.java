// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.util.Set;

/**
 * Wire codec for the Daml {@code RoundAuthority} variant pinned on every round. Each constructor
 * carries an (empty for now) named-field terms record. An unknown or malformed authority fails
 * closed; nothing defaults to the ledger count.
 */
final class RoundAuthorityCodec {
    static final String LEDGER = "LedgerAuthority";
    static final String EXTERNAL = "ExternalAuthority";
    static final String ATTESTED = "AttestedAuthority";
    static final String FIELD = "authority";
    private static final Set<String> KNOWN = Set.of(LEDGER, EXTERNAL, ATTESTED);

    private RoundAuthorityCodec() { }

    static ValueOuterClass.Value encode(String authority) {
        if (!KNOWN.contains(authority)) throw new IllegalArgumentException("unknown round authority " + authority);
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor(authority).setValue(ValueOuterClass.Value.newBuilder()
                        .setRecord(ValueOuterClass.Record.getDefaultInstance()))).build();
    }

    static String decode(ValueOuterClass.Value value) throws IOException {
        if (!value.hasVariant() || !KNOWN.contains(value.getVariant().getConstructor())
                || !value.getVariant().getValue().hasRecord())
            throw new IOException("BLOCKED: unknown pinned round authority");
        return value.getVariant().getConstructor();
    }

    static String of(ValueOuterClass.Record record) throws IOException {
        return decode(IntakeLedger.field(record, FIELD));
    }
}
