---
type: Report
title: "Preview bean-index LSM smoke"
---

# Preview bean-index LSM Smoke

Date: 2026-06-26

Evidence directory: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z`

Network: `preview`

LSM directory: `/srv/bean-index/lsm/preview/current`

ImmutableDB: `/srv/bean-index/fg/preview-fg.db`

## Validation

The evidence validator passed for every mapped preview smoke todo item.

# Preview LSM Todo Evidence

| Verdict | Todo item | Evidence | Note |
|---|---|---|---|
| PASS | Run preview smoke preflight before generation, runtime, and cutover evidence capture. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/preflight.properties` | verdict=pass |
| PASS | Run preview smoke preflight before generation, runtime, and cutover evidence capture. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/preflight/preflight.tsv` | file exists and is non-empty |
| PASS | Build a complete preview LSM generation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | file exists and is non-empty |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | schemaVersion=1 |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | network=preview |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | tipSlot=115448116 |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | tipHash=6a08ca2ffa6deffedef1bd9ad9a79ddafebce6c5275c90296848c815e538ffd2 |
| PASS | Confirm preview LSM generation includes a projection bundle. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-file-sha256.tsv` | file exists and is non-empty |
| PASS | Confirm preview LSM generation includes a projection bundle. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-consistency.properties` | verdict=pass |
| PASS | Validate projection manifest paths, hashes, and tips, not just main manifest entries. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-manifest-consistency.properties` | verdict=pass |
| PASS | Record preview LSM manifest tip and projection manifest hashes before runtime start. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | file exists and is non-empty |
| PASS | Record preview LSM manifest tip and projection manifest hashes before runtime start. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-manifest-evidence.properties` | file exists and is non-empty |
| PASS | Start LSM runtime on alternate local ports. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | file exists and is non-empty |
| PASS | Start or keep snapshot runtime on comparison ports. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot/statuses.tsv` | file exists and is non-empty |
| PASS | Verify preview can run LSM and snapshot services side by side on alternate ports. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/port-overlap.properties` | verdict=pass |
| PASS | Verify preview can run LSM and snapshot services side by side on alternate ports. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | verdict=pass |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | lsm_pid=20626 |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | snapshot_pid=20695 |
| PASS | Record side-by-side runtime liveness after probes and validate it. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | lsm_pid_alive_after_probe=pass |
| PASS | Record side-by-side runtime liveness after probes and validate it. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | snapshot_pid_alive_after_probe=pass |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | keep_started=true |
| PASS | Capture exact LSM runtime command and environment variables. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | file exists and is non-empty |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --backend=lsm |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --lsm-dir= |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --immutabledb= |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --network=preview |
| PASS | Capture exact LSM runtime command and environment variables. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.environment.properties` | file exists and is non-empty |
| PASS | Capture exact snapshot comparison command and environment variables. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | file exists and is non-empty |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --backend=snapshot |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --snapshot= |
| PASS | Validate captured runtime commands contain required backend flags. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --network=preview |
| PASS | Capture exact snapshot comparison command and environment variables. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.environment.properties` | file exists and is non-empty |
| PASS | Capture GET /health output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-kupo-health.body` | lsm-kupo-health body and shape are valid JSON evidence |
| PASS | Capture GET /matches output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-kupo-matches.body` | lsm-kupo-matches body and shape are valid JSON evidence |
| PASS | Capture GET /rich/cnt/tokens?limit=0 output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-rich-cnt-tokens.body` | lsm-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Capture GET /rich/dex/pools output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-rich-dex-pools.body` | lsm-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Capture UtxoRPC ReadTip output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-utxorpc-readtip.body` | lsm-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Capture Ogmios queryNetwork/tip output from LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-ogmios-tip.body` | lsm-ogmios-tip body and shape are valid JSON evidence |
| PASS | Compare LSM and snapshot route response statuses. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | file exists and is non-empty |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-kupo-health compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-kupo-matches compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-rich-cnt-tokens compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-rich-dex-pools compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-ogmios-tip compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-utxorpc-readtip compared |
| PASS | Compare LSM and snapshot route response statuses. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | status.verdict=pass |
| PASS | Compare LSM and snapshot JSON shapes. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/shape-comparison.tsv` | file exists and is non-empty |
| PASS | Compare LSM and snapshot JSON shapes. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | shape.verdict=pass |
| PASS | Compare LSM and snapshot JSON shapes. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/shape-comparison.tsv` | no shape-diff entries |
| PASS | Compare selected route counts where they are expected to match. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/count-comparison.tsv` | file exists and is non-empty |
| PASS | Compare selected route counts where they are expected to match. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | count.verdict=pass |
| PASS | Require non-zero selected count comparison coverage in LSM-vs-snapshot validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | count.compared=3 |
| PASS | Verify LSM tip is at or newer than the base LSM tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/tip-vs-manifest.properties` | verdict=pass |
| PASS | Verify DEX routes are available and not disabled or 404. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/dex-route-evidence.txt` | verdict=pass |
| PASS | Restart LSM runtime. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | file exists and is non-empty |
| PASS | Repeat smoke checks after restart. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | file exists and is non-empty |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-kupo-health.body` | lsm-after-kupo-health body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-kupo-matches.body` | lsm-after-kupo-matches body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-rich-cnt-tokens.body` | lsm-after-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-rich-dex-pools.body` | lsm-after-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-ogmios-tip.body` | lsm-after-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-utxorpc-readtip.body` | lsm-after-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | rebuild_requested=false |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | manifest_same_after_restart=pass |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | projection_bundle_same_after_restart=pass |
| PASS | Exercise live follow for at least one block. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/live-follow-evidence.properties` | verdict=pass |
| PASS | Verify a followed block advances the served tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/live-follow-evidence.properties` | verdict=pass |
| PASS | Verify a followed block is available through volatile block store reads. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Verify a followed block is available through volatile block store reads. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Verify a followed block is available through volatile block store reads. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Verify a followed block is available through volatile block store reads. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | hash matches live-follow-after.json |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_observed=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_from_slot=112320102 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_to_slot=1000 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback slot direction 112320102 -> 1000 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-tip.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-tip.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/event.log` | file exists and is non-empty |
| PASS | Verify rollback reverts live overlay state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Verify rollback reverts live overlay state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Verify rollback reverts live overlay state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Verify rollback reverts projection state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Verify rollback reverts projection state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Verify rollback reverts projection state. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | status.verdict=pass |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | shape.verdict=pass |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | url.verdict=pass |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | file exists and is non-empty |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | file exists and is non-empty |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-kupo-health.body` | public-before-kupo-health body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-kupo-matches.body` | public-before-kupo-matches body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-rich-cnt-tokens.body` | public-before-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-rich-dex-pools.body` | public-before-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-ogmios-tip.body` | public-before-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-utxorpc-readtip.body` | public-before-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-kupo-health.body` | public-after-kupo-health body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-kupo-matches.body` | public-after-kupo-matches body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-rich-cnt-tokens.body` | public-after-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-rich-dex-pools.body` | public-after-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-ogmios-tip.body` | public-after-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-utxorpc-readtip.body` | public-after-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-kupo-health.body` | public-kupo-health body and shape are valid JSON evidence |
| PASS | Require all public smoke routes in final public cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-kupo-matches.body` | public-kupo-matches body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-rich-cnt-tokens.body` | public-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-rich-dex-pools.body` | public-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Switch preview public service to LSM. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-ogmios-tip.body` | public-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require all public smoke routes in final public cutover validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-utxorpc-readtip.body` | public-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Capture exact public cutover command, revision, or service state before public-after validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-cutover.properties` | verdict=pass |
| PASS | Capture exact public cutover command, revision, or service state before public-after validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-cutover.properties` | cutover_evidence=publish /home/angerman/cardano-bean/dist/cardano-bean-index-zz-lsm-706b33cb-linux-x86_64 and sudo systemctl restart bean-index-preview.service |
| PASS | Switch preview public service to LSM. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | status.verdict=pass |
| PASS | Switch preview public service to LSM. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | shape.verdict=pass |
| PASS | Switch preview public service to LSM. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | tip.verdict=pass |
| PASS | Keep snapshot service and data intact after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot/statuses.tsv` | file exists and is non-empty |
| PASS | Keep snapshot service and data intact after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-after/statuses.tsv` | file exists and is non-empty |
| PASS | Keep snapshot service and data intact after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | status.verdict=pass |
| PASS | Keep snapshot service and data intact after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | shape.verdict=pass |
| PASS | Require snapshot-after count verdict in snapshot intact validation. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | count.verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/evidence.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/restart-evidence.properties` | manifest_same_after_restart=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/restart-evidence.properties` | projection_bundle_same_after_restart=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/live-follow-evidence.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | hash matches live-follow-after.json |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_observed=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_from_slot=112320102 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_to_slot=1000 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback slot direction 112320102 -> 1000 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-tip.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-tip.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/event.log` | file exists and is non-empty |
| PASS | Stop harness-started alternate-port runtimes with scripts/bean-index-preview-smoke.sh stop-started-runtimes. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/stop-evidence.properties` | verdict=pass |
| PASS | Record preview smoke results in lode/reports/. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/README.md` | file exists and is non-empty |
| PASS | Record preview smoke results in lode/reports/. | `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z` | evidence bundle is under lode/reports/preview-lsm-smoke |

