// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

final class ServiceLedgerValues {
    private ServiceLedgerValues() {}
    static ValueOuterClass.Value value(ValueOuterClass.Record record, String name) throws IOException {
        return IntakeLedger.field(record, name);
    }
    /**
     * Reads a DECLARED TRAILING Optional field. The Ledger API normal form elides such a field
     * when it is None, so an absent label IS None. When the last K declared fields are all
     * Optional and all None, all K are elided; because this matches by LABEL rather than by
     * position, each one independently resolves to None.
     *
     * <p>This is the single shared mechanism for tolerated trailing Optionals: it delegates to
     * {@link IntakeLedger#optionalField}, so the strictness rules live in exactly one place and
     * cannot drift per call site. Nothing else is relaxed.
     */
    static ValueOuterClass.Value optionalValue(ValueOuterClass.Record record, String name) throws IOException {
        return IntakeLedger.optionalField(record, name);
    }
    static String party(ValueOuterClass.Record record, String name) throws IOException {
        var value = value(record, name);
        if (!value.hasParty() || value.getParty().isBlank()) throw new IOException("BLOCKED: expected party " + name);
        return value.getParty();
    }
    static String contract(ValueOuterClass.Record record, String name) throws IOException {
        var value = value(record, name);
        if (!value.hasContractId() || value.getContractId().isBlank()) throw new IOException("BLOCKED: expected contract " + name);
        return value.getContractId();
    }
    static ValueOuterClass.Record record(ValueOuterClass.Record parent, String name) throws IOException {
        var value = value(parent, name);
        if (!value.hasRecord()) throw new IOException("BLOCKED: expected record " + name);
        return value.getRecord();
    }
    static Set<String> parties(ValueOuterClass.Record parent, String name) throws IOException {
        var map = value(record(parent, name), "map");
        if (!map.hasGenMap()) throw new IOException("BLOCKED: expected party set");
        Set<String> parties = new HashSet<>();
        for (var entry : map.getGenMap().getEntriesList()) {
            if (!entry.getKey().hasParty() || !parties.add(entry.getKey().getParty()))
                throw new IOException("BLOCKED: malformed party set");
        }
        return Set.copyOf(parties);
    }
    static java.time.Instant time(ValueOuterClass.Record record, String name) throws IOException {
        var value = value(record, name);
        if (!value.hasTimestamp()) throw new IOException("BLOCKED: expected time " + name);
        long micros = value.getTimestamp();
        return java.time.Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000L);
    }
    static ValueOuterClass.Value cid(String cid) {
        return ValueOuterClass.Value.newBuilder().setContractId(cid).build();
    }
    static ValueOuterClass.Value recordValue(ValueOuterClass.Record.Builder record) {
        return ValueOuterClass.Value.newBuilder().setRecord(record).build();
    }
}
