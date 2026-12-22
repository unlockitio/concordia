# Checks and failures

## Must cover

- `Check` and `Unmet`: a check returns its unmet conditions, and `requireMet` aborts on them.
- `expectMet`: a function that returns a value with the problems it found lets the caller abort on any problem or take the value alone.
- Aborting or ignoring: the `ignore*` filters and `applyFilters`, and when closing code skips an input instead of failing.
- Abort on your own errors, ignore other people's: a choice requires (`requireMet`) the conditions its submitter controls, such as a bid's own checks in its choices, the principal's allocations in `AuctionProposal_Accept`, a claim, or the resolver's inputs at the close. The close ignores (`ignoreFailing`, `ignoreFailingAllocations`, `ignoreConflictingBids`) the bids that fail, so that one bad bid cannot block it for every bidder. Ignoring works only for what can be checked before acting: a failed registry call aborts the whole transaction.
- The naming of checks (`valid*`, `validate*`, `ignore*`), with a link to `NAMING.md`.
- What a client can rely on in failure messages. Typed failures are Open (0048).
