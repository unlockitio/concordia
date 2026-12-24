# Time windows

## Must cover

- `Window` and `WindowPhase`, `phaseAt`, `requireOpen` and `requireClosed` (0042, recorded as Open although implemented).
- Ledger time and the skew of the submitter: what a window check guarantees.
- The windows the library uses: voting and quorum, execution and cancellation, the auction schedule and settlement.

## Flagged

- `cap-core/utils/daml/Cap/Core/Time.daml:60`: the comment "Whether a time is before, in or after a window." ends with a stray "´".
