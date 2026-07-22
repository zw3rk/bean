---
type: Plan
title: Network fork visibility — sentry tip, active fork-check, a network-analysis CLI, and sentry-oracle adoption
date: 2026-07-22
---

# Network fork visibility & sentry-oracle adoption

## Why this exists

Two things collided:

1. A friend's fork-checker polls our **sentries** and always gets **block-height 0**, and
   concluded "the N2N/N2C protocols don't permit detecting forks." That conclusion is **false** —
   see the framing correction below — but the *sentries returning 0* is a real, fixable gap.
2. We just closed a **~512-block leios private fork** RCA
   ([[../research/consensus/2026-07-21-leios-512-block-fork-rca.md]]). The producer's *own* node is a
   poor fork oracle **precisely because it forks** — its "local canonical" was its own fork. We need a
   fork oracle that does **not** depend on the node under test.

The strategic payoff (last phase): the **sentry fleet is a better adoption oracle than either bean's
own node or the laggy external explorers (Koios/KleioScan)** — many passive observers, real-time,
internal, and it works for leios where there is no Koios. So the same visibility work that answers the
friend's question can also **replace the external adoption check** in the forge tracker/PDF.

## Framing correction (foundational — get this right first)

**"N2N/N2C can't detect forks" is FALSE.** It is true *only* for a **height-only** comparison. The
ChainSync tip is `[point, blockNo]` where `point = [slot, hash]` — it carries the full 32-byte header
**hash** (`network-protocols/.../protocols/Point.java:26` = `Point(long slotNo, byte[] hash)`,
`Tip.java` = `Tip(Point, long blockNo)`; decoded at `chainsync/ChainSync.java:233-256`). A fork is
**same `blockNo`, different `hash`**. That is fully observable over N2N.

