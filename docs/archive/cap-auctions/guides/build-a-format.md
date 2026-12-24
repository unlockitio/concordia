# Build an auction format

## Must cover

- What a format decides: who bids, when the parties allocate and when settlement runs (`docs/cap-auctions/background/settlement.md`, sections 2 and 3).
- Pick the leaf of the format and settlement type (`docs/cap-auctions/background/settlement.md`, section 4.2), and import only that module.
- A sealed format (`Sealed.AllocateAtSettle` or `Sealed.AllocateInAdvance`): a bid proposal, bids, a close with `fetchBids` and `ignoreConflictingBids`, `clearBids`, `settleAtClose` and `cancelUnusedAllocations`.
- A clock format (`Dutch`): a `PriceClock`, a receipt the bidder creates before it bids, and a bid choice that pays by transfer and settles at once (`payBid`, then `settleBatch` of the lot), with no bid contract (0053).
- The checks a format runs at submission and at close, which its leaf exports (`validSealedBid`, `validDutchBid`).
- The choice contexts that the submitter requests before the legs exist (`docs/archive/cap-auctions/considerations.md`, "Choice contexts are fetched before the legs exist").
