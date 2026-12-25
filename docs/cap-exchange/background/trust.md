<!-- SPDX-License-Identifier: Apache-2.0 -->

# Trust and checks

What the token registries check when an exchange settles, what cap-exchange checks, and why a context states no admin

cap-exchange checks only what no registry can check. It leaves to the registries every check that the Token Standard requires of them. Checking these again would repeat the registry's rules, drift from them as the standard changes, and add no protection: when the registry aborts, the transaction aborts with it.

## What the registries check

- **Allocations.** `SettlementFactory_SettleBatch` must check that each allocation is for the settlement and that the allocations cover exactly the transfer legs, sends and receipts. A missing allocation, an allocation for other amounts or another settlement, an extra allocation, or an allocation passed twice aborts the batch ("missing authorizations", "superfluous authorizations").
- **The admin of what moves.** A transfer factory must reject an instrument of another admin, and an allocation factory an allocation of another admin. A settlement factory settles only allocations of its admin. Splice's default implementation rejects any other ("allocation.admin").
- **Deadlines and holdings.** An allocation past its settlement deadline does not settle, and a transfer past its `executeBefore` does not execute. A transfer spends only holdings its sender owns, of the instrument and amount it moves ("inputHolding.instrumentId").
- **Amounts.** A registry decides which amounts it moves. Splice's Amulet rejects an amount that is not positive ("Amount is positive"). The Token Standard interfaces do not require this, and the test registries accept an amount of zero.
- **Who may act.** Each factory checks the actors of its choice against the accounts and the settlement's executors.
- **Identifiers.** The Token Standard limits a settlement id to 255 characters. A registry that enforces the limit rejects the allocations of a longer id. TestTokenV2 and the `splice-amulet` 0.1.25 in `cap-exchange/testing/lib` do not enforce it.

cap-exchange does not check the terms. Both parties sign them, so terms that look wrong harm neither party, and a registry rejects an amount it does not move.

## What cap-exchange checks

- **Who the parties are.** A template takes the maker and the taker from the owners of the accounts. `expectSameOwner` aborts unless a party's sending and receiving accounts have one owner, and `validateAreDistinctAccounts` checks that no account is in the accounts of both parties.

A template that needs more checks makes them itself. For example, an auction that clears many bids ignores a bid with a wrong allocation instead of letting the registry abort the whole batch. A template can also check to give error messages that name the party and the allocation at fault.

What only matters while an offer is open, such as whether the maker's allocations are committed and until when, the taker's client checks before it accepts.

## The admin comes from the exchange

Every factory and context in a choice comes from the submitter, and no contract stores one. A choice cannot read a factory's signatories, so it cannot tell which registry a factory belongs to. For example, the taker could pass the factory of a registry it runs, which holds an instrument with the id `USD`. Two things make sure that the right registry moves the assets:

- **Package vetting.** A party whose authority a factory uses witnesses the factory's choice, so its participant node runs only factories of packages it has vetted. A party vets only factories that their admin signs. In an OTC offer, the maker signs the offer, so it witnesses the whole acceptance.
- **The admin from the terms.** A `TransferContext` and a `SettleBatchContext` state no admin. The helpers take the admin from the instruments in the exchange, and the factory of another admin rejects the call.

| Step | Where the admin comes from | What a factory of another admin does |
|---|---|---|
| `sendTakerLegNowAndExpectCompleted` | `exchange.terms.takerSends.instrument` | Rejects the transfer. The Token Standard requires the admin of the instrument to match the admin of the factory |
| `settleExchanges`, `settleTransferLegsInLastIteration`, `settleBatches` | The keys of the transfer leg batches | Rejects the allocations, which are of the exchange's admin ("allocation.admin" in Splice's default implementation) |

The contexts of several batches come as a `Map Admin SettleBatchContext`. The submitter writes the keys, and the helpers use them only to find the context of each batch.

A template makes no check of its own. **It must build the transfer leg batches from the exchange**, with `mkTransferLegBatches` or `mkMakerSendingTransferLegBatch`, and never from the keys of the contexts. `settleExchanges` builds them for you. A template that calls `settleBatch` directly passes the transfer legs and the allocations of one admin of the exchange.

The tests `test_settleByTransferAndAllocation_takerPaysWithCounterfeit` and `test_settleByAllocation_counterfeitSettlementFactory` in `cap-exchange/tests/ledger` show a registry rejecting each attack.

A receipt under another admin is not in the batch of its transfer leg's admin, so the batch aborts ("missing authorizations").

## Accounts

Each party's sending and receiving accounts have one owner, who is that party and who sends and receives, as Splice's holdings do (`regularAccountOwner`). In Splice's model, an account without an owner is a special account of the instrument admin, so it cannot be a party's account. An account's provider approves outside the exchange, as the registry's account configuration requires. cap-exchange does not support a provider that must co-sign each transfer: that provider would have to be a stakeholder of the template.

## Next steps

- [Trust in the executors](../../cap-auctions/background/trust.md): what an allocation lets the executors of a settlement do, and how to reduce that trust.
- [Settle an exchange](settlement.md): the ways to authorize each transfer leg side.
