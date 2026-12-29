# Explicit opening and independent round consumers

The supported worker API is:

```sh
./run-demo.sh worker round-opener proposals --batch 1 --size 50
./run-demo.sh worker round-opener milestones --all
./run-demo.sh worker vote-importer run-once
./run-demo.sh worker vote-importer start
./run-demo.sh worker historical-attestor watch
./run-demo.sh worker vote-importer stop
```

Consumers accept `run-once`, foreground `watch`, detached `start`, role-only
`stop`, `restart`, `rebuild` and `status`. They discover committed round receipts, not operator cohorts or current
catalogue positions. Empty discovery is successful idle work. Importer selects
ballot-policy rounds before their deadline; attestor selects historical-policy
receipts with the exact provisioned binding. Journals and volumes survive stop.
One process owns each consumer role journal. A held round does not stop the rest.

Opening selects existing ledger catalogue contracts without consulting a generation
checkpoint or pausing intake. Proposal batch 1 with size 50 means PR1 through PR50;
batch 2 means PR51 through PR100. Gaps and ineligible sources are not filled from
outside the range. `--limit` is retired with migration guidance. `--all` visits only
the finite identities observed at invocation; later arrivals are excluded. Inventory
bounds fail explicitly rather than truncating. Milestones support `--all`, not PR
range flags. Every source is freshly checked before collection and submission.
Changed or archived identities are held, never substituted under an old intent.
The opener journal is shared across ranges and all invocations; uncertain submissions
require authoritative receipt/action reconciliation, never blind resubmission.
Both ballot and historical proposal opening first require an `added` or `modified` Markdown
file (`.md`, case-insensitive) at any depth under `proposals/` or `rfps/`, with no `template` in
its basename (case-insensitive). Modified amendments qualify. Renamed files, even with content
changes, removed and unchanged files do not. Copied and changed statuses do not prove the
required addition or modification, so are excluded. The existing files fetch is reused, with
no extra request. Complete nonqualifying lists report `not_a_proposal_change` in the log and
summary; incomplete or malformed lists fail closed, never as that exclusion. All PRs remain
in the catalogue; milestones and already-open or executed rounds are untouched. Other gates remain.

