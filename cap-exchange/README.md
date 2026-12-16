<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

An exchange of two assets on the Canton Token Standard V2: the maker sends an
amount of one instrument and the taker an amount of another, settled
atomically. The [overview](../docs/exchange/overview.md) explains the types, the
building blocks in the utils, and how a template settles an exchange with
them. The example is
[`examples/exchange/otc-offer`](../examples/exchange/otc-offer/README.md).

| Package | Directory | What it holds |
|---|---|---|
| `cap-exchange-v1` | `exchange` | The types of an exchange: `Exchange`, `ExchangeTerms`, `Sending`, `Accounts` and the registry contexts |
| `cap-exchange-utils` | `utils` | The building blocks a template calls in its choices, in the modules under `Common` |
| `cap-exchange-testing` | `testing` | The environment that exchange tests run on, with the Splice test registries and their DARs in `testing/lib` |

## Tests

`setupExchangeEnv` (`Cap.Exchange.Testing.Env`) creates three TestTokenV2
registries, a maker and a taker with holdings, and an exchange of LOT for USD
between them. The registries are of the lot admin, of the cash admin, and of
an admin party that the taker controls, which issues its own USD. A test
changes the exchange one field at a time (`env with exchange = ...`) and
passes the env to the other helpers: `allocateInAdvance`,
`getAcceptanceContexts`, `getCancelContexts`, `expectExchangeSettled` and
`expectExchangeNotSettled`.

The unit tests (`tests/unit`) test the checks and the transfer legs without
a ledger. The ledger tests (`tests/ledger`) run the example's templates on the
environment. For each template, they settle the exchange, show the attack
that each check stops, and show the registry rejecting each wrong context
that cap-exchange does not check.

## Decisions

### A library of its own, separate from cap-auctions

The exchange of two assets lives in its own library, not in cap-auctions.
An exchange is two parties and two transfer legs, known when it is agreed;
how it is agreed is a separate concern. An auction agrees it by price
discovery (terms, bids, clearing); an OTC offer, a request for quote or a
trade proposal agree it otherwise, and all of them end in the same
settlement. So cap-exchange holds what every one of them settles with: the
types (`Exchange`, `ExchangeTerms`, `Sending`, `Accounts` and the registry
contexts) and the building blocks to transfer, allocate and settle.

- **No buyer or seller.** cap-auctions speaks of a lot and a payment.
  cap-exchange speaks of what the maker sends and what the taker sends, so
  either side may be the asset, and the types fit every way to agree.
- **Dependency direction.** A workflow that agrees an exchange may depend on
  cap-exchange; cap-exchange depends on no workflow. cap-auctions does not use
  it yet: a cleared bid or a Dutch claim could become an `Exchange` and settle
  with its building blocks (a Dutch claim has the shape of
  `TakerTransferOtcOffer`), but cap-auctions is left as it is until that is
  decided.
- **Separate packages.** `cap-exchange-v1` is released and frozen on its own
  schedule, so a change to auction formats does not touch the settlement
  types, and the reverse.
