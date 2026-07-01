---
type: Runbook
title: "Runbook — bean-sentry indexer box (Box B: per-network bean-index + filesystem layout)"
---

# bean-sentry indexer box (Box B)

The **dedicated indexer machine** in the two-box bean-sentry intelligence platform. It runs the
per-network **bean-index** (ADR-0011) — the Milestone III *enrichment keystone*: pool/issuer
attribution (Workstream A), the fork-selection oracle (C), the off-chain metadata archive (E), and
entity/handle labelling (F). It is **not** on the Milestone I/II critical path — those (events →
ClickHouse, structural enrich, slot-collision fork detection) run entirely on **Box A**.

- Platform plan: [bean-sentry-intelligence-platform.md](../plan/bean-sentry-intelligence-platform.md)
- Enrichment design (A–F): [bean-sentry-enrichment-design.md](../plan/bean-sentry-enrichment-design.md)
- Box A (ClickHouse + ingest + enricher + forktracker): [bean-sentry-central-deploy.md](bean-sentry-central-deploy.md)
- Off-heap storage / index decisions: ADR-0006 (off-heap storage), ADR-0011 (bean-index), ADR-0008 (native-access confinement).

**Hardware (ordered — Hetzner auction, FSN1-DC14):** Intel Xeon E3-1275v5 (4c/8t), 64 GB ECC,
**1× 6.0 TB Enterprise HDD**, **2× 480 GB Datacenter SSD**, IPv4, iNIC.

---

## 0. Decisions for this box

- **One bean-index instance per network** (a process speaks exactly one N2N network). Start
  **Preview/Preprod**; bring up **mainnet only once proven** and you have heap headroom (see §3, §6).
- **Sync from genesis — full historical coverage is the whole point.** The platform's value is a
  *durable, complete* record (pool history, fork history, metadata-anchor first-sightings, asset mint
  history), so each indexer **syncs from genesis** and folds the whole multi-era chain
  ([ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)). The **Conway (Mithril)
  snapshot is a fast-bootstrap *fallback* only** — to stand a box up quickly or recover, never the
  steady-state default: a snapshot-forward index has **no pre-snapshot history** (pools, forks,
  anchors, and mint/first-seen all start blank at the anchor and only accrue *forward*). From-genesis
  is measured-feasible (Preview genesis→serving ≈ ~11 min; mainnet node sync ≈ ~55 min on this class
  of host — [performance/from-genesis-sync-timing.md](../research/performance/from-genesis-sync-timing.md)).
- **RAID1 the two SSDs** (mdadm, ~480 GB usable) — they hold the OS **and** the mmap'd index, which
  is *not* trivially rebuildable in minutes, so it gets redundancy.
- **The 6 TB HDD is a single disk — no redundancy.** It holds **only rebuildable data** (the settled
  block store, re-syncable from chain; bodies are also archived to R2). An HDD failure is a re-sync,
  never data loss. Choose a filesystem that **detects** bit-rot (we can't repair it without
  redundancy, but on rebuildable data *detect-and-resync* is the whole model — §7).
- **Bind every service to loopback**; expose cross-box/public surfaces through caddy (TLS/mTLS).
  If Box A is also FSN1, join both to a **Hetzner private vSwitch** and keep the A↔B traffic internal.
- **The block store carries the *full* `~300 GB` Byron→tip archive — by design.** Because the indexer
  syncs from genesis (above), its settled block store is the **whole chain**, not a snapshot-forward
  tail; the **6 TB HDD accommodates it comfortably** for years per network. The **index** stays
  **pattern-scoped** (§2) — bounded by config, independent of the block-store size. (Only the
  Mithril-snapshot *fallback* yields a snapshot-forward, partial-history store; the from-genesis
  default does not skip legacy eras.)

---

## 1. Role & topology (Box A ↔ Box B)

| | Box A (current "intelligence box") | Box B (this box) |
|---|---|---|
| Runs | ClickHouse · sentry-ingest · sentry-enricher · sentry-forktracker · caddy | bean-index (per network) [· a chain-follower for the block store — §3] |
| Disk profile | ClickHouse hot (SSD) + TTL→R2 cold | mmap index (SSD) + block store (6 TB HDD) |
| Needs | the dominant disk grower (`tx_id_seen` fanout) → R2 retention discipline | snapshot-forward block store + scoped index |

**Cross-box wiring** (all low-volume; run over the private vSwitch / mTLS):

