<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settle an exchange

How the acceptance of an offer settles both transfer legs, and why the maker allocates in advance

## The problem

A maker offers 10 bonds for 80 USD. When the taker accepts, the bonds and the USD must move in one transaction. The maker is not there to act at that moment: only the taker submits the acceptance. So the offer must already give the taker everything that the maker's part needs:

- **The authority of the maker.** The maker signs the offer contract, so a choice on it runs with the maker's authority.
- **The bonds.** They must still be available when the taker accepts. The maker locks them by **allocation**, a Token Standard contract that reserves holdings for one settlement.

The taker is there to act, so it can either lock the USD by allocation first, or transfer them as it accepts.

[Settlement in the Token Standard](../background/settlement.md) describes allocations, transfers and batches.

## How it works

The [OTC offer example](../../../examples/exchange/otc-offer/README.md) has one template for each way. In both, the maker and the taker are the **executors**, the parties whose authority a settlement needs. So neither of them can settle the other's allocations alone.

### Both parties lock what they send

`PrefundedOtcOffer`:

1. **The maker allocates.** It makes an allocation to send the bonds and one to receive the USD. If both instruments have the same admin and the maker uses one account, one allocation covers both.
2. **The maker creates the offer**, with the ids of its allocations.
3. **The taker allocates**, to send the USD and to receive the bonds.
4. **The taker accepts**, with the ids of its allocations. The acceptance does two things:
   - `fetchAllocations` fetches the allocations of both parties. The next step needs the admin and the account of each one, to put it in the right batch.
   - `settleExchanges` builds the two transfer legs from the terms and settles them, in one batch per admin.

### Only the maker locks what it sends

`MakerPrefundsTakerTransfersOtcOffer`:

1. **The maker allocates** to send the bonds. It needs no allocation for the USD, because the taker's transfer covers the receiver too.
2. **The maker creates the offer**, with the id of its allocation.
3. **The taker makes a receipt**, an allocation to receive the bonds, which locks nothing. The batch of the bonds needs an allocation from each side.
4. **The taker accepts**, with its receipt and the USD holdings it pays with. The acceptance does three things:
   - `fetchAllocations` fetches the maker's allocation and the taker's receipt.
   - `sendTakerLegAndExpectCompleted` transfers the USD to the maker, and aborts unless the transfer completes.
   - `settleTransferLegsInLastIteration` settles the bonds, with the allocations that `selectBatchAllocations` picks for them.

The registry must complete the transfer in one step. The acceptance has the authority of both parties and names both as actors of the transfer, and Canton Coin then completes it. The Splice test token V2 does not, so this template does not work with it for the USD.

### Ending an offer

- **The taker rejects.** `expectCancelAllocations` cancels the maker's allocations, which releases the bonds. Cancelling needs the authority of both executors, which the choice has.
- **The maker withdraws.** `expectWithdrawAllocations` withdraws the maker's allocations. The registry allows this for a committed allocation only after its settlement deadline.

## Why this way

### Antipattern: the acceptance spends the maker's holdings

An offer could name the maker's holdings instead of its allocations. The maker signs the offer, so the acceptance would have the authority to transfer them. Do not settle an exchange this way:

- **The holdings are not locked.** If the maker spends one of them, the acceptance aborts. If the taker allocated in advance, its USD stay locked for an offer that cannot settle.
- **The taker does not see the holdings.** The taker's participant cannot run a choice on a contract that it does not have, and the ids in the offer do not contain the contract.
- **The app must deliver a disclosure.** The maker reads each holding from its own participant, and the app sends it to the taker off-ledger. The Token Standard defines no API for this step.
- **The registry must complete the transfer in one step.** The Token Standard only recommends it.

With an allocation, the registry discloses the locked holdings to the party that settles.

The Token Standard does not forbid the pattern. It can fit a quote that is valid for a short time, if the maker must not lock its holdings and a failed acceptance is acceptable. The app must then run on both sides to deliver the disclosure. cap-exchange has no template or test for it.

### No allocation inside a choice that settles

A registry that needs several steps to create an allocation returns `Pending`, and the choice would have to abort. So every allocation, receipts included, exists before the choice that settles it.

A choice that settles nothing, such as the acceptance of an auction proposal, can create the allocations of the party that controls it with `allocateAndExpectCompleted`. The party then signs once. If the registry returns `Pending`, the choice aborts, and the party creates the allocation first.

### A pending transfer aborts

The sender of a pending transfer can withdraw it, so it does not count as paid. The choice cannot accept the transfer itself in the same transaction, because the registry serves the context to accept a transfer only after that transfer exists. A workflow that keeps a pending transfer calls `transferAs` without `expectTransferCompleted`.

## Exact and open allocations

`Cap.Exchange.Utils.Common.Allocations` specifies two kinds of allocation. Both are committed, and their settlement deadline is the `settleBefore` that the app passes.

- **An exact allocation** states its transfer leg sides, and settles once with exactly those. The OTC offers use it, because the terms are known when the parties allocate.
- **An open allocation** is made before its transfer legs are known, such as for an offer to any taker or an auction bid. It reserves an amount per instrument, and gets its transfer leg sides at settlement. An **open receipt** reserves nothing.

An open allocation ends in one of two ways:

- **It settles for the last time** (`mkFinalizedAllocationBatchesInLastIteration`). The registry releases what it did not send.
- **It continues** (`mkFinalizedAllocationBatchesReservingRemainder`). The settlement creates a new allocation that reserves the rest. `settleBatches` settles both kinds together.

Two rules apply to open allocations:

- **Request a new context before each settlement.** The context can disclose the holdings that an allocation locks. A settlement that continues an allocation archives those holdings and locks new ones, so a submission with the earlier disclosures fails.
- **Use one open allocation per account and admin in a batch.** Two would both get the same transfer leg sides, and the registry aborts.

## What you can rely on

| Guarantee | What ensures it | Test in `cap-exchange/tests/ledger` |
|---|---|---|
| Both transfer legs settle, or neither does | They are in one transaction, and every step aborts it on failure | `test_settleByAllocation_twoAdmins`, `test_settleByTransferAndAllocation_completes` |
| A missing allocation stops the settlement | The registry's batch | `test_settleByAllocation_missingAllocation` |
| An offer does not settle after `settleBefore` | The deadline of every allocation and transfer | `test_settleByAllocation_afterSettleBefore`, `test_settleByTransferAndAllocation_afterSettleBefore` |
| A reject does not cancel an allocation of another settlement | `expectCancelAllocations` | `test_settleByAllocation_cancelWithAllocationOfOtherTrade` |

**An offer does not prove that its allocations are valid.** The maker can create it with an allocation that is missing, not committed or for other terms. The acceptance then aborts. The taker's client checks the allocations before it accepts.

**A Canton Coin allocation can expire before `settleBefore`**, because it lasts at most 90 days by default.

## Next steps

- [Trust and checks](trust-and-checks.md): what cap-exchange checks, and why a context states no admin.
- [Modules](../modules/overview.md): the helpers of each step.
- [Settling auction exchanges](../../cap-auctions/background/settlement.md): how an auction settles at the close and at a claim.
