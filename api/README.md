<!-- SPDX-License-Identifier: Apache-2.0 -->
# CAP query API

Standalone Java 21 reader for the authoritative CAP interfaces in this checkout.
The shared registry, query port and PQS JDBC adapter expose active interface
views only. No choices or write operations are exposed. The API does not enforce
application authorization: use a restricted reader role, authentication,
authorization and TLS before sharing participant-visible data.

## Setup

From `api/`, with Java 21, Maven and Docker for the PostgreSQL test:

```sh
export PQS_JDBC_URL=jdbc:postgresql://localhost:5432/pqs
export PQS_USERNAME=pqs_reader
export PQS_PASSWORD=your-local-secret
mvn test
mvn package
java -jar target/quarkus-app/quarkus-run.jar
```

## Authoritative interface collections

Every collection supports GET listing and GET `/{contractId}`. Selectors in
`Interfaces.Kind` name the packages and modules from the decOperator baseline,
not the older `gov-interfaces` example model.

| Domain | Collections | Source package paths |
| --- | --- | --- |
| governance | external-actions, timelocks, pending-effects, targets | cap-governance/execution |
| governance | voting | cap-governance/voting |
| governance | vote-records | cap-governance/vote |
| governance | voting-rights | cap-governance/voting-rights |
| governance | action-confirmations, action-confirmation-rules | cap-governance/confirmation |
| auctions | bid-proposals, bids | cap-auctions/interfaces/bid |
| auctions | single-lot-quotes-bids | cap-auctions/interfaces/single-lot-quotes |
| auctions | settlements | cap-auctions/interfaces/settlement |
| auctions | trade-proposals | cap-auctions/interfaces/trade-proposal |

Paths start with `/v1/<domain>/<collection>`. Compound Daml values retain their
JSON encoding; AuthenticId is `{authorities,name}`. Voting rights expose
`idName`, `weights` and `actingParties`. Auction views expose `auctionInfo` and
`rights`, not the former `resolutionInfo` and `availableActions`.
DecOperatorRules remains app-specific and is not exposed as a new query kind;
its inherited Voting projection is available through `voting`.

## Migration from the incoming prototype

This pre-release API intentionally replaces obsolete `actions`, `executables`,
`resolvers` and `vote-topics` routes. They return 404, rather than silently
querying absent packages or pretending to preserve their old semantics.
Consumers must migrate to the explicit collections above. The BabyCDF Java
consumer is a separate application and is not made compatible by this API.

VoteRecord now contains `decision`, `requester`, `reason`, `actionIds`,
`schedule`, `timing`, `votes`, `targets`, `consumers` and `meta`. Action IDs
are descriptive text, not contract IDs. There is deliberately no `/action`
relationship and no inferred ActionId-to-contract lookup.

GET `/v1/governance/vote-records/{contractId}/vote-records` groups active records
by the entire structural JSONB `decision`, including `resolverId` (authorities
and name), `mechanism`, `id` and `trackingCid`. It does not imply parentage or
that the parent created the other records. Array encodings must agree.
GET `/v1/auctions/bids/{contractId}/single-lot-quotes` reads the same-contract
facet after requiring a visible active Bid. Both relationships pin parent and
children to one PQS offset; missing parents/facets return 404.

## Pagination and errors

Lists default to limit 20, range 1..100, C-collated opaque contract-ID ordering,
keyset continuation and fetch-plus-one. Responses contain `items`, a decimal
string `snapshot`, and nullable `nextCursor`. Cursors retain snapshot and
collection/parent context, are unsigned and are not authorization tokens.
Invalid pagination/context returns 400. Missing active detail returns 404.
PQS failures or pruned snapshots return 503 with `{"code":"pqs_unavailable"}`.
Active state does not imply a vote or auction remains open.

## Contract and evidence boundary

`src/main/resources/META-INF/openapi.yaml` is the served API contract at
`/q/openapi` (JSON syntax in YAML). All selector, offset, ID, keyset, limit and
decision values are bound SQL parameters. Public reader assumptions remain
`set_latest(latest_offset())`, `validate_offset_exists(bigint)` and
`active(text,bigint)`; configure the database search path accordingly.

Mocked adapter/resource tests cover branches and schemas. A real PostgreSQL
connection tests structural filtering against synthetic reader functions.
It does not prove installed PQS functions, real participant projections,
Daml-to-PQS encoding, signatories, or authorization. Live PQS integration is
unverified. Existing CI is Daml-only; Java validation is a separate check.
