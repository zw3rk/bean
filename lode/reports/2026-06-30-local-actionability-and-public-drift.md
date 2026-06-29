---
type: Report
title: "Local actionability fixes and public drift - 2026-06-30"
---

# Local actionability fixes and public drift - 2026-06-30

Scope: record the bounded local work found after the post-mempool backlog batch, plus a fresh
no-secret public drift recheck. This does not close WingRiders production coverage, recurring
CNT/CIP-26 reloads, Worker/static deploy evidence, deterministic mainnet mempool capture, live
pending/filled proof, full-index protocol discovery, source authority, or final landing.

## Local fixes

- `05cb4841e` includes `sentry-validator` in the `packages.bean-sentry` wrapper. The release bundle
  already contains `sentry-validator`, and the NixOS module can create validator services, so the
  package now installs all five app launchers. `scripts/test/bean-sentry-package-test.sh` builds the
  package from a synthetic tarball, checks all launchers, and fails a legacy bundle that omits
  `sentry-validator`.
- `1396c12b3` fixes observatory DEX/CNT formatting. DEX pool reserves now format both reserve sides
  with side labels and scale only ADA/lovelace amounts. CNT rows now render through
  `cntTokenDisplayName(t)` directly, so ticker/name metadata cannot be bypassed by a stale raw
  `label` field.
- `c8891629e` makes `cntDexExport --dex=<DEX>` fail closed for enum filters that are not wired into
  the selected network registry. This prevents local-only enum values from producing silent empty
  exports on the default CLI path.

## Focused verification

```sh
bash scripts/test/bean-sentry-package-test.sh
nix develop --accept-flake-config -c shellcheck scripts/test/bean-sentry-package-test.sh
nix develop --accept-flake-config .#coordinator-cf -c \
  node --test --experimental-transform-types cloud/sentry-api-cf/test/panel-format.test.ts
nix develop --accept-flake-config -c gradle --no-daemon \
  :bean-index:test --tests com.zw3rk.bean.index.CntDexExportMainTest --rerun-tasks
```

## Public drift evidence

Fresh no-secret evidence is archived under:

- [`public-dex-cnt-recheck-20260629T215752Z/`](public-dex-cnt-recheck-20260629T215752Z/)
- [`public-mempool-recheck-20260629T215752Z/`](public-mempool-recheck-20260629T215752Z/)

Commands:

```sh
bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T215752Z

bash scripts/public-mempool-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T215752Z
```

Public status remains Worker `0.1.0+220462deb1f7`, git SHA
`220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed at `2026-06-29T13:12:20Z`.

Public DEX rows remain `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`; `WINGRIDERS_V2` is still
implemented-only. CIP-26/CNT evidence passed with `rows=100`, `cip26_rows=80`; the DEX label audit
passed with `labels=30216`; the CNT label audit passed with `registry_rows=102`, `labels=125`.

The public mainnet mempool route is reachable but still returned zero rows:

- `row_count=0`
- `body_rows=0`
- `id_only_rows=0`

## Remaining gates

- WingRiders public coverage still needs Box B export/backfill, Box A ClickHouse promotion,
  public-route evidence with `public_row_dexes=WINGRIDERS_V2`, and dashboard evidence.
- Deterministic mainnet mempool and live pending/filled proof still require a controlled mainnet
  inbound feed with body bytes, stream frames, decoded pending order, filled reconciliation, and
  browser evidence.
- Muesli/GeniusYield/Sundae/Splash full-index work still requires a complete mainnet off-heap/LSM
  index or equivalent indexed source.
- Splash/Spectrum and VyFinance source authority still require primary deployed-source/hash evidence
  or signed operator authority.
