<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settling trades with allocations and transfers

An auction ends in trades, and each trade moves two assets: the lot and the
payment. In Daml no single sequence of steps settles the trades of every
auction. The steps depend on when the outcome is fixed, on whose authority
the settling transaction carries, on whether a party sends or receives, and
on what each token registry returns.
Sections 1 to 3 describe these factors and how they apply to each auction
format. Section 4 describes the helpers that cap-auctions exports, and the
steps it leaves to the format. The terms are defined in
[overview.md](overview.md#11-terms).

## 1. Ways to authorize a transfer leg side

A trade has two legs, the lot and the payment. Each leg has a sender and a
receiver, so a trade has four **transfer leg sides** (`TransferLegSide`).
In a forward auction the principal sends the lot and receives the payment,
and the winners do the opposite. In a reverse auction the principal sends
the payment and receives the lot.

Every transfer leg side must be authorized before the assets move. The
Token Standard V2 gives four ways to authorize a transfer leg side:

| Way | What it is | When the party authorizes |
|---|---|---|
| Allocation made in advance | `AllocationFactory_Allocate` before the outcome is known. A sending allocation locks the holdings it needs. With iterated settlement (`nextIterationFunding`), the executors add the legs at settlement. | Before the outcome |
| Allocation made at settlement | `AllocationFactory_Allocate` in the settling transaction, with exactly the party's transfer leg sides. | In the settling transaction |
| Transfer | `TransferFactory_Transfer` moves holdings to the receiver, outside any settlement batch. | In the settling transaction |
| Admin action | The party is the admin of the instrument and creates or archives the holdings itself. | In the settling transaction |

The executors settle allocations with `SettlementFactory_SettleBatch`, once
per admin, and the batches of several admins can run in one transaction. The
default implementation in `splice-token-standard-utils` aborts with "missing
authorizations" unless every transfer leg side in the batch has an
allocation. A receiver authorizes its transfer leg side with an allocation that locks
nothing.

## 2. What decides how a transfer leg side is authorized

Four factors decide which of the ways in section 1 a transfer leg side can use.

**The transaction that fixes the outcome.** A format fixes the outcome in
one of two transactions:

- **The close.** The authorities exercise a choice on the auction after
  bidding ends, such as `SingleLotAuction_Close`. No bidder submits the
  close.
- **A claim.** A bidder exercises a choice on the auction while bidding is
  open, such as `DutchAuction_Claim`. The first claim at the clock price
  wins, and the claimant submits the transaction.

A transfer leg side can be authorized in the settling transaction only if
that transaction carries the authority of its party.

**Whether the party is the principal or a bidder.** The principal signs the
auction, so every choice on the auction carries the principal's authority,
at the close and at a claim. A bidder signs its bid and not the auction.
The close carries a bidder's authority only inside a choice on that bid,
such as `Bid_Close`. A claim carries the claimant's authority, because the
claimant exercises it.

**Whether the party sends or receives.** A sending allocation locks
holdings. A sender that does not submit the settling transaction must
allocate in advance. Otherwise it can spend its holdings before that
transaction, and the allocation in it fails. This applies to every sender
at the close, and to the principal at a claim. A receiver locks nothing, so
it can allocate in advance or in any settling transaction that carries its
authority.

**What the registry returns.** `AllocationFactory_Allocate` and
`TransferFactory_Transfer` return `Completed`, `Pending` or `Failed`. A
`Pending` result needs an approval in a later transaction. Registries
differ:

| Registry | Allocate | Transfer |
|---|---|---|
| Canton Coin | Accepts only basic accounts (an owner, no provider, an empty id) and returns `Completed` | `Completed` when the receiver has a `TransferPreapproval` or is among the actors. Otherwise `Pending` until the receiver accepts |
| Splice test token V2 (CIP-0112 accounts) | `Completed` when the actors include every account party that must approve. Otherwise `Pending` until they approve | The same rule, for the sender's and the receiver's accounts |
| V1 registries | One leg per allocation, with the receiver fixed when it is created. No iterated settlement | Depends on the registry |
| An instrument whose admin is the principal | Not needed: the admin creates the holding | Not needed |

These facts have five consequences:

- **A transfer leg side settles in the transaction that fixes the outcome** only when its
  party's authority is in that transaction and the registry completes the
  step there. Otherwise the transfer leg side needs an allocation made in advance, or a
  second transaction.
- **A pending transfer does not count as paid.** The sender can withdraw it.
- **A failed registry call aborts the whole transaction.** Daml exceptions
  are deprecated, and cap-auctions does not catch them, so a
  close cannot skip a bid whose allocation fails. It can skip only bids it
  checked before.
- **An allocation made in advance lasts until the registry's `expiresAt`.**
  Canton Coin sets it to the earlier of the settlement deadline and the
  creation time plus `tokenStandardMaxTTL`, which is 90 days by default. An
  auction that settles later than that cannot use Canton Coin allocations
  made in advance.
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
- Each receipt is an empty allocation made in advance, or an allocation that
  the close creates with the receiver's authority: through the auction for
  the principal, through `Bid_Close` for a bidder.

A pending payment cannot occur, because a bid without a locked payment is
not valid. A pending receipt occurs when the receiver's registry or account
needs an approval. The trade then waits for a second transaction, or the
close aborts. When the winner is the party that must approve, it sees the
outcome before it approves, and can refuse a trade it no longer wants.

A bid could pay by transfer in `Bid_Close`, which carries the bidder's
authority. The bidder can then spend its holdings before the close, and the
transfer fails. The close cannot skip that bid: the authorities are not
stakeholders of the bidder's holdings, so they cannot see that the holdings
are spent. Any winner can therefore abort the close for every trade.
`settleAtClose` rejects such a trade (`validateSendersAllocatedBeforeSettlement`).

### 3.2. Outcome fixed at a claim

Examples are pay-as-bid Dutch and buy now. The claimant submits the claim,
so it locks nothing in advance:

- The principal does not submit the claim, so it locks the lot in advance
  as it does for the close. Each claim settles part of the lot, and the rest
  carries over to the next claim.
- The claimant authorizes its transfer leg sides in the claim: the payment with an
  allocation funded from its holdings, or with a transfer that completes in
  the claim, and the lot receipt with an allocation.
- The principal's receipt is an allocation made in the claim with the
  principal's authority, or the receiver's transfer leg side of the claimant's transfer.

A claim settles or aborts. A claim that left a pending trade would reserve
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
registries the auction supports (section 2).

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
  (`TradeProposal_Accept.allocations`) and the bidders
  (`BidView.allocations`) use the same type, as a `Map Admin
  AllocationForAccount`.
- **`AuctionSchedule.settleBefore`** is the settlement deadline of every
  allocation of the auction, made in advance or at settlement.
  `validAllocationTerms` requires every allocation made in advance to be
  committed and to last until `settleBefore`.
- **`Bid_Close`** (`bid-v1`) creates a bid's receiving allocations. The
  close exercises it with the bid's receiving transfer leg sides, so the allocation runs
  with the bidder's authority. It returns the Token Standard
  `AllocationInstructionResult` of each allocation, so the close can tell
  `Completed` from `Pending`.
- **`AllocateContext`** and **`SettleBatchContext`** carry an admin's factory
  and its context. An allocate context is for one authorizer, so the choices
  that allocate take one per account under each admin. The submitter passes them, and no contract stores a
  factory id ([trust.md](trust.md#4-trust-in-the-token-registries-factories)).
- **`Settlement`** (`settlement-v1`) holds a trade that waits for pending
  receipts. `Batch.pendingInstructionCids` lists the allocation
  instructions it waits for, and `Settlement_Settle.completedAllocations`
  takes the allocations that they created.

### 4.2. One module per format and settlement type

A leaf is named after the format and after how the bidder or the claimant
authorizes its transfer leg sides (section 1). The principal always
allocates what it sends in advance.

| Format | Allocated in advance | Allocated at settlement | Transfer | Admin action |
|---|---|---|---|---|
| Sealed, single lot (outcome fixed at the close) | `Sealed.AllocateInAdvance`: every transfer leg side, receipts included | `Sealed.AllocateAtSettle`: senders in advance, receipts created at the close | Not possible (section 3.1) | Not provided |
| Dutch, single lot, pay-as-bid (outcome fixed at a claim) | Not needed: the claimant locks nothing (section 3.2) | `Dutch.AllocateAtSettle`: the claimant allocates both its transfer leg sides in the claim | Not provided yet | Not provided yet |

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
| `Common.Terms` | Checks on the auction info, terms and schedule, and its windows |
| `Common.Choices` | The checks that the MUST rules of the interface choices name |
| `Common.Accounts` | A party's accounts, and the check that it signs them |
| `Common.Allocations` | Fetch and check allocations made in advance, allocate at settlement, cancel |
| `Common.Bid` | Checks on one bid, its quotes and its allocations, `Bid_Close` receipts, fetch bids, ignore invalid ones at the close (`ignoreInvalidBids`), and clear the lot among them (`clearBids`) |
| `Common.Batches` | Batches by admin, `settleAtClose`, `cancelUnusedAllocations` |
| `Common.Clock` | Dutch and English clock prices and their checks |
| `Common.Lot` | Checks on an amount of the lot, on quotes and on allocations, on plain values |
| `Common.Clearing` | Awards, the pricing rules and their names, `clearQuotes` on plain values |

A module named after an interface, such as `Common.Bid`, holds the helpers
that take a contract of that interface. The sealed leaves export these bid-level helpers, so a format
passes its bids as they are.

A helper is shared in these layers when it is a rule that every format must
apply the same way. A step that only looks alike across formats, such as
building the legs of a trade or settling one claim, is written in the leaf
that uses it.

The helpers enforce the rules of sections 2 and 3:

- `allocateAtSettlement` creates each allocation committed, due by
  `settleBefore`, without iterated settlement, and with exactly the given
  transfer leg sides.
- `settleAtClose` requires every sender to have an allocation made in
  advance, so an allocation that the close creates is always a receipt. It
  settles the allocations made in advance in their last iteration.
  `cancelUnusedAllocations` then cancels those that no batch settled.
- `settleClaim` (`Dutch.AllocateAtSettle`) settles one trade while
  the principal's allocations made in advance carry over to the next
  iteration, and returns the next allocations.

### 4.3. Two compositions

**Settle at the close** (`SingleLotAuction_Close`,
`examples/auctions/sealed-single-lot`, `Sealed.AllocateAtSettle`):

1. At submission, check the bid's quotes, the allocation of what it sends,
   and the account or allocation of what it receives (`validSealedBid`).
2. At the close, fetch the bids and ignore the conflicting ones
   (`fetchBids`, `ignoreConflictingBids`).
3. Award the lot and turn the awards into legs (`clearBids`).
4. Exercise `Bid_Close` on each bid and require its receipts to complete
   (`closeBidAndExpectReceipts`).
5. Allocate the principal's receipts (`allocatePrincipalReceipts`).
6. Settle every trade (`settleAtClose`) and cancel the unused allocations
   (`cancelUnusedAllocations`).

**Settle at the claim** (`DutchAuction_Claim`,
`examples/auctions/dutch-single-lot`, `Dutch.AllocateAtSettle`):

1. Compute the clock price, check the claim and build its legs
   (`dutchClockPrice`, `validDutchClaim`, `claimLegs`).
2. Allocate the claimant's transfer leg sides and the principal's receipts
   in the claim, and require each to complete (`allocateClaimantSides`,
   `allocatePrincipalReceipts`).
3. Settle with the principal's allocations iterated (`remainingLotFunding`,
   `settleClaim`).
4. Create the auction again with the supply that remains.
