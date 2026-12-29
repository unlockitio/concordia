# Java Intake: steps 3/4, packaging and inventory narration; live acceptance pending

## Startup lifecycles

After bootstrap, synthetic delegation setup and publication, `up --full` runs Intake FULL
once with live discovery. **The default `up` does NOT run FULL**; see
[Intake FULL is opt-in](#intake-full-is-opt-in). FULL is catalogue-only: it publishes
a completed generation without opening rounds or importing votes. INCREMENTAL is
also catalogue-only and bootstraps INITIAL discovery when needed. After core startup
succeeds, `up` starts the detached continuous vote importer; `--historical-attestor`
also starts the historical attestor using validated provisioned authority. These
consumers retain independent journals. Capture and round opening remain explicit;
startup never opens rounds or casts ordinary votes. `up` is fresh bootstrap, not
resume, and refuses existing networks, volumes or containers from a previous run. Partial startup is not rolled
back: inspect it and explicitly stop consumers before `down` (see [WORKERS.md](WORKERS.md)).
Issue titles containing the word `milestone` (case insensitive) are retained as
unverified milestone candidates even when parent resolution fails. Unrecognized
title formats, missing legacy trailers, mismatched parents and self references
remain catalogued with no parent and empty link evidence. No ordinal is required
for retention, and a bot's `PR:` reference is not inferred to be the parent.
Existing successful title/trailer parent derivation is unchanged. Pull requests
remain proposals, and their issue mirrors are excluded. Source-page logs report
retained unresolved candidates with issue numbers and resolution reasons, not as
rejections; page logs use the neutral wording `observed unresolved`. A re-observed
milestone with an established parent arriving unresolved is then refused at
ingestion as `milestone_parent_changed`. A missing parent may later resolve,
but an established parent cannot be removed or changed.
Unresolved milestones remain in the catalogue but cannot open rounds: milestone
batch eligibility requires a recorded parent approved on the ledger.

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
That is why FULL is opt-in rather than part of the default `up`. When it is selected and fails,
failure stops `up`. Resolver and Executor start first on a default `up`; bounded health readiness
requires their first successful cycle, even with no rounds, before the remaining
agents start. Reviewer and Intake INCREMENTAL then start together, side by side;
INCREMENTAL never waits for a review pass.
After that bring-up, `up` starts the continuous vote importer and, with
`--historical-attestor`, the continuous historical attestor. Consumer startup
failure fails `up` without rolling back earlier starts. Capture and opening stay
explicit; see the supported API in [WORKERS.md](WORKERS.md).
INCREMENTAL continuously catalogues only: no opening, vote registration or
historical attestation. It does not require FULL; initial INCREMENTAL bootstraps
a completed generation. Explicit consumers select fixed cohorts and own their
opening, vote-import and attestation progress. When `up --full` ran FULL, INCREMENTAL consumes the checkpoint that run just wrote. See [INCREMENTAL after batches](#incremental-after-batches). Both use the same image, Intake journal
and dedicated user, with `/state/delegated-identities.json` and
`/state/delegated-governor` mounted read-only. Discovery remains live.

There is no per-round review gate. Resolver may resolve before Reviewer sees a
round; Reviewer only reviews rounds without a conclusive ledger decision.
Startup fails closed on FULL failure or bounded service-readiness failure.
No live acceptance has been performed.

## Explicit opening and independent consumers

`batch` and consumer cohort arguments are retired. Use
`./run-demo.sh worker round-opener proposals --batch INDEX --size N` or
`./run-demo.sh worker round-opener milestones --all` for finite explicit opening.
`up` starts independent continuous consumers; standalone consumers support
`run-once|watch|start|stop|restart|rebuild|status`. See [WORKERS.md](WORKERS.md) for the supported API,
separate journals, host lifetime serialization, and explicit stops before `down`. The legacy environment and raw Compose examples below describe
the retired bundled implementation, not supported commands; use the wrapper.

The host lifetime lock serializes synchronous one-shot commands, including
commands for different cohorts. Do not follow older concurrent-launch examples.
`down` checks current and legacy worker labels, refuses unreconciled progress
and retains volumes; it does not clear journals as a migration strategy. Stale
locks require explicit inspection and are never automatically broken. Existing
v5 opener journals retain their volume mapping; importer and attestor journals
are separate and must not be copied from or reset over the opener journal.

### Historical batch implementation (retired)

The retired bundled lifecycle used `INTAKE_LIFECYCLE=batch`. Current operators
use the explicit wrapper above. Public size defaults to 1 (1..1000); public
indexes are 1-based, while internal one-source cohort indexes are zero-based.
The current role services require an immutable cohort manifest and use separate
progress journals. Do not select the retired bundled lifecycle.

All three are validated before any adapter opens, so a typo costs no connection, no ledger read and
no GitHub request.

A batch run is NOT free before it selects. Like every lifecycle it first runs the catalogue list
sweep, about 35 list pages, to bring the ledger catalogue up to date; that cost is paid once per run
regardless of chunk size. Only after that sweep does it select its chunk, and the selection itself
is where the zero-cost claim applies.

Chunks are 1-based and ordered oldest first by catalogue `updated_at`, then by number. The partition
is built from ledger data alone, `inventory()` joined with `sourceUpdates()`, so **selecting a chunk
costs zero GitHub requests**. For `milestones` the inventory is first restricted to milestones whose
parent proposal is already `APPROVED`, so a milestone batch actually opens rounds instead of filling
with gated skips; partitioning the full milestone inventory would leave most chunks entirely gated.
The S4 parent gate still runs inside the collection path as defence in depth, because a parent can
change state between the partition read and the gate.

Each run prints one start line before collecting:

```
[Intake] batch kind=proposals index=2/37 size=50 digest=<hex> sources=[101,102,...]
```

The source list is exact, not a sample. A batch collects evidence for those numbers only. Collection
does NOT drain: the scheduler's own drain loop is unscoped and unbounded, so it would consider the
whole journal, and a stale `queued` row from an earlier run would abort the batch. The single drain
is the one in the batch driver, bounded to one tick per chunk entry plus a small constant and scoped
to the chunk's rounds through `tickScoped`. A row outside the chunk is never submitted and can never
abort the batch, and the unrestricted `tick()` keeps its existing fail-closed behaviour for
FULL and INCREMENTAL.

`tick` may rethrow an `IOException` after it has already durably persisted success (a lost
acknowledgement, or classification after a failed `openAt`), and may return `blocked` early; both
are per-source conditions. The driver logs them, re-reads the snapshot and keeps ticking while any
in-scope row is still `queued`, deciding progress from persisted row state rather than from the
return value of the call that failed. It never resubmits a terminal row. On budget exhaustion it
stops and reports the remaining rows from their actual state, as `SUBMISSION_UNCERTAIN` or
`BLOCKED`. A collection-phase failure is also contained: the batch still prints a summary, reports
the affected sources as `BLOCKED`, registers no votes and exits non-zero, rather than dying
silently.

A GitHub EVIDENCE fetch failure is isolated to its own source rather than ending the collection.
The scheduler records `evidence_fetch_failed` against that source alone and continues with the next
one, so one unreachable source no longer reports a whole chunk blocked. A failed source is never
watermarked, so it stays retryable on the next run exactly like a source the cycle never reached,
and the shared manifest watermark does not advance either. In a batch each such source is reported
as `BLOCKED`, which keeps the documented exit code: a chunk where some sources opened and others
failed exits 3, because `BLOCKED` is a failed outcome and failure outranks uncertainty. This
isolation covers GitHub evidence only. Ledger, catalogue and journal failures keep their existing
fatal behaviour in every lifecycle.

The PROPOSAL, AMENDMENT and MILESTONE collection loops of a scheduler cycle stop early for the rest
of that cycle after 3 CONSECUTIVE evidence failures (`SourceOpenerScheduler.EVIDENCE_FAILURE_BOUND`);
one success resets the counter, so an intermittent failure never trips it. Those three loops stop
IMMEDIATELY, without counting toward that bound, when further requests would be pointless: the fetch
reports no requests available, meaning a suspension, an armed backoff or rate-limit pacing, or the
failure is a classified 401, 403 or 429. A 401 is reported as `stopped=auth` and the rest as
`stopped=suspended`. The remaining sources of those loops are then reported exactly as sources the
cycle never reached.

The bound is a CONSECUTIVE-failure stopping condition for a provider-wide outage, not a per-cycle
cap on failed sources. Because one success resets the counter, an intermittent pattern such as fail,
fail, success, repeated, never trips it and can fail many sources in a single cycle. That is
intended: each of those failures is a per-source condition, isolated and reported individually, and
one unreachable source among healthy ones must not end the cycle. What the bound prevents is paying
one failed request per catalogued source when the provider is failing everything, in which case
collection stops after the third consecutive failure. A uniformly rejected evidence-path 401 is the
worked example: three consecutive failures at three requests each, so nine requests and then no
more.

The classification is taken from the fetch's own `requestsAvailable()` state rather than from the
shape of the thrown exception, because `SourceEvidenceFetch` arms its `suspended` and `blockedUntil`
state before throwing, and because the throw sites pass an empty body, so a fetch failure's message
enum is always `none` and a rate-limited 403 cannot be recognised from it.

A rejected provider request that reaches the scheduler only as the uncached re-read failure is
reported as `status=uncached_reread_rejected` rather than the generic `status=transport`, so an
operator can tell a rejected credential from a DNS, connect or TLS fault. A genuine transport fault
still reports `status=transport`. An evidence-path 401 costs three requests per source (the pull,
its files, then the uncached re-read). When the token is rejected UNIFORMLY, every source fails in a
row, so the third consecutive failure stops collection after nine requests. That nine-request figure
applies only to that uniform case; it is not a general per-cycle cap, for the reason given above.

KNOWN LIMITATION, evidence-path 401. A 401 on the evidence path is NOT reported as `stopped=auth`.
`SourceEvidenceFetch.pages` arms suspension only for 403 and 429; a 401 is returned as a `Partial`
whose status string is never inspected, and the collection then fails in the uncached re-read with a
generic `IOException`. No signal therefore reaches the scheduler that distinguishes an evidence-path
401 from an ordinary transport fault, so such a credential rejection is limited by the
consecutive-failure bound (3 sources) rather than stopped on the first failure. Making it an
immediate auth stop requires the evidence fetch to classify 401 like it classifies 403 and 429,
which is a transport change and deliberately out of scope here. The `auth` label is still produced
for a classified `http_401` fetch failure, which other producers can raise.

This stop governs the scheduler's own collection loops ONLY. The delegated VOTE cycle uses its own
collector, fetch and backoff, including its own per-cycle refresh bound, and is unaffected: a stop
decided here neither pauses nor resumes vote evidence, and vote registration keeps the behaviour it
already had.

Each failure logs one bounded single line naming the source, the cause type chain and the sanitized
status, and the cycle adds one aggregate
`[Intake] evidence_failures=N unreached=M stopped=bound|suspended|auth|none` line. No exception
message from a transport failure is logged, and no transport exception is retained as a cause: such
a message can quote the request headers, which carry the credential, and a retained cause would be
rendered by any site that prints the chain. The transport therefore throws a cause-less carrier
whose own message is the exception type chain.

Because the driver's drain requires rows this process collected (`tick` demands collector
revalidation for a `queued` row), a batch never watermark-skips a chunk source: every chunk source
is re-collected on every run. FULL and INCREMENTAL keep their existing watermark behaviour.

**Amendment references.** A batch opens an amendment round only when EVERY entry in the manifest is
chunk-closed, meaning both its original and its amending number lie inside the chunk. Otherwise the
batch opens no amendment round for that cycle and counts `amendment_outside_chunk`. The manifest
bytes are never rewritten to fit a chunk: the parsed amendment stamps the digest of those exact
bytes into its durable ledger commitment, so a trimmed manifest would record a digest FULL could
never reproduce and the later proof would read as a commitment mismatch. A milestone batch never
parses proposal amendments at all. The entries a batch cannot own are opened by the batch that
holds all of their sides, or by FULL, with the authentic digest. A partial batch also never
advances the shared manifest watermark, which is INCREMENTAL's "manifest changed, recollect every
proposal" signal.

When the manifest is dropped, the proposals it names as an **amending** side are not opened as
plain proposals either. They are skipped and reported as `amendment_outside_chunk`. This matters:
a plain binding carries an empty `amendmentOriginal`, so the round would open through
`ProposeAgenda`, and a later FULL binding the same round id WITH the amendment lineage would hit a
round-evidence conflict that is only logged. The amendment round would then stay blocked
permanently behind a round of the wrong kind. Only the amending side is reserved; a proposal that
is the **original** of an amendment whose other side lies outside the chunk still opens normally,
because it genuinely is a plain proposal and FULL binds it the same way.

**Votes.** Unlike FULL, a batch DOES register delegated votes, for its own chunk. It opens its
rounds and then registers the delegated votes that already exist on GitHub for them; it never
synthesizes a vote, and the existing GitHub-derived path, unmapped-voter handling (counted only) and
fail-closed parser are unchanged. Topic filtering is by chunk membership, resolved through the
queue's own bindings, not by "rounds this process opened", so a crash between opening and voting
still lets a re-run finish the voting. A vote binds to the `AgendaProposal` discovered live from the
ledger, never to our own pin, so a round classified `opened_elsewhere_diverged` has its votes cast
on the winner's ledger proposal. Duplicate casts across processes are prevented by the deterministic
command ID plus the reconcile-before-cast step, so a second run of the same batch casts nothing new.

**Outcome accounting.** Every chunk source maps to exactly one outcome. For sources with
multiple rounds, the batch also reports each round's outcome. If an open round has a
failed or uncertain sibling, the source counts toward `partially_opened`; its primary
outcome and the exit code still reflect the unresolved sibling.

| Queue or gate result | Outcome |
| --- | --- |
| `proven_open`, empty reason | `OPENED` |
| `proven_open` with `adopted_existing_receipt`, or already open before this run | `ALREADY_OPEN` |
| `opened_elsewhere` | `OPENED_ELSEWHERE` |
| `opened_elsewhere_diverged` | `OPENED_ELSEWHERE_DIVERGED` |
| `identityMismatches()` | `IDENTITY_MISMATCH` |
| `submission_uncertain` | `SUBMISSION_UNCERTAIN` |
| still queued after the drain: never sent, or definitely rejected | `NOT_SENT` |
| `blocked` with `source_vote_cancelled` | left out; a source with only such rounds is `SKIPPED` |
| `blocked` because a GitVote round replaced it, beside that round | left out |
| `blocked`, any other reason | `BLOCKED` |
| recorded as open, but the ledger does not prove it now | `BLOCKED` |
| the source could not be read, whatever its known rounds | `BLOCKED` |
| an eligible round has an unusable pin or identity, whatever its known rounds | `BLOCKED` |
| the source was read, but its GitVote has not settled | `SKIPPED(gitvote_waiting)`, or the outcome of its known rounds |
| parent gate skip reason | `PARENT_PENDING`, `PARENT_ABSENT`, `PARENT_REJECTED` |
| any other collector skip | `SKIPPED(reason)` |

A gated milestone creates no queue row, so the parent verdicts arrive as per-source skip reasons
from the collection phase and are mapped to their own outcomes there. Apart from a vote cancelled
before it was sent and a round its GitVote replaced, a `blocked` row is therefore always a real
opening failure. `NOT_SENT` means the journal records no outstanding submission of the round. It
does not mean the ledger has no matching record: a later run sends the round only after
reconciliation and fresh validation.

`gitvote_waiting=<n>` counts the sources whose GitVote has not settled, for example two votes open at
once, also when another of their rounds is already open. Waiting alone exits 0. `round-opener` prints
the same count as `waiting=<n>`. Failed reads and unusable pins are never counted as waiting.

The run prints `summaryLine()` once at the end and exits with `summary.exitCode()`: 0 complete
without uncertainty or failure, including an all-skipped batch and reported divergence; 2 uncertain or not sent;
3 failed; 4 incomplete; 5 receipt identity mismatch, which outranks the other failures. Parent
verdicts are gate results, not execution failures, and do not fail the run.

**Idempotent re-run, within one live network.** Re-running the same batch against the same journal
**while that ledger is still up** is idempotent: rounds already proven open are reported
`ALREADY_OPEN`, nothing is resubmitted, and no vote is recast. `verifiedThisProcess` still requires
fresh collector revalidation before any resubmission, so a deserialized `queued` row can never be
trusted as ready on its own.

The qualifier matters. The journal records no ledger identity. Every round recorded as open or
completed is therefore checked against the current ledger, so the same reuse across a `down`/`up`
reports those rounds as `BLOCKED`, never `ALREADY_OPEN`, and does not open them again. See
[Batch journals live for ONE live network](#batch-journals-live-for-one-live-network); the runner
clears batch journals on `down` for exactly this reason.

**No FULL checkpoint.** A batch run writes NO FULL checkpoint and requires none. A batch therefore
touches `IntakeLifecycleState` not at all. Completing any number of batches still does not WRITE a
checkpoint; what changed is that INCREMENTAL no longer demands one. See
[INCREMENTAL after batches](#incremental-after-batches).

## INCREMENTAL after batches

INCREMENTAL updates the catalogue only; it never maintains rounds, opens proposals
or imports votes. Explicit fixed-cohort consumers perform those stages. A late
parent approval requires an explicit milestone batch.

The admission-mode discussion through the batch-container section below is
retired bundled-pipeline history, not current configuration or operator guidance.
The current bootstrap publishes completed generations, and incomplete/changing
generations return WAIT to capture. See [WORKERS.md](WORKERS.md).

**Bootstrap without a FULL checkpoint.** INCREMENTAL used to call `requireCompleted()` and refuse to
start unless a FULL run had completed in the same journal. After batch runs that was unsatisfiable
in practice: a cold FULL is about 3500 requests and takes longer than the 1800 s startup bound, so
requiring one meant either a run that cannot finish or a lifecycle that can never start. This is
also what lets FULL be opt-in: the ordinary `up` journal has no checkpoint at all. INCREMENTAL
now starts in both cases:

- **A FULL checkpoint exists.** Behaviour is unchanged. The configuration binding must match and the
  recorded anchor is re-verified against the connected ledger, so a restored, cloned or reset stack
  is still refused before any mutation. The only addition is the anchor upgrade below.
- **No FULL checkpoint exists**, meaning a cold journal or one that only ever ran batches.
  INCREMENTAL BOOTSTRAPS: it takes the anchor through the same `snapshot()` path FULL uses and writes
  the checkpoint from the ledger's currently attested catalogue state, logging
  `[Intake] INCREMENTAL bootstrap`. The receipt is identical in shape to a FULL one, and the
  bound-governor check for an empty anchor still applies, so a bootstrap against a ledger that does
  not expose the bound governor is refused and writes nothing.

The bootstrap is deliberately cheap: it performs ONE ledger anchor read and ONE receipt write. It
collects nothing, sweeps nothing and opens nothing, so it cannot degrade into an unbounded cold
FULL. Every cycle after it is the ordinary INCREMENTAL cycle, bounded by the existing request
budget, the `updated_at` watermark selector, the verdict-refresh cap of ten per cycle and the
pacing rules above. Opening new rounds is bounded separately, by the admit mode.

**Journals: one per container.** `SourceOpenerQueue` takes an exclusive `source-opener.lock` on its
journal root at construction and fails immediately with `opener writer already active`. The lock is
fail-fast, not queueing, and INCREMENTAL holds it for its entire lifetime. Two facts follow, and
they decide the topology:

- **Each batch container gets its OWN journal.** Batches run concurrently in separate containers, so
  sharing one journal directory would make all but the first fail at startup. Concurrent batches
  coordinate through the LEDGER, not through a shared file: the S3 reconciliation path classifies a
  round another container already opened as `OPENED_ELSEWHERE`, or `OPENED_ELSEWHERE_DIVERGED` when
  the evidence differs, and adopts an existing receipt as `ALREADY_OPEN`. That is the whole point of
  S3, and it is what makes per-container journals safe rather than merely tolerable.
- **INCREMENTAL gets its own journal too.** Because it holds the lock continuously, no batch can run
  against its journal while it is up. "Run batches, then start INCREMENTAL in the same directory" is
  therefore NOT the recommended topology: it forces a stop-start cycle and it serializes work that
  is meant to be concurrent.

A journal is private per writer; the ledger is the shared truth. Rounds opened by any batch are
visible to INCREMENTAL through the ledger regardless of which journal opened them.

What an INCREMENTAL on its own journal does and does not maintain, under `admit=none`, is worth
being exact about, because only ONE of its duties is journal-bound:

- **Vote registration and verdict refresh still run.** They are driven by the ledger:
  `DelegatedVoteTopics.open()` reads the active contract set to discover open rounds, so it finds
  rounds opened by any batch, in any journal. Delegated votes are registered and verdicts refreshed
  for those rounds normally.
- **Opener-queue maintenance is the journal-bound part.** Revalidating, reconciling and draining
  `queued` or `submission_uncertain` rows only applies to rows in INCREMENTAL's OWN journal, because
  those rows are what that journal holds.

So an INCREMENTAL with its own journal and `admit=none` is not idle: it maintains the ledger-driven
duties for every round, and has no opener rows of its own to drain. Rows left `queued` or
`submission_uncertain` in a BATCH journal are finished by RE-RUNNING THAT SAME BATCH against its own
journal, which is idempotent as established in S5 as long as the SAME ledger is still up: rounds
already proven open report `ALREADY_OPEN`, nothing is resubmitted and no vote is recast. They are not
INCREMENTAL's to finish, and INCREMENTAL cannot reach them. After a `down` there is nothing left to
finish: the batch journals are cleared with the other writer journals, because their ledger is gone.

**`INTAKE_INCREMENTAL_ADMIT`.** Whether a running INCREMENTAL cycle may admit NEW sources for
opening. It is an admission setting only: it never changes collection, the selector, the parent
gate, proof requirements, vote registration or failure handling.

There are THREE modes. `new` is what the `intake` service sets, because `none` and `all` leave a
real gap between them: under `none` a proposal raised AFTER the batches ran is never opened at all
unless someone re-runs a batch by hand, and under `all` INCREMENTAL re-collects the entire old
catalogue, about 3500 requests per cycle, which is the exact cost batches exist to avoid.

- `none` (the DEFAULT, and what an unset variable means). No source without an existing journal row
  is enqueued for opening. Sources already known are still collected, revalidated, reconciled and
  drained; `queued` and `submission_uncertain` rows are still never watermark-skipped; verdicts are
  still refreshed; delegated votes are still registered. A withheld source is reported, not dropped:
  the cycle counts `incremental_admit_disabled` and the summary line carries `admit=none`.

  A withheld source costs **zero evidence requests and records no collection watermark**. The
  inventories are narrowed to sources that already have a journal row BEFORE any collection, in the
  same place and for the same reason as the batch chunk restriction. Both halves matter: collecting
  a source this cycle will not open is pure waste, about 3500 requests per cycle on a fresh journal,
  and recording its watermark would mark it unchanged, so a later switch to `all`, or a later FULL,
  would skip it until its GitHub `updated_at` happened to move. The round-id check at each enqueue
  site is retained as a backstop.

  **Amendment manifests under `none`.** The chunk-closed rule applies here too, with the known-row
  numbers acting as the restriction. A manifest entry is processed only when BOTH its sides are
  already known; if any side is not, the manifest is dropped for that cycle exactly as a batch drops
  one it cannot wholly own, counting `amendment_outside_chunk`, and the amending sides stay reserved
  so none of them can open as a plain proposal. This is not cosmetic: `VerifiedAmendment.parse`
  requires a ready pin for every side it sees, and under `none` the pins are narrowed to known rows,
  so leaving the manifest in place made the parse throw `invalid checked amendment manifest` and
  fail every cycle. The dropped entry's numbers are never requested, so `observedSourceIds` is not
  called for them either.

  **One milestone number, several rounds.** A known milestone number can still produce a NEW round
  id when a newer vote command appears on its issue. That round is withheld like any other, and the
  number then records no completion watermark for the cycle, so the new round stays visible to a
  later `all` cycle instead of being hidden until the issue's `updated_at` moves again.
- `new` (what the `intake` service sets). Everything `none` does, plus TWO bounded opening duties.
  A source is admitted when EITHER holds:
  1. its number lies beyond a durable admission boundary (it is NEW); or
  2. it is a MILESTONE whose catalogued `parentPR` is `APPROVED` on the ledger, it has no journal
     row, and no round is already open for it ([below](#late-approved-milestones-under-new)).

  Known rows are maintained exactly as under `none`, so maintenance is unchanged. The second clause
  is milestone-only and additive: it never widens what a proposal may do, and it never narrows what
  the boundary already admits.

  **The boundary is a PR-NUMBER high-water mark**, recorded durably as
  `incremental-admission-v1.boundary` in the journal. A number STRICTLY GREATER than the mark is
  new and may open; anything at or below it is old and belongs to the batches.

  **Why a number and not `created_at`.** The boundary must answer "old or new?" from LEDGER data
  BEFORE any GitHub request, or an old proposal costs a request just to be declined. The catalogue
  observation carries `number` (it is part of the `(opener, repository, number)` key) but it carries
  NO `created_at`: the only creation timestamp lives in the per-PR `/pulls/<n>` response. A
  `created_at` boundary would therefore cost one request per old proposal per cycle, which is the
  recollection this mode exists to prevent. The number is already there for free.

  **The assumption this rests on, stated honestly.** GitHub issues and pull requests share one
  per-repository number namespace, which this repository documents, and the boundary spans BOTH
  inventories for that reason: taking only proposals would leave a milestone-numbered gap below the
  mark. That numbers are also assigned in CREATION order is NOT documented anywhere in this
  repository, and it was not verified against GitHub for this change. It is the one unverified
  premise, and the consequence of it being wrong is bounded: a proposal could be misclassified as
  old and simply not open, never opened twice and never opened wrongly.

  **Where the boundary is set, and what that excludes.** It is established ONCE, at the first
  INCREMENTAL start under `new` **that observes a COMPLETE catalogue**, from the catalogue's own
  high-water mark, and then never moves in either direction. Forwards would silently turn proposals
  that were new a moment ago into old ones; backwards would re-admit the whole old catalogue. So a
  PROPOSAL that already existed at that moment but was NOT covered by any batch is never opened by
  `new`. **That is intended**: it is old by this measure, and finishing the pre-existing catalogue is
  the batches' job. If such a proposal must open, run the batch that holds it, or switch to `all`
  long enough to drain it. An old MILESTONE is the one documented exception, and only when its
  parent is approved: see [late-approved milestones](#late-approved-milestones-under-new).

  **The catalogue must be complete, and this is load-bearing.** INCREMENTAL's start gate runs
  BEFORE its first catalogue sweep, and a sweep commits page by page in ascending `updated` order,
  so a sweep that is still running or was interrupted leaves a PARTIAL catalogue whose maximum
  number is arbitrary. A boundary taken from that would be too LOW, and because it never moves it
  would stay too low: every uncatalogued old proposal above it would then count as new, be
  collected, and open if championed. The boundary is therefore taken only when the catalogue
  checkpoint reports a completed full generation with no sweep in progress
  (`completedFullGeneration >= 1` and `!inProgress`). Otherwise nothing is recorded and the start
  narrates `admission boundary not established: catalogue sweep incomplete`. The boundary is retried
  after each completed sweep within the same process, so a cold start does not have to wait for a
  restart, and once it exists it is never touched again.

  This guard is why the failure direction is one-way. Without it a wrong boundary could cause
  unwanted OPENS; with it, the only thing a missing or withheld boundary can cost is a missed
  opening, recoverable on any later sweep or start.

  An EMPTY catalogue records NO boundary and admits nothing, rather than recording 0. Recording 0
  would make every catalogued source new and the next cycle would recollect everything, so the start
  narration says the boundary was not established instead. A recorded `0` is also refused when READ,
  with the same fail-closed handling as tampering, because no legitimate boundary can be 0: GitHub
  numbers start at 1 and an empty catalogue writes no file at all. An unset boundary likewise admits
  nothing: a wiring mistake costs missed openings, never a 3500-request recollection.

  **Upgrade path.** A journal whose receipt predates this feature has no boundary file, and no file
  means no boundary, so the first start under `new` writes it once. The FULL receipt is not touched:
  the boundary is a separate durable file precisely so the receipt's bytes and its anchor
  verification stay exactly as they were.

  **Cost.** An old proposal with no journal row costs **zero** requests, because the inventories are
  narrowed before collection exactly as under `none`. A new proposal is collected normally, and the
  champion rule still applies: an unchampioned new proposal costs **1 request per cycle** (the first
  `/pulls/<n>` response, where collection stops), opens nothing, retains nothing and records no
  watermark, so it opens as soon as it gains a champion. Every S6 property is preserved: no
  per-source watermark is recorded for a withheld source, the shared manifest watermark is only ever
  advanced by an unrestricted cycle, and no evidence is retained for a source that is not admitted.

  <a id="late-approved-milestones-under-new"></a>
  **Late-approved milestones (the second admission clause).** A milestone at or below the boundary
  is old by number, so clause 1 withholds it forever. Approval happens on the LEDGER and never moves
  the milestone's GitHub `updated_at`, so no watermark signal ever reconsiders it either. The only
  route used to be a manual `./run-demo.sh batch milestones <index>`. Clause 2 closes that: when a
  milestone's catalogued `parentPR` becomes `APPROVED`, INCREMENTAL opens it on the next cycle.

  All three conditions are required, and all three are read from the LEDGER:

  - the parent is `APPROVED` by the **existing S4 `parentStates` lookup**, exact match on the
    proposal number the milestone's own credential records. `PENDING`, `ABSENT` and `REJECTED`
    (which is also how an Undecided resolution presents) are never admitted, and a malformed
    approval is held `ABSENT`, never approved;
  - the milestone has **no journal row** (one that does is already maintained, as under `none`);
  - **no round is already open** for it on the ledger.

  **Cost, measured rather than asserted, and not flattered.**

  - **Detection costs ZERO GitHub requests.** Every input is ledger data: the milestone catalogue
    inventory with `parentPR` (`milestoneParents()`), the `parentStates` lookup, the journal rows
    from the queue snapshot, and the catalogue `updated_at` map used for ordering and for the
    watermark test.
  - **Detection is NOT free in LEDGER reads, and an earlier version of this section wrongly said it
    was.** The honest figure, per `admit=new` cycle: **one** `milestoneParents` read, **four** bounded
    `parentStates` scans, and **zero or one** round-receipt scan for the already-open check, taken
    lazily and only when a candidate exists. The four scans are paid ONCE, because the S4 gate below
    reuses the same map rather than reading again, but they are genuinely new work: scoped by the
    gate alone the parent set is often empty, and `parentStates` over an empty set reads nothing, so
    a steady-state cycle that previously made no approval read now makes four. The cost is bounded,
    per-cycle, and independent of how large the catalogue is. A skip optimisation was considered and
    deliberately not added, because it would spread admission logic across a second watermark test
    to save a constant. **`none` and `all` never enter this clause, so their read counts are
    unchanged.**
  - **X = 3 GitHub requests per newly admitted milestone, once**: the issue, its comments and its
    events, which is exactly what the normal milestone evidence path issues. Nothing else is added.
  - **No repeat cost, and no slot leak.** After collection the ordinary watermark semantics apply
    unchanged, so while the milestone's catalogue `updated_at` is unchanged later cycles re-fetch
    nothing. A milestone admitted with **no recognized vote comment** is also not re-collected every
    cycle: its capture is complete with no gaps, so its watermark advances under the EXISTING rule,
    the same one a FULL or batch collection uses. Such a milestone has a watermark but **no journal
    row**, and the same is true of one whose round was refused as `invalid_pin_schema` or
    `round_evidence_conflict`. A candidate is therefore also required to be **not already
    watermarked**: without that, those milestones would be re-admitted every cycle, consume the cap
    and starve newer approved milestones while opening nothing, and the reported `admitted=` count
    would describe work that never happened.
  - **An unavailable ledger admits nothing rather than failing the cycle.** ALL THREE of this
    clause's reads fail OPEN: the hoisted `milestoneParents`, the hoisted `parentStates`, and the
    lazy already-open receipt read. If any of them finds the ACS unavailable or over its bounds, no
    approved-parent milestone is admitted that cycle, one notice is logged carrying the exception
    TYPE only (never its message, which can quote source content), and known-row maintenance, vote
    registration and verdict refresh continue untouched. Nothing is watermarked and no row is
    created, so the next cycle simply retries.

    This matters because the two hoisted reads sit on the REQUIRED path: they exist for this
    OPTIONAL feature, so without the catch an unavailable `parentStates` would abort every
    `admit=new` cycle and take all of that maintenance with it. When the hoist fails, **the S4 gate
    falls back to its own pre-change scoped read**, `parentStates` over just the milestones it
    gates, and still gates them; if that read also fails it propagates exactly as it did before
    this feature existed. The gate is never skipped, and no parent is ever treated as approved
    because a read failed. Admission therefore fails CLOSED (nothing admitted) while availability
    fails OPEN (the cycle completes). S3 reconciliation stays the authority on not double-opening,
    so skipping the filter can cost some requests on an already-open milestone but can never cause
    a double open.
  - **Per-cycle cap: 10**, matching the verdict-refresh cap, because each admission costs three
    requests and one approval of a widely-referenced parent could otherwise turn a single cycle into
    hundreds of requests. The remainder is not dropped; it waits for the next cycle. The order is
    deterministic, **oldest first by `(updated_at, number)`**, the same ordering the batch partition
    uses, with a missing `updated_at` sorting last and the number breaking every tie, so the
    sequence is total and the same inventory always defers the same milestones.

  **What this clause deliberately does NOT cover.** A milestone that already has a `Milestone` round
  receipt is never admitted by it, so if such a milestone needs a FURTHER round, for example a later
  delivery on the same issue, it opens through the existing known-row path when a newer vote command
  appears and moves the issue's `updated_at`, exactly as before; this clause only ever opens a
  milestone's FIRST round. Journals are separate per container, so a batch's rows are not
  INCREMENTAL's to finish: `compose/intake-batch.yaml:24-26` mounts `intake-batch-journal` and
  `compose/intake-batch.yaml:43-44` names it
  `babycdf-live_intake-batch-<kind>-<index>-journal`, one volume per `(kind, index)`, while the
  `intake` service mounts its own `intake-journal` (`compose/compose.yaml:37-39`, declared at
  `compose/compose.yaml:140-141`). The lock reasoning is at
  [Journals: one per container](#incremental-after-batches) (INTAKE.md:222-239).

  **Safety.** The S4 parent gate still runs before collection and still decides; this clause only
  widens what reaches it, and only for an `APPROVED` parent. A concurrent milestone batch cannot
  cause a double open: S3 reconciliation applies unchanged, so an existing exact receipt is adopted
  (`adopted_existing_receipt`, `[Intake] ALREADY OPEN`) rather than resubmitted. The pre-collection
  already-open check is a cost optimization on top of that, not the safety property. The champion
  rule still does not apply to milestones. Binding, round IDs, votes, the manifest and Daml are
  untouched.

  **Narration.** One single-line record per newly admitted milestone, through the `oneLine` escaper:

  ```text
  [Intake] admitted milestone=#7001 parent=#184 reason=parent_approved
  [Intake] approved-parent admission admitted=10 deferred=3 cap=10; the deferred milestones wait for the next cycle, oldest first by (updated_at, number)
  ```

  **Amendments.** A new PR that modifies an older proposal's files opens as an ORDINARY proposal
  when it has a champion. It is not linked to the proposal it amends; linking is a later task, and
  with no manifest supplied no amendment reservation applies, so nothing withholds it in the
  meantime. When a manifest IS supplied the chunk-closed rule above still governs, with the ownable
  set widened to include numbers beyond the boundary.
- `all`. Every eligible catalogued source is admitted, which is exactly what INCREMENTAL did before
  batches existed. Retained for a deployment that runs no batches and wants one continuous opener.

Any other value, including an empty one, is a configuration error that fails before the checkpoint
is touched. A typo can never silently re-enable opening. Membership is decided by ROUND, resolved
through the queue's own persisted bindings, so a changed round-ID convention cannot quietly change
what is maintained. The DEFAULT remains `none` rather than following compose to `new`: `new` needs a
durable boundary, and a deployment that never set the variable never recorded one, so defaulting to
it would start admitting on an inherited journal.

FULL and BATCH are unaffected twice over. The mode is consulted only by an unrestricted,
non-draining cycle, so a batch still opens its whole chunk and FULL still admits every eligible
source, both regardless of the boundary; and the variable is PARSED only when the lifecycle is
`incremental`, so an empty or misspelled value does not stop FULL or BATCH from starting: refusing
to run them over a setting that cannot affect them would be a failure for nothing.

**Anchor upgrade.** The anchor was write-once per FULL run. A round whose receipt this container
ADOPTED from another opener (`adopted_existing_receipt`, S3) therefore appeared only after the
checkpoint was written, and the next start compared the old recorded token against a larger ledger
and refused. The checkpoint is now upgraded MONOTONE: once the recorded anchor has verified, it is
re-recorded over a SUPERSET of the rounds it already names, logging
`[Intake] INCREMENTAL anchor upgraded`. Monotone is the whole safety property. A candidate token
that would DROP a recorded round is refused, and `requireCompleted()` runs first in any case, so an
upgrade can only ever add rounds the connected ledger currently attests. Tampering, a foreign
configuration binding and a journal carried to ledger state that never opened the recorded rounds
all still fail closed, and the receipt is preserved rather than repaired.

One pre-existing non-detection is worth stating plainly: an anchor body of `none` is what a FULL
that opened no rounds legitimately records, so a receipt rewritten to `none` is indistinguishable
from that legitimate case and is accepted whenever the bound governor is active. That was already
true before this change; the bound governor remains the fact such a receipt rests on. Recording the
ledger end offset was considered as a stronger binding and NOT adopted: the anchor deliberately
re-derives from currently attested state on every use, and an offset would add a durable write and a
second crash window on the hot path for a fact the attestation already covers.

**`Retry-After`.** A GitHub secondary rate limit answers 403 or 429 with `Retry-After`, meaning
"wait this long and the same request will succeed". Previously that only armed the backoff and
abandoned the collection. The evidence fetch now waits out the delay and reissues the SAME request,
at most twice per call, logging `[Intake] secondary rate limit retry n/2`. The wait goes through an
injected pause seam, so tests observe it without sleeping, and it does not consume the page
deadline, exactly as pacing does not.

The retry has its own cap, `RETRY_WAIT_MAX` = **5 minutes**, which is deliberately much tighter than
what the backoff policy accepts. `SourceHttpFailure` decides how long to stay BACKED OFF, so it
accepts delays up to 24 hours and also derives a delay from the PRIMARY limit's
`X-RateLimit-Reset`, typically an hour away. Those are the right bounds for abandoning a cycle and
the wrong bounds for sleeping inside one: the retry is enabled for every production collector
(catalogue, votes, batch, FULL), so without a separate cap a single call could block for up to two
times 24 hours. A delay ABOVE the cap is therefore not waited out and not retried; such a response
takes the pre-existing path unchanged, arming `blockedUntil` from the provider's full delay and
abandoning the cycle, so a genuine long outage is respected rather than slept through. The worst
case one call can now block for is 2 × 5 minutes.

Accounting is exact: the WAIT costs no request, while each reissued request is charged against the
caller's own `requestBudget` like any other, so an exhausted budget forbids the reissue and reports
`partial`. Absent or invalid retry evidence is never retried: that still suspends and fails closed,
and a 5xx is not a secondary limit. The retry is explicitly enabled by the production collector;
the default fetch keeps the exact one-request-then-backoff behaviour.

**Switching `all` back to `none` with amending rows queued.** One rare combination fails closed
until it is resolved. Under `all` a cycle may enqueue an amending proposal whose counterpart side is
not admitted under `none`; switch to `none` while such a row is still `queued`, and the manifest
then has an entry with one side unknown, so every cycle drops that manifest and counts
`amendment_outside_chunk`. The queued amending row is still never watermark-skipped, so it is
re-collected each cycle and the amendment round never opens: the cycle keeps succeeding at
maintenance while that one round stays stuck. Recovery is to switch back to `INTAKE_INCREMENTAL_ADMIT=all`
for long enough to drain the row, or to run the batch that holds all of the manifest entry's sides,
which opens it with the authentic digest. Nothing is lost either way, and no journal surgery is
involved.

## Running a batch container

The following raw-container notes describe the retired bundled deployment, not
current operator commands. Current batches sequence separate cohort workers and
are serialized by the host lifetime lock; use `./run-demo.sh batch`.
The legacy deployment was
behind the `batch` Compose profile and lives in its own overlay, `compose/intake-batch.yaml`, which
no other command loads. It reuses the Intake image, build definition and hardening through
`extends`, so there is no second copy of them. Two consequences are deliberate:

- **It never starts with the default `up`.** `up` selects the `agents` profile and does not load the
  overlay at all. (Intake FULL is excluded from the default bring-up differently: it stays in the
  `agents` profile and is gated by the `up --full` flag instead. See
  [Intake FULL is opt-in](#intake-full-is-opt-in).) Because `extends` MERGES list fields, the overlay also has to override the
  inherited profile (`profiles: !override [batch]`); without that the service would join the agents
  bring-up.
- **The overlay is a separate file, not part of `compose.yaml`.** `${VAR:?}` interpolation is
  evaluated for EVERY compose invocation regardless of which profile is selected, so a required
  batch variable in `compose.yaml` would break `up`, `down` and `config` for everyone who is not
  running a batch.

The following commands are retained only as historical context for old journals.
The removed `intake-batch` service must not be launched; current commands are in
[WORKERS.md](WORKERS.md). The old environment default of 50 is not the supported
wrapper default of 1. Retired invocation:

```sh
cd examples/governance/babycdf/demo
INTAKE_BATCH_KIND=proposals INTAKE_BATCH_INDEX=1 \
  docker compose -p babycdf-live --profile batch \
    -f compose/compose.yaml -f compose/intake-batch.yaml \
    run --rm --no-deps intake-batch
```

`run --rm` is what makes concurrency work: it generates a per-invocation container name, so nothing
clashes, and it surfaces the container's exit status as the command's own, which is the S2 contract
(0 complete, 2 uncertain, 3 failed, 4 incomplete, 5 receipt identity mismatch). `restart: "no"` keeps
that code meaningful. Several concurrent batches are just several such commands, each in its own
shell:

```sh
INTAKE_BATCH_KIND=proposals  INTAKE_BATCH_INDEX=1 docker compose -p babycdf-live --profile batch -f compose/compose.yaml -f compose/intake-batch.yaml run --rm --no-deps intake-batch &
INTAKE_BATCH_KIND=proposals  INTAKE_BATCH_INDEX=37 docker compose -p babycdf-live --profile batch -f compose/compose.yaml -f compose/intake-batch.yaml run --rm --no-deps intake-batch &
INTAKE_BATCH_KIND=milestones INTAKE_BATCH_INDEX=1 docker compose -p babycdf-live --profile batch -f compose/compose.yaml -f compose/intake-batch.yaml run --rm --no-deps intake-batch &
wait
```

**Why the journal lock can never be shared.** `SourceOpenerQueue` takes an exclusive, fail-fast
`source-opener.lock` on its journal root at construction, so two openers on one journal directory
means all but the first die immediately. The overlay therefore gives each run its own volume, named
`babycdf-live_intake-batch-<kind>-<index>-journal`, derived from the two required variables. Distinct
chunks are distinct names by construction, so concurrent batches cannot contend; the name can never
be `babycdf-live_intake-journal`, so a batch can never take the lock INCREMENTAL holds for its whole
lifetime; and the same chunk always resolves to the SAME volume, which is what lets a re-run against
the SAME LIVE network reuse its journal and finish leftover `queued` or `submission_uncertain` rows
(current `down` refuses unreconciled worker progress and retains volumes; it does
not clear these journals). The host lifetime lock now serializes synchronous
one-shots across chunks. Shared immutable cohort manifests are writable only by
capture; consumers mount them read-only and own distinct progress directories.

For a GitHub credential, add `-f compose/intake-batch-auth.yaml` and set `INTAKE_GITHUB_TOKEN_FILE`
to an absolute host path. It is the same validated file secret Intake uses, mounted at
`/run/secrets/intake_github_token`; no token value is ever written into a compose file. That overlay
is separate from `intake-auth.yaml` on purpose, because `intake-auth.yaml` is loaded by commands
that do not load the batch overlay, and naming an undefined service there would make Compose reject
the whole project.

INCREMENTAL alongside batches is catalogue-only. The compatibility `intake`
service keeps `babycdf-live_intake-journal` and automatically bootstraps INITIAL
discovery when needed; it never maintains rounds, opens proposals or imports
votes. Those actions belong to their explicit fixed-cohort consumers.

### Independent workers replace `run-demo.sh batch`

`batch` and the raw bundled Compose invocations above are retired and are not
operator instructions. Use `worker round-opener proposals --limit N` (or
`milestones --all`) for explicit finite opening. `up` starts the continuous vote
importer and, with `--historical-attestor`, the historical attestor. Consumers also
support standalone `run-once|watch|start|stop`, without cohort arguments. See
[WORKERS.md](WORKERS.md) for the current API and explicit consumer stops before
`down`. The batch contract below is retained as historical context only.

It loads the same two overlays, in that order, passes `-T` like every other `run --rm` in the
runner, handles `INTAKE_GITHUB_TOKEN_FILE` exactly as `up` does, and **returns the container's exit
code unchanged**, so the S2 contract reaches the caller: 0 complete, 2 uncertain, 3 failed,
4 incomplete, 5 receipt identity mismatch.

What it validates before anything starts:

- **Kind** must be `proposals` or `milestones`. The singular inventory tokens are refused here too.
- **Index** must be a 1-based integer with **no leading zeros**. `01` is **refused, not normalized**,
  and the message names the canonical form. This is deliberate: the journal volume name interpolates
  the index, so `01` and `1` would be two volumes for one chunk and the exclusive opener lock could
  not prevent a duplicate run of it. Refusing also surfaces a scripted typo instead of hiding it.
- **Size** must be 1..1000, default 1 for the supported demo command.
- **The stack must be up**, with `canton` running. The overlay uses `--no-deps` and
  `network_mode: service:canton`, so a batch can neither start Canton nor wait for it; a stopped
  stack is a clear refusal rather than a container that hangs.

**Run sequentially.** Distinct chunks have distinct journals, but the host
lifetime lock serializes synchronous launches. The old concurrent-shell examples
below are historical, not current operator instructions:

```sh
./run-demo.sh batch proposals 1 &
./run-demo.sh batch proposals 37 &
./run-demo.sh batch milestones 1 &
wait
```

**A duplicate run of the SAME chunk is refused before launching.** Two openers on one journal mean
all but the first die immediately on `source-opener.lock`, exiting **1**, which is outside the
0/2/3/4/5 contract and would otherwise read like a batch outcome. The runner therefore checks
whether a container already holds that chunk's journal volume and refuses with that container's
name. If a run still loses the race, an exit 1 carrying `opener writer already active` is reported
explicitly as a lock collision and not as a batch result. Neither check changes Java.

**A chunk's journal lasts for one live network.** Re-running a chunk reuses its journal and is
idempotent only while that ledger is up; `down` clears the batch journals behind the
unresolved-intent gate. See
[Batch journals live for ONE live network](#batch-journals-live-for-one-live-network).

## Intake FULL is opt-in

**The default `up` does not run Intake FULL.** It is selected explicitly:

```sh
./run-demo.sh up --full
```

`up` accepts `--full` and `--historical-attestor`, each at most once.
`--historical-decider` is a compatibility alias; repeating either spelling,
including mixing the aliases, is refused. Unknown
options are refused by name with exit 2, as with `batch`. The `intake-full` service itself is unchanged and **stays in the
`agents` Compose profile**, so `down`'s writer stop, its termination confirmation and the journal
gate keep addressing it exactly as before.

**Why it is not the default.** A cold FULL is about 3500 requests and takes longer than the
180..1800 s startup bound, so as a default stage it was work that usually could not finish. Nothing
depends on it any more:

- **INCREMENTAL does not need it.** It no longer calls `requireCompleted()`; with no checkpoint it
  BOOTSTRAPS one from the ledger's attested catalogue state. See
  [INCREMENTAL after batches](#incremental-after-batches).
- **The `admit=new` boundary does not need it.** The boundary requires a COMPLETED catalogue
  generation (`!inProgress && completedFullGeneration >= 1`), and that does not take a FULL run:
  every lifecycle first runs the catalogue list sweep, a sweep that is not already in progress
  commits its pages as `FullSweep`, and the final complete page sets `completedFullGeneration`. A
  completed catalogue sweep, INCREMENTAL's own or a batch's, is therefore what lets INCREMENTAL
  establish its boundary. INCREMENTAL is what RECORDS it, in its own journal, retrying after each
  completed sweep; a batch records nothing, because it never touches `IntakeLifecycleState`.

FULL publishes a completed catalogue generation only. It never drains openings;
use the explicit round-opener and independent consumers in [WORKERS.md](WORKERS.md).

## Historical default `up` batches (retired)

The following describes the retired startup design, not current operator
instructions. Current `up` starts independent consumers and never captures or
opens rounds; `batch` is retired. See [WORKERS.md](WORKERS.md) for the supported API.

After the bring-up (bounded Resolver/Executor readiness, then Reviewer and INCREMENTAL), `up` runs
exactly TWO batches, both chunk **1**:

1. proposal chunk 1;
2. then, once an approval exists, milestone chunk 1.

**Chunk 1 only, deliberately.** Chunk 1 is the oldest chunk by catalogue `updated_at`, so the
default `up` always exercises the same, lowest-numbered slice of the catalogue: a bounded and
predictable amount of opening work that does not grow with the size of the repository. Every other
chunk is explicit operator work through `./run-demo.sh batch <kind> <index>`, which is unchanged.
Because no chunk count is needed any more, the runner no longer parses one out of chunk 1's start
line.

**After the bring-up, deliberately.** A batch pays the catalogue list sweep, and a cold sweep can
exceed the 180..1800 s startup bound that `BABYCDF_STARTUP_TIMEOUT` applies to service readiness.
The batches therefore run after the agents are ready, narrated as they go, so they cannot consume
that bound. Each batch's summary line and exit code are narrated, and **a non-zero batch never
crashes `up`**: it is reported and the sequence continues.

**The approval wait.** A milestone batch partitions only milestones whose parent proposal is already
`APPROVED` on the demo ledger, so with no approval the milestone chunk is empty and a milestone
batch would open nothing. Before the milestone batch `up` therefore waits, bounded, for at least
one `ApprovedGrantProposal`, polling the existing read-only count that `ledger.sh votes` already
reports. `BABYCDF_BATCH_APPROVAL_TIMEOUT` bounds the wait (default 300 s) and
`BABYCDF_BATCH_APPROVAL_POLL` sets the interval (default 5 s). Only an **unset** variable takes the
default: an explicitly empty or non-numeric value is reported as a configuration error rather than
silently falling back.

Each outcome is narrated for what it actually is, and all of them skip rather than fail:

- **an approval exists**: the milestone chunk runs;
- **the bound elapsed with the ledger reporting zero**: skipped, "no approved parent proposal yet",
  which is an ordinary state of the demo, not a failure;
- **the approval count could not be read** (a failing `ledger.sh`, or output with no usable
  `ApprovedGrantProposal` line): skipped as **UNKNOWN**, explicitly not as evidence that no approval
  exists;
- **the wait is misconfigured**: skipped and named as a configuration error.

The milestone chunks can always be run later with `./run-demo.sh batch milestones <index>`.

**A parent approved after the wait times out requires an explicit milestone batch.**
INCREMENTAL never opens milestones. Use `./run-demo.sh batch milestones INDEX --size N`
with the intended one-based index and the same fixed size.

Retired bundled admission rationale (not current behaviour):
The `up` wait runs once, but under `admit=new` a milestone is admitted either by being above the
admission boundary OR by having an `APPROVED` parent, so an already-catalogued milestone is no
longer stranded when its approval lands late. Detection costs zero GitHub requests, each newly
admitted milestone costs 3 requests once, and at most 10 are admitted per cycle, oldest first by
`(updated_at, number)`; see
[late-approved milestones](#late-approved-milestones-under-new). The explicit
`./run-demo.sh batch milestones <index>` remains available and is still the way to drain a whole
chunk at once, including milestones whose parent is not approved.

**No approved-parent milestones is not a failure either.** When approvals exist but no milestone has
an approved parent, the milestone partition is empty and Java reports
`no valid batch indexes (0 batches)`. The runner recognizes exactly that message and narrates "no
milestone batches to run" instead of a non-zero batch failure.

FULL stays catalogue-only throughout. The batches are what open rounds and register delegated votes.

## Batch journals live for ONE live network

A batch journal is useful **while the stack is up** and is **cleared by `down`**, together with the
other writer journals. The idempotent re-run above is therefore scoped exactly as far as it is
sound: re-run a chunk against the same live network and it reuses its journal, reports already-open
rounds as `ALREADY_OPEN`, resubmits nothing, recasts no vote, and can finish rows left `queued` or
`submission_uncertain`. Those rows are not INCREMENTAL's to finish and it cannot reach them.

**Why a journal must not outlive its ledger.** `down` destroys the ledger, and the opener-queue
journal carries **no ledger identity**: `SourceOpenerQueue.Binding` records repository, number,
kind, credential CID, digests, round id and lineage, and nothing that names a ledger, participant,
synchronizer or governor. The reopened journal validates only each row's binding digest and
duplicate round ids. So a row persisted as `proven_open` survives into the next, *different* ledger,
and it is not re-proved there: `tickScoped` does ask the ledger for a proof, but for a
`proven_open` row an **empty** proof is ignored and the persisted state stands, after which
`IntakeBatchDriver` decides `ALREADY_OPEN` from the pre-run persisted state. The next `up` would
then report rounds as already open that its new ledger has never seen, and the chunk would open
nothing. (A `completed` row is stricter and *does* fail closed on an empty proof. That asymmetry is
exactly why `proven_open` is the dangerous case.)

Keeping such a journal has no upside: it cannot be replayed against the new ledger, so there is no
opt-out to keep it.

**`down` clears batch journals behind the same gate as the writers.** Each existing
`babycdf-live_intake-batch-<kind>-<index>-journal` is checked with the same isolated read-only
reader (`journal-reader.yaml` plus `check-journal.sh`) that guards the Intake, Resolver and Executor
journals. A batch registers delegated votes, so its journal can hold a `babycdf-vote-v1-*.intent`
whose receipt is missing; that is precisely what the checker refuses on, and such an uncertain cast
in a batch journal **refuses the shutdown and retains every volume**, exactly as it does for Intake.
Only after the gate passes for every batch journal is anything removed, and the removal scope is
exactly those volumes: the INCREMENTAL, Resolver and Executor journals are excluded by exact name as
well as by the pattern, and `down --volumes` already owns those three.

**The gate checks vote, resolve and execute intents only.** Opener queue rows are deliberately not
gated, because the ledger is destroyed together with the journal: a row describes an opening
against a ledger that will no longer exist, so retaining it could not help anyone, while an
unresolved vote, resolve or execute intent may still correspond to a real submission that needs
reconciliation.

**A running batch refuses `down`.** A batch holds its journal's exclusive opener lock and may have a
submission in flight, so a running `intake-batch` container is never terminated: `down` refuses and
names it. That refusal is checked **before any writer is stopped**, so a refused `down` changes
nothing and the agents keep running; reading `docker ps` needs nothing stopped, so checking first
costs nothing. Only containers that have already exited are removed, with `docker rm` and never
`docker rm -f`, which covers a `run --rm` that was interrupted before Compose could clean up.

**`up` refuses a stale batch journal.** As defence in depth, `up` also refuses to start a fresh
network while any `babycdf-live_intake-batch-*-journal` still exists, for example one left by a bare
`docker compose down` run by hand, which does not load the batch overlay and so does not remove
these volumes. The refusal names the volumes and the reason, in the same shape as the existing
writer-journal refusal.

## Proposal file eligibility

The catalogue still retains every PR. Before either BALLOT or HISTORICAL opening, the existing
paginated `/pulls/{n}/files?per_page=100` evidence must contain at least one `added` or `modified`
Markdown file (`.md`, case-insensitive) anywhere under `proposals/` or `rfps/`, at any depth,
whose basename does not contain `template` (case-insensitive). Modified existing proposal text
is an amendment and qualifies. `renamed` never qualifies, even with content changes; neither do
`removed` or `unchanged`. `copied` and `changed` are excluded because they do not establish the
explicitly required added or modified proposal text.

A complete, well-formed file list with no qualifying change opens nothing and reports
`SKIPPED(not_a_proposal_change)`, visible per source and in the opener summary. Missing status,
malformed entries, fetch errors or incomplete pagination fail closed through the existing
incomplete-evidence mechanism, never as `not_a_proposal_change`. Route selection precedes the
files fetch, so this shared gate runs when the existing list becomes available, before any
opening submission. It makes no additional GitHub request and does not weaken any other gate.
The earlier champion short-circuit still takes precedence where applicable. Milestones are
issues, so are unaffected; already-open or executed ledger rounds are untouched.

## Champion rule: a proposal opens only if someone owns it

A proposal round opens only if the proposal has a **champion**. The champion is the pull request's
GitHub **assignee**. With no assignee there is no champion, and no round opens.

- **One or more assignees counts as having a champion.** The rule asks whether anyone owns the
  proposal, not how many do, so two or seven assignees are the same as one.
- **It applies to proposal PRs, including amending PRs**, each gated on its own assignees. It does
  **not** apply to milestones, which are already gated by an APPROVED parent
  ([below](#milestones-open-only-after-their-parent-proposal-is-approved)). A milestone with no
  assignee still opens once its parent is approved.
- **It gates OPENING only.** It is evaluated where a round would be opened. A round that is
  already open is untouched, and a proposal losing its champion afterwards is an out-of-scope edge
  case, as it is for a parent that loses its champion after approval.

Unchampioned proposals are skipped and counted as `no_champion`, per source and in the catalogue
summary. A batch reports them as `SKIPPED(no_champion)` and still **exits 0**: a proposal nobody
has picked up is not a failure.

**Cost: one request per unchampioned proposal per cycle.** The assignees are read from the **first**
`/pulls/<n>` response and the collection **stops there**, before `/pulls/<n>/files`, the head tree
and the uncached re-read. So an unchampioned proposal costs exactly **1 GitHub request per cycle**
under `admit=all`, instead of the 4 a full collection makes, and **0** under `admit=none`, where a
source with no journal row is not collected at all. Under `admit=new` the cost splits by age: an
unchampioned **new** proposal costs the same **1 request per cycle**, while an unchampioned **old**
one costs **0**, because it is narrowed out before collection exactly as under `none`.
A championed proposal pays nothing extra: the
first response is handed on to the full collection rather than fetched again. Only the assignee
COUNT is retained; a login is personal data and never reaches the durable evidence manifest.

**Nothing is retained for an unchampioned proposal.** This is what makes the repeated re-read safe.
The evidence manifest hashes the collection timestamps, so retaining a batch on every cycle would
write a new `evidence-<hash>.json` each time, nothing prunes them, and `retainEvidence` refuses at
1000 files. That would eventually fail **every** cycle, championed proposals included, with no
recovery. Since no round follows from an unchampioned proposal, no evidence is kept for it.

**The trade-off, stated plainly.** Because the gate now runs before the files are fetched, the more
specific reason no longer wins for an unchampioned proposal: a PR that is both unchampioned and has
an unsafe pin path is reported as `no_champion`, not `unsafe_pin_path`. That is deliberate. Nobody
has picked the proposal up, so the pin problem is not yet actionable, and it is reported as soon as
the PR gains a champion.

**Retryable, and the watermark stays put.** A no-champion skip must never make the source
invisible, so its collection watermark is **not** advanced, exactly as for `parent_pending` and
`parent_absent`. Assignment happens on GitHub, and nothing in this repository establishes that
GitHub bumps a pull request's `updated_at` when an assignee is added: this repository documents
only that a new comment does change it, and that ledger approval does not. Rather than rely on an
unverified assumption, the conservative choice is taken, so when an assignee is added the next
eligible cycle re-evaluates the proposal and opens the round.

**The champion is judged on the snapshot the round would bind.** The short-circuit reads the first
response, while the pin is built from the uncached re-read. If the assignee is removed in between,
the round does **not** open: a proposal unchampioned at the moment its evidence was pinned is never
opened. The opposite race is harmless, because a proposal that gains an assignee simply opens on a
later cycle.

**Opening route and decision eligibility are separate.** Each distinct trusted, coherent
GitVote opens its own `ExternalAuthority` round, active or already closed, on an OPEN or
MERGED proposal. An earlier vote's result never blocks another, and a vote already
cancelled when discovered opens nothing. GitVote rounds open but are not yet imported or resolved in this
slice; the ledger refuses ballots, resolution and execution on them.
Normal authenticated creation does not require a closed results table. MERGED with proven complete GitVote
absence selects `AttestedAuthority` only with the provisioned exact identity and
committed binding. OPEN without GitVote and CLOSED unmerged without GitVote do not open new rounds.
Unknown, incomplete, contradictory, edited, spoofed, duplicate or wrong-subject evidence
stays WAIT, never ordinary fallback. A human `## Vote cancelled`, like an untrusted
closure, is `untrusted_gitvote` WAIT. An edited human comment counts only when its
complete GitHub GraphQL edit history shows no vote evidence in any revision; edited
GitVote comments and missing history stay WAIT. Actual pagination termination and capture gaps
matter; `per_page=100` does not prove completeness.

The opening capability binds the source head and exact proposal/events/comments and
is revalidated against the bound snapshot. Historical decisions have no calendar cutoff.
Existing round policies and milestone semantics are unchanged. Credential/authorization
lifetimes, observed-at future-evidence checks and voting deadlines remain independent.
`BABYCDF_HISTORICAL_CUTOFF` is obsolete and explicitly rejected. Revised authority requires
fresh bootstrap; old deployed contracts retain the old bound and need a separately
authorized transition. No automatic live migration or reset is prescribed.

It is off unless configured. With `BABYCDF_HISTORICAL_OPENING_ENABLED` unset, no proposal is exempt
and this section changes nothing. When enabled, `BABYCDF_HISTORICAL_DECIDER_PARTY` and
`BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID` must both be supplied; a missing or conflicting value
fails closed with a reason rather than defaulting to an identity nobody chose.

**It exempts the assignee requirement and nothing else.** It is not a membership right and grants no
vote. The decider party must be disjoint from the opener and the electorate, so opening a historical
round cannot introduce a voting right; the primary-rights checks, the milestone parent gate and every
ordinary ballot rule are unchanged. Milestones are never historical.

**No attestation is needed to open.** A historical round is opened under `AttestedAuthority` against
a precreated opener-signed `HistoricalRoundBinding` keyed by `(opener, roundId)`; replay follows
opening, never precedes it. A round opened with no recorded attestation closes as `Undecided` and
executes nothing.

**The queue records how a row was admitted, and journal v5.** A row admitted only because the
champion gate was waived is recorded as `historical_only`; every other row is `ordinary`. That
origin is persisted, so the opener journal gains version `babycdf-opener/v5`, written **only** when
some row is `historical_only`. An ordinary deployment keeps writing the v3 or v4 document it wrote
before, and v2, v3 and v4 journals still load. A journal with no origin map loads every row as
`ordinary`: absence is never read as historical, so the restriction can only be present explicitly,
never inferred. A v5 journal is not readable by an older binary, which fails closed as it does for
every other journal version.

The origin records what a row **requires**, not what it is permitted. It is not authorization.

**A held row resumes safely, and only on current authority.** Historical intent is re-established
per cycle from fresh evidence, while queue rows are durable. A `historical_only` row whose round has
no current intent is **blocked before any submission**, with reason `historical_evidence_required`,
so nothing is sent and the row never becomes uncertain. That hold is a liveness state, not a
verdict: the row is re-collected on later cycles, and it is re-admitted only on a genuinely new
capability for the **exact same binding** plus either current held historical intent, or an
independently bound **championed** capability that needs no exemption at all. In the second case the
origin transitions `historical_only` to `ordinary` on that fresh proof, before any submission, and
the round opens as an ordinary ballot round. A changed binding never resumes a held row, and no
stale hint is trusted. Every other blocked reason stays terminal, and rows that are already open,
proven, or uncertain after a lost acknowledgement are untouched: they keep the existing
reconciliation and no-resubmission rules.

A withdrawn replay is reported as `historical_evidence_changed`, a reasoned withhold. It is a
skipped reason, so a batch containing one still exits 0: the evidence was read and found not to
support a replay, which is not an infrastructure failure.

**Journal v5 ordering and an older binary.** The v5 document is written only when some row is
`historical_only`, so a deployment that never enables historical opening keeps writing the version
it wrote before. v2, v3 and v4 journals still load. A v5 journal is **not** readable by an older
binary: it fails closed, exactly as it does for every other journal version. That is the intended
ordering constraint, not a migration path, so a rollback to an older binary must happen against a
journal that binary can read.

**Provisioning the demo decider is opt-in.** Historical variables are scoped to
round-opener and historical-attestor, not the catalogue services, with
disabled defaults for ordinary mode; catalogue lifecycles open no rounds.
Explicit historical startup validates authority and enables only the scoped
opener/attestor settings. `./run-demo.sh up --historical-attestor` provisions the
synthetic decider, validates provisioning JSON and starts the continuous historical
attestor after the importer. Opening remains an explicit worker command; startup
does not capture or open rounds. The importer receives no historical configuration.
See [DEMO.md](DEMO.md) for role-scoped authority and the explicit later-shell handoff.

Current selection: successful `up --historical-attestor` validates JSON, derives
identity and authority and enables opening plus replay. An absent
`BABYCDF_HISTORICAL_PROPOSALS` selects automatic eligible catalogue candidates;
explicitly blank selects none; a nonempty numeric filter optionally narrows
selection. No externally approved list is required. Opening identity is scoped to
opener/attestor; authorization CID/delegate only to attestor. For later standalone
commands, use the validated parent-shell handoff in
[WORKERS.md](WORKERS.md#explicit-historical-handoff-for-a-later-shell-command).

The following external-approval allowlist design is retired, not current
configuration or guidance. Historical design: opening was gated on an externally approved
proposal allowlist (`BABYCDF_HISTORICAL_PROPOSALS`) in ADDITION to the classifier. The gate sits
inside the selection's own classification, so `select` and the bound-snapshot `reclassify` are both
covered and the TOCTOU re-check cannot restore a verdict the allowlist withholds; the collector's
re-check uses the same list rather than its own. An eligible proposal that is not on the list is
ordinary with reason `historical_selection_not_approved` and keeps its champion requirement. An
absent or blank list yields an EMPTY allowlist, so nothing is historical and no historical round
opens, while ordinary collection and ballots are untouched. A supplied but malformed list fails
closed with a reason rather than being silently ignored. One configured list governs opening and
replay alike, so they cannot diverge; enabling opening never enables replay.

**The selection list is not settled.** No proposal list is shipped, defaulted or implied here. The
corpus is still under user review, and the research establishing it is incomplete, so this document
states no expected count of replayed outcomes. A proposal number appearing anywhere in this
repository, in a fixture or in a test, is an example of a shape, never an approved selection.

**Amendments.** An amending PR without a champion opens nothing, and in particular never opens as
a plain proposal: a plain binding carries an empty `amendmentOriginal`, so a later cycle binding
the same `roundId` with the amendment lineage would collide on `RoundEvidenceConflict` and leave
the amendment round blocked for good. An unchampioned side also has no ready pin, which
`VerifiedAmendment.parse` requires for both sides of every entry, so such a manifest is dropped
before parsing instead of aborting the cycle, and its amending sides stay reserved. The manifest
bytes are never rewritten, for the digest reason given in the batch section.

**Lifecycles.** FULL stays catalogue-only. The rule applies wherever rounds open: BATCH, and
INCREMENTAL with `admit=all` or `admit=new`. Under `admit=none` nothing new opens anyway. Under
`admit=new` an unchampioned NEW proposal costs the same 1 request per cycle and opens nothing, while
an unchampioned OLD one costs zero because it is never collected. Delegated votes are unaffected,
because votes are only registered on rounds that already exist.

**Demo impact, stated plainly.** Few `canton-foundation/canton-dev-fund` proposal PRs carry an
assignee, so on the real repository **few proposal rounds will open** and most proposals will be
reported as `no_champion`. That is the rule working, not a fault. A demo that needs proposal rounds
must assign the PRs it intends to open, or use the synthetic fixtures.

## Proposal lineage (informational)

When a proposal opens, Intake says whether it touches files **another proposal round also
pinned**, and the Reviewer repeats that in one sentence when it narrates the round.

**This is informational only, and it is not the amendment mechanism.** It does not bind anything,
does not read or write the amendment manifest, never produces a `VerifiedAmendment`, and never
touches `amendmentOriginal`. A related proposal opens as an ordinary proposal, gets an ordinary
round, and is voted on exactly as it would have been. Round IDs, votes, watermarks and the opening
path are all unchanged. The formal amendment mechanism is unaffected and stays exactly as it was.
If lineage were removed entirely, nothing about what opens or how it is decided would differ.

**The rule.** Proposal X is RELATED to another proposal Y when all of these hold:

- X's pin has at least one file path that also appears in the `ProposalPin.files` of an **active**
  `AgendaRoundReceipt` for Y;
- Y is not X;
- that receipt's source kind is `SourceProposal`.

**Paths only; file status is never consulted.** This is deliberate, and both halves matter.

- It loses nothing worth keeping. If Y's file is already in the tree, X touching that path is a
  modification of Y's work. If Y has not been merged, X *adding* the same path is a competing
  proposal for the same file. Voters deciding X want to hear about Y in both cases, so
  discriminating on status would only discard information.
- The ledger has no status to consult. The Daml file pin is
  `data FilePin = FilePin with path : Text; blob : Text`
  (`impl/daml/Cap/Examples/BabyCdf/SourceAgenda.daml`), and `SourceOpenerLedger.pin` drops the
  status element of the queue's four-field pin when it writes `ProposalPin`. The Reviewer decodes
  what is on the ledger, so a status-dependent rule would be computable in Intake and impossible in
  the Reviewer, and the two would disagree about the same round.

**Renames are invisible, on both sides.** Intake's ready pin carries a `previousPath`; a ledger
receipt does not. Using it would make Intake claim relations the Reviewer could never reproduce, so
it is dropped: only the current path enters the comparison. A file renamed onto another proposal's
path is therefore not reported as lineage. That is a symmetric, deliberate blind spot, chosen so
that **one shared helper (`SourceLineage`) applies the same rule on both sides** rather than two
implementations that disagree.

**The relation is symmetric, and the wording says so.** Nothing available to either side
establishes which round opened first: a receipt carries no opening order, and reading one would be
another ledger query. Two rounds that are open at once and share a path are therefore each
reported against the other, which is correct and is why the sentence says "other proposal" rather
than "earlier". The ordering below is a stable presentation order, not a chronology.

**The Reviewer's set can be a subset of Intake's.** Intake reads active `AgendaRoundReceipt`
contracts, which outlive the proposals they record; the Reviewer has no receipt access and reads
active `AgendaProposal` contracts, which carry the same `sourceSnapshot` and so the same pinned
paths. A round whose proposal has been archived is therefore still visible to Intake and no longer
visible to the Reviewer. Both run the identical rule over the paths each can see, so the Reviewer
may report fewer relations, never different ones.

**Edge cases, as decided.**

| Case | Behaviour |
| --- | --- |
| X shares paths with two other proposals | Both are listed. |
| A chain: Z pinned the path, Y pinned it too, X pins it as well | Every other round holding the path is listed. Lineage is a direct overlap against each active receipt, never a transitive walk, so a chain needs no special handling and cannot loop. |
| Another proposal that never opened a round | Not listed. The ledger is the only authority, and it does not know about a proposal with no receipt. Consulting GitHub instead would cost requests, and the opener's journal is not visible to the Reviewer. |
| X's own other rounds, for example reopened or diverged | Excluded. A round for the same proposal number shares every path with itself, which would make every proposal "related" to itself and say nothing. |
| Milestones | Excluded. A milestone pin is a `DeliveryPin` or `BlockedPin` and has no file paths, and a delivery is evidence about already-approved work rather than a competing claim on a file. |
| More than ten relations | The **first ten in the order below** are named, followed by `+k more`. The count is reported, never silently dropped. |

**Order.** Ascending proposal number, then round ID. This is a presentation ORDER, not a
chronology: it makes the output deterministic and nothing more. Number first because it is the
stable identity a human recognises; the round ID breaks the tie if one proposal somehow holds two
active receipts, which keeps the output stable instead of dependent on ACS iteration order.
Receipt creation time is not used: it is not carried on the receipt, so reading it would mean
another ledger query.

**Cost: zero extra GitHub requests, on both sides.** Lineage is computed from data already in hand.
Intake uses the ready pin it already holds plus **one bounded receipt read per cycle**, reusing the
existing ACS read path; it is one read for the whole cycle, not one per proposal. The Reviewer uses
the agenda events it has already read for the cycle and decodes their pins with the existing
`IntegratedAgendaSnapshot`. Neither side issues a GitHub request for lineage, and the Reviewer
remains read-only: it has no publication path and posts nothing.

**Not persisted.** Lineage is recomputed each time from the ledger, which is authoritative. Nothing
is written to the journal, so there is no new durable state, no new crash window and nothing that
can go stale.

**What you see.** One Intake line per opened or queued proposal that has lineage:

```text
[Intake] LINEAGE proposal=#412 relates_to=[#184 round=canton-foundation/canton-dev-fund/pull/184] shared_paths=1
```

The line carries numbers, round identifiers and counts only. **No file paths, bodies, titles or
digests**: the count is what a reader needs, paths are attacker-influenced source content, and a
line naming them could not be bounded. It goes through the existing `oneLine` escaper, so a hostile
round identifier cannot split or forge a second log record. The Reviewer's sentence names the other
proposals and states that the round is still an ordinary proposal.

**Path comparison is exact and case-sensitive.** `proposals/a.md` and `proposals/a.md.bak` are
different files, as are `proposals/a.md` and `a.md`, and as are `proposals/A.md` and
`proposals/a.md`. There is no prefix, directory-ancestor or case-insensitive matching: the pinned
path strings must be equal. A prefix rule would relate a proposal to every file beneath a shared
directory, and case folding would depend on a filesystem convention Git does not share.

**If the receipt read fails, lineage degrades and opening does not.** An unavailable read is
reported once per cycle as `[Intake] LINEAGE unavailable: <reason>`, no relation is claimed for
that cycle, and every proposal still collects, enqueues and opens exactly as it would have. Saying
nothing would be worse than saying nothing useful: no relation reported would otherwise be
indistinguishable from genuinely having none.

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

That permanence has a consequence worth stating plainly. `REJECTED` is treated as
final, and the gated milestone's own collection watermark advances with it. If the
parent is later proposed again in a second round and that round IS approved, the
milestone is already marked unchanged, so INCREMENTAL does not reconsider it and the
milestone stays closed until the milestone's own GitHub `updated_at` moves. Approval
happens on the ledger and never touches GitHub, so nothing in the second round's
success changes that timestamp by itself. Re-opening such a milestone needs an actual
GitHub-visible update to the milestone source, or an explicit FULL run, which
deliberately recollects regardless of watermarks.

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
no workflow choice archives `ApprovedGrantProposal`. Daml's built-in `Archive`
choice still exists for that template, so this is a statement about the workflow,
not a ledger-level impossibility.
`REJECTED` needs positive evidence, a
Grant receipt seen before the later calls with no proposal, no affirmative execution
and no approval found after it; a parent with no receipt yet is `ABSENT`, which is
retried. An `ApprovedGrantProposal` whose own subject disagrees with its snapshot is
never treated as approval: that parent is held `ABSENT` with a one-line diagnostic,
and the cycle continues for every other milestone.

## Separate resolution and execution services

The cataloguer keeps only catalogue actions. Separate round-opener and
vote-importer workers own opening and delegated casts respectively. Resolver and Executor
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
issues whose title contains the word `milestone` (case insensitive) are milestone
candidates; PR mirrors and ordinary issues are excluded. Parent resolution uses either
`<project> #<proposal> - Milestone <k>: <text>` or the legacy
`<project> [#]<proposal> Milestone <k>[: <text>]`. A legacy title links to its
parent only through exactly one body trailer
`_Originally posted by @<user> in https://github.com/canton-foundation/canton-dev-fund/issues/<proposal>#issuecomment-<id>_`
that ends the body (only whitespace may follow) and whose proposal equals the
title's number; a title number never links alone. Proposal numbers longer than
18 digits are not recognized. When a single valid final trailer is present on a
current title it must agree too; a current title with two trailers or a malformed
or foreign trailer is still accepted by its title. A current title whose trailer
disagrees, or a milestone whose parent would be itself, is retained unresolved
with no parent and empty link evidence. The same applies to unrecognized title
formats and missing legacy trailers. Retained unresolved candidates are counted
per source page and logged by number with a stable resolution reason
(`milestone_title_unrecognized`, `milestone_parent_mismatch`,
`milestone_parent_trailer_missing`, `milestone_parent_self`); the page still
commits. An established non-null parent is immutable: an observation of the same
milestone with a different or missing `parentPR` writes no revision, keeps the earlier credential and
is logged as `milestone_parent_changed` by number, without failing the sweep.
Body edits that keep the parent still produce a normal revision. See `../java/SOURCE-RUNTIME.md` for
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

This revised user-authorized specification supersedes the published run-scoped Stage-1 proposal where inconsistent. The delegated-vote adapters below have offline unit and loopback-transport coverage: `IntakeActions`, `DelegatedVoteScanner`, `DelegatedVoteTopics`, `DelegatedVoteEvidence`, `DelegatedVoteCommand`, `DelegatedVoteJournal`, `DelegatedVoteRpc` and `DelegatedIdentityFile`. Current production composition selects explicit worker roles; vote import belongs to `--worker-role vote-importer --rounds ...`. Bare `--integrated-demo` and `--automatic-source` are retired bundled entrypoints and are rejected. Catalogue lifecycle flags do not enable vote import. See [WORKERS.md](WORKERS.md) for supported operator commands. No Daml, DAR or packaging change accompanies it, and no live run has been performed: participant acceptance and full-flow integration remain pending, and Stage 8 Brani/KB alignment is a separate pending obligation before feature acceptance. See `../java/SOURCE-OPENER.md` for the exact wiring and its stated limits.

**Action 1: catalogue and open.** The opener discovers and ingests proposals and milestones and opens eligible vote topics under existing conditions. This action is independent of delegation: missing collective consent or expired credentials must not gate cataloguing or topic opening. No fixed or curated list limits needed discovery; pinned `proposal-184`, `milestone-540` and demo subject blobs describe the existing static demo only.

**Catalogue lifecycle correction.** Historical opening/replay keep their explicit enable and
authority settings. An absent `BABYCDF_HISTORICAL_PROPOSALS` discovers candidates from the
completed catalogue; an explicitly blank filter selects none, and malformed filters fail
closed. Process every 1-based `INTAKE_BATCH_INDEX`, including skipped chunks, with gradual
chunk sizes. Batch replay uses that batch's actual selected membership and authoritative
round pins; existing attestations are reused on restart. A complete closed-unmerged source
with no assignment/voting history and no prior ledger round or decision is persisted as
catalogue-only `closed without vote`. It creates no round, ballots, voting rejection, or
approval. Incomplete history stays reasoned pending. This is separate from the pending
GitVote zero-reaction verdict described below. See `../java/SOURCE-OPENER.md` for limits.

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
