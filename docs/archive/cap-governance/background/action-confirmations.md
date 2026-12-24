# Action confirmations

## Must cover

- What an action confirmation is, and how executing by confirmation differs from executing by vote.
- `ActionConfirmation` and `ActionConfirmationRules`, with their `_Execute` and `_Expire` choices.
- How confirmations are checked and counted (0011).

## Flagged

- `cap-governance/confirmation/daml/Cap/Governance/ConfirmationV1.daml:41` and `:76`: `ActionConfirmation` and `ActionConfirmationRules` have no implementation in the library, its tests or a current example. The `HasConfirmedAction` class and the counting helper that 0011 plans do not exist. Both interfaces would freeze at the first release untested.
