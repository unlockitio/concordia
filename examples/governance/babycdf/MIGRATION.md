# BabyCDF gov-interfaces baseline

Source-dated rounds S1: the round `policy` enum is replaced by an `authority` variant
(`LedgerAuthority`, `ExternalAuthority`, `AttestedAuthority`, each with a terms record) plus a
`counting` rule pinned on the receipt. A missing or unknown authority now fails closed and
blocks the resolver scan; nothing defaults to the ledger count. `ExternalAuthority` was not
openable in S1. Resolutions and `SourceAttemptOutcome` now
record `tally`, `closeReason`, `trigger` and `resolvedAt`. The wire encoding changed, so a fresh
ledger is required.

Independent GitVote rounds: every distinct trusted GitVote now opens its own
`ExternalAuthority` round, with id `<repo>/pull/<n>/vote/<creation comment id>` for proposals
and `<repo>/issues/<n>/comments/<vote command comment id>/vote/<creation comment id>` for
milestones. `closesAt` is now `Optional Time`: it equals the source close time, and is empty
while the source vote is active. These rounds are not yet imported or resolved; the ledger
refuses ballots, resolution and execution on them. The wire encoding changed again, so this
also requires a fresh ledger. Durable subject-level effect deduplication is a prerequisite
for enabling External resolution later.

New ballot and historical openings require an `added` or `modified` Markdown file (`.md`,
case-insensitive) at any depth under `proposals/` or `rfps/`, with no `template` in its basename
(case-insensitive). Modified amendments qualify. Renamed files never qualify, even with content
changes; removed and unchanged files do not. Copied and changed do not establish the required
addition or modification and are excluded. The existing paginated files fetch is reused with
no extra request. Complete nonqualifying lists report `not_a_proposal_change` in the log and
summary; incomplete or malformed lists fail closed, never as that exclusion. Catalogue ingestion
still keeps every PR. Milestones and already-open or executed rounds are unchanged; other gates remain.

Proposal opening now uses a separate evidence-bound capability, not the historical
decision classifier's evidence proof. Each distinct trusted GitVote on an OPEN or MERGED
proposal, active or already closed, uses ExternalAuthority; one already cancelled when
discovered opens nothing. MERGED with complete proven absence uses AttestedAuthority
with exact provisioned identity and committed binding. OPEN without GitVote and
CLOSED unmerged without GitVote do not open; uncertain evidence waits. Already-opened policies are unchanged.

Historical calendar cutoffs are removed from Java decisions and the revised Daml authority
schemas. New provisioning JSON has no `historicalBound`; bound-bearing legacy artifacts are
explicitly unsupported, never reused as revised authority. `BABYCDF_HISTORICAL_CUTOFF` is obsolete
and rejected rather than ignored. Credential/authorization lifetimes, observed-at future-evidence
checks, voting deadlines, source bindings, exact digests and uniqueness guards remain.

Use a fresh bootstrap for revised authority. Old deployed contracts retain their old package
schema and bound; this code does not mutate or upgrade them. Any transition needs separate
authorization and package-specific planning. No automatic live migration, journal cleanup or
reset is prescribed. Offline legacy-artifact tests establish diagnostics, not contract upgrade
compatibility.

The foundation notes below are historical. Current runtime has separate Intake,
Reviewer, Resolver and Executor services. Startup runs bootstrap, delegation setup
and publication, one-shot Intake FULL with a checkpoint, then bounded first-cycle
readiness for Resolver and Executor, then Reviewer and Intake INCREMENTAL together.
There is no per-round review gate: resolution may precede review. Reviewer only
reviews rounds without a conclusive ledger decision. Manual steps vote only;
Resolver and Executor include Architecture. See demo/DEMO.md and demo/INTAKE.md.
No live acceptance of this revision has been performed.

