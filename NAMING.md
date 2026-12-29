<!-- SPDX-License-Identifier: Apache-2.0 -->

# Naming

Naming conventions for the Daml packages in this repository. The rules on how
to write the code are in [`DAML_STYLE.md`](DAML_STYLE.md).

## Packages

- End a package name with its kind: `-v1` for a frozen package of interfaces
  or their types, `-utils` for a utility package without templates,
  `-templates` for an upgradable package with templates, and the helpers that
  only those templates or their clients need,
  `-testing` for a Daml Script package that models off-ledger actors, such
  as a wallet, an app backend or a service, and
  `-test-templates` for a package of templates that only tests use, which
  does not depend on `daml-script`.
- Start the name of a template in a `-test-templates` package with `Test`,
  and put its module under `Cap.<Area>.Testing.Templates`.
- Name a package's directory after the part of its name between the topic
  and the suffix: `rules/` holds `dec-operator-rules-v1`.

## General

- Use `listXXX`, `acceptXXX`, `rejectXXX`, `withdrawXXX` for managing
  proposals and requests.
- Use only the term `amount`, never `quantity` or `number`.
- Use `sender`/`receiver`, never `payer`/`payee`.
- Name an allocation by what it authorizes with the nouns "send" and
  "receipt", the Token Standard's words ("authorize both send and receipt",
  `SettlementFactory_SettleBatch`): a receipt authorizes receiver sides
  only. `mkOpenReceiptAllocationSpecification`,
  `mkPrincipalSendAndReceiptAllocationSpecifications`,
  `mkPrincipalSendAllocationSpecification`, `bidderReceiptAllocationCid`,
  `takerReceiptCid`. Use "receive", "receiving" and "receiver" for what a
  party gets, the account it gets it into and the Token Standard's side:
  `principalReceives`, `receivingAccount`, `ReceiverSide`.
- Name a transfer leg of an exchange after the party that sends it, with
  "Sending": `mkMakerSendingTransferLeg`, `mkTakerSendingTransferLeg`. Name the batch that settles only that transfer
  leg the same way: `mkMakerSendingTransferLegBatch`. Do not write
  `mkMakerTransferLeg`, which does not say whether the maker sends or
  receives. In prose, "the maker's transfer leg" is the one the maker sends.
- Name an allocation that states no transfer leg sides and has iterated
  settlement enabled "open", and one that states its sides and settles
  once "exact": `mkOpenAllocationSpecification`,
  `mkExactAllocationSpecification`. The Token Standard has no name for
  either.
- Name flags `enableXXX`, never `disableXXX`.
- Name the library's own identifiers `XXXId`, never `XXXKey`. Use "key"
  only for Daml contract keys, map keys, Splice context and metadata keys,
  and cryptographic keys. Every package compiles to Daml-LF 2.3, which has
  contract keys, so a name with "Key" could mean either. The fields
  `AuthenticId.name`, `VotingView.idName` and `VotingRightsView.idName`
  hold the name part of an id.

## Parties

- In Daml Script code only (tests, demos, end-to-end flows, automation and
  the DecOperator service, which are the code that imports `Daml.Script`), end
  the name of a variable, field or argument that holds parties in `P`: one
  `Party` (`closerP`), or a collection such as `[Party]`, `Set Party` or
  `Map Text Party` (`votersP`). The suffix marks the parties that a script
  allocates and submits as.
- In code that is not Daml Script (templates, interfaces, choices and their
  fields, such as `bidder`, `invited` and `actors`), do not use the suffix.
- Name the decentralized party `decOperator`, without the suffix.
- In cap-exchange and cap-auctions, write the type of a party that is an
  instrument admin as `Admin` (`Cap.Exchange.ExchangeV1`), not `Party`. For
  example, `TransferLegBatches` is `Map Admin [TransferLeg]`. `Admin` is a
  type synonym, so it documents the role and does not stop a principal or a
  bidder being passed where an admin is expected.

## Interfaces, templates and choices

- Name an interface with a PascalCase noun.
- Name its view type `<Interface>View`.
- Name the choices of an interface or a template `<Interface>_<Verb>` or
  `<Template>_<Verb>`.
- Name the record a choice returns `<Choice>Result`, such as
  `SealedBid_WithdrawResult` for `SealedBid_Withdraw`. Choices of test templates and
  choices that only fetch, such as `VotingRights_PublicFetch`, are exempt.
- Name the implementation method behind a choice `<interface>_<verb>Impl`, with
  the interface name in camelCase.

## Rights

- Name the type of the rights of an interface `<Interface>Right`.
- Name its constructors `<Initials>_<Verb>`, where the initials abbreviate the
  type name (`BidRight` gives `BR_`), and the verb is the verb of the choice
  the constructor entitles (`BR_Close` for `Bid_Close`).
- Name the constructor for implementation-specific rights
  `<Initials>_Custom with id : Text`.
- Name the field holding the entitlements
  `rights : Map <Interface>Right [[Party]]`. Check it with
  `validateActorsForRights` (`Cap.Core.Authorization`).
