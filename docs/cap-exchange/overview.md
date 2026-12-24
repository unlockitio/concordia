<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

Types and helpers to settle an exchange between two parties on the Canton Token Standard V2

cap-exchange settles an **exchange**: two transfer legs between two parties, the **maker** and the **taker**, that settle in one transaction. On each transfer leg, one party sends an amount of an instrument to the other. Either both transfer legs settle or neither does. The maker proposes the terms of the exchange, and the taker accepts them. The Token Standard defines transfer legs, allocations, transfers and settlement batches. cap-exchange defines the types of an exchange, and the helpers that a choice calls to settle one with these Token Standard steps.

Each party sends its transfer leg by allocation or by transfer. Only the party that submits the settling choice sends by transfer. A transfer of the other party's holdings is an [antipattern](background/settlement.md#antipattern-the-submitter-spends-the-other-partys-holdings). That gives two flows. The OTC offer example, [`examples/exchange/otc-offer`](../../examples/exchange/otc-offer/README.md), has one template per flow. In each, the maker offers and the taker's acceptance settles both transfer legs in one transaction.

- **Both parties allocate** (`PrefundedOtcOffer`). The maker allocates its sides of both transfer legs before the offer template is created, and the taker allocates its sides before it accepts. What each party sends is locked. The acceptance settles the allocations in one batch per admin.
- **The maker allocates and the taker transfers** (`MakerPrefundsTakerTransfersOtcOffer`). The maker allocates its side of the transfer leg it sends, so what it sends is locked, and the taker makes a receipt for that transfer leg. The acceptance transfers what the taker sends and settles the maker's allocation. A claim in a Dutch auction settles this way.

[Settle an exchange](background/settlement.md) describes each step and what the registries return.

## What cap-exchange gives and what it leaves to the app

- **Types.** `Exchange`, `ExchangeTerms`, `Sending`, `Accounts` and the registry contexts, in `cap-exchange-v1`.
- **Helpers.** Functions to build the transfer legs, fetch and cancel allocations, transfer, and settle batches, in `cap-exchange-utils`.
- **No interfaces.** Each way to settle needs different choice arguments, and the app decides who accepts, when, and what else the choice does. The app defines the templates, such as an offer, and their choices call the helpers. To ask a party's wallet for allocations, a template of the app creates a contract of its own that implements the Token Standard `AllocationRequest` interface.

| Package | Directory | Contents |
|---|---|---|
| `cap-exchange-v1` | `exchange` | The types of an exchange |
| `cap-exchange-utils` | `utils` | The helpers, in the modules under `Cap.Exchange.Utils.Common` |
| `cap-exchange-test-templates` | `test-templates` | The templates that the ledger tests call the helpers through. Not for production |
| `cap-exchange-testing` | `testing` | The test environment, with the Splice test registries and their DARs in `testing/lib` |

## Terms

- **Transfer leg.** One movement of an amount of an instrument from one account to another (Token Standard `TransferLeg`). An exchange has two: the maker's transfer leg moves what the maker sends, and the taker's moves what the taker sends.
- **Exchange id.** The `ExchangeId` names an exchange among the exchanges that settle together. Its transfer legs are `"<exchangeId>/maker"` and `"<exchangeId>/taker"`.
- **Admin.** The party whose registry holds an instrument (`InstrumentId.admin`). Each transfer leg settles under the admin of its instrument.
- **Context.** A registry's factory and the extra arguments to call it, which the submitter of a choice passes (`TransferContext`, `SettleBatchContext`). A context does not state its admin, which comes from the instruments of the exchange.

## Limits

- **Regular accounts only.** Each party's accounts have one owner, who is that party.
- **A named taker.** The example templates offer to one taker. An offer to any party is not written yet.
- **No admin action.** A maker that is the admin of what it sends cannot create the holding in the acceptance yet.

## Next steps

- [Settle an exchange](background/settlement.md): the ways to authorize each transfer leg side, the two example templates, and the antipattern to avoid.
- [Trust and checks](background/trust.md): what the registries check, what cap-exchange checks, and why a context states no admin.
- [Modules](modules.md): what each module of cap-exchange is for.
- [`examples/exchange/otc-offer`](../../examples/exchange/otc-offer/README.md): one OTC offer template per way to settle.
