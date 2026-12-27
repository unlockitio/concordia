<!-- SPDX-License-Identifier: Apache-2.0 -->

# Settlement in the Token Standard

How the Canton Token Standard V2 moves tokens between parties, by allocation or by transfer

The Token Standard is a set of Daml interfaces that token apps implement, so that wallets and other apps can use any token in the same way. Version 2 is specified in [CIP-0112](https://github.com/canton-foundation/cips/blob/main/cip-0112/cip-0112.md).

- **Holding.** A contract that records an amount of a token that a party owns.
- **Instrument.** A kind of token, such as USD.
- **Registry and admin.** The registry is the app that administers an instrument. The admin is the party that represents the registry.
- **Transfer leg.** One movement of an amount of an instrument from a sender to a receiver. It has two **sides**, the sender's and the receiver's.

For example, Alice sells 10 bonds to Bob for 80 USD. The trade has two transfer legs: 10 bonds from Alice to Bob, and 80 USD from Bob to Alice. Alice has one side of each transfer leg, and so does Bob.

## Ways to authorize a transfer leg side

Tokens such as Canton Coin move only when both the sender and the receiver authorize it. A party can authorize its side in four ways:

| Way | What happens | When the party authorizes |
|---|---|---|
| Allocation made in advance | The party exercises `AllocationFactory_Allocate`, which creates an **allocation**: a contract that approves its side for one settlement. | Before the settlement |
| Allocation made at settlement | The same, inside the transaction that settles. | In the settlement |
| Transfer | `TransferFactory_Transfer` moves the holdings of the sender to the receiver. A completed transfer covers both sides. | In the settlement |
| Admin action | The party is the admin of the instrument, and creates or archives the holdings itself. | In the settlement |

**Both sides of a transfer leg use the same way.** When the sender allocates, the receiver allocates too, because a settlement by allocation needs an allocation for every side. When the sender transfers, the receiver needs no allocation.

## Sending and receiving

**An allocation to send locks holdings.** The sender cannot spend them while they are locked. A **committed** allocation stays locked until it settles, the executors cancel it, the admin expires it or its settlement deadline passes. The party that made an allocation that is not committed can withdraw it at any time.

**An allocation to receive locks nothing.** It only approves the receipt, and is called a **receipt** in these docs.

If one party both sends and receives an instrument in one allocation, the registry should lock only the net amount.

## Settling allocations

An allocation names a settlement and its **executors**, the parties that settle it. The executors settle with `SettlementFactory_SettleBatch`, which settles a **batch**: transfer legs of one admin, with the allocations for them.

- **The registry checks the batch.** The allocations must be for this settlement and cover exactly its transfer legs. Otherwise the transaction aborts, and nothing moves.
- **Two admins need two batches.** If the bonds and the USD have different admins, one transaction settles two batches. Alice and Bob then make two allocations each, one per admin.
- **One admin needs one batch.** If the bonds and the USD have the same admin, one batch settles both transfer legs. A party that uses one account makes one allocation, with both its sides.
- **An allocation belongs to one account.** A party that sends from one account and receives in another makes two allocations, even under one admin.

### Iterated settlement

By default, an allocation states its transfer leg sides when it is created, and settles once with exactly those sides.

An allocation can instead enable **iterated settlement**. It then reserves an amount per instrument, and the executors add the transfer leg sides when they settle. This suits a trade whose terms are not known yet, such as a bid in an auction. At each settlement, the executors either end the allocation, which releases what is left, or reserve an amount for a next settlement. In that case, the settlement creates a new allocation.

## What the registry returns

`AllocationFactory_Allocate` and `TransferFactory_Transfer` return `Completed`, `Pending` or `Failed`. A `Pending` result needs an approval in a later transaction. Registries differ:

| Registry | Allocate | Transfer |
|---|---|---|
| Canton Coin | `Completed`. Accepts only basic accounts, which have an owner, no provider and an empty id | `Completed` if the receiver has a `TransferPreapproval` or authorizes the transfer together with the sender. Otherwise `Pending` until the receiver accepts |
| Splice test token V2, an example registry with configurable accounts | `Completed` if every party that must approve for the account authorizes it. Otherwise `Pending` | `Pending` until the receiver's account accepts. Only the parties of the sender's account can start it |
| Registries of Token Standard V1 | One transfer leg per allocation, with the receiver fixed at creation. No iterated settlement | Depends on the registry |

- **A pending transfer is not a payment.** The sender can withdraw it.
- **Completion in one step is a recommendation.** The Token Standard says that a registry SHOULD complete a transfer in one step when everyone who must authorize it does so.
- **An allocation can expire before its deadline.** Canton Coin sets the expiry to the settlement deadline or to `tokenStandardMaxTTL` after the creation, whichever is earlier. `tokenStandardMaxTTL` is 90 days by default.
- **With V1, the receiver must be known first.** A V1 allocation cannot lock tokens for a receiver that is not known yet.
