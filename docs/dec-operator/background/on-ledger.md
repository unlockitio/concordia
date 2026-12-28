# On-ledger architecture

A decentralized operator is a set of members that operate one decentralized party together, as the Super Validators operate the DSO party. Its on-ledger state is split across the Daml packages of this library and one package that each app writes. The DecOperator service, the app backend and other clients read every app's contracts through interfaces, without the app's code: `DecOperatorRules` from `dec-operator-rules-v1`, and `Voting`, `VoteRecord`, `ActionConfirmation`, `ActionConfirmationRules` and `Target` from `cap-governance`. The off-ledger side is in [Off-ledger components](off-ledger.md).

The name registry example implements the rules contract and the vote record: `NamingRules` implements `DecOperatorRules` and `Voting`, and `NamingVoteRecord` implements `VoteRecord` (`examples/dec-name-registry/governance`). No app template implements the action confirmation yet; its section below is the design that an app follows.

![On-ledger architecture of a decentralized operator](../images/on-ledger-architecture.svg)

## Packages

| Package | Path | Contains | Written by |
| --- | --- | --- | --- |
| `dec-operator-rules-v1` | `dec-operator/rules` | `DecOperatorRules` and the types of its view: members, configuration and decisions. `VoteRecord`, `Vote` and `Reason` come from `cap-governance-vote-v1`. | This library |
| `dec-operator-templates` | `dec-operator/templates` | `DecOperatorBootstrap` and `MemberState`, and the helpers: `Cap.DecOperator.Rules` (reading the rules contract, the acting-party checks, voting weights and the invariants of its view) and `Cap.DecOperator.Actions` (the checks and changes of each member action). | This library |
| App package | The app's repository | The rules contract, the vote record, the action confirmation and the app's own contracts | Each app |

A package that defines interfaces cannot be upgraded, so the types in `dec-operator-rules-v1` never change. New settings go in `DecOperatorConfig.meta`. Anything else needs a new version of the interface package. The action confirmation interfaces are in `cap-governance-confirmation-v1`, and do not require `DecOperatorRules`.

The app writes its own templates for the three green contracts, because each holds a value of the app's action type. A Daml interface cannot be generic over that type.

## Parties

- **Decentralized party.** The party that the members operate. It signs the rules contract, every `MemberState`, and the app's vote records and action confirmations. It is the only party in `decOperatorRulesId.authorities`.
- **Acting parties.** The parties that vote and act for a member. Each member is keyed by its identity, a `Text`, and lists its acting parties in the rules contract, so a member keeps its votes when its acting parties change. Only the listed parties act for a member. A party can act for several members, such as a custodian for several institutions, so a choice that acts for one member takes its `identity`. An app that wants one member per party checks it itself, for example by requiring that `identitiesOfActingParty` (`Cap.Core.Identity`) returns at most one member for each acting party. Acting parties observe the rules contract.
- **Participant node.** Each member has a participant node (`participantNode.participantId`) and a namespace key. The participant nodes of the Active members, and of Admitted members whose node has been promoted, are the confirming hosts of the decentralized party. Their keys are the owners of its decentralized namespace.

Every interface choice takes an `actor` that controls it. The choice runs with the authority of the decentralized party, because that party signs the contract. The implementation then checks that the actor is an acting party of a member with the required status.

## Rules id

Every contract carries `decOperatorRulesId : AuthenticId`. Its `authorities` is the set holding the decentralized party. Its `name` distinguishes decentralized operators that share one decentralized party. `fetchRulesView` rejects a rules contract whose `decOperatorRulesId` differs from the caller's, or that the authorities do not sign.

## Contracts

### Rules contract

The app's template that implements `DecOperatorRules`, `Voting`, which `DecOperatorRules` requires, and, if the app has automated actions, `ActionConfirmationRules`. There is exactly one active rules contract per `decOperatorRulesId`. The DecOperator service stops acting for a decentralized party with two. Its observers MUST include the acting parties of every member, Admitted and Active, which `rulesObservers` (`Cap.DecOperator.Rules`) returns.

The `DecOperatorRules` view holds:

| Field | Content |
| --- | --- |
| `decOperatorRulesId` | The id of the rules contract |
| `synchronizers` | Logical synchronizer ID to `SS_Joining`, `SS_Active` or `SS_Leaving`. The DecOperator services keep the party's topology in line on each one. |
| `members` | Identity to `Member`: acting parties, participant node, status (`Admitted` or `Active`), admission time and number, and `payoutWeight` |
| `formerMembers` | The acting parties, participant node and last admission number of each removed member. A readmission takes the next number. While `enableReadmission` is off, admission rejects the removed member's identity, participant node and namespace key. |
| `config` | `thresholds` (vote, confirmation, namespace), `voting`, `onboarding`, `maxTextLength`, `packages`, `meta` |

