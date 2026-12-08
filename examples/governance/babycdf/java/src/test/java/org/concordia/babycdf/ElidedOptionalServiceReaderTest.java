// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.concordia.babycdf.ServiceLifecycleTest.*;
import static org.concordia.babycdf.SourceCatalogueCodec.record;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives the REAL {@link ExecutorLedger} and {@link ResolverLedger} over an ACS shaped the way the
 * Ledger API actually returns it, with declared trailing {@code Optional} fields OMITTED.
 *
 * <p>Neither the Resolver nor the Executor has ever processed a real round live. Before rev 2 both
 * read these fields strictly, so an elided {@code None} aborted the Executor scan and the Resolver.
 * The existing fixtures always write the label explicitly, which is why no test caught it.
 */
class ElidedOptionalServiceReaderTest {
    @TempDir Path root;

    /** Removes a field label from a record, exactly as the Ledger API elides a trailing None. */
    private static EventOuterClass.CreatedEvent withoutField(EventOuterClass.CreatedEvent event, String label) {
        var args = event.getCreateArguments().toBuilder();
        for (int i = args.getFieldsCount() - 1; i >= 0; i--)
            if (args.getFields(i).getLabel().equals(label)) args.removeFields(i);
        return event.toBuilder().setCreateArguments(args).build();
    }

    /** Removes a label from the single GenMap VALUE record of `snapshots`. */
    private static EventOuterClass.CreatedEvent withoutSnapshotField(EventOuterClass.CreatedEvent event, String label) {
        var args = event.getCreateArguments().toBuilder();
        for (int i = 0; i < args.getFieldsCount(); i++) {
            if (!args.getFields(i).getLabel().equals("snapshots")) continue;
            var map = args.getFields(i).getValue().getGenMap();
            var rebuilt = ValueOuterClass.GenMap.newBuilder();
            for (var entry : map.getEntriesList()) {
                var inner = entry.getValue().getRecord().toBuilder();
                for (int j = inner.getFieldsCount() - 1; j >= 0; j--)
                    if (inner.getFields(j).getLabel().equals(label)) inner.removeFields(j);
                rebuilt.addEntries(entry.toBuilder().setValue(
                        ValueOuterClass.Value.newBuilder().setRecord(inner)));
            }
            args.setFields(i, args.getFields(i).toBuilder().setValue(
                    ValueOuterClass.Value.newBuilder().setGenMap(rebuilt)));
        }
        return event.toBuilder().setCreateArguments(args).build();
    }

    /**
     * `AgendaExecution.outcome` is field 8 of 8. While the agenda is undecided it is None and the
     * Ledger API omits it. The Executor must then SKIP the candidate, exactly as it does for an
     * explicit None, rather than aborting the whole discovery scan.
     */
    @Test void executorSkipsAnExecutionWhoseElidedOutcomeIsUndecided() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        resolver.submit(resolver.discover().getFirst());
        var execution = ledger.acs.get("AgendaExecution").getFirst();
        ledger.acs.put("AgendaExecution", List.of(withoutField(execution, "outcome")));

