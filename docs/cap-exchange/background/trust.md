<!-- SPDX-License-Identifier: Apache-2.0 -->

# Trust in token registries

What a token registry checks when tokens move, and how a participant decides which registry code it runs

A **registry** is the app that administers a token. It gives other apps a **factory**, a contract with the choices that move the token. The **admin** is the party that represents the registry. [Settlement in the Token Standard](settlement.md) describes allocations, transfers and batches.

## What a registry checks

The Token Standard V2 states what every registry must check:

| When | The registry must check |
|---|---|
| A batch settles (`SettlementFactory_SettleBatch`) | Each allocation is for this settlement. Together, the allocations authorize the sending and the receipt of every transfer leg, and nothing else |
| An allocation settles | Its settlement deadline, if it has one, has not passed |
| A transfer starts (`TransferFactory_Transfer`) | The factory has the same admin as the instrument. The sender owns the holdings, and they are of that instrument. `executeBefore` has not passed |
| An allocation is created (`AllocationFactory_Allocate`) | The factory has the same admin as the allocation |
| Any of these choices | The parties that act are allowed to |

If a check fails, the whole transaction aborts and nothing moves.

Splice has a default implementation of the batch, which Canton Coin uses. It also rejects:

- an allocation of another admin,
- a transfer leg side that two allocations of the same account authorize, such as when an allocation is passed twice,
- an amount that is not positive.

The Token Standard does not require amounts to be positive. It limits settlement ids and transfer leg ids to 255 characters, but not every registry checks this.

## Which registry code runs

The party that submits a transaction chooses the factory. A choice has no reliable way to check whose factory it received:

- **It cannot fetch the factory.** A fetch needs the authority of a stakeholder of the contract. The factory of Canton Coin has one signatory, the admin, and no observer.
- **It can ask the factory for its admin**, with a choice such as `TransferFactory_PublicFetch`. The answer comes from the code of the factory, so it is only as reliable as that code.

The checks in the table above are also part of the code of the factory. A factory with wrong code could skip them, and it runs with the authority of the parties that act.

**Package vetting** prevents this. A participant node declares the packages that it agrees to run ([Package vetting](https://docs.canton.network/overview/reference/topology#package-vetting)). Every participant that is informed about a transaction must have vetted the packages that it uses, or the transaction is rejected. A party that signs a contract is informed about each choice on that contract and everything the choice does. So a factory runs under that choice only if the participant of the signatory has vetted its package.

Vetting is per package, not per admin. It does not stop someone from running their own registry with a package that everyone has vetted.

## Accounts

An **account** has an owner, and can have a **provider**, such as a custodian. An account without an owner is a special account of the admin, for example the source of a mint.

A registry decides what a provider must approve. If the provider must approve a movement and has not done so, the registry leaves the allocation or the transfer pending.
