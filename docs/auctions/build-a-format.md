# Build an auction format

## Must cover

- What a format decides: who bids, when the parties allocate and when settlement runs (`docs/auctions/settlement.md`, sections 2 and 3).
- Pick the leaf of the format and settlement type (`docs/auctions/settlement.md`, section 4.2), and import only that module.
- A sealed format (`Sealed.AllocateAtSettle` or `Sealed.AllocateInAdvance`): a bid proposal, bids, a close with `fetchBids` and `ignoreConflictingBids`, `clearBids`, `settleAtClose` and `cancelUnusedAllocations`.
- A clock format (`Dutch.AllocateAtSettle`): a `PriceClock` and a claim that settles at once (`settleClaim`), with no bid contract (0053).
- The checks a format runs at submission and at close, which its leaf exports (`validSealedBid`, `validDutchClaim`).
- The choice contexts that the submitter requests before the legs exist (`docs/auctions/considerations.md`, "Choice contexts are fetched before the legs exist").
