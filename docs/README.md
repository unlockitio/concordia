<!-- SPDX-License-Identifier: Apache-2.0 -->

# Concordia documentation

Concordia (CAP in these pages and in the package names) is a Daml library for
workflows in which several parties reach an outcome together on Canton, such as
decisions by vote, exchanges and auctions. In each workflow, several parties
submit inputs, a rule turns the inputs into an outcome, and the outcome changes
contracts on the ledger.

> **Pre-release.** No CAP package is released. Until the first release, any
> package, interface, type or choice can change, be renamed or be removed.
> [Versioning and upgrades](overview/versioning-and-upgrades.md) describes what
> the first release freezes.

## Where to start

| You are | Start with | Then read |
| --- | --- | --- |
| A library user, who builds a governance flow or an auction format in Daml on CAP | [Introduction](overview/introduction.md) and [Build and test Concordia](get-started/build-and-test.md) | A tutorial, then the overview of [cap-governance](governance/overview.md), [cap-auctions](auctions/overview.md) or the [decentralized operator](dec-operator/overview.md) |
| An app developer, who builds a client, a backend or automation that reads and exercises CAP contracts | [Architecture](overview/architecture.md) | [Read CAP contracts from a client](integration/reading-contracts.md), [Run closing and pending-effect automation](integration/automation.md) and the [CAP query API](../api/README.md) |
| A contributor, who changes CAP itself | [Build and test Concordia](get-started/build-and-test.md) and [`CONTRIBUTING.md`](../CONTRIBUTING.md) | The pages under [Contributing](#contributing), [`NAMING.md`](../NAMING.md) and [`CHANGELOG.md`](../CHANGELOG.md) |

[Examples](examples.md) lists the example apps and how to run them.
[`GLOSSARY.md`](../GLOSSARY.md) defines the terms that the pages use.

## Page map

Each page has one of four types:

- A **tutorial** walks through a runnable example from start to end.
- A **how-to** gives the steps for one task.
- A **reference** lists facts to look up, such as rules, types and packages.
- An **explanation** describes a design and the reasons for it.

[Write documentation](contributing/documentation.md) describes the types and
which facts go on each. Pages marked *outline* list what they will cover, but
have no content yet.

### Overview

| Page | Type | What it covers |
| --- | --- | --- |
| [Introduction](overview/introduction.md) | Explanation | What CAP covers, what it gives an app and what it leaves out |
| [Architecture](overview/architecture.md) | Explanation | How the Concordia packages depend on each other, and how an app composes them |
| [Packages](overview/packages.md) | Reference, *outline* | Every package with its version, status and tests |
| [Versioning and upgrades](overview/versioning-and-upgrades.md) | Explanation, *outline* | What the first release freezes, and what can change after it |

### Get started

| Page | Type | What it covers |
| --- | --- | --- |
| [Build and test Concordia](get-started/build-and-test.md) | How-to | Install the toolchain, build every package, run the tests and depend on CAP from another package |
| [Run a sealed-bid auction](get-started/tutorial-auction.md) | Tutorial, *outline* | A sealed-bid auction that settles at close, and the same lot as a Dutch auction |
| [Govern an app with a decentralized operator](get-started/tutorial-governed-app.md) | Tutorial, *outline* | Bootstrap an operator, admit a member, vote and execute the accepted action |

### cap-core

| Page | Type | What it covers |
| --- | --- | --- |
| [Checks and failures](core/checks.md) | Explanation, *outline* | How checks report unmet conditions, and when code aborts or skips an input |
| [Identity and authorization](core/identity-and-authorization.md) | Explanation, *outline* | `AuthenticId`, checked fetches, acting parties and rights |
| [Time windows](core/time-windows.md) | Explanation, *outline* | `Window`, its phases, and what a window check guarantees under ledger time |

### cap-governance

| Page | Type | What it covers |
| --- | --- | --- |
| [cap-governance](governance/overview.md) | Explanation | Governance flows on Canton, and how the library supports their design and code |
| [Decisions and votes](governance/decisions-and-votes.md) | Explanation, *outline* | Vote records, casting and closing a decision |
| [Vote mechanisms and weights](governance/mechanisms-and-weights.md) | Explanation, *outline* | `VoteMechanism`, the Splice mechanism and voting weights |
| [Execution of accepted actions](governance/execution.md) | Explanation | How an accepted action reaches its targets, and the design options of an app |
| [Action confirmations](governance/action-confirmations.md) | Explanation, *outline* | Executing an action by confirmation instead of by vote |
| [Trust model](governance/trust.md) | Explanation, *outline* | What voters, target owners and executors can trust, and what each checks |
| [Implement Voting in a rules template](governance/implement-voting.md) | How-to, *outline* | Implement `Voting` and `VoteRecord` with the library helpers |
| [Make a template a target](governance/implement-a-target.md) | How-to, *outline* | Implement `Target`, check drift and execute through an action or a timelock |
| [Interface rules](governance/interface-rules.md) | Reference, *outline* | The `MUST` and `SHOULD` rules of each interface, and the helper that checks each |

### cap-auctions

| Page | Type | What it covers |
| --- | --- | --- |
| [cap-auctions](auctions/overview.md) | Explanation | Auctions that settle with the Canton Token Standard V2, and the terms the pages use |
| [Settling auction exchanges](auctions/settlement.md) | Explanation | How an auction settles its exchanges at the close or at a claim, and the helpers for each auction format |
| [Trust in the executors](auctions/trust.md) | Explanation | What an allocation lets the executors do, and how to reduce that trust |
| [Pricing rules](auctions/pricing-rules.md) | Reference, *outline* | Pay-as-bid, uniform and Vickrey pricing, and how to add a rule |
| [Build an auction format](auctions/build-a-format.md) | How-to, *outline* | A sealed format and a clock format, with their checks |
| [Interface rules](auctions/interface-rules.md) | Reference, *outline* | The rules of each auction interface and the shared types |

### cap-exchange

| Page | Type | What it covers |
| --- | --- | --- |
| [cap-exchange](exchange/overview.md) | Explanation | What cap-exchange is for, its packages and terms, and what it leaves to the app |
| [Settle an exchange](exchange/settlement.md) | Explanation | The ways to authorize each transfer leg side, batches and allocations, and the two OTC offer templates, and the antipattern to avoid |
| [Trust and checks](exchange/trust.md) | Explanation | What the registries check, what cap-exchange checks, and why a context states no admin |
| [Modules](exchange/modules.md) | Reference | What each module of cap-exchange is for, and the tests |

### Decentralized operator

| Page | Type | What it covers |
| --- | --- | --- |
| [Decentralized operator](dec-operator/overview.md) | Explanation, *outline* | Members who operate a decentralized party through a rules contract |
| [On-ledger architecture](dec-operator/ON-LEDGER.md) | Explanation | The packages, contracts and interfaces of a decentralized operator |
| [Off-ledger components](dec-operator/OFF-LEDGER.md) | Explanation | The software each member runs next to its participant node |
| [Onboarding a member](dec-operator/ONBOARDING.md) | Explanation | How a new member's node starts to host the decentralized party |
| [Payouts and app rewards](dec-operator/payouts.md) | Explanation, *outline* | Beneficiaries, payout weights and app rewards |
| [Implement DecOperatorRules](dec-operator/implement-the-rules.md) | How-to, *outline* | Implement the rules interface in a rules template, and bootstrap it |
| [Interface rules](dec-operator/interface-rules.md) | Reference, *outline* | The rules of `DecOperatorRules`, the view invariants and the library templates |

### Integration

| Page | Type | What it covers |
| --- | --- | --- |
| [Read CAP contracts from a client](integration/reading-contracts.md) | How-to, *outline* | Find CAP contracts by interface through the Ledger API, PQS or the query API |
| [Run closing and pending-effect automation](integration/automation.md) | How-to, *outline* | Close decisions and run pending effects through the interfaces only |

The [CAP query API](../api/README.md) is a Java reader for the CAP
interfaces, with its own README.

### Examples

| Page | Type | What it covers |
| --- | --- | --- |
| [Examples](examples.md) | Reference, *outline* | The current example apps, the packages each uses and how to run them |

### Contributing

| Page | Type | What it covers |
| --- | --- | --- |
| [Write documentation](contributing/documentation.md) | How-to, *outline* | The page types, the writing style and the generated module reference |
| [Testing](contributing/testing.md) | How-to, *outline* | The test packages, what CI runs and the sandbox scripts |
| [Design decisions](contributing/design-process.md) | How-to, *outline* | How a design decision is recorded and changed |
| [Release a version](contributing/releasing.md) | How-to, *outline* | The checks, versions and tags of a release |

### Working notes and archive

The `considerations.md` pages collect topics that the
[governance](governance/considerations.md) and
[auction](auctions/considerations.md) pages do not cover yet. The pages in
[`archive/`](archive/) are earlier designs, kept for their reasoning. The
other pages replace them where the two disagree.

## Repository files

- [`GLOSSARY.md`](../GLOSSARY.md) defines the terms of CAP.
- [`NAMING.md`](../NAMING.md) gives the naming conventions of the Daml packages.
- [`CHANGELOG.md`](../CHANGELOG.md) records the notable changes.
- [`api/README.md`](../api/README.md) describes the CAP query API.
- [`docs/examples.md`](examples.md) lists the example apps.
