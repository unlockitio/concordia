<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch single-lot auction

A Dutch clock auction in which each claim settles in its own transaction

The principal sells one lot. The price starts at `startPrice` when bidding opens and falls by `priceStep` every `tickInterval` until it reaches the reserve price. A bidder claims an amount at the current price, and the claim settles at once: the bidder receives that amount of the lot and the principal receives the payment. Claims continue until the lot is sold or bidding closes.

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

- **The trade proposal** carries the terms, the schedule, the clock and the settlement factories. Accepting it with the principal's allocations creates the auction. It requires the pay-as-bid mechanism, a forward auction of one lot, a positive reserve price, and a clock that reaches the reserve price before `biddingClosesAt`. It also requires the executors to be among the authorities, and `acceptBefore` to be no later than `biddingOpensAt`. The claim and the expiry settle and cancel with the authority of the auction's signatories, so executors outside the authorities could do neither. The clock starts at `biddingOpensAt`, so a later acceptance would start the auction at a lower price.
- **The settlement factories** are fixed in the auction. A claim runs them with the authority of the principal and the authorities, so a bidder who could choose a factory could run its own code with that authority.
- **A claim** archives the auction. If part of the lot remains, it creates the auction again with that amount and with the principal's allocations for the next settlement iteration (`nextIterationFunding`).
- **A claim pays a positive amount.** A payment that rounds to 0 has no payment leg, so the claim fails instead of giving the lot away.
- **Expiry** is possible from `biddingClosesAt`, by the principal or by every authority. It cancels the principal's allocations, which returns the unsold lot. The principal does not depend on the authorities to get it back.

## What a bidder does

1. **Allocate the payment.** Reserve the price you see times the amount. If the price falls before the claim, the registry returns the difference.
2. **Allocate an empty allocation for the lot.** You need it to receive the lot.
3. **Claim.** Submit `DutchAuction_Claim` with both allocations and the context of the settlement factory of each admin, the lot's and the payment's. Disclose the auction, the principal's allocations and the contracts that the registries require.

Allocate from your basic account: the claim builds your account as `basicAccount bidder`, and the settlement factory rejects an allocation of another account. The auction does not fetch your allocations; the settlement factory checks them.

Make both allocations uncommitted. A claim fails if another claim archives the auction first or takes the amount you want, and you can then withdraw them.

## Limits

- **Contention.** Every claim consumes the auction, so two claims on the same contract conflict.
- **Visibility.** A bidder receives the auction as a disclosed contract and sees the principal, the clock and the remaining amount.
- **Pay-as-bid only.** Each claim settles at its own price. A uniform price is known only after the last claim, so it needs bids and a closing.
- **No bid interfaces.** The example does not implement `BidProposal`, `Bid` or `SingleLotQuotesBid`, so a client that lists bids through `Bid` does not see the claims. For bidding with those interfaces, see [the sealed single-lot auction](../sealed-single-lot/).

Decision [0053](../../../docs/decisions/auctions.md) records the open question of whether a clock format needs bid contracts.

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

| Script | What it runs |
| --- | --- |
| `dutchSingleLotPayAsBid` | Alice claims 6 at 8 and Bob claims 4 at 7, which sells the lot. A claim before bidding opens and a claim for more than what remains fail. |
| `unsoldLotReturns` | Alice reserves 48 USD, claims 6 after the price has reached 5 and pays 30. Expiry fails while bidding is open, and afterwards returns the other 4 LOT. |
| `principalExpires` | After bidding closes, a bidder cannot expire the auction, and the principal expires it without the authorities. |
| `proposalChecks` | The trade proposal fails with an executor outside the authorities, or with `acceptBefore` after `biddingOpensAt`. |

## Sequence

```mermaid
sequenceDiagram
    participant P as Principal
    participant O as Operator
    participant A as Alice
    participant B as Bob
    participant AU as DutchAuction

    Note over P,AU: Setup
    P->>P: allocates 10 LOT and 0 USD, executors [O]
    O->>P: DutchTradeProposal (clock from 10, 1 per hour, factories)
    P->>AU: TradeProposal_Accept with the two allocations, creates DutchAuction

    Note over P,AU: Hour 2, price 8
    A->>A: allocates 48 USD and 0 LOT
    A->>AU: DutchAuction_Claim, 6
    AU->>P: 48 USD
    AU->>A: 6 LOT
    AU->>AU: creates the auction again with 4 LOT

    Note over P,AU: Hour 3, price 7
    B->>B: allocates 28 USD and 0 LOT
    B->>AU: DutchAuction_Claim, 4
    AU->>P: 28 USD
    AU->>B: 4 LOT
    Note over P,AU: sold, no auction remains
```
