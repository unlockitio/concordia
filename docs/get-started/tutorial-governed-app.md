# Tutorial: govern an app with a decentralized operator

## Must cover

- Built on `examples/dec-name-registry`, with one runnable script per step.
- Bootstrap a decentralized operator (`DecOperatorBootstrap`) and create the rules contract.
- Admit and activate a member (`MembershipRequest`, `DOA_AddMember`, `DecOperatorRules_ActivateMember`).
- Cast votes (`Voting_CastVote`) and close the decision (`Voting_Close`).
- Execute the accepted action on a target (`NameRegistry`), and run the pending effect that a removal leaves.
