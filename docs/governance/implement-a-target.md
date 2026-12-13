# Make a template a target

## Must cover

- Implement `Target` and `HasState`, and read a target with `readState` or `readIdentity`.
- Check a target at execution with `fetchTargetMatchingSnapshot` and a drift policy (`unchanged`, `sameOn`, `allowAnyDrift`, `bothOf`).
- Execute through an `ExternalAction`, or through a `Timelock` with its execution and cancellation windows.
- Leave a pending effect when the execution cannot finish (0045), with `ArchiveMemberState` as the example.
