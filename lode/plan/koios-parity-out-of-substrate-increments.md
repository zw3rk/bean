---
type: Plan
title: "Koios parity — the 6 out-of-substrate endpoint increments"
---

# Koios parity — the 6 out-of-substrate endpoint increments

> **STATUS — ALL IMPLEMENTED (2026-06-29).** A, B, C, D, E are landed, tested, and on master. The six
> endpoints (`address_list`, `account_list`, `account_updates`, `account_update_history`,
> `epoch_block_protocols`, `tx_outs_epoch`) are served by bean-index Rich routes and flipped to served
> in the parity manifest — combined stack **75→81**, feasible backlog stays **0**. Full bean-index
> suite **842 green**; parity suite **0 fail / 0 todo**. The per-increment checklists below are the
> record of what shipped. As-built scope notes: `epoch_block_protocols` (D) captures the header
> version on **both** the live-follow N2N path and the from-genesis fold (`BlockView.header`); the
> `EpochSlots` epoch→slot map is accurate for **Shelley+** epochs; the optional RocksDb backend's
> `address_list`/`account_list` sorts in memory (the production OffHeap path streams). These are
> documented as-built notes, not gaps.

**Status:** Implemented. Code-grounded plan, derived from the
[Koios parity roadmap](koios-parity-roadmap.md) and the
[ADR-0031 addendum](../decisions/0031-koios-parity-ledger-reward-state.md) (which classified these
six as `feasible: no` — chain-derivable in principle, but each needing a **new** index/iterator the
current substrate does not have). **Date:** 2026-06-29.

## What this covers

The post-implementation parity backlog is **0** (75/102 served). These six remain `feasible: no` —
they are **not silent gaps**, they are deliberate "build the dedicated index only on a concrete
product need" deferrals. This plan makes each one an actionable, independently-shippable increment
with a step-by-step checklist, so any one can be picked up and finished without re-discovery.

| # | Koios endpoint(s) | Increment | Effort |
|---|---|---|---|
| A | (shared) | **Paging contract** for Rich list routes (KP-6.1) | S |
| B | `address_list`, `account_list` | **Distinct-key iterator** over the by-address / by-stake stores | M |
| C | `account_updates`, `account_update_history` | **Account cert-event index** (reg/dereg/deleg event log) | L |
| D | `epoch_block_protocols` | **Header proto-version index** + per-epoch aggregation | L |
| E | `tx_outs_epoch` | **By-slot output index** + epoch→slot range scan | M |

A and B are coupled (B needs A); C/D/E are independent. Each increment, when it lands, flips its
manifest entries from `feasible: "no"` → served and ratchets the `make koios-parity` floor.

## Shared patterns (learned from WS-1..WS-4 — reuse verbatim)

These six follow two patterns already proven in the landed work; cite them, don't reinvent:

- **Read-only derivation (no new store)** — add a method to `QueryIndex` with a `default` empty body,
  override in the **four** backends (`InMemoryIndex`, `OffHeapIndex`, `LayeredLsmIndex`, `RocksDbIndex`),
  serve from `EntityApi`/`RichHttpServer`. *(WS-4 `forEachMetadata` is the template.)*
