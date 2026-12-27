<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-auctions

cap-auctions is a Daml library for building auctions that settle with the
Canton Token Standard V2. It is intended for developers who need to implement
an auction format in Daml. The library provides helpers, which check bids,
compute the outcome and settle it, and interfaces, which describe auctions
and bids in the same form in every format that implements them. For what a
wallet or another app can do with the interfaces, see
[Limits of the interfaces](#4-limits-of-the-interfaces).

[trust.md](background/trust.md) explains why the principal and the bidders trust the
executors, and how that trust can be reduced.

## 1. Auctions

An auction is an exchange where several bidders compete to buy or sell a lot
with one party. A mechanism decides which bids win and at what price, and the assets
then move between that party and the winners.

### 1.1. Terms

- *Principal*: The party the bidders exchange with. It sells the lot in a forward
  auction and buys it in a reverse auction.
- *Bidder*: A party that submits a bid.
- *Lot*: The asset being sold or bought, with the supply on offer and a reserve price.
- *Bid*: A bidder's participation in the auction. It holds the bidder's
  quotes and allocations.
- *Quote*: A price per unit of the lot at which the bidder is willing to buy or
  sell a certain amount of the lot.
- *Mechanism*: The rule that decides which quotes win, how much of the lot
  each winning quote buys or sells and at what price.
- *Allocation*: A Token Standard V2 allocation that reserves a party's assets
  or authorizes the receipt of assets for the auction, so that they can move
  at settlement.
- *Authorities*: The parties that run the auction. They propose it to the
  principal and the bidders, and resolve it.
- *Executors*: The parties that settle the auction. Every allocation of the
  auction names them. They can be the authorities or another set of parties
  (see [trust.md](background/trust.md)).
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
  pays or receives its own price. In a uniform-price auction every winning quote
  pays or receives the same clearing price, the price of the worst winning quote. In
  a Vickrey auction each winner's price is set by the value its winning quotes
  take from the other bidders.
- Lots and quantities. An auction can sell or buy one item, a divisible quantity of
  one asset, or several lots at once. A quote can ask for part of the supply.
  `auction-v1` sells or buys one lot (`AuctionTerms.lot`), which can be an item or a
  divisible quantity. Several lots need their own terms and quotes.
- Reserve price. Quotes below the reserve price (above it, in a reverse
  auction) do not win.

## 2. How cap-auctions authorizes the transfers

The lot and the payment are tokens at Token Standard V2 (CIP-0112)
registries, often at different ones. Every transfer of the outcome needs
the approval of its sender and of its receiver. The standard gives two ways
to give it:

- **Allocation.** A party approves in advance that it sends or receives in
  one settlement. A sending allocation locks the assets it needs. The
  executors settle the allocations of each registry together, and the
  settlements of several registries can run in one transaction, so every
  transfer takes effect or none does.
- **Transfer.** The sender moves its assets to the receiver directly. The
  receiver approves it in advance or accepts it later.

A principal that issues the lot itself, as in a name registry, creates the
winner's holding and needs neither.

When a party can approve depends on three factors:

- **When the outcome is fixed.** In a sealed-bid, English or uniform-price
  auction, the authorities fix it at the close, after bidding ends. In a
  pay-as-bid Dutch auction or a buy-now offer, the first bidder to claim the
  price fixes it in its own transaction.
- **Whether the party sends or receives.** A party that does not submit the
  transaction that fixes the outcome must lock what it sends in advance.
  Otherwise it could spend the assets first. A receiver locks nothing, so it
  can approve in advance or in that transaction, if its authority is there.
- **The registry.** Some registries complete an approval in one step. Others
  need a second step, such as an approval by the account's provider.

cap-auctions does not fix one sequence of steps. Its interfaces record each
party's approval under each registry in one form: an allocation made in
advance, or only the account, which the settlement approves with the
party's authority. The library gives one helper for each kind of step, and a
format combines the helpers that its timing and its registries allow. The
library supports three cases:

- **Settlement at the close.** Every sender allocates before bidding ends.
  Each receiver allocates in advance or at the close. All exchanges settle in
  the closing transaction, and the allocations that no exchange uses are
  released.
- **Settlement at each claim.** The principal allocates the lot in advance.
  The claiming bidder approves everything it sends and receives in its
  claim. Each claim settles one exchange, and the rest of the lot remains for
  the next claim.
- **A registry that needs a second step.** At the close, a receiver at such
  a registry allocates in advance, so the second step happens before the
  outcome. A claim either settles or fails, so every approval made in a
  claim must complete in one step.

[settlement.md](background/settlement.md) describes each case, the registries and the
helpers in detail.

![The sealed-bid format: its templates, the Concordia interfaces each one implements, and the Token Standard interfaces it uses](images/cap-auctions.svg)

## 3. Example: a sealed-bid auction

The [sealed single-lot example](../../examples/auctions/sealed-single-lot/)
settles at the close:

1. The authorities propose the auction to the principal.
2. The principal allocates the lot and its receipt of the payment, and
   accepts.
3. Each bidder allocates its payment and its receipt of the lot, and
   submits its quotes with the allocations.
4. After bidding ends, the authorities close the auction. The mechanism
   picks the winner and the price.
5. In the same transaction, the close settles both transfers with the
   allocations made before it, and releases the allocations of the bidders
   that lost.

The authorities run the auction. The executors settle it: every allocation
of the auction names them, and only they can settle or release it. The same
parties can hold both roles.

![A sealed-bid auction: setup, bidding and the close](images/sealed-bid.svg)

If any approval or settlement fails, the close aborts and no exchange settles.
For a format that settles at each claim, see the
[Dutch single-lot example](../../examples/auctions/dutch-single-lot/).

## 4. Limits of the interfaces

A wallet or an app can read an auction through the `Auction` interface, and
a bid through the `Bid` interface, without knowing their templates. It sees
only the contracts that its user's party can see. To bid, it needs more:

- **The bid choice can belong to the format.** In the sealed-bid example, a
  bidder bids with a choice of the `BidProposal` interface. In the Dutch
  example, it bids with `DutchAuction_Bid`, a choice of the auction's
  template, because its arguments depend on how the bidder pays.
- **The allocations depend on the format.** In the sealed-bid example, a
  bidder allocates its payment and its receipt of the lot before it bids. In
  the Dutch example, it allocates only the receipt and pays by transfer.

A bidder therefore normally bids through the frontend of the auction's app.
The frontend builds the command, and the bidder's wallet can sign and submit
it through the dApp API
([CIP-0103](https://github.com/canton-foundation/cips/blob/main/cip-0103/cip-0103.md)).

An app can close its auction with the helpers of cap-auctions without
implementing the `Bid` interface in its bid template. The template then
defines what the close reads of a bid, and how the close archives it
([Bid](modules/bid.md#a-template-without-the-bid-interface)).
Wallets that read bids through `Bid` do not show the bids of such an app.

No wallet or app outside this repository is known to use the interfaces yet.
