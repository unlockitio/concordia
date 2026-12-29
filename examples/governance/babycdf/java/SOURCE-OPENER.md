# S3 durable source opener

## Independent source roles (Java wired; live acceptance pending)

Production composition is entered through explicit worker roles. Catalogue
lifecycles use `Intake --worker-role cataloguer --integrated-demo ...` or the
corresponding `--automatic-source` configuration. Explicit opening uses
`worker round-opener proposals --batch INDEX --size N` or `KIND --all`; selection
is finite and retry identity follows the authoritative ledger attempt lineage. Independent consumers
use `worker vote-importer run-once|watch|start|stop` and
`worker historical-attestor run-once|watch|start|stop`. Their Java `--rounds`
entrypoint discovers committed authority-filtered receipts, not operator manifests.
Empty scans succeed; watch polls for later rounds. `up` never invokes these roles.
The old batch dispatcher rejects with migration guidance. Bare
`Intake --integrated-demo` and `Intake --automatic-source` are retired bundled
entrypoints and are rejected. Each role constructs only its permitted action;
the shared party/user provides application capability guards, not separate
ledger ACL isolation. See [operator commands and migration](../demo/WORKERS.md).

Catalogue, finite opening, vote import and historical attestation have separate
role entrypoints. Missing delegation gates only delegated registration, never
cataloguing or opening. The importer scans existing open ledger-authority topics
from committed receipts and captures real per-round evidence through
`DelegatedVoteEvidence` and the existing GitVote closure parser. A held topic does
not starve others. The former bundled `IntakeActions` composition is legacy code,
not the operator lifecycle. No Daml, DAR or packaging change accompanies this
slice. Stage 8 Brani/KB alignment remains a separate pending obligation.

Configuration is validated against the ACTUAL pinned governor electorate before the
vote service is constructed: `IntakeComposition.validateAgainstLedger` reads the
pinned governor, checks its opener and signatories, and requires the configured
mapping to equal its permanent plus alternate parties. A mapping that does not
match the ledger, or a configured governor pin that differs from the running
governor, never reaches a cast path and withholds vote import only.

`DelegatedVoteTopics` discovers open rounds and the active collective by template,
governor pin, mapping digest and delegate, never by hardcoded contract ID or a
fixed subject list. Closed rounds are skipped; Daml re-checks closure at cast.
Subjects come from the ledger-pinned source snapshot through the existing decoder.
Routing NONE records nothing and keeps non-voters absent; INVALID registers nothing
for that round. No synthetic or fallback vote is ever produced.

Delegated command identity (`DelegatedVoteCommand`) is the authorization, round,
ballot owner, choice and source evidence, never an Intake run ID, so a later pass
or a restart reuses it without new consents. A stable ID alone is not sufficient
after a deduplication window: `DelegatedVoteJournal` persists exact command bytes
to `babycdf-vote-v1-<digest>.intent` through the existing exclusive journal
primitive BEFORE transmission. ONLY a newly created intent authorizes the RPC: an
already-existing intent raises `OutstandingIntent` and transmits nothing, so the
caller must reconcile durable ledger state instead. Exclusive `CREATE_NEW` is the
race arbiter, so two instances sharing one journal transmit exactly once even when
both observed no intent beforehand. A persistence failure is pre-transmission: no
RPC occurred. A durable intent without a matching receipt stays uncertain across
restart and blocks blind resubmission; absence of a contract never proves a failed
in-flight submission. A receipt-write failure after an actual successful cast is
reported and never causes a duplicate.

Uncertainty is scoped per individual vote when a durable journal is present, so one
uncertain vote keeps its own no-resubmit protection while independent votes and
topics continue. Without a journal there is no per-vote recovery evidence, so any
outstanding uncertainty conservatively blocks the pass and cannot be cleared by a
different subject.

`DelegatedVoteRpc` is the production transport: bounded verbose ACS reads at the
current ledger end as the configured delegate plus its already-authorized readAs
scope, and `submitAndWait`. `Rpc.now()` prefers synchronizer record time from an
offset checkpoint, then the static time service where a deployment exposes it.
When neither can be observed it falls back to the host clock, reports
`Clock.HOST_PREFLIGHT`, and is explicitly NOT ledger time: it is a conservative
client-side preflight only. Daml `getTime` independently enforces credential
validity and topic closure inside every cast transaction and remains the authority.

Identity configuration is explicit and file-backed (`DelegatedIdentityFile`):
`INTAKE_DELEGATED_IDENTITY_FILE` plus `INTAKE_GOVERNOR_CID`. There is no ambient
default, no hardcoded party handle and no file content in any diagnostic. Seven
distinct parties and case-insensitively distinct handles are required; malformed,
duplicate and incomplete mappings fail closed. The opener acts only as itself;
stakeholders self-accept their own credentials and nothing here accepts or creates
a credential for them.

