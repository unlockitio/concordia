# Read CAP contracts from a client

## Must cover

- Find CAP contracts by interface through the Ledger API or PQS, without the templates of the app.
- Find a contract by its `AuthenticId` and check it against the id (`lookupByAuthenticId`).
- The CAP query API in `api/`: what it serves (`api/README.md`) and what it leaves out.
- The disclosed contracts and contexts a client presents when it exercises an interface choice.

## Flagged

- `api/README.md:45` says that `DecOperatorRules` "remains app-specific", and the query API exposes no collection for it. `dec-operator/rules/daml/Cap/DecOperator/DecOperatorRulesV1.daml:273` defines it as a library interface.
