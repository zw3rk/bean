---
type: Handoff
title: "Pre-split worktree and branch audit"
date: 2026-07-23
status: Landed
---

# Pre-split worktree and branch audit

## Landing state

This audit was performed before starting the three-owner repository split. It recovered and landed
the interrupted mempool scalability profile, then classified every local branch/worktree reported by
`scripts/prune-worktrees.sh --dry-run`.

Integration commits:

- `33139985e` — recovered mempool scalability benchmark, evidence, fix plan, and handoff; already
  fast-forwarded to `master`;
- `3eaff8fbc` and `a7ef33222` — salvaged relay-wavefront heartbeat convergence and documentation,
  rebased onto `master` and verified;
- `2a62baab5` — this completed audit, fast-forwarded after both recovered lines.

No remote was pushed and no live service was changed.

## Read first

- [Mempool scalability profiling handoff](2026-07-23-mempool-scalability-profile.md)
- [Mempool scalability profile](../research/performance/mempool-scalability-profiling.md)
- [Mempool scalability fix plan](../plan/mempool-scalability-fix.md)
- [Relay swarm bidirectional rework plan](../plan/relay-swarm-bidirectional-rework.md)
- [Three-owner repository boundary handoff](2026-07-23-three-owner-repository-boundary.md)
- [Repository-boundary execution refresh](2026-07-23-repository-boundaries-execution-refresh.md)

## Classification

### Recovered and integrated

| Branch/worktree | Finding | Action |
|---|---|---|
| `mempool-profile` / `bean-mempool-profile` | Exact interrupted Claude subagent recovered. Original 250k sweep died in O(N²) fixture fill. | Driver repaired, full evidence collected, report/plan committed, rebased, verified, fast-forwarded as `33139985e`; worktree and temporary backup removed. |
| `worktree-agent-a056b83cd1385395d` | Two unique relay-wavefront commits. `TipWavefront.java` carried a literal NUL in a Java string key, making the historical diff binary and blocking rebase. | NUL normalized to the intended `"\u0000"` escape, commits rebased, conflict resolved against current `TipWavefront`, targeted Java/shell/R tests green; fast-forward after this handoff. |

### Already absorbed despite misleading hashes

| Branch/worktree | Evidence | Action |
|---|---|---|
| `cardanoscan-compat-surface` and five duplicate `worktree-agent-*` refs at `18ec711fd` | The 45-commit July 3-5 Kalxas/sentry line was squash-integrated on July 5: `ad44c1839` (Dijkstra headers), `02e1a14d6` (sentry components), `1bc3b7d30` (CF observatory/hardening), `4945c5584` (CF infra/backups), and `5fffda1bb` (LODE). Every file added by the old line exists on current master. | Do not replay 42 patch-id-different historical commits over the evolved files. Preserve the untracked `2026-07-05-sentry-ui-goal.md` until an operator chooses whether to archive it. |
| `review/relay-forge-adoption` | The catalogue exists on master and its later fix report/handoff records the implementations. | Superseded review branch; no merge. |
| `sw-1l-b-reanchor-guard` | Current master contains the later, broader `479d946ee relay: guard + bound the swarm recovery follow (RELAY-2)` plus subsequent relay recovery fixes. | Superseded; no merge. |
| `mithril-live-wiring` | Branch tip is already an ancestor of master. Its sole dirty edit is a comma at the old `NodeConfig` pooltool/Mithril constructor boundary; master fixed that merge in `f29c3f259` and has since extended the constructor. | No unique work; do not apply the stale dirty line. |
| `review/architecture-extraction-2026-07-17` / `bean-architecture-extraction-review` | Clean tip `f5f93b980` is an ancestor of master. Its execution plan landed in `f1c8a654e` and was subsequently refreshed by `c7a147038`, `896203048`, and `77fd485df`. | Already integrated; the clean worktree and merged branch were removed after the post-recovery refresh. |

### Historical reports, not current merge candidates

| Branch/worktree | Reason not merged |
|---|---|
| `forge-aggregate-rca` | Two July 4 documentation commits describe missing VRF-cache and forge-stage telemetry. Current master now has `vrf_cache_status`, `vrf_cache_hit`, schedule telemetry, and expanded forge attribution. Landing the report unchanged would present implemented recommendations as open. |
| `review/2026-07-15-code-security` | Documentation-only review at `03b266328`; its headline POOL-01 and subsequent remediation packages have since landed, while the report still labels them open. Preserve as branch history, not current truth. |

### Provably absorbed cleanup set

The dry-run classifier reported 100 `DEAD` branches, including remediation worktrees, prerebase
backups, old Claude worktree refs, and prior review/fix branches. They are ancestor- or
subject-absorbed into `master`/`leios-m8`. This audit did **not** run the mass `--apply` deletion:
that operation is unrelated destructive cleanup and several paths are useful local build caches.
Run `scripts/prune-worktrees.sh --dry-run` again immediately before any later cleanup, then review
the exact list.

## Verification

Mempool profile:

- `:benchmark:check` after rebase — green;
- 1k/5k exact-N smoke — green;
- 10k/50k/100k exact sweep plus 250k snapshot-copy measurement — complete;
- 10k/50k/100k JMH GC profile — complete;
- 100k contention profile — complete;
- LODE index check — green.

Relay wavefront:

- `HeartbeatWavefrontTest` — green;
- `TipWavefrontTest` — green;
- `TipWavefrontMainTest` — green;
- `scripts/test/relay-tip-wavefront-test.sh` — green, 12 heartbeats across six regions;
- `scripts/test/relay-wavefront-pdf-test.sh` — green; and
- `make relay-wavefront-plot-test` — all populated, heartbeat, empty, heartbeat-only, and
  schema-compatibility checks green.

## Next safe move

The integration and scoped cleanup above are complete. Begin repository-split preparation from clean
`master`, starting with the coordinator and PKG-00/PKG-00B. Before any later mass cleanup, rerun
`scripts/prune-worktrees.sh --dry-run`; preserve a `KEEP` entry if it has new commits or dirty content
not covered by this classification.
