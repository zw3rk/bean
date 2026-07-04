---
type: Handoff
title: "Forge adoption defect fixes handoff"
date: 2026-07-04
status: Implementation partial; FAD-17/FAD-18/FAD-20 fixed, producer correctness remaining
---

# Forge adoption defect fixes handoff

## Landing state

Implementation was completed in a separate worktree/branch:

- worktree: `/Users/angerman/Projects/iohk/bean-fad-fixes`
- branch: `fix/forge-adoption-defects`
- base in this worktree: `2c1d913cc docs(forge): catalogue relay adoption defects`
- amended catalogue source reconciled from: `5306f3e30 docs(forge): deepen adoption defect catalogue`

Commits on top of the catalogue:

1. `ca930c7de relay: verify fetched blocks before serving`
2. `0c5502ce1 network: harden mux liveness and tx submission`
3. `1af9cbffd relay: enforce relay-auth certificate policy`
4. `a4e37c5cb producer: track led-slot outcomes and diffusion pulls`
5. `188ea6098 ops: add forge adoption evidence gates`
6. `455a707f8 docs: record forge adoption defect fixes`
7. `f9f148155 docs(forge): reconcile adoption defect status`
8. `f7054c8b9 producer: pack forge body within block limits`
9. `4df7b9cb8 producer: stamp live enacted protocol major`
10. current slice: `producer: gate relaxed mempool from forge`

## Read-first links

1. [Original catalogue](../reports/2026-07-04-forge-adoption-defect-catalogue.md)
2. [Fix status report](../reports/2026-07-04-forge-adoption-defect-fixes.md)
3. [Forge adoption operational gates](../runbooks/forge-adoption-ops-gates.md)
4. [Relay auth keygen runbook](../runbooks/relay-auth-keygen.md)
5. [Adoption latency plan](../plan/adoption-latency.md)

## Accepted state

- FAD-01/02/03/04 correctness foundation is fixed with regression tests.
- FAD-05/06/07/12/13 security/liveness package is fixed with regression tests.
- FAD-08 preview rolls to tip-delivery ranking by default with an env rollback; preprod remains gated.
- FAD-09 writes `led-slot-outcomes-<network>.csv` rows and JFR leadership reasons for observable led
  outcomes; the final per-led-slot adoption ledger is not implemented yet.
- FAD-16 backfills early pulls, records total pull counts beyond the first ten timing samples, and
  observes optimized `blockRange` serves per decoded block.
- FAD-17 is fixed for the full producer path: live pparams retain block body/ex-unit limits,
  producer packing selects an in-budget subset, Dijkstra certificate segment bytes are accounted for,
  only selected mempool entries are drained, and `ForgeLoop` has a final fail-closed body-size guard.
- FAD-18 is fixed for the full producer path: each forge reads the live enacted pparams supplier for
  the header protocol major and Dijkstra/Conway era choice; explicit `--protocol-major` remains fixed
  and logs as a devnet/test-only override.
- FAD-20 is fixed fail-closed for producer content: relaxed mempools remain usable for observation
  and diffusion, but RB forge packing and Leios EB forging ignore relaxed or UTxO-only contents and
  forge empty bodies until UTxO + pparams full validation is armed.
- FAD-10/11/14/15 are reclassified as operational gates with concrete scripts/runbook evidence, but
  still require live reach/topology/memory/resource evidence before production claims.
- FAD-19 remains open producer correctness/security work.

## Blockers / pickup points

Production evidence is still required for operational FADs:

- Run `scripts/relay-reach-sample.sh` on schedule and require `scripts/forge-adoption-ops-gate.sh`
  to pass before claiming relay reach is adequate.
- Run `scripts/darwin2-resource-sample.sh` on schedule and require the same gate before changing
  spin windows, co-hosting, or forge-veto enforcement.
- For Leios Fly producer fan-out, set `LEIOS_MODE=producer-fanout` and override
  `LEIOS_UPSTREAM_HOST/PORT`; capture startup logs and a health sample proving the relay follows the
  bean producer tip.
- Keep `--forge-veto monitor` until tip-delivery rollout evidence exists; do not enforce from the
  old wall-clock gap alone.

Producer correctness implementation remains:

1. FAD-19: fail closed for public-network snapshot trust unless an explicit dev/test override is active
   and recorded.
2. FAD-09: finish the single per-led-slot adoption ledger and KPI numerator/denominator join.

## Verification

The existing branch recorded focused Gradle suites in the fix status report. Re-run the relevant suites
after each new producer slice; do not rely on the old branch record after changing shared pparams,
forge, or mempool code.

FAD-17 verification completed in this worktree:

- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.SnapshotLoaderTest`
- `:consensus:test --tests com.zw3rk.bean.consensus.BlockPackerTest`
- `:node-app:compileTestJava`
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest`

FAD-18 verification completed in this worktree:

- red test: missing `ProducerWiring.forgeProtocolMajorSupplier(...)` helper failed compilation.
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest.protocolMajorSupplierTracksLiveServedPparams --tests com.zw3rk.bean.node.ProducerWiringTest.explicitProtocolMajorOverrideStaysFixedAndIgnoresLivePparams`
- `:node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest`

FAD-20 verification completed in this worktree:

- red test: missing `Mempool.isFullValidationEnabled()` and
  `ProducerWiring.forgeableMempoolSnapshot(...)` failed compilation.
- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.MempoolTest.validationPostureIsObservableForForgeSafety :node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest.fullValidationMempoolCanFeedForge --tests com.zw3rk.bean.node.ProducerWiringTest.relaxedMempoolCannotFeedForge --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest.relaxedMempoolYieldsNoEbEvenWhenItHoldsTransactions`
- `:ledger-conway:test --tests com.zw3rk.bean.ledger.conway.MempoolTest :node-app:test --tests com.zw3rk.bean.node.ProducerWiringTest --tests com.zw3rk.bean.node.leios.LeiosProducerNotifierTest --tests com.zw3rk.bean.node.regression.Regression_137_leios_eb_forge_drains_mempool`
- attempted `LeiosDemoWireLoopbackTest` failed before the mempool path on native `libblst.dylib`
  initialization in this direct-shell environment.

The direct broad `:consensus:test` run is not a valid FAD-17 signal in this shell: it ran unrelated
native crypto/BLS tests and failed on native initialization (`SymbolLookup` / `BlsVote`) before the
focused packer surface.

Additional shell checks passed:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
```

`scripts/forge-adoption-ops-gate.sh` was exercised against synthetic passing and failing CSV inputs.

## Next safe move

Implement FAD-19 next with red/green tests: public-network snapshot trust must fail closed unless
artifacts verify or an explicit dev/test override is active. Then run `bash scripts/lode-index.sh`
and `bash scripts/lode-index.sh --check` after updating the report/handoff.
