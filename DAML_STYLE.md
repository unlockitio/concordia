<!-- SPDX-License-Identifier: Apache-2.0 -->

# Daml style guide

Adapted from the [Splice Daml Style Guide](https://github.com/canton-network/splice/blob/3992cf7246fab1d32d7fc6db67fbbe43ff9acba1/DAML_STYLE.md) (Apache-2.0), with changes for Concordia.

Apply these rules to code you write or change. The rules for names are in [`NAMING.md`](NAMING.md).

## Future proofing

These rules prepare for the first release. Until then, any package, interface, type or choice can still be changed, renamed or removed.

Released Daml can only change in ways that are compatible with smart contract upgrading (SCU), as described in the [Smart Contract Upgrading Reference](https://github.com/canton-network/cf-docs/blob/main/docs-main/appdev/deep-dives/smart-contract-upgrading-reference.mdx). In particular, records only gain `Optional` fields at the end, variants only gain constructors at the end, enums only gain constructors if all their constructors are nullary, and templates, choices, fields and constructors can be neither removed nor renamed. A package that defines interfaces cannot be upgraded at all. Write code that can evolve within these limits, not code that is more general than needed.

* Define interfaces, and the types they use, in their own `-v1` packages, without templates or helpers.
* Don't add choices, fields or parameters without a concrete need, as they cannot be removed once released. Prefer one choice with an `Optional` argument over several near-duplicate choices.
* Give every new choice its own result record and every contract key its own record, even if they have no or only one field: unlike a bare type or an enum, a record can gain fields later. Declare a record without fields as `data Foo = Foo {}`; `data Foo = Foo` declares an enum.
* Derive `Serializable` only for types that templates, choices or interface views need, as only serializable types are bound by SCU.
* Make the compiler flag code that must handle new fields or constructors:
  * Use `{..}` and `{field}` record patterns cautiously: they silently ignore fields that are added later. Where every field must be processed, match positionally and name unused fields `_field`. `{..}` on test setup records such as `Env` is fine.
  * Avoid catch-all branches (`_ -> ...`) in `case` expressions: a constructor added later silently takes them instead of being flagged as unhandled. Use one only if it saves a lot of code and is correct for any future constructor.

## Templates and choices

* Validate inside the choice body, not only in helpers that exercise the choice.
* Treat contracts read from the ledger like untrusted user input: validate that the fields of every contract that a choice looks up, fetches, exercises or archives are as the context expects, e.g. its `AuthenticId`, its `decOperator` party or its instrument. Its signatories vouch for its contents, but not for it being the contract that the context refers to.
  * Use `fetchChecked` from `Cap.Core.Fetch` for a template with a `HasCheckedFetch` instance. Otherwise, add an instance if its contracts belong to a group, or use `fetchRequiring` with a check of the relevant fields.
* Write the preconditions of a choice as checks that return `Unmet` (`Cap.Core.Checks`), and abort on them with `requireMet`. For a single condition, use `require`. Assert the invariants of a template with `ensure`.
* Fail early: abort instead of threading `Optional` or `Either` through `Update` code or falling back to defaults. Guard impossible cases explicitly.
* Default a new feature flag to off, so that an upgrade does not enable the feature.
* Prefer a choice argument per context, such as `takerTransferContext`, to a collection of contexts. When a choice does receive several, take a `Map` by the key, such as `Map Admin SettleBatchContext`, and pass each helper only the context it uses.
* Return the registry's result from a call to a registry, without deciding on its status. An app can then handle a pending transfer, for example by keeping it in a contract. Put the decision in a separate function, such as `expectTransferCompleted`.

## Types

* Name recurring tuples and argument groups with a record type or type synonym.
* Give each constructor of a variant its own record type if some functions handle only one of them.
* Spell out names; avoid single letters and non-standard abbreviations.

## Readability

Write Daml so that developers who know mainstream languages, but not Haskell, can read it.

* Prefer `do` blocks, `case` expressions, explicit lambdas and named functions (`void`, `forA`, `mapA`) over Haskell operators such as `<$`, `$>`, `<*>`, `>>=` and `=<<`.
* As an exception, `<$>`, `$` and `<>` are fine.
* Use point-free composition with `.` only where it makes the logic clearer to a reader.
* To discard a result, use `void` or end a `do` block with `pure ()`.
* Use `case` expressions, or one definition per constructor, instead of fold-style helpers.
* Instead of passing continuations or function parameters that are called only once, return a data type that the caller can `case` on.
* Inline helpers that are used only once or whose type signature is longer than their body.

## Records

Build records with Daml's `with` syntax, not Haskell's braces.

* Construct and update records with `with`, e.g. `Transfer with sender; amount = 1.0` and `transfer with amount = 2.0`.
* Pun fields whose value is a variable of the same name: `with owner; amount`, not `with owner = owner; amount = amount`.
* Use `with ..` to fill a record from same-named variables only for the result record at the end of a choice, e.g. `pure SealedBid_WithdrawResult with ..`, for the arguments that an interface choice passes to its implementation method, and for test setup records.
* Read single fields with dot syntax, e.g. `transfer.amount`, instead of destructuring the record (see [Future proofing](#future-proofing)).
* Where a pattern names fields, e.g. to match on a field's value as in `Transfer{lock = None}`, use braces, not `with`: brace patterns work in every position without parentheses.
* Put one field per line; short field lists may share a line, e.g. `Transfer with sender; amount = 1.0`.

## Module layout

* Give the export list and the definitions one order and the same sections: each `-- * Section` in the export list has a `-- Section` divider above its definitions, so the export list is the module's table of contents.
* Put helpers on an interface in a module named after the interface (`Common.Bid`), and helpers for the input of one auction format in the module of that format.
* Order a format module (`Cap.Auctions.Utils.Sealed`, `Cap.Auctions.Utils.Dutch`) by the steps of the workflow: the auction proposal, the bid proposal, the bid, then the close or the expiry. Put each helper, re-exports included, in the step where a template or a wallet uses it.
* Within a section, put first the builders that a wallet or an app calls before it submits (`mk<Thing>`), then the pure checks (`valid<Thing>`, `validate<Thing>`), then the `Update` helpers that the choice runs. A section that lists the steps of one choice in the order the choice runs them says so in its name ("The bid, in order").
* Group a module that serves several formats by topic, with pure functions before `Update` functions in each section.
* Put the steps last: an exported function that other helpers call and that apps need not call.
* Put a module's private builders that its exported builders share last, in a "Smart constructors" section (`mkSendAndReceiptOpenAllocationSpecifications` in `Cap.Auctions.Utils.Sealed`).
* Define a function that only one function uses in that function's `where` clause, not at the top level.

## Documentation

Write doc comments for app developers and auditors, and only where they add information.

* Document each template, choice, interface and serializable type you add, and give modules that define them a `-- |` header. Say who acts, what it is for, and which invariants and lifecycle the code enforces.
* Document a field or argument only if its name and type leave something open: units, the meaning of `None` or `[]`, time semantics, constraints, or who sets it. E.g. `-- ^ Absolute, inclusive deadline as of which the lock expires.`, but not `-- ^ The amount.`
* Put the comment of a field on the line below the field, as `-- ^`:

  ```daml
  expiresAt : Time
    -- ^ Absolute, inclusive deadline as of which the lock expires.
  ```

* On internal helpers, comment only on caller obligations ("Callers MUST ...") and non-obvious choices. Explain why, not what the code does.
* Keep a module header to what the module is for and what its callers must do. The order in which several functions or templates are used belongs in the docs of the package.
* State a rule of the Token Standard or of Canton in one sentence, where a caller or an implementer needs it. Do not link to a Canton Improvement Proposal (CIP), unless the code is safe only because another party follows the rule, such as a check that the code leaves to the registry. To point to a Daml interface, name the module and the choice or field, e.g. `Splice.Api.Token.AllocationV2`, `SettlementInfo.id`.
* To decide where a sentence goes, ask who would make a mistake without it:

  | The sentence says | Where it goes |
  |---|---|
  | What an implementer, caller or controller must do, or what the code does not check | The doc comment of that interface, choice or function |
  | What a field means, if its name and type leave it open | The comment below the field |
  | Why a line that looks wrong is right | A comment next to the line |
  | How several functions or templates work together | `docs/<package>/`, in `architecture.md`, `modules` or `deep-dives/` |
  | How Canton or the Token Standard works | `docs/<package>/background/` |
  | Why the design is this one and not another | `docs/<package>/`, in the page about that part |
  | What the code or another comment already says | Nowhere: delete it |

## Tests

* Name tests as [`NAMING.md`](NAMING.md#tests) describes, e.g. `test_clearQuotes_distinctTransferLegIds`.
* Test every new or changed choice in Daml Script, including its failure cases. Use a helper such as `submitMustFailContaining` (`Cap.Core.Tests.Fixtures`) to check that the submission fails for the expected reason, or `submitMustFail` where the message does not matter.
* In Daml Script tests, compare whole values with `===` instead of checking fields one by one.
* Use uneven amounts and splits, so that swapped arguments or contract ids make the test fail.
