# Java Intake: steps 3/4, packaging and inventory narration; live acceptance pending

## Startup lifecycles

After bootstrap, synthetic delegation setup and publication, `up` runs Intake FULL
once with live discovery. FULL collects evidence once per source and drains all
queued openings without recollection, logging `[Intake] opening N/total`.
Only newly proven-open rounds count as opened; blocked or uncertain openings
prevent checkpoint completion. FULL never votes; it exits zero only after completing
the drain and writing its ledger-bound `full-catalogue-v1.receipt`.
INCREMENTAL reports `collected=N unchanged_skipped=M`. Durable per-source
catalogue `updated_at` watermarks skip unchanged settled rounds (`proven_open`,
`completed`), blocked rounds and skipped sources. Rounds waiting to open are
always revalidated: `queued` and `submission_uncertain` sources are never skipped,
and the fresh collector-capability guard and proof-only uncertainty handling remain.
A watermark advances only after a complete collection: any gap, partial, deadline,
rate-limit or head-changed capture leaves the previous watermark, so the next cycle
collects again. The amendment manifest's SHA-256 (or `none`) is recorded durably;
a changed digest recollects every proposal. Proposal numbers referenced by a non-empty manifest, original and amending,
are always collected so its pin dependencies remain complete; only those numbers
receive amendment-comment lookups, and an empty manifest needs no such lookups.
INCREMENTAL still runs the catalogue list sweep every cycle (about 35 list pages);
zero requests in evidence-skip reports means zero evidence requests, not zero
catalogue requests. The evidence cache is bounded to 16,000 entries and 64 MiB,
including metadata and fixed per-entry overhead.
Refresh gating uses round-id watermarks, not subject-number watermarks. Rounds
without a verdict are never skipped. Gated rounds that have an observation use
`maxAge = min(3600000, INTAKE_POLL_MILLIS + max(1,N) * 130000)` milliseconds and
refresh after `max(65000, min(maxAge/2, maxAge-sourceInterval-130000))`.
The 130 s reserve covers the collector's 10 s issue and 60 s comments/events
budgets. If the remaining margin is below the 65 s floor, refresh every cycle;
a successful read is still required and a slow or unavailable cycle may expire.
Refreshes run oldest first, at most ten per cycle, and never while pacing is active;
deferred refreshes are logged as `verdict_refresh_deferred`. Refreshes are
conditional ETag requests through the shared cache, never uncached rereads, and
never synthesize an observation. Old journals without watermarks collect once. FULL deliberately recollects even
when watermarks exist. Delegated vote scanning has separate durable watermarks;
a new comment changes catalogue `updated_at` and triggers fresh vote collection.
Absence remains absence and unmapped voters remain unmapped.
Successful evidence responses with fewer than 200 remaining requests pause new
requests until the reset, with concise pacing start/end logs. Reset waits are
bounded to 24 hours; invalid or excessive reset evidence suspends requests.
Existing HTTP 403/429 backoff remains unchanged. Pacing waits do not consume the
evidence page deadline, but a first FULL can exceed the startup wall-time bound.
Failure stops `up`. Resolver and Executor then start; bounded health readiness
requires their first successful cycle, even with no rounds, before the remaining
agents start. Reviewer and Intake INCREMENTAL then start together, side by side;
INCREMENTAL never waits for a review pass.
INCREMENTAL requires the completed FULL checkpoint and continuously catalogues
and registers authorized delegated votes. Both use the same image, Intake journal
and dedicated user, with `/state/delegated-identities.json` and
`/state/delegated-governor` mounted read-only. Discovery remains live.

There is no per-round review gate. Resolver may resolve before Reviewer sees a
round; Reviewer only reviews rounds without a conclusive ledger decision.
Startup fails closed on FULL failure or bounded service-readiness failure.
No live acceptance has been performed.

## Milestones open only after their parent proposal is approved

