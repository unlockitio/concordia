<!-- SPDX-License-Identifier: Apache-2.0 -->

# Concordia — Canton Allocation Primitives (CAP)

> **Status — active development (pre-release).** Interfaces and design docs are
> in place and evolving; APIs and package layout may change without notice
> until the first tagged release.

Concordia is the reference implementation of **Canton Allocation Primitives
(CAP)** — an open-source [Daml](https://docs.daml.com) interface library for
privacy-preserving, multi-party allocation and decision workflows on the
[Canton Network](https://www.canton.network).

CAP targets the class of coordination problems where multiple parties submit
private inputs, a rule resolves those inputs into an outcome, and the outcome
triggers a downstream executable action — atomically, with on-ledger authority.
Auctions and governance are the two worked instances.

## Milestone 3 — Governance Module Expansion

M3 adds weighted voting to `cap-governance`: helpers for weighing vote records
and counting them, helpers for checking targets at execution, and a weighted
voting flow built on them.

| M3 deliverable | Where to look |
| --- | --- |
| Weighted-vote implementation | [`examples/governance/babydso/impl`](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/babydso/impl) (as delivered; removed from the branch) — weights read by [`VotingRights.daml`](cap-governance/utils/daml/Cap/Governance/Utils/VotingRights.daml) (`HasWeights`) and given to the mechanism by `finalVotes` in [`Close.daml`](cap-governance/utils/daml/Cap/Governance/Utils/Close.daml) · [sequence diagrams](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/DEMOS-happy.md#babydso) |
| Quorum, threshold, and approval logic for supported governance formats | [`Mechanism.daml`](cap-governance/utils/daml/Cap/Governance/Utils/Mechanism.daml) (`VoteMechanism`, `Verdict`, `byzantineQuorum`) and the Splice vote in [`Mechanisms/Splice.daml`](cap-governance/utils/daml/Cap/Governance/Mechanisms/Splice.daml) |
| Downstream execution hooks for approved proposals | `ExternalAction` and `Timelock` in [`ExecutionV1`](cap-governance/execution/daml/Cap/Governance/ExecutionV1.daml) · target checks in [`Execute.daml`](cap-governance/utils/daml/Cap/Governance/Utils/Execute.daml) · drift checks in the BabyDso flow: [`BabyDso/ExecutionDemo.daml`](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/babydso/demo/daml/Cap/Examples/BabyDso/ExecutionDemo.daml) (as delivered; removed from the branch) |
| Daml Script and sandbox integration tests for supported governance formats | [`babydso/demo`](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/babydso/demo) (as delivered; removed from the branch) and [`private-majority-vote/demo`](examples/governance/private-majority-vote/demo) — [how to run](#running-the-demos) · [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) — [how to run](#on-a-canton-sandbox) · library tests in [`cap-governance/tests`](cap-governance/tests) |

M3 tracks as [issue #540](https://github.com/canton-foundation/canton-dev-fund/issues/540).

## Milestone 2 — first executable slices in both proving domains

M2 adds one reference format per domain,
built on the same `cap-core`, each running as Daml Script and against
a Canton sandbox.


| M2 deliverable | Where to look |
| --- | --- |
| Majority-vote reference slice on `cap-core` | [`examples/governance/private-majority-vote`](examples/governance/private-majority-vote) — [sequence diagram](examples/governance/private-majority-vote/README.md#happy-path) |
| Sealed-bid auction reference slice on `cap-core` | [`examples/auctions/sealed-bid-first-price`](examples/auctions/sealed-bid-first-price) — [demos](examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Private ballot handling demonstrated | `privateMajorityVote` in [`PrivateMajorityVote/Demo.daml`](examples/governance/private-majority-vote/demo/daml/Cap/Examples/PrivateMajorityVote/Demo.daml) (rewritten for the current cap-governance) |
| Private bid handling demonstrated | `whoSeesWhat` — [auction demos](examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Daml Script demos for both slices | `.../private-majority-vote/demo`, `.../sealed-bid-first-price/demo` — [how to run](#running-the-demos) |
| Sandbox integration tests for both slices | [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) — [how to run](#on-a-canton-sandbox) |



M2 tracks as [issue #539](https://github.com/canton-foundation/canton-dev-fund/issues/539).

## Milestone 1

| M1 deliverable | Where to look |
| --- | --- |
| Design document for `cap-core` | [`DESIGN.md`](DESIGN.md) |
| First-release scope and out-of-scope items | [`SCOPE.md`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/SCOPE.md) (as delivered; removed from the branch) |
| Extension points for downstream modules | [`POST-RELEASE.md`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/POST-RELEASE.md) (as delivered; removed from the branch) |
| Prototype of a typical workflow on Canton sandbox | [`examples/governance/babydso`](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/babydso) (as delivered; removed from the branch) |

M1 tracks as [issue #538](https://github.com/canton-foundation/canton-dev-fund/issues/538).

## Architecture at a glance

Concordia has three tiers: a domain-agnostic core and two domains built on it.
CAP defines an interface only where code works with a contract whose template it
does not know at compile time. Everything else is stored types and helpers.

- **`cap-core`** — what both domains share. It defines no interfaces.
  - **authentic-id**: `AuthenticId` and `signatoriesId`
    (`cap-core-authentic-id-v1`). The checks on ids,
    `validateSignedByIdAuthorities` and `validateContractHasId`, are in the
    module `Fetch` of `cap-core-utils`.
  - **identity**: the module `Identity` in `cap-core-utils`. An identity is a
    `Text`, and a mapping lists the parties that act for it
    ([0036](docs/decisions/core.md#0036-an-identity-is-a-text-with-explicit-acting-parties)).
  - **resolution**: `ResolutionInfo` (`cap-core-resolution-v1`), and the module
    `Resolution` (`requireResolvedBy`, `fetchGroup`).
  - **fraction**: `Fraction`, its `Ord` instance, `validFraction` and
    `validateIsInUnitInterval` (`cap-core-fraction-v1`), for thresholds stored as a share of the eligible
    voters.
  - **base** (`cap-core-base`): `Checks`, `Authorization`, `Time`, `Fetch`,
    `AnyValue` and `Optional`, which use no cap-core type.
- **`cap-governance`** — four frozen packages, one module each, and one
  utility package ([0020](docs/decisions/layout.md#0020-the-packages-of-cap-governance)):
  - **`cap-governance-execution-v1`** (`Cap.Governance.ExecutionV1`): the
    `Target`, `Timelock`, `PendingEffect` and `ExternalAction` interfaces, `Snapshot`,
    `ExecutionTerms`, `ActionId` and `ExecutionTiming`. The other packages
    depend on it.
  - **`cap-governance-vote-v1`** (`Cap.Governance.VoteV1`): the `VoteRecord`
    interface with `ResolutionInfo`, `Vote`, `VoteSchedule`, `CastVote`,
    `Reason` and `VoteResult`.
  - **`cap-governance-resolver-v1`** (`Cap.Governance.ResolverV1`): the
    `Resolver` interface.
  - **`cap-governance-voting-rights-v1`** (`Cap.Governance.VotingRightsV1`):
    the `VotingRights` interface.
  - **`cap-governance-utils`**: every helper, in one module per kind of app
    code, and one for reading voting rights. `Cap.Governance.Utils` re-exports
    all six:
    - `VoteRecord`: the vote record template and the choice that creates it
      (`HasActionId`, `IsVoteRecord`, `HasVoteActions`, taking snapshots);
    - `Mechanism`: a mechanism author (codecs, vote checks, `VoteMechanism`,
      thresholds);
    - `Cast`: the cast choice (`fetchVoteRecordForCast`, `validCast`);
    - `Close`: the closing choice (`fetchVoteRecords`, the `expectSame*`
      checks, `decodeVotes`, `finalVotes`, `expectFinalOutcome`);
    - `VotingRights`: a closing that reads the weights from voting rights
      contracts (`HasWeights`, `fetchSummedWeights`, the instances on
      `VotingRights`);
    - `Execute`: the code that executes an action: `ExternalAction`,
      `Timelock` and target templates (`HasState`, execution checks, drift
      policies, target checks).

    Each mechanism is a module under `Cap.Governance.Mechanisms`. The first
    is the Splice vote.
- **`cap-auctions`** — the `TradeProposal`, `BidProposal`, `Bid`,
  `SingleLotQuotesBid` and `Settlement` interfaces, the shared types in
  `cap-auctions-auction-v1`, and the utility package `cap-auctions-utils`.
  `Cap.Auctions.Utils` re-exports one module per kind of app code: `Terms`,
  `Allocations`, `TradeProposal`, `Bid`, `Close`, `Settle`, `Clearing`,
  `SingleLot` and `Clock`. Each pricing rule is a module under `Cap.Auctions.Mechanisms`.
  Settlement composes with the Token Standard V2 rather than restating it.

A format author writes its own templates (resolver contract, vote records, bids) and uses
the helpers it needs. CAP sits above Canton's asset and settlement layer.

## Repository layout

```
concordia/
├── cap-core/                          # Tier 1: domain-agnostic
│   ├── authentic-id/types             #   AuthenticId, signatoriesId
│   ├── resolution/{types,utils}       #   ResolutionInfo; requireResolvedBy, fetchGroup
│   ├── fraction/types                 #   Fraction (Ord by value), validFraction, validateIsInUnitInterval
│   ├── base/                          #   Checks, Authorization, Time, Fetch, AnyValue, Optional
│   └── tests/{unit,ledger}
├── cap-governance/                    # Tier 2: governance
│   ├── execution/                     #   Target, Snapshot, Timelock, PendingEffect, ExternalAction, ActionId, ExecutionTiming
│   ├── vote/                          #   ResolutionInfo, VoteRecord, Vote, CastVote, Reason, VoteResult
│   ├── resolver/                      #   Resolver
│   ├── voting-rights/                 #   VotingRights
│   ├── utils/                         #   Utils.{Request,Mechanism,Close,VotingRights,Execute}, Mechanisms.Splice
│   ├── automation/                    #   Daml Script model of closing and pending-effect automation
│   └── tests/unit
├── cap-auctions/                      # Tier 2: auctions (Token Standard V2)
│   ├── auction/                       #   AuctionInfo, AuctionTerms, LotTerms, Quote, AccountAllocation, PriceClock
│   ├── trade-proposal/                #   TradeProposal
│   ├── bid/                           #   BidProposal, Bid
│   ├── single-lot-quotes/             #   SingleLotQuotesBid
│   ├── settlement/                    #   Settlement, Batch, SettleBatchContext
│   ├── utils/                         #   Utils.{Terms,Allocations,TradeProposal,Bid,Close,Settle,Clearing,SingleLot,Clock}, Mechanisms.SingleLot
│   └── tests/{unit,ledger}
├── docs/governance/
│   ├── intro.md                       # governance flows in Canton and the cap-governance architecture
│   ├── rationale.md                   # cap-governance design decisions
│   └── considerations.md              # open topics: outcomes, vote encoding, where votes are cast
├── docs/dec-operator/
│   ├── ON-LEDGER.md                   # packages, contracts and choices of a decentralized operator
│   ├── OFF-LEDGER.md                  # the DecOperator service: topology, onboarding, vetting
│   ├── merge_notes.md                 # how dec-operator uses cap-core and cap-governance
│   ├── possible-extensions.md         # extensions not yet designed
│   └── images/
├── examples/governance/
│   └── private-majority-vote/         # one vote record per voter on cap-governance, {templates, demo}
├── examples/auctions/
│   ├── sealed-single-lot/             # sealed-bid single-lot auction on cap-auctions, {templates, demo}
│   └── dutch-single-lot/              # Dutch single-lot auction on cap-auctions, {templates, demo}
├── lib/                               # vendored Token Standard DARs (prebuilt)
├── scripts/sandbox-test.sh            # sandbox integration run
├── .github/workflows/ci.yml           # build and test on push and pull request to dev
├── multi-package.yaml                 # dpm workspace (build order)
├── DESIGN.md                          # map of the design docs
├── GLOSSARY.md                        # terms and where each is defined
├── CHANGELOG.md
├── LICENSE                            # Apache-2.0
└── README.md                          # this file
```

[`docs/governance/intro.md`](docs/governance/intro.md) and
[`docs/governance/rationale.md`](docs/governance/rationale.md) carry the governance design.

## Building

Concordia builds with [`dpm`](https://docs.daml.com) (the Daml Project Manager),
**SDK 3.5.11**. From the repository root:

```bash
dpm build --all      # every package in dependency order, per multi-package.yaml
```

## Running the demos

**Quick check** — the in-memory script runner, no sandbox. Each package is run
from the repo root with `--package-root`:

```bash
# M2 — majority vote, all scripts ok
dpm test --package-root examples/governance/private-majority-vote/demo

# Auctions, all scripts ok
dpm test --package-root examples/auctions/sealed-single-lot/demo
dpm test --package-root examples/auctions/dutch-single-lot/demo
```

The library tests run the same way:

```bash
dpm test --package-root cap-core/tests/unit
dpm test --package-root cap-core/tests/ledger
dpm test --package-root cap-governance/tests/unit
```

[`sealed-bid-first-price/DEMOS.md`](examples/auctions/sealed-bid-first-price/DEMOS.md)
says what the auction scripts assert, and what they deliberately do not.

### On a Canton sandbox

The same scripts run against a real ledger. `scripts/sandbox-test.sh` boots a
static-time sandbox, uploads the demo DARs and runs every script in each:

```bash
dpm build --all
./scripts/sandbox-test.sh
```

To drive one DAR by hand instead, start the sandbox yourself and point
`dpm script` at it — the scripts drive time, so `--static-time` is required on
both sides:

```bash
# terminal 1
dpm sandbox --static-time

# terminal 2
dpm script --all --ledger-host localhost --ledger-port 6865 \
  --static-time --upload-dar true \
  --dar examples/governance/private-majority-vote/demo/.daml/dist/cap-example-private-majority-vote-demo-0.1.0.dar
```

The other demo DARs, same shape:

```
examples/auctions/sealed-single-lot/demo/.daml/dist/cap-example-auctions-sealed-single-lot-demo-0.1.0.dar
examples/auctions/dutch-single-lot/demo/.daml/dist/cap-example-auctions-dutch-single-lot-demo-0.1.0.dar
```

Expected: every script reports `SUCCESS`, in the same counts `dpm test` reports
as `ok`.

## Contributing

External adopters and contributors are welcome to read the design, open issues,
and comment. The library is pre-release and its interfaces are still moving, so
please open an issue to discuss before substantial changes.

## License

Apache License 2.0 — see [`LICENSE`](./LICENSE).
