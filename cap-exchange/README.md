<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

Types and helpers for an exchange on the Canton Token Standard V2: two transfer
legs between two parties, the maker and the taker, that settle in one
transaction. The helpers specify the allocations of an exchange, settle it, and
withdraw or cancel its allocations.

| Package | Directory | Contents |
|---|---|---|
| `cap-exchange-v1` | `exchange` | The types of an exchange |
| `cap-exchange-utils` | `utils` | The helpers that a template calls to settle an exchange and to withdraw or cancel its allocations, and the functions that build allocation specifications |
| `cap-exchange-test-templates` | `test-templates` | The templates that the ledger tests call the helpers through. Not for production |
| `cap-exchange-testing` | `testing` | The simulated wallet and backend of a party, and the Splice test registries, with their DARs in `testing/lib` |

The documentation is in [`docs/cap-exchange`](../docs/cap-exchange/overview.md):

- [Overview](../docs/cap-exchange/overview.md): what cap-exchange is for and what it leaves to the app.
- [Settlement in the Token Standard](../docs/cap-exchange/background/settlement.md): how allocations and transfers move tokens.
- [Settle an exchange](../docs/cap-exchange/deep-dives/settling-an-exchange.md): how the acceptance of an offer settles both transfer legs.
- [Trust in token registries](../docs/cap-exchange/background/trust.md): what a registry checks.
- [Trust and checks](../docs/cap-exchange/deep-dives/trust-and-checks.md): what cap-exchange checks, and why a context states no admin.
- [Modules](../docs/cap-exchange/modules/overview.md): what each module is for, and the tests.

The example is [`examples/exchange/otc-offer`](../examples/exchange/otc-offer/README.md).

Run the tests with:

```bash
dpm test --package-root cap-exchange/tests/unit
dpm test --package-root cap-exchange/tests/ledger
```