There is no automatic conversion of historical rounds. Proposal opening uses the
[source-state/GitVote matrix](../java/SOURCE-OPENER.md#proposal-opening-routes):
each distinct trusted GitVote, active or already closed, opens its own ExternalAuthority
round on an OPEN or MERGED proposal, all in the same run; one already cancelled opens nothing.
GitVote rounds open but are not yet imported or resolved in this
slice; the ledger refuses ballots, resolution and execution on them.
MERGED with proven complete absence requires historical identity and binding; OPEN without
GitVote and CLOSED unmerged without GitVote do not open. Uncertain evidence waits. Historical decisions have no
calendar cutoff and existing receipt policies never change. Credential/authorization
lifetimes, future-evidence checks and voting deadlines remain. Revised authority requires
fresh bootstrap; old deployed contracts retain the old bound and need a separately
authorized transition. Bound-bearing legacy authority artifacts and the obsolete
`BABYCDF_HISTORICAL_CUTOFF` setting are explicitly rejected.

`up` starts infrastructure, bootstrap, catalogue, resolver, executor, reviewer,
and the detached continuous vote importer. `--full` completes FULL before service
readiness; `--historical-attestor` additionally starts the continuous historical
attestor after validated provisioning. `--historical-decider` remains a compatibility
alias; either spelling may be supplied once, not together. Consumers start only after core startup
succeeds, rebuild their selected role, and use the existing single lifetime lock.
Neither mode captures selections, opens rounds, casts ordinary votes, or attests
unopened sources. `batch` is retired and exits nonzero with migration guidance.
`cohort capture/status` is removed; no manifest is required by opening or consumers.

`up` is fresh bootstrap, not resume: existing networks, volumes and any
`babycdf-live` container left by a previous run (running or stopped workers
included) are refused with the container names. `up` never starts `round-opener`.
Startup failure returns nonzero without rolling back earlier stages. Inspect any
partially started services and named consumers before retrying. Before `down`,
explicitly stop the importer with `./run-demo.sh worker vote-importer stop` and,
when started, the attestor with `./run-demo.sh worker historical-attestor stop`.
Their names are `babycdf-live-vote-importer-continuous` and
`babycdf-live-historical-attestor-continuous`; `down` retains its running-worker
refusal and journal checks, and removes stopped (exited, created or dead)
`intake-batch`, `round-opener`, `vote-importer` and `historical-attestor`
leftovers by Compose label before removing their journal volumes.

Standalone historical workers load `state/historical-decider.json` through the
validator against `bootstrap.json`. They never source shell exports or reprovision;
without valid provisioning for the current network they refuse to start.
The artifacts must belong to the current network; offline file validation is not
live ledger proof. Only opener and attestor receive historical identity, including the identity-enable
flag required by the attestor validator; this does not launch opening. Replay
credentials reach only attestor. GitHub credentials remain source-read credentials.

## Catalogue ownership

The catalogue writer owns discovery checkpoints and its exclusive writer journal.
Opening does not wait for, pause, or coordinate with that writer.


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

For an explicit bounded proposal opening, select a numeric PR range from existing
ledger catalogue sources. Consumers already started by `up` discover receipts independently:

```sh
./run-demo.sh worker round-opener proposals --batch 1 --size 50
# Optional standalone one-pass consumption instead of the continuous role:
./run-demo.sh worker vote-importer stop
./run-demo.sh worker vote-importer run-once
```

Capture/status and consumer cohort arguments are retired. Catalogue writer
coordination belongs only to catalogue ingestion; opening does not acquire it.
A standalone historical attestor additionally requires validated provisioning.

Ordinary startup leaves historical attestation disabled. `up --historical-attestor`
validates the provisioning result, starts the attestor, and wires its authorization
CID and delegate only to that consumer;
opening identity goes to the opener and attestor. No voting member actAs grant
is added. These remain application capability boundaries, not distinct ledger
ACL isolation: source roles currently use the existing intake ledger user.

No cohort manifest, capture request or generation wait participates in opening.
The catalogue retains its own writer coordination and checkpoints. Receipt consumers
retain separate durable journals and locks. Opening retains exact source CIDs,
versions, fingerprints, deadlines and uncertain intents in its stable journal.
Ledger lifecycle contracts, not journal membership, authorize an attempt.

Fresh bootstrap explicitly creates an opener-signed `FreshSourceOpeningScope`.
It is a trusted opener declaration for a fresh scope, not proof of legacy absence.
Legacy scopes without initialization fail closed; automatic migration is unsupported.
`SourceAttemptLifecycle` serializes attempts by opener, source kind and number for
ledger and historical rounds. External rounds are unique by round id and do not use it.
Live attempts and affirmative or explicit negative decisions block another opening.
`Undecided` and `Lapsed` retain their exact verdict and permit one linked successor;
a further successor requires that attempt also close without a decision.
`SourceAttemptOutcome` retains each round's exact terminal verdict after its
lifecycle head advances. Receipts remain immutable. The opener is trusted, as in the existing contract security model;
this is not protection against the opener deliberately archiving or fabricating state.
Milestones still require approved parents and never interpret their IDs as PR ranges.

## Upgrade without discarding state

Rebuild Java images before selecting the new commands. The old shell `intake`
entrypoint and bare Java `--integrated-demo`/`--automatic-source` reject with
migration guidance. Compose's old service names are strict catalogue-only
aliases, never the old bundled pipeline. The former `intake-batch` service is
removed. Do not run an old binary alongside a new writer.

The new opener uses `babycdf-live_opener-sources-journal` across proposal ranges,
milestone selections and `--all`. Legacy `babycdf-live_intake-batch-KIND-INDEX-journal`
volumes are not automatically copied, merged, reset or deleted. Before upgrading,
reconcile every legacy opener journal, including uncertain submissions, under an
explicit migration procedure. A fresh empty journal is not evidence that an old
intent never reached the ledger. Upgrade compatibility is not yet validated.
The existing journal loader reads v2/v3/v4/v5 without resetting state; v5 capability
origin and safe-resume checks remain authoritative. Importer and attestor get new distinct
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
explicit inspection, never automatically broken; see
[worker lifecycle](#worker-lifecycle) for its metadata and recovery.

## Worker lifecycle

```sh
./run-demo.sh worker <resolver|executor|reviewer> <status|start|stop|restart|rebuild>
./run-demo.sh worker <vote-importer|historical-attestor> <status|start|stop|restart|rebuild|run-once|watch>
./run-demo.sh worker round-opener <status|stop>
./run-demo.sh provision historical-attestor
./run-demo.sh worker-lock recover
```

| Role | Class | Container | Healthcheck | Journal volume |
| --- | --- | --- | --- | --- |
| `resolver`, `executor` | compose service, `agents` profile | `babycdf-live-ROLE-1` | yes (`--wait`) | `babycdf-live_ROLE-journal` |
| `reviewer` | compose service, `agents` profile | `babycdf-live-reviewer-1` | no | none |
| `vote-importer` | continuous consumer, `batch` profile | `babycdf-live-vote-importer-continuous` | no | `babycdf-live_vote-importer-rounds-journal` |
| `historical-attestor` | continuous consumer, `historical` profile | `babycdf-live-historical-attestor-continuous` | no | `babycdf-live_historical-attestor-rounds-journal` |
| `round-opener` | one-shot | `run --rm` | no | `babycdf-live_opener-sources-journal` |

Containers are found by Compose labels (project `babycdf-live`, service, one-off),
never by name. `status` is read-only: it never takes the lifetime lock, only probes
it, and prints `role`, `class`, `state` (`running`, `unhealthy`, `starting`,
`exited(CODE)`, `absent`, `duplicate`), `health`, a short image ID and
`operation` (`none`, `held` for an operation in progress, `stale`). It never
prints contract IDs or credentials. Exit codes: 0 running, 3 absent, 4 exited,
5 starting or unhealthy, 6 duplicate, 2 usage or Docker error.

`start` refuses while a live instance exists. For services it runs
`compose up -d --no-deps` (with `--wait --wait-timeout` for resolver and executor);
consumers reuse the `up` consumer launch. `stop` is `compose stop` for services and a
graceful `docker stop` of the consumer (Compose `stop_grace_period: 15s`).
`restart` stops gracefully and force-recreates without rebuilding; `rebuild` builds
first and then force-recreates. Both run under one lifetime lock acquisition. The
manual resolver recreate is now `./run-demo.sh worker resolver rebuild`. No worker
verb passes `--volumes`, `-v`, `-V` or removes a volume, so journals survive
`stop`, `restart` and `rebuild`. `round-opener` is finite: `start`, `restart` and
`rebuild` are refused; open a selection with
`./run-demo.sh worker round-opener proposals --batch N --size M`.

`up` (inside its lifetime lock) and every successful start, restart or rebuild
write `state/worker-launch-ROLE.json` with `INTAKE_BATCH_KIND`, `INTAKE_BATCH_INDEX`,
`INTAKE_BATCH_SIZE`, `OPERATOR_BATCH_INDEX`, `COHORT_NAME`, `WORKER_MODE`, the
`demoRunId`, a SHA-256 of `bootstrap.json` as the network identity, the mounted
secret names, the effective overlay filenames and SHA-256 fingerprints of the
role's runtime settings (`LLM_*`, `AGENT_*`, `BABYCDF_LLM_*`, `DEMO_AGENT_VERBOSE`
for Reviewer; poll/interval settings for the others; `LLM_API_KEY` only as set or
empty). No value or secret content is stored or printed. `restart` reuses the batch
values. A record from another bootstrap makes `start`, `restart` and `rebuild`
refuse, even when the `demoRunId` text is the same; `down` removes the records.

Before stopping anything, `start`, `restart` and `rebuild` compare the new launch
with the running container (or, when stopped, the record): every mounted
`/run/secrets` file and every runtime setting must be reproducible from the current
shell. Otherwise they refuse and name what to export, for example
`INTAKE_GITHUB_TOKEN_FILE`, `BABYCDF_LLM_ENABLED=1 and LLM_API_KEY_FILE` or
`LLM_MODEL`. With `INTAKE_GITHUB_TOKEN_FILE` set, Reviewer is launched with
`intake-auth.yaml` and `agents-github-auth.yaml`, and the consumers with
`intake-batch-auth.yaml`. The command prints only the effective overlay filenames.
If a consumer was stopped but its relaunch fails, the command says so: the
journal volume is intact and `./run-demo.sh worker ROLE start` starts it again.

Foreground `watch` launches the detached consumer under the lock, records that
container's exact ID, releases the lock, then follows `docker logs -f ID` without
it; `watch` exits with the `docker logs` exit code. Ctrl-C (INT) or TERM stops that
ID only if it is still running; a replacement container started meanwhile is left
alone. `run-once` keeps holding the lock for its whole run, so `status` may report a
running `run-once` instance of a consumer. `worker round-opener stop` is
deliberately unlocked so a finite opener can be stopped while its launch holds the
lock.

The lifetime lock records `pid`, `operation` and `started` (UTC). A lock whose
pid is no longer running is reported as stale with its operation. After checking
the workers that operation was changing, `./run-demo.sh worker-lock recover`
removes it. A lock with a missing or malformed pid is treated as held, never as
stale: recovery refuses, and only manual inspection and removal of
`compose/state/worker-lifetime.lock` can clear it. Nothing removes a potentially
live lock automatically.

`./run-demo.sh provision historical-attestor` is the only provisioning
implementation; `up --historical-attestor` calls the same function. A second
provisioning for the same `demoRunId` reuses the validated existing result and
creates no second authorization; an incomplete or foreign earlier attempt is
refused.

## Explicit historical handoff for a later shell command

`up --historical-attestor` validates provisioning JSON and enables opening and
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
if 'historicalBound' in value:
    raise SystemExit('unsupported legacy bound-bearing authority artifact; revised authority requires fresh bootstrap; old deployed contracts require a separately authorized transition')
if ids[0] == opener or ids[3] != opener:
    raise SystemExit('historical opener or delegate mismatch')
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

Then use explicit opening and independent receipt consumption:

```sh
./run-demo.sh worker round-opener proposals --batch 1 --size 50
./run-demo.sh worker historical-attestor run-once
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
and reviewer remain long-lived services. Capture/status are removed;
`round-opener` is finite and explicit. `vote-importer`
and `historical-attestor` support one-pass or continuous consumption, with `up`
starting the continuous importer and conditionally the attestor. Catalogue
readiness alone never opens rounds; use the explicit opener API above.

Use `./run-demo.sh up` for the default staged startup, or
`./run-demo.sh up --full` to opt into FULL first. Historical attestation is
separately enabled with `--historical-attestor`; without it, ordinary capture,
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
