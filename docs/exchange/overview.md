<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

cap-exchange settles an exchange of two assets on the Canton Token Standard V2: an amount of one instrument the maker sends against an amount of another the taker sends, delivery versus payment. The Token Standard gives the parts: transfer legs, allocations, transfers and atomic settlement batches. cap-exchange gives the types of an exchange and the building blocks to settle it. It has no interfaces and no templates: an app writes its own templates, such as an offer, and calls the building blocks in their choices. [`examples/exchange/otc-offer`](../../examples/exchange/otc-offer/README.md) has one template per way to settle.

## 1. The exchange

An exchange has two transfer legs. The maker's transfer leg (id `"maker"`) moves what the maker sends to the taker, and the taker's (id `"taker"`) moves what the taker sends to the maker. Each transfer leg settles under the admin of its instrument. The exchange has no buyer or seller: which instrument is the "asset" and which the "payment" is the app's reading, not the library's.

The types follow the Token Standard's split between transfer legs and the containers that hold them:

- **What belongs to a transfer leg is stated per transfer leg**: its instrument, its amount, and each party's account on it. A Token Standard transfer leg names no admin, because it is always inside a container of one admin; at the app layer there is no container yet, so the exchange keeps the full `InstrumentId`.
- **What belongs to a container states its own admin**, as a Token Standard allocation does. An allocation, a settlement batch and a transfer each belong to an admin, and so does the context to make or settle one. A context names no account: the account comes from the transfer leg, which the exchange fixes. So no map of admins appears in any type, and a helper for one transfer leg takes the bare Token Standard `TransferLeg` with the context of its container, which states the admin (`sendTransferLeg`, `allocateReceipt`, `settleSingleTransferLegNonIterated`). An acceptance checks the context of each transfer leg that its submitter sends against the admin of that transfer leg's instrument in the terms. The checks are `validateTakerTransferContext`, `validateTakerSettleBatchContext` and their maker mirrors. The contexts of the other party's transfer legs need no check, as [`cap-exchange/README.md`](../../cap-exchange/README.md#the-contexts-are-checked-against-the-exchange) explains. `settleExchangeNonIterated` takes the admins from the terms, and settles both transfer legs in one batch when they share an admin. An acceptance takes one context per transfer leg (`takerTransferContext`), or a list only where the number varies, one per admin (`settleBatchContexts` of `PrefundedOtcOffer`).

| Type | Package | What it holds |
|---|---|---|
| `Exchange` | `cap-exchange-v1` | The terms and both parties' accounts: an exchange ready to settle, from which its two transfer legs follow (`makerSendingTransferLegOf`, `takerSendingTransferLegOf`) |
| `ExchangeTerms` | `cap-exchange-v1` | What the maker sends and what the taker sends (`makerSends`, `takerSends`), each a `Sending` |
| `Sending` | `cap-exchange-v1` | The instrument of a transfer leg, its amount and its `meta`, which becomes the transfer leg's `meta`. The registry's batch compares the allocations' transfer leg sides with the transfer legs, `meta` included |
| `Accounts` | `cap-exchange-v1` | The account a party sends from and the account it receives in (`sendingAccount`, `receivingAccount`) |
| `AllocateContext` | `cap-exchange-v1` | An admin's allocation factory and context |
| `SettleBatchContext` | `cap-exchange-v1` | An admin's settlement factory and context |
| `TransferContext` | `cap-exchange-v1` | An admin's transfer factory and context, and the context for the receiver to accept |

The terms and the accounts are separate types because they are not always fixed together: an offer to any taker, a request for quote or an auction fixes the terms, and the maker's accounts, before the other party's accounts are known, and builds the `Exchange` once they are. An offer that names its taker holds the whole `Exchange`.

The utils group the transfer legs as the Token Standard does. The transfer legs under one admin settle in one batch (`settleBatchNonIterated`). Both transfer legs of an exchange settle in one batch per admin (`settleExchangeNonIterated`), and a single transfer leg in a batch of its own (`settleSingleTransferLegNonIterated`). A party's wallet puts the party's sides under one admin and one account in one allocation. Two admins give two batches and two allocations per party. One admin and one account give one batch and one allocation with both sides. One admin and two accounts give one batch and two allocations from the same party.

The acceptance does not check the allocations against the exchange itself. The registry's `SettlementFactory_SettleBatch` MUST check that each allocation is for the settlement and that the allocations cover exactly the transfer legs, and it aborts otherwise, so a missing or wrong allocation aborts the acceptance. What only matters while an offer is open, such as whether the maker's allocations are `committed` and until when, the taker's client checks before it accepts. A format that would rather ignore some allocations than abort, such as an auction clearing many bids, checks them itself. The decision is recorded in [`cap-exchange/README.md`](../../cap-exchange/README.md#nothing-the-registry-already-checks).

## 2. Settling an exchange in a template

There is no `Offer` interface: each way to settle is a template of the app, whose choices take exactly the arguments that way needs. The example has four, each an offer from a maker to a named taker whose settlement the maker executes, so the offer, which the maker signs, carries the authority to settle and to cancel:

| Template | How it settles | The acceptance takes | The building blocks it calls |
|---|---|---|---|
| `PrefundedOtcOffer` | Both parties allocate their sides of both transfer legs in advance. The acceptance only settles, one batch per admin. | The taker's allocations, the settle contexts | `fetchAllocations`, `settleExchangeNonIterated` |
| `TransferOtcOffer` | Both transfer legs settle by transfer in the acceptance: the taker's from its holdings, the maker's from the holdings the offer names, with the maker's authority. Nothing is locked before. | The taker's holdings, the transfer context of each transfer leg | `validateTakerTransferContext`, `sendTransferLegAndExpectCompleted` |
| `TakerTransferOtcOffer` | The maker's transfer leg settles by its allocation made in advance, so what it sends is locked. The taker transfers what it sends, and the acceptance allocates the taker's receipt of the maker's transfer leg and settles it. This is the shape of a claim on a clock auction. | The taker's holdings, the transfer context of its transfer leg, the allocate context of its receipt, the settle context of the maker's transfer leg | `validateTakerTransferContext`, `validateTakerReceiptContext`, `sendTransferLegAndExpectCompleted`, `allocateReceiptAndExpectCompleted`, `settleSingleTransferLegNonIterated` |
| `MakerTransferOtcOffer` | The mirror of `TakerTransferOtcOffer`. The taker's transfer leg settles by its allocation made in advance, so what it sends is locked. The maker names the holdings it sends from, and the acceptance transfers them, allocates the maker's receipt of the taker's transfer leg and settles it. | The taker's allocation, the transfer context of the maker's transfer leg, the allocate context of the maker's receipt, the settle context of the taker's transfer leg | `validateTakerSettleBatchContext`, `validateMakerReceiptContext`, `sendTransferLegAndExpectCompleted`, `allocateReceiptAndExpectCompleted`, `settleSingleTransferLegNonIterated` |

Each template also has a reject (the taker, cancelling the maker's allocations with `expectCancelAllocations`) and a withdraw (the maker, withdrawing its allocations with `expectWithdrawAllocations`). The maker can commit its allocations: the registry then allows a withdraw only after the settlement deadline, and a cancel at any time. The acceptance has no deadline of its own: from `settleBefore` on, the registry rejects it. A template stores no parties: it takes the maker and the taker from the owners of the accounts (`expectSameOwner`). Its `ensure` clause uses the checks of `Common.Accounts`. No helper checks the terms: the parties agree on them, and a registry rejects an amount it does not move.

An acceptance settles or aborts. A transfer must complete: when a registry leaves a transfer pending for its receiver, the receiver, who is the maker or the taker, accepts it in the same transaction with the transfer context's `acceptExtraArgs`. The helpers that call a registry return its result as it is, and a separate `expect…` helper aborts on any other status, so an app that wants to handle a pending transfer differently, for example by keeping it in a contract, reuses the call without the expectation.

## 3. The building blocks

`cap-exchange-utils` has the modules under `Cap.Exchange.Utils.Common`. A template imports what its choices call:

| Module | Helpers |
|---|---|
| `Common.Accounts` | The party whose accounts they are, aborting unless they have one owner (`expectSameOwner`), and the check that no account is in the accounts of two parties (`validateDistinctAccounts`). cap-exchange uses regular accounts only, each with an owner who sends and receives, as Splice's holdings do |
| `Common.TransferLegs` | The maker's and the taker's transfer legs (`makerSendingTransferLegOf`, `takerSendingTransferLegOf`) |
| `Common.Allocations` | Fetch allocations (`fetchAllocations`); allocate receipts in the acceptance (`allocateReceipt`, `expectAllocationCompleted`, or both in `allocateReceiptAndExpectCompleted`); withdraw (`expectWithdrawAllocations`, with `validateAllocationIsWithdrawn` for a format that would rather ignore a result other than withdrawn); cancel as the executors (`expectCancelAllocations`, with `validateAllocationIsCancelled`); check a receipt context against the admin of the instrument it receives (`validateMakerReceiptContext`, `validateTakerReceiptContext`) |
| `Common.Transfers` | Send a transfer leg by transfer: transfer (`sendTransferLeg`), accept it as the receiver if it is pending (`acceptPendingTransfer`) and abort unless it completed (`expectTransferCompleted`), or all three in `sendTransferLegAndExpectCompleted`. Check the transfer context of the transfer leg the submitter sends (`validateMakerTransferContext`, `validateTakerTransferContext`) |
| `Common.Settlement` | Settle transfer legs by allocation. `settleBatch` is the Token Standard's batch, with each allocation finalized by the caller, so it also serves iterated allocations. The `NonIterated` helpers settle each allocation once with exactly its sides, as an exchange does: one admin's batch (`settleBatchNonIterated`, with `expectSettleBatchContextForAdmin` to pick that admin's context from a list), one transfer leg in a batch of its own (`settleSingleTransferLegNonIterated`), or both transfer legs of an exchange (`settleExchangeNonIterated`). Both transfer legs under one admin settle in one batch, because one allocation may carry a party's sides of both. Check the settle batch context of the transfer leg the submitter sends (`validateMakerSettleBatchContext`, `validateTakerSettleBatchContext`) |

As in cap-auctions, `cap-exchange-utils` defines no data types: every helper takes and returns types of `cap-exchange-v1`, of the Token Standard or of the standard library. The names follow [`NAMING.md`](../../NAMING.md): the noun after the verb says what a helper takes.

## 4. Not covered yet

- Admin action, where the maker is the admin of what it sends and creates it.
- An offer to any party, rather than to a named taker.
- `AllocationRequest`: an offer prefunded by both parties could ask the taker's wallet to allocate, so that a Token-Standard wallet funds it without app-specific code.

The example is [`examples/exchange/otc-offer`](../../examples/exchange/otc-offer/README.md).
