<!-- SPDX-License-Identifier: Apache-2.0 -->

# Dutch auction tests

The cases of an app that uses the Dutch templates of the library

An app that uses the Dutch templates of the library can sell the lot in parts. The price falls over time, and each bid buys at the current price and settles at once, so there is no close. The bidder submits the transaction that settles. It pays from holdings that nothing locked in advance, and gets the lot through a **receipt**, an allocation that only receives. The cases therefore show which price a bid pays, what a bidder can pass in its command, and what happens when two bidders bid at the same time.

[Testing cap-auctions](overview.md) explains how to test failures and attacks.

## Proposal and acceptance

| Case | Expected result |
|---|---|
| The principal allocates the lot first, then accepts | The auction is created, and the lot is locked |
| The principal allocates and accepts in one transaction | The same |
| The registry leaves the allocation of that transaction pending | The transaction aborts, and nothing is locked |
| The terms, the schedule, the clock or the executors are not valid | The proposal cannot be created |
| The auction is a reverse one, or each bid does not pay its own price | The proposal cannot be created |
| The price does not reach the reserve price before bidding closes | The proposal cannot be created |
| The principal accepts once bidding opens | Refused |
| The allocation locks too little, or is for another settlement | Refused |
| The principal passes accounts of another party | Refused |
| Another party accepts or rejects, or the principal withdraws the proposal | Refused |
| The principal rejects, or the authorities withdraw | The proposal is archived |

## Bids

| Case | Expected result |
|---|---|
| A bidder buys part of the lot | It pays the current price. The rest of the lot stays locked for the next bid |
| A bidder buys all that remains | The auction ends, and nothing stays locked |
| The price falls after the bidder requests the context of its payment | The bidder pays the price at the time of the request |
| The bidder states a time of request after the ledger time | Refused |
| The bid comes before bidding opens, or once it closes | Refused |
| The amount is zero, is more than what remains, or is not a multiple of the smallest amount that the auction sells | Refused |
| The bidder is the principal, or passes accounts of another party | Refused |
| The auction contract is not disclosed to the bidder | Refused |
| The holdings do not cover the payment | The bid aborts |
| The receipt belongs to another party or another registry | The bid aborts |
| The context of the payment comes from another registry | The bid aborts |
| The registry does not complete the payment in the bid | The bid aborts |
| Two bidders prepare a bid on the same auction contract | The first one settles. The second aborts, and its holdings stay unlocked. That bidder can bid again on the new contract, with the same receipt |
| The principal withdraws the lot at the registry, before the settlement deadline | The registry refuses |

## Expiry

| Case | Expected result |
|---|---|
| The principal or the authorities expire the auction, once bidding closes | What is not sold returns to the principal |
| They expire it before the settlement deadline, without the context to cancel the principal's allocation | The transaction aborts, and the lot stays locked |
| They expire it from the settlement deadline, after the principal withdrew its allocation | The auction is archived. The choice needs no context |
| A party expires it while bidding is open | Refused |

## Who sees what

| Party | Must not see |
|---|---|
| A bidder | The auction contract, unless the app discloses it or names the bidder as an extra observer |
| An extra observer | The proposal |

## Attacks that the templates do not stop

| Attack | Effect |
|---|---|
| A bidder passes a payment context with code of its own, which reports a payment that it did not make | The bidder gets the lot without paying |

## Cases that need several participant nodes

| Case | Expected result |
|---|---|
| The node of the principal is offline at a bid | The bid fails |
| A bidder passes a payment context whose package the node of the principal did not vet | The bid is rejected |
| The node of an extra observer did not vet the packages of a bid | The bid fails |

[Who confirms and who sees a transaction](../background/confirmation.md) explains the rules behind these results.
