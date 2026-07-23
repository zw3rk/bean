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
- `2a62baab5` — the initial completed audit, fast-forwarded after both recovered lines;
- `1e4620010` — preserved the missing historical remediation registry/source review, marked their
  status explicitly, repaired the remaining OKF/NUL defects, and made `make docs-check` green.

After that integration, the operator authorized complete local cleanup. At source tip `1e4620010`
the repository had one clean `master` worktree, one local branch, no stashes, and
`scripts/prune-worktrees.sh --dry-run` reported zero `KEEP` and zero `DEAD`.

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
| `cardanoscan-compat-surface` and five duplicate `worktree-agent-*` refs at `18ec711fd` | The 45-commit July 3-5 Kalxas/sentry line was squash-integrated on July 5: `ad44c1839` (Dijkstra headers), `02e1a14d6` (sentry components), `1bc3b7d30` (CF observatory/hardening), `4945c5584` (CF infra/backups), and `5fffda1bb` (LODE). Every file added by the old line exists on current master. | The obsolete untracked Sentry UI goal was reviewed and discarded; the worktree and all six refs were removed. |
| `review/relay-forge-adoption` | The catalogue exists on master and its later fix report/handoff records the implementations. | Superseded review worktree/branch removed. |
| `sw-1l-b-reanchor-guard` | Current master contains the later, broader `479d946ee relay: guard + bound the swarm recovery follow (RELAY-2)` plus subsequent relay recovery fixes. | Superseded worktree/branch removed. |
| `mithril-live-wiring` | Branch tip is already an ancestor of master. Its sole dirty edit is a comma at the old `NodeConfig` pooltool/Mithril constructor boundary; master fixed that merge in `f29c3f259` and has since extended the constructor. | The stale dirty line was discarded and the worktree/branch removed. |
| `review/architecture-extraction-2026-07-17` / `bean-architecture-extraction-review` | Clean tip `f5f93b980` is an ancestor of master. Its execution plan landed in `f1c8a654e` and was subsequently refreshed by `c7a147038`, `896203048`, and `77fd485df`. | Already integrated; the clean worktree and merged branch were removed after the post-recovery refresh. |

### Historical reports, not current merge candidates

| Branch/worktree | Reason not merged |
|---|---|
| `forge-aggregate-rca` | Two July 4 documentation commits describe missing VRF-cache and forge-stage telemetry. Current master now has `vrf_cache_status`, `vrf_cache_hit`, schedule telemetry, and expanded forge attribution. The stale worktree/branch were removed rather than presenting implemented recommendations as open. |
| `review/2026-07-15-code-security` | The missing source review and remediation registry were carried into `master` with explicit historical notices in `1e4620010`. The redundant kickoff prompt and generated-index dirt were discarded; both old security-review worktrees/branches were removed. |

### Provably absorbed cleanup set

The final reviewed cleanup set contained 99 `DEAD` branches/worktrees, including remediation
worktrees, prerebase backups, old Claude worktree refs, and prior review/fix branches. The approved
`--apply` cleanup removed them; one locked worktree had already lost its directory and required an
explicit unlock/prune before its branch could be deleted.

Seven additional detached build/deploy worktrees were outside the branch classifier. Each was clean
and its detached commit was an ancestor of `master`; their roughly 15 GiB of generated build/JDK
artifacts were deleted. The protected `leios-m8` tip had zero commits not already in `master`
(`master` was 961 commits ahead), so its clean worktree and branch were also removed.

A filesystem-level scan then found five older unregistered build/deploy residues whose `.git`
pointers targeted already-removed worktree metadata, plus one empty orphaned Claude-agent cache
directory. The five trees contained old `dist/` bundles and Gradle caches, not live branches; their
roughly 2.1 GiB of generated artifacts and the empty agent residue were deleted by exact path.

Two remaining stashes were inspected before deletion. Their Bean-index Datalog/R PRDs were already on
`master` with later additions, their OKF frontmatter repairs had landed, and their forge-metrics
changes had landed as dedicated commits before a later plotting-library refactor. Both stash refs
were therefore dropped as fully absorbed/superseded.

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

Clean-slate and documentation gates:

- `nix develop --accept-flake-config -c make docs-check` — green;
- `git worktree list --porcelain` — only the main `master` worktree;
- `git branch --format='%(refname:short)'` — only `master`;
- `git stash list` — empty;
- `scripts/prune-worktrees.sh --dry-run` — zero `KEEP`, zero `DEAD`;
- `git status --porcelain=v1` — empty.

## Next safe move

Begin repository-split preparation from clean `master`, starting with the coordinator and
PKG-00/PKG-00B. Any new work must use a newly created, package-scoped feature worktree from the
coordinator-recorded `BASE_SHA`; there is no inherited local worktree, branch, or stash state.
