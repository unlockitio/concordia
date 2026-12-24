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
  the context. The settle request must therefore contain transfer legs with
  every such account. The operator sees the bids, so it can clear them with
  the functions that the close uses and send the resulting transfer legs, as
  `requestSealedCloseContexts` (`cap-auctions/testing`) does. Extra accounts
  are harmless: the token fetches every config in the context and only
  requires those it needs.
  Because the allocate context depends on the authorizer, the choices that
  allocate at settlement take one context per account under each admin,
  `Map (Admin, Account) AllocateContext`, which `getAllocateContexts`
  requests per account.

One gap remains:

- **No `Settlement` template.** Resolving into a `Settlement` contract first
  would let the executor request each context with the real legs of its
  batches. The `SettlementV1` interface exists, but no template implements it
  yet.
