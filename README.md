<!-- SPDX-License-Identifier: Apache-2.0 -->

# Concordia

A Daml library for workflows in which several parties are needed to reach an outcome on Canton

Many workflows on the [Canton Network](https://www.canton.network) depend on several parties that cannot act for each other, for example compete for an asset, agree on a trade or operate a service together. These workflows have the same steps:

1. **Inputs.** Each party submits its input, such as a vote, a bid or an acceptance.
2. **Rule.** A rule that the parties know in advance turns the inputs into an outcome.
3. **Effect.** The outcome changes contracts on the ledger, with the authority of the parties it binds. It can change a configuration, move assets or start another workflow.

Concordia provides [Daml](https://docs.canton.network) packages for these steps. An app defines its own templates, and their choices call Concordia's helpers to check the inputs, apply the rule and execute the outcome. Concordia also defines interfaces, so that wallets, automation and other apps can work with the contracts of any app that implements them. For example, a wallet that supports the `Bid` interface can show the bids of every auction app that implements it.

The library has packages for governance, exchanges, auctions and decentralized operators. They share a core that depends on none of them, so packages for other workflows can use it too.

> **Pre-release.** No package is released, and the library is not in production. Until the first release, any package, interface, type or choice can change, be renamed or be removed.

## Packages

| Part | What it is for | Documentation |
| --- | --- | --- |
| [`cap-core`](cap-core) | The types and helpers that the other parts share: contract identities, checks, checked fetches and time windows | [cap-core](docs/overview/architecture.md#cap-core) |
| [`cap-governance`](cap-governance) | Decisions by vote, and the execution of the accepted action | [cap-governance](docs/governance/overview.md) |
| [`cap-exchange`](cap-exchange) | Exchanges of two assets between two parties, settled in one transaction with the Token Standard V2 | [cap-exchange](docs/exchange/overview.md) |
| [`cap-auctions`](cap-auctions) | Sealed-bid and Dutch auctions of one lot, settled with the Token Standard V2 | [cap-auctions](docs/auctions/overview.md) |
| [`dec-operator`](dec-operator) | A decentralized party that its members operate together, and whose rules they change by vote | [Decentralized operator](docs/dec-operator/ON-LEDGER.md) |

The other folders are `examples/`, `docs/`, `scripts/`, `lib/` (the Token Standard DARs that the packages depend on) and `api/` (a Java reader of the interface views).

## Quick start

The build requires JDK 17, `dpm` and Daml SDK 3.5.11. [Build and test Concordia](docs/get-started/build-and-test.md) describes how to install them.

From the repository root, build every package, then run the OTC offer example on the in-memory ledger of Daml Script:

```bash
dpm build --all
DPM_SDK_VERSION=3.5.11 dpm test --package-root examples/exchange/otc-offer/demo
```

`DPM_SDK_VERSION` matters if a newer SDK is also installed: `dpm test --package-root` can use that one, and then fails with `cannot satisfy --package`.

[Build and test Concordia](docs/get-started/build-and-test.md) also covers the library tests, running the examples on a Canton sandbox, and [depending on the library from another package](docs/get-started/build-and-test.md#depend-on-cap-from-your-package).

## Examples

| Example | What it shows |
| --- | --- |
| [OTC offer](examples/exchange/otc-offer/README.md) | A maker offers a taker an exchange of two assets, and the taker's acceptance settles it. |
| [Sealed single-lot auction](examples/auctions/sealed-single-lot/README.md) | Bidders place bids while bidding is open, and the close awards the lot and settles every exchange. Pay-as-bid, uniform-price and Vickrey pricing. |
| [Dutch single-lot auction](examples/auctions/dutch-single-lot/README.md) | The price of a lot falls over time, and each bid settles in its own transaction. |
| [Name registry](examples/dec-name-registry/README.md) | A decentralized party operates a registry of names. Its registrars govern the registry by vote, and expired names are sold in a Dutch auction. |

## Documentation

- [Introduction](docs/overview/introduction.md): what the library covers, what an app gets and what is left out.
- [Architecture](docs/overview/architecture.md): how the packages depend on each other and how an app composes them.
- [Documentation index](docs/README.md): every page, by part and by reader. It marks the pages that are still outlines.
- [Glossary](GLOSSARY.md): the terms that the documentation uses.

## Contributing

Open an issue before starting a substantial change, because the interfaces still change. Pull requests go to the `dev` branch. [`NAMING.md`](NAMING.md) gives the naming conventions.

## License

Apache License 2.0. See [`LICENSE`](LICENSE).
