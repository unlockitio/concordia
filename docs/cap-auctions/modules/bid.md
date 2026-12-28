<!-- SPDX-License-Identifier: Apache-2.0 -->

# Bid

How the close of an auction fetches, clears and closes the bids

Module `Cap.Auctions.Utils.Common.Bid`, in [`Bid.daml`](../../../cap-auctions/utils/daml/Cap/Auctions/Utils/Common/Bid.daml)

## What it is for

A principal sells 10 LOT for USD in a sealed-bid auction. Alice quotes 6 USD for 4 LOT, and Carol quotes 5 USD for 10 LOT. Each bid is a contract with the bidder's accounts, its quotes and its allocations.

After bidding ends, the authorities exercise a choice on the auction contract, such as `SealedAuction_Close` of `cap-auctions-sealed-templates`. This choice is **the close**. It receives the contract ids of the bids and calls `defaultCloseSealedAuction` of the `Sealed` module, which uses this module to:

1. fetch the bids, and abort if one does not belong there (`fetchBids`),
2. ignore the bids that are not valid, for example two bids that share an account (`ignoreConflictingBids`),
3. compute the exchange of each winner (`clearBids`),
4. archive the bids that it did not ignore (`closeBid`).

`defaultCloseSealedAuction` then settles the exchanges. An app can also write its own close with these functions. Step 2 is then optional.

An app can define its own bid template, so the module cannot know its fields. The template tells the module how to read and close its bids with an instance of the class `IsBid`.

A Dutch auction does not use this module: its bid is a choice of the auction, and there is no bid contract to fetch.

## The class IsBid

A **class** is a list of functions that a type must provide. `IsBid` has four:

| Function | What it gives |
|---|---|
| `bidAccounts` | The accounts that the bidder sends from and receives in |
| `bidQuotes` | The quotes |
| `bidAllocationCids` | The contract ids of the bidder's allocations |
| `closeBid` | Archives the bid |

A bid template also needs an instance of `HasCheckedFetch` of cap-core, which says which auction the bid belongs to.

### A template with the Bid interface

The interface `Bid` already has a view with these fields, and the choice `Bid_Close`. The four functions use them by default, so the instance is empty. This is the bid of `cap-auctions-sealed-templates`:

```daml
instance HasCheckedFetch SealedBid AuctionInfo where
  contractGroupId bid = bid.auctionInfo

instance IsBid SealedBid
```

### A template without the Bid interface

The template defines the four functions, and a choice that archives the bid. This is a bid of the ledger tests:

```daml
template TestPlainBid
  with
    auctionInfo : AuctionInfo
    accounts : Accounts
    allocationCids : [ContractId Alloc.Allocation]
    quotes : [Quote]
  where
    signatory Set.toList auctionInfo.resolverId.authorities, expectSameOwner accounts

    choice TestPlainBid_Close : TestPlainBid_CloseResult
      controller Set.toList auctionInfo.resolverId.authorities
      do pure TestPlainBid_CloseResult {}

instance HasCheckedFetch TestPlainBid AuctionInfo where
  contractGroupId bid = bid.auctionInfo

instance IsBid TestPlainBid where
  bidAccounts bid = bid.accounts
  bidQuotes bid = bid.quotes
  bidAllocationCids bid = bid.allocationCids
  closeBid bidCid _ = do
    _ <- exercise bidCid TestPlainBid_Close
    pure ()
```

**`closeBid` must exercise a choice that the authorities control.** It cannot call `archive`. Archiving a contract needs the authority of all its signatories, and the bidder, who signs the bid, does not authorize the close.

This template is for tests and checks nothing. The bid of an app must check its quotes and allocations when it is created and when they change, with `validSealedBid` of the `Sealed` module.

### Which one to use

| The app needs | Use |
|---|---|
| Wallets or other apps that show the bids without knowing the template | The `Bid` interface and an empty instance |
| Only its own frontend and backend to read the bids | A template without `Bid`, and the four functions |

## The functions

### fetchBids

```daml
fetchBids
  : (HasFetch t, HasSignatory t, HasCheckedFetch t AuctionInfo)
  => AuctionInfo -> [ContractId t]
  -> Update (Contracts t)
```

Fetches the bids, and returns each one with its contract id. It aborts if a bid:

- is in the list twice,
- is for another auction,
- is not signed by every authority of the auction.

### ignoreConflictingBids

```daml
ignoreConflictingBids : IsBid t => Accounts -> ContractFilter t
```

Leaves out the bids that would make the settlement abort because they share an account. `defaultCloseSealedAuction` calls it. A close that an app writes can call it, use another rule, or abort.

It takes the accounts of the principal and the fetched bids. It returns the bids to keep, and the ignored ones, each with the reason. It ignores a bid if one of its accounts:

- is also an account of the principal (`validBidAccounts`),
- is also in another bid (`distinctAccountsAmongBids`). Both bids are then ignored.

