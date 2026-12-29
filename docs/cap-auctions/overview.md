<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-auctions

cap-auctions is a Daml library for building auctions that settle with the
Canton Token Standard V2. It is intended for developers of apps that run
auctions, with the templates of the library or with their own. The library
provides:

- **Templates** for a sealed-bid and a Dutch auction of one lot.
- **Helpers**, which check bids, compute the outcome and settle it.
- **Interfaces**, which describe auctions and bids in the same form in every
  format that implements them.

[What an app uses](#13-what-an-app-uses) explains which of these an app needs.
For what a wallet or another app can do with the interfaces, see
[Limits of the interfaces](#4-limits-of-the-interfaces). For who can stop a
sealed-bid auction and who sees the bids, see
[Limits of a sealed-bid auction](#5-limits-of-a-sealed-bid-auction).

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
  (see [trust.md](background/trust.md)). The templates of the library require
  each executor to be one of the authorities.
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
- Bidding format. In a sealed-bid auction each bidder submits its quotes
  while bidding is open, and no bidder sees the quotes of the others. In a clock auction the price moves over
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

### 1.3. What an app uses

An **auction format** is one way to run an auction, such as sealed-bid or
Dutch. cap-auctions has ready templates for these two formats:

| | Sealed-bid templates | Dutch templates |
|---|---|---|
| Who can bid | The bidders that the authorities invite | Any party that receives the auction contract from the app |
| What the principal does | Sells or buys the lot | Sells the lot |
| The price for a winner | Set by one of three pricing rules: pay-as-bid, uniform price or Vickrey | The price at the time of its bid |
| When the assets move | After bidding ends, for all winners together | At each bid |

What an app uses depends on how close its auction is to these templates:

- **The templates fit.** The app uses them and writes no templates of its own.
  For example, a company sells 10 bonds to three investors that it invites,
  and the best prices win.
- **The format fits, but the contracts do not.** The app writes its own
  templates and calls the helpers of the format. For example, each bid must
  also store the membership number of the bidder. An app cannot add a field to
  a template of the library.
- **The format does not fit.** The app writes its own templates and calls only
  the helpers that it needs, such as the one that computes the price of a
  Dutch auction. For example, the [name registry](../../examples/dec-name-registry/README.md)
  sells a name in a Dutch auction whose payment goes to several parties, and
  each of the library's auctions pays only one.

[Architecture](architecture.md) shows the packages for each case.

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
  Otherwise it could spend the assets first. A receiver locks nothing. It
  approves in advance, or takes part in the sender's transfer.
- **The registry.** Some registries complete an approval in one step. Others
  need a second step, such as an approval by the account's provider.

cap-auctions does not fix one sequence of steps. Its interfaces record each
party's accounts and the allocations it made. The library gives one helper for each kind of step, and a
format combines the helpers that its timing and its registries allow. The
library supports two cases:

- **Settlement at the close.** Every party allocates before bidding ends, what
  it sends and what it receives. All exchanges settle in the closing
  transaction, and the allocations that no exchange uses are released.
- **Settlement at each claim.** The principal allocates the lot in advance.
  The claiming bidder approves its receipt of the lot in advance, and pays by
  transfer in its claim. Each claim settles one exchange, and the rest of the
  lot remains for the next claim.

In both cases, every allocation exists before the transaction that settles it.
A registry that needs a second step to create an allocation therefore does not
block the settlement. The transfer of a claim must complete in one step, and
the claim fails otherwise.

[settlement.md](background/settlement.md) describes each case, the registries and the
helpers in detail.

![The sealed-bid format: its templates, the Concordia interfaces each one implements, and the Token Standard interfaces it uses](images/cap-auctions.svg)

## 3. Example: a sealed-bid auction

The sealed-bid templates (`cap-auctions-sealed-templates`) settle at the close.
The [sealed single-lot example](../../examples/auctions/sealed-single-lot/) runs
them:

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

- **The bid choice belongs to the format.** In a sealed-bid auction, a bidder
  bids with a choice of the template `SealedBidProposal`. In a Dutch auction,
  it bids with `DutchAuction_Bid`, a choice of the template `DutchAuction`.
  The arguments depend on how the bidder pays.
- **The allocations depend on the format.** In a sealed-bid auction, a
  bidder allocates its payment and its receipt of the lot. In a Dutch auction,
  it allocates only the receipt and pays by transfer.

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

## 5. Limits of a sealed-bid auction

These limits hold for the sealed-bid templates. The close is one transaction.
Each party acts on the ledger through a participant node, and Canton commits
the close only if the nodes of the principal, the authorities, the token
registries and every bidder in the close confirm it.
[Who confirms and who sees a transaction](background/confirmation.md)
explains the rules behind these limits.

- **Any bidder in the close can block it, even one that lost.** Each bidder
  signs its bid. If its node is offline or refuses to confirm, no exchange
  settles. The authorities can close the auction again without that bid.
- **Leaving out a bid can change the result.** The next bid can win instead.
  Under uniform-price and Vickrey, a losing bid can also set the price that
  the winners pay.
- **A bidder cannot verify that the close included every bid.** The authorities
  choose the bids that they pass to the close, and the bidders do not see that
  list ([Bid](modules/bid.md#limits)).
- **The principal can block the close, and the authorities cannot close
  without it.** It signs the auction, and its assets move.
- **The principal sees every bid in the close before it confirms.** It can
  refuse an outcome that it does not like, and it then knows the quotes of an
  auction that did not settle. The bidders do not see each other's bids.
- **An extra observer also sees every bid in the close.** The authorities can
  name extra observers in the auction proposal, such as an auditor. The bid
  proposal does not show them to the bidders. The participant node of each must
  vet the packages of the close, or the close fails.
- **The assets stay locked while the auction is not settled.** The principal
  and the bidders can withdraw their allocations only after the settlement
  deadline, `settleBefore`. Before it, the authorities can cancel the auction
  and each bid, but the owner of the allocations must confirm that
  transaction too.
