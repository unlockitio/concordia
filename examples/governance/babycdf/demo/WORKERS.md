# Explicit opening and independent round consumers

The supported worker API is:

```sh
./run-demo.sh worker round-opener proposals --limit 3
./run-demo.sh worker round-opener milestones --all
./run-demo.sh worker vote-importer run-once
./run-demo.sh worker vote-importer start
./run-demo.sh worker historical-attestor watch
./run-demo.sh worker vote-importer stop
```

Consumers accept `run-once`, foreground `watch`, detached `start`, and role-only
`stop`. They discover committed round receipts, not operator cohorts or current
catalogue positions. Empty discovery is successful idle work. Importer selects
ballot-policy rounds before their deadline; attestor selects historical-policy
receipts with the exact provisioned binding. Journals and volumes survive stop.
One process owns each consumer role journal. A held round does not stop the rest.

Opening captures one finite completed catalogue selection. `--limit N` counts
eligible proven openings, not the first N catalogue entries; `--all` visits the
captured selection only. The command prints its selection identity. Retry with
`BABYCDF_OPENER_SELECTION_ID=IDENTITY` and the same kind and limit to preserve the
original selection and intents. A fresh invocation gets a new identity and may
select new sources. Catalogue changes can hold an old selected source, never
silently replace its binding. Shortfall, held, skipped, and failed counts are
reported separately. There is no automatic conversion of historical rounds.

`up` starts infrastructure, bootstrap, catalogue, resolver, executor, reviewer,
and the detached continuous vote importer. `--full` completes FULL before service
readiness; `--historical-decider` additionally starts the continuous historical
attestor after validated provisioning. Consumers start only after core startup
succeeds, rebuild their selected role, and use the existing single lifetime lock.
Neither mode captures selections, opens rounds, casts ordinary votes, or attests
unopened sources. `batch` is retired and exits nonzero with migration guidance.
Low-level `cohort capture/status` remain diagnostics, not consumer inputs.

`up` is fresh bootstrap, not resume: existing networks and volumes are refused.
Startup failure returns nonzero without rolling back earlier stages. Inspect any
partially started services and named consumers before retrying. Before `down`,
explicitly stop the importer with `./run-demo.sh worker vote-importer stop` and,
when started, the attestor with `./run-demo.sh worker historical-attestor stop`.
Their names are `babycdf-live-vote-importer-continuous` and
`babycdf-live-historical-attestor-continuous`; `down` retains its running-worker
refusal and journal checks.

Standalone historical workers load `state/historical-decider.json` through the
validator against `bootstrap.json`. They never source shell exports or reprovision.
The artifacts must belong to the current network; offline file validation is not
live ledger proof. Only opener and attestor receive historical identity, including the identity-enable
flag required by the attestor validator; this does not launch opening. Replay
credentials reach only attestor. GitHub credentials remain source-read credentials.

## Previous cohort interface (retired)

The material below documents the previous interface and migration history. Its
cohort consumer and batch command examples are no longer supported.


From this directory, the catalogue-only commands are:

```sh
./run-demo.sh cataloguer full
./run-demo.sh cataloguer incremental
```

FULL is opt-in and creates no rounds. INCREMENTAL updates the catalogue every
30 seconds by default; it does not open proposals or milestones or import votes.
INCREMENTAL bootstraps an empty catalogue or resumes its persisted initial page
until a completed generation is available; consumers wait rather than seeing a
partial generation. It does not force the operator to select FULL. Do not run both catalogue
writers concurrently: the compatibility services `intake-full` and `intake`
share the existing catalogue journal and its exclusive writer lock.

For an explicit bounded proposal opening, select a finite catalogue snapshot.
Consumers already started by `up` discover the resulting receipts independently:

```sh
./run-demo.sh worker round-opener proposals --limit 1
# Optional standalone one-pass consumption instead of the continuous role:
./run-demo.sh worker vote-importer stop
./run-demo.sh worker vote-importer run-once
```

Capture/status are diagnostics only; consumer cohort arguments are retired.
A standalone historical attestor additionally requires validated provisioning.

Ordinary startup leaves historical attestation disabled. `up --historical-decider`
validates the provisioning result, starts the attestor, and wires its authorization
CID and delegate only to that consumer;
opening identity goes to the opener and attestor. No voting member actAs grant
is added. These remain application capability boundaries, not distinct ledger
ACL isolation: source roles currently use the existing intake ledger user.

