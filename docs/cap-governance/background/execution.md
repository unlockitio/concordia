<!-- SPDX-License-Identifier: Apache-2.0 -->

# Execution of accepted actions

How the action that a decision accepts reaches its targets

When the voters accept a decision, the resolver closing choice executes the action that
the vote record stores (or the mechanisms computed), or schedules it for a later transaction. This page
describes the flow and the design options an app has.

## Actions and timings

- **Native action.** A typed value of the app that the vote record stores.
  The app's code executes it.
- **External action.** An `ExternalAction` contract that the vote record
  stores by its contract ID. `ExternalAction_Execute` executes it. (explain decision)
- **Atomic (`ET_Atomic`).** The transaction that closes the decision executes
  the action.
- **Timelocked (`ET_Timelocked`).** The closing creates a `Timelock` instead.
  The `Timelock` executes the action in a later transaction, within its
  execution window. 

The action does not receive the timing, so the same code executes it in both
cases. (explain decision)

## Flow

```
request   the resolver's choice stores the actions, their ids, the schedule and the timing
cast      the voters accept or reject the action and its timing together
close     the mechanism evaluates the votes
          DO_Accepted: select the stored action and its input
            ET_Atomic    → execute the action      → output: CO_Executed
            ET_Timelocked → create a Timelock    → output: CO_Timelocked
later     Timelock_Execute executes the action, or
          Timelock_Cancel and Timelock_Expire archive it
```

1. **Request.** The resolver's own choice creates the vote records. It
   stores each action with its `ActionId`, the schedule and the timing.
   (explain decision)
2. **Cast.** The vote record shows the timing, so the voters see it before
   they vote.
3. **Close.** On `DO_Accepted`, the closing selects the stored action and
   builds the `AcceptedAction`: its id and its input. It then executes the
   action or creates the `Timelock`. The party that closes chooses neither
   the action nor the timing. (explain decision)
4. **Execute later.** For a timelocked action, an executor exercises
   `Timelock_Execute` between `opensAt` and `expiresAt`. From `cancelAfter`,
   a canceller can exercise `Timelock_Cancel` instead.


The resolver app implements `Timelock` with its own cancellation policy.


## Option: atomic or scheduled

An atomic action executes in the transaction that closes the decision. When
that happens depends on the schedule of the decision and on its mechanism.
Splice also executes an accepted action when the vote closes, and its
`targetEffectiveAt` keeps the vote open until a set time. The mechanism
`spliceByzantineQuorum` does the same for a schedule with `quorumBefore`: it
accepts the decision only from `voteBefore`, and the voters can change their
votes until then.

| Requirement | Timing |
|---|---|
| The action does not execute before a set time, and the voters can change their votes until then | atomic, with `voteBefore` at that time and a mechanism that does not accept earlier |
| The decision is final before the action executes | scheduled |
| Named parties can cancel after acceptance | scheduled |
| A failed execution does not block the closing | scheduled |
| Executors other than the party that closes | scheduled |

A timelocked action costs a second transaction, a `Timelock` template, and a
contract that holds the resolver's authority until it executes, is cancelled
or expires.

## Option: who chooses the timing

The request choice sets the timing, and the execution terms of a scheduled
action, when it creates the vote records. (explain decision) The app chooses
how the request choice sets it:

- **The requester chooses.** The request choice takes the timing as an
  argument. It can still limit it, for example to executors and cancellers
  that the app names.
- **The app fixes it.** The request choice sets the timing by the app's
  rules: per type of action, or from a setting in the rules contract. The
  requester does not pass it. Set per type of native action, the action
  effectively fixes its own timing.
- **Both.** The app fixes part of the terms, such as the executors, and the
  requester chooses the rest, such as `opensAt`.

Whichever way it is set, the request choice refuses a timing that an action
does not support:

- **Native action.** The app's code knows each type of action and the timings it
  supports.
- **External action.** The action's author states the timings in a `meta`
  key of `ExternalActionView`, which the request choice reads. Or the
  resolver keeps its own list for the templates it trusts, in the check it
  passes to `fetchExternalAction`.

After the request, three checks enforce when the action executes:

- **The schedule and the mechanism.** The closing aborts while the mechanism
  returns `Pending`.
- **The execution terms.** `Timelock_Execute` requires a ledger time at or
  after `opensAt` and before `expiresAt` (`requireCanExecute`).
- **The action's own conditions.** An external action's `ExternalAction_Execute`
  can require a time of its own, such as a deadline, whoever calls it.

## Pending effects

An execution can leave work for a later transaction: a **pending effect**
(`PendingEffect`). A pending effect has no delay and no cancellers,
so the voters cannot stop it. The decision that left it has
already taken effect. Use it for work that the closing cannot do, such as
archiving a contract whose holder can re-create it and change its contract ID.

| | `Timelock` | `PendingEffect` |
|---|---|---|
| Created by | The closing, with `ET_Timelocked` | The action's execution |
| Delays | The whole action, until `opensAt` | Nothing; the action has executed |
| Cancellers | Named in `ExecutionTerms` | None |
| Expiry | `expiresAt`, optional | `expiresAt`, optional, for clean-up only |
| Executors | Fixed sets of parties | Checked by the implementation when it executes |

A pending effect names its targets by `Target` id. An off-ledger service finds
it with a query, finds the current contract of each target through the
`Target` view, and exercises `PendingEffect_Execute` with their contract IDs.
If a holder re-creates a target in between, the execution fails and the
service retries in its next run.

The pending effect and its targets must follow two rules:

- **Only the pending effect archives its targets.** Every other consuming
  choice of a target re-creates it with the same id. Daml cannot prove that a
  contract is absent, so an effect whose target is archived another way
  cannot execute.
- **Executing needs only the targets' contract IDs.** A generic service has no
  `extraArgs` and no app-specific disclosed contracts.

`PendingEffect_Expire` archives an effect without executing it. It is for
clean-up only: a pending effect should execute. The implementation allows it
in two cases:

- **By decision.** The actors include every authority of the resolver, so a
  decision of the resolver expires it at any time.
- **By expiry.** `expiresAt` has passed. The implementation checks the actors
  by its own rule. With `expiresAt` set to `None`, only a decision expires
  the effect.

dec-operator uses one pending effect: a member's removal leaves an
`ArchiveMemberState` that archives the removed admission's `MemberState`. It has no expiry.
