---
type: Plan
title: "bean-index Leios readiness — WP0 archaeology and spec pin"
---

# bean-index Leios readiness — WP0 archaeology and spec pin

Date: 2026-07-01

## Target

Ship Leios readiness in stages:

1. Keep existing `QueryIndex` APIs canonical-only.
2. Add a separate `LeiosIndex` for raw Leios EB/vote/tx-ref/decode-rate/RB-cert observations.
3. Defer speculative ledger-equivalent projections until Dijkstra and Leios CDDL/wire formats are stable.

This note is the WP0 gate for the first additive slice. It pins the source branches inspected, the import matrix, and the external spec state checked on 2026-07-01.

## Source branches

Current branch:

- `work/rocksdb-profile`: `c47bb7b2159e93432290b3ec2e63729abaf0b400`

Prototype branches inspected:

- `leios-m8`: `0501639a290b5618a53776b90bff869fc2ba5f79`
- `leios-m8-rebased`: `b44d9deea224d8a7eee77a8fb7315152eb6aa346`

Common base with current branch:

- `e25fe5c01fbabe3342248a30d1855de579c248d8`

`leios-m8` has the richer late prototype history: it adds follow-on Dijkstra/Leios hardening over `leios-m8-rebased`, including Dijkstra tx shape, RB cert placeholder handling, and from-genesis/nonce fixes.

## Baseline branch state

The branch at the time of the WP0 archaeology had Dijkstra era recognition but no Leios
implementation package:

- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/era/Era.java` names Dijkstra with telescope index 7 and block arm 8, but `codecsImplemented=false`.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java` and `blockfetch/BlockView.java` name recognized-but-not-decodable eras.
- `bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java` exists, but current mainline has no `bean-index/src/main/java/.../leios/` package and no `ledger-dijkstra` module.

That meant the first safe merge slice was additive Leios domain/storage contract work, not full
Dijkstra decode or speculative ledger projection. The current worktree now contains the additive
Leios domain/storage/API/runtime slices plus the WP4 protocol codecs and `LeiosWireAdapter`; live
follower startup and speculative semantic projection remain pending.

## Import matrix

Keep or port first:

| Area | Prototype paths | Decision |
| --- | --- | --- |
| bean-index Leios records/index | `bean-index/src/main/java/com/zw3rk/bean/index/leios/{EbRecord,EbTxRefs,LeiosEbIndex,OnChainLeiosIndex,VoteRecord}.java` | Port concepts, rewrite into a `LeiosIndex` contract plus `InMemoryLeiosIndex`. Require defensive byte-array copies on all accessors. |
| bean-index Leios tests | `bean-index/src/test/java/com/zw3rk/bean/index/leios/{LeiosEbIndexTest,OnChainLeiosIndexTest}.java` | Port as focused contract tests for records, ordering, dedupe, retention, and RB-cert rollback. |
| Dijkstra ingest fixture | `bean-index/src/test/resources/leios/rb-81117-dijkstra.cbor`; `DijkstraIngestTest.java` | Keep for WP2 when Dijkstra decode is tackled. Do not wire now. |
| Leios wire adapter/follower | `LeiosWireAdapter.java`, `LeiosEbFollower.java`, follower loopback tests | `LeiosWireAdapter` and the dedicated `LeiosEbFollower` MVP have been rewritten against the final `LeiosIndex` records. Production live validation still depends on final upstream wire IDs, tag CDDL, bitmap semantics, and a Leios-capable relay. |
| network-protocols Leios package | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/*` | Port only after re-pinning CIP-0164 mini-protocol shape. Demo protocols are useful tests, not production API. |
| consensus Leios/Dijkstra classes | `consensus/src/main/java/com/zw3rk/bean/consensus/leios/*` | Senior-review path only; do not blind-merge. |
| `ledger-dijkstra` module | `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/*` | Separate Dijkstra-validator milestone. Not required for raw Leios object indexing. |

Rewrite or defer:

| Area | Reason |
| --- | --- |
| `node-app/src/main/java/.../node/leios/*` and producer/voting services | Full node participation scope; not needed for passive bean-index object store. |
| `LeiosDualLedgerState` and speculative pipeline tests | Depends on dimensioned `IndexViewId`/ledger overlays and byte-exact Dijkstra phase-1 validation. |
| Demo-only Leios relay/fetch/notify classes | Useful as loopback inspiration, but production code should target the pinned CIP wire. |

Discard for this slice:

| Area | Reason |
| --- | --- |
| Node live-production ITs (`LeiosLiveProduceIT`, `LeiosT2ProductionIT`, etc.) | Out of scope until node producer and Dijkstra validation work resumes. |
| Prototype speculative ledger projections | They change semantics beyond this staged MVP and risk contaminating canonical `QueryIndex` behavior. |

## External spec pin

Checked on 2026-07-01:

- CIP-0164 page: <https://cips.cardano.org/cip/CIP-0164>
  - Status: Proposed.
  - Category: Consensus.
  - Created: 2025-03-07.
  - The page specifies Linear Leios with RBs, EBs, votes, certificates, EB tx references, and N2C impact, but wire/mini-protocol details remain in active proposal motion.
- CIP-0164 update PRs: <https://github.com/cardano-foundation/CIPs/pulls?q=is%3Apr+CIP-0164>
  - `#1213` "CIP-0164 | Re-introduce additive per tx Plutus limits" opened 2026-06-19 and was still listed as an open update in the PR search result.
  - Recent merged updates include `#1214` on 2026-06-23, `#1210` on 2026-06-11, `#1167` on 2026-06-09, and `#1196` on 2026-05-27.
- Leios roadmap: <https://leios.cardano-scaling.org/docs/roadmap/>
  - Roadmap says the Dijkstra era definition includes Leios, and a production Leios-enabled `cardano-node` plus conformance suite must mature before hard-fork readiness.

Implementation consequence: do not hard-code final Leios wire IDs, EB/vote/cert CBOR internals, or Dijkstra RB body/header semantics from the prototype branch. Raw object storage may carry opaque bytes; parsers and API semantics must be re-pinned when the wire/CDDL stabilizes.

## First slice implemented from this gate

The first additive code slice is:

- `LeiosIndex` write/query contract.
- Normalized records for EB, EB tx refs, vote, decode rate, RB cert footprint, follower status, stats, voter participation.
- `InMemoryLeiosIndex` with stable ordering, dedupe, off-chain retention pruning, and on-chain RB cert rollback by canonical point.
- Design-only `IndexViewId`; no existing `QueryIndex` or `RocksDbIndex` keyspace is changed.

Subsequent staged slices have since added RocksDB Leios persistence, the wire/follower adapter,
API surfaces, runtime flags, raw RB cert projection, and guarded Dijkstra canonical ingest. Final
production Leios remains gated on frozen CIP-0164/Dijkstra wire/CDDL pinning and live preview/testnet
validation.
