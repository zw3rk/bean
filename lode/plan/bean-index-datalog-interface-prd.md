---
type: PRD
title: "bean-index Datalog interface - guarded rule queries for power users"
---

# bean-index Datalog interface - guarded rule queries for power users

- **Status:** proposed PRD.
- **Date:** 2026-07-01.
- **Owner:** indexer / analytics.
- **Related:** [ADR-0011](../decisions/0011-bean-index-component.md),
  [bean-index README](../../bean-index/README.md),
  [query profile](../reports/2026-06-30-bean-index-query-profile.md),
  [DEX/CNT analytics ADR](../decisions/0028-dex-cnt-analytics-architecture.md),
  [R interface PRD](bean-index-r-interface-prd.md).

## Decision

Do **not** build or market a general Prolog, K Framework, or kdb+/q-style language as
the default end-user interface.

Build a small, safe, Datalog-like rule layer for:

- power users;
- protocol teams;
- operators;
- alert definitions;
- saved investigation recipes;
- adapter/protocol discovery.

The default end-user surfaces remain Rich HTTP, Kupo, Ogmios, UtxoRPC, and public
ClickHouse-backed REST routes. The Datalog interface is an advanced composition
layer over indexed facts, not a replacement for those APIs.

This repeats the earlier design constraint:

> A Prolog-ish query model fits because chain data is naturally fact-like, but
> full Prolog brings backtracking order, cuts, nontermination risk, and no
> obvious cost model. A restricted Datalog/relational rule subset is the sane
> version: finite predicates, typed values, stratified negation, bounded
> recursion if any, mandatory indexed anchor predicates, explicit limits, and
> explicit chain point/index origin.

## Why Now

`bean-index` already stores facts that users naturally want to combine:

- output lifecycle (`created_at`, `spent_at`);
- address, payment credential, stake credential indexes;
- asset and policy indexes;
- mints and burns;
- datums, scripts, metadata;
- account updates;
- pool/governance projections;
- DEX pool/trade projections;
- sentry event analytics in ClickHouse.

The current APIs answer valuable point/entity questions, but cross-entity
investigations still require custom code or multiple round-trips. A rule layer
would allow reusable recipes such as "script UTxOs with a datum pattern and a
high ADA value", "assets under this policy held by delegators to pool X", or
"pending DEX orders whose pool moved before inclusion".

## Current Local Grounding

The implementation must start from the existing repo shape:

- `QueryIndex` is the main read contract for matches, secondary indexes, datums,
  scripts, metadata, mints, account updates, slot ranges, and distinct-key
  iteration.
- `IndexQuery`, `Pattern`, and `MatchFilter` are the current Kupo-style selector
  model.
- `InMemoryIndex`, `OffHeapIndex`, `LayeredLsmIndex`, and `RocksDbIndex` all
  implement the read surface with different scale/latency tradeoffs.
- `RichHttpServer`, `KupoHttpServer`, `OgmiosServer`, and `UtxoRpcServer` already
  expose bounded specialized APIs.
- The public sentry Worker already has a read-only, allowlisted route model over
  ClickHouse, with hard timeouts and input validation.

The query profile is the key warning: normal point/secondary reads are comfortably
fast, but wildcard scans and token leaderboards have reached 10 second timeouts.
Any Datalog layer must be planned and metered from day one.

## Goals

1. Let advanced users express cross-entity index questions without writing Java,
   TypeScript, or one-off SQL.
2. Preserve the safety properties of the current public APIs: bounded,
   read-only, explainable, and rate-limited.
3. Make completeness visible: every result must carry or expose the index point,
   backend, network, bootstrap mode, and known caveats.
4. Support saved recipes before free-form public queries.
5. Reuse the existing index/storage architecture instead of introducing a
   generic in-memory theorem prover.
6. Provide a natural future bridge to alerting and protocol-adapter discovery.

## Non-Goals

- No full Prolog.
- No cuts, impure predicates, arbitrary recursion, dynamic assertion, or
  user-defined functions in the first versions.
- No K Framework semantics engine.
- No kdb+/q runtime.
- No public raw ClickHouse SQL proxy.
- No transaction construction/submission.
- No whole-chain free scans by default.
- No "all UTxO" public query that silently returns partial or timed-out data.
- No replacement for Kupo/Ogmios/UtxoRPC compatibility.

