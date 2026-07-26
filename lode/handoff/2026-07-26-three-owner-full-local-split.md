---
type: Handoff
title: "Three-owner full local repository split"
date: 2026-07-26
status: active
---

# Three-owner full local repository split

## Outcome

This is the authoritative coordination note for the owner-authorized local source split that starts
from `ad2714026a669a8ec8ead29f699968637db3f82d`.

The required terminal state is:

- `/Users/angerman/Projects/iohk/cardano-bean` — zw3rk Bean node source only;
- `/Users/angerman/Projects/bitgongjakso/cardano-bean` — wallet, relay/swarm, control plane,
  integration testing, setup/manage/monitoring, forge/fork utilities, and node-operations source; and
- `/Users/angerman/Projects/kalxas/cardano-bean` — sentry, ClickHouse, Bean Index, coordinator,
  public data/analytics, and Kalxas operations source.

Each repository must have one authoritative copy of its owned source, retained relevant history,
repository-local build and policy roots, a clean worktree, and independently reproducible local
build/test closure. No remote creation, push, durable artifact publication, deployment, credential
transfer, or live-infrastructure mutation is authorized by this local split.

## Read first

- [Repository boundaries and lean execution](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
- [Three-owner boundary decision](../decisions/0040-three-owner-repository-boundary.md)
- [Post-consumer R3 checkpoint](../reports/2026-07-24-repository-boundary-post-consumer-r3-checkpoint.md)
- [Accepted placeholder retirement](../reports/2026-07-26-placeholder-retirement-9196949a6.md)
- [Prior coordination ledger](2026-07-23-repository-boundary-coordination.md)
- `AGENTS.md` and `CLAUDE.md`

## Accepted state

- Starting source SHA: `ad2714026a669a8ec8ead29f699968637db3f82d`.
- Starting worktree state: clean `master`, no other worktrees, no split or backup branches.
- Starting remote: only `origin=https://github.com/angerman/cardano-bean.git`.
- Target-path collision audit: the two target repository paths do not exist. The existing
  `/Users/angerman/Projects/bitgongjakso/www` repository is out of scope and must remain untouched.
- Provisional manifest state:
  - 8,327 tracked paths;
  - 4,776 zw3rk-retained;
  - 1,160 Kalxas-moved;
  - 284 Bitgongjakso-moved;
  - 1,975 unresolved conditionals;
  - 66 generated/shared-contract;
  - 17 repository-global replacements; and
  - 49 excluded.
- Supported API R3 state: 1,706 rows, 1,602 production type rows, 517 proposed rows, and 1,189
  non-proposed rows assigned exactly once to 84 remediation cards.
- Remote-only gates D-06, D-07, D-12 protected-check administration, and deployment trains remain
  explicitly out of scope. Their local build/provenance equivalents are required.
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md) accepts the local repository
  identities, immutable local artifact scheme, projection/seam constraints, and final evidence
  threshold. It does not accept the final hashes before their tests pass.
- D-04B and the accepted `ledger-api` branch of LEAN-07 are implemented by
  `76694e78b0ff579ce0a6f793c795907d0de3fa96`: the optional from-genesis composition and the
  zero-consumer placeholder module are absent. Normal Bean Index backfill/live-follow remain
  supported; the retired source history remains navigable at `c6dda258c` and `f4699f321`.
- CUT-02 resolves the 1,827-path pre-CUT-01 lode inventory plus CUT-01's generated project
  inventory and D-02B's immutable-ledger-value contract report, for 1,829 exact assignments:
  - 1,029 Kalxas moves;
  - 64 Bitgongjakso moves;
  - 649 zw3rk-retained paths;
  - 71 repository-local generated-index replacements; and
  - 16 preserved cross-repository generated/shared contracts.
- The lode catalog has zero conditionals. Its canonical row-set SHA-256 is
  `66d1325522889ca527e5ab9b4f4ec136e19831d544f52e13ecad6ce4c91dbce9`; the complete
  `config/architecture/lode-ownership.tsv` file SHA-256 is
  `cd986264fe49b861f45b440d8d2ae46c52a8bb3fca150e8dd09c8ba20f3d943a`.
- The resolved manifest SHA-256 values are
  `496f7a2f02e5fa46d2afc048ca7ae4b0129e796fe0c508959d9e4d0a19c2c64e` (universal),
  `5db3ac278dbb8864327b7e7bc7f5434375925919191fefa0e122c1a3f6f10c13`
  (Bitgongjakso), and
  `054e5087751a01377459663394a22540924b57112d50534a0ad54cb3cc9515b8` (zw3rk).

## Execution invariants

1. `master` is never edited directly and advances only by verified fast-forward.
2. No provisional conditional is guessed during extraction. It is first converted to an explicit
   owner, generated root replacement, or exclusion with a tested reason.
3. Downstream repositories receive no duplicated zw3rk source. They consume pinned artifacts built
   from the accepted cut SHA.
4. Local artifact coordinates are immutable and content-addressed. A missing artifact fails closed;
   sibling checkout, composite build, Maven Local, dynamic version, and source-substitution fallbacks
   are forbidden.
5. Kalxas source is cut first, Bitgongjakso second, and zw3rk moved-source removal last.
6. No deploy or remote-mutating target is run. Secrets, state, build output, captures, snapshots, and
   raw operational evidence are excluded and scanned.
