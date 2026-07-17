---
type: Report
title: "Handoff — relay-swarm freshness: preview fan-out staleness is the dominant block-landing loss (RCA evidence)"
date: 2026-07-17
---

# Handoff to the relay agent — swarm freshness / diffusion (preview :3001 first)

**Ask (one line):** audit and fix the relay swarm's *served-chain freshness* per-machine — the
2026-07-17 landing-rate RCA measured bean's forged blocks failing to reach the next elected leader,
and the relay fan-out is the producer's only outbound path. Preview `:3001` is the worst and
first-priority surface.

## Landing state

- Producers: darwin-2, all three on bundle `cardano-bean-0cc58a86f` (up since 2026-07-16T10:52Z,
  tags `deploy/darwin2-*/20260716T105353Z`). Producer-side config unchanged: one opaque anycast
  relay endpoint per net (`--relay 149.248.207.219:400x`, `-Dbean.relay.blockPush=true`) — the
  producer must never learn the fleet (standing architecture).
- Last relay-fly deploy seen from this side: 2026-07-16T04:37Z (`deploy/relay-fly/20260716T043714Z`).
- RCA evidence bundle (small, self-contained): [`lode/reports/2026-07-17-landing-rate-rca/`](../reports/2026-07-17-landing-rate-rca/)
  — `FINDINGS-summary.txt` (all verified numbers), `pv-/pp-winners.tsv` (per-orphan winner
  classification), `pv-/pp-tipgaps.txt` (forge-time tip gaps), tracker/on-chain validation lists.
- The in-flight sibling workstreams (NOT yours, see §Not-yours): node-side follow-stall fix
  (branch `fix/follow-stall-stale-forge`, agent running) and the sentry-DNS decision (owner-gated).

## Accepted, artifact-backed facts (safe to rely on)

1. **Landing rates are real, not a tracker artifact.** 91 verdicts cross-checked by block hash
   against koios: 0 mismatches. Stable-window (2026-07-16T11:23Z→07-17T04:23Z) landing:
   preview **11/34 = 32.4%**, preprod **17/41 = 41.5%** (goal ~90%; protocol-normal ceiling in this
   window ≈ 91%/85%).
2. **Dominant preview loss = outbound diffusion.** 15/23 stable-window preview orphans (13/24
   preprod at gap>Δ5) are LATER-SLOT losses: bean forged 0–2 ms into the slot **on the canonical
   parent**, yet the next elected leader (median ≈ +25 s ≈ one leader interval) forged at the same
   height **without bean's block**. The block simply never reached them.
3. **The registered-relay set mostly serves an EMPTY or stale chain to a `findIntersect(ourTip)`
   probe.** Producer-side `RelayHealthCheck` over 13 days (~70k probes per net against
   `x/y.zw3rkpool.com:3001/:3002`): only **9.1% / 8.9%** "carries our tip"; **~87%**
   `IntersectNotFound` with **tip=ORIGIN (empty chain)**; the rest lag/unreachable.
4. **One of the three A-records is not a relay at all**: `x/y.zw3rkpool.com` →
   `{137.66.56.242 = bean-sentry anycast (capture-only), 149.248.207.219 = bean-relays (fly),
   65.108.201.157 = Hetzner}`. Live `RelayProbeMain` 2026-07-17: sentry:3001/:3002 = EMPTY chain
   (handshakes v14, then `IntersectNotFound`/ORIGIN); **fly relay :3001 tip was ~400 slots
   (~6.5 min) behind wall-clock** for preview while **:3002 (preprod) was at tip**; Hetzner at tip
   on both. Preview's fan-out being worse matches preview's worse landing rate.
5. Bean's direct inbound ChainSync consumers exist but don't fetch (the known DIFF-1/DIFF-2
   warm-but-never-fetch class; 22–34 consumers, `fetched-last-window=0`) — the relay swarm is
   therefore effectively the only diffusion path for forged blocks.

## Explicitly NOT yours (do not act on these)

- **The sentry anycast IP in the relay DNS** (137.66.56.242 serving an empty chain on :3001/:3002):
  that is a sentry/DNS decision on the producer side, owner-gated (the sentry IPs in DNS are
  load-bearing for mainnet :3000 capture — must not be touched blindly). **For your audit, exclude
  137.66.56.242** so it doesn't pollute per-machine numbers.
- **The follow-stall / stale-tip-forge fix** (preprod's dominant loss): node-side, in flight on
  `fix/follow-stall-stale-forge`.
- Producer restarts / darwin-2 config: never restart the producers.

## Known caveats on the evidence (de-confound first)

- The ~87% EMPTY probe rate is from **darwin-2's vantage against the DNS name** — if the probe JVM
  pins the first A record it may be dominated by the sentry IP. **First job: per-machine probes**
  (each fly machine individually, plus Hetzner), not anycast/DNS — anycast probing misleads
  (established rule; the shared `WindowedChainReader` must NEVER `rollbackTo(ORIGIN)` — the
  engine SKIP/DROP rules).
- Warm-up churn on `cs.i` (header-follow re-anchor) is a separate, known-benign class — categorize
  by `cs.i` vs `bf.i` and measure WARM, per the R-FANOUT soak method.

## Verification already run (commands you can reuse)

- `RelayProbeMain` (in-repo) against individual IPs: `<ip>:3001` / `<ip>:3002` with
  `findIntersect(<recent-tip-point>)` — 2026-07-17T04:46Z/04:53Z results in §Accepted-4.
- Producer-side probe counters: grep `RelayHealthCheck`/`carries our tip`/`IntersectNotFound` in
  `~/bean/node.log` (preview) and `~/bean/preprod/node.log` on darwin-2 (box clock = PDT).
- Landing/orphan ground truth: koios `POST /block_info` by `_block_hashes` (the RCA validated the
  tracker this way; per-orphan winners via `blocks?block_height=eq.<h>`).

## Pickup points (suggested order)

1. **Per-machine freshness audit** of all 6 `bean-relays` fly machines on **:3001** (then :3002,
   :3003): served tip vs wall-clock, sustained (not one-shot), WARM connections, `cs.i` vs `bf.i`
   split. Identify which machines/regions serve stale or empty windows and for how long.
2. **RCA the preview :3001 staleness** (~400 slots behind at 2026-07-17T04:46Z): backhaul stall,
   re-anchor gap, per-net reader wedge (R-FANOUT/backhaul class — see the 2026-07-16 R-FANOUT
   serving-churn fix and the backhaul-stall RCA; `deploy/relay-fly/20260716T010536Z` was verified
   0-churn, so this may be a regression or a different machine/net path).
3. Fix + verify with the same per-machine probes (0 stale/empty windows across a soak), then a
   producer-side confirmation window: the `RelayHealthCheck` carries-our-tip rate on darwin-2
   should rise from ~9% toward the Hetzner baseline, and preview LATER-SLOT orphan share should
   drop in `forge-adoption-ledger-preview.csv`.
4. Report back the per-machine findings — the producer-side sentry-DNS decision (whether
   137.66.56.242 stays in the pool records) will be made with your numbers in hand.

## Success criterion

Preview stable-window landing rate moves from ~32% toward the ~91% protocol ceiling with the
LATER-SLOT class (currently 15/23 of orphans) collapsing; measured, not asserted — the
`forge-adoption-ledger-*.csv` tracker is validated trustworthy for exactly this.