## Personas

| Persona | Need | Default path |
|---|---|---|
| Indexer engineer | Debug projection and rollback behavior | Datalog over local `bean-index` |
| Protocol/DApp engineer | Inspect script UTxOs, datums, pool/order state | Saved recipes + Datalog |
| DeFi/CNT analyst | Compose holder, mint, pool, and trade facts | R/ClickHouse first, Datalog for entity joins |
| SPO/governance researcher | Join pools, votes, anchors, metadata status | Datalog or ClickHouse depending data location |
| Operator | Define alerts and evidence queries | Saved recipes |
| Casual wallet/explorer user | Address, asset, tx, pool pages | Rich REST, not Datalog |

## Use Cases

### MVP Use Cases

1. **Wallet/account investigation**

   Find unspent outputs for a stake credential that hold a specific policy and
   were created after a slot.

2. **Script UTxO monitoring**

   Find script-locked UTxOs at a payment credential whose inline datum has a
   known constructor or field shape.

3. **Token holder and provenance inspection**

   Join current holders, mint/burn events, first-mint slot, and CIP metadata
   availability.

4. **DEX pool discovery**

   Find pool-shaped UTxOs: script address, at least two asset legs, identity NFT,
   and reserves above a threshold.

5. **Protocol adapter triage**

   Produce candidate unknown DEX/NFT protocol samples by script credential,
   identity asset, datum hash, and value shape.

6. **Governance/pool views**

   Join DRep/SPO votes, metadata anchors, anchor fetch status, and pool/DRep
   identifiers.

7. **Sentry investigations**

   Join fork branches, loser tx fate, double-spend records, propagation spread,
   and validation rejects through an allowlisted ClickHouse-backed predicate
   compiler.

### Later Use Cases

1. **Alert recipes**

   Run saved rules periodically and emit JSON events when deltas appear.

2. **Named protocol recipes**

   Versioned recipes for Minswap, SundaeSwap, WingRiders, order books, NFT
   marketplaces, and governance flows.

3. **Bounded graph traversal**

   Follow an explicit tx/output graph for at most N hops, e.g. a wallet flow or
   protocol batcher trail.

## Product Shape

The product name in user-facing docs should avoid over-promising full Datalog.
Use **Bean Query** for the interface and describe it as a "Datalog-like,
read-only rule query layer".

### Interface Tiers

| Tier | Audience | Capability |
|---|---|---|
| Recipe catalog | Most users | Named, parameterized queries with curated output |
| Query builder | Power users | Guided atom selection, explain, bounded results |
| Raw Bean Query | Operators/internal | Text/query-as-data with strict validation |
| Offline batch | Research | Optional exports to ClickHouse/Parquet/Souffle-like tools |

### API Endpoints

For `bean-index`:

- `GET /query/catalog`
- `POST /query/explain`
- `POST /query`
- `GET /query/recipes`
- `POST /query/recipes/{name}`

For the sentry Worker:

- `GET /v1/query/catalog`
- `POST /v1/query/explain`
- `POST /v1/query`
- optional MCP tool that exposes only saved recipes or catalog-validated queries.

The sentry interface must compile to allowlisted SQL fragments/builders. It must
not become a raw SQL endpoint.

### Access and Entitlement Integration

Future monetization layers, including Telegram subscriptions and
[Kalxas tokenized access passes](kalxas-tokenized-access-passes-prd.md), may
grant access to named recipes, higher daily quotas, or specific operator
capabilities. They must not relax the query language safety model.

Rules:

- every query still needs indexed anchors, limits, explainability, and budgets;
- pass ownership must never unlock raw SQL or unbounded Datalog;
- entitlement state is resolved before query planning and represented as
  capabilities such as `recipe:wallet_deep_report` or `quota:analyst`;
- the planner remains the final authority on whether a query can execute.

### Response Shape

Every response includes:

```json
{
  "network": "mainnet",
  "tip": {"slot": 123, "hash": "..."},
  "index_origin": {"slot": 100, "hash": "...", "mode": "snapshot|from_genesis|export"},
  "backend": "offheap|rocksdb|memory|clickhouse",
  "completeness": ["utxo_complete", "created_at_snapshot_anchored"],
  "plan": {"anchor": "asset", "estimated_rows": 1200, "budget": "..."},
  "rows": []
}
```

