<!-- SPDX-License-Identifier: Apache-2.0 -->

# Glossary

> **Incomplete.** cap-exchange, cap-auctions and dec-operator have no section
> yet. Their overview pages define their terms.

Each entry points at where the term is defined.

## cap-core

**AuthenticId** — names a contract by the set of parties that sign it and a
name. A checked fetch compares the id a contract computes from its own
signatories with the id the caller expects. It is not a Daml contract key. `AuthenticId`
in `Cap.Core.AuthenticIdV1`, `signatoriesId` and `fetchCheckedAny` in `Cap.Core.Fetch`.

**Identity, acting party** — an identity is a `Text` that names who votes,
confirms or is a member, such as an institution. An acting party is a party that
a mapping lists for an identity, and only those parties act for it. An identity
with no name outside the ledger is the `partyToText` of its party, and the
mapping lists that party. `validPartyActingFor` and
`identitiesOfActingParty` in `Cap.Core.Identity`.

**Mechanism** — the rule that decides an outcome: a voting mechanism in
cap-governance, a pricing rule in cap-auctions. A decision and an auction name
theirs by a `Text`: `DecisionInfo.mechanism` and `AuctionInfo.mechanism`.

**Resolver** — the contract that decides an outcome: in cap-governance, the
contract that closes the decision, and in cap-auctions, the one that closes the
auction. `DecisionInfo.resolverId` and `AuctionInfo.resolverId` hold its id.

**Execution terms** — who may execute or cancel a timelocked action, and when. `ExecutionTerms` in `Cap.Governance.ExecutionV1`.

**Authority, admission** — `Set Party` is authority, every member signs;
`[[Party]]` is admission, the caller must cover one listed group entirely.
`validActors` and `validateActorsForRights` in `Cap.Core.Authorization`.

## cap-governance

**Decentralized party** — the parties that govern a resolver and sign for it;
the resolver may have other signatories. `DecisionInfo.resolverId.authorities`.

**Resolver in a governance flow** — a contract of the app that the parties in
`DecisionInfo.resolverId.authorities` sign. It takes the vote records of a
decision, evaluates the votes with the mechanism that they name, and executes
the accepted action with the authority of those parties. It can implement
`Voting` in `Cap.Governance.VotingV1`.

**Vote record** — the contract with a decision, its actions and the votes cast
on it. A decision has one vote record, or several that hold the votes of
different voters. `VoteRecord` in `Cap.Governance.VoteV1`.

**Voter** — an identity with a weight in a decision. One of its acting parties
casts its vote ·
[Governance flows in Canton](docs/cap-governance/overview.md#2-governance-flows-in-canton).

**Outcome** — what a mechanism decides. If the outcome holds a value that the
action needs, the resolver passes it to the execution as `actionInput`. A
`Timelock` stores it until the action executes.

**Parameters** — what the action applies to its targets. They come from the
outcome (for example, the median of the proposed fees) or are fixed by the
action (for example, reduce the fee by 2%) ·
[Governance flows in Canton](docs/cap-governance/overview.md#2-governance-flows-in-canton).

**Target** — a contract a decision acts on, named by an `AuthenticId`. Targets
are presented as a `Map AuthenticId AnyContractId`. `Target` in
`Cap.Governance.ExecutionV1`.

**Snapshot** — what must still be true of a target when the execution acts on
it: a recorded state, a recorded contract id, or neither. `Snapshot` in
`Cap.Governance.ExecutionV1`.

**Taking a snapshot** — filling an open part of an action's target with the
target's current state or contract id. `takeStateSnapshots` and `takeCidSnapshots` take
snapshots for an action (`takeStateSnapshotsWith` and `takeCidSnapshotsWith` with a
reader you supply); `mergeSnapshots` merges them into the action's targets.
`Cap.Governance.Utils`.

**Drift** — the change a target is allowed between its snapshot and being acted
on, judged by a policy the action supplies. `DriftPolicy` and `fetchTargetMatchingSnapshot` in
`Cap.Governance.Utils`.

**Action** — a change to one or more targets. A native action is a value of the
app's action type, which the vote record stores. An external action is a
contract that implements `ExternalAction`: it states its targets and
authorizers, and reads its targets' state for snapshots. `ExternalAction` in
`Cap.Governance.ExecutionV1` ·
[Execution of accepted actions](docs/cap-governance/background/execution.md#actions-and-timings).

**Timelock** — an accepted action that executes in a later transaction, from
`opensAt`, unless a canceller cancels it or it expires. The closing creates it
with `ET_Timelocked`, with the snapshots taken at closing. `Timelock` in
`Cap.Governance.ExecutionV1`.

**Pending effect** — work that an execution leaves for a later transaction,
with no delay and no cancellers. It names its targets by
`Target` id, so an off-ledger service finds and executes it without knowing
the app. `PendingEffect` in `Cap.Governance.ExecutionV1`.


**Voting right** — a contract the app registers that gives one or more holders
the right to vote, each with a weight. A contract can carry one right or
several. `HasWeights` and `fetchSummedWeights` in
`Cap.Governance.Utils`.

**Weight** — how much a voter's vote counts: the sum of the weights of the
voting rights the voter holds. `fetchSummedWeights` sums them over one
contract per id, `fetchWeightsOfContract` reads a single contract, and
`fetchWeightsPerId` returns them per id, unsummed. In
`Cap.Governance.Utils`.

## Evaluating the votes

`Vote`, `CastVote`, `DecisionOutcome` and `DecisionResult` are in
`Cap.Governance.VoteV1`, and `DecisionState` in `Cap.Governance.Utils`.

**Vote** — a voter's vote: `Absent` when the voter has not voted, `Abstained`
when it voted for no option, or `Voted` with the option. A vote record stores a
`CastVote` for each voter that voted: the vote, the acting party that cast it,
the reason and the time.

**DecisionState** — what a mechanism returns: `Pending` when more votes can
still change the outcome, or `Final` with a `DecisionOutcome`.

**DecisionOutcome** — how a decision ended: `DO_Accepted` with what the voters
accepted, `DO_Rejected` when they rejected the action, `DO_Undecided` when the
votes reached no outcome, or `DO_Expired` when too few voters took part before
the quorum deadline. `Voting_Close` returns it in a `DecisionResult`.
