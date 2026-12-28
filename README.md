<!-- SPDX-License-Identifier: Apache-2.0 -->

# Concordia

A Daml library for multi-party workflows on Canton

Many workflows on the [Canton Network](https://www.canton.network) involve several parties that cannot act for each other. Concordia provides [Daml](https://docs.canton.network) packages for specific workflows of this kind. It currently covers:

- **Exchanges:** two parties trade two assets, and both transfers settle in one transaction, with the Token Standard V2.
- **Auctions:** bidders compete for one lot in a sealed-bid or Dutch auction, which settles with the Token Standard V2.
- **Decisions by vote:** voters cast votes, a voting mechanism evaluates them, and the accepted action executes immediately or later.
- **Decentralized operators:** members operate a decentralized party together, and change its members and configuration by vote.

An app defines the main templates of its workflow, and their choices call Concordia's helpers. For a sealed-bid or a Dutch auction, it can use the templates that Concordia provides. Concordia also defines interfaces for some contracts, such as vote records, auctions and bids. If a template implements one, wallets, automation and other apps can work with its contracts without knowing the template. For example, a wallet that supports the `Bid` interface can show the bids of every app that implements it.

Each workflow has its own packages, and an app uses only those it needs. A workflow can build on another: auctions settle through the exchange packages, and decentralized operators change their rules through the governance packages. All of them use a small core of ids, checks and checked fetches, and new workflows can be added in the same way. An app can also combine them: in the [name registry](examples/dec-name-registry/README.md), members govern the registry by vote, and expired names are sold in a Dutch auction.

> **Pre-release.** No package is released, and the library is not in production. Until the first release, any package, interface, type or choice can change, be renamed or be removed.

## Packages

| Part | What it is for | Documentation |
| --- | --- | --- |
| [`cap-core`](cap-core) | The types and helpers that the other parts share | [Packages](docs/overview/packages.md) |
| [`cap-exchange`](cap-exchange) | Exchanges of two assets between two parties, settled in one transaction with the Token Standard V2 | [cap-exchange](docs/cap-exchange/overview.md) |
| [`cap-auctions`](cap-auctions) | Sealed-bid and Dutch auctions of one lot, settled with the Token Standard V2 | [cap-auctions](docs/cap-auctions/overview.md) |
| [`cap-governance`](cap-governance) | Decisions by vote, and the execution of the accepted action | [cap-governance](docs/cap-governance/overview.md) |
| [`dec-operator`](dec-operator) | A decentralized party that its members operate together, and whose rules they change by vote | [Decentralized operator](docs/dec-operator/background/on-ledger.md) |

The other folders are `examples/`, `docs/`, `scripts/`, `lib/` (the Token Standard DARs that the packages depend on) and `api/` (a Java reader of the interface views).

## Quick start

The build requires JDK 17, `dpm` and Daml SDK 3.7.7. [Build and test Concordia](docs/get-started/build-and-test.md) describes how to install them.

From the repository root, build every package, then run the OTC offer example on the in-memory ledger of Daml Script:

```bash
dpm build --all
DPM_SDK_VERSION=3.7.7 dpm test --package-root examples/exchange/otc-offer/demo
```

`DPM_SDK_VERSION` matters if a newer SDK is also installed: `dpm test --package-root` can use that one, and then fails with `cannot satisfy --package`.

[Build and test Concordia](docs/get-started/build-and-test.md) also covers the library tests, running the examples on a Canton sandbox, and [depending on the library from another package](docs/get-started/build-and-test.md#depend-on-concordia-from-your-package).

## Examples

| Example | What it shows |
| --- | --- |
| [OTC offer](examples/exchange/otc-offer/README.md) | A maker offers a taker an exchange of two assets, and the taker's acceptance settles it. |
| [Sealed single-lot auction](examples/auctions/sealed-single-lot/README.md) | Bidders place bids while bidding is open, and the close awards the lot and settles every exchange. Pay-as-bid, uniform-price and Vickrey pricing. |
| [Dutch single-lot auction](examples/auctions/dutch-single-lot/README.md) | The price of a lot falls over time, and each bid settles in its own transaction. |
| [Name registry](examples/dec-name-registry/README.md) | A decentralized party operates a registry of names. Its registrars govern the registry by vote, and expired names are sold in a Dutch auction. |

## Documentation

- [Introduction](docs/overview/introduction.md): what the library covers, what an app gets and what is left out.
- [Architecture](docs/overview/architecture.md): the parts of the library, how they relate and the main design decisions.
- [Packages](docs/overview/packages.md): a map of the repository.
- [Documentation index](docs/README.md): a map of the documentation, and where to start.
- [Glossary](GLOSSARY.md): the terms that the documentation uses.

## Contributing

Open an issue before starting a substantial change, because the interfaces still change. Pull requests go to the `dev` branch. [`CONTRIBUTING.md`](CONTRIBUTING.md) gives the steps, [`NAMING.md`](NAMING.md) the naming conventions and [`DAML_STYLE.md`](DAML_STYLE.md) the Daml style guide.

## License

Apache License 2.0. See [`LICENSE`](LICENSE).
