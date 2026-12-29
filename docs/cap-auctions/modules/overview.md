<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-auctions modules

What each module of cap-auctions is for, and when a template uses it

A **module** is one Daml source file. The templates of an auction call the helpers in the modules of `cap-auctions-utils`. These modules are of two kinds.

**Format modules.** A **format** is one way to run an auction, such as sealed bids. A template imports the module of its format, which has the helpers of that format and exports again those it needs from the common modules.

| Module | The auction | Page |
|---|---|---|
| `Sealed` | Bidders submit bids while bidding is open. One choice then picks the winners and settles with all of them | Not written yet |
| `Dutch` | The price falls over time. Each bid buys at the current price and settles at once | Not written yet |

**Common modules.** Each one covers one task. An app imports them directly to write a format that the library does not have.

| Module | What it does | Page |
|---|---|---|
| `Bid` | Fetches and closes the bids at the close. Can also ignore bids that share an account with each other or with the principal | [Bid](bid.md) |
| `Clearing` | Decides how much of the lot each quote gets and what each winner pays | Not written yet |
| `Clock` | Computes the price of a clock auction at a given time | Not written yet |
| `Terms` | Checks the terms and the schedule of an auction, and quotes against the terms | [Below](#capauctionsutilscommonterms) |
| `Exchanges` | Builds the exchange between the principal and a winner | [Below](#capauctionsutilscommonexchanges) |
| `Allocations` | Checks that a party made the allocations that the format needs | [Below](#capauctionsutilscommonallocations) |

The full names of the format modules start with `Cap.Auctions.Utils.`, and those of the common modules with `Cap.Auctions.Utils.Common.`.

## How the helpers work together

The steps below are the ones that the contracts run. They leave out what happens before each transaction, such as a wallet that creates an allocation or a backend that requests a context from a registry.

### A sealed-bid auction

A principal sells 10 LOT for USD, at 5 USD or more for each. Alice quotes 6 USD for 4 LOT, and Carol quotes 5 USD for 10 LOT.

1. **The authorities propose the auction.** `Terms` checks its terms and schedule.
2. **The principal accepts.** The choice checks that the principal owns the accounts and that bidding has not closed. `Allocations` checks that it locked the 10 LOT.
3. **Alice and Carol bid.** `Terms` checks their quotes. `Allocations` checks that each one locked enough USD for its quotes.
4. **The authorities close the auction.** `Bid` fetches the two bids. `Clearing` gives 4 LOT to Alice and the remaining 6 to Carol. `Exchanges` builds one exchange for each of them. If each winner pays its own price, Alice pays 24 USD and Carol pays 30 USD.
5. **The same choice settles both exchanges,** with the helpers of cap-exchange.

### A Dutch auction

The principal accepts a proposal, as in a sealed-bid auction. There is no bid proposal, no bid contract and no close. A bidder bids with a choice of the auction contract, and the bid settles in the same transaction.

A principal sells 10 LOT for Canton Coin (CC). The price starts at 10 CC for each LOT and falls by 1 CC every hour, down to 5 CC. Alice buys 3 LOT after one hour, and Bob buys the rest after two.

1. **The authorities propose the auction.** `Terms` checks its terms and schedule. `Clock` checks that the price reaches 5 CC before bidding closes.
2. **The principal accepts.** The choice checks that the principal owns the accounts and that bidding has not opened. `Allocations` checks that it locked the 10 LOT.
3. **Alice bids for 3 LOT.** The choice runs these steps:
   1. `Clock` computes the price at the time when Alice requested the context of her payment: 9 CC.
   2. `Terms` checks the amount. `Dutch` checks that no more than what remains is sold.
   3. `Exchanges` builds the exchange: 3 LOT for 27 CC.
   4. `Dutch` transfers the 27 CC from Alice to the principal.
   5. The helpers of cap-exchange settle the 3 LOT, and the other 7 stay locked for the next bid.
   6. The choice creates the auction contract again, with 7 LOT.
4. **Bob bids for the 7 LOT that remain,** at 8 CC each. The same steps run, but no auction contract is created, because nothing remains.

If part of the lot is not sold when bidding closes, a choice of the auction, such as `DutchAuction_Expire`, returns it to the principal.

## cap-auctions-auction-v1

### Cap.Auctions.AuctionV1

The types that describe an auction, and the interface of the auction.

- **`AuctionInfo`** says which auction a contract belongs to: the resolver that runs it, the name of its pricing rule and its Token Standard settlement info.
- **`AuctionTerms`** holds what the principal sells or buys: the direction, the lot, the payment instrument, the supply, the amount step and the reserve price.
- **`AuctionSchedule`** holds when bidding opens and closes, and the settlement deadline.
- **`PriceClock`** holds the start price of a clock auction, how much the price moves and how often.
- **`Auction`** is the interface of the auction contract. It has a view and no choices. How the principal accepts an auction is up to the templates of the format.

## cap-auctions-bid-v1

### Cap.Auctions.BidV1

The bidders' side of an auction that has a close. A Dutch auction uses only `Quote`, because its bid is a choice of the auction and not a contract.

- **`Quote`** is a price and an amount of the lot.
- **`Bid`** is the interface of the bid. Its view gives the bidder's accounts, quotes and allocations, and its only choice, `Bid_Close`, archives the bid at the close. How a bidder places, changes or withdraws a bid is up to the templates of the format. A bid template can also work without this interface ([Bid](bid.md#a-template-without-the-bid-interface)).

## cap-auctions-utils

The checks in these modules return a list of messages, one per problem (`Unmet` of cap-core). An empty list means that the check passes.

### Cap.Auctions.Utils.Sealed

For an auction whose bids are contracts that one choice closes. It supports forward and reverse auctions, and the three pricing rules of `Clearing`.

- **The proposal.** `mkPrincipalSendAndReceiptAllocationSpecifications` describes the allocations that the principal's wallet creates. `validSealedAuctionProposal` and `validPrincipalSendAndReceiptAllocations` check the proposal and those allocations.
- **The bid.** `mkBidSendAndReceiptAllocationSpecifications` describes the allocations of a bidder. `validSealedBid` checks the quotes and the allocations together. A bid runs it when it is created, and each time its quotes or allocations change.
- **Allocating in a choice.** `allocateSendAndReceiptAndExpectCompleted` creates the allocations of the principal or of a bidder inside the choice with which it accepts. It aborts if a registry leaves an allocation pending.
- **The close.** `defaultCloseSealedAuction` fetches the bids, picks the winners, settles every exchange and cancels the allocations that no exchange uses. It picks the winners with `clearSealedBids`. The backend that prepares the close calls the same function, because it requests the contexts of the exchanges before the close.

### Cap.Auctions.Utils.Dutch

For an auction where each bid settles at once, at the price of the clock. It supports forward auctions only, and each bidder pays the price at which it bids. The principal's allocation of the lot stays open between bids, and each bid takes a part of it.

- **The proposal.** `validDutchAuctionProposal` also checks that the price reaches the reserve price before bidding closes. `validPrincipalSendAllocation` checks the principal's allocation of the lot.
- **The bid.** `validDutchBid` checks the amount against what remains of the lot. `payBid` transfers the payment to the principal. `settleDutchLot` settles the lot and returns the principal's allocation for the next bid, or `None` when the lot is sold. It settles the batch of `mkDutchLotSettleBatch`: the transfer leg of the lot and the finalized allocations. The backend calls the same function to request the context of the lot. The module also exports the helpers of cap-exchange that `settleDutchLot` uses, for an app that settles the lot in another way.

This format has no function for the whole bid, as `defaultCloseSealedAuction` is for the sealed close. The bid choice of the template calls these helpers in turn, then creates the auction again with what remains of the lot. Only the template can create its own contract.

### Cap.Auctions.Utils.Common.Bid

Works with the bids that the close receives. The class `IsBid` says how the close reads and closes a bid, so that any bid template can use it. [Bid](bid.md) describes each function and the decisions.

### Cap.Auctions.Utils.Common.Clearing

Decides the outcome of an auction from the quotes. `clearQuotes` gives the lot to the best prices first, applies a pricing rule and returns one exchange for each winner. The pricing rules are `payAsBid`, `uniformPrice` and `vickrey`. `capPricingRules` finds a rule by the name that `AuctionInfo` holds.

### Cap.Auctions.Utils.Common.Clock

Computes the price of a clock auction from the time (`dutchClockPrice`, `englishClockPrice`), and checks that a clock is valid. The `Dutch` module uses the Dutch clock. No format module uses the English clock yet.

### Cap.Auctions.Utils.Common.Terms

Checks the values that every other module relies on.

- `validAuctionInfo`, `validAuctionTerms` and `validAuctionSchedule` check a new auction. For example, the supply must be a multiple of the amount step, and the settlement deadline must be after bidding closes.
- `validQuotes` checks the quotes of a bid: each amount fits the supply and the amount step, and each price is within the reserve price. `validateLotAmount` checks one amount.
- `requireBiddingOpen` aborts unless bidding is open. It does not call `getTime`.

### Cap.Auctions.Utils.Common.Exchanges

`mkAuctionExchange` turns the result for one winner into an `Exchange` of cap-exchange. The principal is the maker and the winner is the taker. `principalSends`, `principalReceives`, `bidSends` and `bidReceives` say what each party sends and receives. For the instrument that a party sends, they also give the most that it can send, which is what its allocation must lock.

### Cap.Auctions.Utils.Common.Allocations

`validateAllocationsMatchSpecifications` compares the allocations that a party submits with the specifications that the format built for it. A choice runs it when the party submits the allocations. Without this check, an allocation that locks too little would only fail at the close, and it would abort the settlement of every winner.

## cap-auctions-sealed-templates

The templates of a sealed-bid auction of one lot.

- **`SealedAuctionProposal`** (`Cap.Auctions.Sealed.AuctionProposal`). The authorities propose the auction to the principal. Accepting creates the auction and one bid proposal for each invited bidder.
- **`SealedBidProposal`** (`Cap.Auctions.Sealed.BidProposal`). The invitation of one bidder. Accepting it archives the invitation and creates the bid, so each invitation gives one bid.
- **`SealedBid`** (`Cap.Auctions.Sealed.Bid`). The bid. Only the bidder and the authorities are stakeholders of it. While bidding is open, the bidder can change its quotes (`SealedBid_SetQuotes`), its allocations (`SealedBid_SetAllocations`) or both in one transaction (`SealedBid_AllocateAndSetQuotes`), or withdraw the bid (`SealedBid_Withdraw`).
- **`SealedAuction`** (`Cap.Auctions.Sealed.Auction`). `SealedAuction_Close` picks the winners and settles. Its result lists the bids that it counted. `extraObservers` names parties that see the auction and its close, such as an auditor.

If the authorities call off the auction, they cancel it with `SealedAuction_Cancel` and each bid with `SealedBid_Cancel`. Both release the allocations at once. If the authorities do nothing, the allocations stay locked until the settlement deadline, `settleBefore`. After it, each party withdraws its own allocations, and `SealedAuction_Expire` and `SealedBid_Expire` archive the contracts.

The principal and the bidders each have two choices to accept. `SealedAuctionProposal_AllocateAndAccept` and `SealedBidProposal_AllocateAndAccept` create the allocations and accept in one transaction, so that the party signs once. `SealedAuctionProposal_Accept` and `SealedBidProposal_Accept` take allocations that exist already. They also work with a registry that needs several steps to create one.

## cap-auctions-dutch-templates

The templates of a Dutch auction of one lot.

- **`DutchAuctionProposal`** (`Cap.Auctions.Dutch.AuctionProposal`). The authorities propose the auction and its clock. The principal accepts before bidding opens, with `DutchAuctionProposal_AllocateAndAccept` or `DutchAuctionProposal_Accept`.
- **`DutchAuction`** (`Cap.Auctions.Dutch.Auction`). `DutchAuction_Bid` buys an amount of the lot. `extraObservers` names parties that see the auction and each bid. `DutchAuction_Expire` returns what is not sold after bidding closes. From the settlement deadline, it only archives the auction, and the principal withdraws its allocation itself.

The price of a bid is the clock price at `paymentTransferContext.requestedAt`, the time at which the bidder requested the context of its payment. The bidder then signs a known price, and the choice does not call `getTime`, which would limit the time that the bidder has to sign. A bid submitted later still pays that price, and a `requestedAt` after the ledger time fails.

## cap-auctions-testing

Each module below, except the first, models the backend or the app of one actor, for the templates of the sealed and Dutch auctions. A `prepare…` function returns the argument of a choice and the disclosures to submit with it. A function that returns only the argument makes the allocations first, with the wallet of the party, and its choice needs no disclosure.

### Cap.Auctions.Testing.Backend

`requestSendAndReceiptAllocateContexts` requests the contexts to allocate what a party of a sealed auction sends and its receipt. The backends of the principal and of the bidder call it.

### Cap.Auctions.Testing.Backend.Sealed.Principal

What the app of the principal does before it accepts a `SealedAuctionProposal`:

- **`prepareSealedAuctionAccept`** makes the allocations first, for `SealedAuctionProposal_Accept`.
- **`prepareSealedAuctionAllocateAndAccept`** lists the holdings of what the principal sends and requests the contexts to allocate, for `SealedAuctionProposal_AllocateAndAccept`.

### Cap.Auctions.Testing.Backend.Sealed.Bidder

What the app of a bidder does before it bids or changes its bid:

- **`prepareSealedBidAccept`** makes the allocations first, for `SealedBidProposal_Accept`.
- **`prepareSealedBidAllocateAndAccept`** lists the holdings of what the bid sends and requests the contexts to allocate, for `SealedBidProposal_AllocateAndAccept`.
- **`prepareSealedBidAllocateAndSetQuotes`** requests the context to cancel the allocation of what the bid sends, and the context of the new one, for `SealedBid_AllocateAndSetQuotes`.

### Cap.Auctions.Testing.Backend.Sealed.Operator

What the operator's backend does before the close of a `SealedAuction`. `prepareSealedClose` finds the bids of the auction and picks the winners with the function that the close uses (`clearSealedBids`). It then requests from the registries the contexts to settle and to cancel, for `SealedAuction_Close`.

For an app with its own auction template, the backend takes the same steps and fills in the choice of that template. `clearSealedBids` accepts any bid with an `IsBid` instance.

### Cap.Auctions.Testing.Backend.Dutch.Principal

What the app of the principal does before it accepts a `DutchAuctionProposal`:

- **`prepareDutchAuctionAccept`** allocates the lot first, for `DutchAuctionProposal_Accept`.
- **`prepareDutchAuctionAllocateAndAccept`** lists the holdings of the lot and requests the context to allocate it, for `DutchAuctionProposal_AllocateAndAccept`.

### Cap.Auctions.Testing.Backend.Dutch.Operator

What the operator's backend does before a bid on a `DutchAuction`. `requestDutchLotSettleBatchContext` requests from the registry the context to settle the lot, for the amount and the receipt of the bidder. The receipt states the account that receives the lot. It also discloses the auction and the principal's allocation, which the bidder does not see.

### Cap.Auctions.Testing.Backend.Dutch.Bidder

What the app of the bidder does next. `prepareDutchBid` computes the price of the clock, lists the bidder's holdings and requests the context to transfer the payment. It takes the auction and the context of the lot from the operator's backend, and returns the argument of `DutchAuction_Bid` and the disclosures.

## Tests

The unit tests (`cap-auctions/tests/unit`) test the checks, the clearing and the clocks without a ledger. The ledger tests (`cap-auctions/tests/ledger`) run auctions on the ledger that `setupAuctionEnv` sets up, with the templates of `cap-auctions/sealed` and `cap-auctions/dutch`, and those of `cap-auctions/test-templates` for bids without the `Bid` interface. They do not depend on an example.

| Test module | Template | Covers |
|---|---|---|
| `Sealed` | `SealedAuctionProposal`, `SealedBidProposal`, `SealedBid`, `SealedAuction` | Accepting, rejecting and withdrawing the proposals, changing, withdrawing, cancelling and expiring a bid, the check of its allocations, the close, in a forward and in a reverse auction, and cancelling and expiring the auction |
| | `TestPlainBid`, `TestPlainAuction` | The close with bids that do not implement `Bid`, and with bids passed as contract ids of `Bid` |
| `Dutch` | `DutchAuctionProposal`, `DutchAuction` | Accepting, rejecting and withdrawing the proposal, bids that take parts of the lot, the time that fixes the price, the check of the bidder's receipt and payment, the return of the unsold lot, and the expiry after the principal withdrew its allocation |

### Cap.Auctions.Tests.Env

The ledger that the auction tests and the demos of the auction examples run on. `setupAuctionEnv` creates a test registry for LOT, one for USD and one for Amulet, and the parties with their holdings. It also gives the terms and the schedule of a forward auction. A test changes the auction one field at a time.