- **Box-B → ClickHouse dimensions:** bean-index emits `pool_dim` (Workstream A, per-epoch, ~3k pools),
  `metadata_anchor` (Workstream E), and `tx_validation_result` (Workstream D dry-run labels); the
  forktracker emits `fork_events` / `fork_branch` / `tx_lost_fate` (Workstream C) — either an HTTP
  `INSERT` to Box A's ClickHouse, or JSONL that Box A's `config/sentry-clickhouse/load.sh` picks up
  (same idempotent `FORMAT JSONEachRow` pattern as the enricher outputs). (`peer_dim`, Workstream B,
  is emitted edge-side by the sentry agents on `peer_handshake_complete`, not from Box B.)
- **Fork-selection oracle (C):** the forktracker on Box A calls bean-index's API on Box B
  ("is hash X on the selected chain?") — one HTTP call per detected fork.
- **Live entity/handle/pool serving (F + Milestone IV):** bean-index serves its Kupo / Ogmios /
  UtxoRPC / rich-entity surfaces *directly* from Box B (behind caddy/CF) — the "hybrid" serving:
  ClickHouse analytics from A, live entity resolution from B.

**Degradation:** if Box B is down, capture → ClickHouse → core analytics on A keep running (diffusion,
slot-collision fork detection); only the *enrichment dimensions* (pool tickers, anchors, fork-winner,
handles) go stale. Acceptable — A is the always-on path.

---

## 2. What bean-index is (and why its footprint is small)

bean-index is a leaf consumer (ADR-0011): it reuses `ledger-conway` decoding, `storage`'s off-heap
segments, `plutus-uplc` Data decoding (CIP-68 + DEX datums), and the N2C client
(`bean-index/build.gradle.kts`). Its on-disk footprint splits cleanly into two tiers:

- **The index — random-access mmap → SSD.** `storage.IndexSegment`
  (`storage/.../IndexSegment.java:37-55`) is a sorted off-heap key→value store: two mmap'd files per
  segment dir (`seg.idx` = sorted fixed 24-byte records, O(log n) binary search; `seg.dat` =
  key+value bytes); *"lookups touch only mmap'd OS pages, so heap does not scale with the entry
  count"*, and 64-bit `MemorySegment` offsets address files past 2 GiB. bean-index's
  `SegmentMatchStore` (`SegmentMatchStore.java:11-19`) holds the **settled** matches off-heap there,
  keyed by the 40-byte `(txId, ix)` ref, with a small in-memory overlay for the **recent (volatile)**
  blocks. Secondary segments (address, asset, output-ref, datum-hash) are the same shape. This is
  random-access and latency-sensitive ⇒ **SSD**.
- **The block store — large, append-mostly, sequential, rebuildable → HDD.** `storage.ImmutableDb`
  (`ImmutableDb.java:18-37`) is the append-only settled-chain store; records are
  `[blockNo, slot, hashLen, hash, hdrLen, header, bodyLen, body]`, and the in-memory indices hold
  **only a small `Entry` (hash + offsets/lengths), never the block bytes** — bytes are read from disk
  on demand. So heap stays bounded by block *count*, not chain *bytes* (the ADR-0006 off-heap goal).
  Bulky, sequential, and rebuildable from the chain ⇒ **HDD**.
- **The ledger projection — tiny, on-heap.** `LedgerProjection` keeps `pools` (poolId→VRF hash),
  `poolMetadata` (the SMASH anchor), `delegations`, `dreps`, `gov` + an undo journal
  (`LedgerProjection.java:51-58`) — *megabytes* (~3k pools on mainnet). **This is all that Workstreams
  A/C/E need;** the big match index is only required for **F** (handle/asset resolution), and **F can
  be pattern-scoped** to just the handle policy.

**Pattern-scoped index bounds the SSD.** bean-index supports Kupo's pattern grammar — `Pattern.java`:
`Any` (`*`), `Address`, `Payment`, `Stake`, `policy.name` (`Pattern.java:26-57`). Index `*`
(everything) only if you want a full explorer; otherwise scope to what the platform needs and the SSD
index stays at tens of GB, not the whole chain.

**Native access required (not pure-JDK).** Unlike the sentry apps, bean-index calls FFM downcalls for
the mmap segments and transitively pulls `crypto-ffi-sodium` (via `plutus-uplc`). It is on the
ADR-0008 allow-list (`scripts/check-native-access.sh:17-18`) and **must** launch with
`--enable-native-access=ALL-UNNAMED` and the crypto native libs on the loader path (see §5).

---

## 3. Block-store sourcing — the one design decision

