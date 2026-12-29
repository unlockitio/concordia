<!-- SPDX-License-Identifier: Apache-2.0 -->

# Sealed single-lot auction

A sealed-bid auction of one lot that settles every exchange at the close

The principal sells or buys one lot. Each invited bidder places its quotes with its allocations while bidding is open, and no bidder can read another bidder's bid. After `biddingClosesAt`, the authorities present every bid to `SealedAuction_Close`. In one transaction it awards the lot, closes the bids, settles the exchanges and cancels the allocations that no exchange uses.

Every party creates all its allocations before the close, and the close creates none. Each party makes two open allocations for `auctionInfo.settlement`: one of what it sends, which reserves the most it can send, and a receipt of what it receives, which reserves nothing. Under one admin and one account, one allocation does both. An open allocation has no transfer legs: the close adds the legs, and the registry returns what they do not use. Because the close creates no allocation, a registry that takes several steps to create one, for example when an account's provider approves it, does not abort the close.

## Pricing rules

`auctionInfo.mechanism` names the rule, from `capPricingRules` (`Cap.Auctions.Utils.Sealed`):

| Mechanism | What a winner pays |
| --- | --- |
| `cap-auctions/single-lot/pay-as-bid` | The price of each of its awarded quotes. |
| `cap-auctions/single-lot/uniform-price` | The price of the worst awarded quote: the lowest in a forward auction, the highest in a reverse auction. |
| `cap-auctions/single-lot/vickrey` | What the other bids lose because it wins: their awards without it, minus their awards with it, with unawarded supply counted at the reserve price. |

The lot goes to the best quotes first. Every quote is at or above the reserve price in a forward auction, and at or below it in a reverse auction.

## Contracts

The templates are those of the library, in `cap-auctions/sealed` (`cap-auctions-sealed-templates`).

| Template | Signatories | Choices |
| --- | --- | --- |
| `SealedAuctionProposal` | authorities | `SealedAuctionProposal_AllocateAndAccept`, `SealedAuctionProposal_Accept` and `SealedAuctionProposal_Reject` by the principal, and `SealedAuctionProposal_Withdraw` by the authorities |
| `SealedAuction` | authorities, principal | `SealedAuction_Close` and `SealedAuction_Cancel` by the authorities, and `SealedAuction_Expire` by the principal or the authorities. It implements the `Auction` interface |
| `SealedBidProposal` | authorities | `SealedBidProposal_AllocateAndAccept` and `SealedBidProposal_Accept` by the bidder, and `SealedBidProposal_Withdraw` by the authorities |
| `SealedBid` | authorities, bidder | `SealedBid_AllocateAndSetQuotes`, `SealedBid_SetQuotes`, `SealedBid_SetAllocations` and `SealedBid_Withdraw` by the bidder, `SealedBid_Cancel` by the authorities, and `SealedBid_Expire` by any party. It implements the `Bid` interface, whose choice `Bid_Close` the authorities exercise in the close |

