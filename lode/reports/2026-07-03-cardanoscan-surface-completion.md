---
type: Report
title: Cardanoscan-compatible surface — completion session (88/88)
date: 2026-07-03
---

# Cardanoscan surface — completion session

A single long session took bean-index from a RocksDB projection crash-loop to a
complete, live, cardanoscan-compatible REST/web API on all three public networks,
plus a full-history from-genesis protocol-parameter reconstruction and an
accounting-checkpoint fix that makes mainnet restarts fast. Every task on the
board (#34–#88) is done, red→green→refactor, with +/- and regression tests, and
integrated linearly onto master.

## Landing state

- **Local master:** `65e13f8d4` — linear (ff-only), 0 merge commits over origin.
- **origin/master:** `a95527b3a` — the cardanoscan **surface + coverage** work is
  pushed here; the **later work (#74, T5.4/#81, #72, #73) + a teammate leios-m8
  graft** are on local master only (314 commits ahead), **unpushed** pending the
  graft coordination.
- **Prod (idx.kalxas.com):** preview/preprod/mainnet all `stale:false` on bundle
  **`5f78b6094`** (surface + R5a + `?meta=stubs` + T5.4-monitor; leios graft inert
  on the Conway nets). `#73` + `#72` are on local master but **not yet in prod**
  (prod bundle predates them) — see the deploy handoff.

## What shipped

- **Accounting** live on all 3 nets, mainnet `stale:false` (#60 DIVERGED-at-tip
  live-follow handoff); multi-era reward calc validated by folding all mainnet
  history — surfaced + fixed #53 (Byron-EBB), #54 (overflow), #55 (degrade-not-
  crash), #56 (zero-denom), #58 (overlap-skip). Restart cost cut from a ~65-min
  full re-fold to a seconds-long checkpoint restore (#73).
- **Every served cardanoscan field**, all 8 resources, all 3 nets: pool/reward
  stats (#63), tx scriptDataHash+metadata (#65), block/tx/epoch timestamps (#64),
  asset CIP-25/68 + **CIP-26 off-chain mirror** (#66/#79), protocolParams
  (#57/#59 + R5a #78, verified matching current mainnet), governance
  committee-state/tally/**enactment** (#67–#71, #80), and `pool.lifetimeRewards`
  (#76 — the last genuinely-null field).
- **Auto-derived `/_meta/stubs`** (#74): opt-in `?meta=stubs`, site-co-located
  reasons, a derived registry, and a drift guard so it can never silently desync.
- **Full-history from-genesis pparams** (#81/T5.4): byte-exact pre-Conway
  update-system reconstruction — decode (A), shape-aware overlay (B/F), HF
  translations with the single Babbage ÷8 (D), PPUP genesis-quorum tally
  (C, `ceiling(3k/f)`), era tag (E), boundary fold + cross-check (F/G).
  Monitor-gated behind `-Dcardano.bean.preconway.enact`.
- **Validation:** golden vectors (#61) + probabilistic sweep (#62).
- **Tech-debt sweep** (#72) — also repaired a silently-red `make docs-check`.

## Verification run

- `:ledger-conway:test` + `:bean-index:test` → BUILD SUCCESSFUL at each integrate.
- `scripts/check-dependency-direction.sh`, `check-native-access.sh`, `make
  docs-check`, `tech-debt-check.sh` — all green on `65e13f8d4`.
- Prod: R5a later-era pparams verified serving on all 3 (`utxoCostPerByte 4310`,
  `collateralPercent 150`, `priceMem 0.0577`, `govActionDeposit 100000000000` —
  match current mainnet). `stale:false` on all 3.

## Gated follow-ups (owner/teammate decisions, not blockers)

- **Push local master to origin** — the teammate's unpushed leios-m8 graft rides
  on it; that's their coordination.
- **Enforce-flips** — T5.4 (`-Dcardano.bean.preconway.enact`), ratify #71 and
  committee #80 (`-Dcardano.bean.ratify.enact`) stay monitor-only until the
  node-oracle / real-ImmutableDB cross-check soak is green. Monitor mode changes
  nothing served.
- **Redeploy `65e13f8d4`** — to put #73 (fast restarts) + #72 into prod.

See `lode/handoff/2026-07-03-cardanoscan-deploy-and-refold.md` for the infra/ops
pickup.
