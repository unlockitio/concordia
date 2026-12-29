// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;

/**
 * Wire codec for the Daml {@code RoundAuthority} variant pinned on every round. Each constructor
 * carries a named-field terms record, empty except for External. An unknown or malformed authority
 * fails closed; nothing defaults to the ledger count.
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
        if (authority.equals(EXTERNAL)) throw new IllegalArgumentException("external round authority requires its source terms");
        return variant(authority, ValueOuterClass.Record.getDefaultInstance());
    }

    /** One GitVote interval as External terms; a null {@code closedAt} is an active vote. */
    static ValueOuterClass.Value external(String subjectUrl, long creationId, Instant openedAt, Instant closedAt) {
        var source = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("system", text("gitvote")))
                .addFields(IntakeLedger.f("instanceId", text(SourceEvidenceCollector.REPO)))
                .addFields(IntakeLedger.f("subject", text(subjectUrl)))
                .addFields(IntakeLedger.f("externalRoundId", optional(text(Long.toString(creationId)))));
        return variant(EXTERNAL, ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("source", ValueOuterClass.Value.newBuilder().setRecord(source).build()))
                .addFields(IntakeLedger.f("sourceOpenedAt", time(openedAt)))
                .addFields(IntakeLedger.f("sourceClosedAt", optional(closedAt == null ? null : time(closedAt)))).build());
    }

    static ValueOuterClass.Value optional(ValueOuterClass.Value value) {
        var optional = ValueOuterClass.Optional.newBuilder();
        if (value != null) optional.setValue(value);
        return ValueOuterClass.Value.newBuilder().setOptional(optional).build();
    }

    static ValueOuterClass.Value time(Instant at) {
        return ValueOuterClass.Value.newBuilder().setTimestamp(ChronoUnit.MICROS.between(Instant.EPOCH, at)).build();
    }

    private static ValueOuterClass.Value text(String value) {
        return ValueOuterClass.Value.newBuilder().setText(value).build();
    }

    private static ValueOuterClass.Value variant(String constructor, ValueOuterClass.Record terms) {
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor(constructor).setValue(ValueOuterClass.Value.newBuilder().setRecord(terms))).build();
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
