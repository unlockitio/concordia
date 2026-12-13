# S3 durable source opener

## S5 two independent opener actions (Java wired; live acceptance pending)

Production composition is entered through explicit worker roles. Catalogue
lifecycles use `Intake --worker-role cataloguer --integrated-demo ...` or the
corresponding `--automatic-source` configuration. Fixed-scope consumers use
`Intake --worker-role round-opener --cohort ...`,
`Intake --worker-role vote-importer --cohort ...`, or
`Intake --worker-role historical-attestor --cohort ...`. Bare
`Intake --integrated-demo` and `Intake --automatic-source` are retired bundled
entrypoints and are rejected. Each role constructs only its permitted action;
the shared party/user provides application capability guards, not separate
ledger ACL isolation. See [operator commands and migration](../demo/WORKERS.md).

`IntakeActions` runs the opener's two actions in one bounded sequential cycle and
isolates each failure. Action 1 is the existing catalogue/open path and is
independent of delegation: missing, expired or invalid credentials never gate
cataloguing or topic opening, and the composition still returns a working Action 1
whose vote action reports the reason. Action 2 (`DelegatedVoteScanner`) scans
EXISTING OPEN topics discovered from the ledger and registers missing delegated
votes from real per-round evidence captured by `DelegatedVoteEvidence`, which
reuses the existing `SourceEvidenceCollector` capture path and the existing GitVote
closure-table parser. Neither action can starve the other, and one failing topic
cannot starve the rest. No Daml, DAR or packaging change accompanies this slice;
no threading framework is introduced. Stage 8 Brani/KB alignment remains a separate
pending obligation.

Configuration is validated against the ACTUAL pinned governor electorate before the
vote service is constructed: `IntakeComposition.validateAgainstLedger` reads the
pinned governor, checks its opener and signatories, and requires the configured
mapping to equal its permanent plus alternate parties. A mapping that does not
match the ledger, or a configured governor pin that differs from the running
governor, never reaches a cast path and withholds Action 2 only.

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
catalogue generations without ticking the opener or importing votes. Capture
pins an immutable cohort; the separate round-opener consumes that cohort and
its own durable journal. Vote import and historical attestation are separate
role invocations, not automatic side effects of catalogue discovery. The former
bare `--automatic-source` invocation is retired. Use the supported
`run-demo.sh cataloguer`, `cohort` and `worker` commands in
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

## Historical opening configuration (demo provisioning)

Historical opening and replay are explicit opt-ins. Successful
`up --historical-decider` validates provisioning JSON, derives the actual party,
credential, authorization CID and delegate, and sets both enable switches to `true`.
Without that flag or the validated standalone handoff, ordinary mode leaves them
disabled. Compose passes opening identity only to round-opener and historical-attestor;
authorization CID/delegate reach only historical-attestor. Cataloguer, capture,
vote-importer, reviewer, resolver and executor receive no historical authority. A deployment that enables opening without supplying the decider party and
credential fails closed with a reason rather than defaulting to an identity nobody chose,
and a malformed cutoff or one later than the approved boundary is refused.

`./run-demo.sh up --historical-decider` provisions the synthetic decider during
operator-owned startup and exports identifiers from its validated output. Offline
validation exercises provisioning against the simulated script ledger only. That provisioning grants
attestation authority only: the party is disjoint from the opener and the electorate and
holds no voting right, so opening a historical round cannot introduce one. The authorized
delegate is the opener, matching what the service transport actually accepts:
`actAs=[opener]` with an EMPTY `readAs` and nothing else (`ServiceLedgerRpc.submit`). A
distinct delegate party is refused with a reason rather than emulated.

The flagged startup enables both opening and replay in its own child process;
those exports do not persist in the caller's shell. Before a later standalone
worker command, follow the JSON-validated identifier exports in
[WORKERS.md](../demo/WORKERS.md#explicit-historical-handoff-for-a-later-shell-command).
Do not source an environment artifact or evaluate generated shell text. When `BABYCDF_HISTORICAL_PROPOSALS` is absent, candidates come from the
catalogue and the existing complete-capture classifier decides eligibility. An explicitly
blank value selects nothing. A supplied comma-separated list restricts candidates;
malformed or duplicate entries fail closed. No manually curated list is required.

Consumers require a completed catalogue generation from optional FULL or the
initial INCREMENTAL bootstrap; FULL is not mandatory and a partial sweep returns
WAIT. Use the one-based public commands, not raw internal environment indexes:

```sh
./run-demo.sh cohort capture proposals 1
./run-demo.sh cohort status proposals 1
./run-demo.sh worker round-opener proposals 1
./run-demo.sh worker historical-attestor proposals 1
./run-demo.sh batch proposals 2 --size 1
```

The standalone historical commands require the validated parent-shell handoff
linked above. Capture and consumers retain the same immutable cohort identity.
Advance manual batch indexes sequentially with the same fixed size and persisted
generation seed, including skipped sources; retry interrupted work using the
same identity. Internal zero-based cohort indexes are not an operator interface.
Existing exact bindings and attestations are reconciled rather than blindly
resubmitted. These instructions neither run FULL automatically nor authorize a
live rollout.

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
