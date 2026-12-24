<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settling auction exchanges

An auction ends in exchanges, and each exchange moves two assets: the lot
and the payment. cap-auctions settles each one as a cap-exchange `Exchange`
between the principal, as the maker, and the winner, as the taker.
[Settle an exchange](../../cap-exchange/background/settlement.md) describes the ways to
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
  bidding ends, such as `SingleLotAuction_Close`. No bidder submits the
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
abort the close. A winner that had to approve it would also see the outcome
first, and could refuse an exchange it no longer wants.

A bid could pay by transfer in `Bid_Close`, which carries the bidder's
authority. The bidder can then spend its holdings before the close, and the
transfer fails. The close cannot skip that bid: the authorities are not
stakeholders of the bidder's holdings, so they cannot see that the holdings
are spent. Any winner can therefore abort the close for every exchange.
`settleAtClose` rejects such an exchange (`validateSendersAllocatedBeforeSettlement`).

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
| Winner sends | Committed allocation in advance, iterated (required) | Allocation or transfer in the claim |
| Principal receives | Empty allocation in advance, or allocation made at the close | Allocation made in the claim, or the receiver's transfer leg side of the claimant's transfer |
| Winner receives | Empty allocation in advance, or allocation made in `Bid_Close` | Allocation made in the claim, or admin action |

