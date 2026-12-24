<!-- SPDX-License-Identifier: Apache-2.0 -->

# Naming

Naming conventions for the Daml packages in this repository.

## Packages

- End a package name with its kind: `-v1` for a frozen package of interfaces
  or their types, `-utils` for a utility package without templates,
  `-templates` for an upgradable package with templates and their helpers,
  `-automation` for Daml Script models of off-ledger automation,
  `-testing` for a Daml Script package with the test environment that other
  test packages depend on, and `-test-templates` for a package of templates
  that only tests use, which does not depend on `daml-script`.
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
  `makerReceiptCid`. Use "receive", "receiving" and "receiver" for what a
  party gets, the account it gets it into and the Token Standard's side:
  `principalReceives`, `receivingAccount`, `ReceiverSide`.
- Name a transfer leg of an exchange after the party that sends it, with
  "Sending": `mkMakerSendingTransferLeg`, `mkTakerSendingTransferLeg`,
  `takerSendingTransferLeg`. Name the batch that settles only that transfer
  leg the same way: `mkMakerSendingTransferLegBatch`. Do not write
  `mkMakerTransferLeg`, which does not say whether the maker sends or
  receives. In prose, "the maker's transfer leg" is the one the maker sends.
- Name an allocation that states no transfer leg sides and has iterated
  settlement enabled "open", and one that states its sides and settles
  once "exact": `mkOpenAllocationSpecification`,
  `mkExactAllocationSpecifications`. The Token Standard has no name for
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

## Interfaces and choices

- Name an interface with a PascalCase noun.
- Name its view type `<Interface>View`.
- Name its choices `<Interface>_<Verb>`.
- Name the record a choice returns `<Interface>_<Verb>Result`. Tests and
  `*_Fetch` choices are exempt.
- Name the implementation method behind a choice `<interface>_<verb>Impl`, with
  the interface name in camelCase.

## Rights

- Name the type of the rights of an interface `<Interface>Right`.
- Name its constructors `<Initials>_<Verb>`, where the initials abbreviate the
  type name (`BidRight` gives `BR_`), and the verb is the verb of the choice
  the constructor entitles (`BR_SetAllocations` for `Bid_SetAllocations`).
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

- Name a check, a function returning `Unmet`, for the condition that holds
  when it passes.
- Prefix a check `valid<Thing>` when it checks the thing itself
  (`validVotes`, `validConsumers`), and `validate<Thing><Condition>` when
  `valid` would read as describing the thing
  (`validateContractSignedByActingParties`, not
  `validContractSignedByActingParties`).
- Name a check `validateIs<Condition>` when it validates that its subject is
  something: in a group, in a state or in a range. It is the check that goes
  with `is<Condition>`: `isOpen` returns a `Bool`, and `validateIsOpen`
  returns the unmet conditions. Do not name it `valid<Condition>`, which reads
  as a valid kind of thing: `validMember` reads as "a valid member", not as
  "the identity is a member". Examples: `validateIsMember`,
  `validateIsPartyOfActiveMember`, `validateIsInUnitInterval`,
  `validateIsExpired`.
- When the subject is plural, such as a list or the values of a map, use
  `validateAre<Condition>`: `validateAreDistinct`,
  `validateAreDistinctNodes`.
- Put what a helper takes right after its verb, so that the name says how
  raw its input is:
  - a value of the interface types: the value (`validQuotes terms quotes`,
    `validateSentAllocation terms allocations`, `clearQuotes`);
  - a contract or view of an interface: the interface (`validBidQuotes terms
    bid`, `validAuctionProposalAccept view`, `clearBids`). Put these
    helpers in a module named after the interface (`Common.Bid`);
  - a format's input, composed from the helpers above: the format and the
    thing (`validSealedBid`, `validDutchAuctionProposal`, `validDutchBid`).
    These helpers live in the format's leaf module.

  Name a helper that acts in `Update` after its action, with no such noun
  (`fetchBids`, `payBid`, `settleAtClose`).
- Word each unmet condition as what is wrong, not as the condition that
  should hold: "the vote timeout 0s is not positive", not "the vote timeout
  0s is positive". Name the values involved, and every party or identity
  in a conflict: "the participant node p of \"bank\" is also used by
  \"alice\"".
- Name a type of check `<Thing>Check`, for what it checks.
- Name a function that aborts when a single condition fails
  `require<Condition>`.
