<!-- SPDX-License-Identifier: Apache-2.0 -->

# Trust and checks

What cap-exchange checks, what it leaves to the token registries, and why a context states no admin

## The problem

The taker submits the acceptance of an offer. It chooses the allocations, the holdings it pays with and the contexts, and any of them could be wrong. For example, the maker expects 80 USD, but the taker runs a registry of its own with a token that is also called `USD`. The acceptance must not pay the maker with that token.

A **context** is a **factory**, the contract of a registry that moves its token, with the extra arguments to call it. [Trust in token registries](../background/trust.md) describes what a registry checks, and how a participant decides which factories it runs.

## The admin comes from the exchange

The admin of a token is the party that represents its registry. `TransferContext` and `SettleBatchContext` do not state one, because it would only be a claim of the submitter. The helpers take the admin from the instruments in the exchange, which both parties agreed to:

| Helper | Where the admin comes from | What happens with a factory of another admin |
|---|---|---|
| `sendTakerLegNowAndExpectCompleted` | `exchange.terms.takerSends.instrument` | The factory rejects the transfer, because the instrument has another admin |
| `settleExchanges` | The instruments of the exchanges | The factory rejects the allocations, because they have another admin |
| `settleTransferLegsInLastIteration`, `settleBatches` | The keys of the transfer leg batches, which the caller passes | The same |

In the example, the transfer asks for the USD of the maker's terms. The factory of the taker's registry has another admin, so it rejects the transfer.

The contexts of several batches come as a `Map Admin SettleBatchContext`. The submitter writes its keys. The helpers only use them to look up a context for each admin of the exchange, and abort if there is none.

**Build the transfer leg batches from the exchange.** A template that calls `settleTransferLegsInLastIteration` or `settleBatches` uses `mkTransferLegBatches` or `mkMakerSendingTransferLegBatch`, and never the keys of the contexts. `settleExchanges` does this for you. `settleBatch` takes one context and the transfer legs of one admin, and the caller must match them.

**This relies on package vetting.** The factory makes these checks, so its code must be correct. The maker signs the offer, so the maker's participant must have vetted the package of every factory that the acceptance uses.

## What cap-exchange checks

Each of these checks covers something that the registry does not:

| Check | Helper | Why the registry does not cover it |
|---|---|---|
| Both accounts of a party have the same owner | `expectSameOwner` | A registry does not know which accounts belong to one side of an exchange |
| No account belongs to both parties | `validateAreDistinctAccounts` | The same |
| An allocation to cancel is for this settlement | `expectCancelAllocations` | The registry checks only that the executors act, and the same two parties can be the executors of several settlements |
| A transfer, withdrawal or cancellation completed | `expectTransferCompleted`, `expectWithdrawAllocations`, `expectCancelAllocations` | A registry can return a pending result instead of aborting |

`validateAreDistinctAccounts` returns the problems that it finds. The template calls it in its `ensure` clause.

## What it leaves to others

- **To the registries:** every check that the Token Standard requires of them. If a registry aborts, the acceptance aborts too, so a second check adds no protection.
- **To the parties:** whether the terms are good. The helpers do not check amounts, for example. The registry decides which amounts it moves.
- **To the taker's client:** the state of the offer before accepting, such as whether the maker's allocations exist and are committed.
- **To the template:** anything specific to the workflow. For example, an auction ignores a bid with a wrong allocation, so that one bid does not abort the whole settlement.

## Accounts with a provider

A provider, such as a custodian, can have to approve the movements of an account. It can approve an allocation before the exchange settles. It cannot approve a transfer that the acceptance makes: the transfer stays pending, and the acceptance aborts. A taker with such an account locks what it sends by allocation instead.

## What you can rely on

| Attack or mistake | What happens | Test in `cap-exchange/tests` |
|---|---|---|
| The taker pays with a token of its own registry | The registry aborts | `test_settleByTransferAndAllocation_takerPaysWithCounterfeit` |
| The taker passes the settlement factory of its own registry as that of the right admin | The registry aborts | `test_settleByAllocation_counterfeitSettlementFactory` |
| The taker passes a context under another admin | The helper aborts | `test_settleByAllocation_settleBatchContextOfOtherAdmin` |
| An allocation is missing | The registry aborts | `test_settleByAllocation_missingAllocation` |
| An allocation is listed twice | `fetchAllocations` fetches it once, and the exchange settles | `test_settleByAllocation_allocationListedTwice` |
| An offer lists an allocation of another settlement, and is cancelled | The helper aborts | `test_settleByAllocation_cancelWithAllocationOfOtherTrade` |
| The two accounts of a party have different owners | The helper aborts | `test_expectSameOwner_notSameOwner` |

In these tests, the registry of the taker uses the same packages as the real one, with another admin. No test covers a factory with wrong code, which only package vetting stops.

## Next steps

- [Settle an exchange](settling-an-exchange.md): each step of the acceptance.
- [Trust in the executors](../../cap-auctions/background/trust.md): what an allocation lets the executors of an auction do.
