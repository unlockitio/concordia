<!-- SPDX-License-Identifier: Apache-2.0 -->

# Sealed single-lot auction

A sealed-bid auction of one lot on cap-auctions, with the uniform-price, pay-as-bid or Vickrey rule

The principal sells or buys one lot. Each invited bidder sets its allocations and quotes once, and no bidder can read another bidder's bid. After `biddingClosesAt`, the authorities present every bid to `SingleLotAuction_Close`. In one transaction it clears the lot, settles it through the Token Standard, cancels the allocations that no batch settles, and closes the bids.

## Contracts

| Template | Implements | Signatories | Created by |
| --- | --- | --- | --- |
| `SingleLotTradeProposal` | `TradeProposal` | authorities | the authorities |
| `SingleLotAuction` | none, it is the resolver | authorities, principal | `TradeProposal_Accept` |
| `SingleLotBidProposal` | `BidProposal` | authorities | the authorities |
| `SingleLotBid` | `Bid`, `SingleLotQuotesBid` | authorities, bidder | `BidProposal_Accept` |

- **The authorities** are `auctionInfo.resolverId.authorities`. They are also the executors of the auction's Token Standard settlement, `auctionInfo.settlement`.
- **Accepting the trade proposal** requires every account to be the principal's (`validateAccountsSignedBy`) and the allocations to pass `validPrincipalAllocations`.
- **Every change to a bid** runs `validSingleLotBid`: when the bidder sets its allocations and when it quotes. A bid without allocations cannot quote. The closing therefore runs only `ignoreConflictingBids`.
- **No `Settlement` contract.** The closing settles in its own transaction. The authorities give a settle context for each admin, and a cancel context for each allocation that no batch settles.
- **Ignored bids.** A bid that uses one of the principal's accounts, or shares an account with another bid, is ignored and closed. Its allocations are not cancelled. They stay with the bidder until their settlement deadline.

## Packages

```
examples/auctions/sealed-single-lot/
├── README.md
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

## Happy path

`sealedSingleLotUniformPrice` runs a forward auction of 10 LOT at a reserve price of 5 USD, in steps of 1, under the uniform-price rule. The operator is the only authority. Alice quotes 6 at 8, Bob 6 at 7 and Carol 3 at 5.5. Alice is filled for 6 and Bob for the 4 that remain. Both pay 7, the price of the worst winning quote. Carol is not filled.

Every party allocates once under each admin. An allocation reserves an amount and has no transfer legs. The closing adds the legs, and the registry returns what the legs do not use. A party allocates 0 under the admin it only receives from.

### Short version

```mermaid
sequenceDiagram
    participant P as Principal
    participant O as Operator
    participant A as Alice
    participant B as Bob
    participant C as Carol
    participant AU as SingleLotAuction

    Note over P,AU: Setup
    P->>P: allocates 10 LOT and 0 USD, executors [O]
    O->>P: SingleLotTradeProposal (uniform price, supply 10, reserve 5)
    P->>AU: TradeProposal_Accept with the two allocations, creates SingleLotAuction
    O->>O: SingleLotBidProposal, invited A, B, C

    Note over P,AU: Bidding, between biddingOpensAt and biddingClosesAt
    A->>A: BidProposal_Accept, empty SingleLotBid
    A->>A: allocates 48 USD and 0 LOT, Bid_SetAllocations
    A->>A: SingleLotQuotesBid_Quote, 6 at 8
    B->>B: the same, reserves 42, quotes 6 at 7
    C->>C: the same, reserves 16.5, quotes 3 at 5.5

    Note over P,AU: Close, from biddingClosesAt
    O->>O: BidProposal_Withdraw
    O->>AU: SingleLotAuction_Close with the three bids
    AU->>AU: clear: A 6, B 4, C 0, clearing price 7
    AU->>P: settle: 42 from A, 28 from B
    AU->>A: settle: 6 LOT, 6 USD returned
    AU->>B: settle: 4 LOT, 14 USD returned
    AU-->>C: allocations cancelled, 16.5 USD returned
    AU->>AU: Bid_Close on every bid
```

### Long version

```mermaid
sequenceDiagram
    box Parties
        participant O as Operator
        participant P as Principal
        participant A as Alice
        participant B as Bob
        participant C as Carol
    end
    box Contracts
        participant TP as SingleLotTradeProposal
        participant AU as SingleLotAuction
        participant BP as SingleLotBidProposal
        participant BID as SingleLotBid
        participant AF as USD factory
        participant WF as LOT factory
    end

    Note over O,WF: Setup
    O->>TP: create: auctionInfo (uniform price), terms, schedule, acceptBefore
    TP->>TP: ensure: one lot, a supported mechanism, valid auction info, terms and schedule
    P->>P: allocate 10 LOT and 0 USD for auctionInfo.settlement, executors [O]
    P->>TP: TradeProposal_Accept with allocations by admin
    TP->>TP: validTradeProposalAccept: P is entitled, before acceptBefore
    TP->>TP: validateAccountsSignedBy: every account is P's
    TP->>TP: validPrincipalAllocations: allocation terms, empty legs, 10 LOT reserved
    TP->>AU: create SingleLotAuction, signed by O and P
    O->>BP: create, invited [A, B, C]

    Note over O,WF: Bidding, between biddingOpensAt and biddingClosesAt
    A->>BP: BidProposal_Accept (nonconsuming) with auctionInfo
    BP->>BP: A is invited, the bidding window is open, the auctionInfo matches
    BP->>BID: create SingleLotBid: bidder A, no allocations, no quotes
    A->>A: allocate 48 USD and 0 LOT, executors [O]
    A->>BID: Bid_SetAllocations with allocations by admin
    BID->>BID: validSingleLotBid: the auction, A signed, allocation terms, empty legs
    BID->>BID: archive and re-create with the allocations
    A->>BID: SingleLotQuotesBid_Quote, 6 at 8
    BID->>BID: validSingleLotBid: valid quotes, 48 covers them
    BID->>BID: archive and re-create with the quotes
    B->>BID: the same, reserves 42 USD, quotes 6 at 7
    C->>BID: the same, reserves 16.5 USD, quotes 3 at 5.5

    Note over O,WF: Close, from biddingClosesAt
    O->>BP: BidProposal_Withdraw
    O->>AU: SingleLotAuction_Close: bidCids, settleBatchContexts, cancelContexts
    AU->>AU: the bidding window is closed, expectSingleLot
    AU->>BID: fetchBids: the auction names this resolver, distinct bids of this auction
    AU->>AU: ignoreConflictingBids: no principal account, no shared account
    AU->>AU: clearSingleLot uniformPrice: A 6, B 4, C 0, at 7
    AU->>AU: buildBatchesByAccount: one batch per admin
    AU->>AF: SettlementFactory_SettleBatch: 42 A to P, 28 B to P, lastIterationFinalizer
    AF-->>A: 6 USD unused, returned
    AF-->>B: 14 USD unused, returned
    AU->>WF: SettlementFactory_SettleBatch: 6 P to A, 4 P to B
    AU->>AU: cancelAllocations: C's two allocations
    AU-->>C: 16.5 USD returned
    AU->>BID: Bid_Close on A, B and C, archive
    AU-->>O: CloseResult: settled, cancelled, ignoredBids []
```
