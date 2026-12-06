# Onboarding a member

How a new member's participant node starts to host the decparty, and when the member starts to vote

**Onboarding** turns an Admitted member into an Active one. When it ends, the member's participant node confirms the decparty's transactions, its namespace key is a namespace owner, and the member votes. The protocol is decided in [0032](../decisions/dec-operator.md#0032-onboarding-with-hypr-the-reconcilers-nominate-every-admitted-member) and [0033](../decisions/dec-operator.md#0033-members-acting-parties-observe-the-rules-contract). The decparty, the DecOperator service and its reconciler are described in [OFF-LEDGER.md](OFF-LEDGER.md).

> **Depends on alpha features.** Onboarding uses Canton's hybrid party replication (HyPR). In Canton 3.7, the Nominated and Freezing hosting states are not supported yet, and `GetRemoteAcs` needs the `alpha-acs-replication-support` setting on both nodes and sequencer channels on a sequencer ([Canton 3.7.0](https://docs.canton.network/global-synchronizer/release-notes/canton-releases/3-7-0.md), [Canton 3.7.3](https://docs.canton.network/global-synchronizer/release-notes/canton-releases/3-7-3.md)).

## Stages

| Stage | Rules contract | Node in `PartyToParticipant` | Key in `DecentralizedNamespaceDefinition` |
| --- | --- | --- | --- |
| Requesting | Not a member. Its `MembershipRequest` is open. | Not listed | Not an owner |
| Admitted | Admitted | Not listed until the node is on the synchronizer, then Nominated with Observation permission | Not an owner |
| Copying | Admitted | Freezing: the decparty is frozen | Not an owner |
| Catching up | Admitted | Onboarding, then Active, with Observation permission | Not an owner |
| Promoted | Admitted | Active, with Confirmation permission | Owner |
| Active | Active | Active, with Confirmation permission | Owner |

## Protocol

Before the vote, the applicant's acting parties sign its membership request. After that, the applicant submits no ledger transaction before its node hosts the decparty. Its acting parties observe the rules contract from admission, and its node signs its own topology changes.

```mermaid
sequenceDiagram
    autonumber
    participant A as Applicant<br/>service and node
    participant L as Ledger<br/>rules contract, MemberState
    participant M as Active members<br/>services
    participant S as Source<br/>any host
    participant T as Topology<br/>on each synchronizer

    Note over A,T: Admission
    A->>L: MembershipRequest, signed by all its acting parties
    M->>L: a DOA_AddMember vote with its requestCid passes
    L-->>A: request archived, Admitted, MemberState created, the rules contract now observed
    A->>A: vet config.packages, connect to each synchronizer

    Note over A,T: Nomination
    T-->>M: the node is on the synchronizer
    M->>T: add the node as Nominated, with Observation permission

    Note over A,T: Copy
    A->>T: move the node to Freezing, which freezes the decparty
    A->>S: AcsReplicationProposal, accepted after S checks topology
    S->>A: the contracts as of the freeze, over a sequencer channel
    A->>A: disconnect, import, reconnect
    A->>T: move the node to Onboarding, which ends the freeze, then to Active

    Note over A,T: Promotion and activation
    M->>T: raise the node to Confirmation and the confirmation threshold
    A->>T: co-sign
    M->>T: add the key as an owner and raise the namespace threshold
    A->>T: co-sign
    M->>L: DecOperatorRules_ActivateMember

    opt the node is Freezing for longer than freezeTimeout
        M->>T: remove the node, which ends the freeze
        Note over M,T: nominate the node again after retryDelay
    end
```

The member sets its beneficiaries with `MemberState_SetBeneficiaries` at any time. Payouts skip it until it does.

## What each service checks

Each step runs in one module of the DecOperator service ([OFF-LEDGER.md](OFF-LEDGER.md#overall-structure)), except the admission, which the app backend runs. Each service reads the rules contract through its node's Ledger API, and topology through its node's Admin API. The topology steps run on each synchronizer in `synchronizers`, and activation waits for all of them.

| Step | Who | Condition |
| --- | --- | --- |
| Admit | The app backend that closes the vote | The `MembershipRequest` in `requestCid` states the applicant, acting parties and participant node that `AddMember` admits. `executeDecOperatorAction` checks it and archives it. |
| Vet and connect | Own node, in the applicant's service | The rules contract lists the member as Admitted. It gives `config.packages` and `synchronizers`. |
| Nominate | Party topology, in every member's service | The member is Admitted. Its node, `participantNode.participantId`, is on the synchronizer with keys, has no entry, and has no attempt that ended in the last `retryDelay`. |
| Freeze | Own node, in the applicant's service | Its node is Nominated and has vetted the packages, and the service can copy now |
| Serve the copy | The source node, without its service | Topology lists both nodes for the decparty, and the applicant's node past Nominated |
| Remove | Party topology, in every member's service | The node has been Freezing for longer than `freezeTimeout`, or its member is no longer a member |
| Promote | Party topology, in every member's service; Own node co-signs in the applicant's service | The node is Active with Observation permission. The same transaction raises the confirmation threshold. |
| Add the key | Party topology, in every member's service; Own node co-signs in the applicant's service | The node has Confirmation permission. The same transaction raises the namespace threshold. |
| Activate | Library choices automation, in any Active member's service | The member is Admitted, its node has Confirmation permission and its key owns the namespace |

Party topology and the activation read only the rules contract and topology, never `MemberState`.

## Design decisions

**The applicant states what it is admitted with.** Before the vote, its acting parties sign its identity, acting parties and participant node in a `MembershipRequest`. The admission checks the request and archives it, so the members admit exactly what the applicant stated ([0035](../decisions/dec-operator.md#0035-admission-needs-the-applicants-membership-request)).

**The reconcilers nominate, and the applicant freezes.** A Nominated entry needs only the namespace owners, and only the node moves itself forward. The party decides who may host, and the node decides when: its move to Freezing is its consent to host.

**The party freezes instead of the node disconnecting.** While a node is Freezing, Canton rejects the decparty's transactions, so the contracts copied at the freeze stay current. The applicant needs no coordination with other members, and Canton moves the contracts. The cost is that the decparty stops during the copy, for up to `freezeTimeout`, once per nomination.

**The node confirms before the member votes.** Only the namespace owners can raise Observation permission, so the members decide when the node confirms. They promote it before activation, so an Active member's node always confirms and its key always owns the namespace.

**Thresholds count topology.** Each threshold is a fraction of the confirming hosts or of the namespace owners, changed in the transaction that adds one. A node that does not confirm never makes the threshold unreachable, which Canton would reject (`TOPOLOGY_CONFIRMING_THRESHOLD_CANNOT_BE_REACHED`).

**Another member activates.** The applicant gains votes and payouts from activating early, and every member's service can check topology.

**Acting parties observe the rules contract.** Before its node hosts the decparty, the applicant reads the packages to vet and the synchronizers to join. Canton delivers that contract, so the applicant does not rely on one member's answer.

**Retries need no request.** After a failed attempt, the reconcilers nominate the node again after `retryDelay`. A request would add nothing against a hostile applicant, because the delay limits its freezes either way. Members remove an applicant that keeps failing with a `DOA_RemoveMember` vote.

### Not chosen

- **Admission without the applicant's consent** ([0029](../decisions/dec-operator.md#0029-admission-needs-no-consent-from-the-applicant), replaced by 0035).
- **A hosting request that starts each attempt**, with `MemberState_RequestHosting`.
- **Offline replication**, with the node disconnected and a sponsor that signs the nomination and exports the contracts.
- **Activation by the applicant**, or by a threshold of action confirmations.
