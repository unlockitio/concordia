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
| Weighted-vote implementation | [`examples/governance/babydso/impl`](examples/governance/babydso/impl) — weights read by [`Rights.daml`](cap-governance/rights/utils/daml/Cap/Governance/Rights.daml) and attached to votes by [`Count.daml`](cap-governance/resolution/utils/daml/Cap/Governance/Count.daml) · [sequence diagrams](examples/governance/DEMOS-happy.md#babydso) |
| Quorum, threshold, and approval logic for supported governance formats | [`Mechanism.daml`](cap-governance/resolution/utils/daml/Cap/Governance/Mechanism.daml) (`VoteMechanism`, `Verdict`) and the Splice vote in [`Mechanisms/Splice.daml`](cap-governance/resolution/utils/daml/Cap/Governance/Mechanisms/Splice.daml), with its threshold from [`Thresholds.daml`](cap-governance/resolution/utils/daml/Cap/Governance/Thresholds.daml) |
| Downstream execution hooks for approved proposals | [`ActionV1`](cap-governance/execution/interfaces/daml/Cap/Governance/ActionV1.daml) and [`ExecutableV1`](cap-governance/execution/interfaces/daml/Cap/Governance/ExecutableV1.daml) · [`Targets`](cap-governance/execution/utils/daml/Cap/Governance/Targets) · drift checks in the BabyDso flow: [`BabyDso/ExecutionDemo.daml`](examples/governance/babydso/demo/daml/Cap/Examples/BabyDso/ExecutionDemo.daml) |
| Daml Script and sandbox integration tests for supported governance formats | [`babydso/demo`](examples/governance/babydso/demo) and [`private-majority-vote/demo`](examples/governance/private-majority-vote/demo) — [how to run](#running-the-demos) · [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) — [how to run](#on-a-canton-sandbox) · library tests in [`cap-governance/tests`](cap-governance/tests) |

M3 tracks as [issue #540](https://github.com/canton-foundation/canton-dev-fund/issues/540).

## Milestone 2 — first executable slices in both proving domains

M2 adds one reference format per domain,
built on the same `cap-core`, each running as Daml Script and against
a Canton sandbox.


| M2 deliverable | Where to look |
| --- | --- |
| Majority-vote reference slice on `cap-core` | [`examples/governance/private-majority-vote`](examples/governance/private-majority-vote) — [sequence diagrams](examples/governance/DEMOS-happy.md#private-majority-vote) |
| Sealed-bid auction reference slice on `cap-core` | [`examples/auctions/sealed-bid-first-price`](examples/auctions/sealed-bid-first-price) — [demos](examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Private ballot handling demonstrated | `whoSeesWhat` in [`MajorityVote/Demo.daml`](examples/governance/private-majority-vote/demo/daml/Cap/Examples/MajorityVote/Demo.daml) |
| Private bid handling demonstrated | `whoSeesWhat` — [auction demos](examples/auctions/sealed-bid-first-price/DEMOS.md) |
| Daml Script demos for both slices | `.../private-majority-vote/demo`, `.../sealed-bid-first-price/demo` — [how to run](#running-the-demos) |
| Sandbox integration tests for both slices | [`scripts/sandbox-test.sh`](scripts/sandbox-test.sh) — [how to run](#on-a-canton-sandbox) |



M2 tracks as [issue #539](https://github.com/canton-foundation/canton-dev-fund/issues/539).

## Milestone 1

| M1 deliverable | Where to look |
| --- | --- |
| Design document for `cap-core` | [`DESIGN.md`](DESIGN.md) |
| First-release scope and out-of-scope items | [`SCOPE.md`](SCOPE.md) |
| Extension points for downstream modules | [`POST-RELEASE.md`](POST-RELEASE.md) |
| Prototype of a typical workflow on Canton sandbox | [`examples/governance/babydso`](examples/governance/babydso) |

M1 tracks as [issue #538](https://github.com/canton-foundation/canton-dev-fund/issues/538).

## Architecture at a glance

Concordia has three tiers: a domain-agnostic core and two domains built on it.
CAP defines an interface only where code works with a contract whose template it
does not know at compile time. Everything else is stored types and helpers.

- **`cap-core`** — what both domains share. It defines no interfaces.
  - **identity**: `Identity`, `AuthenticKey` and `signatoriesKey`
    (`cap-core-identity-v1`), and the modules `Identity` (acting parties in
    both directions, identity checks) and `AuthenticKey` (`validateSignedByKeyAuthorities`).
  - **resolution**: `ResolutionInfo` (`cap-core-resolution-v1`), and the module
    `Resolution` (`requireResolvedBy`, `fetchGroup`).
  - **fraction**: `Fraction`, its `Ord` instance, `validFraction` and
    `validInUnitInterval` (`cap-core-fraction-v1`), for thresholds stored as a share of the eligible
    voters.
  - **base** (`cap-core-base`): `Checks`, `Authorization`, `Time`, `Fetch`,
    `AnyValue` and `Optional`, which use no cap-core type.
- **`cap-governance`** — four goals, each with an `interfaces` package and a
  `utils` package:
  - **vote**: what a vote and a vote record are. The `VoteRecord` interface
    with `Vote`, `VoteSchedule`, `CastVote` and `Reason`, and the modules
    `VoteRecord` (`IsVoteRecord`), `VoteCodec` (how votes are encoded) and
    `VoteChecks` (checks on a decoded vote).
  - **rights**: the `VotingRights` interface, and the module `Rights`
    (`HasWeights`, weight fetches).
  - **resolution**: what a resolver runs: checking a cast, counting the votes
    and closing the decision. The `Resolver` interface with
    `ResolutionStatus`, and the modules:
    - `Resolution`: fetching, agreeing on and consuming vote records;
    - `Count`: decoding votes and building the casts;
    - `Mechanism`: `VoteMechanism`, `Verdict`, `validCast` for a cast and
      `decodeVotes` for the count;
    - `Thresholds`, and one module per mechanism under `Mechanisms`. Each
      mechanism states its codec, vote checks and close rule. The first is
      the Splice vote.
  - **execution**: `ActionId` and the `Action`, `Executable` and `KeyedTarget`
    interfaces, and the modules `Targets.Snapshots` and `Targets.Execution` (taking snapshots of
    targets, and checking them at execution under a `DriftPolicy` the action
    supplies).
- **`cap-auctions`** — the `Bid`, `SingleLotQuotesBid`, `TradeProposal` and
  `Settlement` interfaces, the shared types, and `cap-auctions-utils` with the
  modules `Funding`, `Clearing` and `SingleLot`. Settlement composes with the
  Token Standard V2 rather than restating it.

A format author writes its own templates (resolver contract, vote records, bids) and uses
the helpers it needs. CAP sits above Canton's asset and settlement layer.

## Repository layout

```
concordia/
├── cap-core/                          # Tier 1: domain-agnostic
│   ├── identity/{types,utils}         #   Identity, AuthenticKey, signatoriesKey; acting parties, key signatures
│   ├── resolution/{types,utils}       #   ResolutionInfo; requireResolvedBy, fetchGroup
│   ├── fraction/types                 #   Fraction (Ord by value), validFraction, validInUnitInterval
│   ├── base/                          #   Checks, Authorization, Time, Fetch, AnyValue, Optional
│   └── tests/{unit,ledger}
├── cap-governance/                    # Tier 2: governance
│   ├── vote/{interfaces,utils}        #   VoteRecord, Vote, CastVote, Reason; VoteRecord, VoteCodec, VoteChecks
│   ├── rights/{interfaces,utils}      #   VotingRights; Rights
│   ├── resolution/{interfaces,utils}  #   Resolver, ResolutionStatus; Resolution, Count, Mechanism, Thresholds, Mechanisms
│   ├── execution/{interfaces,utils}   #   ActionId, Action, Executable, KeyedTarget, Snapshot; Execution, Targets
│   └── tests/{unit,ledger}
├── cap-auctions/                      # Tier 2: auctions (Token Standard V2)
│   ├── types/                         #   AuctionTerms, LotTerms, Quote, Funding
│   ├── interfaces/{bid,trade-proposal,single-lot-quotes,settlement}
│   └── utils/                         #   Funding, Clearing, SingleLot, Checks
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
│   ├── babydso/                       # Splice DSO governance with weighted votes
│   │                                  #   impl/{ans,config,rights,governance,action}, demo
│   └── private-majority-vote/         # M2: private vote records, {impl,demo}
├── examples/auctions/
│   ├── sealed-single-lot/             # sealed-bid single-lot auction on cap-auctions, {impl}
│   │                                  #   demo/DEMOS.md: M2 sealed-bid-first-price demos
│   └── dutch-single-lot/              # Dutch single-lot auction on cap-auctions, {impl}
├── lib/                               # vendored Token Standard DARs (prebuilt)
├── scripts/sandbox-test.sh            # sandbox integration run
├── .github/workflows/ci.yml           # build and test on push and pull request to dev
├── multi-package.yaml                 # dpm workspace (build order)
├── DESIGN.md                          # map of the design docs
├── SCOPE.md                           # first-release scope, capability → milestone
├── POST-RELEASE.md                    # extension points for downstream modules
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

# BabyDso with weighted votes, all scripts ok
dpm test --package-root examples/governance/babydso/demo
```

The library tests run the same way:

```bash
dpm test --package-root cap-core/tests/unit
dpm test --package-root cap-core/tests/ledger
dpm test --package-root cap-governance/tests/unit
dpm test --package-root cap-governance/tests/ledger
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
  --dar examples/governance/private-majority-vote/demo/.daml/dist/cap-example-majority-vote-demo-0.1.0.dar
```

The other demo DARs, same shape:

```
examples/governance/babydso/demo/.daml/dist/cap-example-babydso-demo-0.1.0.dar
```

Expected: every script reports `SUCCESS`, in the same counts `dpm test` reports
as `ok`.

## Contributing

External adopters and contributors are welcome to read the design, open issues,
and comment. The library is pre-release and its interfaces are still moving, so
please open an issue to discuss before substantial changes.

## License

Apache License 2.0 — see [`LICENSE`](./LICENSE).
