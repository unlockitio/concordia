# dec-operator interface rules

## Must cover

- `DecOperatorRules`: its `MUST` rules and the helpers that check them.
- The invariants every rules view meets (`validRulesView`, `validMembers`, `validConfig`, the threshold rules) and the allowed synchronizer transitions.
- The templates of the library (`DecOperatorBootstrap`, `MembershipRequest`, `MemberState`, `ArchiveMemberState`): their choices and controllers.

## Flagged

- `dec-operator/rules/daml/Cap/DecOperator/DecOperatorRulesV1.daml:62`: no code reads `Member.admittedAt` (0046 says so), and the field freezes with the package at the first release.
- `dec-operator/templates/daml/Cap/DecOperator/`: `MembershipRequest_Withdraw` (`MembershipRequest.daml:38`), `MembershipRequest_Admit` (`:46`) and `DecOperatorBootstrap_Reject` (`DecOperatorBootstrap.daml:72`) return `()`. `DecOperatorBootstrap_Sign` (`DecOperatorBootstrap.daml:57`) and `MemberState_SetBeneficiaries` (`MemberState.daml:54`) return a bare contract ID. `DAML_STYLE.md:10` asks for a result record on every new choice, because a record can gain fields later.
