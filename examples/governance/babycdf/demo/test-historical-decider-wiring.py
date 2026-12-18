#!/usr/bin/env python3
"""Validate historical decider bootstrap wiring using config and script text only.

Renders Compose configuration and reads run-demo.sh; never contacts the ledger,
never creates containers or networks, never starts the demo and never reads a
token or a secret. Requires the pinned CIPS export to have been prepared.
"""
import json
import os
import re
import subprocess
from pathlib import Path

demo = Path(__file__).resolve().parent
compose = demo / "compose" / "compose.yaml"
environment = os.environ.copy()
for key in ("INTAKE_DISCOVERY_MODE", "INTAKE_SOURCE_INTERVAL_MILLIS",
            "INTAKE_GITHUB_TOKEN_FILE", "LLM_API_KEY_FILE", "BABYCDF_LLM_ENABLED",
            "BABYCDF_HISTORICAL_OPENING_ENABLED", "BABYCDF_HISTORICAL_DECIDER_PARTY",
            "BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID", "BABYCDF_HISTORICAL_REPLAY_ENABLED",
            "BABYCDF_HISTORICAL_AUTHORIZATION_CID", "BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE",
            "BABYCDF_HISTORICAL_PROPOSALS", "BABYCDF_HISTORICAL_CUTOFF"):
    environment.pop(key, None)


def config(env):
    env = dict(env, INTAKE_BATCH_KIND='proposals', INTAKE_BATCH_INDEX='0',
               OPERATOR_BATCH_INDEX='1', COHORT_NAME='historical-config-test')
    return json.loads(subprocess.check_output(
        ["docker", "compose", "--profile", "agents", "--profile", "batch", "--profile", "historical",
         "-f", str(compose), "-f", str(compose.parent / 'intake-batch.yaml'),
         "config", "--format", "json"], text=True, env=env))


# The exact variable names the Java configuration reads. Spelled from the Java
# constants, so a rename on either side breaks this test rather than silently
# leaving the feature unconfigurable.
OPENING = ("BABYCDF_HISTORICAL_OPENING_ENABLED", "BABYCDF_HISTORICAL_DECIDER_PARTY",
           "BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID")
REPLAY = ("BABYCDF_HISTORICAL_REPLAY_ENABLED", "BABYCDF_HISTORICAL_AUTHORIZATION_CID",
          "BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE", "BABYCDF_HISTORICAL_PROPOSALS")
java = (demo.parent / "java/src/main/java/org/concordia/babycdf").resolve()
opening_java = (java / "HistoricalOpeningConfig.java").read_text()
replay_java = (java / "HistoricalDecisionReplay.java").read_text()
for name in OPENING:
    assert '"' + name + '"' in opening_java, name + ' is not the name the Java config reads'
for name in REPLAY:
    assert '"' + name + '"' in replay_java, name + ' is not the name the Java replay reads'

model = config(environment)

# 1. Every variable the Java side reads is forwarded to the service that reads
#    it, so an enabled deployment is actually configurable through Compose.
intake = model["services"]["historical-attestor"]["environment"]
for name in OPENING + REPLAY:
    assert name in intake, "intake must forward " + name
# The opener receives identity/routing settings, never attestation authorization.
full = model["services"]["round-opener"]["environment"]
for name in OPENING:
    assert name in full, "round-opener must forward " + name
for name in REPLAY[:3]:
    assert name not in full, "round-opener must not receive attestation authority " + name
# Catalogue, ordinary importer and other services receive no historical authority.
for other in ("canton", "resolver", "executor", "reviewer", "intake", "intake-full", "vote-importer"):
    present = [k for k in model["services"][other].get("environment", {}) if "HISTORICAL" in k]
    assert not present, other + " must not receive historical configuration: " + str(present)

# 2. OFF by default. The Java side enables only on the exact string "true", so
#    an empty default is disabled; assert it is not "true" rather than assuming.
for name in OPENING + REPLAY:
    assert intake[name] != "true", name + " must not default to true"