A milestone round opens only when the demo ledger holds an `ApprovedGrantProposal`
for that milestone's parent proposal, meaning an approval the Executor created from
a resolved affirmative round. A merged, approved or closed pull request on GitHub is
never an approval here and is never consulted. The parent is the proposal number the
milestone's own catalogue credential records as `parentPR`, and the match is exact on
that number: an approval for any other proposal does not unlock the milestone.

The parent state comes from the ledger alone, in four bounded reads, and decides the
outcome for every lifecycle, FULL and INCREMENTAL alike:

- `APPROVED`, an `ApprovedGrantProposal` for the parent exists: the milestone proceeds
  exactly as before.
- `PENDING`, a parent round is open with no resolution yet, or resolved affirmatively
  but not yet executed: retryable skip, counted as `parent_pending`.
- `REJECTED`, a parent round exists but resolved no, lapsed or undecided: permanent
  skip, counted as `parent_rejected`.
- `ABSENT`, no parent round exists, or the credential records no parent: retryable
  skip, counted as `parent_absent`.

The gate runs before any milestone evidence collection, so a milestone whose parent is
not approved costs **zero GitHub requests**. The parent number is already in the
catalogue credential, so no issue body is fetched to learn it. A gated milestone
creates no queue row and no row becomes terminal on a retryable skip.

Approval happens on the ledger, not on GitHub, so a milestone's GitHub `updated_at`
does not change when its parent is approved. A `PENDING` or `ABSENT` milestone
therefore keeps its previous collection watermark: advancing it would mark the source
unchanged forever and it would never be reconsidered. INCREMENTAL re-evaluates those
milestones every cycle, which costs the bounded ledger reads but no GitHub request,
and collects evidence only once the parent becomes `APPROVED`. A `REJECTED` parent is
permanent, so that watermark may advance and the source stops being re-read.

The catalogue summary carries `parent_pending`, `parent_absent` and `parent_rejected`
counts. Per-milestone logging stays change-only; there is no line per milestone per
cycle.

An approved amendment does **not** unlock milestones of a rejected original. An
amendment is its own proposal: `ProposeAmendment` requires the amendment's source
credential to carry the amending number, so the resulting `ApprovedGrantProposal`
records the amendment's number, not the original's. Nothing follows
`AmendmentRelation.originalNumber` to produce or match an approval for the original.
A milestone whose `parentPR` is the rejected original therefore stays skipped; to
unlock it the original itself must be approved, or the milestone must record the
amendment as its parent.

A parent that is approved and later loses its champion is a known edge case and is
**not handled**: once the approval exists on the ledger, its milestones stay eligible.
Revisiting an already-granted approval is follow-up work, not current behaviour.

The state is read from four separate bounded ledger calls, not one snapshot, so the
ledger can advance mid-scan. The calls therefore run in lifecycle order, receipts
first and approvals last, which is why concurrent progress can only make a parent
look further along and never terminal: each transition is a single atomic choice, and
an `ApprovedGrantProposal` is never archived. `REJECTED` needs positive evidence, a
Grant receipt seen before the later calls with no proposal, no affirmative execution
and no approval found after it; a parent with no receipt yet is `ABSENT`, which is
retried. An `ApprovedGrantProposal` whose own subject disagrees with its snapshot is
never treated as approval: that parent is held `ABSENT` with a one-line diagnostic,
and the cycle continues for every other milestone.

## Separate resolution and execution services

Intake keeps its existing opening and delegated-cast actions. Resolver and Executor
run independently in separate containers, with dedicated opener users and journal
volumes. Credential validity is checked at cast time by the protocol; Resolver does
not require still-live voting rights at resolution. It counts exactly five distinct
primary ballots and resolves at three YES votes or after closesAt, without early
rejection. A BlockedPin decision creates no executable approval.

Resolver handles the Architecture rules round as well as source-backed Grant/Milestone
rounds. Executor independently discovers their active affirmative executions and
checks the actual ResolveAgenda result and creation history before executing the
returned CID. Rules execution updates EffectiveRule and RuleRegistry to v2. It never allocates a coupon. Both services persist exact command
intent before RPC and refuse to retransmit an existing intent, including after the
deduplication window. Missing contracts alone are not success evidence. Missing or
pruned exercise history stays blocked. Process restarts preserve separate journals.

