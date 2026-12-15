# Examples

## Must cover

- The current examples: `examples/dec-name-registry`, `examples/auctions/sealed-single-lot`, `examples/auctions/dutch-single-lot` and `examples/exchange/otc-offer`.
- What each current example shows, which packages it uses and which pages it illustrates.
- How to run the demo and end-to-end scripts of each example.

## Flagged

- `multi-package.yaml:38-39` builds `examples/governance/private-majority-vote`, an out-of-date example. CI runs its demo (`.github/workflows/ci.yml:110`), and `README.md:191`, `:246` and `:295` list it with the current examples.
