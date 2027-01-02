<!-- SPDX-License-Identifier: Apache-2.0 -->

# Concordia documentation

Where each page is, and which one to read first

Concordia is a Daml library for multi-party workflows on Canton, such as exchanges, auctions and decisions by vote.

> **Pre-release.** No Concordia package is released. Until the first release, any package, interface, type or choice can change, be renamed or be removed.

## Where to start

| Reader | Start with | Then read |
| --- | --- | --- |
| A library user, who builds a workflow in Daml on Concordia | [Introduction](overview/introduction.md) and [Build and test Concordia](get-started/build-and-test.md) | The overview of [cap-exchange](cap-exchange/overview.md), [cap-auctions](cap-auctions/overview.md) or [cap-governance](cap-governance/overview.md) |
| An app developer, who builds a client or a backend that reads and exercises Concordia contracts | [Architecture](overview/architecture.md) | [Concordia query API](../api/README.md) |
| A contributor, who changes Concordia itself | [Architecture](overview/architecture.md) and [Packages](overview/packages.md) | [`NAMING.md`](../NAMING.md) and [`CONTRIBUTING.md`](../CONTRIBUTING.md) |

## Map of the documentation

![The folders of the documentation and the pages in each one](images/docs-map.svg)

Each part of the library has a folder with the same name. A folder can have:

- **`overview.md`:** what the part is for, its terms and its limits.
- **`architecture.md`:** how the part is built and its design decisions.
- **`modules.md`:** what each module is for and when to import it. cap-exchange and cap-auctions have a `modules/` folder instead, with an overview and one page per module of helpers.
- **`background/`:** what a reader needs to know about Daml, Canton or the Token Standard before reading about the part. Some of these pages still describe Concordia too.
- **`deep-dives/`:** how one type or flow of the part works, why it is this way, and what a reader can rely on.
- **`guides/`:** the steps of one task.
- **`testing/`:** what the tests of the part must show, with an overview and one page per use case. Only cap-auctions has this folder.

A page that is not written yet has a placeholder, which says so.

## Pages

