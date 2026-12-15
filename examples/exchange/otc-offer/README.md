<!-- SPDX-License-Identifier: Apache-2.0 -->

# OTC offer

A maker offers a taker an exchange of two assets: the maker sends 10 LOT and the taker 80 USD. The taker accepts, and the acceptance settles both transfer legs in one transaction, so neither party can end up with only one side of the exchange. The example has one template per way to settle. Each is a plain template that calls the building blocks of [cap-exchange](../../../docs/exchange/overview.md) in its choices.

| Template | The maker | The taker |
|---|---|---|
| `PrefundedOtcOffer` | Allocates its sides of both transfer legs before it offers | Allocates its sides from its wallet, then accepts with its allocations |
| `TransferOtcOffer` | Names the LOT holdings it sends from, and locks nothing | Accepts with its USD holdings: the acceptance transfers both transfer legs |
| `TakerTransferOtcOffer` | Allocates its side of the LOT transfer leg, so the LOT is locked | Accepts with its USD holdings: the acceptance transfers the USD, allocates the taker's LOT receipt and settles the LOT |
| `MakerTransferOtcOffer` | Names the LOT holdings it sends from, and locks nothing | Allocates its side of the USD transfer leg, then accepts: the acceptance transfers the LOT, allocates the maker's USD receipt and settles the USD |

Each template has an accept (the taker, before `acceptBefore`), a reject (the taker), a withdraw (the maker) and an expire (the maker or the taker, after `acceptBefore`). The acceptance of `PrefundedOtcOffer`:

```daml
    choice PrefundedOtcOffer_Accept : [Alloc.SettlementFactory_SettleBatchResult]
      with
        takerAllocations : [ContractId Alloc.Allocation]
        settleBatchContexts : [SettleBatchContext]
      controller taker
      do
        now <- getTime
        requireMet (validateIsOpen "the offer" (phaseAt now (acceptanceWindow acceptBefore)))
        makerAllocationViews <- fetchAllocations makerAllocations
        takerAllocationViews <- fetchAllocations takerAllocations
        settleExchangeNonIterated settlement settleBatchContexts exchange (makerAllocationViews <> takerAllocationViews)
```

An acceptance that takes contexts from the taker checks each against the exchange before it calls a registry, with the check named after the side the context serves (for example `validateTakerTransferContext`, `validateTakerReceiptContext`, `validateMakerSettleBatchContext`), as `TransferOtcOffer`, `TakerTransferOtcOffer` and `MakerTransferOtcOffer` do.

## Allocations and transfers

Both transfer legs are known when the maker offers, so every allocation carries exactly its party's sides and is not iterated. A party makes one allocation per admin and account of its sides. Allocations and contexts come as lists, and each states its own admin, as in the Token Standard.

The maker is the only executor of the settlement. The offer carries the maker's authority, so the acceptance settles, transfers the maker's LOT in `TransferOtcOffer` and `MakerTransferOtcOffer`, allocates the maker's receipt in `MakerTransferOtcOffer`, and accepts a transfer pending for the maker, without the maker submitting. The taker is not a stakeholder of the maker's allocations or holdings, so it receives them as disclosures before it accepts.

## Packages

```
examples/exchange/otc-offer/
├── README.md
└── templates/        cap-example-exchange-otc-offer-templates
    └── daml/Cap/Examples/Exchange/OtcOffer/
        ├── PrefundedOtcOffer.daml
        ├── TransferOtcOffer.daml
        ├── TakerTransferOtcOffer.daml
        └── MakerTransferOtcOffer.daml
```

Build it with `dpm build --all`. The demo and the ledger tests of the templates are to be written again for the current templates; `cap-exchange/tests` holds their placeholders.