Manual steps 2/3/4 cast votes only while Resolver and Executor remain running.
The existing manual cast locks and uncertainty markers still prevent unsafe
concurrent casts or retries. Step 5 queries the Executor-created milestone approval
for this run and the selected round; it never substitutes an unrelated approval.
Shutdown checks all writer journals before volume deletion. No live acceptance is claimed. Rebuild
DARs and images for migration; active old-protocol rounds are incompatible.

## Discovery inventory (advisory client report, not ledger evidence)

Compose and Java default to `INTAKE_DISCOVERY_MODE=live`: token-authenticated read-only
GitHub pages (explicit `INTAKE_GITHUB_TOKEN_FILE` required; see [token setup](GITHUB-TOKEN.md)) are committed through `SourceCatalogueLedger` by a separate bounded
source worker while agenda polling continues. Source attempts default to 30000 ms;
`INTAKE_SOURCE_INTERVAL_MILLIS` accepts 30000..3600000. Each tick fetches at most
one page/batch, with five-second HTTP deadlines and durable ledger checkpoints.
Only the explicit file-backed GitHub credential is used; ambient `GITHUB_TOKEN`,
LLM keys and anonymous fallback are never used by Intake. No synthetic fallback is permitted.
HTTP 401 suspends source requests until the credential is replaced and Intake is deliberately restarted;
existing 403/429 retry evidence and checkpoint rules remain unchanged.

Only explicit `INTAKE_DISCOVERY_MODE=fixture` runs the synthetic startup inventory
with a fixed 2026-01-01 timestamp; it starts no source worker and does not create
SourceItems. This is offline test data, NOT a fresh GitHub observation. Neither
mode supplies governance authority. Observations are not atomic snapshots, and
only issues matching the milestone-title convention are milestone candidates;
PR mirrors and ordinary issues are excluded. See `../java/SOURCE-RUNTIME.md` for
exact batch bounds and unresolved live-acceptance limits.

Only explicit fixture mode prints the synthetic bounded report and atomically
publishes `discovery-inventory.txt` inside the agenda journal. Live mode does not
publish this artifact: it records candidate observations as ledger SourceItems
and checkpoint batches through the source worker. Steps 3/4 query active SourceItems
as opener before opening their own curated agenda, reporting active contracts,
distinct (opener, repository, number) keys and SourceProposal/SourceMilestone counts.
Only opener visibility is claimed. Zero is valid at startup; sync completeness is
unknown, and no sweep completion is awaited. Recent Intake logs remain separately
labeled client reports, not ledger-derived counts. These persisted observations
carry observed/updated provenance, not a complete or verified GitHub snapshot. Neither inventory nor catalogue observations confer governance authority.
Counts must be computed from their stated evidence; no hundreds are invented.
**Historical bridge description, not current steps 3/4.** The following pinned
subject and IntakeRequest paragraphs describe the retired curated demonstration
bridge. Current manual steps select existing eligible source rounds without fixed
subject numbers and cast votes only; Resolver and Executor own the outcome.

That retired bridge selected exactly two curated demonstration subjects
independently of the inventory, and each step created only its own request. Current
intake opens a round for every eligible catalogued source, and the Reviewer follows
every opened round. The pinned grant-byte check is separate; milestone selection
remains illustrative/unverified.


Java initiates the real ledger submission as opener by exercising consuming
`IntakeRequest.OpenAgenda`. Daml fetches the supplied governor, checks its opener,
selects exactly the pinned Grant or illustrative Milestone, computes `closesAt`
from transaction `getTime + windowSeconds`, and exercises ProposeAgenda. Consuming
the request and creating the proposal/action are atomic. No testing TimeService,
host clock, separate Archive command, expanded validAgenda, votes or LLM calls.