- **New indexed fact (new store)** — add an `IndexMutation` variant, emit it from `BlockProjector`,
  apply it in `InMemoryIndex` (undo-journalled) + `OffHeapIndex` (LSM `MergePolicy`) + `RocksDbIndex`
  (new column family, **bump `SCHEMA_VERSION`** + the test's `CF_NAMES`), add a codec in
  `IndexCodecs`, merge base∪overlay in `LayeredLsmIndex`, expose via `QueryIndex`. *(WS-3 mint history
  is the template — `ApplyMint`/`mintHistory`.)*

Every increment ends with: **+/- and regression tests** (route test via `RichHttpServer` over
`InMemoryIndex`; a backend-equivalence assertion; a rollback regression where a store is involved),
update `cloud/sentry-api-cf/test/{bean-index,koios}-parity*.ts` (flip the entry, ratchet the floor),
`nix develop -c gradle :bean-index:test`, then commit + integrate per the worktree-checkpoint flow.

---

## Increment A — Paging contract for Rich list routes (KP-6.1)

**Why:** `address_list`/`account_list`/`tx_outs_epoch` enumerate unbounded sets; serving them safely
needs a bounded, resumable page. Define it once.

**Design:** cursor paging over a **sorted** key space (the LSM/index key order is unsigned-byte
ascending — see `LsmSortedStore.entries()` → `SortedMerge`). Query params on the Rich route:
- `?limit=<n>` (default 100, hard max e.g. 1000),
- `?after=<hex>` (exclusive cursor = the last key of the previous page; omitted = from the start).

Response: a JSON object `{ "items": [...], "next_cursor": "<hex>"|null }` (`next_cursor` null when the
page is the last). Cursor paging (not offset) because it is O(1)-resumable and stable under concurrent
ingest, and the key order is already sorted.

### Steps
- [ ] **A.1** Add a small `Page` helper in `bean-index/.../http/` (parse `limit`/`after` from the
  `HttpExchange`; clamp `limit`; hex-decode `after`). Mirror the existing `RichHttpServer` query-param
  helpers (`longQuery`, `intQuery`, `queryParam`).
- [ ] **A.2** Decide the envelope shape and document it (a `lode/research/` note or inline Javadoc) so
  every list route is consistent. Add it to ADR-0032's "Koios field names" convention (Koios uses the
  `Range` header + `limit`/`offset`; we expose cursor params but keep Koios-recognisable field names).
- [ ] **A.3** Unit test the `Page` helper (limit clamping, bad `after` → 400, empty/last-page cursor).

**Done when:** the helper exists + is tested; no route yet (B/E consume it).

---

## Increment B — Distinct-key iterator → `address_list`, `account_list` (KP-6.2 / KP-6.3)

**Why:** these are the distinct **keys** of the by-address (`byAddress`) and by-stake (`byStakeCred`)
multimaps. Whole-chain `allMatches()` would OOM; a **paged distinct-key iterator** streams them.

**Key fact:** `LsmSortedStore.entries()` returns entries in **sorted key order**, so distinct keys are
*consecutive* — a page is "advance past `after`, emit distinct keys until `limit`, return the last as
`next_cursor`". `distinctKeyCount()` exists for a total. RocksDb keys are also sorted (CF scan);
InMemory needs a sorted view of the keyset.

### Steps
- [ ] **B.1** Add to `QueryIndex` (default-empty, like `forEachMetadata`):
  `List<byte[]> distinctAddresses(byte[] afterOrNull, int limit)` and
  `List<Credential> distinctStakeCredentials(byte[] afterOrNull, int limit)` — or a single generic
  `pageDistinctKeys(Store store, after, limit)`; return the page of keys (caller derives the cursor
  from the last key). Keep it on the read interface only.
- [ ] **B.2** Implement in the four backends:
  - `InMemoryIndex`: a `TreeMap`/sorted view over `byAddress.keySet()` (or sort-on-demand); seek past
    `after`, take `limit`.
  - `OffHeapIndex`: iterate `byAddress.entries()`, skip-while `key <= after`, collect distinct keys
    until `limit`.
  - `LayeredLsmIndex`: merge the base + overlay distinct-key streams (k-way, dedupe).
  - `RocksDbIndex`: `RocksIterator.seek(after)` on `Cf.BY_ADDRESS`, walk distinct `variablePrefix`
    keys until `limit`.
  Add the same for `byStakeCred` (account_list).
- [ ] **B.3** `EntityApi.addressList(after, limit)` / `accountList(after, limit)`: map keys → bech32
  (address / `stake1…` via `Addresses`/`CardanoAddress`), wrap in the **A** envelope.
- [ ] **B.4** `RichHttpServer` routes `GET /addresses`, `GET /accounts` (using the `Page` helper).
- [ ] **B.5** Tests: a route test (seed N addresses across 2 blocks; assert page size, `next_cursor`
  resumes without overlap/gap, last page `next_cursor: null`); a backend-equivalence assertion
  (InMemory vs OffHeap same page for the same cursor); negative (bad `after` 400).
- [ ] **B.6** Manifest: flip `/address_list`, `/account_list` to `rich` `partial` (paged), ratchet the
  floor.

**Effort:** M (read-only, no new store; the distinct-key iteration across 4 backends is the work).

---

## Increment C — Account cert-event index → `account_updates`, `account_update_history` (KP-6.6)