assert intake["BABYCDF_HISTORICAL_OPENING_ENABLED"] == ""
assert intake["BABYCDF_HISTORICAL_REPLAY_ENABLED"] == ""
# Authority is disabled by default. When enabled, an absent filter discovers
# eligible catalogue candidates automatically; an explicitly blank filter selects none.
assert intake["BABYCDF_HISTORICAL_PROPOSALS"] == "__BABYCDF_FILTER_UNSET__"
assert "BABYCDF_HISTORICAL_CUTOFF" not in intake

# 3. Opting in to OPENING propagates the supplied identity and still does not
#    enable replay or select any proposal.
opted = config(dict(environment,
                    BABYCDF_HISTORICAL_OPENING_ENABLED="true",
                    BABYCDF_HISTORICAL_DECIDER_PARTY="historical-decider::1220aa",
                    BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID="00aabb"))["services"]["historical-attestor"]["environment"]
assert opted["BABYCDF_HISTORICAL_OPENING_ENABLED"] == "true"
assert opted["BABYCDF_HISTORICAL_DECIDER_PARTY"] == "historical-decider::1220aa"
assert opted["BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID"] == "00aabb"
assert opted["BABYCDF_HISTORICAL_REPLAY_ENABLED"] != "true"
assert opted["BABYCDF_HISTORICAL_PROPOSALS"] == "__BABYCDF_FILTER_UNSET__"
print("Compose separates historical opening and attestation authority, off by default")

run_demo = (demo / "run-demo.sh").read_text()

# 4. Startup runs independent consumers, never capture/opening; FULL remains opt-in.
agents = run_demo.split('start_agents() {', 1)[1].split('\n}', 1)[0]
for retired in ('start_first_batch', 'wait_for_approved_parent', 'start_batches'):
    assert retired not in run_demo, retired
for role in ('cohort-capture', 'round-opener'):
    assert role not in agents, role
assert 'start_up_consumer vote-importer' in agents
assert 'start_up_consumer historical-attestor' in agents
assert '"${UP_HISTORICAL_DECIDER:-0}" = 1' in agents
assert 'worker_build_and_run round-opener' in run_demo
assert 'worker_build_and_run "$_role"' in run_demo
assert "INTAKE_SOURCE_INTERVAL_MILLIS:-30000" in (compose).read_text(), "the 30s source poll must be preserved"
assert '"${UP_INTAKE_FULL:-0}" = 1' in run_demo, "FULL must remain opt-in"

# 4b. The historical state artifacts are in BOTH the up and down cleanup lists, by
#     exact path, so a rerun cannot inherit stale provisioning state. No recursive
#     delete and no shell eval.
for artifact in ('"$STATE/historical-decider-input.json"', '"$STATE/historical-decider.json"'):
    assert run_demo.count(artifact + ' ') + run_demo.count(artifact + '\n') >= 2 \
        or run_demo.count(artifact) >= 3, "the historical state must be cleaned up: " + artifact
cleanups = [line for line in run_demo.splitlines() if line.strip().startswith('rm -f --')]
historical_cleanups = [line for line in cleanups if 'historical-decider' in line]
assert len(historical_cleanups) == 2, \
    "both the up and the down cleanup must clear the historical state, got " + str(len(historical_cleanups))
assert 'rm -rf' not in run_demo, "no recursive delete"
# The orphan .env must be gone: it was written and never sourced.
assert 'historical-decider.env' not in run_demo, "the unused .env artifact must not be written"
for forbidden in ('eval ', '. "$STATE/historical', 'source "$STATE/historical'):
    assert forbidden not in run_demo, "the historical path must not eval or source state: " + forbidden

# 5. The opt-in flag validates provisioning before enabling separate opening
#    and attestation workers. It never populates the optional proposal filter.
assert '--historical-decider' in run_demo, "the opt-in flag must exist"
# The two flags are independent and compose in either order: separate variables,
# separate gates, and neither default implies the other.
assert 'UP_INTAKE_FULL=0' in run_demo and 'UP_HISTORICAL_DECIDER=0' in run_demo, \
    "both flags must default to off independently"
assert 'export UP_INTAKE_FULL UP_HISTORICAL_DECIDER' in run_demo, \
    "both flags must be exported for the stages that read them"
