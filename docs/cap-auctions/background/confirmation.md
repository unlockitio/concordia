<!-- SPDX-License-Identifier: Apache-2.0 -->

# Who confirms and who sees a transaction

Which parties can stop a Canton transaction, and what they see before it commits

In an auction, a party called the principal sells 10 bonds. Alice bids 60 USD and Bob bids 70 USD. The authorities, which run the auction, submit one transaction. It reads both bids, gives the bonds to Bob and pays the principal. Whether the principal, Alice or Bob can stop this transaction, and what each one learns from it, depends on the contracts that they signed.

## Every signatory must confirm

A **participant node** (participant) stores the contracts of the parties that it hosts and acts for them on the ledger. A transaction commits only if the participants of these parties confirm it:

- the signatories of every contract that the transaction creates or uses, also one that it only reads
- the parties that exercise its choices

If one of them rejects the transaction or does not answer in time, the whole transaction fails ([Confirmation policies](https://docs.canton.network/overview/reference/smart-contract-consensus#confirmation-policies)).

A signatory therefore matters even if nothing of its own changes. If Alice signed her bid, her participant must confirm the transaction, although she lost. A contract observer that does not exercise a choice does not have to confirm.

A party can stop a transaction in two ways:

- **Its participant is offline.** The transaction times out. The error lists the parties that did not answer, in `unresponsiveParties` ([Unresponsive counterparty](https://docs.canton.network/global-synchronizer/troubleshooting-guide/transaction-failures#unresponsive-counterparty)).
- **It refuses.** The operator of a participant can keep it from confirming. For the other parties, this can look the same as an outage.

## A party sees its part before it confirms

A participant checks a transaction before it confirms it, so it first receives the parts that its parties are entitled to see. A party can read the outcome and then refuse it.

What a party sees depends on its role in each step:

| Step | Who is informed |
| --- | --- |
| A contract is created or archived | Its signatories and observers |
| A contract is read (fetched) | Its signatories, and the parties that exercise the choice that reads it |
| A consuming choice, which archives its contract | The signatories and observers of the contract, and the parties that exercise the choice |
| A nonconsuming choice, which keeps its contract | The signatories of the contract, and the parties that exercise the choice. Its observers are not informed |

A choice can also name observers of its own, which are informed too.

**A party that is informed of a choice sees everything that the choice does**, including the contracts of other parties ([Privacy](https://docs.canton.network/overview/reference/ledger-model/privacy)). If the principal signed the contract whose choice does all of this, it sees both bids. Bob sees his own bid and the bonds that he receives. He does not see the bid of Alice, because he is not informed of the step that reads it.

## Parties hosted on several participants

A party can be hosted on several participants, with a **confirmation threshold**: the number of them that must confirm. With three participants and a threshold of two, one can be offline and the party still confirms.

A lower threshold makes the party easier to reach, but fewer participants are then enough to approve a transaction for it. A party that is hosted on participants of other operators trusts them with that approval ([Multi-hosted parties and thresholds](https://docs.canton.network/overview/reference/smart-contract-consensus#multi-hosted-parties-and-thresholds)).
