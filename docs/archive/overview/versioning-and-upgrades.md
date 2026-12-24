# Versioning and upgrades

## Must cover

- What the first release freezes: a package that defines interfaces cannot be upgraded, so a change ships as a `-v2` package next to `-v1`.
- What utility and template packages may change under the smart contract upgrade (SCU) rules, and what an app does on a new version.
- Which functions belong in a frozen package (0002; `docs/archive/cap-governance/considerations.md`, "Functions in frozen packages").
- How the versions in `daml.yaml` relate to `CHANGELOG.md`.
- Link to `docs/archive/dec-operator/overview.md` for how a decentralized operator moves to a new package version.
