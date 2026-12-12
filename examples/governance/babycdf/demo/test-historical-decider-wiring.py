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
    return json.loads(subprocess.check_output(
        ["docker", "compose", "--profile", "agents", "-f", str(compose),
         "config", "--format", "json"], text=True, env=env))


# The exact variable names the Java configuration reads. Spelled from the Java
# constants, so a rename on either side breaks this test rather than silently
# leaving the feature unconfigurable.
OPENING = ("BABYCDF_HISTORICAL_OPENING_ENABLED", "BABYCDF_HISTORICAL_DECIDER_PARTY",
           "BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID")
REPLAY = ("BABYCDF_HISTORICAL_REPLAY_ENABLED", "BABYCDF_HISTORICAL_AUTHORIZATION_CID",
          "BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE", "BABYCDF_HISTORICAL_PROPOSALS",
          "BABYCDF_HISTORICAL_CUTOFF")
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
intake = model["services"]["intake"]["environment"]
for name in OPENING + REPLAY:
    assert name in intake, "intake must forward " + name
# intake-full extends intake, so it inherits the same wiring.
full = model["services"]["intake-full"]["environment"]
for name in OPENING + REPLAY:
    assert name in full, "intake-full must forward " + name
# And only Intake reads them: no other service gains historical configuration.
for other in ("canton", "resolver", "executor", "reviewer"):
    present = [k for k in model["services"][other].get("environment", {}) if "HISTORICAL" in k]
    assert not present, other + " must not receive historical configuration: " + str(present)

# 2. OFF by default. The Java side enables only on the exact string "true", so
#    an empty default is disabled; assert it is not "true" rather than assuming.
for name in OPENING + REPLAY:
    assert intake[name] != "true", name + " must not default to true"
assert intake["BABYCDF_HISTORICAL_OPENING_ENABLED"] == ""
assert intake["BABYCDF_HISTORICAL_REPLAY_ENABLED"] == ""
# No corpus is selected by default: an empty list replays nothing, and the
# selection list is still pending user review.
assert intake["BABYCDF_HISTORICAL_PROPOSALS"] == "__BABYCDF_FILTER_UNSET__"
# The cutoff is not widened here; empty means the approved boundary applies.
assert intake["BABYCDF_HISTORICAL_CUTOFF"] == ""

# 3. Opting in to OPENING propagates the supplied identity and still does not
#    enable replay or select any proposal.
opted = config(dict(environment,
                    BABYCDF_HISTORICAL_OPENING_ENABLED="true",
                    BABYCDF_HISTORICAL_DECIDER_PARTY="historical-decider::1220aa",
                    BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID="00aabb"))["services"]["intake"]["environment"]
assert opted["BABYCDF_HISTORICAL_OPENING_ENABLED"] == "true"
assert opted["BABYCDF_HISTORICAL_DECIDER_PARTY"] == "historical-decider::1220aa"
assert opted["BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID"] == "00aabb"
assert opted["BABYCDF_HISTORICAL_REPLAY_ENABLED"] != "true"
assert opted["BABYCDF_HISTORICAL_PROPOSALS"] == "__BABYCDF_FILTER_UNSET__"
print("Compose forwards every historical variable to Intake only, off by default")

run_demo = (demo / "run-demo.sh").read_text()

# 4. The ordinary lifecycle is preserved exactly: one proposal chunk, the
#    approval wait and its 300s default, one milestone chunk, FULL still
#    explicit, and the 30s source poll untouched.
assert "start_first_batch proposals" in run_demo
assert "wait_for_approved_parent" in run_demo
assert "start_first_batch milestones" in run_demo
# `${VAR-300}`, not `${VAR:-300}`: only an UNSET variable takes the default, so
# an explicitly empty value stays a reported configuration error.
assert "_await_timeout=${BABYCDF_BATCH_APPROVAL_TIMEOUT-300}" in run_demo, \
    "the 300s approval wait default must be preserved"
assert "_await_poll=${BABYCDF_BATCH_APPROVAL_POLL-5}" in run_demo, \
    "the 5s approval poll default must be preserved"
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

# 5. The historical step is gated on the opt-in flag, and the flag enables
#    OPENING only. Nothing in the script may export replay or a proposal list.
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
for forbidden in ("BABYCDF_HISTORICAL_REPLAY_ENABLED=true",
                  "export BABYCDF_HISTORICAL_PROPOSALS",
                  "export BABYCDF_HISTORICAL_REPLAY_ENABLED"):
    assert forbidden not in run_demo, "the demo must not enable replay: " + forbidden
# The approved pinned values are the ones used, not invented alternatives.
assert "2026-04-28T00:00:00Z" in run_demo, "the approved cutoff must be the supplied bound"
assert "51727488" in run_demo, "the approved decider GitHub id must be checked"

# 5b. The flag PROVISIONS ONLY. It must not populate the approved proposal list,
#     and the Java gate must refuse to treat anything as historical without one.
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
assert "cutoff,historicalAllowlist" in collector_java.replace(" ", ""), \
    "the re-check selector must be constructed with the allowlist"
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
gated = run_demo.index('"${UP_HISTORICAL_DECIDER:-0}" = 1')
step = run_demo.index("HistoricalDeciderSetup:provisionHistoricalDecider")
assert gated < step, "provisioning must sit inside the gated block"

# 8. No secret or token is read or echoed by the historical path.
historical_block = run_demo[gated:step + 4000]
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

# 10. No fabricated corpus facts. The selection is pending review, so no document
#     may promise a count or a Yes/No split of replayed outcomes.
for name, text in docs.items():
    lowered = text.lower()
    for fabricated in ("4 yes and 4 no", "four yes and four no", "4 yes / 4 no",
                       "eight historical outcomes", "53 proposals"):
        assert fabricated not in lowered, name + " must not assert an unverified corpus: " + fabricated
assert "pending user review" in docs["DEMO.md"]
assert "no approved selection" in docs["fixtures/concordia/README.md"].lower() \
    or "not an approved historical selection" in docs["fixtures/concordia/README.md"]
print("Narration states an attested public record, never a member vote, and claims no corpus")
print("Historical decider bootstrap wiring passed")