For large results, support NDJSON:

- first line: metadata/plan;
- subsequent lines: rows;
- final line: counters.

## Language Requirements

### V0 Language

V0 is non-recursive, typed, read-only conjunctive queries:

- `find` projection;
- `where` atoms;
- equality constraints;
- scalar comparisons on typed numeric/slot fields;
- bound parameters;
- `limit`;
- cursor pagination;
- deterministic built-ins for decoding/normalization;
- `explain`.

Example syntax:

```text
find ref, address, coin, qty
where
  unspent(ref),
  output(ref, address, coin, created_slot),
  has_asset(ref, policy, asset_name, qty),
  stake_credential(address, stake),
  policy = $policy,
  stake = $stake,
  qty > 0,
  created_slot >= $from_slot
limit 100
```

Equivalent JSON/query-as-data form should also be considered for clients that
want generated queries:

```json
{
  "find": ["ref", "address", "coin", "qty"],
  "where": [
    ["unspent", "ref"],
    ["output", "ref", "address", "coin", "created_slot"],
    ["has_asset", "ref", "policy", "asset_name", "qty"],
    ["=", "policy", "$policy"],
    [">", "qty", 0]
  ],
  "limit": 100
}
```

### V1 Language

V1 may add:

- aggregation (`count`, `sum`, `min`, `max`, `top`);
- grouping;
- bounded disjunction;
- stratified negation;
- named saved rules;
- scheduled recipe execution.

### V2 Language

V2 is optional and should require evidence of demand:

- bounded recursion over explicit graph relations;
- materialized common recursive rules;
- offline batch execution.

### Forbidden Constructs

- unbounded recursion;
- value-generating functors;
- arbitrary user code;
- file/network access;
- mutation;
- transaction submission;
- dynamic relation creation in the live service;
- implicit wildcard scans.

## Relation Catalog

The relation catalog is part of the product contract. Each relation declares:

- argument names;
- argument types;
- indexed/bindable positions;
- result cardinality class;
- backend support;
- completeness caveats;
- slot/origin semantics;
- whether it is live, snapshot-derived, ClickHouse-derived, or export-derived.

### Initial `bean-index` Relations

| Relation | Shape | Required indexed anchors | Notes |
|---|---|---|---|
| `output(ref, address, coin, created_slot, created_tx)` | output lifecycle | `ref`, `address`, `created_tx`, slot range | slot may be snapshot-anchored |
| `unspent(ref)` | current unspent output | `ref`, joined from anchored output | no all-UTxO scan unless privileged |
| `spent(ref, spent_slot, spending_tx, input_index)` | spend lifecycle | `ref`, `spending_tx` | absent for unspent |
| `has_asset(ref, policy, asset_name, quantity)` | output asset bundle | `ref`, `policy`, `(policy, asset)` | quantities are arbitrary precision |
| `payment_credential(address, credential)` | address decomposition | `address`, `credential` | derived from address bytes |
| `stake_credential(address, credential)` | address decomposition | `address`, `credential` | base addresses only where present |
| `tx(tx_id, slot, block_no, block_hash, tx_index)` | tx location | `tx_id` | from `TxRecord` |
| `created_by(tx_id, ref)` | tx outputs | `tx_id` | existing secondary |
| `spent_by(tx_id, ref)` | tx inputs resolved to created refs | `tx_id` | origin-dependent |
| `datum(hash, bytes)` | datum lookup | `hash` | bytes by default, decoded views later |
| `script(hash, type, bytes)` | script lookup | `hash` | native/plutus variants |
| `metadata(slot, tx_id, label, bytes)` | tx metadata | `slot`, label if indexed later | label decode may be query-time |
| `mint(asset, slot, tx_id, quantity)` | mint/burn event | `asset`, `policy` if available | from indexed mint history |
| `account_update(stake, slot, tx_id, type, target)` | reg/dereg/delegation | `stake` | withdrawals out of scope |
| `dex_pool(pool_id, dex, asset_a, reserve_a, asset_b, reserve_b, slot)` | current pool | `pool_id`, pair/dex if indexed | projection |
| `dex_trade(pair, dex, tx_id, slot, amount_in, amount_out)` | recent/loaded trade | `pair`, `dex`, slot range | retention caveat |

