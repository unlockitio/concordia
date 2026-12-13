# To add to the auction docs

Points on cap-auctions that the docs do not cover yet.

## Choice contexts are fetched before the legs exist

A Token Standard factory choice takes a **choice context** in `extraArgs`: the
registry contracts that the choice reads. Before it submits, the submitter
requests it from the registry's HTTP API, which builds it from the choice
arguments in the request.

A closing that settles in its own transaction, such as `SingleLotAuction_Close`
in the sealed example, computes the legs on ledger. Its submitter therefore
requests the `SettlementFactory_SettleBatch` context of each registry before
the legs exist. The same holds for the `AllocationFactory_Allocate` context of
the receipts that a closing or a claim creates. A claim's submitter is the
claimant.

What the request must contain depends on the registry:

- **Canton Coin.** The context does not depend on the accounts. The allocate
  context holds `ExternalPartyAmuletRules` and the `ExternalPartyConfigState`,
  so one context serves every receiver. The settle context adds the
  `LockedAmulet` of each allocation in the request's `allocations`. The request
  must list every allocation created before the outcome. A receipt created at
  settlement locks no amulet, so it needs no entry. Scan limits the number of
  legs, parties and allocations in the request (`validateSettleBatch`).
- **TestTokenV2.** The context holds the `AccountConfig` of each account with a
  provider: of the accounts on the legs for a settlement, and of the authorizer
  for an allocation. The token aborts when such an account is missing from
  the context. The settle request must therefore put every account of the
  auction on a placeholder leg, as `getSettleBatchContextsUnder`
  (`cap-auctions/tests/ledger`) does.

Two gaps remain:

- **One allocate context per admin.** `allocateAtSettlement` takes
  `Map Admin AllocateContext`, so all receipts under an admin share one
  context. Under TestTokenV2 that context holds the config of one authorizer
  only, and a receipt into another account with a provider aborts. No test
  covers this case. The comment of `getAllocateContexts` says that one context
  per admin serves every account, which holds for Canton Coin but not for
  TestTokenV2.
- **No `Settlement` template.** Resolving into a `Settlement` contract first
  would let the executor request each context with the real legs of its
  batches. The `SettlementV1` interface exists, but no template implements it
  yet ([0049](../decisions/auctions.md#0049-bids-and-the-principal-hold-allocations-not-fundings)).
