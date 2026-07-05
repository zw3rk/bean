---
type: Report
title: Leios follow / fork-convergence — network-tip observation + equal-height abandon window-gate (#175)
date: 2026-07-05
---

# Leios follow / fork-convergence (#175)

Fixes the definitive leios 90%-adoption blocker (RCA ac3dd9d4): bean orphaned ~95% of its leios
forges (4.4% land, 12 ADOPTED / 258 ORPHANED, 248 reorgs) because its multi-peer follow adopted and
built on a minority non-canonical fork, then deep-reorged when the canonical (high-stake SPO) chain
arrived late and out-grew it.

## Landing state

- Branch: `leios-follow-fork-convergence`, off `master` (HEAD `59ab02f23`; running bundle
  `cardano-bean-5252b24d3`).
- Commits: `b2e54cd60` (fix 1), `b7546bb97` (fix 2/3).
- **NOT ff'd to master, NOT deployed** — lockstep deploy is owner-gated. No push.
- Verify: `nix develop --accept-flake-config -c gradle :consensus:test :node-app:test` → BUILD
  SUCCESSFUL, 0 failures (incl. all #171 abandon + ForgeSyncGate + LiveEpochNonce tests).

## RCA of "📊 lat … network 0" (fix 1)

`ProducerWiring.java:466` prints `network = max(0, net - tip)` where `net =
LiveEpochNonce#networkTipSlot()` (wired at `FullNodeMain.java:2013`). `net` is the running max fed by
`observeNetworkTip(peerTipSlot)`. That call sat in `MultiPeerFollower.handle`'s `RollForward` case
**after** the `isParsed` early-return and **after** the `fragment.extend()` failure return
(old MultiPeerFollower ~:2352). So a peer advertising a heavier/ahead tip whose current header bean
could not yet link+validate (not-yet-parsed era, transient non-link, or a header its per-peer
validator holds under the #77 fail-open — live-observed: header `6241d9f03c596ee8…@3043010` rejected
by up to 18 distinct peers incl. the seed) had its ahead tip **dropped**. `net` then tracked only
adopted-fork tips, so at the live edge `net == tip` (`network 0`) and `ForgeSyncGate.caughtUp` never
skipped a stale forge. (`net` did reach millions-ahead during bulk catch-up — the observation was
not globally dead, only starved at the edge by the post-extend placement.)

## The three fixes

1. **Network-tip observation before the gates** (`b2e54cd60`). `MultiPeerFollower.handle` now observes
   the peer's advertised tip (RollForward AND RollBackward) at the top, before any parse/extend gate,
   via the pure `MultiPeerFollower.advertisedTipSlot`. All followed peers' frontiers feed the caught-up
   gate. Still wall-clock-clamped ⇒ a future-slot lie costs a missed slot, never a bad block.
   Regression: `Regression_175_network_tip_observed_before_extend`.

2/3. **Equal-height self-abandon gated to the VRF window** (`b7546bb97`). The #171
   `--abandon-equal-height-fork` policy abandoned bean's forge to ANY different equal-height sibling,
   even one outside the Praos VRF window that `ChainOrder` deems incomparable (keep first-seen). The
   decisive trace: bean switched its own `134398@3239458` to a peer's `134398@3239500` (42 slots ≫ the
   5-slot window) onto a worse later-slot sibling that then reorged. Fix: gate the abandon on the new
   `ChainOrder#withinVrfWindow` (reuses the comparator's own arming). In-window competitors still
   abandon (#171 strand-escape preserved); out-of-window bean keeps ours (strict Praos) and converges
   by clause-1 longest-chain. **Height-miscount hypothesis refuted in code**: `ForgeLoop.java:621`
   sets `blockNo = parentTip.blockNo() + 1` and adopted blocks carry their own header blockNo — no
   local counter drift; the wrong switch was the abandon over-reach, now fixed. Regression:
   `Regression_175_equal_height_abandon_gated_to_vrf_window`.

## Not claimed / next safe move

- These are **offline-verified** (synthetic ground truth + full unit suites). The 4.4%→90% land-rate
  improvement is **not** measured live — that needs the owner-gated lockstep deploy + a leios soak on
  darwin-2 (:3003) watching `forge-adoption-leios.log` ORPHANED vs ADOPTED and the reorg count.
- A tipDelivery-EWMA **fork-choice ranker** (RCA fix-2 stretch) was deliberately **not** added: too
  marginal/risky vs. the window-gate, which addresses the churn directly. Reconsider only if the live
  soak still shows equal-height churn after this lands.
- Deploy path: rebuild bundle from this branch, lockstep all three darwin-2 producers (owner), keep
  `47979af07` for rollback.