Milestone `AgendaExecution` now requires an active `ApprovedGrantProposal` target
for its copied parent PR before creating `ApprovedMilestone`. The target key is
`babycdf-approved-grant:https://github.com/canton-foundation/canton-dev-fund/pull/<number>`
with the execution opener as its authority. The snapshot pins the parent number
as `AV_Int` state and leaves the CID unpinned; no active approval is required
before voting. Executor selects the matching active approval at execution time,
and Daml independently fetches its typed contract and checks opener and parent
lineage. Grant and architecture execution, admission, and Step 5 bindings are
unchanged. This protects the `AgendaExecution` path only: an authorized direct
create of `ApprovedMilestone` remains possible because its pure ensure cannot
fetch a parent. Historical copied evidence still outlives source authority.

Target branch source: `f516b8dfd2f5bd48662302d6d87c26a9ddc2b739`.
SDK 3.5.11, LF 2.3, existing dpm 1.0.22. BabyCDF stays outside root
multi-package.yaml. No live deployment, payment, beneficiary mint or
Foundation authority is implied; Java CouponAllocation stays BLOCKED.

## Adopted contracts

- VoteRecordV1/IsVoteRecord replace BallotV1/IsBallot. OwnerId keys use
  partyAsOwnerId, and tri-state votes retain exact Yes/No AnyValue encoding.
- VoteTopicV1 exposes proposer OwnerId, pinned subject Reason, action and
  voting close/effective times. The generic cast requires the invited ballot
  CID in ExtraArgs.context `babycdf/invited-ballot`. It checks topic/caster,
  then exercises consuming CastAgendaVote on that contract. Missing invitation,
  replay of the consumed CID and recasting the replacement voted record fail.
  This follows BabyDso's pattern of adapting a topic cast to its existing
  consuming typed cast choice rather than creating an independent record.
- VotingRightsV1 exposes unit VotingRight values with the holder as sole
  caster, without weakening credential issuer/holder/consortium/validity,
  registration checks. Opening binds one checked right per primary; each
  consuming cast checks that bound right at ledger time.
- ResolverV1 adapts generic casts through `babycdf/proposal` and the invited
  ballot context. Generic resolve receives a signed AgendaResolverRequest CID
  under `babycdf/request`, containing the typed proposal reference and explicit
  `AgendaClosure`. Ordinary callers send `BallotClosure`; historical grant replay
  sends `HistoricalClosure` with optional recorded attestation and no ballots.
  The resolver delegates to strict ResolveAgenda and archives the request on
  success.
  Historical rounds copy a precreated opener-signed `HistoricalRoundBinding`
  into the receipt at opening, checking its credential's party, GitHub ID and
  consortium. The binding is keyed by `(opener, roundId)` and contains only
  decider party, positive GitHub ID and credential CID; its ensure rejects an
  empty round ID or the opener as decider. Only the opener can create this
  assertion. It pins expected identity, not a manifest, new outcome policy or
  proof of recording-choice provenance. A revoked credential cannot be fetched
  for a new opening; prior opened rounds retain the copied identity. Historical
  opening additionally requires the approved hythloda GitHub ID `51727488`
  (`historicalDeciderGithubId`, explicit user design) and ledger time within
  `issuedAt <= now < expiresAt`. Expiry after opening does not invalidate recorded
  evidence at closure. Closure compares recorded identity references without fetching the
  credential or authorization, so revocation does not erase prior evidence.
  The opener-signed attestation remains an assertion, not proof of choice provenance.
  Receipts expose the pinned policy to the opening electorate so direct casts can
  read and refuse historical rounds before touching voting credentials.
  Resolution/proposal/action, actors, full electorate and windows remain checked.
  Credentials are checked at opening and cast, never fetched at resolution.
  Expiry or revocation after a valid cast does not invalidate its durable vote.
- Ordinary and amendment opening atomically create five keyed ABSENT ballots.
  `InviteBallots` returns those existing ballots, including replacement cast CIDs,
  without creating another set. No Resolver or Executor service is added here.

