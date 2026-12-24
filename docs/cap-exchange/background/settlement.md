<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settle an exchange

How allocations and transfers settle the two transfer legs of an exchange, and which choices of a template take which steps

A template settles an exchange in one choice, such as the taker's acceptance of an offer. That choice must authorize all four **transfer leg sides** (`TransferLegSide`) of the exchange: the sender and the receiver of each of the two transfer legs. The way each side is authorized depends on who submits the choice, on whether the party sends or receives, and on what each registry returns.

## Ways to authorize a transfer leg side

The Token Standard V2 gives four ways:

| Way | What it is | When the party authorizes |
|---|---|---|
| Allocation made in advance | `AllocationFactory_Allocate` before the settling choice. A sending allocation locks the holdings it needs. | Before the settling choice |
| Allocation made at settlement | `AllocationFactory_Allocate` inside the settling choice. | In the settling choice |
| Transfer | `TransferFactory_Transfer` moves holdings to the receiver, outside any batch. It authorizes both sides of the transfer leg. | In the settling choice |
| Admin action | The party is the admin of the instrument and creates or archives the holdings itself. | In the settling choice |

cap-exchange supports allocations made in advance and transfers. It does not allocate inside a choice: a registry that needs several steps to create an allocation leaves it `Pending`, and the choice aborts. A receipt, which locks nothing, is also made in advance. Admin action is not supported yet.

The executors of the settlement settle allocations with `SettlementFactory_SettleBatch`, once per admin. The batches of several admins can run in one transaction. The default implementation in `splice-token-standard-utils` aborts with "missing authorizations" unless every transfer leg side in the batch has an allocation.

**Both sides of a transfer leg use the same way.** When the sender allocates, the receiver allocates too, because the batch requires an allocation for every side. When the sender transfers, the transfer covers the receiver's side.

## Sending and receiving

**A sender locks holdings.** A sender can transfer in the settling choice only if the choice carries its authority. A party that does not submit the choice carries its authority only through a contract it signs, such as the maker's offer. If such a sender does not allocate in advance, it can spend its holdings before the choice runs, and the choice aborts. So the party that does not submit allocates in advance ([Antipattern](#antipattern-the-submitter-spends-the-other-partys-holdings)).

**A receiver locks nothing.** Its receipt is an allocation that reserves nothing, and it makes the receipt in advance, before the settling choice.

## What the registry returns

`AllocationFactory_Allocate` and `TransferFactory_Transfer` return `Completed`, `Pending` or `Failed`. A `Pending` result needs an approval in a later transaction. Registries differ:

| Registry | Allocate | Transfer |
|---|---|---|
| Canton Coin | Accepts only basic accounts (an owner, no provider, an empty id) and returns `Completed` | `Completed` when the receiver has a `TransferPreapproval` or is among the actors. Otherwise `Pending` until the receiver accepts |
| Splice test token V2 (CIP-0112 accounts) | `Completed` when the actors include every account party that must approve. Otherwise `Pending` until they approve | Accepts only the sender's account parties as actors, and rejects the receiver. `Pending` until the receiver's account accepts |
| V1 registries | One transfer leg per allocation, with the receiver fixed when it is created. No iterated settlement | Depends on the registry |

These facts have four consequences:

- **A settling choice settles or aborts.** A choice that carries the receiver's authority passes the receiver as an actor of `TransferFactory_Transfer`, together with the sender. A V2 registry SHOULD then complete the transfer in one step. Canton Coin does, without a preapproval. The test token V2 rejects the receiver as an actor. A choice that settles by transfer does not run on it. `sendTakerLegNowAndExpectCompleted` does this, and aborts unless the transfer completed. A registry that still leaves the transfer pending, for example because the provider of an account must approve, aborts the choice. The choice does not accept a pending transfer in the same transaction: the registry serves the context of `TransferInstruction_Accept` for an existing instruction only, and the instruction does not exist before the transaction.
- **A pending transfer does not count as paid.** The sender can withdraw it. A workflow that keeps a pending transfer, instead of aborting, calls `transferNowAs` without `expectTransferCompleted`, and stores the pending transfer in a contract of its own.
- **An allocation made in advance lasts until the registry's `expiresAt`.** Canton Coin sets it to the earlier of the settlement deadline and the creation time plus `tokenStandardMaxTTL`, which is 90 days by default. A workflow that settles later than that cannot use Canton Coin allocations made in advance.
- **A V1 registry cannot lock an amount for a receiver who is not known yet**, because the receiver of a V1 allocation is fixed when it is created.

## Batches and allocations

A batch settles the transfer legs of one admin. So:

- **Two admins give two batches.** Each party then makes at least two allocations, one per admin.
- **Both transfer legs under one admin settle in one batch.** A party that uses one account under that admin makes one allocation with both its sides. Settling consumes the allocation, so a batch of one transfer leg would not cover all that the allocation authorizes.
- **One admin and two accounts give one batch and two allocations** from the same party.
- **Several exchanges can settle in one batch per admin.** Their `ExchangeId`s keep the transfer leg ids distinct. `settleExchanges` takes them as a `Map ExchangeId Exchange`.

