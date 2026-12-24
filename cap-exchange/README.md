<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-exchange

Types and helpers to settle an exchange on the Canton Token Standard V2: two
transfer legs between two parties, the maker and the taker, that settle in one
transaction.

| Package | Directory | Contents |
|---|---|---|
| `cap-exchange-v1` | `exchange` | The types of an exchange |
| `cap-exchange-utils` | `utils` | The helpers that a template calls in its choices |
| `cap-exchange-test-templates` | `test-templates` | The templates that the ledger tests call the helpers through. Not for production |
| `cap-exchange-testing` | `testing` | The test environment, with the Splice test registries and their DARs in `testing/lib` |

The documentation is in [`docs/cap-exchange`](../docs/cap-exchange/overview.md):

- [Overview](../docs/cap-exchange/overview.md): what cap-exchange is for and what it leaves to the app.
- [Settle an exchange](../docs/cap-exchange/background/settlement.md): the ways to authorize each transfer leg side.
- [Trust and checks](../docs/cap-exchange/background/trust.md): what the registries check, what cap-exchange checks, and why a context states no admin.
- [Modules](../docs/cap-exchange/modules.md): what each module is for, and the tests.

The example is [`examples/exchange/otc-offer`](../examples/exchange/otc-offer/README.md).

Run the tests with:

```bash
dpm test --package-root cap-exchange/tests/unit
dpm test --package-root cap-exchange/tests/ledger
```
