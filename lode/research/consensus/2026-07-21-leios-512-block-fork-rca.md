---
type: Research
title: "leios ~512-block private fork (2026-07-20) — CBOR framing ruled out; the forge-on-private-fork 'missing floor' at leios scale"
---

# leios ~512-block private fork (2026-07-20)

**Status:** RCA, 2026-07-21. Recovered (genesis resync, 2026-07-20 22:57). Evidence: darwin-2 leios
producer `node.log` (bundle `cardano-bean-57c9fd735`); on-chain BlockFetch captures from magic-164
(byte-verified); master code paths.

**This is NOT a new root cause.** It is the same "missing floor" as
[forge-fragility-rca.md](forge-fragility-rca.md) and the follow-stall RCA landed the same day
([../performance/follow-stall-under-diffusion-load.md](../performance/follow-stall-under-diffusion-load.md),
#27/#28/#29), reproduced at **leios scale and to an extreme depth (~512 blocks → genesis resync)**.
Its distinct value:

1. It **rules OUT the CBOR body-framing hypothesis** with on-chain evidence (below), so that is not
   the thing to fix.
2. It pins the fork-choice **lock-in-when-AHEAD** code paths that turn a transient follow-stall into a
   *permanent, deepening* private fork — the exact gap the long patch chain never closed.

## The event

- Canonical magic-164 tip: **block 67987 / slot 1,719,839** (KleioScan, 2026-07-20 21:43Z).
- bean's leios tip: **~68499** — i.e. **~512 blocks ABOVE canonical**, on a private fork.
- Recovery: operator **genesis resync**, `~/bean/leios/db/leios` recreated 2026-07-20 22:57.

## What it is NOT — the CBOR framing (definitively ruled out)

The initial hypothesis (owner + this session's first pass) was the Dijkstra **non-segregated
`block_body` `transactions`-array framing**: definite (`0x99 <u16>`) vs indefinite (`0x9f … 0xff`),
which differ by one byte for `>23`-tx blocks and change the header-committed `block_body_size` /
`block_body_hash` (ref ouroboros-consensus **PR #2140**). Ruled out by on-chain BlockFetch captures
(raw bytes byte-verified; artifacts under the session scratchpad; method in
[../dijkstra/nonsegregated-bodyhash.md](../dijkstra/nonsegregated-bodyhash.md)):

| block | in-body txs | committed framing |
|---|---|---|
| 67644 (most recent `>23`-tx canonical) | 436 | **INDEFINITE** |
| 67643 | 436 | **INDEFINITE** |
| 67080 | 436 | **INDEFINITE** |
| 67555 (older survivor) | 330 | **DEFINITE** |

bean forges **DEFINITE** (`DijkstraNonSegregatedBody.FRAMING = Framing.DEFINITE`). It is nonetheless
**not the fork cause**:

- The framing only diverges for **`>23`-tx** blocks — i.e. **flood-test only**. Normal leios RBs near
  the tip are empty / ≤23-tx (identical bytes under either framing).
- The network is **accept-either**: bean's own DEFINITE block **67555 is canonical and was extended**
  (67776). A net that hard-rejected definite could not have adopted it.
- **PR #2140 is OPEN / unmerged**, targets `leios-prototype`, and the underlying bug is **ledger-side**
  (cardano-ledger issue **5937**); a #2140 node **detect-and-rectifies** both framings.
- A **512-block** fork cannot arise from per-block framing rejects.

**Verdict:** the framing is at most a future defensive hedge (flip `FRAMING = ENCODE_SEQ` to match the
recent-canonical convention), **not** the fix for this fork. Do not chase it.

## The actual mechanism — forge-on-private-fork lock-in

**Trigger (node.log):** a follow / block-reception drought —
`[multipeer] PARTITION: no network-delivered block for 160–440s while our own forges advanced the tip
by 1–15 block(s) (~7 expected, 0 seen — self-forges were masking the stall watchdogs' tip-advance
reset); forcing reconnect` — **dozens back-to-back** in the pre-resync window, with connection churn
(`bearer reached end of stream (peer closed)` ~every 200 ms; peer set `+5 −6`) and relay-egress flap
(`relay-egress DOWN (down 188–384s)`). This is the #27/#28 follow-stall at leios scale.

**Why "0 delivered" is lock-in, not silence:** once bean is ahead, canonical blocks fork **below** its
tip → `NodeFollower.java:1370` `inOurChain=false` → **dropped, ledger untouched**. bean *receives*
canonical blocks and discards them; the PARTITION counter sees 0 *adopted*. `SinglePeerForkReorg.java:36-41`
states it verbatim: *"its tip is a private orphan … the upstream's network blocks fork BELOW that tip …
Bean is stranded on its own fork forever."*

**Root — every gate fails open when AHEAD (code-confirmed):**

1. **Longest-chain never switches to a shorter canonical chain.**
   `ChainOrder.preferCandidate` — `ChainOrder.java:72-74`: `if (cand.blockNo()!=ours.blockNo()) return
   cand.blockNo() > ours.blockNo();`. When bean is ahead, canonical is shorter → `false` → **KEPT**
   (`ChainSelection.java:85`, `MultiPeerSelection.java:123`, `SinglePeerForkReorg.java:240-246`).
2. **Forge-veto fails open when ahead.** `ForgeSyncGate.onBestValidatedChain` (`:125-130`) returns
   `ourBlockNo >= bestCandidateBlockNo` → true when ahead; `behindNetworkByHeight` (`:339`) is false
   when ahead, so `TIP_TOO_STALE` and the wall-clock backstop (`:609-618`) never fire → bean keeps
   forging its **20 pools** (`leios-supervisor.sh:37`, BEAN1-10 + JAVA0-9), each forge climbing further
   ahead → **self-reinforcing**.
3. **Equal-height rejoin is too narrow to catch the crossing.** `--abandon-equal-height-fork` only
   rejoins at *exactly* equal height within a **5-slot** VRF window (`MultiPeerSelection.java:141`,
   `ChainOrder.java:105-115`). On low-density leios (70–180 s block gaps) the competing sibling is
   routinely `>5` slots away → "incomparable → keep-ours" → bean crosses from equal-height to **ahead**
   without rejoining, where #1/#2 lock it in.
4. **Terminal → genesis resync.** Divergence past **k = 2160** →
   `ChainDb.rollbackDepthExceedsK` (`:837,940`) refuses the reorg (`REJECTED_TOO_DEEP`) unless a
   trusted deep re-anchor is authorised → operator genesis resync.

Chain-selection itself is *correct* (it reorgs to a longer chain and skips forging when behind — the
`[reorg] rollback depth=135 … ORPHANED` and `⚒️ not leading … behind a validated peer chain … skipping`
lines prove it). The gap is that **none of these gates fires when bean is AHEAD on a private fork** —
the "missing floor" of [forge-fragility-rca.md](forge-fragility-rca.md).

## Not the leios cert / announcer gating

Default **MONITOR** (`--leios-produce --leios-wire demo`, no `-Dcardano.bean.leios.eb.enforce=true`);
`EbFoldingBlockSink` never wedges adoption (body-only + banner on missing closure). The status-log
fields `certify … embeds=0 / parent-not-announcer / expired-backlog / best-tally=none / certs ready=0`
(`LeiosProducerService.java:999-1042,1220-1245`) describe bean failing to **certify its own** RBs —
a *symptom* (low-quality private RBs the real multi-SPO net orphans, feeding §root), not a rejection
of canonical RBs.

## Fixes (ranked)

1. **Forge-veto when AHEAD-but-not-adopted (the one that would have prevented this).** bean must stop
   forging when it is ahead of the network **and** the network is not extending its chain (i.e. it is
   on a private fork). Breaks the self-reinforcing loop at the source. Touch:
   `ForgeSyncGate.java:125-130,339-348`; enable + tune the event-driven forge-veto
   ([event-driven-forge-veto.md](event-driven-forge-veto.md), on master, **default OFF**).
2. **Widen / replace the equal-height rejoin window** for low-density leios so bean rejoins at the
   crossing instead of skating past it (`MultiPeerSelection.java:141`, `ChainOrder.java:105-115`).
3. **De-mask the stall watchdog** — reset on *network-delivered* blocks only (partly done by #28's
   delivery-drought watchdog; extend it to *gate forging*, per #1).

## Current state (2026-07-21)

Producer on `cardano-bean-57c9fd735` (FRAMING=DEFINITE; anti-wedge #20–#25 + #27/#28), **genesis-resynced
2026-07-20 22:57**, currently **on canonical** (tip slot ~1,761,879, `network 0`), live (log writing).
The fork **can recur** under sustained flood until fix #1 lands. Relays (bean-relays) are healthy and
serve whatever the producer pushes — no relay change is warranted (the relay reanchor path is a
latent edge-case triggered *by* this fork, not an independent bug).

## Log signature (grep `node.log`)

- Present during the fork: `[multipeer] PARTITION: no network-delivered block for …`,
  `📤 relay-egress DOWN`, `certify … embeds=0`, forge lines advancing bean's blockNo **past** canonical.
- Conspicuously **absent** during the fork: any `⚒️ not leading …` forge-skip and any
  `[reorg] rollback …` *toward* canonical (bean forged straight through, ahead).

## See also

- [forge-fragility-rca.md](forge-fragility-rca.md) — the system-level "missing floor" (Preview, 2026-06-23).
- [../performance/follow-stall-under-diffusion-load.md](../performance/follow-stall-under-diffusion-load.md) — #27/#28/#29 follow-stall (the trigger).
- [forge-on-fork-stall.md](forge-on-fork-stall.md) — the fetch-under-lock reorg stall (#125).
- [chain-order-tiebreak.md](chain-order-tiebreak.md) — the fork-choice comparator.
- [../dijkstra/nonsegregated-bodyhash.md](../dijkstra/nonsegregated-bodyhash.md) — the framing switch (ruled out here).
