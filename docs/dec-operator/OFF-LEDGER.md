# Off-ledger components

The software that each member of a decentralized operator runs next to its participant node

A **decentralized operator** is a set of members that operate one decentralized party (**decparty**) together. Its rules are contracts on the ledger, described in [ON-LEDGER.md](ON-LEDGER.md). Members decide changes to the decparty's topology on the ledger. Each member's DecOperator service changes the topology to match what the contracts record.


## The decparty

### Participant nodes and topology

A **participant node** stores the contracts of the parties it hosts and confirms the transactions that need their approval. A single organization operates it. A decparty is a party hosted on several participant nodes.

Who hosts and who owns a party is recorded in **topology transactions**, separately on each synchronizer. A participant node submits a topology transaction to a sequencer of the synchronizer. The sequencer orders it and delivers it to every participant node, sequencer and mediator on that synchronizer. Each of these nodes validates the transaction and stores it in its own topology store for the synchronizer. Every node therefore holds the same topology state. The mediator reads it to know which participant nodes must confirm a transaction.

The decparty's topology state consists of these mappings:

| Topology mapping | Holds | Threshold |
| --- | --- | --- |
| `PartyToParticipant` | The participant nodes that host the decparty, each with a permission: Submission, Confirmation or Observation | **Confirmation threshold:** the number of hosts that must confirm each transaction of the decparty |
| `DecentralizedNamespaceDefinition` | The **namespace owners**: the namespace keys that own the decparty's namespace | **Namespace threshold:** the number of namespace owners that must sign each topology change for the decparty |
| Vetted packages | The packages a participant node accepts in transactions | None. Each participant node vets its own packages. |

