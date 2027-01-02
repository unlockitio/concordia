<!-- SPDX-License-Identifier: Apache-2.0 -->

# TransferLegs

How a template builds the transfer legs of an exchange, and groups them by admin

Module `Cap.Exchange.Utils.Common.TransferLegs`, in [`TransferLegs.daml`](../../../cap-exchange/utils/daml/Cap/Exchange/Utils/Common/TransferLegs.daml)

## What it is for

Used to build the two transfer legs of an exchange, and to group transfer legs by admin.
In the Token Standard a **transfer leg** moves an amount of one instrument from a sender account to a receiver account. Its type is `TransferLeg`:

```daml
data TransferLeg = TransferLeg with
    transferLegId : Text
    sender : Account
    receiver : Account
    amount : Decimal
    instrumentId : Text
    meta : Metadata
```

Transfer legs that settle by allocation settle in **batches**, one per admin. The type is `TransferLegBatches`:

```daml
type TransferLegBatches = Map Admin [TransferLeg]
```

## The exchange id

An `ExchangeId` is a `Text` that names one exchange among those that settle together. The helpers derive the transfer leg ids from it: `<exchangeId>/maker` and `<exchangeId>/taker`.

- **Each exchange of a settlement MUST have its own `ExchangeId`.** The Token Standard requires the transfer leg ids of a batch to be unique.
- **The parties MUST agree on the `ExchangeId` before they make exact allocations.** An exact allocation states the transfer legs that it settles, with their ids. An open allocation gets them at settlement.

## The helpers

### mkMakerSendingTransferLeg and mkTakerSendingTransferLeg

```daml
mkMakerSendingTransferLeg : ExchangeId -> Exchange -> TransferLeg
mkTakerSendingTransferLeg : ExchangeId -> Exchange -> TransferLeg
```

Each returns one transfer leg of the exchange:

| | `mkMakerSendingTransferLeg` | `mkTakerSendingTransferLeg` |
|---|---|---|
| `transferLegId` | `<exchangeId>/maker` | `<exchangeId>/taker` |
| `sender` | The maker's sending account | The taker's sending account |
| `receiver` | The taker's receiving account | The maker's receiving account |
| `amount`, `instrumentId`, `meta` | From `terms.makerSends` | From `terms.takerSends` |

### mkTransferLegBatches

```daml
mkTransferLegBatches : Map ExchangeId Exchange -> TransferLegBatches
```

Returns both transfer legs of every exchange, in one batch per admin. 

If the maker sends bonds and the taker sends USD, the result depends on their admins:

```daml
-- Two admins
Map.fromList [(bondAdmin, ["otc/maker"]), (usdAdmin, ["otc/taker"])]
-- One admin
Map.fromList [(admin, ["otc/maker", "otc/taker"])]
```

The example shows only the id of each transfer leg.

### mkMakerSendingTransferLegBatch

```daml
mkMakerSendingTransferLegBatch : ExchangeId -> Exchange -> TransferLegBatches
```

Returns one batch with only the transfer leg that the maker sends. Used in a choice where the taker sends by transfer.

- **The batch needs two allocations:** the maker's allocation to send, and the taker's **receipt**, an allocation to receive, which locks nothing.
- **Exact allocations for this batch MUST state only this transfer leg.** An allocation that also states the taker's transfer leg does not settle with this batch.

## Decisions

**The admin comes from the instrument in the terms.** Both parties agreed to the terms, and the submitter of the choice supplies the contexts. A template MUST NOT build the batches from the admins of the contexts. [Trust and checks](../deep-dives/trust-and-checks.md#the-admin-comes-from-the-exchange) describes what happens with a factory of another admin.

**All transfer legs under one admin settle in one batch.** A party that uses one account under that admin makes one exact allocation for both of its sides. A batch with one of the two transfer legs would not cover everything that the allocation states.

**`mkTransferLegBatches` takes a `Map`, and not a list.** A key cannot repeat in a map, so two exchanges cannot have the same `ExchangeId`.

## Limits

- **Id length.** The Token Standard limits a transfer leg id to 255 characters, and the helpers add 6. An `ExchangeId` MUST have at most 249. The module does not validate it.
- **Amounts.** The module does not validate that an amount is positive.

## Tests

| Function | Test | What it shows |
|---|---|---|
| `mkMakerSendingTransferLeg`, `mkTakerSendingTransferLeg` | `test_transferLegs` | Every field of both transfer legs |
| `mkMakerSendingTransferLegBatch` | `test_mkMakerSendingTransferLegBatch` | One batch, under the admin of what the maker sends |

These are in `cap-exchange/tests/unit`. `mkTransferLegBatches` has no unit test there. No test covers an exact allocation that states a transfer leg outside the batch.
