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
| `Bid` | Fetches, clears and closes the bids at the close. Can also ignore the bids that are not valid, for example two bids that share an account | [Bid](bid.md) |
| `Clearing` | Decides how much of the lot each quote gets and what each winner pays | Not written yet |
| `Clock` | Computes the price of a clock auction at a given time | Not written yet |
| `Terms` | Checks the terms and the schedule of an auction, and quotes against the terms | [Below](#capauctionsutilscommonterms) |
| `Choices` | Checks who exercises a choice of a proposal or a bid, and when | [Below](#capauctionsutilscommonchoices) |
| `Exchanges` | Builds the exchange between the principal and a winner | [Below](#capauctionsutilscommonexchanges) |
| `Allocations` | Checks that a party made the allocations that the format needs | [Below](#capauctionsutilscommonallocations) |

The full names of the format modules start with `Cap.Auctions.Utils.`, and those of the common modules with `Cap.Auctions.Utils.Common.`.

## How the helpers work together

The steps below are the ones that the contracts run. They leave out what happens before each transaction, such as a wallet that creates an allocation or a backend that requests a context from a registry.

### A sealed-bid auction

A principal sells 10 LOT for USD, at 5 USD or more for each. Alice quotes 6 USD for 4 LOT, and Carol quotes 5 USD for 10 LOT.

1. **The authorities propose the auction.** `Terms` checks its terms and schedule.
2. **The principal accepts.** `Choices` checks that the principal can accept and owns the accounts. `Allocations` checks that it locked the 10 LOT.
3. **Alice and Carol bid.** `Terms` checks their quotes. `Allocations` checks that each one locked enough USD for its quotes.
4. **The authorities close the auction.** `Bid` fetches the two bids. `Clearing` gives 4 LOT to Alice and the remaining 6 to Carol. `Exchanges` builds one exchange for each of them. If each winner pays its own price, Alice pays 24 USD and Carol pays 30 USD.
5. **The same choice settles both exchanges,** with the helpers of cap-exchange.

### A Dutch auction

The principal accepts a proposal, as in a sealed-bid auction. The bidders do not: there is no bid proposal, no bid contract and no close. A bidder bids with a choice of the auction contract, and the bid settles in the same transaction.

A principal sells 10 LOT for Canton Coin (CC). The price starts at 10 CC for each LOT and falls by 1 CC every hour, down to 5 CC. Alice buys 3 LOT after one hour, and Bob buys the rest after two.

1. **The authorities propose the auction.** `Terms` checks its terms and schedule. `Clock` checks that the price reaches 5 CC before bidding closes.
2. **The principal accepts.** `Choices` checks that the principal can accept and owns the accounts. `Allocations` checks that it locked the 10 LOT.
3. **Alice bids for 3 LOT.** The choice runs these steps:
   1. `Clock` computes the price at that time: 9 CC.
   2. `Terms` checks the amount. `Dutch` checks that no more than what remains is sold.
   3. `Exchanges` builds the exchange: 3 LOT for 27 CC.
   4. `Dutch` transfers the 27 CC from Alice to the principal.
   5. The helpers of cap-exchange settle the 3 LOT, and the other 7 stay locked for the next bid.
   6. The choice creates the auction contract again, with 7 LOT.
4. **Bob bids for the 7 LOT that remain,** at 8 CC each. The same steps run, but no auction contract is created, because nothing remains.

If part of the lot is not sold when bidding closes, a choice of the auction, such as `DutchAuction_Expire`, returns it to the principal.

## cap-auctions-auction-v1

### Cap.Auctions.AuctionV1

The types that describe an auction, and the interfaces of the auction and of its proposal.

- **`AuctionInfo`** says which auction a contract belongs to: the resolver that runs it, the name of its pricing rule and its Token Standard settlement info.
- **`AuctionTerms`** holds what the principal sells or buys: the direction, the lot, the payment instrument, the supply, the amount step and the reserve price.
- **`AuctionSchedule`** holds when bidding opens and closes, and the settlement deadline.
- **`PriceClock`** holds the start price of a clock auction, how much the price moves and how often.
- **`Auction`** is the interface of the auction contract. It has a view and no choices.
- **`AuctionProposal`** is the interface of the contract that starts the auction. The principal accepts or rejects it, and the authorities can withdraw it.

## cap-auctions-bid-v1

### Cap.Auctions.BidV1

The bidders' side of an auction that has a close. A Dutch auction uses only `Quote`, because its bid is a choice of the auction and not a contract.

- **`Quote`** is a price and an amount of the lot.
- **`BidProposal`** is the interface of the contract that a bidder accepts to create its bid.
- **`Bid`** is the interface of the bid. Its choices change the allocations or the quotes, withdraw the bid, close it, or archive it after the settlement deadline. A bid template can also work without this interface ([Bid](bid.md#a-template-without-the-bid-interface)).

## cap-auctions-utils

The checks in these modules return a list of messages, one per problem (`Unmet` of cap-core). An empty list means that the check passes.

### Cap.Auctions.Utils.Sealed

For an auction whose bids are contracts that one choice closes. It supports forward and reverse auctions, and the three pricing rules of `Clearing`.

- **The proposal.** `mkPrincipalSendAndReceiptAllocationSpecifications` describes the allocations that the principal's wallet creates. `validSealedAuctionProposal` and `validPrincipalSendAndReceiptAllocations` check the proposal and those allocations.
- **The bid.** `mkBidSendAndReceiptAllocationSpecifications` describes the allocations of a bidder. `validSealedBid` checks the quotes and the allocations together. A bid runs it when it is created, and each time its quotes or allocations change.
- **The close.** `defaultCloseSealedAuction` fetches the bids, picks the winners, settles every exchange and cancels the allocations that no exchange uses.

### Cap.Auctions.Utils.Dutch

For an auction where each bid settles at once, at the price of the moment. It supports forward auctions only, and each bidder pays the price at which it bids. The principal's allocation of the lot stays open between bids, and each bid takes a part of it.

- **The proposal.** `validDutchAuctionProposal` also checks that the price reaches the reserve price before bidding closes. `validateAcceptedBeforeBiddingOpens` checks that the principal accepts before the clock starts.
- **The bid.** `validDutchBid` checks the amount against what remains of the lot. `payBid` transfers the payment to the principal. `settleDutchLot` settles the lot and returns the principal's allocations for the next bid, or `None` when the lot is sold. The module also exports the helpers of cap-exchange that `settleDutchLot` uses, for an app that settles the lot in another way.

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
- `biddingWindow` and `windowBefore` turn the schedule into time windows, for the time checks of cap-core.

### Cap.Auctions.Utils.Common.Choices

Has one check for each choice of the interfaces `AuctionProposal`, `BidProposal` and `Bid`, named after the choice: `validBidWithdraw` is for `Bid_Withdraw`. Each one checks what the choice requires in every format, such as who can exercise it and whether bidding is open. A choice calls its check first, and then those of its format.

### Cap.Auctions.Utils.Common.Exchanges

`mkAuctionExchange` turns the result for one winner into an `Exchange` of cap-exchange. The principal is the maker and the winner is the taker. `principalSends`, `principalReceives`, `bidSends` and `bidReceives` say what each party sends and receives. For the instrument that a party sends, they also give the most that it can send, which is what its allocation must lock.

### Cap.Auctions.Utils.Common.Allocations

`validateAllocationsMatchSpecifications` compares the allocations that a party submits with the specifications that the format built for it. A choice runs it when the party submits the allocations. Without this check, an allocation that locks too little would only fail at the close, and it would abort the settlement of every winner.

## cap-auctions-testing

### Cap.Auctions.Testing.Env

The ledger that auction tests run on. `setupAuctionEnv` creates a test registry for LOT, one for USD and one for Amulet, and the parties with their holdings. It also gives the terms and the schedule of a forward auction. A test changes the auction one field at a time.

### Cap.Auctions.Testing.Backend.Sealed

What the operator's backend does before the close. `requestSealedCloseContexts` picks the winners with the functions that the close uses, and requests from the registries the contexts to settle and to cancel. It takes the bids in the order in which the close takes them.

### Cap.Auctions.Testing.Backend.Dutch

What the backend does before a bid. `requestDutchBidContexts` requests the contexts to transfer the payment and to settle the lot.

## Tests

The unit tests (`cap-auctions/tests/unit`) test the checks, the clearing and the clocks without a ledger. The ledger tests (`cap-auctions/tests/ledger`) run auctions with the templates of `cap-auctions/test-templates`, on the test environment. They do not depend on an example.

| Test module | Test template | Covers |
|---|---|---|
| `Sealed` | `TestSealedAuctionProposal`, `TestSealedBid`, `TestSealedAuction` | Changing and withdrawing a bid, the check of its allocations, and the close |
| | `TestPlainBid`, `TestPlainAuction` | The close with bids that do not implement `Bid`, and with bids passed as contract ids of `Bid` |
| `Dutch` | `TestDutchAuctionProposal`, `TestDutchAuction` | Bids that take parts of the lot, the check of the bidder's allocation and payment, and the return of the unsold lot |