**Why:** Koios `account_updates` = the reg/dereg/deleg/withdrawal **events** per stake account.
`LedgerProjection` folds these certs into *current* delegation **state** (served via `account_info`),
but keeps **no event log**. Certs are **not** in the index path today (`BlockProjector` emits no cert
mutation; `IndexMutation` has no cert variant). So this needs the **new-store** pattern, fed from certs.

**Data model:** a per-credential append-only event store —
key `stakeCredKey ++ slot ++ seq`, value `(type, slot, txId, poolId?/drep?)` where
`type ∈ {registration, deregistration, delegation}`. (Withdrawals need reward state → out of scope,
note it.)

### Steps
- [ ] **C.1** `IndexMutation.PutAccountUpdate(Credential stake, byte type, long slot, byte[] txId, byte[] target)`
  (`target` = pool id for delegation, empty otherwise). Defensive-copy byte[]s (compact ctor), as
  `ApplyMint` does.
- [ ] **C.2** `BlockProjector`: in the valid-tx branch, walk `tx` certificates and emit a
  `PutAccountUpdate` for each `Cert.RegStaking` / `Cert.UnRegStaking` / `Cert.DelegStaking` /
  `Cert.RegDeleg`. **Note:** `BlockProjector` currently does not read `tx.certs()` — confirm the
  `Transaction` cert accessor and thread it (this is the one genuinely new ingest hook).
- [ ] **C.3** New store across the four backends (WS-3 template):
  - `InMemoryIndex`: `Map<Credential, List<AccountUpdate>>` + undo (pop last on rollback).
  - `OffHeapIndex`: `LsmSortedStore accountUpdates` (`MergePolicy.KeepAll`), keyed by `credKey(stake)`.
  - `RocksDbIndex`: `Cf.ACCOUNT_UPDATES` (**bump `SCHEMA_VERSION` 2→3 + add to the test `CF_NAMES`**),
    keyed by `variablePrefix(credKey) ++ slot ++ txId`.
  - `LayeredLsmIndex`: base∪overlay merge, sorted by slot.
