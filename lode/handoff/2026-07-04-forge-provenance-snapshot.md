---
type: Report
title: Forge provenance snapshot (darwin-2, pre-telemetry)
date: 2026-07-04
---

# Forge provenance snapshot — darwin-2, before the telemetry rollout

WP0 of the forge-telemetry rollout ([2026-07-04-forge-telemetry-deployment-todo](2026-07-04-forge-telemetry-deployment-todo.md)):
capture the exact live command line of all three producers **before** any instrumentation change, so
the aggregate forge report / RCA can be reconciled against ground truth. Captured live 2026-07-04.

## Live command lines (all three co-hosted on the 16 GB darwin-2)

| net | port | pid | bundle | protocol-major | leios-wire | leios-produce | forge-veto | spin | heap |
|---|---|---|---|---|---|---|---|---|---|
| preview | 3001 | 9697 | `cardano-bean-d38a8ed33` | **11** | — | — | monitor | on (`--forge-spin-to-boundary`) | `-Xmx3g` |
| preprod | 3002 | 16752 | `cardano-bean-d38a8ed33` | *(default, unset)* | — | — | monitor | on | `-Xmx3g` |
| leios | 3003 | 63060 | `cardano-bean-d38a8ed33` | **11** | `demo` | **absent** | — | on | `-Xmx3g` |

- leios marker: `--target leios-node.play.dev.cardano.org:3001:164` (magic-164 / Musashi).
- 3 `FullNodeMain` JVMs on the box; host `PhysMem 13G used, 2537M unused` (comfortable under `-Xmx3g`).

## Reconciliation with the RCA handoff

- The RCA handoff's stated facts — **leios runs `--protocol-major 11` and NO `--leios-produce`** — are
  **STILL VALID** after this session's bundle unification. The RCA comparison is intact; do not add
  `--leios-produce` or bump leios to major 12 as part of the telemetry work (it would invalidate the
  comparison).
- **CHANGED since the handoff was written:** all three producers were unified onto the master bundle
  **`cardano-bean-d38a8ed33`** (was preview/preprod `c3c35289e`, leios `47979af07`) and right-sized to
  **`-Xmx3g`** (was `5g`) on 2026-07-03/04. leios still launches from `ops/darwin-2/leios-supervisor.sh`
  (its own supervisor, for the Musashi genesis-reset logic); preview/preprod from
  `ops/darwin-2/bean-node.sh`. See [[producers-on-master-d38a8ed33-xmx3g]].
- **preprod carries no explicit `--protocol-major`** (uses the resolved default) while preview pins
  `11` — a per-net difference WP1's `protocol_major` / `resolved_era` fields should record so the
  aggregate never has to infer it.

## Open questions (answered)

- *Is leios launched from the tracked supervisor?* — Yes, `ops/darwin-2/leios-supervisor.sh` (git-tracked;
  `bean-node.sh` has no leios case).
- *All three co-hosted on the 16 GB box?* — Yes.
- *Is the preprod schedule built-but-failing-guards, or not-built-in-time?* — Not-built-in-time:
  `buildFor` defers on null σ from the churning distribution (#114). WP2 will make this live-provable.
