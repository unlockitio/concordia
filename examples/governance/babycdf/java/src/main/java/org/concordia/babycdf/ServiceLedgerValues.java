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
    /** The round's ledger deadline, or empty for an External round whose source vote is still active. */
    static java.util.Optional<java.time.Instant> closesAt(ValueOuterClass.Record record) throws IOException {
        var value = value(record, "closesAt");
        if (!value.hasOptional()) throw new IOException("BLOCKED: expected optional time closesAt");
        if (!value.getOptional().hasValue()) return java.util.Optional.empty();
        return java.util.Optional.of(time(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("closesAt", value.getOptional().getValue())).build(), "closesAt"));
    }
    static java.time.Instant deadline(ValueOuterClass.Record record) throws IOException {
        return closesAt(record).orElseThrow(() -> new IOException("BLOCKED: round has no ledger deadline"));
    }
    static ValueOuterClass.Value cid(String cid) {
        return ValueOuterClass.Value.newBuilder().setContractId(cid).build();
    }
    static ValueOuterClass.Value recordValue(ValueOuterClass.Record.Builder record) {
        return ValueOuterClass.Value.newBuilder().setRecord(record).build();
    }
    static boolean sameValue(ValueOuterClass.Value a, ValueOuterClass.Value b) {
        if (a.getSumCase() != b.getSumCase()) return false;
        return switch (a.getSumCase()) {
            case RECORD -> {
                var left = a.getRecord().getFieldsList();
                var right = b.getRecord().getFieldsList();
                int common = Math.min(left.size(), right.size());
                for (int i = 0; i < common; i++) {
                    String l = left.get(i).getLabel(), r = right.get(i).getLabel();
                    if (!l.isEmpty() && !r.isEmpty() && !l.equals(r)) yield false;
                    if (!sameValue(left.get(i).getValue(), right.get(i).getValue())) yield false;
                }
                var longer = left.size() > right.size() ? left : right;
                for (int i = common; i < longer.size(); i++) {
                    var elided = longer.get(i).getValue();
                    if (!elided.hasOptional() || elided.getOptional().hasValue()) yield false;
                }
                yield true;
            }
            case VARIANT -> a.getVariant().getConstructor().equals(b.getVariant().getConstructor())
                    && sameValue(a.getVariant().getValue(), b.getVariant().getValue());
            case ENUM -> a.getEnum().getConstructor().equals(b.getEnum().getConstructor());
            case OPTIONAL -> a.getOptional().hasValue() == b.getOptional().hasValue()
                    && sameValue(a.getOptional().getValue(), b.getOptional().getValue());
            case LIST -> {
                var left = a.getList().getElementsList();
                var right = b.getList().getElementsList();
                if (left.size() != right.size()) yield false;
                for (int i = 0; i < left.size(); i++) if (!sameValue(left.get(i), right.get(i))) yield false;
                yield true;
            }
            case TEXT_MAP -> {
                var left = a.getTextMap().getEntriesList();
                var right = b.getTextMap().getEntriesList();
                if (left.size() != right.size()) yield false;
                for (int i = 0; i < left.size(); i++)
                    if (!left.get(i).getKey().equals(right.get(i).getKey())
                            || !sameValue(left.get(i).getValue(), right.get(i).getValue())) yield false;
                yield true;
            }
            case GEN_MAP -> {
                var left = a.getGenMap().getEntriesList();
                var right = b.getGenMap().getEntriesList();
                if (left.size() != right.size()) yield false;
                for (int i = 0; i < left.size(); i++)
                    if (!sameValue(left.get(i).getKey(), right.get(i).getKey())
                            || !sameValue(left.get(i).getValue(), right.get(i).getValue())) yield false;
                yield true;
            }
            default -> a.equals(b);
        };
    }
}
