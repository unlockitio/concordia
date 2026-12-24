<!-- SPDX-License-Identifier: Apache-2.0 -->

# Glossary

> **Not fully up to date.** Some entries name types, functions and modules
> that the code no longer has, and cap-auctions and dec-operator have no
> section yet. Check each term against the code before you rely on it.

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
mapping lists that party. `HasActingParties`, `validPartyActingFor` and
`identitiesOfActingParty` in `Cap.Core.Identity`.

**Mechanism** — the rule a resolver runs to turn ballots or bids into an
outcome: a voting rule in cap-governance, an auction format in cap-auctions.
The resolver implements each mechanism as a choice and names it by a `Text`.
`ResolutionInfo.mechanism`.

**Resolver** — the contract that runs a mechanism over the presented ballots or
bids: a template the app writes in cap-governance, the auction in cap-auctions.
`DecisionInfo.resolverId` is its id.

**Resolution** — the step that runs a mechanism and decides the outcome. In
cap-governance it creates a `Timelock` when the mechanism decides. Resolution
means the act of resolving, not the adopted outcome.

**Resolution info** — names the resolver, the mechanism and the resolution a
ballot or bid belongs to. The choice that runs the mechanism fetches its ballots
or bids by the resolution info and checks that it names this resolver and this
mechanism. `ResolutionInfo` in `Cap.Core.ResolutionV1`; `fetchGroup` and
`requireResolvedBy` in `Cap.Core.Resolution`.

**Execution terms** — who may execute or cancel an authorized execution, and
when. `ExecutionTerms` in `Cap.Governance.ExecutionV1`. A settlement holds the
same fields in `SettlementView` (`Cap.Auctions.SettlementV1`).

**Authority, admission** — `Set Party` is authority, every member signs;
`[[Party]]` is admission, the caller must cover one listed group entirely.
`validActors` and `validateActorsForRights` in `Cap.Core.Authorization`.

## cap-governance

**Decentralized party** — the parties that govern a resolver and sign for it;
the resolver may have other signatories. `DecisionInfo.resolverId.authorities`.

**Resolver in a governance flow** — a template the app writes, signed by the
decentralized party. It collects the ballots, and each mechanism is a choice on
it, run under the decentralized party's authority ·
[Resolver](docs/archive/cap-governance/governance-rationale.md#resolver).

**Voter** — a party allowed to submit a ballot to a resolver. Its right to vote
and its weight come from voting rights ·
[Governance flows in Canton](docs/cap-governance/overview.md#2-governance-flows-in-canton).

**Outcome** — what a mechanism decides. The resolver passes it to
`Action_Execute` as `outcome`. An action that defers execution stores it in
the `Timelock` it creates.

**Parameters** — what the action applies to its targets. They come from the
outcome (for example, the median of the proposed fees) or are fixed by the
action (for example, reduce the fee by 2%) ·
[Governance flows in Canton](docs/cap-governance/overview.md#2-governance-flows-in-canton).

**Target** — a contract a decision acts on, named by an `AuthenticId`. Targets
are presented as a `Map AuthenticId AnyContractId`. `Cap.Governance.Utils`.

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

**Action** — implemented by the owner of a target to let a decentralized party authorize
changes to it. It declares its targets and authorizers and reads its targets'
state for snapshots. `Action` in `Cap.Governance.ExecutionV1` ·
[Action and Timelock](docs/archive/cap-governance/governance-rationale.md#action-and-timelock).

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

## Counting

`Vote` and `VoteOutcome` are in `Cap.Governance.VoteV1`, and `Cast`,
`Casts` and `Verdict` in `Cap.Governance.Utils`.

**Vote** — what a cast records for a voter: `Absent` when no vote was
presented, `Abstained` when the voter took part without choosing an option, or
`Voted` with the option.

**Cast** — one voter's weight and `Vote`. `Casts` maps every eligible
voter to their cast.

**Verdict** — what a count concluded: `Pending` when more votes can still
change the result, or `Final` with a `VoteOutcome`. A mechanism's close rule
returns it.

**VoteOutcome** — how a decision ended: `VO_Decided` with what was decided,
`VO_Rejected` when the voters decided against the action, `VO_Undecided` when
the tally reached nothing, or `VO_Expired` when too few voters took part
before the quorum deadline. Both closing choices return it in a `VoteResult`.
