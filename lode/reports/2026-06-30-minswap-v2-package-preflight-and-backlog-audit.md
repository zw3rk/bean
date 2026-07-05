---
type: Report
title: "Minswap V2 package preflight and backlog audit - 2026-06-30"
---

# Minswap V2 package preflight and backlog audit - 2026-06-30

Scope: close the locally actionable Minswap V2 package-readiness probe and refresh the next
parallel-agent backlog split while the Muesli/GeniusYield worker remains blocked on complete mainnet
index input. This report does not claim production deploy, Minswap V2 runtime freshness, live
pending/filled proof, new public DEX coverage, recurring CNT/CIP-26 reload health, or final landing.

## Branch State

- Branch: `work/cnt-dex-followups`
- Starting commit: `fbb64de1d`
- Branch relation before this report: `master...HEAD = 0 137`
- Merge commits in `master..HEAD`: `0`

## Local Package Preflight

The first `make sentry-release` attempt built the sentry install distributions successfully, then
failed during packaging because host macOS `tar` does not support `--sort=name`. The release target
now invokes the tar step through `$(NIX)`, matching the Makefile convention that real actions run
inside `nix develop`.

Commands:

```sh
make sentry-release

SENTRY_RELEASE_TARBALL=build/bean-sentry-dist-fbb64de1d.tar.gz \
SENTRY_RELEASE_HASH='sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=' \
  scripts/cnt-dex-gate-preflight.sh \
    --require-lane=minswap-v2 \
    --out-dir=lode/reports/cnt-dex-gate-preflight-20260630T012000Z
```

2026-07-05 source refresh: this report's historical artifact used the old package/runtime split. The
current preflight helper has one `minswap-v2` lane and directory output via `--out-dir`.

Result:

- `make sentry-release`: passed after the GNU tar portability fix.
- Tarball: `build/bean-sentry-dist-fbb64de1d.tar.gz` (ignored build artifact; not committed).
- SRI hash: `sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=`.
- Historical artifact: `lane_minswap_v2_package_ready=true` and
  `lane_minswap_v2_runtime_ready=false`. Current source reports the unified `minswap-v2` lane.
- Runtime blockers remain:
  `minswap_v2_pool_pairs_url controlled_topology cardano_node cardano_socket clickhouse worker_version`.

## Parallel Audit Results

- WingRiders production coverage (`Sartre the 4th`, `019f1620-32ed-7df0-8767-e1f5a595c3ee`):
  remains blocked on `immutabledb_or_raw_export clickhouse worker_version`, plus public
  `WINGRIDERS_V2` route, label, dashboard, and `public_coverage_ready=true` evidence. No bounded
  local WingRiders implementation/test item remains without Box B raw/export input, Box A
  ClickHouse, Worker metadata, and public route evidence.
- CNT/CIP-26 recurring reload and label health (`Rawls the 4th`,
  `019f1620-4d36-7873-990f-d92d0690f507`): remains blocked on
  `registry_mirror mainnet_index clickhouse`; formal operational evidence also needs
  `WORKER_VERSION` and a real reload/deploy target. Current public label evidence is drift-only for
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- Deterministic mempool/live pending proof (`Popper the 4th`,
  `019f1620-6a2e-71e0-b223-dc7c94e4f382`): remains blocked on controlled mainnet node input,
  cardano-node/socket, ClickHouse, Worker version, production runtime access, captured body rows,
  and live decoded pending plus filled/reconciled evidence. The synthetic local evidence path is
  already covered and does not close mainnet proof.
- Worker/static deploy evidence and linear landing (`Volta the 4th`,
  `019f1620-8433-7b63-8093-7b8fd0dd09a4`): remains blocked on a concrete deploy/reload target,
  Cloudflare token, Worker metadata/version, production ClickHouse evidence, route samples,
  screenshot/HTML evidence, and final fast-forward-only landing after accepted evidence.

## Todo Reconciliation

- [x] Local Minswap V2 package preflight historically had a tarball/hash artifact and a green
  `minswap-v2-package` lane; current source supersedes that with the unified `minswap-v2` lane.
- [x] The release packaging portability regression is fixed and guarded by
  `scripts/test/bean-sentry-package-test.sh`.
- [x] The next parallel backlog batch has been refreshed by read-only agents for WingRiders,
  CNT/CIP-26, deterministic mempool/live proof, and Worker/static deploy/linear landing.
- [ ] Minswap V2 production runtime evidence remains open until the deployed sentry-ingest points at
  the bean-index pool-pair snapshot, cache freshness is proven, and live pending plus filled evidence
  is archived.
- [ ] WingRiders public coverage remains open until production export/load/deploy and route evidence
  prove `WINGRIDERS_V2` in `public_row_dexes`.
- [ ] CNT/CIP-26 recurring reload health remains open until the next production refresh uses the Box B
  registry mirror, complete mainnet index, staged ClickHouse promotion, and public label evidence.
- [ ] Deterministic mainnet mempool and live pending/filled proof remain open until controlled-node
  body capture, stream frames, decoded order, consumed-output reconciliation, and browser evidence
  are archived.
- [ ] Worker/static deploy/status evidence and final branch landing remain open until a real
  deploy/reload target exists and the branch can be fast-forwarded without a merge commit.
