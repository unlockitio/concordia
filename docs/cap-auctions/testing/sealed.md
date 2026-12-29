<!-- SPDX-License-Identifier: Apache-2.0 -->

# Sealed-bid auction tests

The cases of an app that uses the sealed-bid templates of the library

An app that uses the sealed-bid templates of the library depends on them from the proposal until the last allocation is released. The bidders lock their payments before they know the result, and one transaction, the **close**, then settles all of them. The cases therefore also show what one bad bid does to the others, and how each party gets its assets back if nobody closes the auction.

[Testing cap-auctions](overview.md) explains how to test failures and attacks.

## Proposal and acceptance

| Case | Expected result |
|---|---|
| The principal allocates first, then accepts | The auction and one invitation for each bidder are created, and the lot is locked |
| The principal allocates and accepts in one transaction | The same |
| The lot and the payment are tokens of one registry, and the party uses one account | One allocation sends and receives |
| A registry leaves an allocation of that transaction pending | The transaction aborts, and nothing is locked |
| The terms, the schedule, the pricing rule or the executors are not valid | The proposal cannot be created |
| The principal accepts once bidding closes | Refused |
| An allocation is missing, locks too little, or is for another settlement | Refused |
| The principal passes accounts of another party | Refused |
| Another party accepts or rejects, or the principal withdraws the proposal | Refused |
| The principal rejects, or the authorities withdraw | The proposal is archived |

## Bids

| Case | Expected result |
|---|---|
| A bidder accepts its invitation, with allocations made before or in the same transaction | One bid is created, and its payment is locked |
| The bidder accepts the same invitation again | Refused |
| A party that is not invited accepts, with the invitation disclosed to it | Refused |
| A bidder creates a bid contract without an invitation | Refused, because the authorities must sign it |
| The bid comes before bidding opens, or once it closes | Refused |
| A quote is not valid, or the allocations do not cover every quote | Refused |
| The bidder raises a quote within what it locked | Only the quotes change |
| The bidder raises a quote beyond what it locked | Refused, unless it replaces the allocation. The former allocation is then released |
| The registry leaves the new allocation pending | The change aborts, and the bid stays as it was |
| The bidder withdraws its bid while bidding is open | Its allocations are released |
| The bidder withdraws its bid once bidding closes | Refused |
| The bidder withdraws an allocation at the registry, before the settlement deadline | The registry refuses |

## Close

| Case | Expected result |
|---|---|
| Some bids win and others lose | Each winner receives its part of the lot and pays its price. The rest of what each bidder locked is released |
| Each pricing rule, in a forward and in a reverse auction | The payments follow the rule |
| No bid, or bids for part of the lot | What is not sold returns to the principal |
| The close comes before bidding closes, or from the settlement deadline | Refused |
| A party other than the authorities submits it, or only one of two authorities does | Refused |
| The list has a bid twice, or a bid of another auction | The close aborts |
| Two bids share an account | Both are ignored and stay active. The other bids settle |
| Every bid is ignored | The lot returns to the principal |
| A context is missing, or comes from another registry | The close aborts |
| The backend prepares the close while bidding is open, and a bid then changes | The close aborts. It succeeds when the backend prepares it again |

## Cancellation and expiry

| Case | Expected result |
|---|---|
| The authorities cancel the auction and each bid before the settlement deadline | Every allocation is released |
| Another party cancels, or the authorities do so from the settlement deadline | Refused |
| Nobody closes the auction | From the settlement deadline, the auction and the bids can be archived. After it, each party can withdraw its allocations |
| A party archives the auction or a bid as expired before the settlement deadline | Refused |

## Who sees what

| Party | Must not see |
|---|---|
| A bidder | The auction contract, the other invitations and the other bids |
| The principal | The bids, while bidding is open |
| An extra observer, such as an auditor | The proposal, the invitations, and the bids while bidding is open |

## Attacks that the templates do not stop

| Attack | Effect |
|---|---|
| The authorities leave the best bid out of the close | The next bid wins |
| The authorities pass no bid | Nothing is sold, and the bids stay active |
| The authorities choose the order of two equal bids that cannot share the lot evenly | The first one gets the amount that is left |
| A bidder passes an allocation with code of its own, which claims to be of the right registry | The bid is accepted. Every close with that bid aborts, and a close without it succeeds |

## Cases that need several participant nodes

| Case | Expected result |
|---|---|
| The node of a losing bidder is offline at the close | The close fails. It succeeds without that bid |
| The node of the principal is offline at the close | The close fails |
| A bidder passes an allocation whose package the node of an authority did not vet | The bid is rejected |
| The node of an extra observer did not vet the packages of the close | The close fails |
| The principal reads the transaction of the close | It contains every bid of the close |

[Who confirms and who sees a transaction](../background/confirmation.md) explains the rules behind these results.