Tests use a loopback/fake transport only. No live or external network call is made,
and no live E2E run is claimed as acceptance evidence.

R2: milestone collection returns one immutable batch+derived capability object;
that exact batch is retained before admission, never a second observation. Queued
milestone predecessor is selected JIT only for the next opening and durably pinned
before uncertainty/RPC; submitted/uncertain bindings are never rebound. Evidence
CID/version/fingerprint/pin never changes. Amendment journal schema v2 retains all
relation fields including unique active original round, normalized full both pins,
manifest commitment and evidenceID. Restart verifier restoration must equal persisted
commitment; recovery compares every relation field. If more than one original receipt
is active, fail closed rather than pick one. Legacy v1 journals require reconciliation.

Durability requires file force and directory force support: a failure propagates
and no subsequent send is authorized. Atomic rename alone is NOT claimed crash
durability. Host filesystems without directory-force support cannot run this queue.
Writer locks are tested with an independent child JVM; failures close the channel.
Canonical ordering uses proposal-before-milestone precedence as the evidence manifest.

The explicit cataloguer role discovers bounded source inventory and persists
catalogue generations without ticking the opener or importing votes. Its writer
coordination is confined to ingestion. The separate round-opener selects existing
ledger source contracts through numeric proposal ranges or finite `--all`, using
its stable source journal without capturing a cohort or pausing the cataloguer.
Vote import and historical attestation independently consume committed receipts.
The former bare `--automatic-source` invocation and `cohort` commands are retired.
Use the supported `run-demo.sh cataloguer` and `worker` commands in
[WORKERS.md](../demo/WORKERS.md); offline composition evidence does not establish
a live ledger journey.

Only runtime collector-produced READY proposal capabilities can enqueue executable
rows; public records/Capture payloads/deserialized status cannot manufacture Ready.
Journal resume requires collector revalidation before queued submission. Exact
credential CID/version/fingerprint/body evidence digest/full immutable pin/round ID
are persisted atomically (fsync file+directory, private permissions). States queued,
submission_uncertain,proven_open,completed,blocked. One active proposal blocks new
opening; automatic window120seconds. Ordering UTC/type/repo/number/numericID.

Before any send, uncertainty is durable. Lost ACK/crash never grants retry; receipt
plus linked action (bounded historical lookup when archived) proves opening. Local
journal loss can reconcile re-enqueued exact identity from on-ledger receipt. Missing
receipt after proven/completed is reset/dangling and blocks. Source revision/archive
blocks old CID, never silently upgrades. No API archives receipts or heads.

Ledger receipts/registration remain issuer assertions, not independent provenance.
No secret/body is journaled; pins contain only SHA/path/status metadata. Journal
schemas/digests/duplicates/bounds are failclosed. Operator must preserve journals.

Automatic collector capability supports proposals, checked VerifiedAmendment
pairs and milestones only when complete trigger-body/explicit commit evidence is
available. Historically unknown milestones remain blocked. Cross-PR relations are
issuer assertions with manifest commitments and both pins, not independent truth.

Original implementation note (superseded by continuation): capability was proposal-only. Milestone blocked/unresolved history
and unproven amendments do not become executable automatically. Verified amendments and milestone predecessor execution use explicit collector
capability paths and latest-head validation, never public ready JSON. The scheduler
has combined inventory entry points and the CLI automatically discovers credential
inventory with optional bounded attempts/interval arguments. EVERY collector batch,
including blocked/unresolved/incomplete, is retained atomically as immutable hashed
informational evidence, never executable admission. The queue can retain blocked categories
without upgrading them. No scheduler receipt/head archival is authorized.

Reads bound10000responses/20MB/15s; missing history blocks reconciliation. Explicit
production CLI is wired but no live runtime/network/stack validation was performed.

## Proposal opening routes

Both BALLOT and HISTORICAL routes require a qualifying proposal file change in the existing
paginated files evidence: an `added` or `modified` Markdown file (`.md`, case-insensitive)
anywhere under `proposals/` or `rfps/`, at any depth, whose basename contains no `template`
(case-insensitive). Modified amendments qualify. Renamed files never qualify, even with content
changes; removed and unchanged files do not. Copied and changed statuses do not establish the
explicitly required added or modified proposal text, so are excluded.
Matching uses exact top-level `proposals/` and `rfps/` prefixes, as used by the source repository.

Route selection happens before files collection. The shared gate therefore runs at the first
point where the existing files list is available, before either route can obtain a ready
opening capability and before submission. No additional GitHub request is made. Complete,
well-formed nonqualifying lists report `not_a_proposal_change` per source and in the summary;
incomplete pagination, fetch failures, malformed entries or missing status fail closed through
the existing incomplete-evidence mechanism, never as that exclusion. Catalogue ingestion still
keeps every PR. Milestones and rounds already open or executed on the ledger are untouched;
all other opening gates remain in force.

