# Identity and authorization

## Must cover

- `AuthenticId`: authorities and a name that the authorities keep unique. It is not a contract key.
- Checked fetches (`HasCheckedFetch`, `fetchChecked`, `fetchCheckedAny`): what they check, and why each side fetches its own contracts (0041).
- Identities as `Text` with acting parties (0036): `HasActingParties` and `validPartyActingFor`.
- Rights as sets of parties: `validActors` admits extra controllers (0016), and the rights maps in views.

## Flagged

- `cap-core/authentic-id/types/daml/Cap/Core/AuthenticIdV1.daml:19`: the comment on `name` stops mid-sentence ("The authorities are trusted to keep it unique and so a").
- `cap-core/authentic-id/types/daml/Cap/Core/AuthenticIdV1.daml:23`: the comment on `signatoriesId` ends with a stray "å".