Each threshold is a `Threshold`, a share such as 2/3 that `requiredCount` applies to a count and rounds up: `vote` of the Active members, `confirmation` of the confirming hosts, and `namespace` of the namespace owners. Admitted members do not vote. The library rejects a configuration unless every threshold is above 0 and at most 1, `vote` is above 1/2, and `confirmation` and `namespace` are at least `vote`. The default is 2/3 for all three. `validConfig` in `Cap.DecOperator.Rules` runs these checks, and `DecOperatorBootstrap` runs it at bootstrap.

Choices of `DecOperatorRules` and `Voting`:

| Choice | Consuming | Controller | Effect |
| --- | --- | --- | --- |
| `DecOperatorRules_ActivateMember` | Yes | An acting party of any Active member | Re-creates the rules contract with the Admitted member that `identity` names Active. Any Active member's DecOperator service calls it once that member's participant node has Confirmation permission and its key owns the namespace. |
| `Voting_CastVote` | No | An acting party of the Active member that `identity` names | Archives and re-creates the vote record with the vote under `identity`. `Abstained` abstains, and `Absent` withdraws the member's vote. |
| `Voting_Close` | No | `actors` | Takes every vote record of the decision, counts the Active members' votes, consumes the records, and executes the accepted action by the records' timing. `targetCids` gives the current contract of each target, and `extraArgs` the app's context. Returns a `DecisionResult`: the decision, `closedAt`, the outcome, what the closing did with the accepted action, and the uncounted voters. |

`Voting_CastVote` and `Voting_Close` are nonconsuming, so a vote does not re-create the rules contract. `Voting_Close` passes the rules contract ID to the implementation. An accepted action such as `DOA_SetConfig` then exercises a consuming choice on it.

The app's action type should include the variants of `DecOperatorAction`, which the library executes:

| Action | Effect |
| --- | --- |
| `DOA_AddMember` | Checks the applicant's `MembershipRequest`, named by `requestCid`, and archives it. Creates the applicant's `MemberState`, and re-creates the rules contract with the member Admitted. |
| `DOA_RemoveMember` | Moves the member to `formerMembers`, and creates an `ArchiveMemberState` pending effect that archives its `MemberState` later. |
| `DOA_SetConfig` | Replaces `config` |
| `DOA_SetPayoutWeight` | Changes one member's `payoutWeight` |
| `DOA_SetSynchronizerState` | Adds a synchronizer, moves it to its next state or removes it |

The app also adds its own choices: one that creates a vote record for a typed action, one that creates an action confirmation, and the app's business choices.

### Vote record

The app's template that implements `VoteRecord` from `cap-governance-vote-v1`. It holds the actions of one decision, each with its `ActionId`, and every member's vote on it. The app's request-vote choice on the rules contract creates it.

| View field | Content |
| --- | --- |
| `decision` | `resolverId` is the `decOperatorRulesId`, `mechanism` names the mechanism that decides the record, and `id` names the vote. Clients read the mechanism to encode a vote and to show the tally. |
| `requester`, `reason` | Who requested the vote, and why |
| `actionIds` | The `ActionId` of each action the record stores. The app's code computes them when it creates the record and stores them beside the actions. Closing the vote executes the stored action that the result selects. |
| `schedule` | `voteBefore`, the time from which the votes cannot change, and `quorumBefore`, an optional earlier time by which enough voters must have voted |
| `timing` | `ET_Atomic`: the action executes in the closing transaction |
| `votes` | Identity to `CastVote`. A member without an entry has not voted. |
| `targets` | `AuthenticId` to `Snapshot` for each contract the actions change |
| `consumers` | The decentralized party |

The interface has only `VoteRecord_Consume`. Votes are cast and records are closed through the rules contract's `Voting` choices, so they are always counted against its current member list.

### Action confirmation

The app's template that implements `ActionConfirmation`. It states that one member's app backend computed a given action. The app's confirm choice on the rules contract creates it.

| View field | Content |
| --- | --- |
| `resolverId` | The id of the rules contract that executes the action |
| `confirmer` | The member that computed the action |
| `action` | The `ActionId` of the action. Equal actions give equal ids, because the app backends group confirmations by it. |
| `expiresAt` | Creation time plus `confirmationTimeout` |
| `targets` | `AuthenticId` to `Snapshot` for each contract the action changes |

The interface has no choices. The rules contract executes and expires confirmations through `ActionConfirmationRules`.

### ActionConfirmationRules

