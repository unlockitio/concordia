<!-- SPDX-License-Identifier: Apache-2.0 -->

# OTC offer

A maker offers a taker an exchange of two assets: the maker sends 10 LOT and the taker 80 USD. The taker accepts, and the acceptance settles both transfer legs in one transaction, so neither party can end up with only one side of the exchange. The example has one template per way to settle. Each is a plain template that calls the building blocks of [cap-exchange](../../../docs/exchange/overview.md) in its choices.

| Template | The maker | The taker |
|---|---|---|
| `PrefundedOtcOffer` | Allocates its sides of both transfer legs before it offers | Allocates its sides from its wallet, then accepts with its allocations |
| `TransferOtcOffer` | Names the LOT holdings it sends from, and locks nothing | Accepts with its USD holdings: the acceptance transfers both transfer legs |
| `TakerTransferOtcOffer` | Allocates its side of the LOT transfer leg, so the LOT is locked | Accepts with its USD holdings: the acceptance transfers the USD, allocates the taker's LOT receipt and settles the LOT |
| `MakerTransferOtcOffer` | Names the LOT holdings it sends from, and locks nothing | Allocates its side of the USD transfer leg, then accepts: the acceptance transfers the LOT, allocates the maker's USD receipt and settles the USD |

Each template has an accept (the taker), a reject (the taker) and a withdraw (the maker). In `PrefundedOtcOffer` and `TakerTransferOtcOffer`, the reject cancels the maker's allocations with the authority of both executors, and the withdraw withdraws them, which the registry allows for a committed allocation only after its settlement deadline. A template has no fields for the maker and the taker: it takes them from the owners of the accounts in the exchange (`expectSameOwner exchange.makerAccounts`). The acceptance has no deadline of its own. From `settleBefore` on, the registry rejects it, because every allocation and transfer of the exchange has that deadline. The acceptance of `PrefundedOtcOffer`:

```daml
    choice PrefundedOtcOffer_Accept : [Alloc.SettlementFactory_SettleBatchResult]
      with
        takerAllocations : [ContractId Alloc.Allocation]
        settleBatchContexts : [SettleBatchContext]
      controller expectSameOwner exchange.takerAccounts
      do
        allocationViews <- fetchAllocations (makerAllocations <> takerAllocations)
        settleExchangeNonIterated settlement settleBatchContexts exchange allocationViews
```

The taker supplies every context, so each acceptance checks the context of the USD transfer leg against the admin of USD in the exchange before it calls a registry. The acceptances of `TransferOtcOffer` and `TakerTransferOtcOffer` check the taker's transfer context (`validateTakerTransferContext`). The acceptance of `MakerTransferOtcOffer` checks the context of the batch that settles the USD (`validateTakerSettleBatchContext`), and that of `PrefundedOtcOffer` takes the context of each batch by the admins in the exchange. The acceptances of `TakerTransferOtcOffer` and `MakerTransferOtcOffer` also check the context of the receipt they allocate (`validateTakerReceiptContext`, `validateMakerReceiptContext`). The other contexts of the LOT transfer leg need no check: the maker's holdings or allocation fix its admin.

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

Build it with `dpm build --all`. The ledger tests of the templates are in `cap-exchange/tests/ledger`; run them with `dpm test --package-root cap-exchange/tests/ledger`. The demo is to be written again for the current templates.
