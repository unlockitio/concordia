<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-auctions

cap-auctions is a Daml library for building auctions that settle with the
Canton Token Standard V2. It is intended for developers who need to implement
an auction format in Daml. The library provides interfaces and helpers. The
interfaces define a standard for auctions on Canton, so wallets and apps
written against them work with any auction format that implements them.

Canton has no auction library today, only proposals and early designs.

This document has five sections:

- [Section 1](#1-auctions) describes what an auction is, defines the terms
  used in the rest of the document, and lists the types of auctions.
- [Section 2](#2-token-standard-v2) describes why an auction
  needs the Token Standard V2 and what it brings.
- [Section 3](#3-when-the-parties-allocate) describes when each party can
  authorize its transfers, and why this differs between auctions.
- [Section 4](#4-how-cap-auctions-handles-the-differences) describes how
  cap-auctions handles these differences.
- [Section 5](#5-example-a-sealed-bid-auction) shows one auction from start
  to settlement.

[trust.md](trust.md) explains why the principal and the bidders trust the
executors, and how that trust can be reduced.

## 1. Auctions

An auction is a trade where several bidders compete to trade a lot with one
party. A mechanism decides which bids win and at what price, and the assets
then move between that party and the winners.

### 1.1. Terms

- *Principal*: The party the bidders trade with. It sells the lot in a forward
  auction and buys it in a reverse auction.
- *Bidder*: A party that submits a bid.
- *Lot*: The asset being traded, with the supply on offer and a reserve price.
- *Bid*: A bidder's participation in the auction. It holds the bidder's
  quotes and allocations.
- *Quote*: A price per unit of the lot at which the bidder is willing to trade
  a certain amount of the lot.
- *Mechanism*: The rule that decides which quotes win, how much of the lot
  each winning quote trades and at what price.
- *Allocation*: A Token Standard V2 allocation that reserves a party's assets
  or authorizes the receipt of assets for the auction, so that they can move
  at settlement.
- *Authorities*: The parties that run the auction. They propose it to the
  principal and the bidders, and resolve it.
- *Executors*: The parties that settle the auction. Every allocation of the
  auction names them. They can be the authorities or another set of parties
  (see [trust.md](trust.md)).
- *Resolver*: The contract that computes the outcome. It can be created for
  one auction, or be a standing contract that resolves many auctions.
- *Resolution*: The step that collects the bids, checks them, runs the
  mechanism and produces the transfers of the outcome.
- *Settlement*: The step that moves the assets. It can happen in the same
  transaction as the resolution.

### 1.2. Types of auctions

Auctions differ along several dimensions:

- Direction. In a forward auction the principal sells the lot and the highest
  quotes win. In a reverse auction the principal buys the lot and the lowest
  quotes win. cap-auctions uses the same interfaces for both directions.
- Bidding format. In a sealed-bid auction each bidder submits its quotes once
  and no bidder sees the other quotes. In a clock auction the price moves over
  time and bidders quote at the current price. In a Dutch auction the price
  falls until the quotes claim the whole supply. In an English auction the
  price rises until the quoted amounts no longer exceed the supply.
- Pricing rule. In a pay-as-bid (first-price) auction each winning quote
  trades at its own price. In a uniform-price auction every winning quote
  trades at the same clearing price, the price of the worst winning quote. In
  a Vickrey auction each winner's price is set by the value its winning quotes
  take from the other bidders.
- Lots and quantities. An auction can trade one item, a divisible quantity of
  one asset, or several lots at once. A quote can ask for part of the supply.
- Reserve price. Quotes below the reserve price (above it, in a reverse
  auction) do not win.

## 2. Token Standard V2

The Canton Network Token Standard V2 (CIP-0112) provides the interfaces for the allocation and
settlement logic, so an auction works with any token that implements the
standard. The lot and the payment are
tokens held at token registries, often at different ones. 

An allocation reserves a party's assets for one settlement. The party
approves the reservation before the outcome is known, and the executors decide
at settlement which transfers it covers, up to the reserved amount. A
settlement moves the assets of several allocations in one transaction, even
across registries, and releases what the transfers do not use.


## 3. When the parties allocate

Each transfer of the outcome has two sides: the sender sends and the receiver
receives. The settlement moves the assets only if an allocation authorizes
every side of every transfer. A party can authorize its sides at two times:

- **Before the outcome.** The allocation reserves an amount, and the
  executors choose at settlement which transfers it covers. The party does
  not need to take part in the settlement.
- **At settlement.** The allocation covers exactly the party's transfers of
  the outcome. The party must act in the transaction that settles, or have
  signed a contract that acts in it for the party.

Which time a party can use depends on three things:

- **Whether it sends or receives.** What a party sends must be reserved
  before the outcome, unless the party settles itself. A party that receives
  reserves nothing, so it can authorize at either time.
- **Whether it is in the settling transaction.** The principal signs the
  auction, so the auction can authorize the principal's sides at settlement.
  A bidder's sides can be authorized at settlement when the bidder settles,
  or when the settlement acts on a contract the bidder signed.
- **The token registry.** Some registries create an allocation in one step.
  Others need further steps, such as an approval. An allocation that cannot
  be created in one step must exist before the settlement starts.

The formats differ as a result. In a sealed-bid auction, each party reserves
before bidding closes what it may have to send, and the winners receive at
the resolution. In a Dutch auction, a bidder does not know in advance that it
wins. The first bidder to accept the price authorizes all its sides when it
accepts, and the auction settles in the same transaction.

## 4. How cap-auctions handles the differences

cap-auctions does not fix when a party allocates. It fixes what every
auction has in common, and lets the format decide the rest.

- **One description of a party's sides.** For each token registry, a party
  gives either an allocation made before the outcome or an account to
  receive into at settlement. The principal and the bidders use the same
  description, so wallets read every format the same way.
- **The format chooses what it accepts.** A format can accept both kinds, or
  require every allocation before the outcome. Receiving at settlement runs
  the receiver's registry inside the settling transaction. If that
  allocation cannot be created, the whole settlement fails. A format that
  must not depend on this requires allocations made before the outcome.
- **One settlement for both kinds.** The settlement groups the transfers by
  token registry and requires one authorization for each side. An
  allocation made before the outcome is given the sides it covers at
  settlement. An allocation made at settlement already has them.
- **One settlement for each time of settling.** A format settles every trade
  at the resolution, or one trade each time a bidder accepts, with the
  principal's reservation carried to the next trade.

## 5. Example: a sealed-bid auction

This example is one instance of the choices in section 4. The principal and
the bidders reserve before bidding closes what they may have to send. The
winners receive into the accounts they gave in their bids, at the
resolution.

The authorities run the auction: they propose it, invite the bidders, see the
bids and resolve the auction. The executors settle it: every allocation of the
auction names them, and only they can settle or cancel it. The two roles can
be held by the same parties or by different ones.

```mermaid
sequenceDiagram
  participant A as Authorities
  participant E as Executors
  participant P as Principal
  participant B as Bidder
  participant R as Token registries
  A->>P: propose the auction
  P->>R: reserve the lot
  P->>A: accept
  A->>B: invite
  B->>A: accept, creates the bid
  B->>R: reserve the payment
  B->>A: set the bid's allocation and receiving account
  B->>A: quote
  Note over A: bidding closes
  A->>R: resolve: the winners and the principal allocate what they receive
  A->>E: the outcome
  E->>R: settle, cancel the unused reservations
```

The resolution and the settlement happen in one transaction.
