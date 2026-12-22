<!-- SPDX-License-Identifier: Apache-2.0 -->

# Architecture

How the CAP packages depend on each other, and how an app composes them

CAP has four parts: cap-core, cap-governance, cap-auctions and dec-operator. Each part is a set of Daml packages. This page shows how the parts use each other and the Canton Token Standard, which kinds of package they contain, and how an app builds on them, with the name registry example (`examples/dec-name-registry`) as the worked case. The last sections describe cap-core and link to the pages of the other parts.

[Packages](packages.md) lists every package with its version and tests. [Versioning and upgrades](versioning-and-upgrades.md) describes what can change after the first release.

## The parts and how they use each other

![The four CAP parts, the packages of the name registry and the Token Standard packages, with an arrow for each use](images/architecture-overview.svg)

Each arrow points from the code that uses to the code that it uses.

| Part | Uses | For |
| --- | --- | --- |
| cap-core | Token Standard Metadata V1 | `AnyValue` and `AnyContractId`. The other parts also take `Metadata` and `ExtraArgs` from it. |
| cap-governance | cap-core | `AuthenticId` to name resolvers and targets, `Fraction` for thresholds, checks, checked fetches, time windows and acting parties |
| dec-operator | cap-governance | `DecOperatorRules` requires `Voting`, so members change the rules contract by vote. `MemberState` implements `Target`, and `ArchiveMemberState` implements `PendingEffect`. |
| dec-operator | cap-core | `Fraction` thresholds, identities with acting parties, checks |
| cap-auctions | cap-core | `AuthenticId` for the resolver, checks and bid filters, time windows, rights as sets of parties |
| cap-auctions | Token Standard V2 | Holding V2 for accounts and instruments. Allocation V2 and AllocationInstruction V2 to reserve assets and settle exchanges. |
| Name registry | dec-operator | `NamingRules` implements `DecOperatorRules`. `GovernanceAction` wraps `DecOperatorAction`, and the beneficiaries in `MemberState` are the payees of each auction. |
| Name registry | cap-governance | `NamingRules` implements `Voting`, `NamingVoteRecord` implements `VoteRecord`, and `NameRegistry` implements `Target`. Decisions close with the Splice vote. |
| Name registry | cap-auctions | `PriceClock` and the Dutch clock helpers. No template implements an auction interface: the claim is the sale, and the decentralized party issues the name itself. |
| Name registry | Token Standard | `NameRecord` implements Holding V2. The claim pays the registrars in Canton Coin through the TransferInstruction V2 `TransferFactory`. |

cap-governance and cap-auctions do not depend on each other. An app that needs both, as the name registry does, depends on both, and both use the same cap-core packages.

## Package kinds

The suffix of a package name gives its kind ([`NAMING.md`](../../NAMING.md)).

| Kind | Suffix | Contains | After the first release | May depend on |
| --- | --- | --- | --- | --- |
| Interface and types | `-v1` | Interfaces, their view types and the types they share. A few small, pure functions that define what a type means. | Frozen. A change ships as a `-v2` package next to it. | `-v1` packages and Token Standard API packages |
| Utility | `-utils` | Helpers, type classes, vote mechanisms and pricing rules. No templates. | Upgradable | `-v1` and `-utils` packages, Token Standard utilities |
| Templates | `-templates`, and app packages | Templates and their helpers | Upgradable | Any library package except automation and tests |
| Automation | `-automation` | Daml Script models of off-ledger services | Not uploaded to a ledger | `-v1` and `-utils` packages, never a template package, so that they work with any app's templates |
| Script helpers | `-testing` | The Daml Script test environment, and the off-ledger steps of a wallet, a registry or an app backend | Not uploaded to a ledger | Library packages and the vendored Token Standard test code, never an example |
| Test templates | `-test-templates` | Templates that only tests use, without Daml Script | Upgradable, not for production | `-v1` and `-utils` packages |
| Tests | `-tests-unit`, `-tests-ledger` | Daml Script tests, in memory or with Token Standard test registries | Not released | Any library package, never an example |

