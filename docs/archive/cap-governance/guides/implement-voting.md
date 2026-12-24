# Implement Voting in a rules template

## Must cover

- Implement `Voting` and `VoteRecord` in a rules template, with `NamingRules` and `NamingVoteRecord` (`examples/dec-name-registry`) as the worked example.
- The helper for each rule at cast (`fetchVoteRecordForCast`, `validCast`) and at close (`fetchVoteRecords`, the `expectSame*` checks, `expectFinalOutcome`, `consumeVoteRecords`).
- Store actions with their `ActionId` (`HasActionId`, `withActionIds`) and their snapshots.
- Choose the mechanism and the weights, and enforce the voting limits (0008).
- Test the template with unit scripts and an end-to-end script.
