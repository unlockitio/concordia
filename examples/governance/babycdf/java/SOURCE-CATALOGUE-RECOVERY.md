# Source catalogue adapter recovery

## Credential schema v2 (S1a)

Source observations now use the impl `SourceObservationCredential` template,
keyed by `(opener, repo, number)`, implementing Credential and RegisteredCredential.
Only the raw UTF-8 body SHA-256 is retained in durable catalogue observations;
raw bodies never enter durable catalogue command payloads, contracts, journals or
logs. Transient HTTP/JSON parsing and separate Reviewer evidence fixtures are
distinct from durable catalogue state. SourceItem in immutable legacy/rejection
fixtures is intentional evidence of the rejected old schema. Fingerprints hash the fixed canonical v2 JSON array,
including version and previous credential fingerprint, excluding receipt time.
The factory validates the complete credential/registration mapping and derives
revision lineage from the fetched old keyed credential atomically. The opener is
the issuer/trust anchor and may also create assertions directly: a direct v2 with
a well-formed previous digest does not prove a real predecessor. RegisteredCredential
is NOT evidence of factory issuance. Template invariants apply the pinned CIP
issuer-in-anchorers and structural helpers, unique anchorers/holders, required
types and one subject; signatories derive from anchorers plus holders. Default
Archive remains available. S1b must compare fingerprint/version to the copied pin,
not infer ledger-verified lineage from the registered view.

Checkpoints explicitly require schema `babycdf-source-observation/v2`. New markers
use `babycdf-source-v2-<sha256>.intent|receipt`. Legacy checkpoints and legacy
`babycdf-source-<sha256>` intents fail closed: retain them for independently
reviewed reconciliation; do not delete, reinterpret, replay, or bypass them.
Receipt binding remains over the original exact intent bytes. No batch replay
is introduced. Credential-bound agenda semantics are deferred to S1b.

Only INCREMENTAL and explicitly requested FULL (`up --full`) write the catalogue.
BATCH reads existing credentials and waits for `completedFullGeneration >= 1`,
even while another sweep is in progress. Its default wait is 600000 milliseconds,
configurable with `INTAKE_BATCH_CATALOGUE_WAIT_MILLIS` (1..3600000). On timeout it
exits 4 (incomplete), asking the operator to start `up` or INCREMENTAL; it never
creates a checkpoint or submits catalogue batches. FULL completes before the
startup script starts INCREMENTAL.

An unconfirmed submission is never resubmitted. Proof lookup waits up to 30 seconds
for ledger end to advance beyond the intent's stored begin offset, polling every
250 milliseconds, then validates retained transaction effects and historical ACS.
A matching transaction writes a CONFIRMED receipt. INCREMENTAL defers only typed
CatalogueUncertainException acknowledgement uncertainty, with a single-line
exception-type diagnostic, continues opener maintenance and votes, and reconciles
again on its next cycle. Other catalogue IO and runtime failures remain fatal.
Catalogue reads, including UNAVAILABLE and DEADLINE_EXCEEDED reads, are not
recoverable acknowledgements; their original causes are retained. The source
sweep runs before vote composition so a fatal read stops before maintenance or votes. On restart,
receiptless committed intents are reconciled before any new catalogue scan;
absent evidence still prevents catalogue writes, without authorizing replay.
The 15-second submit deadline is unchanged: available incident timing does not
establish a safe replacement latency bound for batches of up to 50 credentials.
A timeout is an acknowledgement uncertainty, never evidence of rejection.

Its journal must be an
existing private, non-symlink directory dedicated to one opener/package/repository.
Do not edit, delete or transplant journal records to make a submission retry.

An exclusive intent is durable before submission. A crash between intent creation
and RPC cannot distinguish non-submission from a lost response: reconciliation is
mandatory, and absent transaction evidence blocks catalogue writes. Historical ACS pruning
also blocks proof; current ACS is not a substitute. Preserve the journal and obtain
retained participant transaction/history evidence before an independently reviewed
operator recovery. There is no automatic or exposed batch retry command in this slice. The sole
exception is initial keyed checkpoint CREATE: an existing intent may resume only
its identical serialized request/command ID. The ledger key prevents a second
checkpoint; authoritative key/CID readback resolves an existing or racing create.
Batch CommitBatch intents never receive this exception.

A definite gRPC rejection writes a REJECTED terminal record and leaves the ledger
cursor unchanged. It is not confirmation and deliberately blocks a subsequent scan.
Correct authorization/payload problems and arrange explicit reviewed recovery;
restarting is not a retry authorization. Uncertain errors never write rejection.

Settled rejection is the only automatic terminal outcome for a receiptless
CommitBatch intent without transaction proof. Reconciliation reads ledger end once
and writes a settled REJECTED record only when all of these hold at that end:

1. Ledger end is strictly after the intent's begin offset, and the bounded
   GetUpdates read from begin (exclusive) to end (inclusive) completes without
   any transaction carrying the command ID. A transaction that exists but does
   not attest is uncertainty, not absence.