The immutable manifest is stored in `babycdf-live_cohorts`. Only capture mounts
that volume writable. Consumers mount it read-only and use separate persistent
role progress journals and locks. Status reads the captured manifest without a
ledger connection. Capture retries only a typed incomplete/changing-generation
WAIT under one 60-second elapsed-time budget shared by admission, retries and
publication checks, then returns exit 4 without an uncaught stack trace or
publishing a manifest. I/O, authorization, integrity and journal failures remain
fatal and are not retried. The cataloguer retains its lifetime singleton lock;
a separate shared `catalogue-coordination` volume admits captures between sweeps.
A pending request permits initial catalogue bootstrap to finish. An unsuccessful
capture releases cycle exclusion while retaining its request; after completion,
the request excludes the next sweep through source materialization, checkpoint
verification and manifest publication. Request locks are released on cancellation, timeout or
process exit; role progress journals remain independent. Retrying capture reuses the existing identity, original
source CIDs, fingerprints and package pins; it never replaces membership with
the latest generation. A different scope requires a new explicit cohort identity.
Missing, malformed or mismatched manifests fail closed.

`batch proposals INDEX [--size N]` and `batch milestones INDEX [--size N]`
sequence separate capture, opener, importer and optional attestor containers.
The default size is 1; sizes 1..1000 are bounded into one-source cohorts derived
from one persisted batch generation seed, never a fresh generation per item. Each
consumer invocation has the same fixed scope as its capture. Further batches
are manual. Default `up` starts catalogue INCREMENTAL, resolver, executor and
reviewer, then the first proposal cohort; after the existing approval wait
(default 300 seconds), it attempts the first milestone cohort. This is bounded
startup work, not a continuous global round-opening loop, and service readiness
is not evidence that every source was processed. Milestones still require
approved parents. Later approvals require an explicit milestone batch.

## Upgrade without discarding state

Rebuild Java images before selecting the new commands. The old shell `intake`
entrypoint and bare Java `--integrated-demo`/`--automatic-source` reject with
migration guidance. Compose's old service names are strict catalogue-only
aliases, never the old bundled pipeline. The former `intake-batch` service is
removed. Do not run an old binary alongside a new writer.

Existing opener volumes retain the exact
`babycdf-live_intake-batch-KIND-INDEX-journal` mapping. The existing journal
loader reads v2/v3/v4/v5 without resetting state; v5 capability origin and
safe-resume checks remain authoritative. Importer and attestor get new distinct
volumes, not copies of the opener journal. No automatic reset, deletion, or
format downgrade is part of this migration. New progress volumes participate in
stale-network detection. Destructive `down` refuses worker progress pending
explicit reconciliation and retains all volumes. Stop on malformed or uncertain
state and reconcile it; do not delete journals to get past a refusal.

One-shot launches and `down` share an atomic host lifetime lock in the existing
state directory. Shutdown holds it before checking current and legacy worker
service labels and through teardown. A running one-shot or competing launch
refuses shutdown before any stop/delete; a held shutdown lock refuses launches.
The conservative lock is held for each synchronous one-shot, so concurrent
launches retry after the current command completes. A stale lock is retained for
explicit inspection, never automatically broken.

## Explicit historical handoff for a later shell command

`up --historical-decider` validates provisioning JSON and enables opening and
replay in its own child process. Its exports do not persist in your parent shell.
For a later standalone opener/attestor command, an operator must explicitly load
validated public identifiers as below. Run from this demo directory after an
operator-owned historical startup; these instructions do not authorize an agent
startup or live query. No token is read, printed, sourced or evaluated.

The validator mirrors the provisioning output checks against the local bootstrap
artifact. Both files must be readable regular non-symlink files. Local matching
artifacts do not prove that the current live network still has these contracts;
stop if their provenance/current-network association is uncertain. This performs
no live verification and must not be used to bless stale copied state.

<!-- historical-handoff-start -->
```sh
historical_ids=$(python3 - "$PWD/compose/state" <<'PY'
import json
from pathlib import Path
import sys

state = Path(sys.argv[1])
def load(name):
    path = state / name
    if path.is_symlink() or not path.is_file():
        raise SystemExit('missing, nonregular or symlink state artifact: ' + name)
    with path.open(encoding='utf-8') as stream:
        value = json.load(stream)
    if not isinstance(value, dict):
        raise SystemExit('state artifact must be a JSON object: ' + name)
    return value

bootstrap = load('bootstrap.json')
value = load('historical-decider.json')
def identifier(record, key):
    item = record.get(key)
    if not isinstance(item, str) or not item or any(c.isspace() for c in item):
        raise SystemExit('invalid or missing identifier: ' + key)
    return item

opener = identifier(bootstrap, 'opener')
keys = ('deciderParty', 'credentialCid', 'authorizationCid', 'authorizedDelegate')
ids = [identifier(value, key) for key in keys]
expected = {'opener': opener, 'electorateSize': 7, 'permanentSize': 5,
            'alternateSize': 2, 'deciderInElectorate': False,
            'deciderVotingRights': 0, 'electorateVotingRights': 7,
            'deciderGithubId': 51727488}
for key, wanted in expected.items():
    actual = value.get(key)
    if type(actual) is not type(wanted) or actual != wanted:
        raise SystemExit('provisioning invariant mismatch: ' + key)
if value.get('historicalBound') is None or ids[0] == opener or ids[3] != opener:
    raise SystemExit('historical boundary or delegate mismatch')
print('\n'.join(ids))
PY
) || { printf '%s\n' 'Historical handoff refused; no identifiers exported.' >&2; exit 2; }
export BABYCDF_HISTORICAL_DECIDER_PARTY="$(printf '%s\n' "$historical_ids" | sed -n '1p')"
export BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID="$(printf '%s\n' "$historical_ids" | sed -n '2p')"
export BABYCDF_HISTORICAL_AUTHORIZATION_CID="$(printf '%s\n' "$historical_ids" | sed -n '3p')"
export BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE="$(printf '%s\n' "$historical_ids" | sed -n '4p')"
export BABYCDF_HISTORICAL_OPENING_ENABLED=true
export BABYCDF_HISTORICAL_REPLAY_ENABLED=true
unset historical_ids
```
<!-- historical-handoff-end -->

