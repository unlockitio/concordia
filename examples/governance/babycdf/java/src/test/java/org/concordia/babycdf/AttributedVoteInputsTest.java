package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class AttributedVoteInputsTest {
    private DelegatedIdentityConfig config() {
        var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (int i = 1; i <= 7; i++) identities.add(new DelegatedIdentityConfig.Identity("party" + i, "person" + i));
        return new DelegatedIdentityConfig(identities);
    }
    private AttributedVoteInputs.Subject subject(String kind) {
        return new AttributedVoteInputs.Subject("illustrative/repository", 42, kind, "supplied-sha");
    }
    private AttributedVoteInputs.Observation vote(String handle, AttributedVoteInputs.Choice choice, String id) {
        return new AttributedVoteInputs.Observation(handle, choice,
                new AttributedVoteInputs.Evidence("https://github.com/illustrative/repository/issues/42#issuecomment-" + id, id, "supplied-sha"));
    }
    @Test void illustrativeAttributedInputOneYesSixAbsentAndSuppliedContext() {
        var result = AttributedVoteInputs.prepare(subject("proposal"), "existing-run", config(), true, true,
                List.of(vote("person1", AttributedVoteInputs.Choice.YES, "1")));
        assertEquals(AttributedVoteInputs.Routing.PRESENT, result.routing());
        assertEquals("existing-run", result.suppliedRunContext());
        assertEquals(6, result.absentHandles().size());
        assertEquals("party1", result.ballots().getFirst().party());
        assertEquals(AttributedVoteInputs.Choice.YES, result.ballots().getFirst().choice());
        assertThrows(UnsupportedOperationException.class, () -> result.ballots().clear());
    }
    @Test void distinctParticipatingChoicesRetainEvidence() {
        var result = AttributedVoteInputs.prepare(subject("milestone"), "run", config(), true, true,
                List.of(vote("person1", AttributedVoteInputs.Choice.YES, "1"),
                        vote("person2", AttributedVoteInputs.Choice.NO, "2"),
                        vote("person3", AttributedVoteInputs.Choice.ABSTAIN, "3")));
        assertEquals(3, result.ballots().size());
        assertEquals("2", result.ballots().get(1).evidence().commentOrVoteId());
        assertEquals(4, result.absentHandles().size());
    }
    @Test void malformedMissingAuthorAndDuplicatesInvalidateWholeSubject() {
        // A malformed row and a duplicate vote by a MAPPED login still fail the whole round
        // closed. Only the unknown-login case is excluded from this set; it is now reported as
        // unmapped instead of invalidating the round, and is asserted separately below.
        for (var observations : List.of(
                List.of(vote("", AttributedVoteInputs.Choice.YES, "1")),
                List.of(vote("person1", AttributedVoteInputs.Choice.YES, "1"), vote("PERSON1", AttributedVoteInputs.Choice.NO, "2")))) {
            var result = AttributedVoteInputs.prepare(subject("proposal"), "run", config(), true, true, observations);
            assertEquals(AttributedVoteInputs.Routing.INVALID, result.routing());
            assertTrue(result.ballots().isEmpty());
            assertTrue(result.absentHandles().isEmpty());
        }
    }
    @Test void unknownLoginIsCountedAsUnmappedAndNeverAttributed() {
        var onlyUnknown = AttributedVoteInputs.prepare(subject("proposal"), "run", config(), true, true,
                List.of(vote("unknown", AttributedVoteInputs.Choice.YES, "1")));
        assertEquals(AttributedVoteInputs.Routing.NONE, onlyUnknown.routing());
        assertTrue(onlyUnknown.ballots().isEmpty());
        assertEquals("unmapped", onlyUnknown.reason());
        assertEquals(Set.of("unknown"), onlyUnknown.unmappedHandles());
        var mixed = AttributedVoteInputs.prepare(subject("proposal"), "run", config(), true, true,
                List.of(vote("person1", AttributedVoteInputs.Choice.YES, "1"), vote("unknown", AttributedVoteInputs.Choice.NO, "2")));
        assertEquals(AttributedVoteInputs.Routing.PRESENT, mixed.routing());
        assertEquals(List.of("party1"), mixed.ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
        assertEquals(Set.of("unknown"), mixed.unmappedHandles());
        assertEquals(6, mixed.absentHandles().size());
    }
    @Test void proposalsAndMilestonesDistinguishNonePresentButUnattributedAndIncomplete() {
        for (String kind : List.of("proposal", "milestone")) {
            assertEquals(AttributedVoteInputs.Routing.NONE,
                    AttributedVoteInputs.prepare(subject(kind), "run", config(), false, true, List.of()).routing());
            assertEquals(AttributedVoteInputs.Routing.INVALID,
                    AttributedVoteInputs.prepare(subject(kind), "run", config(), true, true, List.of()).routing());
            assertEquals(AttributedVoteInputs.Routing.INVALID,
                    AttributedVoteInputs.prepare(subject(kind), "run", config(), false, false, List.of()).routing());
        }
    }
}
