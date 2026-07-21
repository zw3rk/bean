---
type: Report
title: "Handoff — leios producer ~512-block private fork: root cause, what's fine, what to do"
date: 2026-07-21
---

# Handoff: leios producer private fork (owner pickup note)

For the **bean producer owner**. TL;DR: the leios producer forked ~512 blocks onto a private chain;
it was **recovered by a genesis resync and is healthy now**. The root cause is the known
**forge-on-private-fork "missing floor"**, NOT the CBOR framing. One real fix is still unshipped.
Full analysis: [../research/consensus/2026-07-21-leios-512-block-fork-rca.md](../research/consensus/2026-07-21-leios-512-block-fork-rca.md).

## Landing state (verified 2026-07-21)

- Leios producer bundle: **`cardano-bean-57c9fd735`** (FRAMING=DEFINITE; anti-wedge #20–#25 + #27/#28).
  Verified live (`ps` + `leios-supervisor.sh` `BUNDLE=`).
- Leios db: **genesis-resynced 2026-07-20 22:57** (`~/bean/leios/db/leios` recreated). **On canonical
  now** — tip slot ~1,761,879, `network 0` (0 behind), process up (pid live), `node.log` writing.
- **No code change was made** this session. Docs branch `docs/leios-private-fork-rca` off master
  `d69480183`; not yet merged/pushed.
- Relays (bean-relays, all 6 on fanout+recorder image): **healthy, no action needed**.

## Read first

- Full RCA (code-anchored): `lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md`.
- The same root cause, system-level: `lode/research/consensus/forge-fragility-rca.md` ("missing floor").
- The trigger (RCA'd + fixed today, #27/#28/#29): `lode/research/performance/follow-stall-under-diffusion-load.md`.
- The framing switch (ruled out): `lode/research/dijkstra/nonsegregated-bodyhash.md`.

## Accepted state (artifact-backed — safe to rely on)

- **Root cause = forge-on-private-fork lock-in.** Once bean pulls ≥1 block AHEAD of the network, its
  longest-chain fork-choice (`ChainOrder.preferCandidate`, `ChainOrder.java:72-74`) never switches to
  the shorter canonical chain, its forge-veto fails open when ahead (`ForgeSyncGate.java:125-130,339-348`),
  and it keeps forging its 20 pools — monotonically deepening. Canonical blocks that fork below its tip
  are dropped (`NodeFollower.java:1370`, `inOurChain=false`). Divergence past k=2160 → genesis resync
  required.
- **Trigger:** a follow / block-reception drought lets bean's forges pull ahead
  (`[multipeer] PARTITION: no network-delivered block for 160–440s … self-forges masking the stall
  watchdog`), plus the equal-height rejoin window (5 slots) is too narrow for low-density leios.
- **NOT the CBOR framing.** On-chain BlockFetch captures (byte-verified): recent canonical `>23`-tx
  blocks are INDEFINITE, bean forges DEFINITE — BUT the network is accept-either (bean's own DEFINITE
  block 67555 is canonical), the framing only diverges for flood (`>23`-tx) blocks, and PR #2140 is
  open/unmerged + ledger-side (issue 5937). A 512-block fork cannot come from per-block framing rejects.
- **Chain-selection itself is correct** — it reorgs to a longer chain and skips forging when behind.
  The gap is only the AHEAD case.

## Blockers / what is NOT done

- **The real fix is unshipped:** a **forge-veto that fires when AHEAD-but-not-adopted** (on a private
  fork). The event-driven forge-veto exists on master but is **default OFF** (`event-driven-forge-veto`).
  Until it lands + is enabled, **the fork can recur under sustained flood** (the resync was a band-aid).
- **Do NOT flip the CBOR framing to "fix" this** — it is not the cause. (Flipping `FRAMING = ENCODE_SEQ`
  to match the recent-canonical indefinite convention is a fine *separate* hedge for flood blocks, but
  needs a golden re-baseline + byte-exact regression, and does nothing for the fork.)
- The `~68499` fork chain was wiped by the resync; only `node.log` evidence remains (spans 2026-07-02→now).

## Verification already run (commands + outcomes)

- Framing: `gradle :node-app:blockCapture` on magic-164 → captured 67080/67555/67643/67644; byte-checked
  `84 f6 9f … ff f6 f6` (indefinite) vs `84 f6 99 <u16>` (definite); all hash-confirmed canonical vs
  KleioScan. Verdict: recent canonical = INDEFINITE; framing NOT the cause.
- Fork mechanism: `node.log` greps on darwin-2 — dozens of `[multipeer] PARTITION`, `[reorg] rollback
  depth=135 … ORPHANED`, `⚒️ not leading … skipping`, `tip … network 256` (frozen ~20 min).
- Liveness: `ssh darwin-2` — process up, `node.log` last write == wall-clock, tip `network 0` (on canonical).
- Code paths: independently mapped (`ChainOrder`/`ForgeSyncGate`/`MultiPeerSelection`/`NodeFollower`/
  `ChainDb`), file:line in the full RCA.

## Next safe move

1. **Land + enable fix #1** — forge-veto when AHEAD-and-not-being-extended (TDD; add a regression that
   reproduces the "ahead-on-private-fork keeps forging" signature before touching `ForgeSyncGate`).
   This is the one change that would have prevented the 512-block fork.
2. Optionally widen the equal-height rejoin window for low-density leios (`MultiPeerSelection.java:141`).
3. Meanwhile: watch `node.log` for `[multipeer] PARTITION` bursts + bean's blockNo advancing while
   `network` climbs — the recurrence signature. A genesis resync clears it if it deepens past k.
