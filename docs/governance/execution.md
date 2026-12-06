<!-- SPDX-License-Identifier: Apache-2.0 -->

# Execution of accepted actions

How the action that a decision accepts reaches its targets

When the voters accept a decision, the resolver closing choice executes the action that
the vote record stores (or the mechanisms computed), or schedules it for a later transaction. This page
describes the flow and the design options an app has.

## Actions and timings

- **Native action.** A typed value of your app that the vote record stores.
  Your app's code executes it.
- **External action.** An `ExternalAction` contract that the vote record
  stores by its contract ID. `ExternalAction_Execute` executes it. (explain decision)
- **Atomic (`ET_Atomic`).** The transaction that closes the decision executes
  the action.
- **Scheduled (`ET_Scheduled`).** The closing creates an `Executable` instead.
  The `Executable` executes the action in a later transaction, within its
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
            ET_Scheduled → create an Executable    → output: CO_Scheduled
later     Executable_Execute executes the action, or
          Executable_Cancel and Executable_Expire archive it
```

1. **Request.** Your resolver's own choice creates the vote records. It
   stores each action with its `ActionId`, the schedule and the timing.
   (explain decision)
2. **Cast.** The vote record shows the timing, so the voters see it before
   they vote.
3. **Close.** On `DO_Accepted`, the closing selects the stored action and
   builds the `AcceptedAction`: its id and its input. It then executes the
   action or creates the `Executable`. The party that closes chooses neither
   the action nor the timing. (explain decision)
4. **Execute later.** For a scheduled action, an executor exercises
   `Executable_Execute` between `opensAt` and `expiresAt`. From `cancelAfter`,
   a canceller can exercise `Executable_Cancel` instead.


Your resolver app implements `Executable` with its own cancellation policy.


## Option: atomic or scheduled

An atomic action with `effectiveAt` executes at a set time: the decision
cannot be accepted before it, and the voters can change their votes until
then. Splice uses only this (`targetEffectiveAt` in `DsoRules`).

| You need | Timing |
|---|---|
| The action executes at a set time | atomic, with `effectiveAt` |
| The decision is final before the action executes | scheduled |
| Named parties can cancel after acceptance | scheduled |
| A failed execution does not block the closing | scheduled |
| Executors other than the party that closes | scheduled |

A scheduled action costs a second transaction, an `Executable` template, and a
contract that holds the resolver's authority until it executes, is cancelled
or expires.

## Option: who chooses the timing

Your request choice sets the timing, and the execution terms of a scheduled
action, when it creates the vote records. (explain decision) Your app chooses
how the request choice sets it:

- **The requester chooses.** The request choice takes the timing as an
  argument. It can still limit it, for example to executors and cancellers
  that your app names.
- **Your app fixes it.** The request choice sets the timing by your app's
  rules: per type of action, or from a setting in your rules contract. The
  requester does not pass it. Set per type of native action, the action
  effectively fixes its own timing.
- **Both.** Your app fixes part of the terms, such as the executors, and the
  requester chooses the rest, such as `opensAt`.

Whichever way it is set, the request choice refuses a timing that an action
does not support:

- **Native action.** Your code knows each type of action and the timings it
  supports.
- **External action.** The action's author states the timings in a `meta`
  key of `ExternalActionView`, which your request choice reads. Or your
  resolver keeps its own list for the templates it trusts in
  `fetchActionIds`.

After the request, three checks enforce when the action executes:

- **`effectiveAt`.** The closing does not accept the decision before it.
- **The execution window.** `Executable_Execute` requires that the window from
  `opensAt` to `expiresAt` is open (`validExecution`).
- **The action's own conditions.** An external action's `ExternalAction_Execute`
  can require a time of its own, such as a deadline, whoever calls it.