The table gives the forward direction. A reverse format swaps the lot and
the payment. Which of the remaining choices a transfer leg side uses depends on the
registries the auction supports
([What the registry returns](../../cap-exchange/background/settlement.md#what-the-registry-returns)).

## 4. How cap-auctions handles this

cap-auctions does not fix a sequence of steps. Its interfaces describe the
transfer leg sides of every party in one way, and `cap-auctions-utils`
gives each format and each settlement type one module, a leaf, that exports
every helper that combination needs. A format imports its leaf and nothing
else from `cap-auctions-utils`. The helpers cover the steps that authorize a
transfer leg side with an allocation.


### 4.1. What the interfaces fix

- **`AllocationForAccount`** (`auction-v1`) gives a party's account under
  one admin, and when its allocation is made (`AllocationMode`):
  `InAdvance` with the allocation, or `AtSettlement` when the party only
  receives under that admin and the close or the claim creates its
  allocation. The principal
  (`AuctionProposal_Accept.allocations`) and the bidders
  (`BidView.allocations`) use the same type, as a `Map Admin
  AllocationForAccount`.
- **`AuctionSchedule.settleBefore`** is the settlement deadline of every
  allocation of the auction, made in advance or at settlement.
  `validAllocationTerms` requires every allocation made in advance to be
  committed and to last until `settleBefore`.
- **`Bid_Close`** (`bid-v1`) archives a bid at the close. The bid's
  allocations, its receipt included, exist before the close.
- **`AllocateContext`** and **`SettleBatchContext`** carry an admin's factory
  and its context. A `SettleBatchContext` does not state the admin. An allocate context is for one authorizer, so the choices
  that allocate take one per account under each admin. The submitter passes them, and no contract stores a
  factory id ([trust.md](trust.md#4-trust-in-the-token-registries-factories)).
- **`Settlement`** (`settlement-v1`) holds an exchange that waits for pending
  receipts. `Batch.pendingInstructionCids` lists the allocation
  instructions it waits for, and `Settlement_Settle.completedAllocations`
  takes the allocations that they created.

### 4.2. One module per format and settlement type

A leaf is named after the format and after how the bidder or the claimant
authorizes its transfer leg sides
([Ways to authorize a transfer leg side](../../cap-exchange/background/settlement.md#ways-to-authorize-a-transfer-leg-side)). The principal always
allocates what it sends in advance.

| Format | Allocated in advance | Allocated at settlement | Transfer | Admin action |
|---|---|---|---|---|
| Sealed, single lot (outcome fixed at the close) | `Sealed`: every transfer leg side, receipts included | Not provided: the close creates no allocation | Not possible (section 3.1) | Not provided |
| Dutch, single lot, pay-as-bid (outcome fixed at a claim) | `Dutch`: the bidder's receipt of the lot, which locks nothing (section 3.2) | Not provided | `Dutch`: the bidder's payment | Not provided yet |

Every module name starts with `Cap.Auctions.Utils.`. A leaf's export list
is grouped by the choice that uses each helper, in the order the choice
uses them, so it reads as the format's checklist. Every helper takes and
returns types of the `-v1` interface packages, of the Token Standard or of
the standard library: `cap-auctions-utils` defines no data type. An award,
for example, is a `(bidId, Quote)`, and an allocation made in advance is
fetched as the `AllocationForAccount` the party stated with the
`AllocationView` the ledger holds.

The leaves import their helpers from two layers, which a format does not
import directly:

| Module | Helpers |
|---|---|
| `Common.Terms` | Checks on the auction info, terms and schedule, checks on an amount of the lot and on a bid's quotes against the terms (`validateLotAmount`, `validQuotes`), and the schedule's windows |
| `Common.Choices` | The checks that the MUST rules of the interface choices name |
| `Common.Accounts` | A party's accounts, and the check that it signs them |
| `Common.Allocations` | The check that a party's allocations are the ones its format specifies (`validateAllocationsMatchSpecifications`). Each format builds the specifications: `Sealed` (`mkPrincipalSendAndReceiptAllocationSpecifications`, `mkBidSendAndReceiptAllocationSpecifications`) and `Dutch` (`mkPrincipalSendAllocationSpecification`, `mkBidderReceiptAllocationSpecification`) |
| `Common.Bid` | Checks on one bid, its quotes and its allocations, `Bid_Close`, fetch bids, ignore invalid ones at the close (`ignoreInvalidBids`), and clear the lot among them (`clearBids`) |
| `Common.Batches` | Batches by admin, `settleAtClose`, `cancelUnusedAllocations` |
| `Common.Clock` | Dutch and English clock prices and their checks |
| `Common.Clearing` | Awards, the pricing rules and their names, `clearQuotes` on plain values |

A module named after an interface, such as `Common.Bid`, holds the helpers
that take a contract of that interface. The sealed leaves export these bid-level helpers, so a format
passes its bids as they are.

A helper is shared in these layers when it is a rule that every format must
apply the same way. A step that only looks alike across formats, such as
building the legs of an exchange or settling one claim, is written in the leaf
that uses it.

The helpers enforce the rules of sections 2 and 3:

- `allocateAtSettlement` creates each allocation committed, due by
  `settleBefore`, without iterated settlement, and with exactly the given
  transfer leg sides.
- `settleExchanges` (cap-exchange, `Cap.Exchange.Utils.Common.Settlement`)
  settles every exchange of the close in one batch per admin, with the
  allocations made before the close, each in its last iteration. The
  registry aborts unless the allocations cover the transfer legs exactly.
  `expectCancelNotSettledAllocations` then cancels the allocations that it
  did not settle.
- `DutchAuction_Bid` settles the lot of one bid in a batch it builds
  with `mkFinalizedAllocationBatchesReservingRemainder`, `mkFinalizedAllocationBatchesInLastIteration` and `settleBatches`. The bidder's receipt settles in
  its last iteration. The principal's allocation continues in a next iteration
  that reserves the remainder, unless the bid sells what remains. `expectNextIterationAllocationCids` turns
  the principal's results into the allocations of the next bid.

### 4.3. Two compositions

**Settle at the close** (`SingleLotAuction_Close`,
`examples/auctions/sealed-single-lot`, `Sealed`):

1. At submission, check the bid's quotes and its open allocations: the
   allocation of what it sends and the receipt of what it receives
   (`validSealedBid`).
2. At the close, fetch the bids and ignore the conflicting ones
   (`fetchBids`, `ignoreConflictingBids`).
3. Award the lot and turn the awards into exchanges (`clearBids`).
4. Archive each kept bid (`closeBid`).
5. Settle every exchange (`settleExchanges`).
6. Cancel the allocations that were not settled
   (`expectCancelNotSettledAllocations`).

**Settle at the claim** (`DutchAuction_Bid`,
`examples/auctions/dutch-single-lot`, `Dutch`):

1. Compute the clock price, check the bid and build its exchange
   (`dutchClockPrice`, `validDutchBid`, `mkDutchAuctionExchange`).
2. Transfer the payment to the principal and require it to complete
   (`payBid`).
3. Settle the lot with the principal's allocation iterated and the
   bidder's receipt, created before the bid, in its last iteration
   (`mkFinalizedAllocationBatchesReservingRemainder`, `mkFinalizedAllocationBatchesInLastIteration`, `settleBatches`).
   The bid does not check the receipt itself: the batch settles in the
   same transaction, and the registry aborts it unless the receipt
   authorizes the bidder's receiver side.
5. Unless the lot is sold, take the principal's next allocations
   (`expectNextIterationAllocationCids`) and create the auction again with
   the supply that remains.
