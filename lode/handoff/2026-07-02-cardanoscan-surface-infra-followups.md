---
type: Report
title: "Handoff: cardanoscan-surface infra follow-ups (accounting enable, kalxas.rest, deploy codify)"
date: 2026-07-02
---

# Handoff — cardanoscan-surface infra follow-ups

The cardanoscan surface + ledger-accounting work is landed on the unified master and deployed to
idx. Three follow-ups remain that require an infra `colmena apply` and/or DNS access, which are
**gated on external state** (documented below). This note carries the exact, ready-to-apply steps.

## Landing state
- Unified master: `origin/master` = `bean-deploy` = `17728c88a` (linear; my accounting/cardanoscan
  + the teammate's rocksdb-repair/Leios/perf reconciled). See [[master-worktree-is-bean-deploy]].
- idx `159.69.57.53` runs bundle `d73608219` on all 3 nets (preview `:1444`, preprod `:1454`,
  mainnet `:1464`), NRestarts=0; preview accounting live (`stale:false`).
- Integrity-checked deploy codified: `scripts/deploy-index.sh` (verifies 48 jars + BeanIndexMain
  before advancing the launcher's newest-mtime pointer). This is the durable fix for the
  2026-07-02 corrupt-transfer crash-loop.

## The gate (why these can't be finished here)
- **NixOS `/etc` is read-only.** systemd env (`BEAN_ACCOUNTING`) + Caddy config change **only** via
  a `colmena apply` from `~/Projects/zw3rk/infra/ops` (proven: a box-side systemd drop-in failed
  `Read-only file system`).
- **The infra repo is on a teammate's uncommitted WIP branch** (`wg-userspace-darwin2`, dirty
  `modules/sentry-ingest.nix`) — a `colmena apply` now would deploy their unfinished work. Needs a
  clean branch / coordination before applying.

## #43 — enable accounting on preprod (+ mainnet)
- **Prep done:** `config/preprod/{shelley,byron}-genesis.json` staged on the box (official
  play.dev configs). preprod already has `--immutabledb` + `--relay-host`, so the seed → stage-1
  ImmutableDB fold → stage-2 retry/resume relay catch-up path works (same as preview).
- **To finish (on a clean infra branch):** in `modules/bean-index.nix` set `accounting = true;` for
  the `preprod` network entry (mirrors `preview` at line ~145), `colmena apply --on idx`. On restart
  it seeds from genesis + folds to the tip (a one-time cost, then checkpointed).
- **mainnet — caveat, do NOT enable blind:** the from-genesis accounting fold across ALL mainnet
  eras (Byron→Conway, ~11M+ blocks) is heavy and, unlike the testnets, **not yet proven** end-to-end;
  it also contends with ClickHouse + 3 indexers on the shared box. Validate the multi-era fold
  offline (or on a scratch box) before enabling on the prod idx host.

## #44 — kalxas.rest public REST proxy
- The `/api/v1` reverse_proxy route already exists on `<net>.idx.kalxas.com` (bean-index.nix ~L270).
- **To finish:** (a) DNS — a record for `kalxas.rest` (CNAME `kalxas.rest → preview.idx.kalxas.com`
  for a single-net front, or an A record → `159.69.57.53` + a dedicated Caddy vhost). **Needs DNS
  access (not available here).** (b) Optionally a dedicated `kalxas.rest` Caddy vhost in the infra
  module proxying `/api/v1` → `127.0.0.1:1444` (or per-net paths). Then `colmena apply`.

## #45 — codify integrity-checked deploy + reconcile infra
- **Done:** `scripts/deploy-index.sh` (the practical fix — build→direct-transfer→verify→flip→restart).
- **Optional defense-in-depth (on a clean infra branch):** add a launcher pre-start check in
  `modules/bean-index.nix` — after the newest-mtime pick (line ~41), refuse to start a bundle whose
  `lib/` lacks `BeanIndexMain` / has < expected jars, so even a non-script deploy can't crash-loop.
- **Reconcile:** the box currently runs manually-staged bundles + a staged preprod genesis; fold
  these into the infra module so a clean `colmena apply` reproduces the running state.

## Next safe move
When the infra repo is on a clean branch: apply #43-preprod + #45-launcher-check together
(`colmena apply --on idx --build-on-target`), verify preprod `:1454` accounting goes `stale:false`,
then handle #44 DNS. Do not `colmena apply` from `wg-userspace-darwin2`.
