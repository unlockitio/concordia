# Run closing and pending-effect automation

## Must cover

- Closing and pending-effect automation through the interfaces only: `cap-governance-automation`, with `runClosings` and `runPendingEffects`.
- What an app supplies in `AppContext` and its close context.
- The DecOperator service model: reconciler, member automation and activation (`docs/dec-operator/OFF-LEDGER.md`).
- Submission failures and retries (`SubmissionFailure`, 0038).

## Flagged

- `dec-operator/tests/service` (package `dec-operator-tests-service`) is a Daml Script model of off-ledger automation, and `examples/dec-name-registry/e2e/daml.yaml:47` depends on it. `NAMING.md:12` names such packages `-automation`, as `cap-governance-automation` is.
