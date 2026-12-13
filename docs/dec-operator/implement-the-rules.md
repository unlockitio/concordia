# Implement DecOperatorRules in your rules template

## Must cover

- Implement `DecOperatorRules` in your rules template: the observers (`rulesObservers`, 0033), the view, and `DecOperatorRules_ActivateMember` with `activateMember`.
- Execute the `DOA_*` variants with `executeDecOperatorAction`, and re-create the rules contract from the new view.
- Reject an action that cannot execute before the vote (`validDecOperatorAction`).
- Bootstrap: sign and complete `DecOperatorBootstrap`, then create the first rules contract.
- Test with the DecOperator service model (`dec-operator/tests/service`) in an end-to-end script.
