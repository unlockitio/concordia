<!-- SPDX-License-Identifier: Apache-2.0 -->

# Packages

Where each package of the library is in the repository

A **package** is a set of Daml modules that are compiled together under one name and version, such as `cap-exchange-utils` 0.1.0. A **module** is one Daml source file. The compiler writes the package to a **DAR** file, which also contains the packages it depends on. An app lists the DARs it uses as dependencies and imports modules from them.

![The directories of the repository, with one row per part of the library and one column per kind of package](images/repository-map.svg)

Each part of the library is a directory at the root of the repository. Each box inside it is a kind of package.

## The kinds of package

- **`utils`:** the helper functions that the choices of a template call. An app calls them from its own templates, and the templates of Concordia call them too.
- **`templates`:** the templates that dec-operator provides, for example to request membership, and the helpers to execute the members' actions.
- **`sealed` and `dutch`:** the templates of cap-auctions, one package for each kind of auction. In a sealed-bid auction, bidders place bids that one choice closes. In a Dutch auction, the price falls over time and each bid settles at once.
- **`testing`:** models of what runs outside the ledger, and the setup of a test ledger. They are written in Daml Script, the language for tests and scripts that submit commands to a ledger. That of cap-governance closes decisions and runs pending effects. That of dec-operator is the service of one member. Those of cap-exchange and cap-auctions set up a ledger with token registries, and simulate the wallets and app backends.
- **`test-templates`:** the templates through which the ledger tests of cap-exchange call the helpers. Those of cap-auctions are for bids that do not implement the `Bid` interface. Those of cap-governance are for the tests of an app.
- **`tests/unit` and `tests/ledger`:** the tests. Unit tests check the helpers, and ledger tests check contracts on a test ledger. The ledger tests of cap-exchange and cap-auctions also use test token registries.

## Interfaces and types

| Part | Package | Holds |
| --- | --- | --- |
| cap-core | `authentic-id/types` | `AuthenticId`, which names a contract by the parties that sign it and a name |
| cap-governance | `vote` | The vote record: one decision, its proposed actions and the votes cast on it |
| | `voting` | The choices of a resolver to cast a vote and to close a decision |
| | `voting-rights` | The contracts that state how much each vote weighs |
| | `execution` | How an accepted action executes: its targets, the timelock and pending effects |
| | `confirmation` | Executing an action when enough confirmers state the same one, without a vote |
| dec-operator | `rules` | The rules contract: the members and the configuration of a decentralized operator |
| cap-exchange | `exchange` | The terms of an exchange and the accounts of the maker and the taker. It has types only, no interface. |
| cap-auctions | `auction` | The auction. It also has the types that auctions and bids share, such as what the auction sells or buys and its schedule. |
| | `bid` | A bid with its quotes, and the choice that archives it when the auction closes |

## From a directory to a package name

A package name is the name of the part, the directory and a suffix for its kind. For example, `cap-governance/voting` is `cap-governance-voting-v1`, and `cap-auctions/utils` is `cap-auctions-utils`. Three cases differ: `cap-exchange/exchange` is `cap-exchange-v1`, `cap-auctions/sealed` and `cap-auctions/dutch` end in `-templates`, as in `cap-auctions-sealed-templates`, and the `types` directory of cap-core is not in the name, so `cap-core/authentic-id/types` is `cap-core-authentic-id-v1`.

`multi-package.yaml` lists every package in build order. [`NAMING.md`](../../NAMING.md#packages) lists the suffixes.

## Next steps

- [Architecture](architecture.md): how the parts relate and the main design decisions.
- [Build and test Concordia](../get-started/build-and-test.md)