# An unrecognized option is named as such before any count check, so a valid
# flag preceding it cannot turn it into a count problem.
unknown_arm = run_demo.index('        --*)')
count_arm = run_demo.index('        *)\n           # A NON-OPTION argument')
assert unknown_arm < count_arm, \
    "an unknown option must be matched before the non-option count arm"
assert '"${UP_HISTORICAL_DECIDER:-0}" = 1' in run_demo, "provisioning must be gated on the flag"
assert "HistoricalDeciderSetup:provisionHistoricalDecider" in run_demo
assert "export BABYCDF_HISTORICAL_OPENING_ENABLED" in run_demo
assert 'BABYCDF_HISTORICAL_REPLAY_ENABLED=true' in run_demo
assert 'export BABYCDF_HISTORICAL_PROPOSALS' not in run_demo
assert 'historical_export() {' in run_demo and '"$HERE/historical-worker-identifiers.py" "$STATE"' in run_demo, \
    'validated historical result must supply the identifiers through the shared validator'
for field in ('authorizationCid', 'authorizedDelegate'):
    assert "'"+field+"'" in (demo / 'historical-worker-identifiers.py').read_text(), 'validated historical result must supply '+field
# The approved pinned values are the ones used, not invented alternatives.
assert "2026-04-28T00:00:00Z" not in run_demo
assert "BABYCDF_HISTORICAL_CUTOFF is obsolete and unsupported" in run_demo
assert "unsupported legacy bound-bearing authority artifact" in run_demo, "the approved cutoff must be the supplied bound"
assert "51727488" in run_demo, "the approved decider GitHub id must be checked"

# 5b. Provisioned authority does not invent a filter. The existing parser keeps
#     absent automatic selection distinct from explicitly blank selection.
assert "BABYCDF_HISTORICAL_PROPOSALS=" not in run_demo, \
    "the bootstrap flag must never populate the approved proposal list"
assert "PROVISIONED" in run_demo and "optional filter" in run_demo, \
    "the INIT message must describe provisioned identity and optional filtering"
opening_java = (java / "HistoricalOpeningConfig.java").read_text()
selection_java = (java / "HistoricalPolicySelection.java").read_text()
collector_java = (java / "SourceEvidenceCollector.java").read_text()
intake_java = (java / "Intake.java").read_text()
# The allowlist is read through the EXISTING parser, not a new one.
assert "HistoricalDecisionReplay.proposals(" in opening_java, \
    "the approved list must reuse the existing bounded parser"
assert "if (configured == null) return null;" in opening_java, \
    "an absent filter must preserve automatic catalogue discovery"
assert "if (configured.isBlank()) return Set.of();" in opening_java, \
    "an explicitly blank filter must select nothing"
# The gate sits in classify(), so select() AND reclassify() are both covered.
assert "historical_selection_not_approved" in selection_java, \
    "an excluded candidate must be ordinary with its own stated reason"
gate = selection_java.index("if (!allowlisted(number))")
classify = selection_java.index("private Selection classify(")
assert classify < gate, "the allowlist gate must live inside classify()"
# The collector's bound-snapshot re-check uses the same allowlist, not an ungated one.
assert "historicalAllowlist" in collector_java, \
    "the bound-snapshot re-check must use the approved allowlist"
assert "newOpeningPolicySelection(ignored->capture,historicalAllowlist)" in collector_java.replace(" ", ""), \
    "the opening re-check must retain the allowlist without a decision cutoff"
# Production wiring installs it on both halves.
assert "collector.historicalAllowlist(historical.allowlist())" in intake_java.replace("\n", "")
assert "historical.allowlist()" in intake_java, \
    "the production selection must receive the approved allowlist"

# 6. The provisioning result is CHECKED before anything is exported: the
#    electorate stays seven, the decider is disjoint and rightless, and the
#    delegate is the opener the service guard acts as.
for required in ("electorateSize') == 7", "permanentSize') == 5", "alternateSize') == 2",
                 "deciderInElectorate') is False", "deciderVotingRights') == 0",
                 "electorateVotingRights') == 7", "delegate == opener"):
    assert required in run_demo, "missing provisioning check: " + required