Then use the supported one-based public commands, retaining the same size and
cohort identity through capture and every consumer:

```sh
./run-demo.sh cohort capture proposals 1
./run-demo.sh cohort status proposals 1
./run-demo.sh worker round-opener proposals 1
./run-demo.sh worker historical-attestor proposals 1
```

Compose gives opening identity only to opener and attestor, and authorization
CID/delegate only to attestor. Cataloguer, capture, importer, reviewer, resolver
and executor receive no historical authority. An absent proposal filter selects
automatic eligible catalogue candidates; explicitly blank selects none; a
nonempty numeric filter optionally narrows selection. Do not silently unset an
intentional blank filter. No externally approved proposal list is required.

## Operator checkpoints and logs

FULL and INCREMENTAL are catalogue lifecycles, not worker roles. `intake-full`
is the one-shot FULL compatibility service; `intake` is the long-lived
INCREMENTAL compatibility service. Both are catalogue-only. Resolver, executor
and reviewer remain long-lived services. `cohort-capture` and `cohort-status`
are diagnostic one-shots; `round-opener` is finite and explicit. `vote-importer`
and `historical-attestor` support one-pass or continuous consumption, with `up`
starting the continuous importer and conditionally the attestor. Catalogue
readiness alone never opens rounds; use the explicit opener API above.

Use `./run-demo.sh up` for the default staged startup, or
`./run-demo.sh up --full` to opt into FULL first. Historical attestation is
separately enabled with `--historical-decider`; without it, ordinary capture,
opening and vote import do not require a historical filter or historical
authority. For the historical allowlist, an absent filter admits automatic
catalogue candidates; an explicitly blank filter selects nothing. A supplied
nonempty filter is parsed and malformed values fail closed; literal `none` is
not a special empty-selection value and is rejected as an invalid number. None of these
settings makes a historical-only filter mandatory for ordinary workers. Repeat manual batches with the same `--size N` and
successive indexes; changing size changes scope, not the persisted generation
seed of an existing batch.

`./run-demo.sh logs` follows the complete Compose project. Look for `intake`
(and `intake-full` when selected), `cohort-capture`, `cohort-status`,
`round-opener`, `vote-importer`, `historical-attestor`, `resolver`, `executor`
and `reviewer`, rather than the removed `intake-batch` service. Keep catalogue
counts, round-opening outcomes, imported GitVote votes and decision/effect
outcomes separate. A catalogue entry marked closed without a vote is not a
GitVote vote or a historical-decider attestation. Historical attestation is an
explicitly authorized decision path; imported votes remain real source votes.
Milestone opening requires typed approved-parent proof, not merely a catalogue
parent link or a guessed approved status. The informational intake log summary
is not an authoritative ledger total or evidence of downstream effects.

## Clean-install prerequisite and rollout boundary

From the repository root, prepare the CAP DAR prerequisites before building the
BabyCDF implementation/demo:

```sh
dpm build --all && sh examples/governance/babycdf/prepare-dependencies.sh
```

This is operator guidance for a clean install, not an instruction to rebuild all
production packages during an offline check. Existing cached prerequisite DARs
may be used for isolated validation; that is not a cold dependency build. The
separate warning-cleanup task remains paused.

Operators with old live containers need an explicit, user-owned rollout after
review and governed publication. These instructions do not authorize an agent
to run `up`, `down`, recreate containers, reset journals or migrate live state.
All validation here is offline: production compositions with doubles, isolated
CLI subprocesses and Compose rendering. It is not a real-ledger journey or
proof of ledger ACL separation.
