---
type: Handoff
title: "PKG-08B pending-DEX extraction"
date: 2026-07-26
status: ready-for-forge
---

# PKG-08B pending-DEX extraction

## Landing state

- Branch: `split/pkg08-dex-pending-9196949a6`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-pkg08-dex-pending`
- Accepted parent: PKG-08A `9698d30f6`
- Red test: `5dfb22600`
- Source/module/test implementation: `b9de906ab`
- Shared registration, graph metadata, and generated inventory are isolated in the final commit
  following this handoff.

## Read first

- [PKG-08B implementation report](../reports/2026-07-26-pkg-08b-dex-pending-b9de906ab.md)
- [Repository boundaries and lean execution](../plan/2026-07-18-repository-boundaries-and-lean-execution.md)
- [Three-owner full local split](2026-07-26-three-owner-full-local-split.md)
- [CNT/DEX review-fix handoff](2026-07-02-cnt-dex.md)
- [Sentry mempool-feed runbook](../runbooks/sentry-mempool-feed.md)

## Accepted state

`dex-pending` owns exactly 18 JSON-free production types in
`com.zw3rk.bean.dex.pending`. Bean Index retains index/pool/query/audit/backfill adapters.
Sentry owns transaction/output conversion, event JSON, bounded snapshot JSON, and fixture Bech32.
There is no sentry production or test import from Bean Index.

The public compatibility bridges taking `DexRegistry`, ledger `Transaction`, or
`Transaction.Input` are intentionally absent. Do not reintroduce them during conflict resolution.

## Blockers and pickup points

There is no implementation blocker. The only pickup work is mechanical integration:

1. rebase the commit stack onto the accepted forge tip;
2. resolve only shared `settings.gradle.kts`, module-layer, dependency-test, and generated-inventory
   conflicts;
3. rerun focused checks with `--max-workers=1`;
4. fast-forward after review; and
5. perform the global supported-API census and three-owner manifest regeneration after all
   structural packages land.

The earlier full Bean Index run's sole failure was the pre-existing concurrent-read benchmark
environmental assertion. The final clean-tip combined artifact, sentry, and full Bean Index check
then passed with one worker.

## Verification

- `nix develop -c gradle :dex-pending:check --max-workers=1`
- `nix develop -c gradle :bean-index:test --tests 'com.zw3rk.bean.index.dex.*' --max-workers=1`
- `nix develop -c gradle :sentry-ingest:check --max-workers=1`
- `scripts/check-dependency-direction.sh`
- `scripts/check-helidon-module-boundary.sh`
- `scripts/check-native-access-boundary.sh`
- `nix develop -c gradle :sentry-ingest:dependencies --configuration runtimeClasspath`
- `git diff --check`

## Next safe move

Commit the shared registration/graph/inventory delta last, then hand the exact commit stack to the
forge integrator. Do not run the global API census or final manifest generator in this worktree.
