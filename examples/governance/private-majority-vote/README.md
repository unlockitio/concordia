<!-- SPDX-License-Identifier: Apache-2.0 -->

# Private majority vote

A weighted majority vote on cap-governance, with one vote record per voter

The voters decide whether to set a `Config` from `"sync-a"` to `"sync-b"`. Each vote is visible to its voter and to the operator only. The owner of the `Config` sees the execution of its action, and no vote.

## Parties

- **owner** signs `Config` and `SetSettingAction`. It trusts the operator to execute the action only when a decision accepts it.
- **operator** is the authority of the resolver `MajorityRules`. It signs the rules contract, every vote record and every timelock, and sees every vote.
- **alice, bob and carol** are the voters, with weights 2, 1 and 1. They observe the rules contract and cast through `Voting`.

## Contracts

| Template | Implements | Signatories | Observers |
| --- | --- | --- | --- |
| `Config` | `Target` | owner | operator, voters |
| `SetSettingAction` | `ExternalAction` | owner | operator, voters |
| `MajorityRules` | `Voting` | operator | voters |
| `PrivateVoteRecord` | `VoteRecord` | operator | one voter |
| `MajorityTimelock` | `Timelock` | operator | executors, cancellers |

- **Request.** A voter exercises `MajorityRules_RequestDecision` on an external action. The operator must be one of the action's authorizer sets. The request snapshots the setting of the `Config`, and creates one `PrivateVoteRecord` per voter. Every record has the same `DecisionInfo`. It is named by the contract id of the first record (`trackingCid`).
- **Cast.** The voter exercises `Voting_CastVote` on the rules contract, with its own record. The choice is nonconsuming, so its informees are the operator and the voter. The re-created record has the same two stakeholders.
- **Close.** The operator exercises `Voting_Close` with every record of the decision. `validateAreAllShards` requires one record for each voter that the request listed. The weights come from the current rules contract.
- **Execute.** With `timelocked = False`, the closing exercises `ExternalAction_Execute` as the operator. With `timelocked = True`, it creates a `MajorityTimelock`. Any one voter, or the operator, executes it from one day after `voteBefore`, until two days later. The operator cancels it at any time. Both paths check that the setting is still `"sync-a"`.

## Mechanism

`private-majority-vote.majority` (`Majority.daml`) takes a `Bool` vote encoded with `boolVoteCodec`. With W the weight of all voters:

| Outcome | When |
| --- | --- |
| `DO_Accepted` | The approvals weigh more than W / 2. |
| `DO_Rejected` | The rejections weigh at least W / 2. |
| `DO_Expired` | From the quorum deadline, when the voters that voted or abstained weigh W / 2 or less. |
| `DO_Undecided` | From `voteBefore`, when the quorum was reached and neither side has its share. |

`Abstained` counts towards the quorum only. The decision closes before `voteBefore` once it is accepted or rejected, as `splice-vote` does without `quorumBefore`.

## Packages

```
examples/governance/private-majority-vote/
├── README.md
├── templates/        cap-example-private-majority-vote-templates
│   └── daml/Cap/Examples/PrivateMajorityVote/
│       ├── Majority.daml      the mechanism
│       ├── Config.daml        Config and SetSettingAction: the owner's side
│       ├── VoteRecord.daml    PrivateVoteRecord and the shard checks
│       ├── Timelock.daml      MajorityTimelock
│       └── Rules.daml         MajorityRules: request, cast, close
└── demo/             cap-example-private-majority-vote-demo
    └── daml/Cap/Examples/PrivateMajorityVote/
        ├── Demo/Setup.daml    parties, contracts and client steps
        └── Demo.daml          the demos
```

Run the demos with:

```bash
dpm build --all
dpm test --package-root examples/governance/private-majority-vote/demo
```

| Demo | What it shows |
| --- | --- |
| `privateMajorityVote` | Alice and bob approve, carol rejects. Each voter sees only its own record, the owner and an outsider see none, and the operator sees all three. The closing executes the action. |
| `timelockedExecution` | The closing creates a timelock. It fails before it opens and for an outsider, and carol executes it. |
| `cancelledTimelock` | Bob cannot cancel the timelock. The operator cancels it. |
| `rejectedEarly` | The rejection of alice (2 of 4) rejects the decision before `voteBefore`. |
| `undecidedAtVoteBefore` | Every voter takes part and no side has its share. The closing fails while the decision is pending, and returns `DO_Undecided` from `voteBefore`. |
| `expiredWithoutQuorum` | Only bob's vote counts (1 of 4). Carol withdraws hers. The decision expires, and alice and carol are uncounted. |
| `driftedConfigBlocksClosing` | The owner changes the setting after the request, so the closing aborts. |
| `requestChecks`, `castChecks`, `closingRequiresEveryRecord`, `decisionIsNamedByItsTrackingCid` | The checks on each choice. A voter cannot cast on another voter's record because it does not see the record. |

## Happy path

```mermaid
sequenceDiagram
    participant OP as operator
    participant V as alice, bob, carol
    participant R as MajorityRules
    participant VR as PrivateVoteRecord ×3
    participant ACT as SetSettingAction
    participant CFG as Config

    V->>R: MajorityRules_RequestDecision (alice)
    R->>CFG: snapshot setting "sync-a"
    R->>VR: create one record per voter
    V->>R: Voting_CastVote: yes, yes, no (each on its own record)
    R->>VR: archive and re-create with the vote
    Note over OP,VR: each record: operator and one voter
    OP->>R: Voting_Close with the three records
    R->>VR: validateAreAllShards, evaluate 3 of 4 approve, archive
    R->>ACT: ExternalAction_Execute (actors: operator)
    ACT->>CFG: setting is still "sync-a", Config_Set "sync-b"
```

## Limits

- **The operator sees every vote**, and is the only party that can present every record to the closing.
- **The owner trusts the operator.** `SetSettingAction` lets the operator execute it at any time. The snapshot stops a second execution after the setting has changed.
- **A voter's acting parties are fixed at the request.** A party added to a voter later does not observe that voter's record.