### Initial Sentry/ClickHouse Relations

These compile to bounded SQL over existing tables/views:

| Relation | Backing | Required anchors |
|---|---|---|
| `tx_seen(network, tx_id, sensor, observed_at)` | `tx_id_seen` | network + tx or time window |
| `block_seen(network, block_hash, slot, pool_id, sensor, observed_at)` | `block_header_seen` | network + block/slot/window |
| `block_contents(block_hash, tx_id)` | `block_contents` | block hash |
| `fork_branch(network, anchor, tip, role, slot)` | `fork_branch` | network + recent window |
| `lost_tx(network, tx_id, fate, branch)` | `tx_lost_fate` | network + tx/window |
| `validation(network, tx_id, result, reason, tip_slot)` | `tx_validation_result` | network + tx/window/result |
| `double_spend(network, tx_id, block, contender)` | `tx_double_spend` | network + window |
| `pool_dim(network, pool_id, ticker, name)` | `pool_dim`/`metadata_anchor` | network + pool or limited scan |
| `cnt_asset(network, policy, asset_name, fingerprint, supply, holders)` | `cnt_asset` | network + asset/policy/limit |
| `dex_swap(network, dex, pair, tx_id, slot, ada_volume)` | `dex_swap` | network + pair/dex/window |

## Planner Requirements

### Mandatory Anchor Rule

Every live query must contain at least one selective positive anchor:

- `ref`;
- `address`;
- `payment_credential`;
- `stake_credential`;
- `tx_id`;
- `policy`;
- `asset`;
- `pool_id`;
- `pair`;
- `block_hash`;
- explicit bounded slot/time range.

Queries without a selective anchor return a planning error unless the caller has
an operator capability and a small explicit limit.

### Planning Algorithm

1. Parse query into an AST.
2. Type-check all variables and parameters.
3. Build a predicate dependency graph.
4. Reject unsupported recursion/negation for the enabled version.
5. Choose anchor atoms by index availability and estimated cardinality.
6. Order joins by estimated fanout.
7. Insert runtime budget checkpoints after every relation and join.
8. Emit `Plan` plus `PlanWarnings`.

### Budget Controls

Default public budget:

- max result rows: 1,000;
- max intermediate rows: 25,000;
- max joins: 6;
- max atoms: 16;
- max wall time: 2 seconds for live index, 10 seconds for ClickHouse-backed sentry;
- max response bytes: 5 MiB;
- no unanchored full scans.

Operator budget:

- configurable per token;
- audit logged;
- still capped by wall time and intermediate row counters.

### Runtime Counters

Each query records:

- planned anchor;
- rows read per relation;
- intermediate rows per join;
- rows returned;
- bytes returned;
- elapsed time;
- timeout flag;
- backend;
- tip/index point.

## Implementation Plan

### Phase 0 - PRD, Catalog, Fixtures

Deliverables:

- this PRD;
- relation catalog markdown/JSON;
- 20 golden query examples;
- query result fixtures over small synthetic indexes;
- explicit completeness copy for snapshot vs from-genesis.

Acceptance:

- examples map to real `QueryIndex` methods or ClickHouse tables;
- every relation has indexed positions and caveats.

### Phase 1 - Internal Bean Query V0

Java package:

- `bean-index/src/main/java/com/zw3rk/bean/index/query/`

Likely classes:

- `BeanQueryParser`;
- `BeanQueryAst`;
- `RelationCatalog`;
- `RelationBinding`;
- `QueryPlanner`;
- `QueryPlan`;
- `QueryExecutor`;
- `QueryBudget`;
- `QueryResultWriter`;
- `QueryExplain`.

Execution:

- compile anchored atoms to `QueryIndex` calls;
- use streaming/lazy iterators where possible;
- avoid list materialization for broad joins;
- support JSON output and explain output.

Acceptance:

- supports non-recursive anchored queries over outputs, assets, txs, mints, and
  account updates;