bean-index reads blocks two ways (`BeanIndexMain.java`): **backfill** from an existing
`ImmutableDb` (`--immutabledb=<dir>`), and/or **live-follow** a relay (`--relay-host`). The
live-follow path feeds *the index only* — it does **not** itself persist an `ImmutableDb`. So a
persistent block store (needed for UtxoRPC `FetchBlock`, the Ogmios firehose, fast restart, and as
the chain-selection oracle) must be produced *for* it. Two options:

- **Option 1 — co-located chain-follower writes the `ImmutableDb` (recommended).** A bean node
  follows the chain and appends settled blocks to an `ImmutableDb` on the HDD; bean-index runs with
  `--immutabledb=<that dir>` to backfill + serve, and (optionally) `--n2c-socket=<node socket>` to
  proxy tx submit. The node is the chain-selection oracle for Workstream C.
  - **Memory caveat:** if that follower is the *validating* node (`node-app FullNodeMain`), its
    **on-heap UTxO** is the heavy item — `~8 GB` Preview/Preprod, `~16–24 GB` mainnet
    (cf. [central-deploy §2](bean-sentry-central-deploy.md)). That, plus bean-index, is comfortable
    for one small network on 64 GB but tight for mainnet.
  - **Open question to resolve before mainnet:** does `node-app` expose a **persist-only /
    no-validation follow** mode (the M1 "follow tip, persist raw blocks, no validation" capability)?
    If yes, the follower stays *light* (no on-heap UTxO) and mainnet fits easily. If only the
    validating path exists, mainnet is gated on either the **off-heap UTxO milestone (M6a)** or heap
    headroom — so **start Preview/Preprod** and revisit. *(Verify in `node-app`; do not assume.)*
- **Option 2 — bean-index live-follow only (lean).** `--relay-host=… --relay-port=… --relay-magic=…`,
  no `--immutabledb`. Lightest (index only, off-heap), but: no persistent block store ⇒ `FetchBlock`
  / firehose serve nothing, and a **cold start re-follows from the snapshot** (slow on mainnet). Fine
  for a pure pool/anchor/oracle role where block bytes aren't served.

**Recommendation:** Option 1, sized to Preview/Preprod first; treat mainnet as gated on the
persist-only-follow answer or M6a. **Sync the follower from genesis**
([ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)) so the `ImmutableDb` is the
full Byron→tip archive — the Mithril snapshot is only the fast-bootstrap fallback (snapshot-forward,
partial history; §0). Either way the **block store lives on the HDD**, the **index on the SSD**.

---

## 4. bean-index invocation — exact flags

From `BeanIndexMain.java` option parsing and runtime assembly:

| Flag | Default | Purpose |
|---|---|---|
| `--immutabledb=<dir>` | — (empty index) | backfill + back the block store from a settled `ImmutableDb` |
| `--relay-host=<host>` | off | enable live N2N follow |
| `--relay-port=<p>` | `3001` | relay port |
| `--relay-magic=<m>` | `2` (Preview) | network magic for the follow handshake |
| `--n2c-socket=<path>` | off | proxy `submitTransaction` → node LocalTxSubmission |
| `--n2c-magic=<m>` | `2` | N2C magic |
| `--kupo-port=<p>` | `1442` | Kupo HTTP surface |
| `--ogmios-port=<p>` | `1337` | Ogmios JSON-RPC |
| `--ogmios-ws-port=<p>` | `1338` | Ogmios WebSocket firehose |
| `--utxorpc-port=<p>` | `50051` | UtxoRPC (Connect JSON + protobuf) |
| `--rich-port=<p>` | `1443` | rich entity API — incl. `/handle/{name}?at_slot=<slot>` historical $handle resolution |
| `--leios` | off | enable the separate Leios object store and Leios API surfaces; canonical `QueryIndex` routes stay canonical-only |
| `--leios-store=rocksdb\|memory` | `rocksdb` | Leios object store backend; use `memory` only for tests and short dev runs |
| `--leios-dir=<dir>` | required for RocksDB | standalone RocksDB directory for Leios EB/vote/tx-ref/decode-rate/RB-cert rows |
| `--leios-relay-host=<host>` | off | enable the dedicated Leios N2N follower connection; it does not share the canonical chain-sync/block-fetch connection |
| `--leios-relay-port=<p>` | `3001` | Leios relay port |
| `--leios-relay-magic=<m>` | `2` | network magic for the Leios follower handshake |
| `--leios-retention-slots=<n>` | `0` | prune off-chain EB/vote/tx-ref/decode rows older than `highWaterSlot - n`; canonical RB cert rows remain rollback-coupled |
| `--anchor-archive-clickhouse=<url>` | off | stream `metadata_anchor` rows to Box A's ClickHouse (the live archive) |
| `--anchor-archive-jsonl=<file>` | off | alternative sink: append `metadata_anchor` rows as JSONL (for `load.sh`) |
| `--anchor-archive-db=<db>` | `sentry` | ClickHouse database for the anchor sink |
| `--anchor-archive-user` / `-password` | empty | ClickHouse creds (`X-ClickHouse-User`/`Key`) |
| `--anchor-blob-dir=<dir>` | `anchor-blobs` | content-addressed store for verified anchor blobs (swap for R2 at deploy) |
| `--anchor-reconcile-interval-sec=<n>` | `3600` | periodic full re-push of the anchor set to ClickHouse (self-heal a lost INSERT without a restart); `0` disables |