Request fields remain opener, runId, deterministic `runId:sourceKey` roundId,
sourceKey (`proposal-184` or `milestone-540`), windowSeconds (1..86400), baseVersion.
Create one request per current step, never both upfront. Accepted round IDs are
`runId:sourceKey`, or `runId:grant` only for proposal-184 and
`runId:illustrative-milestone` only for milestone-540; cross-source suffixes fail. Java verifies grant bytes
through IntakePlan before submission. Milestone evidence stays CURATED_UNVERIFIED.
The bridge itself does not claim byte verification: only the configured Java
Intake path performs it; the opener already has direct ProposeAgenda authority.

## Explicit local invocation

Provision separate `readback-intake` actAs-opener rights, supply exact deployed
package IDs and governor CID, and an existing writable canonical journal directory
(no symlink path components, including macOS `/var` alias; use `/private/...`).
Bootstrap already provisions the dedicated `babycdf-agent-intake` user. Runtime
`up` now publishes separate demo-package metadata and starts the Intake service
after bootstrap/publication alongside Advisory and Reviewer. Reader readback keeps
exactly five fields; `intake-demo-package` supplies only the demo package ID.
The container uses the existing unprivileged UID 65532, read-only root, dropped
capabilities, no-new-privileges, tmpfs and 512 MiB limit. Its named journal volume
is initialized from an image-owned 0700 directory. No automatic restart or retry
budget reset is configured. `down --volumes` removes this dedicated project volume;
normal process restarts preserve it. `up` refuses an existing named journal before
starting a fresh ledger and tells the operator to use dedicated demo down first.
The compose helper pins project `babycdf-live`, ignoring ambient project overrides.
Steps 3/4 check that Intake is running before writing attempt markers or creating
requests. Running is not health/readiness proof; participant acceptance remains pending. No host journal deletion is performed.

```
INTAKE_DISCOVERY_MODE=fixture mvn -o exec:java -Dbabycdf.mainClass=org.concordia.babycdf.Intake \
  -Dexec.args="--offline-fixture GRANT_FILE PORT OPENER IMPL_PACKAGE DEMO_PACKAGE GOVERNOR_CID readback-intake JOURNAL_DIRECTORY"
```

**`--offline-fixture` pins only the curated grant bytes; it does not select
source-discovery mode.** The explicit environment assignment above disables live
source discovery, but agenda processing still reads/writes the loopback sandbox.
Without that assignment, live discovery is the default and can create ledger
SourceItems, checkpoint contracts and the private `/journal/sources` journal.
This is not a no-ledger dry run.

This executes one poll against the loopback sandbox. For bounded service polling,
append `--poll ATTEMPTS INTERVAL_MILLIS` (1..86400 attempts, 1..60000 ms).
Repeated unchanged statuses are suppressed. Any submission/read error exits the
polling run; it never automatically enables rejected-command retry. Explicit
`--retry-rejected` is a separate one-shot mode and cannot be combined with polling. Fixture mode is explicit;
there is no network content fallback. Package changes require rebuilt/uploaded
DARs before use. The read-only reviewer identity is never a write gateway.

## Callable delegated-vote adapter preparation

The callable Java adapter is now wired to Action 2 through `DelegatedVoteScanner`, which the production `IntakeComposition` seam constructs for both supported entry points. Its caller supplies an immutable `DelegatedIdentityConfig` whose mapping is validated against the actual pinned governor electorate before the service is constructed. Its caller supplies an immutable `DelegatedIdentityConfig` with an externally configured expected governor contract ID; the mapping digest intentionally retains its existing hash format and does not prove governor origin. Every read checks the grant and all seven credentials against that separate pin, exact mapping, digest, delegate and validity interval.

BabyCDF defaults to submitting as its opener. A different configured delegate submits only as itself and requires explicitly granted opener `readAs` visibility. The RPC implementation must use the delegate and supplied authorized read scope for its authenticated ACS query; the adapter neither grants rights nor impersonates the opener. Missing visibility fails closed. `Rpc.now()` must supply a trusted ledger-time observation, not an unchecked host clock. Daml independently checks `getTime` within each cast transaction. `DelegatedVoteRpc` is the production implementation: it prefers synchronizer record time from an offset checkpoint, then the static time service where exposed, and otherwise reports an explicit `HOST_PREFLIGHT` observation that is not claimed to be ledger time.