Helper mapping: consumeBallots -> consumeVoteRecords; votersEligible ->
validVoteRecordVoters; distinctVotersAmongBallots -> distinctVotersAmongVoteRecords;
ballotSignedBy -> validVoteRecordSignatories; consumableBy -> validConsumers;
votesDecodable -> validVotes; presentedTargetsMatchSnapshots ->
validTargetsForSnapshots; fetchWeightsFromOneContract ->
fetchVotingRightsFromOneContract. Manifests depend on governance-types,
vote-record, vote-topic, voting-rights and resolver DARs, not the removed ballot
DAR. Execution retains conflict-safe snapshot merging, exact targets,
authentic checked fetch, unchanged version/baseVersion and affirmative outcome.

Quorum is unchanged:
`Count.decide (Count.atLeastPresent 3) (Count.shareOfVotes 1 2)`.
Proposal blob remains `f591787a772848e4537aba5d8ba02be1764647da`.
Advisers remain excluded. Duplicate contract issuance is not globally prevented:
opening binds one right per primary and resolution checks the exact ballot electorate;
this is not a global uniqueness or completeness registry.

## Dependencies and commands

From Concordia root, using an approved external temporary directory:

```sh
BABYCDF_BUILD_ROOT=<approved-temp> sh examples/governance/babycdf/prepare-dependencies.sh
```

Both pinned commits must already exist locally; the script never fetches or
installs. Credentials source is CIPS
`8e36c20e5106014efb8348f749d9535afbc48921`, project
cn-credentials-standard/demo/interface. Its exported manifest stays SDK
3.5.11/LF 2.2. Metadata DAR SHA-256 is checked against
`455eb160cb5abd4ae9918a6fbb9dad471f721adda39f0e5c76feef08d05637fc`.
Credentials package ID is checked as
`71cd9032bcba882996ea7c36b02d677ae05c4b9b83327e1a5e2f412caddad409`,
not a timestamp-sensitive ZIP digest. Git archive and extraction are separate
checked commands; source exports remain available for inspection.

Splice DAR and the single vendored testing Parameters module originate from
Concordia `ac556495684c0c713f6752763b483110ab167935`. Splice DAR SHA-256:
`bcfcd6a9250172a8384d1326a2990b374c66a367ca7d4120b243aecfd372761e`.
Its package ID is
`fb10433a48c24f30076a7aee03a3e314b7ab02fe9a22e2069e3af92d2b6ac88a`.
The upstream Splice revision is unverified. No external DAR was modified.
The testing module retains its original license. No auction DAR is required.
Direct splice-util 0.1.9 coexists locally with embedded 0.1.7, demonstrated by
demo compilation and coupon script execution, not asserted interchangeable.

Build CAP prerequisites normally; then from outside any aggregate project:

```sh
cd "$BABYCDF_BUILD_ROOT"
DAML_PACKAGE="$CONCORDIA_ROOT/examples/governance/babycdf/impl" dpm build --enable-multi-package=no
DAML_PACKAGE="$CONCORDIA_ROOT/examples/governance/babycdf/demo" dpm build --enable-multi-package=no
DAML_PACKAGE="$CONCORDIA_ROOT/examples/governance/babycdf/demo" dpm test
```

## Validation and limitations

The correction round reruns all six BabyCDF scripts, Java's 21 tests,
governance unit 26, ledger 4 and BabyDso 15, with raw outcomes reported in the
implementation handoff rather than relying on prior-branch counts. Coverage
includes consumed vote records, sequential same-baseVersion agendas with stale
execution rejection, generic cast invitation/repeat checks, generic resolver
negative paths and request consumption/replay. ProposeAgenda arguments and
EffectiveRule payload labels are unchanged. The Java fixture constant is
repinned to current RuleVote bytes:
`dbf9506fb19643a0baa7f028ca348ea662d133a2451212329ae4417a0db698db`, after ReviewClause gained its voted text criterion
(criterion, requiredPhrases, forbiddenPhrases). The digest guard rejected the
stale pin until it was explicitly repinned, which is the intended behaviour.
No historical fixture pin or prior-branch test result is
presented as current proof. Fresh independent review is required before any
separate commit authorization.
