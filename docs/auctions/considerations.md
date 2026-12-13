# To add to the auction docs

Points on cap-auctions that the docs do not cover yet.

## Settle contexts are fetched before the legs exist

A closing that settles in its own transaction, such as `SingleLotAuction_Close` in the sealed example, computes the legs on ledger, so the executor fetches each registry's `SettlementFactory_SettleBatch` context before the legs are known. The same holds for the `AllocationFactory_Allocate` context of a receiving allocation that the closing or a claim creates. Registries that build the context from the accounts on the legs, such as TestTokenV2 for accounts with a provider, then leave out what settlement needs and the settlement aborts. The executor must request the context for every account that has an allocation, or resolve into a `Settlement` contract first and fetch the context with the real legs from its batches.
