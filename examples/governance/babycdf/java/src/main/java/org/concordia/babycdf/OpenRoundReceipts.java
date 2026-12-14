// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.EventOuterClass;
import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import java.util.*;

final class OpenRoundReceipts {
    private OpenRoundReceipts() { }
    static Map<String, ValueOuterClass.Record> linked(Map<String, ValueOuterClass.Record> receipts,
            List<EventOuterClass.CreatedEvent> actions) {
        var result = new LinkedHashMap<String, ValueOuterClass.Record>();
        for (var entry : receipts.entrySet()) {
            try {
                var receipt = entry.getValue();
                String cid = IntakeLedger.field(receipt, "actionCid").getContractId();
                var found = actions.stream().filter(event -> event.getContractId().equals(cid)).toList();
                if (found.size() != 1) continue;
                var action = found.getFirst().getCreateArguments();
                boolean same = true;
                for (String field : List.of("opener", "agenda", "policy", "sourceSnapshot", "baseVersion"))
                    if (!IntakeLedger.field(receipt, field).equals(IntakeLedger.field(action, field))) same = false;
                if (same) result.put(entry.getKey(), receipt);
            } catch (IOException | RuntimeException held) { }
        }
        return Map.copyOf(result);
    }
    static Map<String, ValueOuterClass.Record> validated(List<EventOuterClass.CreatedEvent> events,
            String owner, String policy) throws IOException {
        if (events.size() > 10000) throw new IOException("BLOCKED: round receipt scan bound exceeded");
        var result = new LinkedHashMap<String, ValueOuterClass.Record>();
        var held = new HashSet<String>();
        var seen = new HashSet<String>();
        long bytes = 0;
        for (var event : events) {
            bytes += event.getSerializedSize();
            if (bytes > 20000000) throw new IOException("BLOCKED: round receipt byte bound exceeded");
            String round = null;
            try {
                var receipt = event.getCreateArguments();
                if (!ServiceLedgerValues.party(receipt, "opener").equals(owner)) continue;
                round = IntakeLedger.text(receipt, "roundId");
                if (!seen.add(round)) { held.add(round); continue; }
                var pinnedPolicy = IntakeLedger.field(receipt, "policy");
                if (!pinnedPolicy.hasEnum() || !pinnedPolicy.getEnum().getConstructor().equals(policy)) continue;
                if (!ServiceSourceSnapshot.validate(owner, ServiceLedgerValues.value(receipt, "agenda"),
                        ServiceLedgerValues.optionalValue(receipt, "sourceSnapshot"), round)) {
                    held.add(round); continue;
                }
                if (event.getContractId().isBlank()) { held.add(round); continue; }
                result.put(round, receipt);
            } catch (IOException | RuntimeException invalid) {
                if (round != null) held.add(round);
            }
        }
        held.forEach(result::remove);
        return Map.copyOf(result);
    }
}
