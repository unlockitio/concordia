<!-- SPDX-License-Identifier: Apache-2.0 -->

# cap-governance considerations

This file lists topics the cap-governance documentation must cover in the
future.

## The outcome shared by a resolver and an action

A resolver passes the outcome of a mechanism to an action as an `AnyValue`
(`outcome` in `Action_Execute`). Neither side knows the other's
template, so the shape of the outcome is an agreement between the mechanism and
the action that no type or interface states.

- An action that defines its own parameters (for example, reduce a fee by 2%)
  needs only to be approved, and works with any mechanism.
- An action that takes its parameters from the outcome (for example, set a fee
  to the median of the votes) works only with mechanisms that produce a type the action can decode.

If the shapes do not match, `Action_Execute` aborts when the
resolution runs, after the vote has taken place. The transaction rolls back, so
no vote record is consumed, but the vote cannot authorize that action.

The documentation must cover:

- that each mechanism documents the outcome it produces, and actions are
  written against it;
- an example of a matching pair, and of a pair that does not match;
- a possible addition in a later interface version: a label in `ActionView`
  naming the outcome an action accepts, so that a resolver can refuse a
  mismatched action when a vote opens rather than at resolution.

## Vote encoding

Votes cast through the `Resolver` interface and counted through the `VoteRecord`
interface are `AnyValue`, so a wallet, a vote record and a resolver written apart
must agree on how each vote is encoded.

The mechanism name (`ResolutionInfo.mechanism`, shown in every `VoteRecordView`)
is the key to the format. A wallet reads it and encodes the vote the way that
mechanism documents. No type or map in code states the format: the resolver
decodes and checks every vote it counts with its own decoder. A resolver that
can check a vote when it is cast should, so that a malformed vote fails at
submission rather than being ignored at the count.

A vote's value is what the mechanism defines it to be: an approval such as
`yay`, one of the record's options, or a value such as a fee that counting
turns into the outcome passed to the action. Each mechanism documents:

- the vote: its type and its `VoteCodec`, one of the codecs in
  `Cap.Governance.VoteCodec` (`textVoteCodec`, `decimalVoteCodec`, `boolVoteCodec`) or its own for a
  structured vote;
- whether it accepts `Abstained`;
- the labels or bounds a vote must meet, and the `VoteRecordView.meta` keys
  that carry them. When voters choose among a record's options, the labels are
  its `options`, checked with `validateIsOneOf`.

Mechanism names are namespaced by app, because a wallet looks the format up by
name alone: two apps that both call a mechanism `majority` with different
encodings could not be told apart.

The mechanisms of the examples:

| Mechanism | Vote | Abstained | Options or bounds |
|---|---|---|---|
| `private-majority-vote.majority` | `Text`, `textVoteCodec`: `"yay"` or `"nay"` | no | fixed by the mechanism |
| `babydso.weighted-vote` | named numbers, `AV_Map` of `AV_Decimal`, `parametersVoteCodec` | no | none |
| `babydso.confirmation` | the outcome itself, as an `AnyValue` | no | none |

The documentation must still cover the structured vote kinds that more than one
app needs, such as rankings, and give them codecs in
`Cap.Governance.VoteCodec`.

## Casting through the resolver

A vote is cast on the resolver, with `Resolver_CastVote` or with a choice of the
app's own, such as `DecOperatorRules_CastVote`. The vote record has no cast
choice, for two reasons:

- **The resolver checks the voter.** It holds the current voters, weights and
  members, so a cast is checked against them.
- **A private vote creates a record.** With one record per voter, a cast
  creates or changes the voter's record, not the record of the decision.

`Resolver_CastVote` takes the decision's `ResolutionInfo`, which a wallet reads
from the record's view. Its `extraArgs` carry what the implementation needs,
such as the vote record to cast on, the way the Token Standard passes a choice
context.

## Changing a mechanism

A mechanism's close rule is policy, so it is in `cap-governance-resolution-utils`,
which can be upgraded. A decision names its mechanism in
`ResolutionInfo.mechanism` when it opens. If an upgrade changed the close rule
of a mechanism, the decisions already open under its name would be closed by a
rule that their voters did not vote under. A changed close rule therefore gets
a new mechanism name, such as `splice-vote-2`, and the old mechanism stays
until no decision is open under it.

The same holds for a mechanism's codec and vote checks: a vote cast under the
old ones must still decode and pass at the count.

The documentation must cover:

- how a resolver keeps both mechanisms while decisions under the old one are
  open;
- whether the mechanism name carries a version by convention.

## Functions in frozen packages

Interface definitions cannot be upgraded, so a `-v1` package is never
upgraded, and neither are the types packages the interfaces depend on
(`cap-core-identity-v1`, `cap-core-fraction-v1`). A function in one of these
packages cannot be fixed without a `-v2` package. A function in a `utils`
package can be upgraded, because no frozen package depends on it.

A `-v1` package holds a function only when the function defines the meaning of
its type: two parties that used different versions of the function would mean
different things by the same value. Freezing such a function costs nothing,
because changing it would define a new type. Examples:

- `validFraction` and `validInUnitInterval` in `Cap.Core.FractionV1`. If one
  package accepted 4/3 as a threshold and another refused it, a stored
  threshold would mean different things to them.
- The `Ord` instance of `Fraction` in `Cap.Core.FractionV1`. If one package
  compared fractions by value and another by numerator first, they would
  disagree on whether 2/5 is below the threshold 1/2. The instance compares
  values, and `validFraction` requires lowest terms, so the derived `Eq`
  compares values too.
- `signatoriesKey` in `Cap.Core.AuthenticKeyV1`. If two versions derived the
  key from the signatories differently, the keys of the same contract would
  not match, and the identity check would fail.
- `quorumDeadline` in `Cap.Governance.VoteRecordV1`. It defines what
  `quorumBefore = None` means, so two versions that differed would close the
  same decision at different times.

A function stays in a `utils` package when it is:

- a policy, such as dec-operator's rule that `vote` is above 1/2, or
  `byzantineQuorum`;
- arithmetic built on the type, such as `votersForShare`;
- a function that fetches, runs in `Update`, or uses `Cap.Core.Checks`, which
  is in the upgradable `cap-core-base`.

A function in a `-v1` package is small, pure and total, depends on nothing
beyond `daml-stdlib`, and has tests in the library tests. The rule says where
the code is, not who runs it: a contract that stores a `Fraction` still calls
`validInUnitInterval` when it is created.

The documentation must cover:

- whether a library encoding of `ActionId` belongs in `cap-governance-execution-v1`.
  The view claims that an `ActionId` is injective, but each app builds the text.
