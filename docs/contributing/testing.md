# Testing

## Must cover

- The test packages of each library package (unit, ledger) and what each covers, including the Splice test registries and the exchange test environment in `cap-exchange/testing`.
- What CI runs and what it skips.
- Run the demo and end-to-end scripts on a sandbox (`scripts/sandbox-test.sh`).

## Flagged

- `.github/workflows/ci.yml:109` selects test packages with the pattern `cap-[^/]*/tests/[^/]*`, so the 25 scripts of `dec-operator/tests/unit` never run in CI.
- `multi-package.yaml:16`: cap-governance has only `tests/unit`, and no library test package implements `Timelock` or `Voting`. The To-dos of 0022 (workflow tests with a `Timelock` template) and 0045 (ledger tests with an app's own pending effect) are open.
- No CI job builds or tests `api/`, which needs Java 21 (`api/pom.xml:5`). `.github/workflows/ci.yml:33-36` installs Java 17 for dpm only.