- The Token Standard names the same pattern `<Interface>Action` and
  `availableActions` (`TransferInstructionV2`, `AllocationInstructionV2`,
  `AllocationRequestV2`). Concordia uses "right" because "action" names what a
  governance decision executes (`ExternalAction`, `ActionId`).

## Choice arguments

- Name the controller of a choice that requires entitlement `actors : [Party]`.
- Name the controller of a choice any single party may exercise
  `actor : Party`.
- Name the argument carrying context from the caller `extraArgs : ExtraArgs`.

## Fields

- Name the set of parties that sign a contract or an `AuthenticId`
  `authorities : Set Party`.
- Name the metadata field on views and results `meta : Metadata`.
- End a field holding a contract id in `Cid`, and a collection of contract ids
  in `Cids`. Name a field `cid` only when the record has no other contract id.
- End a field holding a point in time in `At`.
- Name a field holding one end of a window `<verb>After` or `<verb>Before`.
- Use a plural name for collection fields.
- Name a `Map` keyed by party for its values, not its keys:
  `TransferLegBatches` and `transferLegBatches` hold one batch per admin.
- In Protobuf messages, end fields that store contract ids in `contract_id`
  and fields that store party ids in `party_id`.

## Checks

A check is a function that returns `Unmet`, the list of conditions that are
not met.

- Name a check for the condition that holds when it passes:

  | Name | Use it when | Examples |
  |---|---|---|
  | `valid<Thing>` | The check covers the thing itself | `validQuotes`, `validMembers` |
  | `validate<Thing><Condition>` | `valid<Thing>` would not say which condition is checked | `validateReasonWithinLength` |
  | `validateIs<Condition>` | The subject is in a group, a state or a range | `validateIsMember`, `validateIsWithinBounds` |
  | `validateAre<Condition>` | The same, for a list or the values of a map | `validateAreDistinct`, `validateAreDistinctNodes` |

- Do not name a check `valid<Condition>`: `validMember` reads as "a valid
  member", not as "the identity is a member".
- Name a function that returns a `Bool` for a condition `is<Condition>`.
  `isCurrentAdmission` returns a `Bool`, and `validateIsMember` returns the unmet
  conditions.
- Name a type of check `<Thing>Check`, for what it checks.
- Put what a helper takes right after its verb:
  - for a value of the interface types, the value (`validQuotes`,
    `clearQuotes`);
  - for a contract or view of an interface, the interface
    (`validBidAccounts`, `fetchBids`);
  - for the input of an auction format, the format and the thing
    (`validSealedBid`, `validDutchAuctionProposal`, `validDutchBid`).
- Word each unmet condition as what is wrong: "the vote timeout 0s is not
  positive", not "the vote timeout 0s is positive". Name the values involved,
  and every party or identity in a conflict: "the participant node p of
  \"bank\" is also used by \"alice\"".

## Update helpers

- Name a helper that acts in `Update` after its action (`fetchBids`,
  `payBid`).
- Name a function that aborts when a single condition fails
  `require<Condition>` (`requireBiddingOpen`).
- Name a function that does something and aborts when a condition fails for
  both: `<action><Thing>Matching<Condition>` or
  `<action><Thing>Without<Condition>` (`fetchTargetMatchingSnapshot`). Do not
  use a `Checked` suffix, which does not name the condition. `fetchChecked`
  and `fetchCheckedAny` are the exception: `fetchChecked` keeps its name from
  Splice.
- Put `Now` in the name of a helper that calls `getTime` when its caller would
  not expect it. `getTime` limits the time between preparing and submitting
  the transaction. A helper that calls a registry takes `requestedAt` from the
  context instead.
- When helpers differ in the actors of a call, name the actors with
  `As<Actors>`: `sendTransferLegAsSenderAndExpectCompleted` and
  `sendTransferLegAsSenderAndReceiverAndExpectCompleted`.
- Name a choice argument that holds the context of one call for that call
  (`takerTransferContext`). Name the function that looks up a context in a
  `Map`, and aborts if there is none, `expect<Context>For<Key>`
  (`expectSettleBatchContextForAdmin`).

## Status of a registry call

A call to a registry can return a status, such as a transfer that completes or
stays pending.

- Name the call without a status when it returns the registry's result as it
  is (`transferAs`).
- Name the function that aborts unless the result has a status
  `expect<Thing><Status>` (`expectTransferCompleted`).
- Name the function that makes the call and then expects the status
  `<action>AndExpect<Status>`
  (`sendTransferLegAsSenderAndExpectCompleted`).
- Name the check on a status that a caller can require or ignore
  `validate<Thing>Is<Status>` (`validateAllocationIsCancelled`).

## Tests

- Start the name of a test with `test_`, and separate its parts with
  underscores. Write each part in camelCase:

  | Name | Use it for | Examples |
  |---|---|---|
  | `test_<function>_<case>` | One case of a function | `test_clearQuotes_distinctTransferLegIds`, `test_dutchClockPrice_reverse` |
  | `test_<function>` | A function that one test covers | `test_expectSameOwner` |
  | `test_<behavior>` | A flow or a choice | `test_closeAfterBiddingCloses` |