Opening and decision eligibility are separate. GitVote rounds open under
`ExternalAuthority`, but in this slice they are not yet imported or resolved: the ledger
refuses ballots, resolution and action execution on them, the vote importer ignores them
and the resolver logs and skips them. Before External resolution can be enabled, approval
execution must enforce durable subject-level effect deduplication independently of the
round identity, because one proposal can have several External rounds. The approved-parent
check does not provide that guard.

Each distinct trusted `## Vote created` opens its own `ExternalAuthority` round, whether
the vote is still active or already closed and whether the PR is open or merged. The result
of an earlier vote never blocks another. An amendment follows the same rules as any other
proposal; each of its rounds also records the relation to the original.

| Evidence | Round | Round id |
| --- | --- | --- |
| Trusted GitVote, active or closed, proposal | External, one per vote | `<repo>/pull/<n>/vote/<creation comment id>` |
| Trusted GitVote, active or closed, milestone with an approved parent | External, one per vote | `<repo>/issues/<n>/comments/<vote command comment id>/vote/<creation comment id>` |
| Vote already cancelled when discovered | none (`vote_cancelled`) | |
| MERGED proposal, GitVote absence proven | Attested (historical) | `<repo>/pull/<n>` |
| OPEN proposal without GitVote, or CLOSED unmerged without GitVote | none | |
| Milestone with a vote command and no GitVote interval | Ledger, unchanged | `<repo>/issues/<n>/comments/<vote command comment id>` |

The round's `closesAt` equals the source close time. It is empty while the vote is active,
because GitVote publishes no close date in advance and none is invented. Proposals still
need an assignee, including merged ones; only the historical route waives that. Active,
cancelled or incomplete GitVote evidence never falls back to the historical route.
Unknown, incomplete, contradictory, edited, spoofed, duplicate or wrong-subject
evidence stays WAIT, never ordinary fallback; a `## Vote cancelled` not posted by the
trusted bot is `untrusted_gitvote` WAIT, like a spoofed closure. An edited non-GitVote comment is
accepted only with its complete GraphQL `userContentEdits` history in which no
revision is a vote command or GitVote heading; the historical proof binds that edit
evidence. Edited bot comments and unavailable or incomplete history stay WAIT
(`edited_gitvote_comment`, `edited_vote_evidence`, `edit_history_unavailable`,
`edit_history_inconsistent`). A `reopened` event is tolerated only when it immediately
follows a `closed` event by `github-actions[bot]` (id 41898282) and both precede the
first trusted `## Vote created` (ballot) or the merge (historical); a human close, a
later reopen, an unpaired bot close, `comment_deleted` or an empty event kind stays
WAIT (`ambiguous_event_history`). The bot close must carry actor type `Bot`. The `closed` event
at the merge instant belongs to the merge, not to this rule; who merged is decided by
the existing historical decider rule (`decided_by_other`). GitVote evidence is ordered by time into intervals
of one `/vote`, one trusted creation within 5 minutes and at most one terminator: a
trusted `## Vote closed` or `## Vote cancelled`. Every interval except the last must be
complete, whatever its result. An incomplete earlier or overlapping interval, or an
unpaired command, stays WAIT.

All queued External rounds of one subject are submitted in the same opener run. A sibling
that is open, completed, uncertain or blocked never holds back another. Replay opens
nothing new, and an uncertain submission is reconciled from the ledger, never resent. If a
submission fails, the opener reports the failure and continues with eligible siblings.
The command is prepared, including the worker's role check, before uncertainty is persisted.
Preparation failures remain retryable; ambiguous submissions are never resent. A submission the
ledger definitely rejected returns to `queued` and is sent at most once per run, after its vote is
confirmed again. A round whose ledger evidence cannot be read or does not match is logged as
`ledger_evidence_unreadable`, keeps its state and is not sent; the other rounds continue. A failing native (not GitVote)
round still fails the run, but only after the queued GitVote rounds were handled.
A native round whose ledger read is unavailable stays `queued` and is not sent in that tick; a real
mismatch blocks it. A milestone whose head changed is retried at most three times, then blocked.
Rounds opened in the same tick never hide a failure or a pending retry. An uncertain native
round is reported once the queued GitVote rounds have been handled.
`round-opener` processes every selected source and then exits non-zero if any round was blocked,
uncertain or not sent, if evidence was unavailable, if an eligible round has an unusable pin or
identity, or if a source changed during the run. A native round of an earlier revision, an uncertain
one, or an existing ledger attempt never stops it from finding GitVotes; an unsent native round that
a GitVote replaced is retired. Cancelled, completed, waiting and ineligible sources do not fail the
run. FULL does not complete while a round is blocked, uncertain or not sent, or while a source could
not be read. INCREMENTAL logs `blocked_rounds`, `uncertain_rounds` and `unsent_rounds` every cycle. A collection miss leaves the vote
queued and logs `vote_not_confirmed_this_run`. Trusted cancellation terminates a queued,
never-dispatched vote; a possibly dispatched vote still needs reconciliation. Cancellation
or closure after opening does not change the ledger round. A still `queued`
native `/pull/<n>` row for a proposal that has GitVotes is blocked before submission as
`superseded_round_identity: later round <id>`. An amendment whose original has several
GitVote rounds links to the earliest receipt that matches the verified original pin. Submission and reconciliation use that committed receipt. `amendmentEntry` evidence keeps the
`/pull/<n>` subject and does not bind a round. Pagination must actually terminate;
`per_page=100` is not completeness evidence. The capability pins and revalidates the
source head and proposal/events/comments capture. Historical decisions have no calendar
cutoff; this does not change opening routes, authority lifetimes or future-evidence checks.
Existing rounds and milestone issue semantics are unchanged. Historical opening
adds no ballots or voting rights; persisted historical-only origins cannot downgrade.