The acceptance does not check the allocations against the exchange. The registry's batch checks that they are for the settlement and cover exactly the transfer legs, and aborts otherwise ([Trust and checks](trust.md#what-the-registries-check)).

### Exact and open allocations

`Common.Allocations` builds two kinds of allocation specification. Both are committed and due by the settlement deadline.

- **An exact allocation** states its authorizer's sides of transfer legs that are known when it is made, and has iterated settlement disabled (`nextIterationFunding = None`). It settles once, with exactly those sides. A receipt of a known transfer leg is an exact allocation with the receiver side only.
- **An open allocation** is made before its transfer legs are known, such as for an offer to any taker or an auction bid. It states no transfer leg sides and reserves funding by instrument (`nextIterationFunding = Some funding`). When it settles, the executors add its authorizer's sides. An open receipt reserves nothing.

An open allocation settles in its last iteration (`settleTransferLegsInLastIteration`), and the registry releases what it did not send. Or it continues in a next iteration that reserves the remainder, what it reserved and did not send, for a later settlement. The choice finalizes it with `mkFinalizedAllocationBatchesReservingRemainder` and the allocations that end with `mkFinalizedAllocationBatchesInLastIteration`, then settles both with `settleBatches`. Request the settle batch context again before each settlement of the next iteration. The registry can disclose the holdings that the allocations lock with the context, and a settlement with a next iteration archives those holdings and locks new ones. A submission with the disclosures of an earlier context fails. The registry aborts if an account has two open allocations under one admin in a batch, because both get the same sides.

## The two ways an OTC offer settles

[`examples/exchange/otc-offer`](../../../examples/exchange/otc-offer/README.md) has one template per combination. In each, the maker offers to a named taker and signs the offer, and the taker's acceptance carries the authority of both. The executors of the settlement are the maker and the taker, so neither party can settle the other's allocations alone.

| Template | The maker sends by | The taker sends by | The acceptance calls |
|---|---|---|---|
| `PrefundedOtcOffer` | Allocation in advance | Allocation in advance | `fetchAllocations`, `settleExchanges` |
| `MakerPrefundsTakerTransfersOtcOffer` | Allocation in advance, with the taker's receipt made in advance | Transfer from its holdings | `sendTakerLegNowAndExpectCompleted`, `selectBatchAllocations`, `settleTransferLegsInLastIteration` |

`MakerPrefundsTakerTransfersOtcOffer` has the shape of a claim in a Dutch auction: what the maker sends is locked, and the taker pays as it claims.

### Ending an offer

Each template also has a reject, which the taker exercises, and a withdraw, which the maker exercises.

- **Reject** cancels the maker's allocations with `expectCancelAllocations`. It carries the authority of both executors, the taker's as controller and the maker's as signatory, which the Token Standard's default actions require for `Allocation_Cancel`.
- **Withdraw** withdraws the maker's allocations with `expectWithdrawAllocations`. The registry allows the withdrawal of a committed allocation only after its settlement deadline.

The acceptance has no deadline of its own. Every allocation and transfer of the exchange has the deadline `settleBefore`, and from then on the registry rejects the acceptance.

## Antipattern: the submitter spends the other party's holdings

An offer can name the maker's input holdings instead of its allocations. The maker signs the offer, so the taker's acceptance has the authority to transfer those holdings. Do not settle a trade this way, whether the taker sends by transfer or by allocation:

- **The taker does not see the holdings.** The stakeholders of a holding are its owner and its admin. The taker's participant cannot run a choice on a contract that it does not have, and the contract ids in the offer do not give it the content.
- **The app must deliver a disclosure.** The maker reads the created event blob of each holding from its own participant, and the app sends it to the taker off-ledger. The Token Standard defines no API for this step. Canton Coin's transfer factory API does not disclose the input holdings. The blob shows the taker the owner and the amount of each holding.
- **The holdings are not reserved.** If the maker spends or merges one of them, the acceptance fails. If the taker allocated in advance, its holdings stay locked for an offer that cannot settle.
- **The registry must complete the transfer in one step.** The Token Standard only recommends it (SHOULD), when the actors include every party that must authorize the transfer. The test token V2 does not.

**Use allocations for what the maker sends.** The allocation locks the holdings, and the registry discloses the locked holdings with the settle batch context. The taker then allocates (`PrefundedOtcOffer`), or transfers its own holdings, which it sees (`MakerPrefundsTakerTransfersOtcOffer`).

The Token Standard does not forbid the pattern. It can fit a quote that is valid for a short time, when all of these hold: the maker must not lock its holdings, a failed acceptance is acceptable, and the app runs on both sides to deliver the disclosure. cap-exchange has no template or test for it.

## Next steps

- [Trust and checks](trust.md): what the registries check, and why a context states no admin.
- [Modules](../modules.md): the helpers of each step.
- [Settling auction exchanges](../../cap-auctions/background/settlement.md): how an auction applies these ways at the close and at a claim.