2. The SourceCheckpoint the intent consumes is still the active checkpoint at
   that end. CommitBatch is consuming, so an applied batch would have archived it.
3. The command completion stream for the intent's user and party, read from the
   begin offset, reaches an OffsetCheckpoint at or past that end within 10,000
   responses, and contains exactly one completion for the command ID. That
   completion has gRPC status ABORTED, no update ID, matching user and actAs, an
   offset within the window, and an error ID on the allowlist. The allowlist holds
   only LOCAL_VERDICT_TIMEOUT. Every other error ID, status, a stream past the
   response bound, or a stream that fails or ends early keeps the intent pending.
4. The intent's own deduplication duration is at least the 24h the adapter submits,
   and the OffsetCheckpoint's synchronizer record time is strictly later than the
   completion's record time plus that duration. Local wall-clock time is never used.

What this evidence does and does not establish. LOCAL_VERDICT_TIMEOUT is a
participant-side rejection after the request was sequenced, so the sequencer
max_sequencing_time bound does not apply to it. Canton does not document that a
failed completion can never be followed by a commit of the same submission, nor
that deduplication expiry prevents late acceptance; deduplication only rejects
duplicates of successful completions. Condition 4 therefore only guarantees that
the participant no longer deduplicates this command ID; it is not a finality proof.

The backstop is the ledger itself. CommitBatch consumes the exact checkpoint CID
recorded in the intent, and every rebuilt batch consumes the active checkpoint, so
at most one batch against a given checkpoint can ever commit. If the settled batch
nevertheless landed late, its effects are on the ledger and the next cycle follows
the ledger's new checkpoint; a rebuilt batch still bound to the old CID fails.
That failure is either a definite rejection with an ordinary REJECTED record or an
unconfirmed submission, and neither can settle because the consumed checkpoint is
no longer active, so both block for the operator. The
settled record is local adapter state, not a ledger fact: it releases the journal
gate, it is never returned as proof, and it does not claim the command cannot apply.

The settled record keeps the gRPC code and is bound to the exact intent hash. It
carries begin, end, completion offset, completion checkpoint offset, the error ID,
both record times and the active checkpoint CID as evidence. The intent is never
resubmitted. The next cycle rereads the active checkpoint and discovers a fresh page
as if the batch never existed. If that page derives a settled command ID, the
engine moves to a distinct derived ID; at most 16 command IDs, the original and 15
derived, are considered per checkpoint/page, after which the cycle fails for the
operator. The completion stream is cancelled once it has been read.

Any condition that cannot be shown keeps the intent pending and blocks catalogue
writes as before: archived or changed checkpoint, ledger end at or before begin,
an incomplete or erroring update or completion read, a missing, duplicate,
successful or non-allowlisted completion, or a deduplication window that is still
open or shorter than submitted. Those cases, unsettled definite rejections, pruned
history and legacy intents still need independently reviewed operator recovery.
Initial keyed CREATE intents are outside this rule; key/CID readback continues to
resolve them and they never receive a receipt.

Rollback: a binary without this rule rejects a settled REJECTED record as an
invalid receipt and stops. Do not run an older Intake against a journal that
contains settled records; do not edit or delete them to make it start.

CONFIRMED receipts are compact trusted local completion status, bound to the exact
intent hash, transaction offset and update ID. They prevent checkpoint() from
rescanning completed history. They are never returned as Proof: proof() fetches
bounded ledger transactions and historical ACS again. The journal is not a defense
against an attacker with write access to the adapter's local state.

Reads have 15-second deadlines, 10,000-response and 20MB aggregate caps. Checkpoint
queries request only SourceCheckpoint. Item queries request impl SourceObservationCredential separately;
this implementation scans bounded ACS, not unlimited/key-paginated inventory.
Exceeding a cap fails closed, never returns an empty inventory. A future scalable
key lookup implementation is required beyond these bounds.

Serialized command intents are limited to 1,000,000 bytes including the offset.
Body text no longer contributes to that limit. Oversized encoded commands are
still rejected before persistence/submission. The caller must split the page while preserving its
uncommitted remainder and cursor; automatic splitting is not implemented here.
No ledger-clock claim is made for source observation receipt timestamps.

Journal scanning stops at 10,000 intents. Rotation is not automated. Before that
limit, an operator may plan a new journal only after validating every old intent's
terminal outcome against ledger evidence and rereading the authoritative checkpoint;
retain the old journal for audit. No pending/uncertain or definitely rejected batch
may be bypassed through rotation. NOT_FOUND is not blanket permission to use a fresh
journal: checkpoint absence/current-key state and the particular rejected command
must be independently reconciled first. Do not delete markers as a retry mechanism.
A persistence failure proven to leave no intent marker is PreTransmission and the
engine can retry a fresh cycle; any partial/existing marker remains uncertain.
