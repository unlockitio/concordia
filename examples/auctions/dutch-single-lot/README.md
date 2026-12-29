<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch single-lot auction

A Dutch auction of one lot, in which each bid settles at once

The templates are those of the library, in `cap-auctions/dutch` (`cap-auctions-dutch-templates`).

The principal sells one lot. The price starts at `startPrice` when bidding opens and falls by `priceStep` every `tickInterval` until it reaches the reserve price. A bidder bids an amount at the clock price, and the bid settles in the same transaction: the bidder receives that amount of the lot and the principal receives the payment. Bids continue until the lot is sold or bidding closes.

The price is the clock price at `paymentTransferContext.requestedAt`, the time at which the bidder requested the context of its payment. So the bidder signs a known price, and a bid submitted after the clock price falls still pays the price it was prepared with. The bid fails if `requestedAt` is after the ledger time.

## Allocations and transfers

The principal allocates the lot when it accepts the auction proposal, before bidding opens, when no buyer is known yet. `DutchAuctionProposal_AllocateAndAccept` creates the allocation in the same transaction, and `DutchAuctionProposal_Accept` takes one that exists already. It uses iterated settlement: each bid settles part of the lot, and the principal's allocation continues in a next iteration that reserves the rest for the next bid.

A Token Standard V2 batch requires an allocation from the sender and from the receiver of each transfer leg. So the bidder creates an open receipt of the lot with its wallet before it bids (`mkBidderReceiptAllocationSpecification`). The receipt is created outside the bid. So it also works with a registry that takes several steps to create an allocation, such as one where the account's provider approves it. The receipt reserves nothing, so it serves a bid of any amount.

The bid choice `DutchAuction_Bid` transfers the payment from the holdings that the bidder passes to the principal's receiving account (`payBid`). The transfer has the bidder and the principal as actors, because the principal signs the auction, so the registry completes it in one step. The bid then settles the lot in one batch with the principal's open allocation and the bidder's receipt. A bid settles or aborts.

The auction has no separate field for the principal or the bidder. The principal is the owner of `principalAccounts`, and the bidder is the owner of the `bidderAccounts` it passes.


## Sequence

![dutchSingleLotPayAsBid: the operator proposes the auction, the principal allocates the lot and accepts, then Alice and Bob each create a receipt, and bid and settle in one transaction](diagrams/demo.svg)


## Packages

```
examples/auctions/dutch-single-lot/
├── README.md
└── demo/             cap-example-auctions-dutch-single-lot-demo
    └── daml/Cap/Examples/Auctions/DutchSingleLot/Demo.daml
```

The demo uses the registries and parties of `Cap.Auctions.Tests.Env`, the wallet helpers of `Cap.Exchange.Testing.Wallet`, and one module for each actor: `Cap.Auctions.Testing.Backend.Dutch.Principal` allocates the lot, `Cap.Auctions.Testing.Backend.Dutch.Operator` requests the context to settle the lot, and `Cap.Auctions.Testing.Backend.Dutch.Bidder` requests the context of the payment. LOT is of a test-token registry and the payment is Amulet, and every party starts with 100 LOT and 1000 Amulet. A bid transfers the payment with the bidder and the principal as actors. Amulet's registry completes such a transfer in one step, as the Token Standard asks. The test token accepts only the sender as actor, so it cannot settle the payment. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/dutch-single-lot/demo
```

`dutchSingleLotPayAsBid` runs the sequence above: Alice bids 6 at 8 and Bob bids 4 at 7, which sells the lot. `cap-auctions/tests/ledger` tests the templates.


## Limits

- **Contention.** Every bid consumes the auction, so two bids on the same contract conflict.
- **Visibility.** A bidder receives the auction, the principal's allocation of the lot and the holdings that the allocation locks as disclosed contracts. It sees the principal's accounts, the clock and the supply of the lot that remains (`remainingLotSupply`).
- **Payment registry.** The payment must complete in the bid. A registry where the provider of the principal's receiving account must approve a transfer leaves it pending, and the bid aborts.
- **Pay-as-bid only.** Each bid settles at its own price. A uniform price is known only after the last bid, so it needs bids that one choice closes.
