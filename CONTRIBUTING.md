<!-- SPDX-License-Identifier: Apache-2.0 -->

# Contributing to Concordia

How to propose, build and submit a change

## Before you start

Concordia is pre-release, and its interfaces still change. Open an issue before you start a substantial change, and wait for agreement on the approach. You can open a pull request for a small fix without an issue.

For a change to the design, such as a new interface, choice or package, state in the issue:

- the problem, with a use case;
- the change you propose, and the packages it affects;
- the alternatives you considered, and why you rejected them.

## Build and test

[Build and test Concordia](docs/get-started/build-and-test.md) gives the steps to install the toolchain. From the repository root:

```bash
dpm build --all
dpm test --package-root cap-core/tests/unit
```

Run the tests of the package you change and of the packages that depend on it. `./scripts/sandbox-test.sh` runs the demos and end-to-end flows on a Canton sandbox. CI does not run this script yet, so run it when you change a workflow that they cover.

## Follow the conventions

- [`NAMING.md`](NAMING.md) gives the names of packages, interfaces, choices, fields and functions.
- [`DAML_STYLE.md`](DAML_STYLE.md) gives the rules for Daml code, its comments and its tests.

## Open a pull request

1. Create a branch from `dev`.
2. Add or update the tests of each choice and helper you change.
3. Update the documentation that describes the changed behavior.
4. Open the pull request against `dev`. Describe the change and its reason, and link the issue.

CI builds every package, then runs the tests, the demos and the end-to-end flows on the in-memory ledger of Daml Script.

## License

Concordia is licensed under the [Apache License 2.0](LICENSE), and contributions are accepted under the same license.

If you copy or adapt code or text from another project, check that its license allows it. Keep its copyright notices, and state the source and that you changed it at the top of the file.