# 7. Default up provisions nothing. The historical block must appear only under
#    the flag, so the step list of an ordinary run is unchanged.
historical_start = run_demo.index('    # Opt-in only: ordinary startup provisions no historical decider authority.')
gated = run_demo.index('"${UP_HISTORICAL_DECIDER:-0}" = 1', historical_start)
step = run_demo.index('provision_historical_attestor "$credential_validity_seconds"', historical_start)
assert gated < step, "provisioning must sit inside the gated block"
assert run_demo.count('provision_historical_attestor "$credential_validity_seconds"') == 2, \
    "up and the provision command must share the single provisioning function"
assert run_demo.count("HistoricalDeciderSetup:provisionHistoricalDecider") == 1, \
    "exactly one provisioning implementation"

# 8. No secret or token is read or echoed by the historical path.
historical_end = run_demo.index('    up_inspect_demo() {', step)
provision_start = run_demo.index('provision_historical_attestor() {')
historical_block = run_demo[historical_start:historical_end] + \
    run_demo[provision_start:run_demo.index('\n}\n', provision_start)]
for leak in ("TOKEN", "API_KEY", "Authorization", "Bearer"):
    assert leak not in historical_block, "the historical path must not touch secrets: " + leak

print("run-demo.sh gates provisioning behind an explicit flag and preserves the default lifecycle")

# 9. Narration truthfulness. A historical round is an attested public record, not a
#    vote, and the documentation must not claim the members voted on one.
def prose(path):
    """Document text with wrapping collapsed, so a phrase split across a line
    break is matched as the sentence it is."""
    return re.sub(r"\s+", " ", path.read_text())


docs = {
    "DEMO.md": prose(demo / "DEMO.md"),
    "INTAKE.md": prose(demo / "INTAKE.md"),
    "SOURCE-OPENER.md": prose(demo.parent / "java/SOURCE-OPENER.md"),
    "fixtures/concordia/README.md": prose(demo / "fixtures/concordia/README.md"),
}
CANONICAL = "replayed and attested by synthetic demo parties"
assert CANONICAL in docs["DEMO.md"], "DEMO.md must state the canonical historical narration"
assert CANONICAL in docs["SOURCE-OPENER.md"], "SOURCE-OPENER.md must state it too"
assert "The members did not vote on it" in docs["DEMO.md"], \
    "DEMO.md must say explicitly that the members did not vote on a historical round"
assert "not a vote" in docs["SOURCE-OPENER.md"]

# The historical section must never claim a vote happened. The ordinary ballot
# narration legitimately discusses votes, so only the historical section is read.
historical = docs["DEMO.md"].split("## Historical decider provisioning", 1)[1].split("## Pane layout", 1)[0]
for claim in ("members voted", "the members voted", "members vote on it",
              "voted to approve", "ballot was cast"):
    assert claim not in historical, "historical narration must not claim a vote: " + claim
assert "no ballot is issued" in historical

# The ordinary ballot narration is PRESERVED, not rewritten by this slice.
assert "members voted No instead of staying away" in docs["DEMO.md"], \
    "the existing ballot narration must be preserved"

# 10. Automatic eligibility and optional filters do not establish corpus counts
#     or a Yes/No split of replayed outcomes.
for name, text in docs.items():
    lowered = text.lower()
    for fabricated in ("4 yes and 4 no", "four yes and four no", "4 yes / 4 no",
                       "eight historical outcomes", "53 proposals"):
        assert fabricated not in lowered, name + " must not assert an unverified corpus: " + fabricated
assert "No externally approved proposal list is required" in docs["DEMO.md"]
assert "explicitly blank selects none" in docs["DEMO.md"]
assert "enables historical opening and replay" in docs["DEMO.md"]
assert "no approved selection" in docs["fixtures/concordia/README.md"].lower() \
    or "not an approved historical selection" in docs["fixtures/concordia/README.md"]
print("Narration states an attested public record, never a member vote, and claims no corpus")
print("Historical decider bootstrap wiring passed")
