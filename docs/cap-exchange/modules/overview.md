<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange modules

What each module of cap-exchange is for, and when a template uses it

A **module** is one Daml source file. This page says what each module of cap-exchange is for. The modules of `cap-exchange-utils`, the helpers that a template calls, also get a page each:

| Module | What it does | Page |
|---|---|---|
| `Accounts` | Finds the maker and the taker from their accounts, and checks the accounts | [Accounts](accounts.md) |
| `TransferLegs` | Builds the two transfer legs of an exchange, and groups them by admin | Not written yet |
| `Allocations` | Describes, fetches, withdraws and cancels allocations | Not written yet |
| `Transfers` | Sends a transfer leg by transfer | Not written yet |
| `Settlement` | Settles transfer legs by allocation | Not written yet |

Their full names start with `Cap.Exchange.Utils.Common.`.

## How the helpers work together

A maker offers 10 bonds for 80 USD, and both parties lock what they send:

1. **The parties allocate.** `Allocations` describes the allocations that the wallet of each party creates.
2. **The maker creates the offer.** `Accounts` gives the template its signatory, the maker, and its observer, the taker.
3. **The taker accepts.** `Allocations` fetches the allocations of both parties. `Settlement` settles them, and uses `TransferLegs` to build the transfer legs from the terms.
4. **If the offer ends without a trade,** `Allocations` cancels or withdraws the maker's allocations.

If the taker sends by transfer instead, `Transfers` sends the USD in step 3, and `Settlement` settles only the bonds. [Settle an exchange](../deep-dives/settling-an-exchange.md) describes both ways.

`cap-exchange-utils` defines no data types. Its functions use the types of `cap-exchange-v1`, the Token Standard and the standard library. The checks return `Unmet` of cap-core, a list of messages. The `-- |` comments in the code document each function, and [`NAMING.md`](../../../NAMING.md) explains the names.

## cap-exchange-v1

### Cap.Exchange.ExchangeV1

The types of an exchange. Templates store them, and choices pass them to the helpers.

