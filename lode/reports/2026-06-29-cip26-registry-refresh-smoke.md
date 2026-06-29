---
type: Report
title: "CIP-26 registry refresh smoke - 2026-06-29"
---

# CIP-26 registry refresh smoke - 2026-06-29

Scope: no-secret smoke of the recurring CIP-26 registry mirror refresh path. This validates the public
registry clone, mapping JSON shape checks, deterministic mapping digest, and provenance file output.
It does not close the production CNT reload gate because no Box B mirror, CNT export, ClickHouse
staging swap, Worker route evidence, or dashboard evidence was run.

Artifact directory:
`lode/reports/cip26-registry-refresh-smoke-20260629T143400Z/`

## Command

```bash
RUN_ID=20260629T143400Z
MIRROR="/tmp/bean-cip26-registry-refresh-$RUN_ID/mirror"
OUT="lode/reports/cip26-registry-refresh-smoke-$RUN_ID"
mkdir -p "$OUT"
scripts/cip26-registry-refresh.sh "$MIRROR" 2>&1 | tee "$OUT/cip26-registry-refresh.txt"
cp "$MIRROR/source.properties" "$OUT/source.properties"
find "$MIRROR/mappings" -type f -name '*.json' | wc -l | tr -d ' ' > "$OUT/mapping-count.txt"
```

## Observed State

- Registry repo: `https://github.com/cardano-foundation/cardano-token-registry.git`
- Ref: `master`
- Commit: `f4de24c909a870fd8f29cdb60833c2dac8a0eba6`
- Mapping count: `7966`
- `mappings_sha256`: `09da4aec74d08a889b9f3244356244964717079dde228309e02f54e47af051eb`
- Source metadata: `source.properties`
- Local mirror path used only for this smoke:
  `/tmp/bean-cip26-registry-refresh-20260629T143400Z/mirror`

## Interpretation

The public registry refresh path is currently reproducible and emits the provenance fields required by
the recurring CNT/CIP-26 reload runbook: repo, ref, commit, refresh time, mapping count, mapping
digest, and `cip26_dir`.

The remaining production gate is still unchecked. A real CNT refresh must use the Box B mirror or an
operator-approved refresh, export with `--cip26-dir`, validate non-zero `cip26_rows`, promote through
ClickHouse staging, run public `/v1/cnt/*` evidence, run `cnt-label-audit`, and archive UI evidence.