Matching durable ballot/evidence state is reused across passes and service restarts without a run ID. Evidence is not removed with authority expiry or closure. The process-local uncertainty latch prevents blind retries within one service instance. Durable recovery of uncertain submissions across restarts is now implemented: `DelegatedVoteJournal` persists exact command bytes before transmission under a command identity scoped to authorization, round, ballot owner, choice and evidence, and a recorded intent without a matching durable receipt stays uncertain after restart instead of resubmitting.

## Delegated GitHub vote intake: independent opener actions (Java wired; live acceptance pending)

This revised user-authorized specification supersedes the published run-scoped Stage-1 proposal where inconsistent. The Java path below is now **implemented, wired into both supported Intake entry points, and unit-tested against a loopback transport**: `IntakeComposition` (invoked by `--integrated-demo` and `--automatic-source`), `IntakeActions`, `DelegatedVoteScanner`, `DelegatedVoteTopics`, `DelegatedVoteEvidence`, `DelegatedVoteCommand`, `DelegatedVoteJournal`, `DelegatedVoteRpc` and `DelegatedIdentityFile`. No Daml, DAR or packaging change accompanies it, and no live run has been performed: participant acceptance and full-flow integration remain pending, and Stage 8 Brani/KB alignment is a separate pending obligation before feature acceptance. See `../java/SOURCE-OPENER.md` for the exact wiring and its stated limits.

**Action 1: catalogue and open.** The opener discovers and ingests proposals and milestones and opens eligible vote topics under existing conditions. This action is independent of delegation: missing collective consent or expired credentials must not gate cataloguing or topic opening. No fixed or curated list limits needed discovery; pinned `proposal-184`, `milestone-540` and demo subject blobs describe the existing static demo only.

**Action 2: register delegated votes.** The same opener microservice independently scans EXISTING OPEN topics and each open round's actual GitHub vote evidence. With valid delegation it casts missing delegated ledger votes and records evidence. Closed topics receive no casts. The submitter acts only as itself (the BabyCDF opener); stakeholders only self-accept delegation through their own propose/accept flow and do not run Intake or cast these ledger submissions.

**Authority before every cast.** Each stakeholder/delegate-signed individual credential is presented to the authorized choice; an all-seven-stakeholder-plus-opener-signed collective validates all seven credentials (five primary and two alternate). All bindings must agree on scope, configuration digest and explicitly authorized delegate. The represented caster is fixed to the credential stakeholder, preserving `caster == owner`, eligibility and ballot matching. A generic choice can authorize another delegate only if both credential and collective explicitly bind it; the BabyCDF example uses only the opener. No stakeholder key impersonation is permitted. Seven-party consent grants no extra ordinary ballot votes.

**Persistent validity.** The ledger transaction checks configured expiry and validity of the collective and all seven credentials before casting. Missing or invalid authority blocks delegated registration only. No duration default or renewal workflow is prescribed. Delegation persists across passes and restarts until expiry or archival; neither a new Intake run ID, seven new consents per run nor end-of-run authorization deletion is required. Intake run identity is not vote identity and is distinct from `AgendaExecution`. No acceptance withdrawal is designed.

**Reconciliation and idempotency.** Identify a delegated vote by round, ballot owner, actual choice and source evidence, not Intake run ID. Read ledger vote and evidence state: skip an existing matching vote with matching evidence; atomically cast a missing vote and record its evidence; report conflicts without overwriting. After an uncertain submission, read and reconcile authoritative ledger state before any retry, never blindly resubmit. Existing duplicates are reported, not automatically archived; this proposal invents no reset policy.

### Offline synthetic-round eligibility

