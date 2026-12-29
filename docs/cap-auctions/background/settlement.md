<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settling auction exchanges

An auction ends in exchanges, and each exchange moves two assets: the lot
and the payment. cap-auctions settles each one as a cap-exchange `Exchange`
between the principal, as the maker, and the winner, as the taker.
[Settlement in the Token Standard](../../cap-exchange/background/settlement.md) describes the ways to
authorize a transfer leg side, and what each registry returns. This page
applies them to the auction formats. The terms are defined in
[overview.md](../overview.md#11-terms).

## 1. The transfer leg sides of an auction

Each of the two transfer legs has a sender and a receiver, so an exchange has
four transfer leg sides. In a forward auction the principal sends the lot and
receives the payment, and the winners do the opposite. In a reverse auction
the principal sends the payment and receives the lot.

## 2. What decides how a transfer leg side is authorized

Two facts of an auction decide which way a transfer leg side can use, in
addition to whether the party sends or receives
([Sending and receiving](../../cap-exchange/background/settlement.md#sending-and-receiving)).

**The transaction that fixes the outcome.** A format fixes the outcome in
one of two transactions:

- **The close.** The authorities exercise a choice on the auction after
  bidding ends, such as `SealedAuction_Close`. No bidder submits the
  close.
- **A claim.** A bidder exercises a choice on the auction while bidding is
  open, such as `DutchAuction_Bid`. The first claim at the clock price
  wins, and the claimant submits the transaction.

A transfer leg side can be authorized in the settling transaction only if
that transaction carries the authority of its party.

**Whether the party is the principal or a bidder.** The principal signs the
auction, so every choice on the auction carries the principal's authority,
at the close and at a claim. A bidder signs its bid and not the auction.
The close carries a bidder's authority only inside a choice on that bid,
such as `Bid_Close`. A claim carries the claimant's authority, because the
claimant exercises it.

So a sender that does not submit the settling transaction allocates in
advance: every sender at the close, and the principal at a claim.

Two consequences apply to auctions only:

- **A failed registry call aborts the whole close.** Daml exceptions are
  deprecated, and cap-auctions does not catch them, so a close cannot skip
  a bid whose allocation fails. It can skip only bids it checked before.
- **A V1 registry cannot lock a lot for a buyer who is not known yet**,
  because the receiver of a V1 allocation is fixed when it is created.

## 3. Settling at the close or at a claim

What a transfer leg side can use depends on the transaction that fixes the outcome, not
on the name of the format. The format names below are examples. A
pay-as-bid Dutch auction that collects quotes and clears them at a close
belongs with the close.

**Both transfer leg sides of a leg use the same way.** When the sender allocates, the
receiver allocates too, because the settle batch requires an allocation
for every transfer leg side. When the sender transfers, the transfer covers the
receiver's transfer leg side: the receiver has a `TransferPreapproval` or is among the
actors.

### 3.1. Outcome fixed at the close

Examples are sealed bid (first price, second price, uniform price),
English, ascending clock and uniform-price Dutch. No bidder submits the
close, so each party locks what it may send before bidding ends:

- The principal makes a committed allocation of the lot with iterated
  settlement, because it does not know the buyer.
- Each bidder makes a committed allocation of the payment with iterated
  settlement, because it does not know the amount until clearing.
- Each party makes its receipt in advance, as an open allocation that
  reserves nothing. The close creates no allocation.

A pending payment or receipt cannot occur at the close, because a bid
without both allocations is not valid. A registry that needs an approval to
create an allocation, for example from the account's provider, gives it
before bidding ends. A receipt created at the close could stay pending and
abort the close.

Allocating in advance does not stop a winner from refusing the outcome. Its
tokens move, so its participant node must still confirm the close
([Who confirms and who sees a transaction](confirmation.md)).

A bid could pay by transfer in `Bid_Close`, which carries the bidder's
authority. The bidder can then spend its holdings before the close, and the
transfer fails. The close cannot skip that bid: the authorities are not
stakeholders of the bidder's holdings, so they cannot see that the holdings
are spent. One winner that spent its holdings would abort the close for every
exchange.
So a sealed bid must have an allocation of what it sends, which
`validSealedBid` checks each time the bid changes.

### 3.2. Outcome fixed at a claim

Examples are pay-as-bid Dutch and buy now. The claimant submits the claim,
so it locks nothing in advance:

- The principal does not submit the claim, so it locks the lot in advance
  as it does for the close. Each claim settles part of the lot, and the
  principal's allocation continues in a next iteration that reserves the
  rest for the next claim.
- In the Dutch format, the bidder pays with a transfer from its holdings, which completes in
  the claim. The principal receives the payment by that transfer, so it
  makes no receipt. The transfer has the principal as an actor too, with
  the principal's authority, so the registry completes it in one step.
- The bidder creates an open receipt of the lot with its wallet before it
  bids. A registry may take several steps to create an allocation, so a
  receipt created in the claim could stay pending and abort the claim.

A claim settles or aborts. A claim that left a pending exchange would reserve
part of the lot, so claimants could block the supply and let their claims
expire.

**When the principal is the admin of the lot**, as in the name registry, the
claim creates the buyer's holding itself, and nothing is locked. The name
registry's claim pays each payee by transfer and requires every transfer to
complete. The payees do not sign the auction, so each needs a
`TransferPreapproval`.

### 3.3. Summary of the transfer leg sides

| Transfer leg side | Outcome fixed at the close | Outcome fixed at a claim |
|---|---|---|
| Principal sends | Committed allocation in advance, iterated (required) | Committed allocation in advance, iterated (required), or admin action |
| Winner sends | Committed allocation in advance, iterated (required) | Transfer in the claim |
| Principal receives | Open receipt in advance | The receiver's transfer leg side of the claimant's transfer |
| Winner receives | Open receipt in advance | Open receipt in advance, or admin action |

The table gives the forward direction. A reverse format swaps the lot and
the payment.

## 4. How cap-auctions handles this

cap-auctions has the templates of two formats, sealed bid
(`cap-auctions-sealed-templates`) and Dutch (`cap-auctions-dutch-templates`).
`cap-auctions-utils` has one module for each format, which exports every
helper that the format needs. A template imports the module of its format and
no other module of `cap-auctions-utils`.

### 4.1. What the interfaces fix

- **`AuctionView`** (`auction-v1`) states the principal's accounts and the
  contract ids of its allocations. **`BidView`** (`bid-v1`) states the same
  for a bidder. The view of each allocation states its admin and its account.
- **`AuctionSchedule.settleBefore`** is the settlement deadline of every
  allocation of the auction. `validateAllocationsMatchSpecifications` requires
  each allocation to be committed and to last until `settleBefore`.
- **`Bid_Close`** (`bid-v1`) archives a bid at the close. The bid's
  allocations, its receipt included, exist before the close.

How a principal accepts an auction, and how a bidder places or changes a
bid, is up to the templates of the format.

The submitter of a choice passes the factory of each admin with its context
(`TransferContext`, `AllocateContext`, `SettleBatchContext`), and no contract
stores a factory id
([trust.md](trust.md#4-trust-in-the-token-registries-factories)).

### 4.2. What each format supports

| Format | Allocated before the settlement | Transfer | Admin action |
|---|---|---|---|
| Sealed, single lot (outcome fixed at the close) | Every transfer leg side, receipts included | Not possible (section 3.1) | Not provided |
| Dutch, single lot, pay-as-bid (outcome fixed at a claim) | The principal's lot, and the bidder's receipt of the lot | The bidder's payment | Not provided |

No choice that settles creates an allocation. Some choices that settle nothing
do:

- With `SealedAuctionProposal_AllocateAndAccept`,
  `DutchAuctionProposal_AllocateAndAccept` and
  `SealedBidProposal_AllocateAndAccept`, a party creates its allocations and
  accepts in one transaction.
- With `SealedBid_AllocateAndSetQuotes`, a bidder replaces its quotes and the
  allocation of what it sends in one transaction.

They abort if a registry leaves an allocation pending. The party then creates
its allocations first. It uses the `_Accept` choice to accept, or
`SealedBid_SetAllocations` and then `SealedBid_SetQuotes` to change a bid.

[cap-auctions modules](../modules/overview.md) describes the modules.

The helpers enforce the rules of sections 2 and 3:

- `settleExchanges` (cap-exchange, `Cap.Exchange.Utils.Common.Settlement`)
  settles every exchange of the close in one batch per admin, with the
  allocations made before the close, each in its last iteration. The
  registry aborts unless the allocations cover the transfer legs exactly.
  `expectCancelNotSettledAllocations` then cancels the allocations that it
  did not settle.
- `settleDutchLot` settles the lot of one bid in one batch. The bidder's
  receipt settles in its last iteration. The principal's allocation continues
  in a next iteration that reserves the remainder, unless the bid sells what
  remains. The function returns the principal's allocation for the next bid,
  or `None` when the lot is sold.

### 4.3. Two compositions

**Settle at the close** (`SealedAuction_Close`, with the module `Sealed`):

1. At submission, check the bid's quotes and its open allocations: the
   allocation of what it sends and the receipt of what it receives
   (`validSealedBid`).
2. At the close, fetch the bids and ignore the conflicting ones
   (`fetchBids`, `ignoreConflictingBids`).
3. Award the lot and turn the awards into exchanges (`clearQuotes`).
4. Close each kept bid (`closeBid`).
5. Settle every exchange (`settleExchanges`).
6. Cancel the allocations that were not settled
   (`expectCancelNotSettledAllocations`).

**Settle at the claim** (`DutchAuction_Bid`, with the module `Dutch`):

1. Compute the clock price at the `requestedAt` of the payment's transfer
   context, check the bid and build its exchange (`dutchClockPrice`,
   `validDutchBid`, `mkDutchAuctionExchange`).
2. Transfer the payment to the principal and require it to complete
   (`payBid`).
3. Settle the lot with the principal's allocation iterated and the
   bidder's receipt, created before the bid, in its last iteration
   (`settleDutchLot`).
   The bid does not check the receipt itself: the batch settles in the
   same transaction, and the registry aborts it unless the receipt
   authorizes the bidder's receiver side.
4. Unless the lot is sold, create the auction again with the principal's
   next allocation, which `settleDutchLot` returns, and the supply that
   remains.
