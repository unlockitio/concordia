# cap-auctions interface rules

## Must cover

- One table per interface: `BidProposal`, `Bid`, `SingleLotQuotesBid`, `TradeProposal` and `Settlement`, with the `MUST` rules of each choice and the helper that checks each.
- The shared types in `AuctionV1` and their invariants: `AuctionInfo`, `AllocationForAccount`, `AllocateContext` and `PriceClock`.
- The rights maps and `BidderAccess`.
- Which interfaces have an implementation in the library tests or a current example.

## Flagged


- `cap-auctions/settlement/daml/Cap/Auctions/SettlementV1.daml:75`: `Settlement` has no implementation in the library, its tests or a current example, so it would freeze at the first release untested. The sealed example says "There is no Settlement contract" (`examples/auctions/sealed-single-lot/templates/daml/Cap/Examples/Auctions/SealedSingleLot/Auction.daml:7`).
