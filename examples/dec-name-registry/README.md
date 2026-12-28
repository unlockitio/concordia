<!-- SPDX-License-Identifier: Apache-2.0 -->

# Name registry on dec-operator
A registry of names that a decentralized party operates for its registrars. The registrars govern the registry by vote, and expired names are sold in a Dutch auction. The design is inspired by the `.canton` naming proposal, [canton-foundation/cips#209](https://github.com/canton-foundation/cips/pull/209).

The POC builds what the diagram under [What this POC builds](#what-this-poc-builds) shows. A one-time bootstrap is followed by decisions that registrars request, vote on and close through `NamingRules`, and by auctions of expired names. The decentralized party signs every contract.

## Architecture

### What this POC builds

The POC builds the governance flow, a one-time bootstrap and then decisions from the vote request to execution, and the [auction of expired names](#auctioning-expired-names). 

![The contracts of the POC: governance, and names and auctions, with the choices that act on each](diagrams/architecture.svg)

0. **Bootstrap.** The founding registrars sign `DecOperatorBootstrap`. Completing it creates their `MemberState` contracts, `NamingRules` and `NameRegistry`.
1. **Request.** A registrar requests a decision on one `GovernanceAction`. `NamingRules` creates the `NamingVoteRecord`.
2. **Cast.** Each registrar votes through `Voting_CastVote`, which re-creates the vote record.
3. **Close.** Any registrar exercises `Voting_Close`. It counts the votes of the Active members and fails while the result is pending. With 3 Active members, 2 yes votes (⌈2/3 × 3⌉) accept the action.
4. **Execute.** The accepted action runs in the same transaction, with the authority of the decentralized party.
5. **Activate.** After `DOA_AddMember`, an Active member activates the new member through `DecOperatorRules_ActivateMember`.
6. **Release.** A registrar releases an expired name with `NamingRules_Release`, which locks its `NameRecord` and creates a `NameAuction`.
7. **Claim.** A bidder exercises `NameAuction_Claim`. In one transaction it pays each payee through Amulet's `TransferFactory`, archives the locked record and creates the bidder's `NameRecord`.

**Off the ledger.** After a membership change, the DecOperator service of each member updates the hosts and namespace owners of the decentralized party to match `NamingRules`.

## Scope

- **Bootstrap:** three registrars set up the operator through `DecOperatorBootstrap`.
- **Contracts:** `NamingRules` implements `DecOperatorRules` and `Voting`. `NamingVoteRecord` implements `VoteRecord`, and the decentralized party is its only signatory. `NameRegistry` holds the fees and the pause flag. Any registrar pauses it, and only a `GA_Unpause` decision unpauses it.
- **Members:** a new member is added by vote, then an Active member activates it.
- **Decision ids:** `DecisionInfo.trackingCid` names each decision, and `id` is empty.
- **Visibility:** a registrar submits as its acting party and reads as the decentralized party, which its participant node hosts. `NamingVoteRecord` and `NameRegistry` have no observers.
- **Actions:** `GA_UpdateFees`, `GA_Unpause`, `GA_UpdateReleaseTerms`, and `GA_DecOperator`, which holds a member action of dec-operator. The demos use the member actions `DOA_AddMember`, `DOA_RemoveMember` and `DOA_SetConfig`.
- **Left out:** name registration, transfers of names, action confirmations and the credential interfaces.
- **No external actions.** Records store `GovernanceAction` values. `ExternalAction` and `fetchExternalAction` are not used.
- **Only `ET_Atomic`.** `ET_Timelocked` would need the app to have its own `Timelock` template, so no record uses it.
- **No action input.** Each decision is a yes/no vote on one action, so `actionInput` is `None`.

## Auctioning expired names


When a name expires, the decentralized party sells it in a Dutch auction. Every user has the same access to the name, and the price it reaches goes to all registrars. This is the auction flow of milestone 5, with payment through the Token Standard, in the same app as the governance flow.

Any registrar releases an expired name into a Dutch auction that the decentralized party runs. The price falls from the floor fee plus a premium to the floor fee. The first bidder to claim at the clock price buys the name. In the claim's transaction, the bidder pays the registrars in Canton Coin with the Token Standard `TransferFactory`, and the decentralized party gives the bidder the name. The decentralized party holds no Canton Coin at any point.

![The auction of an expired name: release, claim and expiry, with the steps that run in one transaction](diagrams/auction.svg)

Each blue frame is one transaction: if a step in it fails, none of its steps take effect. The release locks the record and creates the auction together. The claim consumes the auction, pays each payee and gives the bidder the name together, so a transfer that does not complete aborts the whole claim. The bidder never holds the name without paying, and no payee receives Canton Coin unless the bidder gets the name.

### Roles

| Role | Party |
|---|---|
| Seller | The decentralized party. It is the admin of the name instrument, so it holds the name during the auction and creates the buyer's record. |
| Bidders | Any party. A bidder reads the `NameAuction` and the decentralized party's locked record as disclosed contracts from the node of any registrar. No registrar takes part in its claim. |
| Release and expiry | Any registrar, through the choices of `NamingRules`, which run with the authority of the decentralized party |
| Payees | The beneficiaries that each Active member of `NamingRules` sets in its `MemberState` at the release, weighted by the member's `payoutWeight` |

### Flow

1. **Release.** After the name's `expiresAt`, a registrar exercises `NamingRules_Release`. In one transaction it takes the name back and locks the decentralized party's record until `biddingClosesAt`, with `NameRecord_LockForAuction`. It reads the `MemberState` of every Active member and creates the `NameAuction` with the payees and their weights. The reserve price is the registry's minimum price.
2. **Claim.** A bidder exercises `NameAuction_Claim` before `biddingClosesAt`, with its Canton Coin holdings and, for each payee, the `TransferFactory` and the context of the transfer, as Amulet's registry returns them. The price is the clock price at that time: it starts at the floor fee plus a premium and falls one step per tick to the floor fee. The claim archives the auction and runs one `TransferFactory_Transfer` from the bidder to each payee. Each payee's share is its weight over the sum of the weights, and the last transfer takes the remainder of the rounding. The claim then archives the decentralized party's record and creates the bidder's, which expires `registrationPeriod` after the claim.
3. **Expiry.** Without a claim, the lock of the record expires at `biddingClosesAt`, and a registrar can release the name again. Any registrar archives the old auction with `NamingRules_ExpireAuction`.

`NamingRules.releaseTerms` holds the auction terms: the payment instrument, the premium, the price clock, the bidding period and the registration period. A `GA_UpdateReleaseTerms` decision sets them. The bootstrap sets none, and `GA_UpdateReleaseTerms None` stops new releases.

### Design choices

- **The claim is the sale.** In a Dutch auction the first claim at the clock price wins and thus bidders need not to allocate the sending side. `NameAuction_Claim` consumes the auction, so a later claim fails. 
- **The bidder pays the payees directly.** The decentralized party creates the buyer's record as the admin of the name. It takes part in no payment.
- **Each transfer must complete.** The sender of a pending transfer instruction can withdraw it. A pending transfer from the bidder would let the bidder keep the name and take the Canton Coin back. So a payee without a `TransferPreapproval` stops every claim until it creates one.
- **The payees are fixed at the release.** The parties entitled to the Canton Coin are the beneficiaries of the Active members when the auction is created. A member removed during the bidding window is still paid, and a member added is not. The bidder presents no `MemberState`.
- **The lock holds the name for the auction.** While the auction is open, the decentralized party's record is locked, and a release of the same name fails. A name nobody claims needs no action: the lock expires at `biddingClosesAt`.
- **The bidder presents the payment factory.** The bidder presents the `TransferFactory` and the context of each transfer. It gets both from the registry off the ledger, as a Token Standard wallet does. The terms fix the payment instrument and no contract id. This avoids a vote to replace `ExternalPartyAmuletRules`.
An admin that uses a different factory for each receiver can be the payment. The claim gives the bidder the name when each transfer returns `TransferInstructionResult_Completed`, so the claim relies on the factory's code. The Daml of the claim cannot check that code. The correctness thus relies on the registrars' package vetting. 





## End-to-end flows

`E2E/Flows.daml` runs each flow through the off-ledger components of `E2E.Network`. The registrars' clients request decisions and cast votes, the app backend closes decisions with `runClosings`, and the DecOperator service of each registrar reconciles the topology and runs member automation. No flow exercises a closing, an activation or a pending effect directly.

In the diagrams, each blue frame is one transaction. Each red frame is a transaction that the ledger rejects, so none of its steps take effect. Purple frames are topology transactions through the Admin API, and grey frames are off the ledger. A grey frame holds the queries that a component runs before it submits, and the frame of the transaction that it then submits. Only the inner frame is atomic.

### Bootstrap

Every flow starts with `startNetwork`. The founders' nodes first host the decentralized party and own its namespace, through topology transactions. Registrar a proposes `DecOperatorBootstrap`, and b and c sign it, one transaction each. One transaction, submitted as the decentralized party, then exercises `NamingBootstrap_Complete`. It archives the bootstrap, creates a `MemberState` for each founder, and creates `NameRegistry` and `NamingRules`. If a founder has not signed, the whole transaction aborts.

![Bootstrap: the founders' topology, the proposal and signatures, and the transaction that creates the rules](diagrams/e2e-bootstrap.svg)

### updateFees

One yes vote of three leaves the outcome Pending, so the backend's closing aborts. After the second vote, one transaction archives the vote record, accepts the decision and re-creates `NameRegistry` with the new fees.

![updateFees: request, two casts, a closing that aborts as Pending and a closing that sets the fees](diagrams/e2e-update-fees.svg)

### expireAtVoteBefore

The decision stays Pending until `voteBefore`. After it, a cast aborts, and the next closing closes the decision as expired without running the action.

![expireAtVoteBefore: a Pending closing, a cast after voteBefore that aborts, and a closing as expired](diagrams/e2e-expire-at-vote-before.svg)

### defaultContextCannotUpdateFees

The library's default close context presents no targets, because `NamingVoteRecord` names none. The closing archives the vote record and accepts the decision, but `GA_UpdateFees` finds no `NameRegistry` and aborts. The ledger rejects the whole transaction, so the vote record stays active. With the app's close context, the same decision closes.

![defaultContextCannotUpdateFees: a closing that the ledger rejects, then the same closing with the app's context](diagrams/e2e-default-context.svg)

### admitAndActivate

d applies, and the registrars admit it by vote. One transaction archives the `MembershipRequest`, creates d's `MemberState` and re-creates `NamingRules` with d Admitted. The reconcilers nominate d's node, and d's service onboards it. Member automation activates d once its node confirms and its namespace is an owner. With four members, two yes votes no longer accept a decision.

![admitAndActivate: admission by vote, topology onboarding, activation, and votes with four members](diagrams/e2e-admit-and-activate.svg)

### removeMember

One transaction re-creates `NamingRules` without c and creates a pending effect on c's `MemberState`. One signature leaves the topology change as a proposal, and the second applies it. a's member automation then executes the pending effect, which archives c's `MemberState`.

![removeMember: removal by vote, the topology change and the pending effect](diagrams/e2e-remove-member.svg)

### releaseAndClaim

The registrars set their beneficiaries and create transfer preapprovals, and a decision sets the release terms. Registrar a releases `expired.names`, and two hours later the bidder claims it at 80 CC. One transaction pays each registrar a third and gives the bidder the name. [Auctioning expired names](#auctioning-expired-names) describes the general flow.

![releaseAndClaim: setup, the release terms, the release and the claim with Amulet](diagrams/e2e-release-and-claim.svg)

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
| `Registry` | names | `NameRegistry` and `Fees`. The choices `NameRegistry_Pause`, `NameRegistry_Unpause` and `NameRegistry_SetFees`. |
| `NameRecord` | names | `NameRecord`, a registered name. It implements the Token Standard V2 `Holding`. `NameRecord_LockForAuction`. |
| `NameAuction` | auction | `NameAuction`, the Dutch auction of one name. `NameAuction_Claim` pays the payees and transfers the name. `NameAuction_Expire` archives an unclaimed auction. |
| `Rules` | governance | `NamingRules`, which implements `DecOperatorRules` and `Voting`. `NamingRules_RequestDecision`, `NamingRules_Release` and `NamingRules_ExpireAuction`. `GovernanceAction`, `ReleaseTerms` and `NamingVoteRecord`. |
| `Bootstrap` | governance | `NamingBootstrap`, which creates `NamingRules` and `NameRegistry`. |
| `Demo.Setup` | demo | Parties, bootstrap and the shared script steps. |
| `Demo.Governance` | demo | Request, cast and close of decisions. |
| `Demo.Members` | demo | Adding, activating and removing members. |
| `Demo.Registry` | demo | Fees, pause and unpause by vote. |
| `Demo.Release` | demo | Release, claim and expiry of name auctions, and `GA_UpdateReleaseTerms`. |
| `E2E.Network` | e2e | Parties, bootstrap and the off-ledger services. |
| `E2E.Flows` | e2e | The same decisions and `releaseAndClaim`, run through the services. |
