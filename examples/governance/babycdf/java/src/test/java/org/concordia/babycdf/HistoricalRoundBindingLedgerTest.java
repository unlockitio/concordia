// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * The per-round historical binding carries the SUPPLIED decider identity, is keyed by the round,
 * is reused on an exact match, and blocks on a conflicting one. It creates no voting right.
 */
class HistoricalRoundBindingLedgerTest {

    static final String OPENER = "opener";
    static final String DECIDER = "historical-decider";
    static final String CREDENTIAL = "credential-cid-1";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    static HistoricalOpeningConfig identity() {
        return new HistoricalOpeningConfig(DECIDER, CREDENTIAL, HistoricalDecisionInputs.DECIDER_GITHUB_ID);
    }

    static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }

    static EventOuterClass.CreatedEvent binding(String cid, String opener, String roundId,
            String decider, long githubId, String credential) {
        var recorded = record("deciderParty", party(decider), "deciderGithubId", integer(githubId),
                "credentialCid", ValueOuterClass.Value.newBuilder().setContractId(credential).build());
        var arguments = record("opener", party(opener), "roundId", text(roundId),
                "deciderIdentity", recorded);
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).addSignatories(opener)
                .setCreateArguments(arguments.getRecord()).build();
    }

    /** Recording RPC over a mutable active-contract set; counts submissions. */
    static final class Rpc implements SourceOpenerLedger.Rpc {
        final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
        final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();
        boolean commit = true;
        boolean loseAck = false;
        public Instant now() { return NOW; }
        public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
            return rows.getOrDefault(entity, List.of());
        }
        public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException {
            sent.add(request);
            if (commit) {
                var create = request.getCommands().getCommands(0).getCreate();
                var arguments = create.getCreateArguments();
                rows.put(HistoricalRoundBindingLedger.BINDING, List.of(
                        EventOuterClass.CreatedEvent.newBuilder().setContractId("bound-" + sent.size())
                                .addSignatories(OPENER).setCreateArguments(arguments).build()));
            }
            if (loseAck) throw new IOException("lost ACK");
        }
    }

    HistoricalRoundBindingLedger ledger(Rpc rpc) {
        return new HistoricalRoundBindingLedger(rpc, OPENER, PKG, "user", identity());
    }

    @Test void aMissingBindingIsCreatedOnceWithTheSuppliedIdentity() throws Exception {
        var rpc = new Rpc();
        var bound = ledger(rpc).ensure("round-1", Set.of("va", "vb"));
        assertTrue(bound.created(), "an absent binding must be created");
        assertEquals(1, rpc.sent.size(), "exactly one create is submitted");
        var create = rpc.sent.getFirst().getCommands().getCommands(0).getCreate();
        assertEquals(HistoricalRoundBindingLedger.BINDING, create.getTemplateId().getEntityName());
        var arguments = create.getCreateArguments();
        assertEquals("round-1", IntakeLedger.text(arguments, "roundId"));
        assertEquals(OPENER, IntakeLedger.field(arguments, "opener").getParty());
        var recorded = ServiceLedgerValues.record(arguments, "deciderIdentity");
        assertEquals(DECIDER, IntakeLedger.field(recorded, "deciderParty").getParty());
        assertEquals(HistoricalDecisionInputs.DECIDER_GITHUB_ID,
                IntakeLedger.number(recorded, "deciderGithubId"));
        assertEquals(CREDENTIAL, IntakeLedger.field(recorded, "credentialCid").getContractId());
    }

    @Test void anExactExistingBindingIsReusedAndNeverResubmitted() throws Exception {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(binding("existing", OPENER, "round-1",
                DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL)));
        var bound = ledger(rpc).ensure("round-1", Set.of("va"));
        assertFalse(bound.created(), "an identical binding is reused, not recreated");
        assertEquals("existing", bound.contractId());
        assertEquals(0, rpc.sent.size(), "reuse must submit nothing");
    }

    @Test void aConflictingIdentityBlocksAndSubmitsNothing() {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(binding("existing", OPENER, "round-1",
                "someone-else", HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL)));
        assertThrows(HistoricalRoundBindingLedger.BindingConflict.class,
                () -> ledger(rpc).ensure("round-1", Set.of("va")));
        assertEquals(0, rpc.sent.size(), "a conflicting binding must never be overwritten");
    }

    @Test void aDifferentCredentialForTheSameRoundIsAConflict() {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(binding("existing", OPENER, "round-1",
                DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, "other-credential")));
        assertThrows(HistoricalRoundBindingLedger.BindingConflict.class,
                () -> ledger(rpc).ensure("round-1", Set.of("va")));
    }

    @Test void anAmbiguousBindingForOneRoundBlocks() {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(
                binding("a", OPENER, "round-1", DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL),
                binding("b", OPENER, "round-1", DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL)));
        assertThrows(HistoricalRoundBindingLedger.BindingConflict.class,
                () -> ledger(rpc).ensure("round-1", Set.of("va")));
    }

    @Test void aBindingIsScopedToItsOwnRound() throws Exception {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(binding("other-round", OPENER, "round-2",
                DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL)));
        assertNull(ledger(rpc).existing("round-1"), "a binding for another round is not this round's");
    }

    @Test void aDeciderInsideTheElectorateIsRefusedAndCreatesNoRight() {
        var rpc = new Rpc();
        var blocked = assertThrows(IOException.class,
                () -> ledger(rpc).ensure("round-1", Set.of("va", DECIDER)));
        assertTrue(blocked.getMessage().contains("disjoint"), "the refusal must name disjointness");
        assertEquals(0, rpc.sent.size(), "no voting right or binding is created on refusal");
    }

    @Test void theDeciderMayNotBeTheOpener() {
        var rpc = new Rpc();
        var conflicting = new HistoricalRoundBindingLedger(rpc, OPENER, PKG, "user",
                new HistoricalOpeningConfig(OPENER, CREDENTIAL, HistoricalDecisionInputs.DECIDER_GITHUB_ID));
        assertThrows(IOException.class, () -> conflicting.ensure("round-1", Set.of("va")));
        assertEquals(0, rpc.sent.size());
    }

    @Test void aLostAcknowledgementReconcilesToTheCommittedBindingWithoutResubmitting() throws Exception {
        var rpc = new Rpc();
        rpc.loseAck = true;
        var adapter = ledger(rpc);
        assertThrows(IOException.class, () -> adapter.ensure("round-1", Set.of("va")));
        assertEquals(1, rpc.sent.size(), "the lost acknowledgement must not be retried inside ensure");
        // The create did commit, so a later ensure reconciles against it and submits nothing more.
        rpc.loseAck = false;
        var bound = adapter.ensure("round-1", Set.of("va"));
        assertFalse(bound.created(), "the committed binding is adopted, never duplicated");
        assertEquals(1, rpc.sent.size(), "no blind resubmission after a lost acknowledgement");
    }

    @Test void anUncommittedSubmissionRefusesWithoutCreatedProof() {
        var rpc = new Rpc();
        rpc.commit = false;
        var blocked = assertThrows(IOException.class, () -> ledger(rpc).ensure("round-1", Set.of("va")));
        assertTrue(blocked.getMessage().contains("created-contract proof"),
                "an unproven create must refuse rather than assume success");
    }

    @Test void aForeignOpenerBindingIsNeverAdopted() {
        var rpc = new Rpc();
        rpc.rows.put(HistoricalRoundBindingLedger.BINDING, List.of(binding("foreign", "someone", "round-1",
                DECIDER, HistoricalDecisionInputs.DECIDER_GITHUB_ID, CREDENTIAL)));
        assertThrows(HistoricalRoundBindingLedger.BindingConflict.class,
                () -> ledger(rpc).ensure("round-1", Set.of("va")));
    }

    @Test void theRoundIdIsRequired() {
        var rpc = new Rpc();
        assertThrows(IOException.class, () -> ledger(rpc).ensure("  ", Set.of("va")));
    }
}