7. Every implementation package is committed on a feature branch/worktree, backed up before rebase,
   rebuilt after rebase, fast-forwarded, and cleaned after integration.

## Work packages

| Package | Scope | State | Acceptance |
|---|---|---|---|
| CUT-00 | Freeze this ledger and exact local authority boundary | COMPLETE | `ea3cf8063`; no external mutation |
| CUT-00B | Accept local contract, artifact, and repository decisions | COMPLETE | `a6a16b388`; ADR-0041; no remote/live authority |
| CUT-01 | Generate authoritative project/application inventory | COMPLETE | generated current 27-project/10-distribution truth; stale/retired inventory negatives green |
| CUT-02 | Collapse lode documentation ownership conditionals | COMPLETE | `956978a85`; 1,829 exact assignments; zero lode conditionals |
| CUT-03K | Resolve Kalxas module/API/build boundary | PENDING | zero Kalxas-to-zw3rk source project edges |
| CUT-03B | Resolve Bitgongjakso relay/tool/wallet/API/build boundary | PENDING | zero Bitgongjakso-to-zw3rk source project edges |
| CUT-04 | Build aligned immutable local zw3rk artifact family and BOM | PENDING | standalone clean-cache consumers; digest ledger |
| CUT-05 | Final zero-conditional manifests and root templates | PENDING | `--require-final` passes at one committed SHA |
| CUT-06 | Deterministic history-preserving materializers and disposable rehearsal | PENDING | repeated output/path/history hashes match |
| CUT-07K | Create and validate final local Kalxas repository | PENDING | clean independent build/test/policy closure |
| CUT-07B | Create and validate final local Bitgongjakso repository | PENDING | clean independent build/test/policy closure |
| CUT-08 | Remove moved source from zw3rk repository and validate retained node | PENDING | no moved source; node-only build/test/policy closure |
| CUT-09 | Cross-repository matrix, provenance, secrets, ownership, and cleanup | PENDING | three clean repos, one source owner per path |

## Blockers and pickup points

The current hard local blocker is not repository naming or lode ownership. The three-owner checker
now reports 157 non-lode conditional paths plus the remaining cross-owner source/API graph. CUT-03K,
CUT-03B, and CUT-04 must convert that frontier into testable explicit outcomes before final
materialization.

If work pauses, resume from the first non-complete package above. Reproduce `git status`,
`git worktree list`, the three-owner checker, supported-API checker, and dependency graph before
accepting any returned branch.

## Verification record

| Time | Command/evidence | Result |
|---|---|---|
| 2026-07-26 | `make` | repository target inventory printed successfully |
| 2026-07-26 | `git status`, worktree/branch/remote audit | clean starting master; one worktree; one remote |
| 2026-07-26 | `scripts/check-three-owner-extraction-manifests.sh` | provisional PASS; 1,975 conditionals |
| 2026-07-26 | local sibling collision scan | target repository paths absent; existing website protected |
| 2026-07-26 | read-only materialization audit | local targets collision-free; filter-repo 2.47.0 available through Nix; no LFS/submodule/symlink inputs |
| 2026-07-26 | `scripts/test/project-inventory-test.sh` | CUT-01 PASS: deterministic positive plus stale handwritten, add, remove, reclassification, edge-kind, and missing-default-main negatives |
| 2026-07-26 | `scripts/test/check-dependency-direction-test.sh`; `scripts/check-dependency-direction.sh` | PASS: 29 projects, 82 direct production edges, 9 test/integration edges, 7 live exceptions |
| 2026-07-26 | `scripts/generate-project-inventory.sh --check` | PASS: generated report fresh with 11 application distributions and 4 conditional roots |
| 2026-07-26 | `scripts/test/classify-lode-ownership-test.sh`; `scripts/test/resolve-lode-ownership-test.sh` | PASS: deterministic catalog/resolution positives plus stale catalog, mixed subject, and silent shared-contract re-ownership negatives |
| 2026-07-26 | `scripts/architecture/classify-lode-ownership.sh --check`; `scripts/architecture/resolve-lode-ownership.sh --check` | PASS: 1,829 fresh exact assignments; zero lode conditionals |
| 2026-07-26 | `scripts/test/three-owner-extraction-manifests-test.sh`; `scripts/check-three-owner-extraction-manifests.sh` | PASS: all tracked paths classified; 162 remaining conditionals are non-lode |
| 2026-07-26 | ShellCheck, Bash syntax, license, trailer, native-access, Helidon, relay-proxy, NUL, and lode content/link gates | PASS |
| 2026-07-26 | `scripts/test/check-dependency-direction-test.sh`; generated inventory; focused Bean Index backfill/live-follow test | D-04B/LEAN-07 retirement PASS: 27 projects, 79 production edges, 9 test edges, 5 exceptions; retired settings/D-10/source/entrypoint/conditional negatives green |
| 2026-07-26 | `scripts/check-three-owner-extraction-manifests.sh` at `76694e78b` | provisional PASS; retired trees absent; 157 remaining non-lode conditionals |

## Next safe move

Execute CUT-03K and CUT-03B boundary closure, followed by CUT-04's immutable local artifact family.
Do not create either final repository until CUT-05 passes in final mode at one committed SHA.