- **One trust model.** Both rely on the registries and on package vetting in
  the same way ([`docs/auctions/trust.md`](../docs/auctions/trust.md#4-trust-in-the-token-registries-factories),
  section 4).

### No interfaces: the app writes the templates

cap-exchange has types and building blocks, and no interfaces or templates.
Each way to settle an exchange needs different choice arguments, and an app
decides who can accept, when, and what else the choice does, so an interface
would either fix those choices for every app or say little. An app writes its
own templates and calls the building blocks in their choices, as the
[example](../examples/exchange/otc-offer/README.md) does.

### Nothing the registry already checks

cap-exchange checks only what no registry can check, and leaves to the
registries everything the Token Standard requires them to check. Checking it
again would duplicate the registry's rules, drift from them as the standard
evolves, and add nothing: the registry aborts, and the transaction with it.

What the registries check, and cap-exchange does not:

- **Allocations.** `SettlementFactory_SettleBatch` MUST check that each
  allocation was made for the settlement and that the allocations cover
  exactly the transfer legs, both send and receipt. A missing allocation, an
  allocation for other amounts or for another settlement, one too many, or
  one passed twice aborts the batch ("missing authorizations", "superfluous
  authorizations").
- **The admin of what is moved.** A transfer factory MUST reject an
  instrument of another admin, and an allocation factory an allocation of
  another admin. A settlement factory settles only allocations of its admin:
  Splice's default implementation rejects any other ("allocation.admin").
- **Deadlines and holdings.** An allocation past its settlement deadline does
  not settle, and a transfer past its `executeBefore` does not execute, so an
  offer needs no acceptance deadline of its own. A transfer spends only
  holdings its sender owns, of the instrument and amount it moves
  ("inputHolding.instrumentId").
- **Amounts.** A registry decides which amounts it moves: Splice's Amulet
  rejects an amount that is not positive ("Amount is positive"). The Token
  Standard interfaces do not require it, and the test registries accept an
  amount of zero. cap-exchange does not check the terms: both parties sign
  them.
- **Who may act.** Each factory checks the actors of its choice against the
  accounts and the settlement's executors.
- **Identifiers.** The Token Standard limits a settlement id to 255
  characters. A registry that enforces the limit rejects the allocations of a
  longer id. TestTokenV2 and the splice-amulet 0.1.25 in `testing/lib` do not
  enforce it.

What cap-exchange checks, because a registry cannot:

- **What the registry is told.** Every context comes from the submitter, and
  a registry checks against the admin it is told, not against the one the
  exchange agreed. The next decision says which contexts are checked against
  the exchange, and why the others need no check.
- **Who the parties are.** A template takes the maker and the taker from the
  owners of the accounts, and aborts unless each party's sending and
  receiving accounts have one owner (`expectSameOwner`). No account is in
  the accounts of both parties (`validateDistinctAccounts`).

A template that needs more checks implements them itself, for example to:

- ignore some allocations instead of aborting, as an auction that clears many
  bids does: a registry can only abort the batch;
- give error messages that name the party and the allocation at fault.

What only matters while an offer is open, such as whether the maker's
allocations are `committed` and until when, the taker's client checks before
it accepts.

### The contexts are checked against the exchange

Every factory and context in an acceptance comes from the submitter, so its
admin is only a label. Two things make sure that the right registry does the
moving:

- **Package vetting.** The maker signs the offer, so it witnesses the whole
  acceptance. Its node accepts only packages it has vetted, so a factory of a
  template it has not vetted never runs.
- **The admin from the terms.** The helpers pass a context's admin to the
  registry, and the registry checks its factory against it. No registry can
  check that admin against the exchange, because a transfer leg names its
  instrument by id only. So an acceptance checks the context of each
  transfer leg that its submitter sends against the admin of that transfer
  leg's instrument in the exchange. There is one check per transfer leg,
  named after the party that sends it: `validateTakerTransferContext`
  (`Common.Transfers`), `validateTakerSettleBatchContext`
  (`Common.Settlement`) and their maker mirrors. Under another
  admin, the other party would receive an instrument with the same id from a
  registry of the submitter's choice, such as USD of a registry the taker
  runs.

The contexts of the transfer legs that the other party sends need no check.
That party's holdings, or its allocation made in advance, fix their admin,
and only the registry of that admin can spend them. A receipt under another
admin is not in the batch of the transfer leg's admin, so the batch aborts
("missing authorizations"). The acceptances still check each receipt
context (`validateMakerReceiptContext`, `validateTakerReceiptContext` in
`Common.Allocations`), so that they abort before they call a registry, with
a message that names the context. A workflow that allocates receipts apart
from the settlement, such as an auction, uses the same checks. A context
names no account: the account comes from the transfer leg, which the
exchange fixes.

Every template that settles an exchange MUST check the contexts of the
transfer legs that its submitter sends before it calls a registry, as the
example's acceptances do. Without these checks, the ledger tests'
`takerPaysUnderItsOwnRegistry` attacks settle. This is the
trust model of [`docs/auctions/trust.md`](../docs/auctions/trust.md#4-trust-in-the-token-registries-factories),
section 4.

### Regular accounts only

Each party's sending and receiving accounts must have one owner, who is
that party (`expectSameOwner`) and sends and receives (Splice's `regularAccountOwner`), as in Splice's
holdings. An
account without an owner is, in Splice's model, a special account of the
instrument admin, so it cannot be a party's. An account's provider approves as
the registry's account configuration requires, outside the exchange; a provider
that must co-sign each transfer would have to be a stakeholder of the template,
and is not supported.

