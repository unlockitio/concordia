# Build an auction format

## Must cover

- What a format decides: who bids, when the parties allocate and when settlement runs (`docs/auctions/settlement.md`, sections 2 and 3).
- A sealed format: a bid proposal, bids, a closing with `fetchBids` and `ignoreFailing`, `clearSingleLot` and `settleAtClose`.
- A clock format: a `PriceClock` and a claim that settles at bid (`settleAtBid`), with no bid contract (0053).
- The checks a format runs at submission and at close (`Utils.Bids`, `Utils.SingleLot`, `Utils.Allocations`).
- The choice contexts that the submitter requests before the legs exist (`docs/auctions/considerations.md`, "Choice contexts are fetched before the legs exist").
