<!-- SPDX-License-Identifier: Apache-2.0 -->

# Sealed single-lot auction

A sealed-bid auction of one lot that settles every trade at the close

The principal sells or buys one lot. Each invited bidder sets its allocations and quotes while bidding is open, and no bidder can read another bidder's bid. After `biddingClosesAt`, the authorities present every bid to `SingleLotAuction_Close`. In one transaction it awards the lot, closes the bids, creates the receiving allocations, settles the trades and cancels the allocations that no trade uses.

Each party locks in advance only what it sends: the principal the lot, each bidder its payment. Such an allocation reserves an amount and has no transfer legs: the close adds the legs, and the registry returns what they do not use. A party receives into an account that it names in advance, and the close creates the receiving allocation once it knows the trade.

## Pricing rules

`auctionInfo.mechanism` names the rule, from `capPricingRules` (`Cap.Auctions.Utils.Sealed.AllocateAtSettle`):

| Mechanism | What a winner pays |
| --- | --- |
| `cap-auctions/single-lot/pay-as-bid` | The price of each of its awarded quotes. |
| `cap-auctions/single-lot/uniform-price` | The price of the worst awarded quote: the lowest in a forward auction, the highest in a reverse auction. |
| `cap-auctions/single-lot/vickrey` | What the other bids lose because it wins: their awards without it, minus their awards with it, with unawarded supply counted at the reserve price. |

The lot goes to the best quotes first. Every quote is at or above the reserve price in a forward auction, and at or below it in a reverse auction.

## Contracts

| Template | Signatories | Choices |
| --- | --- | --- |
| `SingleLotTradeProposal` | authorities | the `TradeProposal` interface |
| `SingleLotAuction` | authorities, principal | `SingleLotAuction_Close` by the authorities |
| `SingleLotBidProposal` | authorities | the `BidProposal` interface |
| `SingleLotBid` | authorities, bidder | the `Bid` interface |

- **The authorities** are `auctionInfo.resolverId.authorities`. They propose the auction, invite the bidders and close it. They are also the executors of `auctionInfo.settlement`.
- **The trade proposal** carries the terms and the schedule. Accepting it with the principal's allocation of the lot and an account for the payment creates the auction. It requires every account to be the principal's (`validateAccountsSignedBy`) and the allocations to pass `validPrincipalAllocations`.
- **The bid proposal** invites a list of bidders. Each accepts it once and gets an empty `SingleLotBid`, which only the bidder and the authorities see.
- **Every change to a bid runs `validSealedBid`.** The library's leaf, `Cap.Auctions.Utils.Sealed.AllocateAtSettle`, composes it from the library's checks. The bid runs it when the bidder sets its allocations and when it quotes. A bid without allocations cannot quote. The close therefore runs only `ignoreConflictingBids`.
- **The close ignores conflicting bids.** A bid that uses one of the principal's accounts, or shares an account with another bid, is ignored. Its allocations stay locked until their settlement deadline, and `Bid_Expire` archives it once it expires.
- **The close ends every kept bid.** `Bid_Close` creates the receiving allocation of a winner and archives the bid. The close creates the principal's receiving allocation, because the principal signs the auction. `settleAtClose` settles one batch per admin and cancels the allocations that no batch settles.
- **The close settles or aborts.** There is no `Settlement` contract, so every receiving allocation must complete in the close. The authorities pass an allocate context and a settle context for each admin, and a cancel context for each allocation that no batch settles ([considerations.md](../../../docs/auctions/considerations.md#choice-contexts-are-fetched-before-the-legs-exist)).

## What a bidder does

1. **Accept the bid proposal.** Exercise `BidProposal_Accept` while bidding is open. You get an empty bid.
2. **Allocate what you send.** Create a committed allocation for `auctionInfo.settlement` with no transfer legs, iterated settlement enabled (`nextIterationFunding` set) and a deadline no earlier than `settleBefore`. It must reserve what your quotes can need: the price times the amount of every quote in a forward auction.
3. **Set the bid's allocations.** Exercise `Bid_SetAllocations` with that allocation, and with an account for what you receive, or an allocation of it.
4. **Quote.** Exercise `Bid_Quote` with one or more quotes, each an amount and a price.

You do not take part in the close. If you win, the close creates your receiving allocation and settles. If you lose, the close cancels your allocation, which returns what it reserved.

## Limits

- **Allocations are released only by the close or at `settleBefore`.** `SingleLotAuction` has no expiry choice, and `Bid_Withdraw` archives a bid without cancelling its allocations. If the authorities never close the auction, or a bidder withdraws, the committed allocations stay locked until `settleBefore`, and their owners then withdraw them.
- **One receiving context per admin.** All receiving allocations under an admin share one allocate context. A registry whose context depends on the receiving account can make the close abort ([considerations.md](../../../docs/auctions/considerations.md#choice-contexts-are-fetched-before-the-legs-exist)).
- **The authorities see every bid.** The bids are sealed from the other bidders, not from the authorities.

## Packages

```
examples/auctions/sealed-single-lot/
├── README.md
├── diagrams/sealed-bid.svg
├── templates/        cap-example-auctions-sealed-single-lot-templates
│   └── daml/Cap/Examples/Auctions/SealedSingleLot/
│       ├── TradeProposal.daml
│       ├── Auction.daml
│       └── Bid.daml
└── demo/             cap-example-auctions-sealed-single-lot-demo
    └── daml/Cap/Examples/Auctions/SealedSingleLot/Demo.daml
```

The demo uses the registries, parties and allocation helpers of `cap-auctions/tests/ledger` (`Cap.Auctions.Tests.Env`). LOT and USD are two test-token registries with different admins, and every party starts with 100 LOT and 1000 USD. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/sealed-single-lot/demo
```

`sealedSingleLotUniformPrice` sells 10 LOT at a reserve price of 5 USD under the uniform-price rule. The operator is the only authority. Alice quotes 6 at 8, Bob 6 at 7 and Carol 3 at 5.5. Alice is awarded 6 and Bob the 4 that remain, and both pay 7, the price of the worst awarded quote: 42 and 28 USD. Carol is not awarded, and her allocation is cancelled. Alice and Carol receive LOT into an account. Bob allocates 0 LOT in advance, to show both ways.

## Sequence

![A sealed-bid auction: setup, bidding and the close, with the helper of cap-auctions-utils that each step calls](diagrams/sealed-bid.svg)

The close runs in one transaction: if a receiving allocation does not complete or a batch fails, no trade settles. The registry returns to each bidder what its trade does not use: 6 USD to Alice, 14 USD to Bob and Carol's 16.5 USD.