An interface from `cap-governance-confirmation-v1` that a rules template can implement, so confirmations are counted against the member list of the same contract. No template in the library or its examples implements it yet. Its view holds `requiredConfirmations`, the number of confirmers that an action needs, and `confirmationTimeout`.

| Choice | Effect |
| --- | --- |
| `ActionConfirmationRules_Execute` | Fetches each confirmation as the app's template, requires the same action in all, counts them, archives them and executes the action in one transaction |
| `ActionConfirmationRules_Expire` | Archives one confirmation after its `expiresAt` |

Both are nonconsuming. An action that needs no vote, such as one computed from the app's state on a schedule, uses this path instead of a vote record.

### DecOperatorBootstrap

A library template that records the consent of the first members to their membership and the configuration.

1. One member creates it with `members`, `config` and `synchronizerId`. Every member must be Active, and no two members may share a participant node or a namespace key (`validateAreDistinctNodes`). Members may share acting parties.
2. Each member exercises `DecOperatorBootstrap_Sign` with its `member` identity and its `signer`, an acting party of that member. The `DecOperatorBootstrap` is re-created with the signer added as a signatory.
3. Any member can exercise `DecOperatorBootstrap_Reject`, which archives it.
4. Once every member has signed, the app exercises `DecOperatorBootstrap_Complete` with the authority of the decentralized party. It creates each member's `MemberState`, without beneficiaries, and returns the agreed data. The app creates the first rules contract from that result in the same transaction. Each member then sets its beneficiaries with `MemberState_SetBeneficiaries`.

### MembershipRequest

A library template that records what an applicant asks to be admitted with: the operator, the applicant (`requester`), its acting parties and its participant node. All of the applicant's acting parties sign it before the vote, and the decentralized party observes it.

| Choice | Controller | Effect |
| --- | --- | --- |
| `MembershipRequest_Withdraw` | An acting party of the applicant | Archives it. An admission that carries it then fails. |
| `MembershipRequest_Admit` | The decentralized party | Archives it. `executeDecOperatorAction` exercises it when the vote closes, after `validMembershipRequest` checks that it states what `AddMember` admits. |

`AddMember.requestCid` carries its contract ID as an `AnyContractId`, because `dec-operator-rules-v1` cannot name a template of `dec-operator-templates`. The fetch checks the type.

### MemberState

A library template that holds the member's beneficiaries, which the member changes without a vote. Keeping them apart from the rules contract means a change does not re-create the rules contract. The decentralized party signs it, and the member's acting parties observe it. `executeDecOperatorAction` and `DecOperatorBootstrap_Complete` create it at admission.

| Field | Content |
| --- | --- |
| `admissionNumber` | The admission it belongs to, equal to the member's `admissionNumber` in the rules contract |
| `beneficiaries` | Who receives the member's payouts. Each share is positive and the shares sum to 1.0. Payouts skip the member until it sets them. |

| Choice | Controller | Effect |
| --- | --- | --- |
| `MemberState_SetBeneficiaries` | An acting party of the member | Replaces `beneficiaries` |

`MemberState` stores no member status: the rules contract is the only record of the members.

- **`MemberState_SetBeneficiaries`** checks only that the actor acts for the member in the `MemberState`, so it also runs on a stale `MemberState`.
- **Every reader of a `MemberState`** MUST check the member and its `admissionNumber` against the rules contract, and ignore it otherwise. The readers are reward assignment, and Daml code, which uses `isCurrentAdmission`.
- **`MemberState` implements `Target`.** Its id, `memberStateId`, is built from the rules contract's id, the member and the admission number, so it is unique among active contracts. `MemberState_SetBeneficiaries` re-creates the contract with the same id.

### ArchiveMemberState

A library template that implements `PendingEffect`. `DOA_RemoveMember` creates it, and the decentralized party signs it. Its target is the removed admission's `MemberState`, named by `memberStateId`. `PendingEffect_Execute` archives that `MemberState` with the decentralized party's authority. Any party that sees it may execute it, because the removal already decided the effect.

The closing of the removal cannot archive the `MemberState` itself. The member can re-create it and change its contract ID, so a closing that named the contract ID could fail.

### Target

An interface defined in `Cap.Governance.ExecutionV1` (`cap-governance-execution-v1`) for any contract that an action changes. Its view holds one `id : AuthenticId`, which must equal the id the app's checked fetch computes, and which the id's authorities keep unique among active contracts.

A vote record or action confirmation names its targets by id, with a `Snapshot` of the state or contract ID at creation. To close or execute it, the app backend finds each id's current contract ID through the `Target` view and passes the map in `targetCids`. The implementation fetches each target, checks its id, and compares it with the snapshot.
