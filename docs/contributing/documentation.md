# Write documentation

## Must cover

- The four page types (tutorial, how-to, reference, explanation) and where each kind of fact goes, with each fact in one place.
- The writing style of docs.canton.network and its linter.
- Module reference generated with `dpm docs`, as `docs/gen-daml-docs.sh` in Splice does: `-- |` comments, and `-- ^` field comments below the field.
- Keeping pages current: which pages a package change updates, and the drift check.

## Flagged

- `cap-auctions/bid/daml/Cap/Auctions/BidV1.daml:3`, `cap-auctions/trade-proposal/daml/Cap/Auctions/TradeProposalV1.daml:3`, `cap-auctions/settlement/daml/Cap/Auctions/SettlementV1.daml:3` and `cap-auctions/single-lot-quotes/daml/Cap/Auctions/SingleLotQuotesV1.daml:3`: no module comment precedes `module`.