> **Off-chain metadata archive (Workstream E).** With an `--anchor-archive-*` sink set, bean-index
> folds each followed block into a `LedgerProjection` and archives every new pool / DRep / governance
> anchor — hardened fetch (SSRF/scheme/size/no-redirect), fail-closed `Blake2b-256` verify, a
> content-addressed blob, and a `sentry.metadata_anchor` row (OK/MISMATCH/UNFETCHABLE). Point
> `--anchor-archive-clickhouse` at **Box A's ClickHouse over the private vSwitch**; for production swap
> the local `FsBlobStore` (`--anchor-blob-dir`) for an R2-backed store. The historical `$handle` index
> is always on (served at `/handle/{name}?at_slot=`). **Syncing from genesis (the default, §0) captures
> every anchor from its first on-chain appearance** — full historical coverage. *Only* in the
> Mithril-snapshot fallback are pre-snapshot anchors invisible (the projection starts empty at the
> anchor); there, seeding the `LedgerProjection` from the snapshot's pre-snapshot pool/DRep/gov state is
> the follow-up that recovers them.

Run via the Makefile (inside the nix dev shell, since native access + crypto libs are needed):

```bash
nix develop -c make index-serve \
  INDEX_ARGS="--immutabledb=/srv/bean-index/preview/immutabledb \
              --relay-host=preview-node.play.dev.cardano.org --relay-port=3001 --relay-magic=2 \
              --kupo-port=1442 --ogmios-port=1337 --ogmios-ws-port=1338 --utxorpc-port=50051 --rich-port=1443 \
              --anchor-archive-clickhouse=http://box-a.vswitch:8123 --anchor-blob-dir=/srv/bean-index/preview/anchor-blobs"
# (Makefile: index-serve -> :bean-index:indexServe -PindexArgs=...)
```

Leios staged preview/testnet enablement:

```bash
nix develop -c make index-serve \
  INDEX_ARGS="--immutabledb=/srv/bean-index/preview/immutabledb \
              --relay-host=preview-node.play.dev.cardano.org --relay-port=3001 --relay-magic=2 \
              --leios --leios-store=rocksdb --leios-dir=/srv/bean-index/preview/leios \
              --leios-relay-host=<leios-preview-relay> --leios-relay-port=3001 --leios-relay-magic=2 \
              --leios-retention-slots=432000 \
              --kupo-port=1442 --ogmios-port=1337 --ogmios-ws-port=1338 --utxorpc-port=50051 --rich-port=1443"
```

Leios API surfaces are `GET /leios/*` on Rich REST and `queryLeios/*` on Ogmios JSON-RPC.
When `--leios` is absent, REST returns `404` for `/leios/*` and JSON-RPC returns `-32601`.
The live Leios follower uses provisional CIP-0164 mini-protocol IDs and must be re-pinned before
production deployment; keep first live runs to Preview/testnet Leios relays.

Before any remote Leios validation, produce a baseline canonical query-profile report and a current
no-`--leios` query-profile report from the same host/data snapshot, then run:

```bash
scripts/bean-index-query-profile-compare.sh \
  lode/reports/bean-index-query-profile/<baseline-run> \
  lode/reports/bean-index-query-profile/<current-no-leios-run> \
  lode/reports/bean-index-query-profile-compare/<comparison-run>
```

Remote evidence captured on 2026-07-01:

- Baseline:
  `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tbaseline-deployed-no-leios`
- Candidate:
  `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tcandidate-cf8b18c41-no-leios`
- Comparison:
  `/srv/bean-index/leios-readiness/reports/query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios`
- Result: `compared_routes=76`, `regressions=0`, `incomparable_routes=0`.

