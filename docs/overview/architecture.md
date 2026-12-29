<!-- SPDX-License-Identifier: Apache-2.0 -->

# Architecture

The parts of Concordia, how they relate, and the design decisions that shape them

![The five parts of Concordia, an example app that uses them and the Token Standard, with an arrow for each use](images/architecture-overview.svg)

Concordia has five parts, each a set of Daml packages. The app in the diagram is an example, the [name registry](../../examples/dec-name-registry/README.md). The diagram leaves out a use when only types are imported.

- **cap-core** holds the types and helpers that the other parts share: contract identities, checks and checked fetches. It depends on no other part.
- **cap-governance** covers decisions by vote and the execution of the accepted action.
- **dec-operator** covers a decentralized party that its members operate together. It builds on cap-governance: the members change the rules contract by vote.
- **cap-exchange** covers the exchange of two assets between two parties, settled in one transaction through the Token Standard V2.
- **cap-auctions** covers auctions of one lot. It builds on cap-exchange: each winner gets one exchange with the principal.

## Design decisions

### Governance and exchanges are independent

cap-governance and dec-operator do not depend on cap-exchange or cap-auctions, and neither of those depends on them. An app can use votes without auctions, or auctions without votes. An app that needs both combines them in its own templates, as the name registry does.

### Interfaces are frozen, and the checks stay outside them

A Daml package that defines an interface cannot be upgraded. Concordia therefore keeps interfaces, and the types they use, in their own packages (`-v1`), which do not change after the first release. These packages never depend on a helper package.

The checks and the logic are in helper packages (`-utils`), which can be upgraded. The choices of an interface call the implementation of the template, and their doc comments state the rules it must follow. Three choices need no implementation: `VoteRecord_Consume` and `Bid_Close` only archive the contract, and `VotingRights_PublicFetch` only returns its view. The template calls the helpers that check those rules. A fix to a check then needs a new helper version and no new interface.

The interface alone does not enforce the rules. A client that exercises an interface choice relies on the template that implements it.

### Helpers are split into modules by task

Each `-v1` package has one module. A helper package has one module for each task of the developer who uses it. The tasks differ in each part:

| Part | Helper modules are split by | Example |
| --- | --- | --- |
| cap-core, cap-exchange | Topic | `Cap.Core.Checks`, `Cap.Exchange.Utils.Common.Settlement` |
| cap-governance | Step of a decision, with one module per vote mechanism | `Cap.Governance.Utils.Cast`, `Cap.Governance.Mechanisms.Splice` |
| cap-auctions | Auction format | `Cap.Auctions.Utils.Sealed`, `Cap.Auctions.Utils.Dutch` |

The sealed-bid and the Dutch templates of cap-auctions each import one module of cap-auctions-utils, the one of their format. That module exports the helpers in the order in which the choices use them. The name registry settles its Dutch auction in its own way, and imports only the clock helpers. The code that several formats share is in the modules under `Cap.Auctions.Utils.Common`.

### Tests are separate from the library and from the examples

Each part has its tests in packages of their own, and no library test depends on an example. There are four kinds of test package:

- **Unit tests** (`tests/unit`) test the helpers without a token registry, the app with which an issuer issues and manages its tokens. Every part has them.
- **Ledger tests** (`tests/ledger`) set up a ledger and test contracts on it. Those of cap-exchange and cap-auctions settle against test token registries, and the demos of the examples use the same setup. Those of cap-core use templates of their own. cap-governance and dec-operator have no ledger tests, so some of their unit tests submit to the ledger.
- **Test templates** (`test-templates`) are templates that call the helpers, so that the ledger tests do not need the templates of an example. cap-exchange and cap-auctions have them. Those of cap-auctions are only for bids that do not implement the `Bid` interface. cap-governance also has test templates, which are for the tests of an app.
- **Script helpers** (`testing`) simulate what happens off-ledger. They model registries, wallets, app backends and the service of a dec-operator member. Every part except cap-core has them. The examples use them too.

## Next steps

- [Packages](packages.md): where each package is in the repository.
- [Examples](../../README.md#examples)
