<!-- SPDX-License-Identifier: Apache-2.0 -->

# Governance POC on dec-operator
The POC builds what the simplified diagram shows. A one-time bootstrap is followed by decisions that registrars request, vote on and close through `NamingRules`. The decentralized party signs every contract.

Every action is a **native action**. A native action is a value of the app's own type `GovernanceAction`. The vote record stores it, and `NamingRules` runs it in the transaction that closes the vote.

## Architecture

The diagrams come from the whiteboard [.canton registry on dec-operator](https://claude.ai/artifact/7uNpjxfov3MSHjdjcDjGmF).

### Full registry

How the contracts of CIP #209 (.canton naming) interact when the decentralized party of dec-operator is the DRO. Registrars are its Active members. They vote through `NamingRules`, and `Voting_Close` runs each accepted action on `NameRegistry` or `NameRecord` with the authority of the decentralized party. Name sales run on `NameRegistry` and pay their fees through the `TransferFactory` of Canton Coin.

One bootstrap transaction completes `DecOperatorBootstrap` and creates `NamingRules`, `NameRegistry`, the 256 `RegistrarShard` contracts and `Treasury`.

![Contracts of the .canton registry on dec-operator and how they interact](diagrams/architecture.svg)


### What this POC builds

The POC builds the governance part only: a one-time bootstrap, then decisions from the vote request to execution. Registrars are the Active members that `NamingRules` lists. Each step is a choice on `NamingRules` that runs with the authority of the decentralized party once the rules check that the actor is a registrar. Each Active member counts once.

![The governance flow that the POC builds](diagrams/poc.svg)

0. **Bootstrap.** The founding registrars sign `DecOperatorBootstrap`. Completing it creates their `MemberState` contracts, `NamingRules` and `NameRegistry`.
1. **Request.** A registrar requests a decision on one `GovernanceAction`. `NamingRules` creates the `NamingVoteRecord`.
2. **Cast.** Each registrar votes through `Voting_CastVote`, which re-creates the vote record.
3. **Close.** Any registrar exercises `Voting_Close`. It counts the votes of the Active members and fails while the result is pending. With 3 Active members, 2 yes votes (⌈2/3 × 3⌉) accept the action.
4. **Execute.** The accepted action runs in the same transaction, with the authority of the decentralized party.
5. **Activate.** After `DOA_AddMember`, an Active member activates the new member through `DecOperatorRules_ActivateMember` (decision 0032).

**Off the ledger.** After a membership change, the DecOperator service of each member updates the hosts and namespace owners of the decentralized party to match `NamingRules`.

## Scope

- **Bootstrap:** three registrars set up the operator through `DecOperatorBootstrap`.
- **Contracts:** `NamingRules` implements `DecOperatorRules` and `Voting`. `NamingVoteRecord` implements `VoteRecord`, and the decentralized party is its only signatory. `NameRegistry` holds the fees and the pause flag. Any registrar pauses it, and only a `GA_Unpause` decision unpauses it.
- **Members:** a new member is added by vote, then an Active member activates it.
- **Decision ids:** `DecisionInfo.trackingCid` names each decision, and `id` is empty (decision 0021).
- **Visibility:** a registrar submits as its acting party and reads as the decentralized party, which its participant node hosts. `NamingVoteRecord` and `NameRegistry` have no observers.
- **Five actions:** `DOA_AddMember`, `DOA_RemoveMember`, `DOA_SetConfig`, `GA_UpdateFees` and `GA_Unpause`.
- **Left out:** name registration, shards, `NameRecord`, transfers, Canton Coin payments, `Treasury`, action confirmations and the credential interfaces.
- **No external actions.** Records store `GovernanceAction` values. `ExternalAction` and `fetchActionIds` are not used.
- **Only `ET_Atomic`.** `ET_Timelocked` would need the app to have its own `Timelock` template (decision 0022), so no record uses it.
- **No action input.** Each decision is a yes/no vote on one action, so `actionInput` is `None`.

## Actions

- **`GovernanceAction`:**
  ```daml
  data GovernanceAction
    = GA_DecOperator DecOperatorAction
    | GA_UpdateFees Fees
    | GA_Unpause
    deriving (Eq, Show)
  ```

## Layout

The POC has three packages: one with the templates, one with the Daml Script tests, and one with the end-to-end flows. The full registry adds modules to both packages and moves none of the POC's modules.

```
examples/dec-name-registry/
├── README.md
├── diagrams/
├── templates/                     cap-example-name-registry-templates
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/
│       ├── Registry.daml
│       ├── Actions.daml
│       ├── VoteRecord.daml
│       ├── Rules.daml
│       └── Bootstrap.daml
├── demo/                          cap-example-name-registry-demo
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/Demo/
│       ├── Setup.daml
│       ├── Governance.daml
│       ├── Members.daml
│       └── Registry.daml
└── e2e/                           cap-example-name-registry-e2e
    ├── daml.yaml
    └── daml/Cap/Examples/NameRegistry/E2E/
        ├── Network.daml
        └── Flows.daml
```

| Module | Holds |
|---|---|
| `Registry` | `Fees` and `NameRegistry`, with `NameRegistry_Pause` and the choices that `GA_UpdateFees` and `GA_Unpause` exercise with the authority of the decentralized party. `NameRegistry_Pause` reads the rules contract to check that the actor is a registrar. The `Target` instance names the registry for `Voting_Close`. |
| `Actions` | `GovernanceAction` and its `HasActionId` instance. `validGovernanceAction` checks an action when a registrar requests it. `executeGovernanceAction` executes it when the vote closes: a `GA_UpdateFees` or `GA_Unpause` action on `NameRegistry`, and a `GA_DecOperator` action through `executeDecOperatorAction`, which returns the new rules view. |
| `VoteRecord` | `NamingVoteRecord`, which implements `VoteRecord`, with its `IsVoteRecord` and `HasVoteActions` instances. Each decision has one record. |
| `Rules` | `NamingRules`, which implements `DecOperatorRules` and `Voting`, and its request choice. The request choice creates the `NamingVoteRecord`, archives it, and creates it again with `trackingCid` set to the first contract id. The close re-creates `NamingRules` from the rules view that `executeGovernanceAction` returns. |
| `Bootstrap` | `NamingBootstrap`. Its choice exercises `DecOperatorBootstrap_Complete` and creates `NamingRules` and `NameRegistry` from the result, in one transaction with the authority of the decentralized party. |
| `Demo.Setup` | Parties, the bootstrap, and the script steps that request, cast and close |
| `Demo.Governance` | Accepted, rejected, pending and expired decisions, and the checks on a cast |
| `Demo.Members` | `DOA_AddMember` with a `MembershipRequest`, activation, `DOA_RemoveMember` and `DOA_SetConfig` |
| `Demo.Registry` | `GA_UpdateFees` and `GA_Unpause` |
| `E2E.Network` | Parties, the bootstrap, and the off-ledger components of decision 0038: the DecOperator service of each registrar (`Cap.DecOperator.Service`), the app backend with the close context of `NamingRules` (`Cap.Governance.Automation`), the registrars' clients, and the founders' topology at the bootstrap |
| `E2E.Flows` | The same decisions, run through the services: the backend closes and executes, the reconcilers change the topology of the decentralized party (`Cap.DecOperator.Topology`), and member automation activates members and executes pending effects. No flow exercises these choices directly. |

- **One templates package.** The app defines no interface, so it has no frozen package (decision 0002). The registry and the governance stay in one package. Their dependencies differ only in `cap-governance-utils`. A split would also not change what a holder's node vets, because `RegisterName` fetches `NamingRules`.
- **Import order.** `Registry`, `Actions`, `VoteRecord`, `Rules`, then `Bootstrap`. A choice in a module below `Rules` that reads the rules contract takes `ContractId DecOperatorRules` and calls `fetchRulesView` (`Cap.DecOperator.Rules`). A `ContractId NamingRules` there would make the imports a cycle. For the same reason, `Rules` re-creates `NamingRules`, and `Actions` only returns the new view.
- **Tests in `demo/` and `e2e/`.** CI runs `dpm test` on every `multi-package.yaml` entry that ends in `/demo` or `/e2e`. `e2e/` imports nothing from `demo/`. The demo tests the choices, and the flows test the services that exercise them.
- **The close context.** A `NamingVoteRecord` names no target, so the library's `defaultCloseContext` presents none, and the closing of `GA_UpdateFees` fails without `NameRegistry` (`defaultContextCannotUpdateFees`). The backend reads the registry id from `NamingRules` and presents the registry for every decision.
- **Added by the full registry.** `templates/` gains `Names` (name format, the shard of a name and its fee), `NameRecord`, `Transfer` (`NameTransferInstruction`) and `Treasury`. They come before `Actions` in the import order. `Registry` gains `RegistrarShard` and the name choices, and `Bootstrap` also creates the 256 shards and `Treasury`. `demo/` gains `Registration`, `Transfers`, `Disputes` and `Treasury`.

## Order of work

1. **Skeleton:** both `daml.yaml` files, empty modules, and the `multi-package.yaml` entries.
2. **Tests:** `Demo.Setup`, `Demo.Governance`, `Demo.Members` and `Demo.Registry`. They fix the choices that the templates provide, and compile once the templates exist.
3. **One decision:** `Registry`, `Actions` with `GA_UpdateFees`, `VoteRecord`, `Rules` and `Bootstrap`, until `updateFeesByVote` passes.
4. **Governance and registry:** the rest of `Demo.Governance` and `Demo.Registry`: rejection, pending and expired decisions, the checks on a request, a cast and a close, `trackingCid`, `NameRegistry_Pause` and `GA_Unpause`.
5. **Member actions:** `GA_DecOperator` with `executeDecOperatorAction`, and activation, until `Demo.Members` passes.

## Decision records to update

- **Decision 0021:** its To do says to implement `Voting` in dec-operator with an end-to-end test. The POC does this in `examples/dec-name-registry/demo`, which CI runs once `multi-package.yaml` lists it. Reword the To do to name that package.
- **Vote threshold:** the close reads `config.thresholds.vote` from the rules contract that closes the decision (the `MUST` in `DecOperatorRulesV1`), so a `DOA_SetConfig` also changes the threshold of open decisions. Record this in `docs/decisions/dec-operator.md`.
