<!-- SPDX-License-Identifier: Apache-2.0 -->

# Accounts

How a template finds the parties of an exchange, and validates their accounts

Module `Cap.Exchange.Utils.Common.Accounts`, in [`Accounts.daml`](../../../cap-exchange/utils/daml/Cap/Exchange/Utils/Common/Accounts.daml)

## What it is for

Used to find the parties of an exchange from its accounts, and validates the accounts.
In the Token Standard an account has:

- an **owner**, the party whose tokens are in it,
- optionally a **provider**, such as a custodian,
- an **id**, which tells apart several accounts of the same owner. It can be empty.

Each party of an exchange names two accounts, one to send the tokens and another to receive them. They can be the same or differ. The type is `Accounts`:

```daml
data Accounts = Accounts
  with
    sendingAccount : Account
    receivingAccount : Account
  deriving (Eq, Show)
```

## The helpers

### expectSameOwner

```daml
expectSameOwner : Accounts -> Party
```

Returns the owner of the two accounts. It fails if they have different owners, or if one of them has no owner.
A template SHOULD use it wherever it needs the party.

**If a party passes its own accounts as a choice argument, the choice controller SHOULD be the account owner** so that the Daml authority model enforces that nobody can pass the accounts of someone else.

**Compare the helper result with a party that is already known.** If the contract names the party (e.g. the principal of an auction proposal), the choice MUST validate that the accounts belong to it.

**The helper aborts instead of returning unmet conditions.** There is no correct value to return.

### validateAreDistinctAccounts

```daml
validateAreDistinctAccounts : [Accounts] -> Unmet
```

Validates that no account belongs to more than one party of the exchange. `Unmet` is a list of messages, one per unmet condition, an empty list means success. A template SHOULD call the function in its `ensure` clause.

```daml
ensure null (validateAreDistinctAccounts [exchange.makerAccounts, exchange.takerAccounts])
```

- **It does not validate that the maker and the taker are different parties.** One party could still be on both sides with different accounts.

It takes a list, and not an `Exchange`, so that workflows with more than two parties can use it.

### accountsList

```daml
accountsList : Accounts -> [Account]
```

Returns the sending and the receiving account as a list, or a single account if they are the same. Used for code readability.


## Decisions

**Both accounts of a party must have the same owner.** The library assumes a single entity per side of an exchange. 


**Every account must have an owner.** The Token Standard requires all regular accounts to have an owner. The exceptions are special accounts for example to represent the source of a mint.


**The checks return messages, and the template decides what to do with them.** A template can use them in an `ensure` clause, abort a choice with the first message (`requireMet` of cap-core), or skip the contract with the unmet condition, as an auction does with a bid.

## Limits

- **Provider.** The helpers act as the owner of an account only. Each registry decides what a provider must approve, and the provider must give that approval outside the exchange. A provider can approve an allocation before the exchange settles. It cannot approve a transfer made during the acceptance, so that acceptance aborts.
- **Existence.** The module does not validate that an account is known to a registry. It only compares the values that it receives.

## Tests

| Function | Test | What it shows |
|---|---|---|
| `expectSameOwner` | `test_expectSameOwner` | It returns the owner, with a single account or two accounts |
| | `test_expectSameOwner_notSameOwner` | It fails with two owners, or with an account without an owner |
| `validateAreDistinctAccounts` | `test_validateAreDistinctAccounts_distinct` | It accepts distinct accounts, and one account used twice by one party |
| | `test_validateAreDistinctAccounts_shared` | It reports each shared account once |

These are in `cap-exchange/tests/unit`. The ledger tests of cap-auctions test the comparison of `expectSameOwner` with a known party. `accountsList` has no test of its own.