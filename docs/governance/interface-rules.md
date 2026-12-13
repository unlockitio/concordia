# cap-governance interface rules

## Must cover

- One table per interface: `Target`, `Timelock`, `ExternalAction`, `PendingEffect`, `VoteRecord`, `Voting`, `ActionConfirmation`, `ActionConfirmationRules` and `VotingRights`.
- For each choice: its `MUST` and `SHOULD` rules, and the helper that checks each.
- The rules that no helper checks, which the app checks itself.
- Which interfaces have an implementation in the library, its tests or a current example.

## Flagged

- `cap-governance/vote/daml/Cap/Governance/VoteV1.daml:225`: `VoteRecord_Consume` returns `()`, not a result record, against `NAMING.md:53` and `DAML_STYLE.md:10`. In a frozen interface the result can never gain a field.
- `cap-governance/execution/daml/Cap/Governance/ExecutionV1.daml:121`: `Timelock` has no implementation in the library, its tests or a current example, so it would freeze at the first release untested.
- `cap-governance/utils/daml/Cap/Governance/Utils/Execute.daml:85`: the section header "CHECKS OF ACTION AND EXECUTABLE" uses the old names of `ExternalAction` and `Timelock`.