- Write the name of the function as it is in the code, so that a search for
  the function finds its tests.
- Do not use the prefix for a script that is not a test, such as a demo or a
  setup helper.

## Filters and fetches

- Name a contract filter `ignore<What it ignores>`.
- Name a function that fetches contracts `fetch<Thing>`.
- Name a Daml Script helper that returns contracts from the ledger
  `find<Thing>`, and one that returns values read from the ledger
  `get<Thing>`. End the name in `ByInterface` when the helper queries by
  interface (`findRulesByInterface`, `getMemberStatusByInterface`).
  `<thing>Of` reads a value without a query.
- Name a Daml Script helper `query<Thing>sByContractIds` when its caller
  passes the contract ids, after Daml Script's `queryInterfaceContractId`
  (`queryAllocationsByContractIds`). `find<Thing>` is for a helper that
  searches the ledger. The name has no `ByInterface`, because the type of the
  contract ids shows the interface.
- End the name of a Daml Script helper that models an off-ledger component
  and queries the ledger in `ByInterface` when it queries by interface
  (`queryInterface`, `queryInterfaceContractId`), and in `ByAppTemplate`
  when it queries an app's template (`query @T`). The suffix shows which
  component can run the query: only the app backend has the app's
  templates, and the DecOperator service depends on no app. Examples:
  `findRulesByInterface`, `findPendingEffectsByInterface`.

## Backend helpers

These rules apply to a Daml Script helper that models what a wallet or an app
backend does before a party submits a choice. None of them submits that choice.
A `prepare…` helper can have the wallet of the party allocate first, which is a
transaction of its own (`prepareSealedAuctionAccept`).

- Name it `request<Context>` when it asks the registries for the contexts of
  what the caller passes: transfer legs, allocations, holdings or exchanges.
  It returns them in a `WithDisclosures` (`requestTransferContext`,
  `requestPerAdminSettleBatchContexts`, `requestSettleExchangesContexts`).
- Name it `prepare<Action>` when it works out itself what the action needs,
  for example by finding allocations or picking the winners, and then requests
  the contexts (`prepareSettleByAllocation`, `prepareSealedClose`). It returns
  the choice argument and the disclosures, or only the choice argument if the
  choice needs no disclosure (`prepareSealedAuctionAccept`).
- Name it `request<Context>` too when one actor asks the backend of another for
  a context, even if that backend finds part of what the context needs
  (`requestDutchLotSettleBatchContext`). The helper runs as the actor that
  answers.
- Give a helper that takes the accounts of the submitting party no party
  argument. It reads as the owner of the accounts
  (`prepareSealedAuctionAccept`, `prepareDutchBid`). A helper that takes only a
  contract id needs the party that reads the contract
  (`prepareSettleByAllocation`). So does one whose reader does not own the
  accounts, such as an operator (`requestDutchLotSettleBatchContext`).
- Use "context" only for what a registry returns for one call, such as a
  `TransferContext` or a `SettleBatchContext`. Do not define a type
  `<Action>Contexts` for the contexts of a choice: the choice argument holds
  them.

## Ledger command helpers

- End the name of a Daml Script helper that only wraps one ledger command in
  `Cmd`, whether it returns the command (`closeDecisionCmd`) or submits it
  (`createTargetCmd`). A helper that submits an `xxxCmd` helper keeps a plain
  name.

## Optional results

- End the name of a pure function that may have no result in `Optional`.
- Do not add the suffix to a lookup, named `lookup<Thing>`, or to a
  conversion, named `from<Representation>` or `decode<Thing>`.
- Name a function that returns the value or fails `expect<Thing>`.

## Conversions

- Name a type-class conversion between any type and a generic representation
  `to<Representation>` / `from<Representation>`, for the representation.
- Name the two sides of an agreed format for one kind of value
  `encode<Thing>` / `decode<Thing>`, for the value.
- Name a function argument that takes a decoder `decode<Thing>`.

## Reading and building values

- Name a pure function `<thing>Of` when it takes one argument and the result
  is a fact about it: a field, a selection of fields or a value derived from
  them. The name reads as "the `<thing>` of this `<argument>`".
- Name a function `mk<Thing>` when it combines several arguments, or adds
  values that the argument does not hold, such as constants, defaults or an
  empty `meta`: `mkMakerSendingTransferLeg exchangeId exchange`,
  `mkAccounts party`. Use it for test fixtures as well (`mkTestBid`), and
  for a Daml Script helper that reads inputs from the ledger to build the
  value.
- To choose, ask whether the argument alone decides the result. If it does,
  use `Of`. If the function adds anything, use `mk`.
- Name a builder for the value, not for where it comes from:
  `mkPrincipalSendAndReceiptAllocationSpecifications terms schedule accounts`, not
  `principalAllocationSpecificationsFromTerms`.