- **The authorities** are `auctionInfo.resolverId.authorities`. They propose the auction, invite the bidders and close it. They are also the executors of `auctionInfo.settlement`.
- **The auction proposal** carries the terms and the schedule. The principal accepts it until bidding closes, with its accounts and its open allocations (`mkPrincipalSendAndReceiptAllocationSpecifications`). `SealedAuctionProposal_AllocateAndAccept` creates the allocations in the same transaction, and `SealedAuctionProposal_Accept` takes allocations that exist already. They must pass `validPrincipalSendAndReceiptAllocations`. The principal is the owner of `principalAccounts`, and `SealedAuction` has no separate field for it.
- **The bid proposal** invites one bidder. Accepting the auction proposal creates one for each party in `invited`, and no bidder sees who else is invited. The bidder gets a `SealedBid` in one of two ways. `SealedBidProposal_AllocateAndAccept` creates the bidder's open allocations (`mkBidSendAndReceiptAllocationSpecifications`) and the bid in one transaction. `SealedBidProposal_Accept` takes allocations that the bidder created before. Until the close, only the bidder and the authorities see it.
- **Every change to a bid runs `validSealedBid`.** It runs when the bidder places the bid or accepts the proposal, or changes its quotes or allocations. A bid without its receipt is refused. The close does not run it again. It checks that the bids are distinct, belong to the auction and are signed by the authorities (`fetchBids`), and then runs `ignoreConflictingBids`.
- **The close ignores conflicting bids.** A bid that uses one of the principal's accounts, or shares an account with another bid, is ignored. The authorities can cancel it with `SealedBid_Cancel`, which releases its allocations. Otherwise they stay locked until the settlement deadline, and `SealedBid_Expire` archives the bid from then on.
- **The close settles or aborts.** `defaultCloseSealedAuction` archives every kept bid with `Bid_Close`, settles one batch per admin with the allocations made before the close, and cancels the allocations that no exchange uses, the receipts of the losing bids included. The authorities pass a settle context for each admin and a cancel context for each allocation that no exchange uses ([considerations.md](../../../docs/archive/cap-auctions/considerations.md#choice-contexts-are-fetched-before-the-legs-exist)).

## What a bidder does

1. **Bid in one transaction.** Exercise `SealedBidProposal_AllocateAndAccept` while bidding is open, with your accounts, your quotes, the holdings that fund the bid, and the allocation factory and context of each registry. The choice creates two open allocations and the bid:
   - an allocation of what you send, committed, which reserves what your quotes can need: the price times the amount of every quote in a forward auction
   - a receipt of what you receive, which reserves nothing

   An external party signs once. Submit the contracts that the registries disclose with the command.
2. **Or allocate first, then bid.** If a registry leaves an allocation pending, for example for the approval of an account's provider, `SealedBidProposal_AllocateAndAccept` aborts. Create the allocations of `mkBidSendAndReceiptAllocationSpecifications` yourself, wait until they exist, and exercise `SealedBidProposal_Accept` with them.
3. **Change the bid while bidding is open.**
   - `SealedBid_SetQuotes` replaces the quotes within what your allocation reserves.
   - `SealedBid_AllocateAndSetQuotes` replaces the quotes and the allocation that funds them in one transaction. It cancels the former allocation and uses the holdings that this releases. Pass more holdings only if the new quotes need more.
   - `SealedBid_SetAllocations` replaces the allocations with ones that you created before, and cancels the ones it replaces. Use it before `SealedBid_SetQuotes` if a registry leaves the new allocation pending.
   - `SealedBid_Withdraw` archives the bid and cancels its allocations. To bid again, you need a new bid proposal from the authorities.

You submit nothing for the close, but your participant node must be online to confirm it, whether you win or lose. If you win, the close settles your allocations. If you lose, the close cancels them, which returns what they reserved.

## Limits

- **If the authorities never close or cancel the auction, the allocations stay locked until `settleBefore`.** After it, the principal and the bidders withdraw their allocations, and `SealedAuction_Expire` and `SealedBid_Expire` archive the contracts. No party can end the auction earlier without the authorities. An app should set `settleBefore` soon after `biddingClosesAt`, and leave the authorities enough time to submit the close again if it fails.
- **The principal and every bidder in the close must confirm it.** One of them that is offline or refuses blocks it, even a bidder that lost. The close then fails, and the error lists the parties that did not answer, in `unresponsiveParties`.
  - If it is a bidder, the authorities can exercise `SealedAuction_Close` again without its bid. This can change the winners and the price.
  - If it is the principal, the authorities cannot close. They can release each bidder with `SealedBid_Cancel`.
  - [Limits of a sealed-bid auction](../../../docs/cap-auctions/overview.md#5-limits-of-a-sealed-bid-auction) explains why.
- **Cancelling an auction takes several choices.** The authorities exercise `SealedAuction_Cancel`, `SealedBid_Cancel` on each bid and `SealedBidProposal_Withdraw` on each bid proposal. They can submit them in one transaction. The principal sees only the first, so it does not see the bids of a cancelled auction.
- **Each party allocates its receipt before it knows whether it wins.** A losing bid's receipt reserves nothing, and the close cancels it.
- **The authorities see every bid, and the principal sees the bids at the close.** It sees them before it confirms the close, because it signs the auction. The bids stay sealed from the other bidders.
- **The authorities choose the bids that the close receives.** If they leave out a bid, the close does not detect it, and that bid cannot win. The order in which they pass the bids decides who gets a leftover amount step when quotes at the same price lose the same amount to rounding.

## Packages

```
examples/auctions/sealed-single-lot/
├── README.md
├── diagrams/sealed-bid.svg
└── demo/             cap-example-auctions-sealed-single-lot-demo
    └── daml/Cap/Examples/Auctions/SealedSingleLot/
        ├── Demo.daml
        ├── AllocateAndAccept.daml
        └── AllocateAndSetQuotes.daml
```

The demo uses the registries and parties of `Cap.Auctions.Tests.Env`, and one module for each actor: `Cap.Auctions.Testing.Backend.Sealed.Principal` and `Cap.Auctions.Testing.Backend.Sealed.Bidder` make the allocations and prepare the acceptances and the bids, and `Cap.Auctions.Testing.Backend.Sealed.Operator` requests the contexts of the close from the registries. LOT and USD are two test-token registries with different admins, and every party starts with 100 LOT and 1000 USD. Run it with:

```bash
dpm build --all
dpm test --package-root examples/auctions/sealed-single-lot/demo
```

`sealedSingleLotUniformPrice` sells 10 LOT at a reserve price of 5 USD under the uniform-price rule. The operator is the only authority. Alice quotes 6 at 8, Bob 6 at 7 and Carol 3 at 5.5. Alice is awarded 6 and Bob the 4 that remain, and both pay 7, the price of the worst awarded quote: 42 and 28 USD. Carol is not awarded, and the close cancels her allocations.

`AllocateAndAccept.daml` tests `SealedBidProposal_AllocateAndAccept`: a bid that the close settles, a registry that leaves an allocation pending, and the bids that the choice refuses. `AllocateAndSetQuotes.daml` tests `SealedBid_AllocateAndSetQuotes`. A raise uses the released funds and settles at the close, and other changes need no more holdings. The tests also cover one allocation that both sends and receives, a pending allocation, and the changes that the choice refuses.

## Sequence

![A sealed-bid auction: setup, bidding and the close, with the library helpers that the steps call](diagrams/sealed-bid.svg)

The close runs in one transaction: if a batch fails, no exchange settles. The registry returns to each bidder what its exchange does not use: 6 USD to Alice, 14 USD to Bob and Carol's 16.5 USD.
