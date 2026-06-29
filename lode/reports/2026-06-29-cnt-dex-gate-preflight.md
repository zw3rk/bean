---
type: Report
title: "CNT/DEX gate preflight - 2026-06-29"
---

# CNT/DEX gate preflight - 2026-06-29

Scope: local/operator-input preflight for the remaining CNT/DEX todo gates. This is a no-code
read-only check. It does not close any public coverage, reload, mempool, full-index, authority, or
linear-landing gate.

## Branch State

- Worktree: clean before the preflight report edit.
- Branch relation: `master...HEAD = 0 68`.
- Merge commits in `master..HEAD`: `0`.

## Local Input Checks

No usable mainnet index or production operator inputs were present in this worktree:

```text
MAINNET_LSM_DIR=
MAINNET_OFF_HEAP_INDEX=
/srv/bean-index/lsm/mainnet/current: missing
/srv/bean-index/lsm/mainnet: missing
/srv/bean-index/fg/mainnet-fg.db: missing
snapshots: missing
node-app/db: missing
leios.db: missing
```

Tooling/environment state:

```text
clickhouse-client: missing
wrangler: missing
npx: present
node: present
curl: present
jq: present
cardano-cli: missing
CLICKHOUSE_HTTP_URL=
WORKER_VERSION=
PUBLIC_API_BASE=
```

## Independent Local-Audit Result

`Newton the 4th` (`019f12e8-3d55-75e0-a204-e87d9ae126e2`) independently audited the unchecked
`bean-cnt-dex-analytics.md` and `sentry-observatory-ui-polish.md` entries plus current repo state and
found no newly actionable bounded local implementation/test task after excluding:

- Box B / Box A / Cloudflare production access.
- Production CNT/CIP-26 reload access.
- Controlled mainnet node / real inbound mempool traffic.
- Full mainnet off-heap/LSM or db-sync-equivalent index.
- Primary upstream/source authority for unresolved protocol mappings.
- Final fast-forward-only landing window.

## Remaining Inputs Required

- WingRiders production coverage: Box B export/index paths, Box A ClickHouse promotion, Cloudflare
  Worker/static deploy, and `--require-dex=WINGRIDERS_V2` evidence.
- CNT/CIP-26 refresh: production registry mirror, export/load window, ClickHouse promotion, and public
  route/UI evidence.
- Mempool proof: controlled mainnet node feed, real body capture, stream frames, and live pending/filled
  DEX order traffic.
- Full-index protocol scans: mainnet off-heap/LSM or db-sync-equivalent source for Sundae remaining
  order scans, Muesli AMM/order-book, GeniusYield order-book, and Splash consumed-order evidence.
- Source authority: primary deployed-contract evidence for unresolved Splash/Spectrum and VyFinance
  mappings.
- Linear landing: a final fast-forward-only integration window after accepted local/operator commits.
