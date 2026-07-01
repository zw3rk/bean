---
type: Report
title: "bean-index Leios remote no-Leios query gate - 2026-07-01"
---

# bean-index Leios remote no-Leios query gate - 2026-07-01

Host: `idx.kalxas.com`

Candidate revision: `cf8b18c41`

Purpose: verify that the staged Leios-ready candidate does not regress canonical query latency when
Leios is disabled.

## Inputs

- Baseline binary:
  `/home/angerman/cardano-bean/dist/cardano-bean-index-176c0972f-linux-x86_64/bin/bean-index`
- Candidate binary:
  `/srv/bean-index/leios-readiness/source-cf8b18c41/dist/cardano-bean-index-dev-linux-x86_64/bin/bean-index`
- ImmutableDB: `/srv/bean-index/fg/preview-fg.db`
- LSM dir: `/srv/bean-index/lsm/preview/current`
- Isolated RocksDB profile dir:
  `/srv/bean-index/leios-readiness/rocksdb-preview-profile-shared`
- Baseline report:
  `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tbaseline-deployed-no-leios`
- Candidate report:
  `/srv/bean-index/leios-readiness/reports/query-profile/20260701Tcandidate-cf8b18c41-no-leios`
- Comparison report:
  `/srv/bean-index/leios-readiness/reports/query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios`

The profile did not open or mutate the live preview RocksDB directory
`/srv/bean-index/rocksdb/preview/current`.

## Result

Comparison:

```properties
compared_routes=76
regressions=0
incomparable_routes=0
p50_factor=1.25
p95_factor=1.25
absolute_slack_ms=2.0
excluded_category_regex=^(known_heavy|suspect)$
```

Both reports used `leios_enabled=false`, the same `network`, `immutabledb`, `lsm_dir`,
`rocksdb_dir`, and route/category filters, and neither runtime command file contained `--leios`.

Report row counts:

| report | routes | errors | slow |
|---|---:|---:|---:|
| baseline | 96 | 200 | 0 |
| candidate | 96 | 200 | 0 |

The 200 non-2xx rows are expected miss/invalid lookup probes and are excluded by the comparator.
Known-heavy and suspect categories were excluded from this gate.

Local copied artifact:

- `lode/reports/bean-index-query-profile-compare/20260701Tcandidate-cf8b18c41-vs-deployed-no-leios/`

## Bundle Check

Remote candidate dist contained:

```text
libblst.so
libsecp256k1.so
libsodium.23.so
libstdc++.so.6
```

## Operational Finding

During post-run service verification, `bean-index-preview.service` was failing on the live RocksDB
backend because `/srv/bean-index/rocksdb/preview/current/projections/bean-index-projections.properties`
had a manifest tip behind the RocksDB index tip. The service was restored with a runtime systemd
override:

```ini
[Service]
Environment="BEAN_BACKEND=lsm"
```

After the LSM catch-up completed, local health checks on `idx.kalxas.com` returned:

```text
http://127.0.0.1:1442/health 200
http://127.0.0.1:1337/health 200
http://127.0.0.1:1443/dex/pools 200
```

Follow-up: repair or rebuild the live preview RocksDB projection bundle before removing the runtime
LSM override or rebooting the host.
