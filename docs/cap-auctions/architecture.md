<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-auctions architecture

The packages of cap-auctions, and why the helpers are separate from the templates

In an auction, a principal sells a lot, and bidders compete to buy it. For example, a principal sells 10 LOT for USD. Alice offers 6 USD each for 4 LOT, and Carol offers 5 USD each for 10 LOT.

On the ledger, this auction is a set of contracts: a proposal to the principal, the auction, an invitation for each bidder and the bids. **Templates** define what these contracts hold and what each party can do with them. The **helpers** are functions that the templates call, for example to check that Alice reserved enough USD, or to decide that she gets 4 LOT and Carol gets 6.

## The packages

| Package | What it holds | Depends on |
| --- | --- | --- |
| `cap-auctions-auction-v1`, `cap-auctions-bid-v1` | The types that describe an auction and a bid, and an interface for each. With the interfaces, a wallet can show an auction or a bid without knowing its template | None of the packages below |
| `cap-auctions-utils` | The helpers | The interfaces |
| `cap-auctions-sealed-templates` | The templates of a sealed-bid auction: bidders submit bids that the others do not see, and one choice then picks the winners | The helpers and the interfaces |
| `cap-auctions-dutch-templates` | The templates of a Dutch auction: the price falls over time, and each bid buys at the current price | The helpers and the interfaces |

`cap-auctions-testing` is for tests only. It sets up a test ledger, and simulates the backend of an app.

## Which packages an app needs

| The app | Uses |
| --- | --- |
| Runs a sealed-bid or a Dutch auction as the library defines it | The templates package of that auction |
| Runs one of these auctions, and needs other fields or choices in its contracts | `cap-auctions-utils`, with the module `Sealed` or `Dutch`, and its own templates |
| Runs another kind of auction | `cap-auctions-utils`, with the modules under `Common`, and its own templates |

An app that writes its own templates also uses the types of `cap-auctions-auction-v1` and `cap-auctions-bid-v1`.

[The modules page](modules/overview.md) describes each module.

## Design decisions

### The helpers are separate from the templates

The helpers of the sealed-bid and Dutch auctions are in `cap-auctions-utils`, and not in the packages of their templates. An app can then write its own templates and still use the helpers.

For example, an app wants each bid to store the membership number of the bidder. It cannot add a field to `SealedBid`, the bid template of the library, so it writes its own. The rules of the auction are still the same. The app checks the bids with `validSealedBid` and closes the auction with `defaultCloseSealedAuction`, the helpers that the library's templates call. It depends on `cap-auctions-utils`, and not on `cap-auctions-sealed-templates`.

The code of one format is therefore in two packages. A change to a format can need a new version of both.

**Rejected: the helpers in the package of the templates.** All the code of a format would be in one place. But an app with its own templates would also depend on templates that it does not use.

### Each format has its own templates package

An app that runs only sealed-bid auctions does not depend on the Dutch templates. The templates of one format can also get a new version without the other.
