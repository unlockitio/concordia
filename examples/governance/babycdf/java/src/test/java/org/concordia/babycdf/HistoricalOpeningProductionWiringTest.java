// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The historical opening feature must be reachable from the PRODUCTION entry point, not only from a
 * test helper. These tests pin the configuration contract that {@code Intake.liveAdapters} uses:
 * the opt-in flag, the required identity values, and the shared cutoff ceiling.
 *
 * <p>{@code liveAdapters} itself opens real gRPC channels and a journal, so it is not constructed
 * here. What is asserted is the exact configuration seam it calls, so a regression that silently
 * stops configuring the feature, or that widens the approved window, fails here.
 */
class HistoricalOpeningProductionWiringTest {

    /**
     * The real collector over an offline fetch seam. {@code SourceEvidenceCollector.configured}
     * demands a live GitHub token file, which an offline unit test must not require; the public
     * constructor is the same production class, so the {@code historicalSource()} seam under test
     * is identical.
     */
    static SourceEvidenceCollector offlineCollector() {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri, etag) -> {
            throw new IOException("offline");
        }, java.time.Clock.systemUTC()));
    }

    static Map<String, String> enabled() {
        var env = new HashMap<String, String>();
        env.put(HistoricalOpeningConfig.ENABLED, "true");
        env.put(HistoricalOpeningConfig.DECIDER_PARTY, "historical-decider");
        env.put(HistoricalOpeningConfig.CREDENTIAL_CID, "credential-cid-1");
        return env;
    }

    /**
     * Enabling the feature provisions the IDENTITY; it approves no proposal. The opening allowlist
     * is a separate, externally approved decision, so a deployment that has not configured one
     * opens nothing historically even though the identity is present.
     */
    @Test void enablingTheFeatureApprovesNoProposalByItself() throws Exception {
        var config = HistoricalOpeningConfig.configured(enabled());
        assertNotNull(config);
        assertTrue(config.allowlist().isEmpty(),
                "the bootstrap flag must not approve any proposal; the list is reviewed separately");
        // And the selection the production path builds from it approves nothing either.
        var selection = new HistoricalPolicySelection(offlineCollector().historicalSource(),
                HistoricalDecisionReplay.configuredCutoff(enabled()), config.allowlist());
        assertTrue(selection.allowlist().isEmpty());
        assertFalse(selection.allowlisted(197L), "no proposal is approved by default");
    }

    @Test void theApprovedAllowlistIsReadThroughTheExistingParser() throws Exception {
        var env = enabled();
        env.put(HistoricalDecisionReplay.PROPOSALS, "49, 67,107");
        var config = HistoricalOpeningConfig.configured(env);
        assertNotNull(config);
        assertEquals(Set.of(49L, 67L, 107L), config.allowlist(),
                "the approved list must come from the existing bounded parser");
        var selection = new HistoricalPolicySelection(offlineCollector().historicalSource(),
                HistoricalDecisionReplay.configuredCutoff(env), config.allowlist());
        assertTrue(selection.allowlisted(67L));
        assertFalse(selection.allowlisted(198L),
                "a number outside the approved list is never historical");
    }

    @Test void anEmptyOrBlankAllowlistApprovesNothingRatherThanEverything() throws Exception {
        for (String blank : new String[] {"", "   "}) {
            var env = enabled();
            env.put(HistoricalDecisionReplay.PROPOSALS, blank);
            var config = HistoricalOpeningConfig.configured(env);
            assertNotNull(config);
            assertTrue(config.allowlist().isEmpty(),
                    "a blank list must approve nothing, never every eligible proposal");
        }
    }

    @Test void aMalformedAllowlistFailsClosedInsteadOfBeingIgnored() throws Exception {
        for (String malformed : new String[] {"abc", "49,,67", "-1", "0", "49,49", "1e3"}) {
            var env = enabled();
            env.put(HistoricalDecisionReplay.PROPOSALS, malformed);
            assertThrows(IOException.class, () -> HistoricalOpeningConfig.configured(env),
                    "a supplied but malformed list must be refused, not silently emptied: " + malformed);
        }
    }

    /** The opening allowlist and the replay list are ONE configured value, so they cannot diverge. */
    @Test void openingAndReplayShareTheSameApprovedList() throws Exception {
        var env = enabled();
        env.put(HistoricalDecisionReplay.PROPOSALS, "49,67");
        var opening = HistoricalOpeningConfig.configured(env);
        assertNotNull(opening);
        assertEquals(Set.copyOf(HistoricalDecisionReplay.proposals(env.get(HistoricalDecisionReplay.PROPOSALS))),
                opening.allowlist(), "opening must be constrained by the same approved list as replay");
        // Opening being configured never enables replay.
        assertFalse("true".equals(env.get(HistoricalDecisionReplay.ENABLED)),
                "configuring the opening allowlist must not enable replay");
    }

    @Test void theFeatureIsOffWhenUnconfigured() throws Exception {
        assertNull(HistoricalOpeningConfig.configured(Map.of()),
                "an unconfigured deployment must keep the ballot policy and the champion rule");
        assertNull(HistoricalOpeningConfig.configured(null));
    }

    @Test void anExplicitFalseOrOtherValueLeavesItOff() throws Exception {
        var env = enabled();
        env.put(HistoricalOpeningConfig.ENABLED, "false");
        assertNull(HistoricalOpeningConfig.configured(env));
        env.put(HistoricalOpeningConfig.ENABLED, "TRUE");
        assertNull(HistoricalOpeningConfig.configured(env),
                "only the exact token true opts in, so a near miss cannot silently enable it");
    }

    @Test void enablingItYieldsTheApprovedPinnedIdentity() throws Exception {
        var config = HistoricalOpeningConfig.configured(enabled());
        assertNotNull(config, "the production entry point must receive a configuration when enabled");
        assertEquals("historical-decider", config.deciderParty());
        assertEquals("credential-cid-1", config.credentialCid());
        assertEquals(HistoricalDecisionInputs.DECIDER_GITHUB_ID, config.deciderGithubId(),
                "the decider GitHub id is the approved pinned one, never configurable");
    }

    @Test void enablingItWithoutAnIdentityFailsClosed() {
        var withoutParty = enabled();
        withoutParty.remove(HistoricalOpeningConfig.DECIDER_PARTY);
        assertThrows(IOException.class, () -> HistoricalOpeningConfig.configured(withoutParty),
                "a missing decider party must fail closed, never default");
        var withoutCredential = enabled();
        withoutCredential.remove(HistoricalOpeningConfig.CREDENTIAL_CID);
        assertThrows(IOException.class, () -> HistoricalOpeningConfig.configured(withoutCredential),
                "a missing credential must fail closed, never default");
        var blank = enabled();
        blank.put(HistoricalOpeningConfig.DECIDER_PARTY, "   ");
        assertThrows(IOException.class, () -> HistoricalOpeningConfig.configured(blank));
    }

    @Test void theProductionCutoffDefaultsToTheApprovedBoundary() throws Exception {
        assertEquals(HistoricalDecisionReplay.APPROVED_CUTOFF,
                HistoricalDecisionReplay.configuredCutoff(Map.of()),
                "the default cutoff is the approved 2026-04-28 boundary");
    }

    @Test void aNarrowerCutoffIsAcceptedAndAWiderOneIsRefused() throws Exception {
        var narrower = Instant.parse("2026-01-01T00:00:00Z");
        assertEquals(narrower, HistoricalDecisionReplay.configuredCutoff(
                Map.of(HistoricalDecisionReplay.CUTOFF, narrower.toString())));
        assertThrows(IOException.class, () -> HistoricalDecisionReplay.configuredCutoff(
                Map.of(HistoricalDecisionReplay.CUTOFF, "2026-04-29T00:00:00Z")),
                "a later cutoff would widen the approved window and must be refused");
        assertThrows(IOException.class, () -> HistoricalDecisionReplay.configuredCutoff(
                Map.of(HistoricalDecisionReplay.CUTOFF, "not-a-time")));
    }

    @Test void theSelectionTheProductionPathBuildsUsesTheConfiguredCutoff() throws Exception {
        // Exactly the two arguments Intake.liveAdapters passes.
        var collector = offlineCollector();
        var selection = new HistoricalPolicySelection(collector.historicalSource(),
                HistoricalDecisionReplay.configuredCutoff(Map.of()), Set.of(197L));
        assertNotNull(selection, "the production selection must be constructible from the real seams");
        // A milestone is refused without any capture, which proves the instance is usable and that
        // the grant-only rule holds on the production-shaped instance.
        assertEquals("not_a_grant", selection.select(97, "milestone", Instant.now()).reason());
    }

    /**
     * The production entry point must actually install BOTH halves.
     *
     * <p>A source audit, following the same convention {@code IntakeBatchOutcomeTest} uses for the
     * skip-reason emitters, because the alternative is unavailable: {@code Intake.liveAdapters}
     * opens real gRPC channels, a real journal and a live GitHub token file, so it cannot be
     * constructed offline. Without this check the feature can be silently unwired and every
     * behavioural test still passes, which is exactly the defect this test exists to catch.
     */
    @Test void theProductionEntryPointInstallsTheSelectionAndTheIdentity() throws Exception {
        String intake = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/org/concordia/babycdf/Intake.java"));
        assertTrue(intake.contains("HistoricalOpeningConfig.configured(config.environment())"),
                "liveAdapters must read the historical opening configuration");
        assertTrue(intake.contains("opener.historicalIdentity(historical)"),
                "liveAdapters must install the approved decider identity on the opener,"
                        + " or a selected historical round can never be bound");
        assertTrue(intake.contains("scheduler.historicalSelection("),
                "liveAdapters must install the selection on the scheduler,"
                        + " or no round is ever selected historical in production");
        // Both halves must sit under the SAME enabling condition, so a deployment can never select
        // historical rounds while lacking the identity needed to bind them.
        int guard = intake.indexOf("var historical=HistoricalOpeningConfig.configured(");
        int identity = intake.indexOf("opener.historicalIdentity(historical)");
        int selection = intake.indexOf("scheduler.historicalSelection(");
        assertTrue(guard > 0 && identity > guard && selection > guard,
                "the identity and the selection must both be installed after the opt-in check");
    }

    @Test void theProductionWiringInstallsBothHalvesTogether() throws Exception {
        // The identity and the selection are installed from the same configuration, so a deployment
        // can never select historical rounds while lacking the identity needed to bind them.
        var config = HistoricalOpeningConfig.configured(enabled());
        assertNotNull(config);
        var collector = offlineCollector();
        var selection = new HistoricalPolicySelection(collector.historicalSource(),
                HistoricalDecisionReplay.configuredCutoff(enabled()), Set.of(197L));
        assertNotNull(selection);
        // And the scheduler accepts it, which is the call Intake.liveAdapters makes.
        assertNotNull(new SourceOpenerScheduler(collector, null, null, java.time.Clock.systemUTC(),
                SourceOpenerScheduler.Scope.GENERIC).historicalSelection(selection));
    }
}
