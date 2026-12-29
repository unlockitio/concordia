<!-- SPDX-License-Identifier: Apache-2.0 -->

# Accounts

How a template finds the parties of an exchange, and checks their accounts

Module `Cap.Exchange.Utils.Common.Accounts`, in [`Accounts.daml`](../../../cap-exchange/utils/daml/Cap/Exchange/Utils/Common/Accounts.daml)

## What it is for

A maker offers 10 bonds for 80 USD. The offer must say where each token leaves from and where it arrives. In the Token Standard, that place is an **account**. It has:

- an **owner**, the party whose tokens are in it,
- optionally a **provider**, such as a custodian,
- an **id**, which tells apart several accounts of the same owner. It can be empty.

Each party of an exchange names two accounts, in the type `Accounts`:

| Field | For the maker | For the taker |
|---|---|---|
| `sendingAccount` | The bonds leave from it | The USD leave from it |
| `receivingAccount` | The USD arrive in it | The bonds arrive in it |

The two can be the same account. A party can also use two, for example one for securities and one for cash.

The accounts already say who the maker and the taker are: their owners. This module gets the party from the accounts, and checks that the accounts make sense together. Every function is pure: it reads no contract and changes nothing.

## The functions

### expectSameOwner

```daml
expectSameOwner : Accounts -> Party
```

Returns the owner of the two accounts. It fails if they have different owners, or if one of them has no owner.

A template uses it wherever it needs the party. Both OTC offers do this:

```daml
signatory expectSameOwner exchange.makerAccounts
observer expectSameOwner exchange.takerAccounts
```

The controllers of their choices use it too.

**When the accounts arrive as a choice argument, make their owner the controller.** In an auction, for example, a bidder places a bid and passes its accounts. Daml then requires the authority of the owner, so nobody can pass the accounts of someone else:

```daml
controller expectSameOwner accounts
```

**Compare its result with a party that is already known.** If the contract names the party, such as the principal of an auction proposal, the choice must check that the accounts belong to it:

```daml
[ "the principal's accounts are not owned by " <> show principal
| expectSameOwner arg.principalAccounts /= principal
]
```

An OTC offer does not need this check. The signatory of the offer is the owner of the maker's accounts, and Daml requires the authority of every signatory to create a contract. So nobody can create an offer with the accounts of another party as the maker's.

**It fails with `error`, not with a list of problems.** A `signatory` clause needs a party, so the function has nothing useful to return if there is none. The failure aborts the transaction, so an offer with such accounts cannot be created.

### validateAreDistinctAccounts

```daml
validateAreDistinctAccounts : [Accounts] -> Unmet
```

Checks that no account belongs to more than one party of the exchange. `Unmet` is a list of messages, one per problem, and an empty list means that all is well. A template calls the function in its `ensure` clause, which decides whether the contract can be created:

```daml
ensure null (validateAreDistinctAccounts [exchange.makerAccounts, exchange.takerAccounts])
```

The OTC offers join this list with those of their other checks.

- **One party can use one account twice**, to send and to receive. It counts once.
- **It does not check that the maker and the taker are different parties.** An account has one owner, so a shared account means that one party is on both sides. But one party can still be on both sides with different accounts.

It takes a list, and not an `Exchange`, so that a workflow with more than two parties can use it.

### accountsList

```daml
accountsList : Accounts -> [Account]
```

Returns the two accounts as a list, or one if they are the same. `validateAreDistinctAccounts` uses it. So do other modules that need to know whether an account belongs to a party, such as the check in cap-auctions that two bids do not share an account.

## Which one to use

| You have | You want | Use |
|---|---|---|
| Accounts | The party they belong to | `expectSameOwner` |
| Accounts of several parties | To know that no account is shared | `validateAreDistinctAccounts` |
| Accounts and a party | To know that the accounts are the party's | `expectSameOwner`, compared with the party |
| Accounts and one more account | To know whether it is one of them | `accountsList` |

## Decisions

**A template takes the parties from the accounts, and has no maker or taker field.** Such a field would repeat the owner of the accounts, and the template would have to check that the two agree. Without the field, there is nothing to check. The alternative was to keep the fields and that check.

**Both accounts of a party must have the same owner.** The owner is the party that signs, sends and receives. With two owners, the template would not know which one is the maker.

**Every account must have an owner.** The Token Standard reserves accounts without an owner for the admin of a token, for example as the source of a mint. The helpers act as the owner of an account, so they do not support them.

**Distinct accounts are required, and distinct parties are not.** The check on accounts replaced a check that the maker is not the taker. A template that needs different parties compares the two results of `expectSameOwner`. The Dutch auction does this, to stop the principal from bidding.

**The checks return messages, and the template decides what to do with them.** A template can use them in an `ensure` clause, abort a choice with the first message (`requireMet` of cap-core), or skip the contract with the problem, as an auction does with a bid.

## Limits

- **Provider.** The module does not look at the provider of an account. [Trust and checks](../deep-dives/trust-and-checks.md#accounts-with-a-provider) describes what works with a provider that must approve.
- **Existence.** The module does not check that an account is known to a registry. It only compares the values that it receives.

## Tests

| Function | Test | What it shows |
|---|---|---|
| `expectSameOwner` | `test_expectSameOwner` | It returns the owner, with one account or two |
| | `test_expectSameOwner_notSameOwner` | It fails with two owners, or with an account without an owner |
| `validateAreDistinctAccounts` | `test_validateAreDistinctAccounts_distinct` | It accepts distinct accounts, and one account used twice by one party |
| | `test_validateAreDistinctAccounts_shared` | It reports each shared account once |

These are in `cap-exchange/tests/unit`. The ledger tests of cap-auctions test the comparison of `expectSameOwner` with a known party. `accountsList` has no test of its own. No test creates an offer with a shared account.