## Finalization

# Preview LSM Todo Finalization

- PASS evidence rows: `184`
- FAIL evidence rows: `0`

## Evidence Table

See [`todo-evidence.md`](preview-lsm-smoke/20260625T202241Z/todo-evidence.md).

## Current Open Todo Lines

- 306:- [ ] Capture post-cutover direct LSM smoke evidence in the same `OUT_DIR`.
- 307:- [ ] Capture post-cutover public route smoke evidence in the same `OUT_DIR`.
- 308:- [ ] Capture post-cutover snapshot comparison evidence in the same `OUT_DIR`.
- 309:- [ ] Capture post-cutover restart evidence in the same `OUT_DIR`.
- 310:- [ ] Capture post-cutover live-follow and matching `FetchBlock` evidence in the same `OUT_DIR`.
- 311:- [ ] Capture post-cutover rollback-window evidence in the same `OUT_DIR`.
- 312:- [ ] Finalize the post-cutover evidence namespace with `scripts/bean-index-preview-smoke.sh finalize-post-cutover`.
- 313:- [ ] Validate the full evidence bundle with `scripts/bean-index-preview-smoke.sh validate-evidence`.
- 314:- [ ] Write the final OKF lode report under `lode/reports/`.
- 315:- [ ] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` only after final validation and report generation pass.
- 316:- [ ] Run `nix develop -c make docs-check` after the final lode report and todo updates.
- 317:- [ ] Commit the final validated preview cutover evidence and todo updates.
- 321:- [ ] Remove failed `curl_error_56` direct-smoke captures from `lsm-after/` or replace them with a fresh passing capture.
- 322:- [ ] Probe the remote preview service loopback ports directly on `idx` to determine whether failures are service-side or SSH-forward-side.
- 323:- [ ] Reopen SSH local forwards for Kupo, Rich, Ogmios, Ogmios WS, and UtxoRPC only after direct remote loopback probes pass.
- 324:- [ ] Re-run `scripts/bean-index-preview-smoke.sh smoke-direct` into a temporary output directory and atomically copy the passing `lsm/` capture to `lsm-after/`.
- 325:- [ ] Re-run `scripts/bean-index-preview-smoke.sh public-after` with the same `OUT_DIR`, `PUBLIC_BASE_URL`, and narrow `PUBLIC_MATCHES_PATH`.
- 326:- [ ] Re-run `scripts/bean-index-preview-smoke.sh public-smoke` and verify every required public route has a non-empty valid JSON body and shape file.
- 327:- [ ] Restart or attach a documented snapshot comparison runtime on alternate ports and run `scripts/bean-index-preview-smoke.sh snapshot-after`.
- 328:- [ ] Recapture post-cutover restart evidence and confirm the LSM manifest and projection hashes are unchanged across restart.
- 329:- [ ] Recapture post-cutover live-follow evidence and record an advanced served tip.
- 330:- [ ] Recapture post-cutover UtxoRPC `FetchBlock` evidence for the followed block and verify the fetched hash matches the live-follow tip hash.
- 331:- [ ] Recapture rollback-window evidence using the controlled rollback driver or approved synthetic fixture.
- 332:- [ ] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` to copy the post-cutover restart, live, fetch, and rollback artifacts into `post-cutover/`.
- 333:- [ ] Run `scripts/bean-index-preview-smoke.sh validate-evidence` and fix every failed item with new evidence or a harness correction.
- 334:- [ ] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- 335:- [ ] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` after validation and report generation pass.
- 336:- [ ] Run `nix develop -c make docs-check`.
- 337:- [ ] Commit the final validated post-cutover evidence, report, and todo updates.
- 363:- [ ] Run fresh direct LSM smoke after cutover so public-after can compare against current LSM evidence.
- 364:- [ ] Run `scripts/bean-index-preview-smoke.sh public-after` after preview public cutover.
- 365:- [ ] Run `scripts/bean-index-preview-smoke.sh public-smoke` against the post-cutover public routes.
- 366:- [ ] Run `scripts/bean-index-preview-smoke.sh snapshot-after` to prove snapshot comparison service/data stayed intact.
- 367:- [ ] Repeat restart, live-follow, `FetchBlock`, and rollback checks after public cutover.
- 368:- [ ] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` to copy post-cutover evidence into `post-cutover/`.
- 370:- [ ] Run `scripts/bean-index-preview-smoke.sh validate-evidence` and fix every failed evidence item.
- 371:- [ ] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- 372:- [ ] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` with the same `OUT_DIR` and `REPORT_FILE`.
- 420:- [ ] Repeat restart, live-follow, and rollback-window checks after cutover.
- 421:- [ ] Record preview smoke results in `lode/reports/`.
- 448:- [ ] Capture post-cutover public `/health` and served tip from `https://preview.idx.kalxas.com`.
- 449:- [ ] Capture post-cutover public `/matches` evidence with the configured narrow `PUBLIC_MATCHES_PATH`.
- 450:- [ ] Capture post-cutover public `/rich/cnt/tokens?limit=0` evidence.
- 451:- [ ] Capture post-cutover public `/rich/dex/pools` evidence.
- 452:- [ ] Capture post-cutover public Ogmios tip evidence.
- 453:- [ ] Capture post-cutover public UtxoRPC `ReadTip` evidence.
- 454:- [ ] Capture post-cutover direct LSM route evidence that `public-after` can compare against.
- 455:- [ ] Run `scripts/bean-index-preview-smoke.sh public-after` with the shared `OUT_DIR`.
- 456:- [ ] Run `scripts/bean-index-preview-smoke.sh public-smoke` with the shared `OUT_DIR`.
- 457:- [ ] Restart or confirm the snapshot comparison runtime on alternate ports after cutover.
- 458:- [ ] Run `scripts/bean-index-preview-smoke.sh snapshot-after` with the shared `OUT_DIR`.
- 459:- [ ] Re-run post-cutover LSM restart evidence and confirm manifest/projection hashes are unchanged.
- 460:- [ ] Re-run post-cutover live-follow evidence and capture an advanced live tip.
- 461:- [ ] Re-run post-cutover UtxoRPC `FetchBlock` evidence for the followed block and verify the hash matches.
- 462:- [ ] Re-run post-cutover rollback-window evidence using the controlled rollback driver or approved synthetic fixture.
- 463:- [ ] Confirm post-cutover rollback evidence includes before/after tip, overlay, projection, event log, and properties artifacts.
- 464:- [ ] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` with the shared `OUT_DIR`.
- 465:- [ ] Run `scripts/bean-index-preview-smoke.sh validate-evidence` with the shared `OUT_DIR`.
- 466:- [ ] Fix every failed validation item by recapturing evidence or correcting the harness, then re-run validation.
- 467:- [ ] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- 468:- [ ] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` only after validation and report generation pass.
- 469:- [ ] Run `nix develop -c make docs-check` after the final lode report and todo updates.
- 470:- [ ] Commit the final validated cutover evidence, report, and todo updates.

## Key Artifacts

- Preflight: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/preflight.properties`
- Manifest evidence: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties`
- Projection consistency: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-consistency.properties`
- LSM route captures: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv`
- Snapshot route captures: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot/statuses.tsv`
- Snapshot after-cutover captures: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-after/statuses.tsv`
- Snapshot intact verdicts: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties`
- Comparison verdicts: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties`
- Restart evidence: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties`
- Live-follow evidence: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/live-follow-evidence.properties`
- Rollback evidence: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties`
- Public baseline comparison: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties`
- Public vs direct LSM comparison: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties`
- Public route captures: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv`
- Post-cutover evidence: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/evidence.properties`
- Todo finalization: `/Users/angerman/Projects/iohk/cardano-bean/lode/reports/preview-lsm-smoke/20260625T202241Z/todo-finalization.md`