For example, if Bob creates two bids with the same account, `defaultCloseSealedAuction` ignores both, and Alice and Carol are not affected.

If a close keeps both bids and one of them wins, the settlement uses the allocations of both for the same transfer, and the registry aborts it. No exchange of the auction then settles.

### clearBids

```daml
clearBids
  : IsBid t
  => PricingRule -> AuctionTerms -> Accounts -> Contracts t -> Map ExchangeId Exchange
```

Returns the exchange of each bid that wins. In the example, with the rule that each winner pays its own price, Alice gets 4 LOT for 24 USD, and Carol gets the remaining 6 for 30 USD.

`Accounts` are the principal's accounts. The bidders' accounts and quotes come from the bids. The order of the bids decides ties between equal prices.

### cancelReplacedAllocations

```daml
cancelReplacedAllocations
  : Alloc.SettlementInfo -> Map (ContractId Alloc.Allocation) ExtraArgs
  -> [ContractId Alloc.Allocation] -> [ContractId Alloc.Allocation]
  -> Update [ContractId Alloc.Allocation]
```

The close does not use this function. A bid calls it while bidding is open, when the bidder replaces its allocations, for example to lock more USD for a higher quote. It cancels the former allocations that are not in the new list, and returns them.

The bidder cannot withdraw these allocations before the settlement deadline, so the executors of the settlement cancel them. This needs the authority of every executor, which the bid has when the executors sign it.

## Abort or ignore

| Problem | What happens | Where |
|---|---|---|
| A bid is in the list twice | Abort | `fetchBids` |
| A bid is for another auction | Abort | `fetchBids` |
| An authority did not sign a bid | Abort | `fetchBids` |
| A bid uses an account of the principal | The bid is ignored | `ignoreConflictingBids`, optional |
| Two bids use the same account | Both are ignored | `ignoreConflictingBids`, optional |

The authorities give the close the list of bids, so the first three are their error. They correct the list and submit again. The last two come from a bidder. `defaultCloseSealedAuction` ignores these bids, because otherwise one bidder could make the close abort for everyone.

## Decisions

**The helpers ask for the class `IsBid`, and not for the interface `Bid`.** A template that no other app reads would have to implement the interface only to use the close.

**The close checks who signed each bid.** The signature of the authorities shows that they accepted the bid. An interface cannot fix the signatories of the templates that implement it, so `fetchBids` checks them.

**`ignoreConflictingBids` ignores both bids that share an account, and does not keep the first.** The result then does not depend on the order of the bids in the list. The owner of the accounts of a `SealedBid` signs it, and the choices that create one require the bidder to be that owner, so a bidder cannot cause the bid of someone else to be ignored.

**`IsBid` has no terms and no schedule.** The close uses those of the auction, so that all bids are compared under the same terms.

## Limits

- **Missing bids.** The authorities give the close the list of bids, as an argument of the choice. If they leave a bid out of the list, the close does not detect it, and that bid cannot win. The bidders trust the authorities to include every bid.
- **Copies of the terms.** A bid can store a copy of the terms and the schedule, to check its quotes and allocations. The copy must equal those of the auction. The close does not check this.
- **A bidder that does not confirm.** Ignoring a bid does not remove the need for its bidder: the close has already read the bid. If the bidder signs it, as with `SealedBid`, the bidder can block the close. See [Limits of a sealed-bid auction](../overview.md#5-limits-of-a-sealed-bid-auction).
- **Quotes and allocations.** The close does not check them again. It relies on the checks that the bid ran.
- **Ignored bids stay active.** `defaultCloseSealedAuction` does not archive them or cancel their allocations. The authorities can do both for a `SealedBid` with `SealedBid_Cancel`, before the settlement deadline. From that deadline, any party can archive the bid with `SealedBid_Expire`, and after it the bidder can withdraw its allocations. Another bid template needs choices for this.

## Tests

| What | Test | What it shows |
|---|---|---|
| A template with `Bid` | `test_closeAfterBiddingCloses` | The close reads and settles the bids through the empty instance |
| A template without `Bid` | `test_closeBidsWithoutInterface` | The close settles the bids of Alice and Carol, and archives them |
| Bids as `ContractId Bid` | `test_closeBidsByInterface` | The close works without knowing the template of the bids |
| `validBidAccounts` | `test_validBidAccounts_principalAccount` | It reports an account of the principal |
| `distinctAccountsAmongBids` | `test_distinctAccountsAmongBids` | It reports an account that is in two bids |
| `cancelReplacedAllocations` | `test_quoteWithinBudgetAndSetAllocations` | The former allocation is cancelled, and its USD are unlocked |

The first three and the last are in `cap-auctions/tests/ledger`, and the others in `cap-auctions/tests/unit`. No test of cap-auctions makes `fetchBids` abort, or closes an auction with bids that share an account.
