# Release a version

## Must cover

- What the first release freezes: every package that defines interfaces.
- The checks before it: no open question in an interface, a result record for every choice, and every rule covered by a helper and a test.
- The versions in `daml.yaml`, the `CHANGELOG.md` entry and the tags.
- Publishing the DARs and the generated reference.
- Changing a utility package after the release under the smart contract upgrade (SCU) rules.