        var executor = new ExecutorLedger(ledger, OPENER, PKG, "governor", "executor", EXEC);
        // Pre-fix: "BLOCKED: malformed field outcome" propagated and the scan died.
        var discovered = assertDoesNotThrow(executor::discover,
                "an elided undecided outcome must not abort the Executor scan");
        assertTrue(discovered.isEmpty(), "an undecided execution is skipped, never executed");
        assertEquals(0, ledger.executes, "nothing may be executed without an affirmative outcome");
    }

    /** An explicit None and an elided None must behave identically. */
    @Test void anElidedOutcomeMatchesAnExplicitNone() throws Exception {
        var elided = new RulesServiceTest.RulesLedger(3);
        var r1 = new ResolverLedger(elided, OPENER, PKG, "governor", "resolver");
        r1.submit(r1.discover().getFirst());
        elided.acs.put("AgendaExecution", List.of(withoutField(elided.acs.get("AgendaExecution").getFirst(), "outcome")));

        var explicit = new RulesServiceTest.RulesLedger(3);
        var r2 = new ResolverLedger(explicit, OPENER, PKG, "governor", "resolver");
        r2.submit(r2.discover().getFirst());
        var execution = explicit.acs.get("AgendaExecution").getFirst();
        var args = execution.getCreateArguments().toBuilder();
        for (int i = 0; i < args.getFieldsCount(); i++)
            if (args.getFields(i).getLabel().equals("outcome"))
                args.setFields(i, IntakeLedger.f("outcome", optional(null)));
        explicit.acs.put("AgendaExecution", List.of(execution.toBuilder().setCreateArguments(args).build()));

        assertEquals(new ExecutorLedger(explicit, OPENER, PKG, "governor", "executor", EXEC).discover().size(),
                new ExecutorLedger(elided, OPENER, PKG, "governor", "executor", EXEC).discover().size());
    }

    /**
     * `Snapshot` declares `state` (1 of 2) then `cid` (2 of 2), both Optional. The rules check
     * REQUIRES `cid == None`, so the Ledger API ALWAYS elides it, and a strict read could never
     * succeed on a real rules execution.
     */
    @Test void executorAcceptsARulesSnapshotWhoseRequiredNoneCidIsElided() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        resolver.submit(resolver.discover().getFirst());
        var execution = ledger.acs.get("AgendaExecution").getFirst();
        ledger.acs.put("AgendaExecution", List.of(withoutSnapshotField(execution, "cid")));

        var executor = new ExecutorLedger(ledger, OPENER, PKG, "governor", "executor", EXEC);
        var discovered = assertDoesNotThrow(executor::discover,
                "an elided None cid is the required value, not malformed evidence");
        assertEquals(1, discovered.size(), "the rules execution must still be discovered");
    }

    /** A present cid still violates the version pin, elision or not. */
    @Test void executorStillRejectsARulesSnapshotWithAPresentCid() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        resolver.submit(resolver.discover().getFirst());
        var execution = ledger.acs.get("AgendaExecution").getFirst();
        var args = execution.getCreateArguments().toBuilder();
        for (int i = 0; i < args.getFieldsCount(); i++) {
            if (!args.getFields(i).getLabel().equals("snapshots")) continue;
            var map = args.getFields(i).getValue().getGenMap();
            var rebuilt = ValueOuterClass.GenMap.newBuilder();
            for (var entry : map.getEntriesList()) {
                var inner = entry.getValue().getRecord().toBuilder();
                for (int j = 0; j < inner.getFieldsCount(); j++)
                    if (inner.getFields(j).getLabel().equals("cid"))
                        inner.setFields(j, IntakeLedger.f("cid", optional(ServiceLedgerValues.cid("unexpected"))));
                rebuilt.addEntries(entry.toBuilder().setValue(ValueOuterClass.Value.newBuilder().setRecord(inner)));
            }
            args.setFields(i, args.getFields(i).toBuilder().setValue(
                    ValueOuterClass.Value.newBuilder().setGenMap(rebuilt)));
        }
        ledger.acs.put("AgendaExecution", List.of(execution.toBuilder().setCreateArguments(args).build()));
        var executor = new ExecutorLedger(ledger, OPENER, PKG, "governor", "executor", EXEC);
        assertThrows(java.io.IOException.class, executor::discover,
                "a populated cid breaks the rules registry version pin");
    }

    /**
     * `AgendaAction.sourceSnapshot` is field 5 of 5 and is None for an Architecture agenda, so the
     * Ledger API elides it on every rules round. The Resolver must accept that.
     */
    @Test void resolverAcceptsARulesActionWithAnElidedSourceSnapshot() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var action = ledger.acs.get("AgendaAction").getFirst();
        ledger.acs.put("AgendaAction", List.of(withoutField(action, "sourceSnapshot")));

        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        // Pre-fix: "BLOCKED: malformed field sourceSnapshot" aborted the Resolver.
        var discovered = assertDoesNotThrow(resolver::discover,
                "an elided None sourceSnapshot is valid for an Architecture agenda");
        assertEquals(1, discovered.size(), "the rules round must still be resolvable");
    }

    /** A rules action that actually carries a snapshot is still refused. */
    @Test void resolverStillRejectsARulesActionCarryingASourceSnapshot() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var action = ledger.acs.get("AgendaAction").getFirst();
        var args = action.getCreateArguments().toBuilder();
        for (int i = 0; i < args.getFieldsCount(); i++)
            if (args.getFields(i).getLabel().equals("sourceSnapshot"))
                args.setFields(i, IntakeLedger.f("sourceSnapshot", optional(record("roundId", text("x")))));
        ledger.acs.put("AgendaAction", List.of(action.toBuilder().setCreateArguments(args).build()));
        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        assertThrows(java.io.IOException.class, resolver::discover,
                "a rules agenda must not carry a source snapshot");
    }

    /** End to end over the real adapters: an elided rules round still resolves and executes once. */
    @Test void rulesRoundResolvesAndExecutesWithElidedTrailingOptionals() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        ledger.acs.put("AgendaAction",
                List.of(withoutField(ledger.acs.get("AgendaAction").getFirst(), "sourceSnapshot")));
        var r = root.resolve("resolver");
        var e = root.resolve("executor");
        java.nio.file.Files.createDirectories(r);
        java.nio.file.Files.createDirectories(e);

        assertEquals(1, new Resolver(new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver"), r).step());
        // The execution is left as the fixture produced it. Eliding `cid` here would desynchronize
        // the ACS copy from the transaction-history copy that the Executor cross-checks for
        // resolution lineage, which a real ledger never does: it elides in BOTH views. That field
        // is covered on its own by executorAcceptsARulesSnapshotWhoseRequiredNoneCidIsElided.
        assertEquals(1, new Executor(new ExecutorLedger(ledger, OPENER, PKG, "governor", "executor", EXEC), e).step());
        assertEquals(1, ledger.resolves);
        assertEquals(1, ledger.executes);
        assertEquals(2, IntakeLedger.number(ledger.active("RuleRegistry").getFirst().getCreateArguments(), "version"));
    }
}