## Historical opening configuration (demo provisioning)

Historical opening and replay are explicit opt-ins. Successful
`up --historical-decider` validates provisioning JSON, derives the actual party,
credential, authorization CID and delegate, and sets both enable switches to `true`.
Without that flag or the validated standalone handoff, ordinary mode leaves them
disabled. Compose passes opening identity only to round-opener and historical-attestor;
authorization CID/delegate reach only historical-attestor. Cataloguer, capture,
vote-importer, reviewer, resolver and executor receive no historical authority. A deployment that enables opening without supplying the decider party and
credential fails closed with a reason rather than defaulting to an identity nobody chose,
and the obsolete `BABYCDF_HISTORICAL_CUTOFF` setting is explicitly rejected.
Revised authority requires fresh bootstrap; old deployed contracts retain the old bound and
need a separately authorized transition. See [MIGRATION.md](../MIGRATION.md).

`./run-demo.sh up --historical-decider` provisions the synthetic decider during
operator-owned startup and exports identifiers from its validated output. Offline
validation exercises provisioning against the simulated script ledger only. That provisioning grants
attestation authority only: the party is disjoint from the opener and the electorate and
holds no voting right, so opening a historical round cannot introduce one. The authorized
delegate is the opener, matching what the service transport actually accepts:
`actAs=[opener]` with an EMPTY `readAs` and nothing else (`ServiceLedgerRpc.submit`). A
distinct delegate party is refused with a reason rather than emulated.

The flagged startup provisions authority but runs no source workers. Later
standalone workers validate the structured historical-decider state against
bootstrap state and load only their role's identifiers. No parent-shell export
handoff is required. Do not source an environment artifact or evaluate generated
shell text. When `BABYCDF_HISTORICAL_PROPOSALS` is absent, candidates come from the
catalogue and the existing complete-capture classifier decides eligibility. An explicitly
blank value selects nothing. A supplied comma-separated list restricts candidates;
malformed or duplicate entries fail closed. No manually curated list is required.

Finite opening reads existing ledger sources without checkpoint queries or intake
coordination. Proposal batches select numeric PR ranges, not eligible counts;
`--all` observes one finite membership set. Consumers need committed open round
receipts, not a completed current catalogue or an operator cohort.

```sh
./run-demo.sh worker round-opener proposals --batch 1 --size 50
./run-demo.sh worker historical-attestor watch
./run-demo.sh worker vote-importer start
```

Standalone historical workers validate structured provisioning state against the
bootstrap artifact. Retry opening through the stable source journal; ledger lineage
selects a deterministic successor only after a retryable closure. Existing bindings and attestations
are reconciled, never blindly resubmitted. Historical intents block teardown
until authoritative completion is durably reconciled. These commands do not
run FULL automatically or authorize a live rollout.

A completely captured closed, unmerged source with no assignment or voting history and
no existing ledger round/decision is recorded as catalogue-only `closed without vote`.
The keyed catalogue annotation is separate from `SourceClosed` and creates no round,
ballot, rejection, or grant approval. Incomplete history remains pending with a reason;
historical decisions and trusted completed GitVote evidence take precedence. A `vote`
label (including removal), edited/deleted comments, or unknown comment timestamps keep
the source pending. Administrative proof hashes the catalogue fingerprint and relevant
closure/history semantics, not unrelated mutable response metadata; restart reuses the
matching authoritative annotation. Changed relevant history is reclassified before any
write and never overwrites an earlier voting decision.

A historical round records a public Foundation outcome replayed and attested by synthetic
demo parties. It is not a vote, and no ballot is issued or cast for it.