The catalogue stores source observations and checkpoints, not GitVote participant state; absent delegated receipts alone do not prove absence of GitHub votes. Intake therefore records a small `babycdf-no-vote-verdict/v1` observation in its existing journal while the complete captured comments are available. It binds round ID, repository/subject, capture SHA-256, correlated source comment ID and `observedAt`. Only a complete, uniquely correlated pending GitVote observation produces it. No delegation, vote or receipt is invented, and delegated registration retains its existing fail-closed parser.

Each capture first invalidates the prior observation; invalidation failure remains fatal. The correlated `Vote created` comment must contain an integral `reactions.total_count` equal to zero: GitVote ballots are reactions on this comment, so a pending result's literal zero tally is not sufficient. Missing, malformed or nonzero reaction counts produce no verdict. Observation time is stamped after capture and truncated to milliseconds. A verdict-record IOException is reported but does not stop real delegated registration; invalidation has already removed prior eligibility.

Updates use the existing journal durability primitive followed by atomic replacement. The supported demo runner reads the named journal volume using read-only `compose exec` as the service user, without a host bind mount. The maximum-age default is the polling interval plus 130 seconds per visible candidate round (SourceEvidenceCollector.object uses Duration.ofSeconds(10); array uses Duration.ofSeconds(60), and voteCapture calls issue, comments and events sequentially), capped at one hour, accounting for bounded sequential captures rather than just the sleep interval. After locking, selection must see the exact same verdict identity and original observation time, not a renewed freshness window. A healthy concurrent rewrite may refuse selection before a marker exists; retry the explicit step command. Refusal-rate measurement belongs to live acceptance. Missing, stale, future, changed or uncertain verdicts are ineligible. The residual window covers only votes cast between capture and selection. Direct Daml scripts do not consume the verdict. Shutdown stops Intake without deleting storage, verifies all reported Intake containers are exited/dead, then uses the isolated reader before permitting volume deletion. Intake alone mounts the journal writable and has restart disabled. Stop failure or uncertain/running status refuses with storage retained. An intent written at the stop boundary is therefore included in the check. Concurrent external volume writers or operator restarts are unsupported. Refusal may leave Intake stopped; an operator may explicitly restart it through the existing startup/reconciliation procedure with the same preserved journal, without bypassing the check. A stopped Intake uses `compose/journal-reader.yaml` with its existing image ID, UID 65532, a read-only external `babycdf-live_intake-journal` volume and `network_mode: none`; there is no Canton dependency or shared namespace and no application entrypoint. A missing volume/image refuses rather than creating storage. The real check propagates directory-listing errors before inspecting bounded regular non-symlink intent and receipt files; unreadable is never empty. Recovery is read-only ledger reconciliation against the exact intent identity; once Intake durably records the matching authoritative receipt, the operator explicitly retries `./run-demo.sh down`. Never delete an intent merely because an active vote is absent. If the result remains uncertain, retain the volume and escalate rather than override the guard. No new Daml template or GitHub call from the demo is introduced. Delegated quorum auto-resolution remains a separate follow-up.

## Durable vote evidence (Daml atomic path unchanged; Java wired, live acceptance pending)

The atomic vote-plus-evidence recording is the existing Daml `RecordDelegatedVote`
path and is unchanged by this slice. The Java service now records and reconciles
against it durably; no live run is claimed.

Each recorded vote carries durable, verifiable GitHub evidence: the GitHub URL or comment reference, or the Git vote ID, plus the SHA where a SHA applies to that subject. That evidence is **verifiable after the fact**, not a transient in-memory detail of the run that produced it.

**Evidence outlives authority.** Recorded vote evidence survives round closure, configured expiry, archival and authorization deletion. Loss of casting authority does not remove or invalidate evidence already recorded. No per-run cleanup or withdrawal record is required. Evidence and a missing delegated vote must be recorded atomically, with durable GitHub URL/comment reference or GitVote ID and SHA where applicable.

**Absence.** A GitHub non-voter is **absent**. No abstention record is created for it, and absence is never upgraded into an abstention to make a tally look complete.

