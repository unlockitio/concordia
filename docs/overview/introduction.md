# Introduction to Concordia

What CAP covers, what it gives your app, and what it leaves out

**Concordia** is the reference implementation of the Canton Allocation Primitives (**CAP**), a Daml library for decisions by vote, auctions and other multi-party workflows. In each, several parties submit inputs, a rule turns the inputs into an outcome, and the outcome changes contracts on the ledger.

> **Pre-release.** No CAP package is released. Until the first release, any package, interface, type or choice can change, be renamed or be removed. The first release freezes every package that defines interfaces, because an interface definition cannot be upgraded ([Smart contract upgrade](https://docs.canton.network/appdev/deep-dives/smart-contract-upgrade)). [Versioning and upgrades](versioning-and-upgrades.md) describes what can change after that.

## What CAP covers

CAP has four parts, each a set of Daml packages:

- **cap-governance: decisions by vote.** Voters cast votes on a decision. A **resolver**, a contract of a template that an app writes, closes the decision with a voting mechanism, such as the vote of the Splice DSO. The accepted action executes with the authority of the resolver's signatories. It executes in the transaction that closes the decision, or later through a timelock that can be cancelled.
- **cap-auctions: auctions that settle through the Token Standard.** A principal sells or buys a lot from competing bidders. Settlement moves the assets through Token Standard V2 allocations ([CIP-0112](https://github.com/canton-foundation/cips/blob/main/cip-0112/cip-0112.md)), which reserve a party's assets, or authorize their receipt, for the auction. CAP provides helpers for sealed-bid and English ans Dutch clock formats over a single lot, and three pricing rules: pay-as-bid, uniform price and Vickrey.
- **dec-operator: decentralized operators.** A **decentralized party** is hosted on several participant nodes, and a threshold of them must confirm every transaction it signs. A **decentralized operator** is a set of members that operate one decentralized party together, as the Super Validators operate the DSO party ([SV governance reference](https://docs.canton.network/overview/reference/sv-governance-reference)). The members change the operator's rules contract by vote, through cap-governance: they add and remove members, and change the configuration, payout weights and synchronizer states. Each member's off-ledger automation service changes the topology of the decParty to match the rules contract.
- **cap-core: shared types and helpers.** The `AuthenticId` type names a contract without its contract ID, by the parties that sign it and a name. The other parts also use the checks, time windows and checked fetches of cap-core. The checks cover the bids and votes that a resolver reads. A failed check can either abort for example in a contract that does not match the id it presents or be ignored so that one invalid input does not block the decision or the auction, for example a voter that has two vote records.

## What your app gets

Your app writes the templates of its workflow. CAP gives it three things:

- **Interfaces.** Code that does not know your templates reads and exercises your contracts through the interfaces that the templates implement. Such code includes other apps, wallets, the automation models below and the DecOperator service of each member of a decentralized operator. For example, a wallet written against the `Bid` interface can show the bids of any auction format whose bids implement it.
- **Helpers.** The doc comments of the interface choices list the rules that an implementation must follow, and the utility packages provide helpers that check them. Your choice calls the helper instead of writing the check. The utility packages also provide helpers that do other work, such as closing a decision, executing its action, applying a pricing rule and settling an auction.
- **Automation models.** `cap-governance-automation` models, in Daml Script, the automation that closes decisions and runs their pending effects. It acts only through the cap-governance interfaces, and your app supplies what their views do not give. A second model covers the DecOperator service. This automation service is a future extension of hte library, it is not provided yet.

## When a template is enough

CAP defines an interface only where code must work with a contract whose template it does not know when it is compiled. If no such code reads or exercises your contracts, a plain template is enough, and implementing a CAP interface adds nothing.

The helpers work through type classes, such as `IsVoteRecord`, or through the interfaces and plain values of their types, such as a bid's `[Quote]`, so that you can write instances of them for your own templates without depending on the interfaces. 

## What CAP leaves out

- **Other formats.** CAP does not implement yet complex mechanisms such as combinatorial auctions, continuous double auctions, delegated voting or quadratic funding.
- **Custody, matching engines and off-ledger settlement.** cap-auctions covers only what the ledger enforces.
- **User interfaces, indexers and wallets.** CAP is a Daml library for now. Its examples run as Daml Script, in memory or on a Canton sandbox.

## Next steps

- [Architecture](architecture.md): how the packages depend on each other and how an app composes them.
- [Build and test Concordia](../get-started/build-and-test.md)
- [Tutorial: govern an app with a decentralized operator](../get-started/tutorial-governed-app.md)
- [Tutorial: run a sealed-bid auction](../get-started/tutorial-auction.md)
- [Examples](../examples.md): what each example shows and how to run it.
