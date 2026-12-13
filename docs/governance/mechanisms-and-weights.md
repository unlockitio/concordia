# Vote mechanisms and weights

## Must cover

- `VoteMechanism` (name, codec, `validVote`, `evaluate`) and `DecisionState`.
- The Splice mechanism (`splice-vote`): its thresholds, `byzantineQuorum`, and how it evaluates with and without `quorumBefore`.
- Weights: `VotingRights`, `HasWeights`, `fetchWeightsPerId` and `finalVotes`. In dec-operator each Active member has a weight of 1.0 (0007).
- Write your own mechanism, and change the mechanism of open decisions (`docs/governance/considerations.md`, "Changing a mechanism").
- The group id of voting rights is the app's (0019); `idName` is still open.

## Flagged

- `cap-governance/utils/daml/Cap/Governance/Mechanisms/Splice.daml:87`: `evaluateSplice` counts voters and ignores the weights that `finalVotes` passes. It is the only mechanism in the library. `README.md:67-73` presents weighted voting, and the example that implemented it is no longer in the branch.
- `cap-governance/voting-rights/daml/Cap/Governance/VotingRightsV1.daml:3-5`: the module comment tells a resolver to check the signatories and `idName` of each contract. 0019 leaves the group id to the app, and its To-do replaces this comment.
- `cap-governance/utils/daml/Cap/Governance/Utils/Close.daml:154-155`: the comment on `finalVotes` is an unfinished sentence and does not describe its second result, the identities that voted without a weight.
