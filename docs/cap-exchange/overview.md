<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

Types and helpers to settle an exchange between two parties on the Canton Token Standard V2

cap-exchange settles an **exchange**: two parties each send tokens to the other, in one transaction. The **maker** proposes the terms, and the **taker** accepts them. For example, a maker offers 10 bonds for 80 USD. This exchange has two **transfer legs**: 10 bonds from the maker to the taker, and 80 USD from the taker to the maker.

The tokens follow the Canton Token Standard V2, which records the tokens of a party in contracts called **holdings**. The Token Standard defines how to lock and transfer holdings. cap-exchange adds types that describe an exchange, and helpers that an app calls to settle or cancel it.

To make an offer, the maker creates a contract with the terms. The taker accepts it by exercising a choice, which is an action that the contract defines. This choice is the **acceptance**, and it settles both transfer legs. Each party sends its tokens in one of two ways:

- **By allocation.** Before the acceptance, the party creates an **allocation**, a Token Standard contract that locks the holdings it sends. The acceptance settles the allocation, and the other party receives the tokens.
- **By transfer.** The acceptance transfers the party's holdings directly. Nothing locks them in advance.

In an exchange, the maker should have its holdings locked before the taker accepts. The maker's transfer leg is thus settled by allocation. If the holdings are not locked, the maker can spend them before the taker accepts, and the acceptance aborts. For more reasons not to transfer the maker's holdings in the acceptance, see [Settlement antipattern](deep-dives/settling-an-exchange.md#antipattern-the-acceptance-spends-the-makers-holdings).

The taker does not have to lock its holdings, because it decides when to accept and can pay at that moment. So the exchange of 10 bonds for 80 USD can settle in two ways:

- **Both parties lock what they send.** The maker locks the 10 bonds by allocation and creates the offer. The taker locks the 80 USD by allocation and then accepts. The acceptance settles the allocations: the taker receives the bonds and the maker receives the USD.
- **Only the maker locks what it sends.** The maker locks the 10 bonds by allocation and creates the offer. The taker creates an allocation to receive the bonds, and then accepts. The acceptance transfers the 80 USD from the taker's holdings to the maker and settles the allocations of the bonds.

The [OTC offer example](../../examples/exchange/otc-offer/README.md) has one template for each way: `PrefundedOtcOffer` for the first and `MakerPrefundsTakerTransfersOtcOffer` for the second.

[Settle an exchange](deep-dives/settling-an-exchange.md) describes each step.

## Terms

- **Instrument.** A kind of token, such as USD. An `InstrumentId` identifies it by its admin and an id.
- **Registry and admin.** The registry is the app that administers an instrument. The admin is the party that represents the registry (`InstrumentId.admin`).
- **Batch.** Transfer legs of one admin that settle together by allocation. If both parties lock what they send, and the bonds and the USD have different admins, the acceptance settles two batches.
- **Factory.** A contract of a registry that a choice calls to transfer holdings (`TransferFactory`) or to settle a batch (`SettlementFactory`).
- **Context.** A factory and the extra arguments to call it, which the submitter of a choice passes (`TransferContext`, `AllocateContext`, `SettleBatchContext`).
- **Exchange id.** The `ExchangeId` names an exchange among the exchanges that settle together. Its transfer legs are `"<exchangeId>/maker"` and `"<exchangeId>/taker"`.

## What cap-exchange gives and what it leaves to the app

- **Types.** `Exchange`, `ExchangeTerms`, `Sending`, `Accounts` and the contexts, in `cap-exchange-v1`.
- **Helpers.** Functions to build the transfer legs, fetch and cancel allocations, transfer, and settle batches, in `cap-exchange-utils`.
- **No interfaces.** Each way to settle needs different choice arguments, and the app decides who accepts, when, and what else the choice does. The app defines the templates, such as an offer, and their choices call the helpers. To ask a party's wallet for allocations, a template of the app creates a contract of its own that implements the Token Standard `AllocationRequest` interface.

| Package | Directory | Contents |
|---|---|---|
| `cap-exchange-v1` | `exchange` | The types of an exchange |
| `cap-exchange-utils` | `utils` | The helpers, in the modules under `Cap.Exchange.Utils.Common` |
| `cap-exchange-test-templates` | `test-templates` | The templates that the ledger tests call the helpers through. Not for production |
| `cap-exchange-testing` | `testing` | The simulated wallet and backend of a party, and the Splice test registries, with their DARs in `testing/lib` |

## Limits

- **Regular accounts only.** Each party's accounts have one owner, who is that party.
- **A named taker.** The example templates offer to one taker. An offer to any party is not written yet.
- **No admin action.** A maker that is the admin of what it sends cannot create the holding in the acceptance yet.

## Next steps

- [Settlement in the Token Standard](background/settlement.md): how allocations and transfers move tokens, and what the registries return.
- [Settle an exchange](deep-dives/settling-an-exchange.md): each step of the two ways, and the antipattern to avoid.
- [Trust in token registries](background/trust.md): what a registry checks, and how a participant decides which registry code it runs.
- [Trust and checks](deep-dives/trust-and-checks.md): what cap-exchange checks, and why a context states no admin.
- [Modules](modules/overview.md): what each module of cap-exchange is for.
- [`examples/exchange/otc-offer`](../../examples/exchange/otc-offer/README.md): one OTC offer template per way to settle.
