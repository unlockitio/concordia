<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch single-lot auction

A Dutch clock auction of one lot on cap-auctions, with the pay-as-bid or uniform-price rule

The price starts at `startPrice` when bidding opens and moves one `priceStep` per `tickInterval` towards the reserve price, where it stops. A quote is a **claim**: an amount at the clock price of the moment it is made. An earlier claim has a better price, so it is awarded first. The authorities can close the auction once the claims cover the supply, without waiting for `biddingClosesAt`.

## Contracts

| Template | Implements | Signatories | Created by |
| --- | --- | --- | --- |
| `DutchTradeProposal` | `TradeProposal` | authorities | the authorities |
| `DutchAuction` | none, it is the resolver | authorities, principal | `TradeProposal_Accept` |
| `DutchBidProposal` | `BidProposal` | authorities | the authorities |
| `DutchBid` | `Bid`, `SingleLotQuotesBid` | authorities, bidder | `BidProposal_Accept` |

- **The clock** is a `PriceClock` stored in each template. The views carry it in their metadata (`clockMeta`).
- **The trade proposal** requires one lot, a valid clock (`validDutchClock`), and a clock that reaches the reserve price before `biddingClosesAt` (`validDutchClockDeadline`). Accepting it runs the same checks on the principal as in the sealed example.
- **The mechanisms** are pay-as-bid and uniform price (`dutchMechanisms`). Vickrey is left out: its price depends on claims that the clock never reaches once the auction closes early.
- **A claim is final.** `SingleLotQuotesBid_Quote` keeps the existing claims (`validQuoteAppend`) and appends at least one, each at the clock price (`validQuotesAtClockPrice`). A bid with claims cannot be withdrawn.
- **Every change to a bid** runs `validSingleLotBid`, so the allocation must reserve what every claim can cost before the bidder claims.
- **`DutchAuction_Close`** runs from `biddingClosesAt`, or earlier once the kept bids claim the whole supply. Like the sealed example, it settles in its own transaction, cancels the allocations that no batch settles and closes every presented bid. The authorities give a settle context for each admin and a cancel context for each unsettled allocation.

## Packages

```
examples/auctions/dutch-single-lot/
├── README.md
├── templates/        cap-example-auctions-dutch-single-lot-templates
│   └── daml/Cap/Examples/Auctions/DutchSingleLot/
│       ├── TradeProposal.daml
│       ├── Auction.daml
│       └── Bid.daml
└── demo/             cap-example-auctions-dutch-single-lot-demo
    └── daml/Cap/Examples/Auctions/DutchSingleLot/Demo.daml
```

The demo uses the registries, parties and allocation helpers of `cap-auctions/tests/ledger` (`Cap.Auctions.Tests.Env`). LOT and USD are two test-token registries with different admins, and every party starts with 100 LOT and 1000 USD. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/dutch-single-lot/demo
```

## Happy path

`dutchSingleLotPayAsBid` runs a forward auction of 10 LOT at a reserve price of 5 USD, in steps of 1, under the pay-as-bid rule. The operator is the only authority. The price starts at 10 and falls by 1 every hour. Alice claims 6 at hour 2, at 8. Bob claims 4 at hour 3, at 7. The claims then cover the supply, so the operator closes. Each winner pays its own claim.

The demo also checks three rejections. A claim away from the clock price fails. Alice cannot withdraw a bid with a claim. The operator cannot close at hour 2, when 6 of 10 are claimed.

### Short version

```mermaid
sequenceDiagram
    participant P as Principal
    participant O as Operator
    participant A as Alice
    participant B as Bob
    participant AU as DutchAuction

    Note over P,AU: Setup
    P->>P: allocates 10 LOT and 0 USD, executors [O]
    O->>P: DutchTradeProposal (pay-as-bid, clock from 10, 1 per hour)
    P->>AU: TradeProposal_Accept with the two allocations, creates DutchAuction
    O->>O: DutchBidProposal, invited A, B

    Note over P,AU: Bidding, hour 2, price 8
    A->>A: BidProposal_Accept, allocates 48 USD and 0 LOT, Bid_SetAllocations
    A->>A: SingleLotQuotesBid_Quote, claims 6 at 8

    Note over P,AU: Bidding, hour 3, price 7
    B->>B: BidProposal_Accept, allocates 28 USD and 0 LOT, Bid_SetAllocations
    B->>B: SingleLotQuotesBid_Quote, claims 4 at 7
    Note over P,AU: claims 10, the supply

    Note over P,AU: Close early
    O->>O: BidProposal_Withdraw
    O->>AU: DutchAuction_Close with both bids
    AU->>AU: clear: earlier claims first, each at its own price
    AU->>P: settle: 48 from A, 28 from B
    AU->>A: settle: 6 LOT
    AU->>B: settle: 4 LOT
    AU->>AU: Bid_Close on both bids
