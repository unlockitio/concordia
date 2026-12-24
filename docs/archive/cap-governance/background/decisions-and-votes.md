# Decisions and votes

![A decision from request to execution: the request, the casts, the closing, and the execution with ET_Atomic or ET_Timelocked](../images/decision-flow.svg)

## Must cover

- The terms of 0021 (decision, resolver, vote record, shard) and the `Voting` interface with `Voting_CastVote` and `Voting_Close`.
- What a vote record stores: actions with their `ActionId` (0006), snapshots, and a `DecisionSchedule` with a required `voteBefore` and an optional `quorumBefore`.
- Casting: `Vote`, `Reason` and `CastVote`, and the limits the app enforces (0008).
- Closing: `DecisionOutcome`, `AcceptedAction`, `ClosingOutput` and `DecisionResult.notCountedVoters`. Closing executes only stored actions (0005, 0012).
- How an app lets members request a decision, since CAP has no generic choice for it (0037).

## Flagged

- `cap-governance/utils/daml/Cap/Governance/Utils/VoteRecord.daml:66`: the section comment reads "Inteface instances".
