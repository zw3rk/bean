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

## Phase 2 — the network-analysis CLI (planned; implement after review)

A single operator CLI (a `:node-app` gradle task / make targets, reusing L1 + L2), commands:

- **`fork-check`** — poll all known relays (our fleet + external SPO relays) for `(slot, hash, blockNo)`;
  print the branch set per net (who is on which hash). This is #2's `detectForks` with an external
  target list. *Reuses:* `RelayHealthCheck`, `RelayFleetHealthMain`, `TipWavefront` (already aligns
  observations by hash).
- **`diverge <net> <blockNo|hashA> <hashB>`** — walk both branches back via `prev_hash` (BlockFetch a
  block-at-point → `BlockHeader.prevHash` at `chainsync/BlockHeader.java:279`) until a common ancestor;
  print the divergence slot/height and each branch's length + issuing pools. This is the piece #2
  deliberately omits.
- **`am-i-forked [--producer <host:port>]`** — the operational question: is our producer's tip on the
  branch the *fleet/network majority* holds? Cross-checks the producer's ChainSync tip against the
  relay/sentry branch set + the passive oracle. Directly serviceable for the leios fork recurrence
  signature.
- **`adoption <net> <blockHash>`** — Phase 3's verdict as a one-shot query (ADOPTED / ORPHANED /
  PENDING), so the same logic backs both the CLI and the forge PDF.

Data sources it fuses: **active** (L1 relay/sentry tips) for *right-now*, **passive** (L2
`/v1/chain` + `/v1/forks` or ClickHouse `block_header_seen`) for *history + who-saw-first*.

---

## Phase 3 — sentry-oracle adoption (the payoff; planned)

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

## Sequencing & gates

1. **Phase 1 (#1, #2)** — now, two subagents, TDD, integrate to master. No rollout risk (observability
   only; touches no forging/chain-selection path).
2. **Phase 2 (CLI)** — implement after this plan is reviewed; reuses Phase 1 + L2, adds the prev-hash
   walk. Ship `am-i-forked` first (operationally useful for the leios fork recurrence).
3. **Phase 3 (adoption)** — implement the `SentryAdoptionOracle` as **shadow/secondary** first, run it
   **alongside** Koios/KleioScan over ≥1 forged-block epoch, diff the verdicts, and only then promote it
   to primary. Never flip the forge-PDF's fate source to a heuristic without that cross-check epoch.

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