| Folder | Page | What it covers |
| --- | --- | --- |
| `overview` | [Introduction](overview/introduction.md) | What Concordia gives an app and what it covers |
|  | [Architecture](overview/architecture.md) | The parts of Concordia, how they relate, and the main design decisions |
|  | [Packages](overview/packages.md) | Where each package is in the repository |
|  | [Versioning and upgrades](overview/versioning-and-upgrades.md) (not written yet) | What the first release freezes, and what can change after it |
| `get-started` | [Build and test Concordia](get-started/build-and-test.md) | Install the toolchain, build, run the tests and depend on Concordia from another package |
|  | [Run a sealed-bid auction](get-started/tutorial-auction.md) (not written yet) | A sealed-bid auction from the proposal to the settlement |
|  | [Govern an app with a decentralized operator](get-started/tutorial-governed-app.md) (not written yet) | Start an operator, admit a member, vote on a change and execute it |
| `cap-core` | [Overview](cap-core/overview.md) (not written yet) | What the shared types and helpers are for |
|  | [Modules](cap-core/modules.md) (not written yet) | What each module of cap-core is for, and when to import it |
| `cap-governance` | [Overview](cap-governance/overview.md) | Governance flows on Canton, and how the library supports them |
|  | [Architecture](cap-governance/architecture.md) (not written yet) | How cap-governance is built, and its design decisions |
|  | [Modules](cap-governance/modules.md) (not written yet) | What each module of cap-governance is for, and when to import it |
|  | [Execution of accepted actions](cap-governance/background/execution.md) | How an accepted action reaches its targets |
|  | [Implement voting in an app](cap-governance/guides/implement-voting.md) (not written yet) | The steps to let voters decide on the changes of an app |
|  | [Make a template a target](cap-governance/guides/implement-a-target.md) (not written yet) | The steps to let a decision change a contract |
| `dec-operator` | [Overview](dec-operator/overview.md) (not written yet) | What a decentralized operator is, its terms and its limits |
|  | [Architecture](dec-operator/architecture.md) (not written yet) | How dec-operator is built, and its design decisions |
|  | [Modules](dec-operator/modules.md) (not written yet) | What each module of dec-operator is for, and when to import it |
|  | [On-ledger architecture](dec-operator/background/on-ledger.md) | The packages, contracts and interfaces of a decentralized operator |
|  | [Off-ledger components](dec-operator/background/off-ledger.md) | The software each member runs next to its participant node |
|  | [Onboarding a member](dec-operator/background/onboarding.md) | How a new member's node starts to host the decentralized party |
|  | [Implement the rules contract](dec-operator/guides/implement-the-rules.md) (not written yet) | The steps to write the rules contract of an operator and start it |
| `cap-exchange` | [Overview](cap-exchange/overview.md) | What cap-exchange is for, its terms, and what it leaves to the app |
|  | [Architecture](cap-exchange/architecture.md) (not written yet) | How cap-exchange is built, and its design decisions |
|  | [Modules](cap-exchange/modules/overview.md) | What each module is for, and how the helpers work together |
|  | [Accounts](cap-exchange/modules/accounts.md) | How a template finds the parties of an exchange, and checks their accounts |
|  | [TransferLegs](cap-exchange/modules/transfer-legs.md) | How a template builds the transfer legs of an exchange, and groups them by admin |
|  | [Settlement in the Token Standard](cap-exchange/background/settlement.md) | How allocations and transfers move tokens, and what the registries return |
|  | [Trust in token registries](cap-exchange/background/trust.md) | What a registry checks, and how a participant decides which registry code it runs |
|  | [Settle an exchange](cap-exchange/deep-dives/settling-an-exchange.md) | How the acceptance of an offer settles both transfer legs, and why the maker allocates in advance |
|  | [Trust and checks](cap-exchange/deep-dives/trust-and-checks.md) | What cap-exchange checks, and why a context states no admin |
| `cap-auctions` | [Overview](cap-auctions/overview.md) | Auctions that settle with the Token Standard V2, and their terms |
|  | [Architecture](cap-auctions/architecture.md) | The packages of cap-auctions, and why the helpers are separate from the templates |
|  | [Modules](cap-auctions/modules/overview.md) | What each module is for, and how the helpers work together |
|  | [Bid](cap-auctions/modules/bid.md) | How the close of an auction fetches, checks and closes the bids |
|  | [Settling auction exchanges](cap-auctions/background/settlement.md) | How an auction settles its exchanges at the close or at a claim |
|  | [Who confirms and who sees a transaction](cap-auctions/background/confirmation.md) | Which parties can stop a transaction, and what they see before it commits |
|  | [Trust in the executors](cap-auctions/background/trust.md) | What an allocation lets the executors do, and how to reduce that trust |
|  | [Build an auction format](cap-auctions/guides/build-a-format.md) (not written yet) | The steps to write an auction with the helpers of cap-auctions |
|  | [Testing](cap-auctions/testing/overview.md) | What the tests of cap-auctions must show, and why they are designed this way |
|  | [Sealed-bid auction tests](cap-auctions/testing/sealed.md) | The cases of an app that uses the sealed-bid templates |
|  | [Dutch auction tests](cap-auctions/testing/dutch.md) | The cases of an app that uses the Dutch templates |
|  | [Own template tests](cap-auctions/testing/own-templates.md) | The cases of an app that writes its own templates |
| `testing` | [Overview](testing/overview.md) (not written yet) | What is tested, how to run the tests and what CI runs |
|  | [Architecture](testing/architecture.md) (not written yet) | How the test packages are organized, and why |
|  | [Modules](testing/modules.md) (not written yet) | What each module with test helpers is for, and when to import it |
| `integration` | [Read Concordia contracts from a client](integration/reading-contracts.md) (not written yet) | How a client finds and reads Concordia contracts through their interfaces |
|  | [Run automation](integration/automation.md) (not written yet) | How an off-ledger service closes decisions and runs pending effects |
| `contributing` | [Write documentation](contributing/documentation.md) (not written yet) | Where each kind of page goes, and the writing rules |
|  | [Design decisions](contributing/design-process.md) (not written yet) | How a design decision is made, recorded and changed |
|  | [Release a version](contributing/releasing.md) (not written yet) | The checks, versions and tags of a release |
| | [Examples](examples.md) (not written yet) | What each example shows, and how to run it |

[`GLOSSARY.md`](../GLOSSARY.md) defines the terms, and the main [README](../README.md#examples) lists the examples.

## Archive

[`archive/`](archive/) has working notes, earlier designs and the outlines of pages that are not written yet. An outline has the same path as its page: `archive/cap-governance/guides/implement-voting.md` is the outline of `cap-governance/guides/implement-voting.md`. Where an archived page and another page disagree, the other page is correct.