A Daml interface cannot be upgraded, so a package that defines one never changes after the first release, and neither do the types packages that it depends on: `cap-core-authentic-id-v1`, `cap-core-fraction-v1` and `cap-auctions-auction-v1`. No frozen package depends on a utility package. A fix to a helper therefore reaches every app through an upgrade of the utility package, and never needs a new interface package. [Functions in frozen packages](../governance/considerations.md#functions-in-frozen-packages) gives the rule for the few functions that sit in a `-v1` package.

The graph shows the direct dependencies of each library package. Frozen packages are blue, upgradable packages gray, and the Daml Script models purple. Every package except `cap-core-authentic-id-v1` and `cap-core-fraction-v1` also depends on `splice-api-token-metadata-v1`, which the graph leaves out.

![The direct dependencies of each library package, with the frozen packages in blue](images/package-dependencies.svg)

`dec-operator-automation` is the Daml Script model of the DecOperator service of each member. Like `cap-governance-automation`, it depends on no template package, and reads an app's contracts only through interfaces.

## Interfaces, rules and helpers

CAP defines an interface only where code must work with a contract whose template it does not know when it is compiled ([Introduction](introduction.md#when-a-template-is-enough)). Everything else is stored types and helpers. The work splits in three:

- **The interface** fixes what that code reads and exercises: a view and a set of choices. The body of each choice calls its `Impl` method, such as `timelock_executeImpl` for `Timelock_Execute`, which each template implements, and does nothing else. Two choices have fixed bodies instead: `VoteRecord_Consume` archives the record, and `VotingRights_PublicFetch` returns the view. `Target` and `ActionConfirmation` have a view and no choices.
- **The doc comment** of each choice lists the rules that every implementation `MUST` follow, and names the helper that checks them.
- **The helpers**, in the utility packages, run the checks and do the work: closing a decision, executing its action, awarding a lot, settling the exchanges.

For example, `Timelock_Execute` in `cap-governance-execution-v1` states that an implementation MUST require that the execution window is open and that the actors are executors (`validExecution`). The timelock template of an app calls the helper in its `timelock_executeImpl`:

```daml
interface instance Timelock for MajorityTimelock where
  -- ...
  timelock_executeImpl arg = do
    now <- getTime
    requireMet (validExecution executionTerms arg.actors now)
    result <- exercise actionCid ExternalAction_Execute with ...
```

The checks stay out of the interface packages because those packages are frozen. In a utility package, a fix ships in a new version. Implementations can also add conditions of their own for example `Timelock_Cancel`.

A client that exercises an interface choice relies on the code of the template that implements it.

The code outside an app that works through the interfaces includes `cap-governance-automation`, which closes decisions and runs pending effects, the DecOperator service of each member, wallets, and the Java reader in `api/`, which serves the interface views from PQS. [Read CAP contracts from a client](../integration/reading-contracts.md), [Run closing and pending-effect automation](../integration/automation.md) and the [CAP query API](../../api/README.md) describe this side.

The helpers take type classes where they can, rather than the interfaces: `IsVoteRecord`, `HasVoteActions`, `HasActionId`, `HasWeights` and `HasState` in cap-governance, and `HasCheckedFetch` and `HasActingParties` in cap-core. A template uses the helpers whether or not it implements an interface. The utility packages give the instances for the interfaces, such as `HasWeights` for `VotingRights`. The cap-auctions helpers define no class and no data type. Those on a bid take a contract of the `Bid` interface, which a bid template implements, and the others take values of the interface types, such as a `[Quote]`.

## How an app composes CAP

1. **Write the templates of your workflow.** For a decision by vote, these are the resolver (the rules contract), the vote record and the targets. For an auction, the auction proposal, the auction and the bids.
2. **Implement a CAP interface** on a template when code that does not know the template reads or exercises its contracts: automation, a wallet, another app or the DecOperator service.
3. **Call the helpers in your choices.** Abort with `requireMet` on the errors of the party that submits. Ignore, with the filters of `Cap.Core.Checks`, the votes or bids that fail for a reason of their own. Then run the mechanism or the pricing rule, and close, execute or settle with the helpers.
4. **Keep your actions in your own action type.** A vote record stores the app's actions, each with its `ActionId`, and the closing executes the accepted one with the app's code. A Daml interface cannot be generic over the type of the action, so the resolver, the vote record and the action type are always the app's. An app on dec-operator adds a variant that wraps `DecOperatorAction`, and executes it with `executeDecOperatorAction`.

The name registry composes all four parts this way:

| Template | Package | Implements | Uses |
| --- | --- | --- | --- |
| `NamingRules` | governance | `DecOperatorRules`, `Voting` | `fetchVoteRecordForCast`, `validCast`, `fetchVoteRecords`, `expectSingleAction`, `expectFinalOutcome`, `consumeVoteRecords` and `spliceMechanism` from cap-governance. `executeDecOperatorAction`, `activateMember`, `fetchActiveMemberStates` and `beneficiaryWeights` from dec-operator. |
| `NamingVoteRecord` | governance | `VoteRecord` | `withActionIds`, and the instances of `IsVoteRecord` and `HasVoteActions` |
| `GovernanceAction` | governance | (a data type) | `GA_DecOperator` wraps `DecOperatorAction`. The other variants change `NameRegistry` or the release terms. |
| `NameRegistry` | names | `Target` | `fetchRulesView` and `validateIsPartyOfAnyActiveMember`, to let any registrar pause the registry |
| `NameRecord` | names | Token Standard `Holding` V2 | Each name is an instrument whose admin is the decentralized party |
| `NameAuction` | auction | none | `dutchClockPrice`, `validDutchClock` and `validDutchClockDeadline`. Pays each payee with `TransferFactory_Transfer`. |
| `NamingBootstrap` | governance | none | `DecOperatorBootstrap_Complete`, then creates `NamingRules` and `NameRegistry` |

The [example's README](../../examples/dec-name-registry/README.md) walks through the flows.

## Where the Token Standard enters

CAP depends on the Token Standard API packages and not on any specific registry. The DARs are vendored in `lib/`.

| Token Standard package | Used by | For |
| --- | --- | --- |
| `splice-api-token-metadata-v1` | Every CAP package except the two cap-core types packages | `Metadata` in every view and result, `ExtraArgs` in every choice that takes context, `AnyValue` for encoded votes and target states, `AnyContractId` |
| `splice-api-token-holding-v2` | cap-auctions, name registry | `Account` and `InstrumentId` in the auction terms and allocations. `NameRecord` implements `Holding`. |
| `splice-api-token-allocation-v2` | cap-auctions | `SettlementInfo` in `AuctionInfo`, the `Allocation`s that back the bids and the principal, and `SettlementFactory` to settle the batches |
| `splice-api-token-allocation-instruction-v2` | cap-auctions | `AllocationFactory`, through which `Bid_Close` and the close or the claim create the allocations made at settlement |
| `splice-token-standard-utils` | `cap-auctions-utils`, name registry | Helpers such as `basicAccount` |
| `splice-api-token-transfer-instruction-v2` | name registry | `TransferFactory`, to pay in Canton Coin |

Token Standard V2 ([CIP-0112](https://github.com/canton-foundation/cips/blob/main/cip-0112/cip-0112.md)) enters cap-auctions in `cap-auctions-auction-v1`: every auction names its Token Standard settlement in `AuctionInfo.settlement`, and every allocation of the auction is made for it. [Settling auction exchanges](../auctions/settlement.md) describes the allocations, the settlement and the helpers. cap-governance, dec-operator and cap-core use only the metadata package.

The ledger tests and the demos also use the V1 API packages and `splice-api-token-transfer-events-v2`, vendored in `lib/`, and run against Token Standard test registries and the Amulet registry of Canton Coin, vendored in `cap-exchange/testing/lib/`.

## cap-core

cap-core is the base of the other parts. It defines no interfaces.

![The modules of cap-core and the modules that each one imports](images/cap-core.svg)

- **Naming contracts.** An `AuthenticId` names a contract by the parties that sign it and a name, without its contract ID, which changes each time the contract is re-created. Resolvers, targets and rules contracts are named this way. `HasCheckedFetch` gives the group a contract belongs to, such as its `AuthenticId` or its decision, and `fetchChecked` aborts on a contract of another group. When the group is an id built from the signatories (`signatoriesId`), a party cannot present a copy that it signed itself.
- **Two ways to fail.** A check returns its unmet conditions, and the caller decides. `requireMet` and `requireMetFrom` abort, for the errors of the party that submits. The filters (`ignoreFailing`, `applyFilters`) set aside a contract that fails for a reason of its own, such as a voter with two vote records or a bid that reuses an account, so that one invalid input does not block a decision or an auction. The ignored contracts come back with their reasons, and the result of the closing reports them, as `DecisionResult.uncounted` does.
- **Rights and identities.** A right is a list of sets of parties, and the actors must include every party of one set (`validActors`). An identity is a `Text` with its acting parties, so a member keeps its votes when its parties change.
- **Time.** Every time condition is a half-open `Window`. `requireOpen` and `requireClosed` compare it with the ledger time.

[Identity and authorization](../core/identity-and-authorization.md), [Checks and failures](../core/checks.md) and [Time windows](../core/time-windows.md) describe each module.

## The other parts

- [cap-governance](../governance/overview.md): decisions by vote, in a decision layer, an action layer and a target layer. [Decisions and votes](../governance/decisions-and-votes.md) follows a decision from its request to the execution of the accepted action.
- [Decentralized operator](../dec-operator/overview.md): the members of a decentralized party, its rules contract, and the DecOperator service of each member. [On-ledger architecture](../dec-operator/ON-LEDGER.md) and [Off-ledger components](../dec-operator/OFF-LEDGER.md) describe each side.
- [cap-auctions](../auctions/overview.md): auction formats that settle through Token Standard V2 allocations. [Settling auction exchanges](../auctions/settlement.md) describes the compositions and their helpers.

## Next steps

- [Packages](packages.md): every package, its version and its tests.
- [Versioning and upgrades](versioning-and-upgrades.md): what changes after the first release.
- [Build and test Concordia](../get-started/build-and-test.md), including how to depend on CAP from your package.
- [Examples](../examples.md): what each example shows and how to run it.