- Name a function that returns a `Bool` for a condition `is<Condition>`.
- Name a function that does something and aborts when a condition fails for
  both: `<action><Thing>Matching<Condition>` or
  `<action><Thing>Without<Condition>`. Do not use a `Checked` suffix; 
- When a call to a registry returns a status, such as a transfer that
  completes or stays pending, keep the call free of any decision on that
  status: it returns the registry's result. Name the function that aborts
  unless the result has the status `expect<Thing><Status>`
  (`expectTransferCompleted`, `expectAllocationCompleted`), and the
  function that makes the call and then expects the status
  `<action>AndExpect<Status>`
  (`sendTransferLegNowAsSenderAndExpectCompleted`). An app that handles
  the other statuses, for example by keeping a pending transfer in a
  contract, uses the call without the expectation (`transferNowAs`). When a
  format may
  rather ignore the status than abort, write a check instead
  (`validateAllocationIsCancelled`), which the format requires or ignores.
- When a helper calls `getTime`, which limits the time between preparing and
  submitting the transaction, and its caller would not expect it, put `Now`
  in its name. When helpers differ in the actors of a call, name the actors
  with `As<Actors>`: `sendTransferLegNowAsSenderAndExpectCompleted` and
  `sendTransferLegNowAsSenderAndReceiverAndExpectCompleted`.
- Prefer a choice argument per context (`takerTransferContext`) to a
  collection of contexts. When a choice does receive several, take a `Map` by
  the key, such as `Map Admin SettleBatchContext`. Name the function that
  looks one up, and aborts if there is none, `expect<Context>For<Key>`
  (`expectSettleBatchContextForAdmin`), and pass the helpers that use it that
  one context.

## Filters and fetches

- Name a contract filter `ignore<What it ignores>`.
- Name a function that fetches contracts `fetch<Thing>`.
- Name a Daml Script helper that returns contracts from the ledger
  `find<Thing>`, and one that returns values read from the ledger
  `get<Thing>`. End the name in `ByInterface` when the helper queries by
  interface (`findRulesByInterface`, `getMemberStatusByInterface`).
  `<field>Of` reads a value without a query.
- End the name of a Daml Script helper that models an off-ledger component
  and queries the ledger in `ByInterface` when it queries by interface
  (`queryInterface`, `queryInterfaceContractId`), and in `ByAppTemplate`
  when it queries an app's template (`query @T`). The suffix shows which
  component can run the query: only the app backend has the app's
  templates, and the DecOperator service depends on no app. Examples:
  `findRulesByInterface`, `findPendingEffectsByInterface`.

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

## Module layout

- Give the export list and the definitions one order and the same
  sections: each `-- * Section` in the export list has a `-- Section`
  divider above its definitions, so the export list is the module's table
  of contents.
- Order a format module (`Cap.Auctions.Utils.Sealed`,
  `Cap.Auctions.Utils.Dutch`) by the steps of the workflow: the auction
  proposal, the bid proposal, the bid, then the close or the expiry. Put
  each helper, re-exports included, in the step where a template or a
  wallet uses it.
- Within a section, put first the builders that a wallet or an app calls
  before it submits (`mk<Thing>`), then the pure checks (`valid<Thing>`,
  `validate<Thing>`), then the `Update` helpers that the choice runs. A
  section that lists the steps of one choice in the order the choice runs
  them says so in its name ("The bid, in order").
- Group a module that serves several formats by topic, with pure
  functions before `Update` functions in each section.
- Put the steps last: an exported function that other helpers call and
  that apps need not call.
- Put a module's private builders that its exported builders share last,
  in a "Smart constructors" section
  (`mkSendAndReceiptOpenAllocationSpecifications` in
  `Cap.Auctions.Utils.Sealed`).
- Define a function that only one function uses in that function's
  `where` clause, not at the top level.

## Reading values

- Name a function that reads a value out of a view or record `<field>Of`.

## Building values

- Name a function that builds a new value from its arguments
  `mk<Thing>`, for the value it returns: `mkAccounts`,
  `mkOpenAllocationSpecification`, `mkMakerSendingTransferLeg`,
  `mkAuctionExchange`. Use it for test fixtures as well (`mkTestBid`), and
  for a Daml Script helper that reads inputs from the ledger to build the
  value (`mkTransferOtcOffer`).
- Do not end a builder in `Of`: `<field>Of` reads a value that its argument
  already holds. 
- Name a builder for the value, not for where it comes from:
  `mkPrincipalSendAndReceiptAllocationSpecifications terms schedule accounts`, not
  `principalAllocationSpecificationsFromTerms`.
