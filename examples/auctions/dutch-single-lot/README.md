<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch single-lot auction

A Dutch clock auction in which each claim settles in its own transaction

The principal sells one lot. The price starts at `startPrice` when bidding opens and falls by `priceStep` every `tickInterval` until it reaches the reserve price. A bidder claims an amount at the current price, and the claim settles at once: the bidder receives that amount of the lot and the principal receives the payment. Claims continue until the lot is sold or bidding closes.

Only the principal locks in advance, the lot, because it allocates before any buyer is known. The claim knows the trade, so it creates the bidder's allocations and the principal's receiving allocation of the payment, and settles them in the same transaction. A bidder allocates nothing before it claims.

## Price clock

No contract stores the current price. `DutchAuction_Claim` computes it from the ledger time with `dutchClockPrice`:

```
tick  = max 0 (floor ((now - biddingOpensAt) / tickInterval))
price = max reservePrice (startPrice - tick * priceStep)
```

With a start price of 10, a step of 1, a tick of one hour and a reserve price of 5:

| Time after bidding opens | Price |
| --- | --- |
| less than 1 hour | 10 |
| 1 to 2 hours | 9 |
| 2 to 3 hours | 8 |
| 3 to 4 hours | 7 |
| 4 to 5 hours | 6 |
| 5 hours or more | 5 |

The choice has no price argument. The price only falls, so a bidder pays at most the price it saw. The submitter chooses the ledger time within the skew that the synchronizer allows, so make `tickInterval` much longer than that skew.

## Contracts

| Template | Signatories | Choices |
| --- | --- | --- |
| `DutchTradeProposal` | authorities | the `TradeProposal` interface |
| `DutchAuction` | authorities, principal | `DutchAuction_Claim` by any bidder, `DutchAuction_Expire` by the principal or the authorities |

- **The trade proposal** carries the terms, the schedule and the clock. Accepting it with the principal's allocation of the lot and a receiving account for the payment creates the auction. It requires the pay-as-bid mechanism, a forward auction of one lot, a positive reserve price, and a clock that reaches the reserve price before `biddingClosesAt`. It also requires the executors to be among the authorities, and `acceptBefore` to be no later than `biddingOpensAt`. The claim and the expiry settle and cancel with the authority of the auction's signatories, so executors outside the authorities could do neither. The clock starts at `biddingOpensAt`, so a later acceptance would start the auction at a lower price.
- **The bidder passes the factories.** The claim takes the allocation factory and the settlement factory of each admin, with their contexts, as the registries return them. No contract stores a factory, so a replaced factory needs no update. One allocation factory per admin serves the bidder's allocations and the principal's receipt. A factory of another admin aborts, and the principal's node runs only factories it vetted ([trust.md](../../../docs/auctions/trust.md#4-trust-in-the-token-registries-factories)).
- **A claim settles or aborts.** It creates the bidder's allocations with `AllocationFactory_Allocate` and the principal's receiving allocation with `allocatePrincipalReceipts`, and requires each to complete. A registry or account that returns `Pending` makes the claim abort.
- **A claim** archives the auction. If part of the lot remains, it creates the auction again with that amount and with the principal's allocation of the lot for the next settlement iteration, which `settleAtBid` returns.
- **A claim pays a positive amount.** A payment that rounds to 0 has no payment leg, so the claim fails instead of giving the lot away.
- **Expiry** is possible from `biddingClosesAt`, by the principal or by every authority. It cancels the principal's allocation, which returns the unsold lot. The principal does not depend on the authorities to get it back.

## What a bidder does

1. **Collect your payment holdings.** The claim funds your payment allocation from them, so they must hold at least the price times the amount.
2. **Claim.** Submit `DutchAuction_Claim` with the amount, the holdings, and the allocation factory and the settlement factory of each admin, the lot's and the payment's, with their contexts. Disclose the auction, the principal's allocation and the contracts that the registries require.

The claim allocates from your basic account, `basicAccount bidder`. If another claim archives the auction first or takes the amount you want, your claim fails and nothing of yours is locked.

## Limits

- **Contention.** Every claim consumes the auction, so two claims on the same contract conflict.
- **Visibility.** A bidder receives the auction as a disclosed contract and sees the principal, the clock and the remaining amount.
- **Pay-as-bid only.** Each claim settles at its own price. A uniform price is known only after the last claim, so it needs bids and a closing.
- **No bid interfaces.** The example does not implement `BidProposal`, `Bid` or `SingleLotQuotesBid`, so a client that lists bids through `Bid` does not see the claims. For bidding with those interfaces, see [the sealed single-lot auction](../sealed-single-lot/).

## Packages

```
examples/auctions/dutch-single-lot/
├── README.md
├── templates/        cap-example-auctions-dutch-single-lot-templates
│   └── daml/Cap/Examples/Auctions/DutchSingleLot/
│       ├── TradeProposal.daml
│       └── Auction.daml
└── demo/             cap-example-auctions-dutch-single-lot-demo
    └── daml/Cap/Examples/Auctions/DutchSingleLot/Demo.daml
```

The demo uses the registries, parties and allocation helpers of `cap-auctions/tests/ledger` (`Cap.Auctions.Tests.Env`). LOT and USD are two test-token registries with different admins, and every party starts with 100 LOT and 1000 USD. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/dutch-single-lot/demo
```

`dutchSingleLotPayAsBid` runs the sequence below: Alice claims 6 at 8 and Bob claims 4 at 7, which sells the lot. The ledger tests of `settleAtBid` are in `cap-auctions/tests/ledger` (`Cap.Auctions.Tests.Claims`).

## Sequence

```mermaid
sequenceDiagram
    participant P as Principal
    participant O as Operator
    participant A as Alice
    participant B as Bob
    participant AU as DutchAuction

    Note over P,AU: Setup
    P->>P: allocates 10 LOT, executors [O]
    O->>P: DutchTradeProposal (clock from 10, 1 per hour)
    P->>AU: TradeProposal_Accept with the LOT allocation and a USD receiving account

    Note over P,AU: Hour 2, price 8
    A->>AU: DutchAuction_Claim, 6, with A's USD holdings
    AU->>AU: allocates A's 48 USD and 6 LOT sides, and P's 48 USD receipt
    AU->>P: 48 USD
    AU->>A: 6 LOT
    AU->>AU: creates the auction again with 4 LOT

    Note over P,AU: Hour 3, price 7
    B->>AU: DutchAuction_Claim, 4, with B's USD holdings
    AU->>P: 28 USD
    AU->>B: 4 LOT
    Note over P,AU: sold, no auction remains
```