The belief is a false-negative artifact of *our own tooling*: `RelayHealthCheck.probe` reads the reply
tip but keeps only `f.tip().point().slotNo()` (`RelayHealthCheck.java:112`) and the fleet aggregator
compares slots only — hash-blind. The protocol has what we need; our poller throws it away. Phase 1
(#2) fixes exactly that.

## The layers

```
L0  tip visibility        relays serve real tip (done) · sentries = #1 (Phase 1)
L1  active fork-check      poll relay/sentry ChainSync tips, same-blockNo≠hash = fork · #2 (Phase 1)
L2  passive fork oracle    block_header_seen → ForkTracker → /v1/forks (ALREADY BUILT)
L3  network-analysis CLI   fork-check · diverge · am-i-forked · adoption (Phase 2)
L4  sentry-oracle adoption replace Koios/KleioScan in the forge tracker/PDF (Phase 3 — the payoff)
```

---

## Phase 1 — implemented now (two independent subagents)

### #1 — sentries carry the current tip

**Root cause (by construction):** `SentryInbound` mounts a real ChainSync server over an
`EmptyChainReader`, whose `tip()` returns `new Tip(Point.ORIGIN, 0)` (`SentryInbound.java:124`,
`EmptyChainReader.java:39`). The sentry *sees* every header (`CaptureFollow.emitHeaderSeen`) but keeps
no tip — its only state is LRU seen-hash caches (`CaptureState`).

**Fix (~30–50 lines):** a monotone best-tip holder (`AtomicReference<Tip>`, max by `blockNo`) on the
shared `CaptureState`, updated in the single header choke point `CaptureFollow.emitHeaderSeen`, read by
a new `BestSeenTipReader` that replaces `EmptyChainReader` at `SentryInbound.java:124` (serves the tip,
still serves no blocks).

**Honest semantics (documented in javadoc):** the sentry's advertised tip = the **highest block it has
seen across all its peers** — a network-tip/liveness proxy, **not** an adopted-chain tip (a sentry
follows many peers and sees *every* branch, so its single advertised hash is noisy for fork detection).
For authoritative active fork detection prefer the **relays** (each follows one chain); for real fork
detection prefer the **passive oracle** (L2). #1's value: the friend's poller stops seeing 0 and gets a
real, roughly-current height (liveness + "the network is at ~N").

### #2 — `relay-fork-check` (active, hash-aware)

Keep the tip **hash + blockNo** the ChainSync tip already delivers (stop discarding them at
`RelayHealthCheck.java:112`); add `tipHash`/`tipBlockNo` to `Result` + `RelayFleetHealthMain.HealthRow`
(append columns, don't reorder the TSV wire). Add a **pure** `detectForks(rows)`: group reachable rows
by `(net, blockNo)`; **≥2 distinct non-empty `tipHash` at one blockNo = fork**, mapping hash→regions.
`--aggregate` prints a `⑂ FORK` section and exits non-zero when a fork is found; a `relay-fork-check`
make target is the discoverable entry point. **Out of scope here:** the prev-hash divergence walk
(finding the common ancestor) — that is the CLI's job (Phase 2).

Because the target spec is `net:host:port:magic`, this same tool can be pointed at **external** nodes
(Musashi SPOs, preview relays), so it answers *"are we forked vs the network?"*, not only *"is our own
fleet internally consistent?"*.

---

## Phase 2 — the ACTIVE network-fork CLI (`NetworkForkMain`; self-contained)

**Scoping finding (verified):** `diverge` (walk two branches back by `prev_hash` to a common ancestor)
is **NOT feasible over the wire**. A `Point` is `[slot, hash]` (`Point.java:27`) and there is **no
hash-only fetch** — `BlockFetchClient.fetchRange(from,to)` needs full Points at both ends, and ChainSync
`RollBackward` is server-driven only (no client-requestable backward step). So a bare `prev_hash` cannot
be resolved to its parent's slot. The only wire path is *forward* reconstruction from a known low point
(heavy, and impossible for two arbitrary relays with no shared reference), so **`diverge` needs the
passive `/v1/chain` oracle** (which returns `prev_hash` per block → a client-side ancestor walk). That
oracle client is **also** what Phase 3's adoption check needs — so `diverge` moves to Phase 3, sharing
the client. Phase 2 stays **active-only and dependency-free**:

- **`fork-scan <net:host:port:magic>...`** — probe arbitrary nodes (our fleet **or** external SPO
  relays or the producer), print each `(reachable, blockNo, hash, slot)`, then run `detectForks` →
  branch set; exit 3 on a detected fork. This is #2's `detectForks` over an **arbitrary** target list
  in ONE process (vs `make relay-fork-check`, which is our fly fleet only). *Reuses:*
  `RelayFleetHealthMain.probe`/`parseTarget`/`detectForks`.
- **`am-i-forked --producer <target> <ref-target>...`** — the operational question: is our producer's
  tip on the branch the network holds? Pure `classifyProducer(producer, network)` →
  **AGREED** (same height, same hash) · **FORKED** (same height, different hash) · **AHEAD** (producer
  strictly above the network — the ⚠ private-fork signature of the leios-512 RCA) · **BEHIND** (lagging;
  same-branch unconfirmable without the ancestor → that's `diverge`) · **UNKNOWN**. Exit 3 on
  FORKED/AHEAD so a watchdog can alarm. Directly serviceable for the leios fork recurrence.

Both are **active** (L1 relay/sentry tips), *right-now*, no ClickHouse/HTTP dependency. `diverge` +
`adoption` (passive, historical) land in Phase 3 with the shared `/v1/chain` client.

---

## Phase 3 — the passive `/v1/chain` client: `diverge` + sentry-oracle adoption (the payoff; planned)

Phase 3 opens with the one shared building block both remaining features need — a small Java client
for the passive `/v1/chain` oracle (returns every recent block with `prev_hash`, `slot_no`, `block_no`,
issuer, `first_seen`; `cloud/sentry-api-cf/src/chain-sql.ts:57-81`, route `rest.ts:138`). On top of it:

- **`diverge <net> <hashA> <hashB>`** — build a `hash → prev_hash` map from the returned blocks and
  walk both tips back to their common ancestor; print the divergence slot/height, each branch's length,
  and issuing pools. (The wire can't do this — see the Phase 2 scoping finding.)
- **`adoption <net> <blockHash>`** and the `SentryAdoptionOracle` below — the same client, the same DAG.

**Problem with today's adoption check.** The forge tracker/PDF derives each forged block's fate
(landed/orphaned) from **Koios** (preview/preprod) + **KleioScan** (leios). Both are **external**
(rate limits, availability), **laggy** (Koios ORPHANED can be false-terminal — see memory
[[forge-adoption-ledger-is-broken-use-koios-kleioscan]]), and **leios has no Koios**. bean's *own*
`ForgeAdoptionLedger` is unreliable as an oracle **because bean forks** — its local canonical can be
its own private fork (exactly the 512-block RCA).

**The sentry fleet is the better oracle.** The sentries already capture **every** block header
fleet-wide into ClickHouse `sentry.block_header_seen` (hash, prev_hash, block_no, issuer_vkey_hash,
sensor_id, observed_at), and `sentry-forktracker` already folds these into a per-network prev-hash DAG
with winner/loser branches (`ForkTracker.java`), exposed at `/v1/forks`, `/v1/fork-tree`, `/v1/chain`.
That fleet is:

- **Internal** — no external dependency / rate limit / outage.
- **Real-time** — no Koios settle-lag → no false-terminal ORPHANED.
- **Fleet-wide** — many independent passive observers, not bean's single forking vantage.
- **Leios-capable** — replaces KleioScan on Musashi.
- **Richer** — it *sees the winning competitor*, so it can classify the loss KIND (slot battle vs
  height battle vs pure propagation loss) that Koios flattens to "orphaned".

**Verdict rule for a forged block H (hash, blockNo N):**
- H in the **settled canonical prefix** (the winning branch extends ≥K past N) → **ADOPTED**.
- H on a **losing** branch (a competing block at N won) → **ORPHANED** (+ the winner's issuer/kind).
- H **< K deep** (tip not settled) → **PENDING**.
- H **never seen** by any sensor → **ORPHANED** (never diffused) — *coverage caveat*: could be a
  sensor gap, but a block bean forged **and tried to diffuse** that no sensor saw is, operationally,
  orphaned.

**Wiring.** A `SentryAdoptionOracle` (peer of the KleioScan/Koios path) that queries the sentry API /
ClickHouse for H's fate, made the **primary** oracle in the forge-outcome path; Koios/KleioScan demoted
to a **periodic cross-check** of the residue (validate the heuristic, catch coverage gaps). The forge
PDF then draws **both** its timing (diffusion/wavefront — already sentry-sourced) **and** its fate
(adoption) from **one** source: the sentry fleet.

**Caveats to keep honest (do not promote past these):**
- Winner/loser is a **settle-depth-K heuristic** (`ForkTracker.java:46-48`), authoritative only for
  settled (≥K) blocks; at the tip it is PENDING, same as Koios at the tip.
- **Sensor coverage** bounds completeness; keep the Koios/KleioScan cross-check running until a coverage
  audit shows the sentry oracle agrees on a full epoch of forged blocks (the same "synthesize the
  acceptance predicate offline / cross-check before you trust it" discipline as the enforce soaks).

---

## Phase 3 — implementation architecture (verified against the live API + existing code)

**Data path (decided).** CF worker `GET https://sentry-api.kalxas.com/v1/chain?network=<net>&minutes=<1..360>`,
HTTP Basic `kalxas:beta` (a beta-gate literal, overridable via env `SENTRY_API_BASIC_AUTH`). ClickHouse-direct
is *design-blocked* from a laptop (CF-egress allow-list + an undistributed `sentry_ro` secret,
[ADR-0036]; `lode/plan/kalxas-infra-hardening-blueprint.md` A1) — reserved as a Box-A escape hatch only.
Verified live response: `{network, settle_depth:int, blocks:[{block_hash, prev_hash, slot_no, block_no,
pool_id, first_seen_ns, sensors, body_size, ticker, pool_name}], forks:[{fork_anchor, branch_tip,
role}]}`. **`slot_no`/`block_no`/`first_seen_ns` are JSON strings** (u64 past JS safe-int). The 200
micro-forks/20min in preview `forks[]` are normal Praos short-fork churn — the canonical signal is the
`blocks[]` prev-hash DAG, not `forks[]`.

**Foundation (`com.zw3rk.bean.node.forkoracle`) — shared by both consumers.**
- `SentryChainClient.fetch(net, minutes) → ChainSnapshot` — `java.net.http` behind a `Transport` seam
  (test-injectable, mirroring `ForgeAdoptionOracle.jdkTransport`); parse with `bean-commons`
  `BoundedJson` (purpose-built for untrusted network JSON; adds a rank-0 dep edge node-app→bean-commons).
- `ChainDag.of(blocks)` — pure: `bestTip()` (max blockNo), `canonicalSpine()` (walk back via `prev_hash`),
  `onSpine(hash)`, `commonAncestor(a,b)`. Bounded to the fetched window.

**Consumer 1 — `diverge` (the "where + why"), a `NetworkForkMain` subcommand.** Fetch `/v1/chain`, take
two competing tips (from `fork-scan`/`am-i-forked` output, or auto-detected from `forks[]`/off-spine
blocks), `commonAncestor` → the fork point (slot/height), then annotate **each branch** from the DAG:
length, tip, **issuing pools** (`pool_id` → `scripts/pool-tickers.csv` 16-hex-prefix join, already done
by `forge-plots.R:211-222`), **body sizes**, and **slot-battle vs height-battle** (compare the two blocks
right after the ancestor: equal slot = slot battle; adjacent = propagation/height race). Header-level
"why" for free — full tx content would need a `BlockFetch`, out of scope.

**Consumer 2 — `SentryAdoptionOracle` (the payoff).** Implements the EXISTING
`ForgeAdoptionOracle.verdict(long blockNo, String forgedHashHex) → AdoptionStatus`
(`node-app/.../forge/ForgeAdoptionOracle.java:64-71`), a peer of `KoiosAdoptionOracle`/`KleioScanAdoptionOracle`.
It does NOT fit the per-block-HTTP `HttpAdoptionOracle` shape (one request per block) — instead it fetches
`/v1/chain` ONCE per network (short cache), builds a `ChainDag`, and answers many blocks locally. **Verdict
rule — respecting `AdoptionStatus`'s asymmetric fail-soft contract (`AdoptionStatus.java:19-45`: ORPHANED
only on an authoritative "not on chain"; every ambiguity → UNKNOWN, never a false orphan):**
- H on `canonicalSpine()` AND `bestBlockNo − blockNo ≥ settle_depth` → **ADOPTED**.
- H present in the window, NOT on the spine, a sibling at its height IS on the spine, AND settled →
  **ORPHANED** (+ attribute the winning sibling's `pool_id` → the "why").
- H present but `bestBlockNo − blockNo < settle_depth` (not yet settled) → **UNKNOWN** (pending).
- H **absent** from the window → **UNKNOWN** — a passive sentry "never seen" is NOT Koios's authoritative
  global "not on chain", so mapping it to ORPHANED would violate the contract. (Window is 6h; that covers
  the forge→verdict latency. A 14-day reach would need a new `/v1/block-verdict` CF endpoint — deferred.)

**Shadow-run wiring (non-disruptive).** A `SentryAdoptionMain` mirroring `ForgeAdoptionAuthoritativeMain`:
same `forge-metrics-<net>.csv` input (our forged `slot,block_no,hash`), same `ForgeAdoptionAuthoritative.refresh`
merge + two-strike-ORPHANED guard, same `AuthoritativeVerdictCsv` schema (`block_no,hash,status,checked_at`),
but writes a SEPARATE `forge-adoption-sentry-<net>.csv` next to (never overwriting)
`forge-adoption-authoritative-<net>.csv`. New gradle task `:node-app:forgeAdoptionSentry`; hook into
`scripts/regen-forge-pdfs.sh` alongside the existing `:262-274` call. Diff the two CSVs offline over ≥1
forged-block epoch before `forge-plots.R forge_load_authoritative()` is ever pointed at the sentry file.

**Build order:** foundation first (Impl-A), then `diverge` (Impl-B) + `SentryAdoptionOracle` (Impl-C) in
parallel — B edits `NetworkForkMain`, C adds `forge/*` + the gradle task + the regen hook (disjoint files).

---

## Sequencing & gates

1. **Phase 1 (#1, #2)** — DONE, on master (`df23b4bdb`, `36ec9e009`). No rollout risk (observability
   only; touches no forging/chain-selection path).
2. **Phase 2 (`NetworkForkMain`: `fork-scan` + `am-i-forked`)** — active, self-contained, no external
   deps; `am-i-forked` is the operational lever for the leios fork recurrence. `diverge` is **NOT**
   here — it can't run over the wire (scoping finding above), so it moves to Phase 3.
3. **Phase 3 (`/v1/chain` client → `diverge` + `SentryAdoptionOracle`)** — build the shared oracle
   client once; `diverge` is the easy consumer, adoption the payoff. Ship `SentryAdoptionOracle` as
   **shadow/secondary** first, run it **alongside** Koios/KleioScan over ≥1 forged-block epoch, diff the
   verdicts, and only then promote it to primary. Never flip the forge-PDF's fate source to a heuristic
   without that cross-check epoch.

## Reusable building blocks (verified)

| Block | Location | Role |
|---|---|---|
| ChainSync tip decode (slot+hash+blockNo) | `network-protocols/.../chainsync/ChainSync.java:233-256` | proves N2N exposes the hash |
| `Point`/`Tip` | `network-protocols/.../protocols/Point.java:26`, `Tip.java` | the (slot,hash,blockNo) carrier |
| active tip probe | `node-app/.../relay/RelayHealthCheck.java:87-136` (drop the `:112` hash discard) | per-relay poll |
| fleet fan-out + aggregate | `node-app/.../relay/RelayFleetHealthMain.java` | multi-target poll, TSV, table |
| hash-aligner | `node-app/.../relay/TipWavefront.java:109` | align observations by block hash |
| passive fork oracle | `sentry-forktracker/.../ForkTracker.java` + `BlockDag` | prev-hash DAG → winner/loser |
| `block_header_seen` schema | `config/sentry-clickhouse/schema.sql:52-67` | passive fork columns |
| "fork at a slot" SQL | `config/sentry-clickhouse/queries.sql:38-47` | same-slot ≠-hash detector |
| public fork routes | `cloud/sentry-api-cf/src/rest.ts:132,138,256` | `/v1/fork-tree`, `/v1/chain`, `/v1/forks` |
| sentry capture emission (prev_hash) | `sentry-protocol/.../CaptureFollow.java:167-169` | header → `BlockHeaderSeen` |
| sentry tip gap (this plan #1) | `sentry-protocol/.../SentryInbound.java:124`, `EmptyChainReader.java:39` | why sentries serve 0 |