The remote profile used an isolated RocksDB directory under
`/srv/bean-index/leios-readiness/rocksdb-preview-profile-shared`; do not profile directly against
`/srv/bean-index/rocksdb/preview/current` while the public service is using it.

Operational note: on 2026-07-01 the public preview RocksDB service was found failing because the
live RocksDB projection manifest tip lagged the index tip. It was restored with a runtime systemd
override to `BEAN_BACKEND=lsm`; rebuild or repair the live RocksDB projection bundle before removing
that override or rebooting the host.

**Per-network magic / relay** (one instance each; give each its own ports + dirs):

| Network | magic | example relay | suggested port base |
|---|---|---|---|
| preview | `2` | `preview-node.play.dev.cardano.org:3001` | 1442 / 1337 / 1338 / 50051 / 1443 |
| preprod | `1` | `preprod-node.play.dev.cardano.org:3001` | 1452 / 1347 / 1348 / 50061 / 1453 |
| mainnet | `764824073` | a mainnet relay (e.g. `relays-new.cardano-mainnet.iohk.io:3001`) | 1462 / 1357 / 1358 / 50071 / 1463 |

> Point `--relay-host` at **public relays or a co-located node**, *not* at the bean-sentry agents —
> the sentries are capture-only and do not serve a relay.

### Retiring the external Koios dependency (authoritative pool tickers)

Pool **tickers/names** are off-chain (CIP-6/SMASH) — historically `config/sentry-clickhouse/pool-dim.mjs`
pulled them from **Koios** (mainnet/preprod only, a 3rd-party API). We **don't rely on it**: bean-index's
anchor archive (above) is the authoritative, self-contained source — it seeds **every** pool from the
snapshot PState and fetches + fail-closed-verifies each pool's CIP-6 doc into `sentry.metadata_anchor`,
for **all** networks, and the **periodic reconcile** keeps ClickHouse converged to it. `pool-dim.mjs` is
therefore **anchor-ONLY by default** — we don't let Koios *mask* anchor gaps (a missing ticker is an
honest signal to fix the anchor path, not something to paper over).

To run it:

1. **Enable `--anchor-archive-clickhouse` on ALL three** bean-index instances (not just preview), so
   `metadata_anchor` gains full coverage. The snapshot seed backfills pre-snapshot pools; the live follow
   keeps it current; the reconcile (`--anchor-reconcile-interval-sec`, default hourly) re-pushes the full
   set so a lost INSERT self-heals **without** a restart, and a ClickHouse outage can't kill the follow
   loop (the sink retains its batch + the reconcile re-sends). Verify coverage: `SELECT network, count()
   FROM sentry.metadata_anchor WHERE anchor_kind='pool' AND hash_verified='OK' GROUP BY network`
   ≈ registered-pool counts.
