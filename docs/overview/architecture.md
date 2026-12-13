# Architecture

## Must cover

- The package kinds: frozen interface packages (`-v1`), upgradable utility packages, template packages and Daml Script automation models, and which may depend on which (0002).
- Interface choices only call their `*Impl` method. The checks are `MUST` rules in doc comments, and utility helpers run them (0001, still "to confirm").
- How an app composes CAP: its templates implement the interfaces, call the helpers and keep app actions in its own action type (0023).
- The dependency graph of the packages, with the Token Standard DARs in `lib/`.
- Where Token Standard V2 (CIP-0112) enters: allocations and settlement in cap-auctions.
