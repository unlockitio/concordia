<!-- SPDX-License-Identifier: Apache-2.0 -->

# OTC offer

A maker offers a taker an exchange of two assets: the maker sends 10 LOT and the taker 80 USD. The taker accepts, and the acceptance settles both transfer legs in one transaction, so neither party can end up with only one side of the exchange. The example has one template per way to settle. Each is a plain template that calls the building blocks of [cap-exchange](../../../docs/cap-exchange/overview.md) in its choices.

| Template | The maker | The taker |
|---|---|---|
| `PrefundedOtcOffer` | Allocates its sides of both transfer legs before it offers | Allocates its sides from its wallet, then accepts with its allocations |
| `MakerPrefundsTakerTransfersOtcOffer` | Allocates its side of the LOT transfer leg, so the LOT is locked | Allocates its receipt of the LOT, then accepts with the receipt and its USD holdings: the acceptance transfers the USD and settles the LOT |

Each template has an accept (the taker), a reject (the taker) and a withdraw (the maker). The reject cancels the maker's allocations with the authority of both executors. The withdraw withdraws them, which the registry allows for a committed allocation only after its settlement deadline. A template has no fields for the maker and the taker: it takes them from the owners of the accounts in the exchange (`expectSameOwner exchange.makerAccounts`). The acceptance has no deadline of its own. From `settleBefore` on, the registry rejects it, because every allocation and transfer of the exchange has that deadline. The acceptance of `PrefundedOtcOffer`:

```daml
    choice PrefundedOtcOffer_Accept : [(ContractId Alloc.Allocation, Alloc.AllocationResult)]
      with
        takerAllocations : [ContractId Alloc.Allocation]
        settleBatchContexts : Map Admin SettleBatchContext
      controller expectSameOwner exchange.takerAccounts
      do
        allocationViews <- fetchAllocations (makerAllocations <> takerAllocations)
        settleExchanges settlement settleBatchContexts (Map.fromList [("otc", exchange)]) allocationViews
```

The taker supplies every context, and a context does not state its admin. The acceptance takes the admin of each transfer and batch from the instruments in the exchange, so the factory of another admin's registry rejects it. For example, the taker cannot pay with the USD of a registry it runs ([Trust and checks](../../../docs/cap-exchange/deep-dives/trust-and-checks.md#the-admin-comes-from-the-exchange)). If the taker's receipt is under another admin, it is not in the batch of the LOT transfer leg, and the registry aborts the batch.

## Allocations and transfers

Both transfer legs are known when the maker offers, so every allocation carries exactly its party's sides and is not iterated. The exchange's `ExchangeId` is `"otc"`, so its transfer legs are `"otc/maker"` and `"otc/taker"`, and every allocation states these ids in its transfer leg sides. A party makes one allocation per admin and account of its sides. Allocations and contexts come as lists, and each states its own admin, as in the Token Standard.

The maker and the taker are the executors of the settlement, so neither can settle the other's allocations alone. The offer carries the maker's authority and the taker controls the acceptance, so the acceptance settles with the authority of both, without the maker submitting. With the same authority, the acceptance of `MakerPrefundsTakerTransfersOtcOffer` makes the maker, who receives the USD, an actor of the transfer. No acceptance creates an allocation: the parties create every allocation, receipts included, from their wallets.

The executors are observers of every allocation of the settlement, so the taker sees the maker's allocations. It does not see the holdings that they lock, which the registry discloses with the settle batch context. No template transfers holdings that the offer names, which is an [antipattern](../../../docs/cap-exchange/deep-dives/settling-an-exchange.md#antipattern-the-acceptance-spends-the-makers-holdings).

## Packages

```
examples/exchange/otc-offer/
├── README.md
├── templates/        cap-example-exchange-otc-offer-templates
│   └── daml/Cap/Examples/Exchange/OtcOffer/
│       ├── PrefundedOtcOffer.daml
│       └── MakerPrefundsTakerTransfersOtcOffer.daml
└── demo/             cap-example-exchange-otc-offer-demo
    └── daml/Cap/Examples/Exchange/OtcOffer/
        ├── Backend.daml   Prepares each acceptance: contexts and disclosures
        └── Demo.daml      One script per template
```

Build it with `dpm build --all`. Run the demo with `dpm test --package-root examples/exchange/otc-offer/demo`. It settles one exchange with each template, of 30.5 EUR for 200.25 Amulet.

The templates have no other tests: the demo does not run a reject, a withdraw or a failure. The helpers that they call are tested in `cap-exchange/tests/ledger`, with test templates.