```

### Long version

```mermaid
sequenceDiagram
    box Parties
        participant O as Operator
        participant P as Principal
        participant A as Alice
        participant B as Bob
    end
    box Contracts
        participant TP as DutchTradeProposal
        participant AU as DutchAuction
        participant BP as DutchBidProposal
        participant BID as DutchBid
        participant AF as USD factory
        participant WF as LOT factory
    end

    Note over O,WF: Setup
    O->>TP: create: auctionInfo (pay-as-bid), terms, schedule, clock, acceptBefore
    TP->>TP: ensure: a Dutch mechanism, valid auction info, terms and schedule
    TP->>TP: ensure: validDutchClock, the clock reaches 5 before biddingClosesAt
    P->>P: allocate 10 LOT and 0 USD for auctionInfo.settlement, executors [O]
    P->>TP: TradeProposal_Accept with allocations by admin
    TP->>TP: validTradeProposalAccept, validateAccountsSignedBy, validPrincipalAllocations
    TP->>AU: create DutchAuction, signed by O and P, with the clock
    O->>BP: create, invited [A, B]

    Note over O,WF: Bidding, hour 2, price 8
    A->>BP: BidProposal_Accept (nonconsuming) with auctionInfo
    BP->>BP: A is invited, the bidding window is open, the auctionInfo matches
    BP->>BID: create DutchBid: bidder A, no allocations, no claims
    A->>A: allocate 48 USD and 0 LOT, executors [O]
    A->>BID: Bid_SetAllocations with allocations by admin
    BID->>BID: validSingleLotBid, archive and re-create with the allocations
    A->>BID: SingleLotQuotesBid_Quote, 6 at 8
    BID->>BID: dutchClockPrice: 10 - 2 x 1 = 8
    BID->>BID: validQuoteAppend, validQuotesAtClockPrice: one new claim, at 8
    BID->>BID: validSingleLotBid: 48 covers it, archive and re-create with the claim

    Note over O,WF: Bidding, hour 3, price 7
    B->>BID: the same, reserves 28 USD, claims 4 at 7

    Note over O,WF: Close, before biddingClosesAt
    O->>BP: BidProposal_Withdraw
    O->>AU: DutchAuction_Close: bidCids, settleBatchContexts, cancelContexts
    AU->>BID: fetchBids: the auction names this resolver, distinct bids of this auction
    AU->>AU: ignoreConflictingBids: no principal account, no shared account
    AU->>AU: the bidding window is closed or the claims cover the supply: 10 >= 10
    AU->>AU: clearSingleLot payAsBid: A 6 at 8, B 4 at 7
    AU->>AU: buildBatchesByAccount: one batch per admin
    AU->>AF: SettlementFactory_SettleBatch: 48 A to P, 28 B to P, lastIterationFinalizer
    AU->>WF: SettlementFactory_SettleBatch: 6 P to A, 4 P to B
    AU->>AU: cancelAllocations: nothing left unsettled
    AU->>BID: Bid_Close on A and B, archive
    AU-->>O: CloseResult: settled, cancelled [], ignoredBids []
```
