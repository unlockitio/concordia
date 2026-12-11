<!-- SPDX-License-Identifier: Apache-2.0 -->

# Governance POC on dec-operator
The POC builds what the simplified diagram shows. A one-time bootstrap is followed by decisions that registrars request, vote on and close through `NamingRules`. The decentralized party signs every contract.

Every action is a **native action**. A native action is a value of the app's own type `GovernanceAction`. The vote record stores it, and `NamingRules` runs it in the transaction that closes the vote.

## Architecture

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

## Auctioning expired names


When a name expires, the decentralized party sells it in a Dutch auction. In CIP #209, `TransferWithoutApproval` gives an expired name to the first registrar that consumes the name's shard, and the registrars receive only the floor fee. The auction gives every user the same access to the name, and the price it reaches goes to all registrars. This is the auction flow of milestone 5, with payment through the Token Standard, in the same app as the governance flow.

Any registrar releases an expired name into a Dutch auction that the decentralized party runs. The price falls from the floor fee plus a premium to the floor fee. The first bidder to claim at the clock price buys the name. In the claim's transaction, the bidder pays the registrars in Canton Coin with the Token Standard `TransferFactory`, and the decentralized party gives the bidder the name. The decentralized party holds no Canton Coin at any point.

The diagram comes from the whiteboard [.canton registry: auctioning expired names](https://claude.ai/artifact/JPFPQ9drRsRWSf9tRL2o4X). It still shows the earlier design, with allocations and a split by the decentralized party.

![The release, claim and payment of an expired name](diagrams/auction.svg)

### Roles

| Role | Party |
|---|---|
| Seller | The decentralized party. It is the admin of the name instrument, so it holds the name during the auction and creates the buyer's record. |
| Bidders | Any party. A bidder reads the `NameAuction` and the decentralized party's locked record as disclosed contracts from the node of any registrar. No registrar takes part in its claim. |
| Release and expiry | Any registrar, through the choices of `NamingRules`, which run with the authority of the decentralized party |
| Payees | The beneficiaries that each Active member of `NamingRules` sets in its `MemberState` at the release, weighted by the member's `payoutWeight` |

### Flow

1. **Release.** After the name's `expiresAt`, a registrar exercises `NamingRules_Release`. In one transaction it takes the name back and locks the decentralized party's record until `biddingClosesAt`, with `NameRecord_LockForAuction`. It reads the `MemberState` of every Active member and creates the `NameAuction` with the payees and their weights. The reserve price is the registry's minimum price.
2. **Claim.** A bidder exercises `NameAuction_Claim` before `biddingClosesAt`, with its Canton Coin holdings and the context of the transfer to each payee. The price is the clock price at that time: it starts at the floor fee plus a premium and falls one step per tick to the floor fee. The claim archives the auction and runs one `TransferFactory_Transfer` from the bidder to each payee. Each payee's share is its weight over the sum of the weights, and the last transfer takes the remainder of the rounding. The claim then archives the decentralized party's record and creates the bidder's, which expires `registrationPeriod` after the claim.
3. **Expiry.** Without a claim, the lock of the record expires at `biddingClosesAt`, and a registrar can release the name again. Any registrar archives the old auction with `NamingRules_ExpireAuction`.

`NamingRules.releaseTerms` holds the auction terms: the payment instrument and its `TransferFactory` (see Design choices), the premium, the price clock, the bidding period and the registration period. A `GA_UpdateReleaseTerms` decision sets them. The bootstrap sets none, and `GA_UpdateReleaseTerms None` stops new releases.

### Design choices

- **The claim is the sale.** In a Dutch auction the first claim at the clock price wins, and nothing is compared at a closing. `NameAuction_Claim` consumes the auction, so a later claim fails. No bid contract holds the claim and no closer settles it, so no copy of the clock can differ from the auction's, and no closer can leave out a claim (decision 0053).
- **The bidder pays the payees directly.** The claim's transaction has the bidder's authority and the decentralized party's, so it needs no allocations. The decentralized party creates the buyer's record as the admin of the name, as a registration does in CIP #209. It takes part in no payment.
- **Each transfer must complete.** The sender of a pending transfer instruction can withdraw it. A pending transfer from the bidder would let the bidder keep the name and take the Canton Coin back. So a payee without a `TransferPreapproval` stops every claim until it creates one.
- **The payees are fixed at the release.** The parties entitled to the Canton Coin are the beneficiaries of the Active members when the auction is created. A member removed during the bidding window is still paid, and a member added is not. The bidder presents no `MemberState`.
- **The lock holds the name for the auction.** While the auction is open, the decentralized party's record is locked, and a release of the same name fails. A name nobody claims needs no action: the lock expires at `biddingClosesAt`.
- **The payment factory is fixed in the terms.** The claim exercises the `TransferFactory` with the authority of the decentralized party in scope. A factory that the bidder presented could be its own contract, whose choice would then run with that authority. So the release terms hold the contract id of Amulet's `ExternalPartyAmuletRules`, and the auction copies it. The bidder presents only the choice contexts, which name the current mining round and each payee's preapproval and cannot be stored.

### Prerequisites outside cap-auctions

- **Canton Coin payments** and the CC factory contexts, which the POC leaves out.
- **A `TransferPreapproval` for each payee.** Creating and renewing one costs Canton Coin.

### Fit with cap-auctions

- **What it uses.** `PriceClock` and the clock functions of `Cap.Auctions.Utils`: `dutchClockPrice`, `validDutchClock` and `validDutchClockDeadline`.
- **What it does not use.** No `AuctionInfo`, `TradeProposal`, `BidProposal`, `Bid`, allocation or settlement helper. The sale needs no allocations, because the bidder and the decentralized party both authorize the claim (decision 0053). The sealed and Dutch examples show the settlement of cap-auctions.

### Open questions

- ~~Is it a good design patter the DecParty receive CC and pay in the same tx ?~~ Answered on 10 December 2026: the decentralized party receives no Canton Coin. The bidder pays the payees.
- **A payee without a valid `TransferPreapproval`.** Every claim fails until the payee creates one. The alternative to compare: leave the payees without a preapproval out at the release. Daml cannot check that a preapproval exists, so the releaser would choose them.
- **No member with beneficiaries.** The release then fails.
- **The release of a name nobody claims.** Whether it is released again at once or after a waiting period.

## Layout

The app has one folder per concern: `names/` for the registry's business logic, `governance/` for the decisions of the registrars, and `auction/` for the sale of expired names. Each folder is a package. `demo/` and `e2e/` test all of them.

```
examples/dec-name-registry/
├── README.md
├── diagrams/
├── names/                         cap-example-name-registry-names
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/
│       ├── Registry.daml
│       └── NameRecord.daml
├── auction/                       cap-example-name-registry-auction
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/
│       └── NameAuction.daml
├── governance/                    cap-example-name-registry-governance
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/
│       ├── Rules.daml
│       └── Bootstrap.daml
├── demo/                          cap-example-name-registry-demo
│   ├── daml.yaml
│   └── daml/Cap/Examples/NameRegistry/Demo/
│       ├── Setup.daml
│       ├── Governance.daml
│       ├── Members.daml
│       ├── Registry.daml
│       └── Release.daml
└── e2e/                           cap-example-name-registry-e2e
    ├── daml.yaml
    └── daml/Cap/Examples/NameRegistry/E2E/
        ├── Network.daml
        └── Flows.daml
```

| Module | Package | Holds |
|---|---|---|
| `Registry` | names | `Fees` and `NameRegistry`, with `NameRegistry_Pause` and the choices that `GA_UpdateFees` and `GA_Unpause` exercise with the authority of the decentralized party. `NameRegistry_Pause` reads the rules contract to check that the actor is a registrar. The `Target` instance names the registry for `Voting_Close`. |
| `NameRecord` | names | `NameRecord`, a registered name, which implements the Token Standard V2 `Holding`. Each name is an instrument with the decentralized party as admin and the name as id, and a record holds amount 1.0. A record names its `NameRegistry` by `registryId`, whose authorities sign it, so `fetchChecked` with the registry's id accepts only records that the decentralized party signed for that registry. The decentralized party's record of a name is locked while the name's auction is open. |
| `NameAuction` | auction | `NameAuction`, the Dutch auction of one name, with its payees and the payment's `TransferFactory`. `NameAuction_Claim` buys the name at the clock price: it transfers the bidder's Canton Coin to the payees (`splitByWeight`) and gives the bidder the name, in one transaction. `NameAuction_Expire` archives an auction that nobody claimed. |
| `Rules` | governance | `NamingRules`, which implements `DecOperatorRules` and `Voting`, its request choice, and `NamingRules_Release` and `NamingRules_ExpireAuction`, which check the registrar. `NamingRules_Release` takes back an expired name and locks the decentralized party's record until bidding closes with `NameRecord_LockForAuction`, fixes the payees with `fetchActiveMemberStates` and `beneficiaryWeights` from `Cap.DecOperator.MemberState`, and creates the `NameAuction`. `NamingRules_ExpireAuction` exercises `NameAuction_Expire`. The request choice creates the `NamingVoteRecord`, archives it, and creates it again with `trackingCid` set to the first contract id. The close re-creates `NamingRules` from the rules view that `executeGovernanceAction` returns, and with the terms of a `GA_UpdateReleaseTerms` action. It also holds `GovernanceAction` and its `HasActionId` instance, with `validGovernanceAction`, which checks an action when a registrar requests it, and `executeGovernanceAction`, which executes it when the vote closes: a `GA_UpdateFees` or `GA_Unpause` action on `NameRegistry`, a `GA_DecOperator` action through `executeDecOperatorAction`, and a `GA_UpdateReleaseTerms` action on `NamingRules`. `ReleaseTerms` and `validReleaseTerms` are here, and so is `NamingVoteRecord`, which implements `VoteRecord`. Each decision has one record. |
| `Bootstrap` | governance | `NamingBootstrap`. Its choice exercises `DecOperatorBootstrap_Complete` and creates `NamingRules`, without release terms, and `NameRegistry` from the result, in one transaction with the authority of the decentralized party. |
| `Demo.Setup` | demo | Parties, the bootstrap, and the script steps that request, cast and close |
| `Demo.Governance` | demo | Accepted, rejected, pending and expired decisions, and the checks on a cast |
| `Demo.Members` | demo | `DOA_AddMember` with a `MembershipRequest`, activation, `DOA_RemoveMember` and `DOA_SetConfig` |
| `Demo.Registry` | demo | `GA_UpdateFees` and `GA_Unpause` |
| `Demo.Release` | demo | A release and a claim that pays the three registrars; an auction without a claim, whose name cannot be released again before `biddingClosesAt` and is released again after it; the checks on the registrar, the name's `expiresAt`, the `MemberState` of every member and a second claim; a registrar without a `TransferPreapproval`, which makes the claim fail; and `GA_UpdateReleaseTerms`, which rejects invalid terms and with `None` stops new releases |
| `E2E.Network` | e2e | Parties, the bootstrap, and the off-ledger components of decision 0038: the DecOperator service of each registrar (`Cap.DecOperator.Service`), the app backend with the close context of `NamingRules` (`Cap.Governance.Automation`), the registrars' clients, and the founders' topology at the bootstrap |
| `E2E.Flows` | e2e | The same decisions, run through the services: the backend closes and executes, the reconcilers change the topology of the decentralized party (`Cap.DecOperator.Topology`), and member automation activates members and executes pending effects. No flow exercises these choices directly. |