**Fail-closed registration.** For each open round, require exactly one actual GitHub vote for each **participating** handle; anything else is invalid and registers nothing for that round. Handles that did not vote remain absent. Where GitHub votes exist, use only delegated registration, never synthetic or fallback votes if authority or evidence fails. Where no GitHub votes exist, existing logic is unchanged. Configuration is replaceable, with seven distinct parties in the electorate and seven case-insensitively distinct handles; no hardcoded mapping. The collective and all credentials bind its digest consistently.

## Journal states and bounded recovery

Before RPC, exact protobuf command bytes are exclusively persisted to
`COMMAND.intent`, POSIX 0600, file force then parent-directory fsync. Any persistence
failure is PreTransmission: no submission RPC occurred. Partial markers remain
blocked. Preserve the same journal across restarts and run only one participant
configuration against it. No file is deleted or overwritten by recovery.

A successful response still requires matching active proposal/action proof.
A crash after receiving rejection but before durably recording `.rejected` is
still uncertain: obtain participant-admin completion evidence; do not reconstruct
that file by hand or bypass the marker. Timeout, DEADLINE_EXCEEDED, UNAVAILABLE, INTERNAL, ABORTED, UNKNOWN, duplicate or
other unclassified RPC errors remain uncertain. An existing intent without a
recorded definite rejection blocks replay, including after restart/dedup expiry.
Consumed proposals require historical reconciliation, not inference from absence.

PERMISSION_DENIED, UNAUTHENTICATED, INVALID_ARGUMENT and NOT_FOUND responses are
recorded durably as `COMMAND.rejected`. They are rejections, not success. After
correcting the cause and stopping other runners, the operator may explicitly add
`--retry-rejected` to the same invocation. This is authorization for ONE bounded
retry, not automatic recovery. The adapter requires identical protobuf bytes,
recorded definite rejection and absent matching proof; it creates exclusive
`COMMAND-retry.intent` before RPC. Original command ID and payload stay unchanged.
A second explicit retry, changed payload, missing rejection or uncertain outcome
is refused. A retry rejected again is recorded separately but cannot be replayed.

For uncertain or exhausted recovery: stop runners, preserve all journal files,
record participant/user/actAs/command/request identity, obtain participant completion
and update history (including consumed proposals and request archive). Matching
success means completed, never replay. Missing/pruned history remains UNKNOWN.
Escalate with evidence for a separately reviewed recovery; never remove markers,
change command IDs or create another run just to bypass uncertainty.

## Historical bridge integration notes (superseded)

This section records the earlier two-curated-topic request bridge, not current
startup or manual selection. The startup lifecycles and service ownership above
supersede its runtime instructions. Do not follow its fixed-subject instructions.

Clock compatibility is resolved by the ledger-native bridge; no optional testing
clock service is needed. Main steps 3/4 now create one request and wait at most
120 one-second polls for a unique matching opener-signed proposal/action, using its
ledger-derived closesAt before existing voting. Legacy round IDs `runId:grant`
and `runId:illustrative-milestone` remain accepted alongside source-key IDs; no
arbitrary suffix is accepted. The unpinned milestone negative test still directly
exercises ProposeAgenda, but successful proposals have no script fallback.
The narration guard v7 explicitly records this intentional executable change.

Container packaging, automatic service startup and persistent journal mounting
are implemented. Runtime up starts the Java bounded poll before steps 3/4;
without a healthy poll they fail closed after the bounded wait. The default poll
budget is 86400 one-second iterations (roughly one day plus cycle durations);
expiration is explicit process exit, not an automatic restart. Real-participant E2E remains pending; existing two-topic selection
and reviewed LLM wiring are unchanged. Timeout leaves the pending request visible and deliberately
blocks another request; do not manually archive requests or delete intent markers
to retry. Stop runners and reconcile ledger/journal evidence. If the operator
chooses to abandon that sandbox run, choose a reviewed whole-network reset/rebootstrap procedure before starting a
new run; this slice implements no automatic reset or journal cleanup. Do not
substitute manual marker deletion. The same applies if a consumed request has a
mismatched active proposal/action or the matched proposal is too near closing. No full demo integration claim is made.
Bootstrap input defaults to 60 seconds. Although the bootstrap authority accepts
5–300 seconds, steps 3/4 require at least 15; configure that before bootstrap.
The main request helper requires a window of at least 15 seconds and rejects a
matching proposal with less than 10 seconds remaining before ballot issuance.
This is a fail-closed minimum, not a promise that network voting always finishes.
Ledger evidence proves matching opener-signed contracts, not which external
client submitted them. Do not commit/land until packaging and full-flow review complete. Optional tests remain
independent and unchanged; main still ends at step 5.