- [ ] **C.4** `IndexCodecs.encodeAccountUpdate/decodeAccountUpdate` (mirror `encodeMintEvent`).
- [ ] **C.5** `QueryIndex.accountUpdates(Credential)` (default empty + 4 overrides).
- [ ] **C.6** `LedgerEntityApi` (Tier-2, but the data is index-side here) or `EntityApi`:
  `accountUpdates(stakeCred)` → JSON array (action, slot, tx_hash, target). `account_update_history`
  is the same data (Koios's non-deprecated alias) — one method, two manifest entries.
- [ ] **C.7** `RichHttpServer` route `GET /account/{stake}/updates`.
- [ ] **C.8** Tests: seed reg→deleg→dereg across slots; assert ordered events + a **rollback
  regression** (roll back the dereg → event drops); backend equivalence; negative (unknown account →
  empty).
- [ ] **C.9** Manifest: `/account_updates`, `/account_update_history` → `rich` `partial` (events;
  withdrawals still need reward state), ratchet the floor.

**Effort:** L (new store across 4 backends + the new cert ingest hook + schema bump).

---

## Increment D — Header proto-version index → `epoch_block_protocols`

**Why:** Koios `epoch_block_protocols` = the count of blocks per `(protocol_major, protocol_minor)`
within an epoch. The block header carries the protocol version (Conway `header_body` 10-field array),
but the index ingest path (`IngestBlock` → `BlockProjector`) **does not thread it in** — `IngestBlock`
carries decoded transactions, not the header proto version.

**Two sub-parts:** (1) capture the header proto version at ingest; (2) aggregate per epoch using
`EpochBoundaries.epochOf(slot)`.

### Steps
- [ ] **D.1** Thread the header protocol version into ingest: add `int protocolMajor, int protocolMinor`
  (or a `ProtocolVersion`) to `IngestBlock` (or a sibling per-block fact), populated where blocks are
  decoded for the index (the N2N follow / from-genesis fold path that builds `IngestBlock`). Confirm
  the header decode (`network-protocols` block-fetch `BlockHeader` / the Conway header_body) exposes
  the version.
- [ ] **D.2** `IndexMutation.PutBlockProtocol(long slot, int major, int minor)` (or fold into a
  block-level fact) + `BlockProjector` emits it once per block.
- [ ] **D.3** Store: a compact per-(major,minor) counter is cheap, but per-epoch needs the slot→epoch
  map. Simplest heap-safe store: `LsmSortedStore blockProto` keyed by `epoch(8B) ++ major ++ minor`,
  `MergePolicy.Accumulate(SUM)` (a count). Compute `epoch = EpochBoundaries.epochOf(slot)` at apply
  time — **but the index has no `EpochBoundaries`** (it doesn't know the network); inject the
  slot→epoch function (from genesis) into the index, or key by slot and aggregate at query time.
  Prefer **inject `LongUnaryOperator slotToEpoch`** into the index at construction (from `BeanIndexMain`
  genesis), keep the store keyed by epoch. 4-backend store + codec as usual.
- [ ] **D.4** `QueryIndex.blockProtocols(long epoch)` (default empty + 4 overrides) → list of
  `(major, minor, count)`.
- [ ] **D.5** `EntityApi`/route `GET /epoch/{epoch}/block-protocols`.
- [ ] **D.6** Tests: seed blocks across an epoch boundary with two proto versions; assert per-epoch
  counts; rollback regression; backend equivalence. Negative: an epoch with no blocks → empty.
- [ ] **D.7** Manifest: `/epoch_block_protocols` → `rich` `covered`, ratchet the floor.

**Effort:** L (the header-version ingest threading is the hard part — it touches the follow/fold paths,
not just the index).

---

## Increment E — By-slot output index → `tx_outs_epoch`

**Why:** Koios `tx_outs_epoch` = every tx output created in an epoch. The index holds all outputs
(`Match`/`createdBy`) but has **no by-slot output index** and no epoch→slot map; a full scan would be
unbounded. Use `EpochBoundaries.firstSlotOf(epoch)..firstSlotOf(epoch+1)` for the range + a by-slot
output index + the **A** paging.

### Steps
- [ ] **E.1** Decide the index: outputs are keyed by `OutputRef` (tx-id+index); add a `bySlot` index
  `slot → refKey*` (`MergePolicy.KeepAll`), emitted in `BlockProjector.projectCreateOutput`. (Or:
  reuse the existing `IndexPoint`/`createdAt` on `Match` + a slot→ref secondary index.) 4-backend
  store + codec.
- [ ] **E.2** `QueryIndex.outputsBySlotRange(long fromSlot, long toSlot, byte[] after, int limit)` —
  page the refs in the slot range, resolve to `Match`. (Cap heap by streaming + the A page.)
- [ ] **E.3** Inject `slotToEpoch`/`firstSlotOf` (genesis) so the route accepts an `epoch` and maps to
  the slot range (shares D.3's injected epoch function — do D and E together).
- [ ] **E.4** `EntityApi`/route `GET /epoch/{epoch}/tx-outs` (paged via **A**).
- [ ] **E.5** Tests: seed outputs across an epoch boundary; assert only the epoch's outputs, paged;
  backend equivalence; rollback regression; negative (empty epoch).
- [ ] **E.6** Manifest: `/tx_outs_epoch` → `rich` `partial` (paged), ratchet the floor.

**Effort:** M–L (new by-slot store; shares the genesis epoch-map plumbing with D).

---

## Sequencing & shared plumbing

1. **A** first (paging contract) — B and E consume it.
2. **B** (address_list/account_list) — pure read-only, lowest risk; good first real increment.
3. **C** (account cert events) — independent; the first to add a cert ingest hook.
4. **D + E together** — both need the **injected `slotToEpoch`/`firstSlotOf`** from genesis into the
   index; build that plumbing once (a `LongUnaryOperator`/`EpochBoundaries` handle passed to the index
   constructor in `BeanIndexMain`), then D and E layer on it.

**Cross-cutting for every increment:** each new `QueryIndex` method gets a default + 4 overrides; each
new store bumps `RocksDbIndex.SCHEMA_VERSION` and the test `CF_NAMES`; each ships +/- and regression
tests; each flips its manifest entry from `feasible: "no"` → served and bumps the
`koios-parity-stack.test.ts` floor (`served >= N`, `trueBacklog === 0` stays). Land each on its own
worktree, rebase + ff into master per the checkpoint flow.

## Decision gate (per ADR-0031 addendum)

These are **opt-in increments**, built only on a concrete product need. Order of likely value:
**C** (account activity — real wallet/explorer use) > **B** (address/account directories) > **D/E**
(epoch analytics — niche). Reassess before starting each; none blocks the 75/102 + 0-backlog parity
status already achieved.
