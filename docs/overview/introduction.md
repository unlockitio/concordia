<!-- SPDX-License-Identifier: Apache-2.0 -->

# Introduction to Concordia

What Concordia gives an app and what it covers

**Concordia** is a Daml library for multi-party workflows. It currently covers exchanges, auctions, decisions by vote and decentralized operators, and new workflows can be added.

These pages assume that the reader knows what a Daml template, a contract and a choice are ([Daml documentation](https://docs.canton.network)).

> **Pre-release.** No Concordia package is released. Until the first release, any package, interface, type or choice can change, be renamed or be removed.

## What an app gets

An app defines the templates of its workflow. For a sealed-bid or a Dutch auction, it can use those of Concordia instead. Concordia also gives it three things:

- **Interfaces.** Concordia defines interfaces for some contracts, such as vote records, auctions and bids. If the template of an app implements one, wallets, services and other apps can read and use its contracts without knowing the template. For example, a wallet written against the `Bid` interface can show the bids of any auction app whose bids implement it.
- **Helpers.** Functions that the choices of the app call to settle an exchange, apply a pricing rule, close a decision or execute its action.
- **Testing tools.** Daml Script code that an app can use in its tests. It sets up a test ledger with tokens, and simulates what runs outside the ledger, such as wallets, app backends and the service that closes decisions. Concordia does not provide the services themselves yet.

If all the code that reads or exercises an app's contracts knows their templates, a plain template that calls the helpers is enough.

## What Concordia covers

Concordia currently has five parts. An app uses only the parts it needs.

### cap-core: shared types and helpers

The other parts are built on it. It provides:

- **Names for contracts.** An `AuthenticId` names a contract by the parties that sign it and a name. It stays the same when the contract changes.
- **Checks.** A check returns the conditions that are not met. The choice then aborts, or ignores the input that failed. For example, a voter with two vote records does not block the decision for the others.
- **Checked fetches.** They read a contract and verify that it is the one the choice expects.

### cap-exchange: exchanges of two assets

An **exchange** is a trade between two parties. The **maker** proposes the terms and the **taker** accepts them. Each sends an asset to the other, and both transfers happen in one transaction or neither does. An over-the-counter (OTC) offer is an example.

The assets are tokens that follow the [Token Standard V2](https://github.com/canton-foundation/cips/blob/main/cip-0112/cip-0112.md). Each party sends its asset when the trade settles, or reserves it in advance.

### cap-auctions: auctions of one lot

A **principal** sells or buys a **lot**, an amount of one asset, and bidders compete for it. Each winner and the principal then make one exchange, which cap-exchange settles.

- In a **sealed-bid** auction, bidders place bids while bidding is open. The auction then closes, and a pricing rule sets the winners and the price: pay-as-bid, uniform price or Vickrey.
- In a **Dutch** auction, the price falls over time, and a bidder buys at the current price. The Dutch clock gives the current price.

Concordia also has the price clock of an English auction, in which the price rises, but no helpers for the rest of that format.

### cap-governance: decisions by vote

Voters decide whether an **action**, a change to one or more contracts, takes effect. The contracts it changes are its **targets**.

- A **vote record** is a contract that holds a decision: the proposed actions and the votes cast on them.
- A **resolver** is the contract that closes the decision. It evaluates the votes with a voting mechanism, and executes the accepted action with the authority of its signatories. Concordia includes the mechanism with which the Super Validators vote on changes to the Global Synchronizer.
- **Voting rights** are contracts that state how much each voter's vote weighs, for decisions where the weights differ.
- A **timelock** is a contract that executes an accepted action later. It can be cancelled before that.
- A **pending effect** is work that an executed action leaves for a later transaction.
- An **action confirmation** is a way to execute an action without a vote. Each confirmer states that it computed the same action, and the action executes when enough of them do. Concordia defines only its interfaces so far.

### dec-operator: decentralized operators

A **decentralized party** is a party that several organizations operate together, so that none of them can act alone. Those organizations are the members of a **decentralized operator**. For example, the Super Validators operate the party that governs the Global Synchronizer.

The **rules contract** records the members and the configuration of the operator. The members change it by vote, through cap-governance. Outside the ledger, each member runs a service, the **DecOperator service**, that applies those changes to the decentralized party.

## Next steps

- [Architecture](architecture.md): the parts of the library, how they relate and the main design decisions.
- [Packages](packages.md): where each package is in the repository, and what it holds.
- [Build and test Concordia](../get-started/build-and-test.md)
- [Examples](../../README.md#examples): what each example shows.