- **`Exchange`** holds the terms and both parties' accounts. Its two transfer legs follow from it.
- **`ExchangeTerms`** holds what the maker sends and what the taker sends, each a `Sending`: an instrument, an amount and the `meta` of the transfer leg. The registry's batch compares each allocation's transfer leg sides with the transfer legs, `meta` included, so the parties agree on `meta` with the terms.
- **`Accounts`** holds the account a party sends from and the account it receives in.
- **`TransferContext`**, **`AllocateContext`** and **`SettleBatchContext`** hold a factory and the extra arguments to call it. The first two also hold the `requestedAt` of the request to the registry. They state no admin ([Trust and checks](../deep-dives/trust-and-checks.md#the-admin-comes-from-the-exchange)).
- **`TransferLegBatches`**, **`AllocationBatches`** and **`FinalizedAllocationBatches`** hold the transfer legs and allocations grouped by admin, one batch each.

The terms and the accounts are separate types because a workflow can fix them at different times. An offer to any taker, a request for quote or an auction fixes the terms and the maker's accounts before the taker is known, and builds the `Exchange` when it is.

## cap-exchange-utils

A template calls these helpers to settle an exchange and to withdraw or cancel its allocations. The functions that build allocation specifications are pure. An app uses them before the settlement, to state which allocations a wallet creates. A choice can also use them, to check the allocations it fetches.

### Cap.Exchange.Utils.Common.Accounts

Finds the maker and the taker from the owners of their accounts, so that a template needs no field for them. Checks that the accounts of the parties are distinct, or that a party owns the accounts that it passes. [Accounts](accounts.md) describes each function and the decisions.

### Cap.Exchange.Utils.Common.TransferLegs

Builds the two transfer legs of an exchange from its `ExchangeId` (`mkMakerSendingTransferLeg`, `mkTakerSendingTransferLeg`). Groups the transfer legs of one or more exchanges by the admin of their instrument (`mkTransferLegBatches`). `mkMakerSendingTransferLegBatch` builds the batch of the transfer leg that the maker sends, for a choice where the taker sends its own by transfer. Every function is pure. A template uses it when it settles transfer legs one by one. `settleExchanges` calls it internally.

### Cap.Exchange.Utils.Common.Allocations

Works with the allocations of a party.

- **Fetch.** `fetchAllocations` fetches allocations with their views, for the settlement helpers.
- **Specify.** The `mk…Specification` functions build the allocation specifications that a wallet creates allocations from. They build exact allocations for known transfer legs, open allocations for transfer legs not known yet, and open receipts. [Settle an exchange](../deep-dives/settling-an-exchange.md#exact-and-open-allocations) describes the two kinds.
- **Allocate.** `allocateAndExpectCompleted` creates an allocation inside a choice that settles nothing, with the authority of the party that controls it. It aborts if the registry leaves the allocation pending.
- **End.** `expectWithdrawAllocations` withdraws a party's allocations. `expectCancelAllocations` cancels them as the executors, and aborts if one is for another settlement. `expectCancelNotSettledAllocations` cancels those that a settlement did not settle.

A registry that needs several steps to create an allocation leaves it pending. So every allocation, receipts included, exists before the choice that settles it.

### Cap.Exchange.Utils.Common.Transfers

Sends a transfer leg by transfer, outside any batch. The transfer covers both sides of the transfer leg. The functions take the transfer leg and its instrument. The submitter requests the `TransferContext` with the same actors.

Two functions abort unless the transfer completed, and differ in the actors of the transfer:

- `sendTransferLegAsSenderAndExpectCompleted` transfers with the sender as the only actor, for a choice that carries only the sender's authority. The registry must hold the receiver's consent already: in Canton Coin, a `TransferPreapproval`.
- `sendTransferLegAsSenderAndReceiverAndExpectCompleted` transfers with the sender and the receiver as actors, so that the registry completes the transfer in one step. For a choice that carries both parties' authority.

`sendTakerLegAndExpectCompleted` transfers the taker's transfer leg of an exchange with the taker and the maker as actors. It takes the transfer leg and its instrument from the exchange, and calls the second function.

The functions run two steps, which are also exported:

- `transferAs` transfers with the actors that the caller passes, and returns the registry's result as it is. A choice that keeps a pending transfer in a contract of its own calls it alone.
- `expectTransferCompleted` aborts unless the transfer completed.

The transfer takes its `requestedAt` from the `TransferContext`: the time that the submitter gave the registry when it requested the context. The functions do not call `getTime`, which would limit the time between preparing and submitting the transaction to 1 minute by default (`ledgerTimeRecordTimeTolerance`). The registry checks `requestedAt`. Canton Coin requires it to be in the past 24 hours.

### Cap.Exchange.Utils.Common.Settlement

Settles transfer legs by allocation, one batch per admin.

- `selectBatchAllocations` picks the allocations of each batch: those under its admin whose account is on its transfer legs.
- `mkFinalizedAllocationBatchesInLastIteration` finalizes the allocations that end with the settlement. `mkFinalizedAllocationBatchesReservingRemainder` finalizes open allocations so that each continues in a next iteration that reserves the remainder: what it reserved minus what it sends.
- `settleExchanges` settles the transfer legs of one or more exchanges with the allocations of every party. It is the function that a template that settles only by allocation calls.
- `settleTransferLegsInLastIteration` settles transfer legs grouped by admin. Each open allocation settles in its last iteration, and the registry releases what it reserved and did not send.
- `settleBatches` settles finalized allocations, one batch per admin. A workflow that uses an open allocation again later finalizes the allocations that continue one way and those that end the other way, and settles both with it.
- `settleBatch` settles one Token Standard batch, with allocations that the caller finalizes. A Dutch auction settles the lot of each bid with it.

## cap-exchange-testing

### Cap.Exchange.Testing.Wallet

What a party's wallet does, in addition to Splice's `WalletClientV2`.

- `allocateWithSpecifications` creates one allocation per allocation specification, and fails unless each allocation completes. For an account whose provider must approve, call Splice's `allocateV2`, which returns the pending instruction.

### Cap.Exchange.Testing.Backend

What the app backends of exchanges and auctions do before a party submits. The functions are in the order of the flow. They take the `MultiRegistry`, not an `ExchangeEnv` or an `AuctionEnv`, so the tests of cap-exchange and cap-auctions use the same ones.

- **The result of a request.** Each `request…` function returns a `WithDisclosures`: the `context` that goes into the choice argument, and the `disclosures` that the submission needs.
- **Allocating.** `requestAllocateContext` requests the `AllocateContext` of one allocation, for a choice that creates it.
- **Finding the allocations of the settlement.** `listSettlementAllocations` lists the allocations of a settlement that a party sees. An executor sees all of them. `listSettlementAllocationsOfAccounts` keeps those that one of the accounts authorizes. `queryAllocationsByContractIds` returns the allocations with the given contract ids and their views, as `fetchAllocations` does in a choice. It fails if the party does not see one of them.
- **Disclosing allocations to the submitter.** `discloseTokenAllocations` discloses TestTokenV2 allocations to a submitter that does not see them, such as a bidder in a Dutch auction. It does not disclose the holdings that they lock.
- **Settling by transfer.** `requestTakerLegTransferContext` requests the `TransferContext` for a choice that calls `sendTakerLegAndExpectCompleted`. It takes the exchange, and builds the same transfer from it. `requestTransferContext` requests the context of any transfer leg, with the actors that the choice's transfer has.
- **Settling by allocation.** `requestSettleExchangesContexts` requests the settle batch contexts for a choice that calls `settleExchanges`. It takes the exchanges and the allocations, and builds the same transfer legs and finalized allocations from them. `requestPerAdminSettleBatchContexts` and `requestSettleBatchContext` request the `SettleBatchContext` of each batch of a settlement, as a `Map Admin SettleBatchContext`, or of one batch. Pass the transfer legs and the finalized allocations that the choice settles. The registry discloses the holdings that these allocations lock, which the executors do not see.
- **Ending without a settlement.** `requestPerAllocationWithdrawContexts` and `requestPerAllocationCancelContexts` request the context to withdraw or cancel each allocation.

A choice that finalizes its allocations itself, such as a bid in a Dutch auction, has no function of its own here. Its backend finalizes them as the choice does, and calls `requestSettleBatchContext`.

In a script, Splice's `RegistryApiV2` answers the requests by reading the registry's contracts. A production backend calls the registry's HTTP API instead.

### Cap.Exchange.Testing.Backend.Taker

The taker's app backend for the templates of `cap-exchange-test-templates`. It runs as the taker, and queries only as the taker. There is one function per template: `prepareSettleByAllocation` and `prepareSettleByTransferAndAllocation`. Each reads the contract, lists the taker's holdings or the allocations of the settlement, and requests the contexts from the registries. It returns the choice argument and the registries' disclosures. The transfer legs take their ids from the `exchangeId` that the contract stores.

The `Splice.Testing.*` modules are copies of Splice's test registries and wallet client.

## Tests

The unit tests (`cap-exchange/tests/unit`) test the checks and the transfer legs without a ledger. The ledger tests (`cap-exchange/tests/ledger`) call the helpers through the templates of `cap-exchange/test-templates`, on the ledger that `setupExchangeEnv` sets up. They do not depend on an example.

| Test module | Test template | Covers |
|---|---|---|
| `SettleByAllocation` | `TestSettleByAllocation` | `settleExchanges`, `expectCancelAllocations`, `expectWithdrawAllocations` |
| `SettleByTransferAndAllocation` | `TestSettleByTransferAndAllocation` | A batch and a transfer in one choice: `settleTransferLegsInLastIteration`, `sendTakerLegAndExpectCompleted` |
| `SettleByTransferAsSender` | `TestSettleByTransferAsSender` | A transfer with the sender as the only actor, with and without the receiver's `TransferPreapproval`: `sendTransferLegAsSenderAndExpectCompleted` |
| `IteratedSettlement` | `TestSettleByAllocation` | Two exchanges settled against one open allocation of the maker, as the bids of a Dutch auction do: `mkFinalizedAllocationBatchesReservingRemainder`, `settleBatches` |
| `AllocationRequests` | `TestAllocationRequest`, `TestSettleByAllocation` | A Token Standard wallet creates the allocations of `mkTakerExactAllocationSpecifications` from an `AllocationRequest`, and the exchange settles with them |

The tests also show the attack that each check stops, and the registry rejecting each wrong context that cap-exchange does not check.

### Cap.Exchange.Tests.Env

The ledger that the exchange tests and the demo of the OTC offer example run on. `setupExchangeEnv` creates one Splice TestTokenV2 registry and two Amulet registries, a maker and a taker with holdings, and an exchange of EUR for Amulet between them. The TestTokenV2 registry belongs to the cash admin, which issues EUR and USD. The Amulet registries belong to the DSO and to a DSO party that the taker controls. The taker's Amulet (`counterfeitInstrumentId`) is for the attack tests. The taker holds any amount of it, and its registry returns contexts that the taker can pass for the instruments of the exchange.

The two transfer legs of the exchange settle under two admins. The taker's Amulet can also move by transfer, because Amulet's registry completes a transfer in one step when the receiver is an actor. For an exchange whose two transfer legs settle in one batch, a test makes the taker send USD (`env with exchange.terms.takerSends.instrument = env.usdInstrumentId`). A test changes the exchange one field at a time and passes the env to the other functions:

- `expectExchangeSettled` and `expectExchangeNotSettled` check both parties' balances after an acceptance.