2. Run `pool-dim.mjs` as-is — it reads only `metadata_anchor` (its stderr prints `onchain=N koios=0`).
   **No external dependency.** `USE_KOIOS=1` is a manual emergency override only (e.g. to bridge a known
   anchor-coverage hole while it's fixed); using it shows up as a non-zero `koios=` count.

(End state: bean-index's `cnt/PoolDimFeed` could write `pool_dim` directly per-epoch, making the
`pool-dim.mjs` step itself optional — a further consolidation.)

---

## 5. Packaging & deploy

bean-index has **no `installDist`** (unlike the sentry apps); it is launched via the `indexServe`
JavaExec task (`bean-index/build.gradle.kts`) and **needs native libs** (FFM mmap + the
`crypto-ffi-sodium` deps pulled via `plutus-uplc`). Two deploy paths:

1. **Run inside the nix dev shell (simplest now):** `nix develop -c make index-serve INDEX_ARGS=…`.
   nix provides JDK 25 + the crypto libs on the loader path. Wrap each network in a systemd unit that
   execs `nix develop -c …` (Box B then needs nix installed, like Box A's validator).
2. **Self-contained bundle (recommended for ops):** mirror the node's `make dist` target
   ("self-contained, unzip-and-run node bundle"; see the `deployable-bundle-make-dist` approach)
   to produce a **bean-index bundle** (jars +
   `--enable-native-access` launcher + crypto dylibs/.so + bundled Temurin 25). This removes nix from
   Box B at runtime. **Action:** add a `make index-dist` (or extend `dist`) target — small follow-on,
   tracked separately. The pure-JDK sentry `installDist` recipe does **not** apply here because of the
   native deps.

NixOS option: extend `nixosModules.bean-sentry` (or a sibling `bean-index` module) with one unit per
network, paralleling the central-deploy module's `agents.<network>` pattern
([central-deploy §1](bean-sentry-central-deploy.md)) but with `--enable-native-access` + crypto libs.

**systemd (one unit per network), `Restart=on-failure`:**

```ini
# /etc/systemd/system/bean-index-preview.service
[Service]
WorkingDirectory=/opt/bean-index            # the unpacked bundle, or the repo for nix
ExecStart=/opt/bean-index/bin/bean-index \
  --immutabledb=/srv/bean-index/preview/immutabledb \
  --relay-host=preview-node.play.dev.cardano.org --relay-port=3001 --relay-magic=2 \
  --kupo-port=1442 --ogmios-port=1337 --ogmios-ws-port=1338 --utxorpc-port=50051 --rich-port=1443
Environment=JAVA_TOOL_OPTIONS=-Xmx3g        # index heap is modest; the bulk is off-heap/mmap
Restart=on-failure
RestartSec=5
# the launcher must pass --enable-native-access=ALL-UNNAMED (bundle launcher or JDK_JAVA_OPTIONS)
```

---

## 6. Resource budget (64 GB · 4c/8t)

| Component | Memory | Notes |
|---|---|---|
| bean-index (per network) | `-Xmx ~2–4 GB` heap | bulk is off-heap mmap (page-cache) + on-disk; heap holds the volatile overlay + projection |
| Chain-follower (Option 1) | `~8 GB` Preview/Preprod, `~16–24 GB` mainnet **if validating** | the heavy item; light if a persist-only follow exists (§3) |
| ZFS ARC (HDD, if ZFS) | **cap `zfs_arc_max`** (e.g. 4–8 GB) | else ARC will claim most RAM and fight the JVMs (§7.5) |
| OS + page cache | leave generous free RAM | the mmap index + block reads ride the page cache — free RAM *is* the index cache |

Preview + Preprod bean-index + light followers fit easily. Mainnet's pressure is the *follower's*
on-heap UTxO (Option 1 validating) — that, not bean-index, is the thing to watch.

---

## 7. Filesystem & disk layout (research + recommendation)

> **WebSearch was largely unavailable at authoring** (US-only, returned errors); the OpenZFS ARC
> page was fetched (see References). The recommendations rest on the code's verified I/O profile (§2)
> plus established filesystem engineering. Operator should sanity-check against the cited docs.

### 7.1 The two access patterns (from the code)
- **Index (SSD):** mmap, **random** read of sorted segment files; segments are *built once* (streamed
  + sorted) then read-mostly; compaction rewrites whole segments. Latency-sensitive. (`IndexSegment`,
  `SegmentMatchStore` — §2.)
- **Block store (HDD):** **append-mostly, sequential** writes; reads pull whole header/body by offset;
  large; **rebuildable**. (`ImmutableDb` — §2.)

### 7.2 RAID
- **SSD: mdadm RAID1** across the two 480 GB drives → ~480 GB usable, survives one SSD failure. The
  OS + index are not minute-rebuildable, so they get the mirror.
- **HDD: single disk, no RAID.** Rebuildable-only data (block store). We want **bit-rot *detection*** —
  repair comes from re-sync, not redundancy.

### 7.3 SSD filesystem — recommend **XFS** (ext4 acceptable)
| FS | Verdict for the mmap index |
|---|---|
| **XFS** ✅ | Mature, excellent large-file + highly-concurrent allocation; no CoW ⇒ no mmap fragmentation; the standard choice for DB-like random I/O. **Recommended.** |
| ext4 ✅ | Rock-solid, low overhead, fine mmap; simpler. Acceptable alternative; XFS edges it on concurrency/large files. |
| ZFS ❌ | CoW fragments mmap'd, randomly-updated files; **ARC competes with the JVM heaps** on a 64 GB box. Wrong tool for the latency-sensitive index. |
| btrfs ❌ | CoW; DB/mmap files need `nodatacow`, which **disables checksums** — you lose the only reason to pick it. |
Redundancy is already covered by RAID1, so the SSD doesn't need FS-level checksums.

### 7.4 HDD filesystem — recommend **ZFS (lz4)**, btrfs (zstd) as the lighter alternative
The HDD is a single, non-redundant disk holding large, rebuildable, compressible CBOR. The deciding
features are **bit-rot detection** and **compression**:
| FS | Verdict for the block store |
|---|---|
| **ZFS (lz4/zstd)** ✅ | Checksums + `scrub` **detect** bit-rot on a single disk (repair needs redundancy, but here we *detect → re-sync*, which fits the rebuildable model). `lz4`/`zstd` compression materially extends 6 TB on compressible CBOR. Snapshots ease backup. **Recommended — but cap ARC (§7.5).** Optional `copies=2` gives limited single-disk self-heal at 2× space (likely not worth it on rebuildable data). |
| btrfs (zstd) ✅ | Also gives data checksums + compression, and uses the **page cache (no separate ARC)** — so it avoids the RAM contention. Its CoW weakness (random-write/DB fragmentation) barely matters for an append-mostly block store. **Pick this to avoid ZFS/ARC tuning.** |
| XFS | Simple + fast for large sequential files, but **no checksums, no compression**. The no-frills fallback if you want to avoid both ZFS and btrfs; you forgo rot-detection (acceptable only because the data is rebuildable). |
| ext4 | As XFS, less suited to very large single files. Not recommended here. |

### 7.5 ARC vs JVM memory (if ZFS on the HDD)
OpenZFS's ARC defaults are *"a worst case estimate"* and will claim large RAM unless bounded; set
`zfs_arc_max` (and optionally `zfs_arc_min`) to **reserve memory for the JVMs** — both are tunable
live without a reload (OpenZFS Module Parameters, cited). On this 64 GB box shared with the
follower + per-network bean-index JVMs, **cap `zfs_arc_max` to ~4–8 GB**. btrfs sidesteps this
entirely (page-cache, no ARC).

### 7.6 Mount options · swap · LVM
- **SSD (XFS):** `noatime`, periodic `fstrim` (a weekly `fstrim.timer` over continuous `discard`),
  default inode/alloc settings.
- **HDD (ZFS):** `atime=off`, `compression=lz4` (or `zstd` for more ratio at more CPU),
  `recordsize=1M` (large sequential block reads/writes), `xattr=sa`. (btrfs equivalent:
  `noatime,compress=zstd:3`.)
- **Swap:** a **small** swap (4–8 GB) on the SSD-RAID1 with **`vm.swappiness=1`** — swapping JVM heap
  or hot mmap pages is latency death, so keep it as an OOM *safety valve* only, not a working tier.
  (zram is an alternative but adds little on a server with bounded heaps.)
- **LVM:** **no.** mdadm gives the SSD mirror; ZFS is its own volume manager for the HDD. LVM would
  add a layer without benefit for this fixed layout.

### 7.7 Hetzner `installimage` + final layout
`installimage` provisions the **OS on the SSD-RAID1** (ext4/XFS/btrfs natively); **ZFS on the HDD is
created post-install** from the rescue system (`installimage` does not create zpools). List **only the
two SSDs** for the RAID so the 6 TB HDD is left untouched:

```
# installimage config (SSDs only in the RAID; HDD handled post-install)
DRIVE1 /dev/sda            # 480 GB Datacenter SSD
DRIVE2 /dev/sdb            # 480 GB Datacenter SSD
SWRAID 1
SWRAIDLEVEL 1
BOOTLOADER grub
HOSTNAME bean-index-fsn1
PART /boot ext3  1G
PART swap  swap  8G
PART /     xfs   all       # root + /srv on the RAID1 SSD (XFS); index lives under /srv/bean-index
# /dev/sdc (6 TB HDD) intentionally omitted — formatted after first boot
```
Post-install (from the booted system), create the ZFS pool on the HDD and the per-network datasets:
```bash
zpool create -o ashift=12 -O atime=off -O compression=lz4 -O recordsize=1M tank /dev/sdc
zfs create tank/preview && zfs create tank/preprod          # (+ tank/mainnet later)
# zfs set copies=2 tank/<net>   # optional: limited single-disk self-heal at 2× space
# then: zfs set zfs_arc_max via /etc/modprobe.d/zfs.conf  → options zfs zfs_arc_max=6442450944
```

**Recommended final layout**

| Device | RAID | FS | Mount | Purpose | Key opts |
|---|---|---|---|---|---|
| 2× 480 GB SSD | mdadm **RAID1** | **XFS** | `/` (+ `/srv/bean-index/<net>/index`) | OS + mmap index segments (random, latency-sensitive) | `noatime`, weekly `fstrim` |
| 1× 6 TB HDD | none (single) | **ZFS** (lz4) | `/srv/bean-index/<net>/immutabledb` → `tank/<net>` | settled block store (large, sequential, **rebuildable**) | `atime=off compression=lz4 recordsize=1M`, capped ARC |
| (swap) | RAID1 | swap | — | OOM safety only | `vm.swappiness=1` |

**Considered & rejected:** ZFS on the SSD (CoW mmap fragmentation + ARC vs JVM RAM); btrfs for the
index (needs `nodatacow` → loses checksums); LVM (no benefit over mdadm + ZFS); a single big ZFS pool
spanning SSD+HDD (mixes random/sequential tiers and forces ARC on the index path); RAID over the HDD
(only one HDD, and the data is rebuildable so the mirror is better spent on the SSDs).

---

## 8. Bring-up order

1. **`installimage`** → SSD-RAID1, root XFS, small swap (config above). First boot.
2. **ZFS on the HDD** → `zpool create tank …`, `zfs create tank/<net>`, set `zfs_arc_max`
   (`/etc/modprobe.d/zfs.conf`), reboot or reload. Create `/srv/bean-index/<net>/{index,immutabledb}`
   (index on `/`, immutabledb on `tank/<net>`).
3. **Runtime:** install nix (Option 1) **or** drop the self-contained bundle (Option 2, §5). Confirm
   the launcher passes `--enable-native-access=ALL-UNNAMED` and finds the crypto libs.
4. **Build the block store from genesis (default):** run the chain-follower from genesis so it writes
   the **full** `tank/preview/immutabledb`
   ([ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md); Preview ≈ ~11 min,
   mainnet node sync ≈ ~55 min). *Fast-bootstrap fallback only:* `make snapshot NETWORK=preview`
   (Mithril) → a snapshot-forward store with **no pre-snapshot history** (pools/forks/anchors/mint
   start blank at the anchor) — use it solely to stand a box up quickly or recover. [§3 Option 1]
5. **Start bean-index (preview)** as a systemd unit (§5) → `--immutabledb=/srv/bean-index/preview/immutabledb`
   + live-follow. Watch the backfill log (`[bean-index] backfilled N blocks; tip=…`).
6. **Verify** with `make index-soak IMMUTABLE=… OUT=…` (the oracle UTxO cross-check).
7. **Wire to Box A:** private vSwitch; emit `pool_dim` + `metadata_anchor` to A's ClickHouse; expose
   the oracle + entity API to A's forktracker / the public serving layer via caddy.
8. **Add Preprod, then Mainnet** (mainnet gated on §3's persist-only-follow / heap answer).

---

## 9. Watch list

- **Follower heap (Option 1) on mainnet** — the on-heap UTxO is the real memory risk; resolve the
  persist-only-follow question (§3) before mainnet, or wait for off-heap UTxO (M6a).
- **SSD index growth** — bounded by the **pattern scope** (§2). Measure on Preprod for a week; if a
  full-`*` explorer index is wanted, that's when SSD pressure becomes real (move segments to the HDD
  with a perf cost, or add NVMe).
- **`zfs_arc_max`** — confirm it's capped; otherwise ARC starves the JVMs.
- **ZFS scrub** — schedule a periodic `zpool scrub tank`; a checksum error on the (non-redundant) HDD
  ⇒ **re-sync that block range** from chain/R2 (detect-and-rebuild, as designed).
- **HDD capacity & compression ratio** — `zfs list -o name,used,compressratio`; 6 TB × ratio is years
  of snapshot-forward blocks per network, but monitor on mainnet.

---

## References

- Fetched live: **OpenZFS — Performance & Tuning / Module Parameters** (`zfs_arc_max`/`zfs_arc_min`
  bound ARC; defaults are a worst-case estimate; live-tunable):
  https://openzfs.github.io/openzfs-docs/Performance%20and%20Tuning/Module%20Parameters.html
- Authoritative further reading (WebSearch was unavailable at authoring — consult directly):
  OpenZFS docs (checksums/scrub/`copies`) https://openzfs.github.io/openzfs-docs/ ·
  XFS https://xfs.wiki.kernel.org/ · ext4 https://www.kernel.org/doc/html/latest/filesystems/ext4/ ·
  btrfs https://btrfs.readthedocs.io/ · Arch Wiki (ZFS / installimage parallels)
  https://wiki.archlinux.org/title/ZFS · Hetzner installimage
  https://docs.hetzner.com/robot/dedicated-server/operating-systems/installimage/
- In-repo: ADR-0006 (off-heap storage), ADR-0011 (bean-index), ADR-0008 (native-access),
  `bean-sentry-central-deploy.md`, `bean-sentry-intelligence-platform.md`,
  `bean-sentry-enrichment-design.md`; code: `storage/.../IndexSegment.java`, `.../ImmutableDb.java`,
  `bean-index/.../SegmentMatchStore.java`, `.../BeanIndexMain.java`, `Makefile`.
