<!-- SPDX-License-Identifier: Apache-2.0 -->

# Own template tests

The cases of an app that writes its own auction templates and calls the helpers

An app can write its own auction templates and call the helpers of cap-auctions, for example to store the membership number of the bidder in each bid. The library cannot test templates that it does not know. It tests that the helpers work with other templates than its own, and the app tests that its templates call the helpers.

[Testing cap-auctions](overview.md) explains how to test failures and attacks.

## What the library tests

The close reads and archives a bid through `IsBid`, a set of functions that the bid template provides. A template that implements the interface `Bid` gets them by default ([Bid](../modules/bid.md)). The library tests the close with bid templates that it does not ship:

| Case | Expected result |
|---|---|
| The bid template does not implement `Bid`, and defines the functions of `IsBid` | The close settles the bids and archives them |
| The close takes bids of two templates, as contract ids of `Bid` | It settles both |
| The authorities did not sign a bid | The close aborts |
| A bid locks less than its quotes need, because its template did not check | Every close with that bid aborts, and a close without it succeeds |
| The template archives the bid directly at the close, and not with a choice of the authorities | The close fails, because the bidder signs the bid and does not authorize the close |

## What the app tests

The helpers check a bid only if the templates call them. The app should test the cases of [Sealed-bid auction](sealed.md) or [Dutch auction](dutch.md) for each choice that its templates have.

It should also test what the close does not check:

- **The bid stores a copy of the terms or the schedule.** The bid refuses a copy that differs from the auction.
- **The bidder changes its quotes or its allocations.** The bid runs the same checks as when it was created.
- **The close ignores a bid.** The bid can be archived, and its allocations released, before the settlement deadline.
