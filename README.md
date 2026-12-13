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

## Milestone 5: reference flows and integration hardening

M5 runs one governance flow and one auction flow in the same app,
[`examples/dec-name-registry`](examples/dec-name-registry), a registry of
names that a decentralized party operates for its registrars. Both
flows run end to end, in memory and on a Canton sandbox, and both use the same
`cap-core` packages.

| M5 deliverable | Where to look |
| --- | --- |
| One governance reference flow with downstream proposal execution | A registrar requests a decision on a `GovernanceAction`, the registrars vote, and `Voting_Close` runs the accepted action with the authority of the decentralized party: new fees, unpausing the registry, adding or removing a member, new auction terms. [README](examples/dec-name-registry/README.md#what-this-poc-builds) · [`Rules.daml`](examples/dec-name-registry/governance/daml/Cap/Examples/NameRegistry/Rules.daml) · end to end through the members' services and the app backend in [`E2E/Flows.daml`](examples/dec-name-registry/e2e/daml/Cap/Examples/NameRegistry/E2E/Flows.daml) (`updateFees`, `admitAndActivate`, `removeMember`) |
| One auction reference flow with downstream settlement | A registrar releases an expired name into a Dutch auction. The first bidder to claim at the clock price pays the registrars in Canton Coin through the Token Standard `TransferFactory` and receives the name, in one transaction. [README](examples/dec-name-registry/README.md#auctioning-expired-names) · [`NameAuction.daml`](examples/dec-name-registry/auction/daml/Cap/Examples/NameRegistry/NameAuction.daml) · end to end in `releaseAndClaim`. The settlement of `cap-auctions` through Token Standard V2 allocations runs in [`examples/auctions/sealed-single-lot`](examples/auctions/sealed-single-lot). |
| Reference flows and integration material packaged for external evaluation | [Evaluate milestone 5](#evaluate-milestone-5) · [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) runs every demo and the e2e package on a Canton sandbox |
| End-to-end demonstration that both flows reuse the same `cap-core` | One DAR, `cap-example-name-registry-e2e`, runs both flows. It holds one package of each of `cap-core-authentic-id-v1`, `cap-core-fraction-v1` and `cap-core-utils`, which `cap-governance`, `cap-auctions`, dec-operator and both flows depend on. |

M5 tracks as [issue #542](https://github.com/canton-foundation/canton-dev-fund/issues/542).

### Evaluate milestone 5

Daml SDK 3.5.11 through `dpm`, from the repository root:

```bash
dpm build --all
dpm test --package-root examples/dec-name-registry/e2e    # both flows end to end: 8 scripts ok
dpm test --package-root examples/dec-name-registry/demo   # each step and check: 21 scripts ok
./scripts/sandbox-test.sh                                 # the same scripts on a Canton sandbox
```

[Running the demos](#running-the-demos) lists the library tests.


## Milestone 4: auctions module expansion

M4 rebuilt `cap-auctions` on the Token Standard V2, with sealed-bid and Dutch
clock auctions over a divisible lot and three pricing rules: first price,
uniform price and Vickrey. The links point to the code as delivered.

| M4 deliverable | Where to look |
| --- | --- |
| Sealed-bid first-price and second-price auction support | [`SingleLot.daml`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/utils/daml/Cap/Auctions/SingleLot.daml), [`Clearing.daml`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/utils/daml/Cap/Auctions/Clearing.daml), [`Funding.daml`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/utils/daml/Cap/Auctions/Funding.daml), [`Terms.daml`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/utils/daml/Cap/Auctions/Terms.daml) · [`sealed-single-lot/impl`](https://github.com/unlockitio/concordia/tree/827660a29a27a11969d0bb3eff6e2ad254727fab/examples/auctions/sealed-single-lot/impl) |
| Dutch auction implementation | The same helpers and [`Clock.daml`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/utils/daml/Cap/Auctions/Clock.daml) · [`dutch-single-lot/impl`](https://github.com/unlockitio/concordia/tree/827660a29a27a11969d0bb3eff6e2ad254727fab/examples/auctions/dutch-single-lot/impl) |
| Multi-unit auction implementation | [`examples/auctions/demo`](https://github.com/unlockitio/concordia/tree/827660a29a27a11969d0bb3eff6e2ad254727fab/examples/auctions/demo) |
| Daml Script and sandbox integration tests for supported auction formats | [`examples/auctions/demo`](https://github.com/unlockitio/concordia/tree/827660a29a27a11969d0bb3eff6e2ad254727fab/examples/auctions/demo) · library tests in [`cap-auctions/tests`](https://github.com/unlockitio/concordia/tree/827660a29a27a11969d0bb3eff6e2ad254727fab/cap-auctions/tests) |

M4 tracks as [issue #541](https://github.com/canton-foundation/canton-dev-fund/issues/541).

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
| Majority-vote reference slice on `cap-core` | [`examples/governance/private-majority-vote`](examples/governance/private-majority-vote) — [sequence diagram](https://github.com/unlockitio/concordia/blob/3191c82d9d23f9d747c852be9550e0701e7e735d/examples/governance/private-majority-vote/README.md#happy-path) (as delivered) |
| Sealed-bid auction reference slice on `cap-core` | [`examples/auctions/sealed-bid-first-price`](https://github.com/unlockitio/concordia/blob/3191c82d9d23f9d747c852be9550e0701e7e735d/examples/auctions/sealed-bid-first-price) (as delivered; removed from the branch) — [demos](https://github.com/unlockitio/concordia/blob/3191c82d9d23f9d747c852be9550e0701e7e735d/examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Private ballot handling demonstrated | `privateMajorityVote` in [`PrivateMajorityVote/Demo.daml`](examples/governance/private-majority-vote/demo/daml/Cap/Examples/PrivateMajorityVote/Demo.daml) (rewritten for the current cap-governance) |
| Private bid handling demonstrated | `whoSeesWhat` — [auction demos](https://github.com/unlockitio/concordia/blob/3191c82d9d23f9d747c852be9550e0701e7e735d/examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Daml Script demos for both slices | `.../private-majority-vote/demo`, [`.../sealed-bid-first-price/demo`](https://github.com/unlockitio/concordia/blob/3191c82d9d23f9d747c852be9550e0701e7e735d/examples/auctions/sealed-bid-first-price/demo) — [how to run](#running-the-demos) |
| Sandbox integration tests for both slices | [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) — [how to run](#on-a-canton-sandbox) |

M2 tracks as [issue #539](https://github.com/canton-foundation/canton-dev-fund/issues/539).

## Milestone 1

| M1 deliverable | Where to look |
| --- | --- |
| Design document for `cap-core` | [`DESIGN.md`](https://github.com/unlockitio/concordia/blob/2e3c6842fd711ed666d19e50233aaff1578ac1f4/DESIGN.md) (as delivered; removed from the branch) |
| First-release scope and out-of-scope items | [`SCOPE.md`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/SCOPE.md) (as delivered; removed from the branch) |
| Extension points for downstream modules | [`POST-RELEASE.md`](https://github.com/unlockitio/concordia/blob/827660a29a27a11969d0bb3eff6e2ad254727fab/POST-RELEASE.md) (as delivered; removed from the branch) |
| Prototype of a typical workflow on Canton sandbox | [`examples/governance/babydso`](https://github.com/unlockitio/concordia/blob/b48cf882cd66ff3610d2cec216e88537b2668fbd/examples/governance/babydso) (as delivered; removed from the branch) |

M1 tracks as [issue #538](https://github.com/canton-foundation/canton-dev-fund/issues/538).

## Architecture at a glance

Concordia has a shared core, `cap-core`, two modules built on it,
`cap-governance` and `cap-auctions`, and dec-operator, which runs a
decentralized party with `cap-governance`. CAP defines an
interface only where code works with a contract whose template it does not know
at compile time. Everything else is stored types and helpers.

- **`cap-core`**: what every package shares. It defines no interfaces.
  - **`cap-core-authentic-id-v1`**: `AuthenticId`, the id of a contract with
    the parties that sign it.
  - **`cap-core-fraction-v1`**: `Fraction`, for thresholds stored as a share.
  - **`cap-core-utils`**: the modules `Checks`, `Fetch`, `Identity`,
    `Authorization`, `Time`, `AnyValue` and `Optional`.
- **`cap-governance`**: five interface packages and two helper packages:
  - **`cap-governance-execution-v1`**: the `Target`, `Timelock`,
    `PendingEffect` and `ExternalAction` interfaces, `Snapshot`,
    `ExecutionTerms`, `ActionId` and `ExecutionTiming`.
  - **`cap-governance-vote-v1`**: the `VoteRecord` interface, `DecisionInfo`,
    `Vote`, `CastVote`, `DecisionOutcome` and `DecisionResult`.
  - **`cap-governance-voting-v1`**: the `Voting` interface, which a rules
    contract implements to request, cast and close decisions.
  - **`cap-governance-confirmation-v1`**: the `ActionConfirmation` and
    `ActionConfirmationRules` interfaces.
  - **`cap-governance-voting-rights-v1`**: the `VotingRights` interface.
  - **`cap-governance-utils`**: the helpers, one module per kind of app code
    (`VoteRecord`, `Mechanism`, `Schedule`, `Cast`, `Close`, `VotingRights`,
    `Execute`), re-exported by `Cap.Governance.Utils`. Each mechanism is a
    module under `Cap.Governance.Mechanisms`. The first is the Splice vote.
  - **`cap-governance-automation`**: a Daml Script model of the automation
    that closes decisions and executes pending effects.
- **`cap-auctions`**: the `TradeProposal`, `BidProposal`, `Bid`,
  `SingleLotQuotesBid` and `Settlement` interfaces, the shared types in
  `cap-auctions-auction-v1`, and the helper package `cap-auctions-utils`.
  `Cap.Auctions.Utils` re-exports one module per task: `Terms`, `Clearing`,
  `SingleLot`, `Allocations`, `Settlement`, `Bids` and `TradeProposal`. A
  format composes them according to when it settles and how its registries
  authorize each side. Each pricing rule is a module under
  `Cap.Auctions.Mechanisms`. Settlement uses the Token Standard V2.
- **dec-operator**: the `DecOperatorRules` interface (`dec-operator-rules-v1`),
  which requires `Voting`, and the templates and helpers for membership and
  bootstrap (`dec-operator-templates`). `dec-operator-tests-service` models the
  off-ledger service of each member in Daml Script.
  [`docs/dec-operator/`](docs/dec-operator) describes both sides.

A format author writes its own templates (rules contract, vote records, bids)
and uses the helpers it needs. CAP sits above the Canton asset and settlement
layer.

## Repository layout

```
concordia/
├── cap-core/
│   ├── authentic-id/types             #   AuthenticId
│   ├── fraction/types                 #   Fraction
│   ├── utils/                         #   Checks, Fetch, Identity, Authorization, Time, AnyValue, Optional
│   └── tests/{unit,ledger}
├── cap-governance/
│   ├── execution/                     #   Target, Timelock, PendingEffect, ExternalAction
│   ├── vote/                          #   VoteRecord, DecisionInfo, Vote, DecisionResult
│   ├── voting/                        #   Voting
│   ├── confirmation/                  #   ActionConfirmation, ActionConfirmationRules
│   ├── voting-rights/                 #   VotingRights
│   ├── utils/                         #   Utils.{VoteRecord,Mechanism,Schedule,Cast,Close,VotingRights,Execute}, Mechanisms.Splice
│   ├── automation/                    #   Daml Script model of closing and pending-effect automation
│   └── tests/unit
├── cap-auctions/                      #   Token Standard V2
│   ├── auction/                       #   AuctionInfo, AuctionTerms, LotTerms, Quote, AllocationForAccount, AllocateContext, PriceClock
│   ├── trade-proposal/                #   TradeProposal
│   ├── bid/                           #   BidProposal, Bid
│   ├── single-lot-quotes/             #   SingleLotQuotesBid
│   ├── settlement/                    #   Settlement, Batch, SettleBatchContext
│   ├── utils/                         #   Utils.{Terms,Clearing,SingleLot,Allocations,Settlement,Bids,TradeProposal}, Mechanisms.SingleLot
│   └── tests/{unit,ledger}
├── dec-operator/
│   ├── rules/                         #   DecOperatorRules
│   ├── templates/                     #   bootstrap, members, membership requests, actions
│   └── tests/{unit,service}           #   service: off-ledger model of each member's service
├── examples/
│   ├── dec-name-registry/             # M5 reference flows: governance and auction in one app
│   ├── auctions/sealed-single-lot/    # sealed-bid single-lot auction, {templates, demo}
│   ├── auctions/dutch-single-lot/     # Dutch single-lot auction, {templates, demo}
│   └── governance/private-majority-vote/  # one vote record per voter, {templates, demo}
├── docs/
│   ├── README.md                      # page map
│   ├── examples.md                    # what each example shows and how to run it
│   ├── overview/                      # introduction, architecture, packages, versioning and upgrades
│   ├── get-started/                   # build and test, tutorials
│   ├── core/                          # identity and authorization, checks, time windows
│   ├── governance/                    # how cap-governance works, how to implement it, interface rules
│   ├── auctions/                      # how cap-auctions works, how to build a format, interface rules
│   ├── dec-operator/                  # how a decentralized operator works, how to implement it, interface rules
│   ├── integration/                   # reading CAP contracts from a client, automation
│   ├── contributing/                  # design process, testing, documentation, releasing
│   ├── archive/                       # superseded pages, kept as sources until the new pages are written
│   └── decisions/                     # decision records and their index (private for now, not in the repository)
├── api/                               # Java reader of the CAP interface views through PQS
├── lib/                               # vendored Token Standard DARs (prebuilt)
├── scripts/sandbox-test.sh            # runs every demo DAR on a Canton sandbox
├── .github/workflows/ci.yml           # build and test on push and pull request to dev
├── multi-package.yaml                 # dpm workspace (build order)
├── GLOSSARY.md                        # not fully up to date
├── NAMING.md
├── CHANGELOG.md
├── CONTRIBUTING.md
├── LICENSE                            # Apache-2.0
└── README.md
```

[`docs/governance/overview.md`](docs/governance/overview.md),
[`docs/auctions/overview.md`](docs/auctions/overview.md) and
[`docs/decisions/README.md`](docs/decisions/README.md) carry the design.

## Building

Concordia builds with `dpm` (the Daml Project Manager), **SDK 3.5.11**. From
the repository root:

```bash
dpm build --all      # every package in dependency order, per multi-package.yaml
```

## Running the demos

**In memory.** The Daml Script runner, without a ledger. Run each package from
the repository root with `--package-root`:

```bash
# M5 reference flows
dpm test --package-root examples/dec-name-registry/e2e
dpm test --package-root examples/dec-name-registry/demo

# Auctions
dpm test --package-root examples/auctions/sealed-single-lot/demo
dpm test --package-root examples/auctions/dutch-single-lot/demo

# Majority vote (M2)
dpm test --package-root examples/governance/private-majority-vote/demo
```

The library tests run the same way:

```bash
dpm test --package-root cap-core/tests/unit
dpm test --package-root cap-core/tests/ledger
dpm test --package-root cap-governance/tests/unit
dpm test --package-root cap-auctions/tests/unit
dpm test --package-root cap-auctions/tests/ledger
dpm test --package-root dec-operator/tests/unit
```

### On a Canton sandbox

The same scripts run on a ledger. `scripts/sandbox-test.sh` starts a
static-time sandbox for each demo DAR, uploads the DAR and runs every script in
it:

```bash
dpm build --all
./scripts/sandbox-test.sh
```

Each DAR gets a fresh sandbox because the scripts of different DARs allocate
parties with the same hints and set the time. With a sandbox already running on
port 6865, or with `LEDGER_HOST` set, the script runs every DAR on that ledger
instead.

To run one DAR yourself, start the sandbox and point `dpm script` at it. The
scripts set the time, so both sides need `--static-time`:

```bash
# terminal 1
dpm sandbox --static-time

# terminal 2
dpm script --all --ledger-host localhost --ledger-port 6865 \
  --static-time --upload-dar true \
  --dar examples/dec-name-registry/e2e/.daml/dist/cap-example-name-registry-e2e-0.1.0.dar
```

The other demo DARs:

```
examples/dec-name-registry/demo/.daml/dist/cap-example-name-registry-demo-0.1.0.dar
examples/auctions/sealed-single-lot/demo/.daml/dist/cap-example-auctions-sealed-single-lot-demo-0.1.0.dar
examples/auctions/dutch-single-lot/demo/.daml/dist/cap-example-auctions-dutch-single-lot-demo-0.1.0.dar
examples/governance/private-majority-vote/demo/.daml/dist/cap-example-private-majority-vote-demo-0.1.0.dar
```

Every script reports `SUCCESS`, in the same counts that `dpm test` reports as
`ok`.

## Contributing

External adopters and contributors can read the design, open issues and
comment. The library is pre-release and its interfaces still change, so open
an issue before you start a substantial change.

## License

Apache License 2.0. See [`LICENSE`](./LICENSE).