Any group of hosts that meets the confirmation threshold can approve any transaction for the decparty. A decparty is therefore only as protected as its lower threshold ([Decentralization](https://docs.canton.network/overview/reference/decentralization)).

A participant node exposes two APIs:

- **Ledger API.** Reads contracts and exercises choices as a party. The participant checks the user's `actAs` and `readAs` rights, and Daml authorization decides whether each choice succeeds. The participant node signs the transactions it submits and its confirmations with its **protocol signing key**.
- **Admin API.** Signs topology transactions, vets packages, and exports and imports contracts. These operations act on the participant node itself. The participant node does not check them against any contract. It signs topology transactions with its **namespace key**. For a decparty, each namespace owner's key counts toward the namespace threshold.

### The problem

A decparty can only submit transactions if a threshold of its members agree. The solution is having the decparty act instead through a Daml contract it signs: the members' acting parties control the choices, and the **rules contract** counts how many of them must agree ([Decentralization](https://docs.canton.network/overview/reference/decentralization)).

The set of members exists in three places:

- **The rules contract:** the members, who vote.
- **`PartyToParticipant`:** the hosts, which confirm the decparty's transactions.
- **`DecentralizedNamespaceDefinition`:** the namespace owners, which sign the decparty's topology changes.

A vote that admits or removes a member is not enough to change the topology. The nodes on the synchronizer only apply a topology change when enough namespace owners sign it. 
Another component must carry out the operational work that the decparty's contracts depend on, at least:

- Copy the decparty's contracts to a new host before it confirms.
- Syncronize vetted packages between hosts.
- Exercise the choices that close a vote / execute an action.
- Split the decparty's app rewards between the members.

Each member's DecOperator service carries out this work, from what the contracts record.

## Overall structure

![Off-ledger components of one member](images/off-ledger-components.svg)

Each member runs two components next to its participant node. On Canton Network, this participant node is part of the member's validator node.

| Component | Written by | Knows the app's templates | APIs | Role |
| --- | --- | --- | --- | --- |
| **App backend** | Each app | Yes | Ledger API | Runs the app's decisions from request to execution: vote requests, votes, closing, action confirmations, execution and expiry |
| **DecOperator service** | This library, once for every app | No. It reads the rules contract through `dec-operator-rules-v1`, and the library's `MemberState`. | Ledger API and Admin API | Carries out what the rules contract requires: topology, onboarding, member activation, package vetting, rewards |

The split follows what each component can build ([0038](../decisions/dec-operator.md#0038-decoperator-service-separation-from-the-app-backend)). Requesting a decision and confirming an action take the app's action type, which a Daml interface cannot be generic over. Closing and executing some actions need context that only the app has, such as `extraArgs` or disclosed contracts. The service does the work that the library defines, so one implementation serves every app.

## App backend

The app backend runs the app's decisions on the ledger. It is the app's own software and UI, and the app developer writes it together with the app's Daml package.

| Task | What it is for |
| --- | --- |
| **Request a vote** | Puts a decision to the members: a library action such as `DOA_AddMember` or `DOA_SetConfig`, or an app action. It exercises the app's request-vote choice, which creates a shared vote record. For `DOA_AddMember`, `AddMember.requestCid` carries the applicant's `MembershipRequest`. |
| **Cast a vote** | Records the member's vote with `Voting_CastVote`, encoded for the record's mechanism |
| **Close a decision** | Exercises `Voting_Close` once the result is decided or `voteBefore` has passed, with the current contract of each target and the app's `extraArgs` |
| **Confirm an action** | Records that the member's backend computed the same automated action from ledger state |
| **Execute and expire confirmations** | Exercises `ActionConfirmationRules_Execute` once enough Active members confirmed an action, and `ActionConfirmationRules_Expire` once a confirmation is past its `expiresAt` |
| **Show what a vote changes** | Displays the contracts an action refers to. The `VoteRecord` view holds only the `ActionId`s of the stored actions and the targets' snapshots. |
| **Bootstrap** | Creates and signs the `DecOperatorBootstrap` contract, which records the consent of the first members to their membership and the configuration |
| **Run the app** | Everything specific to the app, such as registrations or transfers |

Every app that uses the library writes this component. Closing and execution add no authority: each choice checks the contracts and fails when it is exercised too early. When several members' backends exercise the same choice, one transaction commits and the others fail, so each backend waits a random delay first. An app with only voted decisions can instead let members close decisions by hand.

Splice equivalent: `CloseVoteRequestTrigger` and `ExecuteConfirmedActionTrigger`.

# From here on its just design decisions (needs feedback)

## DecOperator service

The DecOperator service has (at least) five tasks. One service per participant node serves every decentralized operator whose decparty that node hosts. It stores no contracts and holds no keys: it signs through its participant node. Before it uses a view, it checks two things: the view's `decOperatorRulesId` names a decparty that signs the contract, and its participant node hosts that decparty or the acting parties of one of its members. It requires exactly one rules contract per governance key. With two, it stops acting for that decparty and raises an alert.

### Reconciler

The reconciler makes the topology of the decparty follow the members in the rules contract. Without it, a vote that admits or removes a member changes the rules contract only, and each operator must sign the matching topology change by hand.

Each member's reconciler reads the same contracts and computes the same target topology. It signs one change at a time, with an explicit serial, so that every reconciler signs an identical proposal. The nodes on the synchronizer apply the change once the namespace threshold is met.

#### How a topology change could be applied

The services do not send each other messages to change topology. Each one reads the ledger and signs through its own participant node, and the synchronizer collects the signatures. For example, after a vote removes member C:

1. **The ledger delivers the decision.** The vote creates a new rules contract without C. Each host of the decparty stores it, and each member's service reads it from its own participant node through the Ledger API.
2. **Each service computes the same change.** It reads the current `PartyToParticipant` mapping and its serial through the Admin API. The target is the same mapping without C's participant node, with serial + 1.
3. **Each service asks its participant node to sign.** It calls `TopologyManagerWriteService.Authorize` on the Admin API with the target mapping and serial. The participant node signs with its namespace key, one of the namespace owners and sends the signed topology transaction to the synchronizer.
4. **The synchronizer collects the signatures.** The sequencer orders each submission and delivers it to every node on the synchronizer. Each node merges the signatures of identical topology transactions. Below the namespace threshold, the transaction stays a **proposal** and has no effect.
5. **The change takes effect.** When the namespace threshold of signatures is reached, the transaction is fully authorized. It takes effect after the synchronizer's topology change delay. Other proposals with the same serial can then never take effect.
6. **The reconcilers move to the next change.** Each service sees the new mapping through the Admin API and computes the next step, such as removing C's key from `DecentralizedNamespaceDefinition`.

Signatures merge only if the topology transactions are identical: the same mapping, serial and operation. A reconciler that computes a different target creates a competing proposal with the same serial, which stays a proposal unless enough namespace owners sign it.

Four changes also need the signature of the participant node or key that they add: adding a participant node above Nominated, raising its permission, moving its hosting state forward, and adding a namespace owner. The nodes on the synchronizer reject them without it ([`topology.proto`](https://github.com/digital-asset/canton/blob/main/community/base/src/main/protobuf/com/digitalasset/canton/protocol/v31/topology.proto)). The joining member's own reconciler signs these changes, so a participant node never becomes a host or a namespace owner without its operator's service agreeing.

| Member | Its participant node in `PartyToParticipant` | Its namespace key |
| --- | --- | --- |
| Admitted, node not on the synchronizer | Not listed | Not a namespace owner |
| Admitted | Observation permission: Nominated, then Freezing, Onboarding and Active | Not a namespace owner |
| Admitted, promoted | Confirmation permission | Namespace owner |
| Active | Confirmation permission | Namespace owner |
| Former | Not listed | Not a namespace owner |

The reconciler gives the decparty these properties:

- **A participant node confirms only after the namespace owners promote it.** Observation permission lets a joining node receive transactions without confirming them. A participant node moves its own hosting state forward without the namespace owners, so the permission, not the hosting state, keeps a joining node from confirming. The reconcilers promote it before the member is activated, so an Active member's node always confirms.
- **Thresholds follow topology.** Members vote on fractions. The reconciler multiplies the confirmation fraction by the number of confirming hosts and the namespace fraction by the number of owners, and rounds up. It changes a threshold in the same topology transaction that adds or removes a host or an owner, because Canton rejects a threshold above the confirming hosts (`TOPOLOGY_CONFIRMING_THRESHOLD_CANNOT_BE_REACHED`).
- **Removal is complete.** A removal vote removes the member's participant node from `PartyToParticipant` and its key from `DecentralizedNamespaceDefinition`.

The reconciler reads only the rules contract and topology. It runs when a rules contract is created, when the decparty's topology changes, and every 30 seconds. A namespace owner whose service stops signs nothing, so topology changes need the running services of enough namespace owners to meet the namespace threshold.

Splice equivalent: `SvNamespaceMembershipTrigger`, `SvOnboardingPartyToParticipantProposalTrigger`, `SvOffboardingPartyToParticipantProposalTrigger` and `SvClearOnboardingFlagTrigger`.

### Onboarding

Onboarding makes a new member's participant node a host of the decparty, with Canton's hybrid party replication (HyPR). [ONBOARDING.md](ONBOARDING.md) describes the protocol. Before the vote, the applicant's acting parties sign its `MembershipRequest`. The reconcilers nominate the node, and the applicant's own service:

1. Vets `config.packages` and connects its node to each synchronizer in `synchronizers`. It reads both from the rules contract, which its acting parties observe.
2. Moves its node to Freezing once the node is Nominated, copies the decparty's contracts from any host with `GetRemoteAcs`, imports them, and reconnects.
3. Co-signs the promotion of its node and the addition of its key.

Any Active member's service then activates the member, as member automation.

Splice equivalent: the joining SV's onboarding in `JoiningNodeInitializer`.

### Member automation

Member automation exercises the library's choices that the reconciler's state makes due. Without it, an onboarding that has finished waits until a member exercises the choice.

| Choice | Ends |
| --- | --- |
| `DecOperatorRules_ActivateMember` | The onboarding of an Admitted member whose node has Confirmation permission and whose key owns the namespace |
| `PendingEffect_Execute` | A pending effect that the rules contract's executions left, such as the `ArchiveMemberState` of a removed member. The service finds each target through the `Target` view. |

Member automation adds no authority. Each choice checks the contracts and fails when it is exercised too early. When several services exercise the same choice, one transaction commits and the others fail, so each service waits a random delay first.

### Package vetting

Package vetting keeps the packages that every host accepts equal to `config.packages` in the rules contract. A transaction fails if it uses a package that a participant node hosting one of its stakeholders has not vetted. Hosts that vet different versions of the app's packages therefore fail the decparty's transactions.

Members change a package version by vote, with a `validFrom` time. Each service vets the next version as soon as it appears in the rules contract, so that every host accepts it before `validFrom`. It unvets versions that are neither current nor next. It does this on every synchronizer in the rules contract's `synchronizers` map.

An applicant's service vets them before its node freezes the decparty, because the node hosts a stakeholder from Onboarding on. Vetting changes only the member's own participant node, so no threshold applies. A member whose service stops does not vet new versions, so transactions that use them fail once they become current.

Splice equivalent: `SvPackageVettingTrigger`.

### Reward assignment

Reward assignment pays the decparty's app rewards to the members. The rewards accrue to the decparty, which cannot submit commands, so a member's service exercises the reward choices.

The split has two levels:

- **Between members:** by `payoutWeight` in the rules contract, over the Active members.
- **Within a member:** by the `beneficiaries` in the `MemberState` of its current admission, which the member sets without a vote. A `MemberState` whose `admissionNumber` differs from the rules contract is ignored, and a member that has not set its beneficiaries is skipped.

The service reads the split from the contracts at each payout. A membership change or a new payout weight therefore applies to the next payout, without a separate vote on the split.

Splice equivalent: `ReceiveSvRewardCouponTrigger`.