- rejects unanchored wildcard scans;
- returns deterministic errors for unsupported constructs;
- has brute-force differential tests against `InMemoryIndex` for small chains.

### Phase 2 - Storage-Aware Executor

Improve execution for `OffHeapIndex`, `LayeredLsmIndex`, and RocksDB:

- relation-level streaming iterators;
- prefix scans where supported;
- cardinality/stats collection;
- join ordering with measured fanout;
- cursor pagination that does not re-scan from origin.

Acceptance:

- no query holds the global index monitor through a multi-second execution path;
- query profile includes Datalog examples;
- normal anchored examples meet a 10 ms p95 local target where equivalent point
  lookups do.

### Phase 3 - HTTP API and Recipes

Add an experimental server or routes wired from `BeanIndexMain`:

- `--query-port`;
- `--query-enable-raw=false` by default;
- `--query-recipes=<dir>`;
- `--query-max-*` budgets.

Acceptance:

- recipe execution works without raw query access;
- raw query access is disabled by default for public deployments;
- auth/rate limit hooks are present even if local deployments run unauthenticated.

### Phase 4 - Sentry Predicate Compiler

TypeScript package:

- `cloud/sentry-api-cf/src/query.ts` or `src/datalog.ts`.

Constraints:

- compile only to allowlisted SQL builders/fragments;
- reuse existing validation functions;
- require network + time/window anchors for event-scale relations;
- preserve the current no-raw-SQL MCP boundary.

Acceptance:

- equivalent recipes exist for diffusion, fork, validation, DEX, and CNT use cases;
- all queries have Worker-side timeouts and result caps;
- query tests include malicious/invalid inputs.

### Phase 5 - Alerts and Saved Investigations

Add:

- named recipe registry;
- parameter schema;
- schedule config;
- last-seen/delta storage;
- alert sink abstraction.

Acceptance:

- at least three operator recipes run periodically:
  - validation reject spike;
  - unknown pool-shaped UTxO sample;
  - metadata-anchor mismatch/unfetchable spike.

### Phase 6 - Optional Bounded Recursion / Offline Batch

Only after concrete demand:

- bounded tx-flow traversal;
- materialized graph relations;
- offline export to Souffle-like or ClickHouse batch jobs.

Acceptance:

- no live public recursive query without an explicit bound;
- offline jobs are separate from live HTTP.

## Test Strategy

### Unit Tests

- parser success/failure;
- type checker;
- relation catalog validation;
- planner anchor selection;
- budget rejection;
- serializer precision for large integers and bytes.

### Differential Tests

For synthetic chains:

- run Bean Query;
- run brute-force Java predicates over `allMatches()`;
- assert identical rows.

### Backend Equivalence

For selected fixtures:

- `InMemoryIndex`;
- `OffHeapIndex`;
- `LayeredLsmIndex`;
- RocksDB if enabled.

### Security Tests

- unanchored query rejection;
- huge `limit` clamping;
- invalid identifiers;
- malformed hex/bech32;
- recursion rejection;
- nested disjunction rejection before V1;
- timeout path.

### Live/Soak Tests

Gated by environment:

- run recipe pack on Preview;
- record p50/p95/max latency;
- verify no query stalls ingest;
- compare sentry query recipes to existing Worker routes.

## Observability

Metrics:

- `bean_query_requests_total`;
- `bean_query_rejected_total{reason}`;
- `bean_query_timeout_total`;
- `bean_query_rows_read_total{relation}`;
- `bean_query_rows_returned_total`;
- `bean_query_duration_ms`;
- `bean_query_budget_exhausted_total{budget}`;
- `bean_query_recipe_requests_total{recipe}`.

Logs:

- query id;
- caller id/token hash if present;
- recipe name or raw query hash;
- plan;
- budget;
- counters;
- tip/index point.

Do not log full raw query text in public deployments unless explicitly enabled;
queries may contain wallet addresses or sensitive investigation patterns.

## UX Requirements

The UI should lead with recipes, not a blank text box.

Each recipe page shows:

- purpose;
- parameters;
- completeness caveats;
- expected cost;
- example output;
- "show generated query" for advanced users.

Raw query UI requires:

- live explain before run;
- warnings for snapshot/from-genesis caveats;
- visible budget;
- result preview;
- export button for bounded results.

