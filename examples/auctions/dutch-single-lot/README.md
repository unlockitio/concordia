<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch single-lot auction


The principal sells one lot. The price starts at `startPrice` when bidding opens and falls by `priceStep` every `tickInterval` until it reaches the reserve price. A bidder claims an amount at the current price, and the claim settles in the same transaction: the bidder receives that amount of the lot and the principal receives the payment. Claims continue until the lot is sold or bidding closes.

## Allocations

The principal allocates the lot before it accepts the trade proposal, when no buyer is known yet. It uses iterated settlement: each claim settles part of the lot, and the rest carries over to the next claim.
A V2 batch requires an allocation from the sender and from the receiver of each leg, so the claim creates the bidder's receiving allocation of the lot. The claim choice `DutchAuction_Claim` creates the bidder's allocation of the payment, funded from the holdings that the bidder passes and creates the principal's receiving allocation of the payment


## Sequence

![dutchSingleLotPayAsBid: the principal allocates the lot and accepts the proposal, then Alice and Bob each claim and settle in one transaction](diagrams/demo.svg)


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


## Limits

- **Contention.** Every claim consumes the auction, so two claims on the same contract conflict.
- **Visibility.** A bidder receives the auction as a disclosed contract and sees the principal, the clock and the remaining amount.
- **Pay-as-bid only.** Each claim settles at its own price. A uniform price is known only after the last claim, so it needs bids and a closing.
