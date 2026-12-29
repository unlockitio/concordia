<!-- SPDX-License-Identifier: Apache-2.0 -->

# Testing cap-auctions

What the tests of cap-auctions must show, and why they are designed this way

The templates and helpers of cap-auctions decide who gets the lot, what each winner pays and when locked assets are released. An error in them can sell the lot at a wrong price, pay the wrong party, or keep assets locked until the settlement deadline.

Each party also chooses part of what the contracts receive. A bidder chooses the allocations that it passes with its bid. The authorities choose the bids that they pass to the close, the transaction that picks the winners and settles. An auction can therefore work when every party does its part, and still fail, or favor one party, when one of them does not. The tests must show both: that an auction settles by its rules, and what happens when a party is late, makes a mistake or attacks.

> **In progress.** The tests and the simulated backend are being written again from these pages. A case can have no test yet.

## Why the tests are designed this way

**Each use case has its own test file, and a page with its cases, because each kind of auction fails in its own way.** In a sealed-bid auction, one transaction settles every winner, so one bad bid can stop it for all of them. In a Dutch auction, each bid settles alone, but its price depends on the time, and two bidders can use the same auction contract. An app that writes its own templates gets only the checks that these templates call.

**There are three levels of tests, because no level finds every error.**

- A **unit test** calls one function, without a ledger. It finds a wrong price or a missing check, for many inputs.
- A **ledger test** submits commands to the test ledger of Daml Script, with test token registries. It finds a choice that the wrong party can exercise, or an allocation that stays locked.
- A **test on Canton** runs the parties on several participant nodes. A transaction commits only if the nodes of certain parties confirm it, and the test ledger does not simulate these nodes. The repository has no such test yet.

Each case is tested at the first level that can show it. For example, unit tests cover every invalid quote, and one ledger test shows that the bid choice refuses one.

**The ledger tests simulate the backend of the app, because a command can need contracts that its submitter does not see.** A bidder in a Dutch auction does not see the auction contract, or the holdings that the principal locked. In production, the backend and the registry send them to the bidder as **disclosed contracts**, and the bidder adds them to its command. To move a token, the command also needs a **context** from the registry: the contract that moves the token, with the arguments to call it. A Daml Script can read the contracts of every party, so a test can pass data that no real bidder has. That test succeeds, and the same bid fails in the app. For this reason, each simulated wallet and backend reads only what its own party sees.

**The simulated backend prepares a command and does not submit it, because failures happen in between.** For example, the backend prepares the close, and a bidder then changes its bid. If one function prepared and submitted the close, a test could not change the bid in between. A test can also remove a context from the prepared command, or replace it with one from an attacker.

**The simulated backend is a package of its own, so that an app can use it too.** An app makes the same requests before its commands. With `cap-auctions-testing`, it can test its own auction without writing these requests again.

## The test code

![The test packages of cap-auctions, the files of each one and what each file holds](../images/testing.svg)

[Sealed-bid auction](sealed.md), [Dutch auction](dutch.md) and [Own templates](own-templates.md) list the cases of each file in `tests/ledger`, with their expected results. [Unit tests](#unit-tests) lists those of `tests/unit`.

## Who acts in a ledger test

Each request and each command of a test is the work of one actor.

| Actor | What it does | Code |
|---|---|---|
| The wallet of a party | Lists the holdings of the party, creates its allocations and submits its commands | `Wallet.daml` |
| The app of the principal or of a bidder | Requests the contexts of the commands of its party. In a Dutch auction, the app of the bidder computes the price and requests the context of the payment, both for the same time | `Principal.daml`, `Bidder.daml` |
| The backend of the authorities | Reads the auction and the bids, requests the contexts to settle and to cancel, and discloses contracts to a bidder | `Operator.daml` |
| A registry | Returns a context, and discloses the contracts that it needs | The test registries of Splice |

In a Dutch auction, the bidder requests the context of its payment itself, because the code in that context runs with the authority of the bidder.

## How to test failures and attacks

A command can fail for many reasons. A test that only shows that it fails does not show which check refused it.

1. **Start from a command that succeeds.** Change one thing, and check at the end that the unchanged command still succeeds.
2. **Give the attacker everything else that it could obtain**, such as contracts that another party can disclose.
3. **Check the error message**, and that no balance and no locked amount changed.
4. **Request the contexts again if the change affects them.** For example, the authorities leave a bid out of the close. With the former contexts, the close fails because one is missing. With new contexts it succeeds, and the test shows that the authorities can leave out a bid.

Some attacks succeed. The sealed-bid and Dutch pages list them, and a test shows the effect of each one, so that a change of the code that alters it is noticed.

Some of these attacks use a contract with **code of the attacker**, which claims to be of a registry. They work on the test ledger. On Canton, a participant node vets the packages that it agrees to run. The attacks need the nodes of the parties that sign the auction or the bid to have vetted the attacker's package ([Trust in token registries](../../cap-exchange/background/trust.md)).

## Unit tests

Every use case shares the functions of `cap-auctions-utils`. Their tests cover:

- **The award.** The best price gets the lot first. No bid gets more than it asked for, and the awards never exceed the supply. Bids at the same price share what remains in proportion to their amounts. Every award is a multiple of the smallest amount that the auction sells.
- **The order of the bids.** It changes nothing, except who gets the amount that is left when equal bids cannot share evenly.
- **The pricing rules**, which set what each winner pays. In a forward auction, a winner never pays more than its quotes or less than the reserve price. In a reverse auction, a winner never receives less than its quotes or more than the reserve price.
- **The clock** of a Dutch auction. The price at the opening, before and after each change, and once it reaches the reserve price.
- **The checks.** Each check of the terms, the schedule, the clock, the quotes and the allocations fails for its own reason, and passes at the limit.