## Ledger source catalogue (Java ingestion wired; live acceptance pending)

`SourceItem` records `SourceProposal` (GitHub PR) or `SourceMilestone` (candidate
issue), actual title/body, source URL, open/closed state, update/observation times,
optional parent PR and explicit relationship evidence. The unified key is
(opener, repository, number), deliberately excluding kind because GitHub shares
its issue/PR number namespace. Kind and number cannot change on revision.
Only `canton-foundation/canton-dev-fund` is accepted. Payloads and batches are
bounded. Opener is the sole signatory, observer and choice controller; there is
no membership claim or governor dependency.

`SourceItem.ReviseSourceItem` requires changed ledger-derived content digest,
nondecreasing observed/update times, and increments version with previousDigest.
An older content digest replay after a newer revision is not an unchanged-content
no-op: with a current receipt time but older updatedAt it is rejected as
`source updated time regressed`. The adapter must reject/reconcile stale remote
revisions rather than replay them as new observations. An older observedAt is
separately rejected as `source observation time regressed`.
The digest covers all content fields including state, title/body, links, update
time and verification classification; observedAt is receipt metadata, not content.
`ContentDigestChecked` is an opener assertion, NOT GitHub authenticity verification.
These records prove only what the opener recorded, never remote truth.

`SourceCheckpoint.CommitBatch` consumes the checkpoint and atomically upserts up
to 50 unique-number observations with progress. Unchanged content retains the same
item CID/version. Stale checkpoint consumption rolls back all batch writes.
High-water is nondecreasing and derived only from confirmed batch item numbers;
updating an already-known highest item needs no fresh create. Older-number edits
are accepted. Full sweeps are required initially and after at most three overlap
sweeps. Generation, phase, opaque continuation token and rolling content digest
record partial scan progress; completedFullGeneration changes only on declared
full-sweep completion. Adapter correctness must bind continuation to processed
pages and implement bounded overlap plus periodic complete repository pagination:
the ledger cannot verify GitHub coverage or that an opaque token skips no items.
A declared completion/digest is NOT proof all missing items were processed.
No absence action exists, even after completion: no deletion, MarkMissing or
Reclassify, and closed/reopened are explicit observed revisions, not disappearance.

This catalogue implements no VoteTopic, ballots, governor choice or agenda bridge.
The two existing pinned voting subjects remain unchanged. Default Java discovery
submits catalogue contracts and checkpoint batches through the source adapter;
explicit fixture mode does not. This wiring is not evidence of successful live
ingestion, authenticity, participant acceptance or full-flow integration.
The whole-ACS 20MB/10000-response bound and 10000-intent journal bound remain.
At a 30-second interval, successful ticks that each commit one batch can add up to
2880 batch intents per day: a 10000-intent budget is roughly 3.5 days at that
rate, before allowing for checkpoint initialization or existing intents. This is
an illustrative upper-rate budget, not a promise of exhaustion timing: failures,
latency, pauses and configured intervals change the rate. Even unchanged pages
commit checkpoint progress. No automatic rotation or deletion exists; reviewed
rotation and capacity monitoring are required before sustained live operation;
reviewed key lookup/indexing and rotation are prerequisites for unbounded live
acceptance. Stage 3/4 log-tail counts remain client reports, not ledger queries.
