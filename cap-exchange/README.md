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
  allocation for other amounts or for another settlement, or one too many
  aborts the batch ("missing authorizations", "superfluous authorizations").
- **The admin of what is moved.** A factory MUST reject an instrument, an
  allocation or a batch of another admin.
- **Deadlines and holdings.** An allocation past its settlement deadline does
  not settle; a transfer spends only holdings its sender owns, of the
  instrument and amount it moves.
- **Who may act.** Each factory checks the actors of its choice against the
  accounts and the settlement's executors.

What cap-exchange checks, because a registry cannot:

- **What the registry is told.** Every context comes from the submitter, so
  each is checked against the admin of its transfer leg's instrument in the
  exchange and the account it names, before any registry call (see the next
  decision). A registry checks against the admin it is told, not against the
  one the exchange agreed.
- **Who the parties are.** Each party's accounts are its own
  (`validateAccountsOwnedBy`), the maker executes the settlement
  (`validSettlementByMaker`), and the maker is not the taker.
- **The exchange itself, when the template is created.** Positive amounts,
  two different instruments, and a settlement deadline no earlier than the
  acceptance deadline, so that an ill-formed offer never exists.
- **When to accept.** The acceptance window of the template.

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
- **The admin from the terms.** Each acceptance requires every context to be
  of the admin of its transfer leg's instrument in the exchange, and of the
  account the transfer leg names, with one check per context named after the
  side it serves (`validateTakerTransferContext`, `validateTakerReceiptContext`,
  `validateMakerSettleBatchContext` and their maker or taker mirrors). The
  registry call
  then names that admin, and the Token Standard requires a factory to reject
  an instrument of another admin. So a factory of a vetted registry that
  someone else administers is rejected too.

Every template that settles an exchange MUST make these checks before it calls
a registry, as the example's acceptances do. This is the
trust model of [`docs/auctions/trust.md`](../docs/auctions/trust.md#4-trust-in-the-token-registries-factories),
section 4.

### Regular accounts only

Each party's accounts must be owned by it (`validateAccountsOwnedBy`), and the
owner sends and receives (`expectAccountOwner`), as in Splice's holdings. An
account without an owner is, in Splice's model, a special account of the
instrument admin, so it cannot be a party's. An account's provider approves as
the registry's account configuration requires, outside the exchange; a provider
that must co-sign each transfer would have to be a stakeholder of the template,
and is not supported.

