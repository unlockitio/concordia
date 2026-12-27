<!-- SPDX-License-Identifier: Apache-2.0 -->

# Sealed single-lot auction

A sealed-bid auction of one lot that settles every exchange at the close

The principal sells or buys one lot. Each invited bidder places its quotes with its allocations while bidding is open, and no bidder can read another bidder's bid. After `biddingClosesAt`, the authorities present every bid to `SingleLotAuction_Close`. In one transaction it awards the lot, closes the bids, settles the exchanges and cancels the allocations that no exchange uses.

Every party creates all its allocations before the close, and the close creates none. Each party makes two open allocations for `auctionInfo.settlement`: one of what it sends, which reserves the most it can send, and a receipt of what it receives, which reserves nothing. Under one admin and one account, one allocation does both. An open allocation has no transfer legs: the close adds the legs, and the registry returns what they do not use. Because the close creates no allocation, a registry that takes several steps to create one, for example when an account's provider approves it, does not abort the close.

## Pricing rules

`auctionInfo.mechanism` names the rule, from `capPricingRules` (`Cap.Auctions.Utils.Sealed`):

| Mechanism | What a winner pays |
| --- | --- |
| `cap-auctions/single-lot/pay-as-bid` | The price of each of its awarded quotes. |
| `cap-auctions/single-lot/uniform-price` | The price of the worst awarded quote: the lowest in a forward auction, the highest in a reverse auction. |
| `cap-auctions/single-lot/vickrey` | What the other bids lose because it wins: their awards without it, minus their awards with it, with unawarded supply counted at the reserve price. |

The lot goes to the best quotes first. Every quote is at or above the reserve price in a forward auction, and at or below it in a reverse auction.

## Contracts

| Template | Signatories | Choices |
| --- | --- | --- |
| `SingleLotAuctionProposal` | authorities | the `AuctionProposal` interface |
| `SingleLotAuction` | authorities, principal | `SingleLotAuction_Close` by the authorities |
| `SingleLotBidProposal` | authorities | the `BidProposal` interface |
| `SingleLotBid` | authorities, bidder | the `Bid` interface |

- **The authorities** are `auctionInfo.resolverId.authorities`. They propose the auction, invite the bidders and close it. They are also the executors of `auctionInfo.settlement`.
- **The auction proposal** carries the terms and the schedule. The principal accepts it with its accounts and its open allocations (`mkPrincipalSendAndReceiptAllocationSpecifications`), which must pass `validPrincipalSendAndReceiptAllocations`. The principal is the owner of `principalAccounts`, and `SingleLotAuction` has no separate field for it.
- **The bid proposal** invites a list of bidders. Each accepts it with its accounts, its open allocations (`mkBidSendAndReceiptAllocationSpecifications`) and its quotes, and gets a `SingleLotBid`. Until the close, only the bidder and the authorities see it.
- **Every change to a bid runs `validSealedBid`.** The bid runs it when the bidder accepts the proposal, sets its allocations and quotes. A bid without its receipt is refused. The close does not run it again. It checks that the bids are distinct, belong to the auction and are signed by the authorities (`fetchBids`), and then runs `ignoreConflictingBids`.
- **The close ignores conflicting bids.** A bid that uses one of the principal's accounts, or shares an account with another bid, is ignored. Its allocations stay locked until their settlement deadline, and `Bid_Expire` archives it once it expires.
- **The close settles or aborts.** `defaultCloseSealedAuction` archives every kept bid with `Bid_Close`, settles one batch per admin with the allocations made before the close, and cancels the allocations that no exchange uses, the receipts of the losing bids included. The authorities pass a settle context for each admin and a cancel context for each allocation that no exchange uses ([considerations.md](../../../docs/archive/cap-auctions/considerations.md#choice-contexts-are-fetched-before-the-legs-exist)).

## What a bidder does

1. **Allocate.** Create the open allocations of `mkBidSendAndReceiptAllocationSpecifications` for your accounts and quotes: one of what you send, committed, with no transfer legs, `nextIterationFunding` set and a deadline no earlier than `settleBefore`, and a receipt of what you receive. The first must reserve what your quotes can need: the price times the amount of every quote in a forward auction.
2. **Bid.** Exercise `BidProposal_Accept` while bidding is open, with your accounts, the allocations and your quotes.
3. **Change the bid.** `Bid_Quote` replaces the quotes within what your allocation reserves. `Bid_SetAllocations` replaces the allocations and cancels the ones it replaces. `Bid_Withdraw` archives the bid and cancels its allocations.

You do not take part in the close. If you win, the close settles your allocations. If you lose, the close cancels them, which returns what they reserved.

## Limits

- **Allocations are released by the close, by `Bid_Withdraw` while bidding is open, or at `settleBefore`.** `SingleLotAuction` has no expiry choice. If the authorities never close the auction, the committed allocations stay locked until `settleBefore`, and their owners then withdraw them.
- **Each party allocates its receipt before it knows whether it wins.** A losing bid's receipt reserves nothing, and the close cancels it.
- **The authorities see every bid, and the principal sees the bids at the close.** The principal signs the auction, so it sees the whole close transaction, with every bid that the authorities present. The bids stay sealed from the other bidders.
- **The authorities choose the bids that the close receives.** If they leave out a bid, the close does not detect it, and that bid cannot win. The order in which they pass the bids decides who gets a leftover amount step when quotes at the same price lose the same amount to rounding.

## Packages

```
examples/auctions/sealed-single-lot/
├── README.md
├── diagrams/sealed-bid.svg
├── templates/        cap-example-auctions-sealed-single-lot-templates
│   └── daml/Cap/Examples/Auctions/SealedSingleLot/
│       ├── AuctionProposal.daml
│       ├── Auction.daml
│       └── Bid.daml
└── demo/             cap-example-auctions-sealed-single-lot-demo
    └── daml/Cap/Examples/Auctions/SealedSingleLot/Demo.daml
```

The demo uses the registries and parties of `Cap.Auctions.Testing.Env`, the wallet helpers of `Cap.Exchange.Testing.Wallet`, and `Cap.Auctions.Testing.Backend.Sealed`, which requests the contexts from the registries. LOT and USD are two test-token registries with different admins, and every party starts with 100 LOT and 1000 USD. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/sealed-single-lot/demo
```

`sealedSingleLotUniformPrice` sells 10 LOT at a reserve price of 5 USD under the uniform-price rule. The operator is the only authority. Alice quotes 6 at 8, Bob 6 at 7 and Carol 3 at 5.5. Alice is awarded 6 and Bob the 4 that remain, and both pay 7, the price of the worst awarded quote: 42 and 28 USD. Carol is not awarded, and the close cancels her allocations.

## Sequence

![A sealed-bid auction: setup, bidding and the close, with the library helpers that the steps call](diagrams/sealed-bid.svg)

The close runs in one transaction: if a batch fails, no exchange settles. The registry returns to each bidder what its exchange does not use: 6 USD to Alice, 14 USD to Bob and Carol's 16.5 USD.