## Completeness Semantics

Every result must disclose:

- network;
- index tip;
- query snapshot point;
- bootstrap mode;
- whether UTxO is complete;
- whether `created_at` is true historical provenance or snapshot-anchored;
- whether pre-Conway history is covered;
- whether DEX/CNT rows are current, settled export, or recent projection.

This is not optional copy. It is part of correctness.

## Critical Review

### Arguments For

- The domain is fact-shaped and relation-rich.
- It avoids endpoint explosion for every cross-entity investigation.
- It can turn repeated operator/debug workflows into saved recipes.
- It is useful for protocol discovery and DEX/NFT adapter triage.
- It creates a bridge between live index facts and sentry analytics without
  exposing raw SQL.

### Arguments Against

- It can become a denial-of-service surface.
- It can confuse users about historical completeness.
- It may duplicate what SQL/ClickHouse already does better for analytics.
- It adds a language support burden.
- It risks pulling in unsuitable Datalog engines or violating dependency
  discipline.
- It may block ingest/read paths if implemented by materializing lists under
  current synchronized HTTP handlers.

### Verdict

Proceed only as a constrained advanced layer:

1. recipes first;
2. non-recursive anchored V0;
3. custom planner over existing indexes;
4. hard budgets and explain;
5. no public raw query by default;
6. no third-party runtime engine in production until a specific engine proves it
   can satisfy scale, dependency, and safety constraints.

If the first implementation cannot avoid broad materialization and lock
contention, stop at recipe compilation to existing REST/ClickHouse routes.

## External Research Notes

- Souffle is powerful and optimized, but it is primarily a Datalog-like analysis
  tool with a native/external execution model; useful inspiration or offline
  batch target, not the first embedded live service choice.
- AbcDatalog and Jatalog are Java Datalog engines and could serve as prototypes
  or test oracles, but they should not be assumed mainnet-scale without proof.
- Apache Calcite is a strong query planning framework if the project chooses
  SQL/relational algebra, but it is heavier than the first Bean Query scope.
- Datomic's query-as-data and named rules are useful product inspiration.
- GraphQL is a better ergonomic entity API for app developers, but it does not
  remove the need for cost analysis and is weaker for ad hoc joins.
- kdb+/q is a columnar/time-series analytics environment; ClickHouse SQL already
  covers the sentry analytics use case with less ecosystem burden.

## References

Local:

- [bean-index README](../../bean-index/README.md)
- [ADR-0011 bean-index](../decisions/0011-bean-index-component.md)
- [QueryIndex.java](../../bean-index/src/main/java/com/zw3rk/bean/index/QueryIndex.java)
- [IndexQuery.java](../../bean-index/src/main/java/com/zw3rk/bean/index/IndexQuery.java)
- [Pattern.java](../../bean-index/src/main/java/com/zw3rk/bean/index/Pattern.java)
- [MatchFilter.java](../../bean-index/src/main/java/com/zw3rk/bean/index/MatchFilter.java)
- [RichHttpServer.java](../../bean-index/src/main/java/com/zw3rk/bean/index/http/RichHttpServer.java)
- [KupoHttpServer.java](../../bean-index/src/main/java/com/zw3rk/bean/index/http/KupoHttpServer.java)
- [sentry ClickHouse schema](../../config/sentry-clickhouse/schema.sql)
- [sentry Worker REST](../../cloud/sentry-api-cf/src/rest.ts)
- [sentry Worker ClickHouse client](../../cloud/sentry-api-cf/src/clickhouse.ts)

External:

- [Souffle documentation](https://souffle-lang.github.io/docs.html)
- [Souffle tutorial](https://souffle-lang.github.io/tutorial)
- [AbcDatalog](https://harvardpl.github.io/AbcDatalog/)
- [Jatalog](https://github.com/wernsey/Jatalog)
- [Datomic query reference](https://docs.datomic.com/query/query-data-reference.html)
- [Apache Calcite](https://calcite.apache.org/)
- [GraphQL specification](https://spec.graphql.org/)
- [KX qSQL documentation](https://code.kx.com/q/basics/qsql/)
- [ClickHouse HTTP interface](https://clickhouse.com/docs/interfaces/http)
