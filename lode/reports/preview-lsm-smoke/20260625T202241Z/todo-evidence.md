---
type: Report
title: "Preview LSM todo evidence"
---

# Preview LSM Todo Evidence

Generated-snapshot note: this table was emitted by the preview LSM smoke validator for the
20260625T202241Z evidence bundle. It is archived proof, not a live checklist.

| Verdict | Todo item | Evidence | Note |
|---|---|---|---|
| PASS | Run preview smoke preflight before generation, runtime, and cutover evidence capture. | `lode/reports/preview-lsm-smoke/20260625T202241Z/preflight.properties` | verdict=pass |
| PASS | Run preview smoke preflight before generation, runtime, and cutover evidence capture. | `lode/reports/preview-lsm-smoke/20260625T202241Z/preflight/preflight.tsv` | file exists and is non-empty |
| PASS | Build a complete preview LSM generation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | file exists and is non-empty |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | schemaVersion=1 |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | network=preview |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | tipSlot=115448116 |
| PASS | Validate generation manifest schema/network/tip fields in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | tipHash=6a08ca2ffa6deffedef1bd9ad9a79ddafebce6c5275c90296848c815e538ffd2 |
| PASS | Confirm preview LSM generation includes a projection bundle. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-file-sha256.tsv` | file exists and is non-empty |
| PASS | Confirm preview LSM generation includes a projection bundle. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-consistency.properties` | verdict=pass |
| PASS | Validate projection manifest paths, hashes, and tips, not just main manifest entries. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-manifest-consistency.properties` | verdict=pass |
| PASS | Record preview LSM manifest tip and projection manifest hashes before runtime start. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/manifest-evidence.properties` | file exists and is non-empty |
| PASS | Record preview LSM manifest tip and projection manifest hashes before runtime start. | `lode/reports/preview-lsm-smoke/20260625T202241Z/generation/projection-manifest-evidence.properties` | file exists and is non-empty |
| PASS | Start LSM runtime on alternate local ports. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | file exists and is non-empty |
| PASS | Start or keep snapshot runtime on comparison ports. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot/statuses.tsv` | file exists and is non-empty |
| PASS | Verify preview can run LSM and snapshot services side by side on alternate ports. | `lode/reports/preview-lsm-smoke/20260625T202241Z/port-overlap.properties` | verdict=pass |
| PASS | Verify preview can run LSM and snapshot services side by side on alternate ports. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | verdict=pass |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | lsm_pid=20626 |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | snapshot_pid=20695 |
| PASS | Record side-by-side runtime liveness after probes and validate it. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | lsm_pid_alive_after_probe=pass |
| PASS | Record side-by-side runtime liveness after probes and validate it. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | snapshot_pid_alive_after_probe=pass |
| PASS | Require side-by-side PID/keep-started evidence, not just verdict pass. | `lode/reports/preview-lsm-smoke/20260625T202241Z/side-by-side.properties` | keep_started=true |
| PASS | Capture exact LSM runtime command and environment variables. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | file exists and is non-empty |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --backend=lsm |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --lsm-dir= |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --immutabledb= |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.command` | contains --network=preview |
| PASS | Capture exact LSM runtime command and environment variables. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/lsm.environment.properties` | file exists and is non-empty |
| PASS | Capture exact snapshot comparison command and environment variables. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | file exists and is non-empty |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --backend=snapshot |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --snapshot= |
| PASS | Validate captured runtime commands contain required backend flags. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.command` | contains --network=preview |
| PASS | Capture exact snapshot comparison command and environment variables. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/snapshot.environment.properties` | file exists and is non-empty |
| PASS | Capture GET /health output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-kupo-health.body` | lsm-kupo-health body and shape are valid JSON evidence |
| PASS | Capture GET /matches output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-kupo-matches.body` | lsm-kupo-matches body and shape are valid JSON evidence |
| PASS | Capture GET /rich/cnt/tokens?limit=0 output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-rich-cnt-tokens.body` | lsm-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Capture GET /rich/dex/pools output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-rich-dex-pools.body` | lsm-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Capture UtxoRPC ReadTip output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-utxorpc-readtip.body` | lsm-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Capture Ogmios queryNetwork/tip output from LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/statuses.tsv` | lsm-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/lsm-ogmios-tip.body` | lsm-ogmios-tip body and shape are valid JSON evidence |
| PASS | Compare LSM and snapshot route response statuses. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | file exists and is non-empty |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-kupo-health compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-kupo-matches compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-rich-cnt-tokens compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-rich-dex-pools compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-ogmios-tip compared |
| PASS | Require expected route coverage in LSM-vs-snapshot comparison validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/status-comparison.tsv` | lsm-utxorpc-readtip compared |
| PASS | Compare LSM and snapshot route response statuses. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | status.verdict=pass |
| PASS | Compare LSM and snapshot JSON shapes. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/shape-comparison.tsv` | file exists and is non-empty |
| PASS | Compare LSM and snapshot JSON shapes. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | shape.verdict=pass |
| PASS | Compare LSM and snapshot JSON shapes. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/shape-comparison.tsv` | no shape-diff entries |
| PASS | Compare selected route counts where they are expected to match. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/count-comparison.tsv` | file exists and is non-empty |
| PASS | Compare selected route counts where they are expected to match. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | count.verdict=pass |
| PASS | Require non-zero selected count comparison coverage in LSM-vs-snapshot validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/comparison/comparison-verdict.properties` | count.compared=3 |
| PASS | Verify LSM tip is at or newer than the base LSM tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/tip-vs-manifest.properties` | verdict=pass |
| PASS | Verify DEX routes are available and not disabled or 404. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm/dex-route-evidence.txt` | verdict=pass |
| PASS | Restart LSM runtime. | `lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | file exists and is non-empty |
| PASS | Repeat smoke checks after restart. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | file exists and is non-empty |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-kupo-health.body` | lsm-after-kupo-health body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-kupo-matches.body` | lsm-after-kupo-matches body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-rich-cnt-tokens.body` | lsm-after-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-rich-dex-pools.body` | lsm-after-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-ogmios-tip.body` | lsm-after-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require after-restart smoke statuses for every expected LSM route. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/statuses.tsv` | lsm-after-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-after/lsm-after-utxorpc-readtip.body` | lsm-after-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | rebuild_requested=false |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | manifest_same_after_restart=pass |
| PASS | Confirm restart reuses the same LSM manifest and projection bundle without rebuild. | `lode/reports/preview-lsm-smoke/20260625T202241Z/restart-evidence.properties` | projection_bundle_same_after_restart=pass |
| PASS | Exercise live follow for at least one block. | `lode/reports/preview-lsm-smoke/20260625T202241Z/live-follow-evidence.properties` | verdict=pass |
| PASS | Verify a followed block advances the served tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/live-follow-evidence.properties` | verdict=pass |
| PASS | Verify a followed block is available through volatile block store reads. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Verify a followed block is available through volatile block store reads. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Verify a followed block is available through volatile block store reads. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Verify a followed block is available through volatile block store reads. | `lode/reports/preview-lsm-smoke/20260625T202241Z/lsm-utxorpc-fetchblock.properties` | hash matches live-follow-after.json |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_observed=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_from_slot=112320102 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_to_slot=1000 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | rollback slot direction 112320102 -> 1000 |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-tip.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-tip.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Exercise rollback inside the live window if a safe synthetic or observed rollback path is available. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/event.log` | file exists and is non-empty |
| PASS | Verify rollback reverts live overlay state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Verify rollback reverts live overlay state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Verify rollback reverts live overlay state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Verify rollback reverts projection state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Verify rollback reverts projection state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Verify rollback reverts projection state. | `lode/reports/preview-lsm-smoke/20260625T202241Z/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | status.verdict=pass |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | shape.verdict=pass |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-comparison/public-verdict.properties` | url.verdict=pass |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | file exists and is non-empty |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | file exists and is non-empty |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-kupo-health.body` | public-before-kupo-health body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-kupo-matches.body` | public-before-kupo-matches body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-rich-cnt-tokens.body` | public-before-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-rich-dex-pools.body` | public-before-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-ogmios-tip.body` | public-before-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/statuses.tsv` | public-before-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-before/public-before-utxorpc-readtip.body` | public-before-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-kupo-health.body` | public-after-kupo-health body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-kupo-matches.body` | public-after-kupo-matches body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-rich-cnt-tokens.body` | public-after-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-rich-dex-pools.body` | public-after-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-ogmios-tip.body` | public-after-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require public before/after artifacts for cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/statuses.tsv` | public-after-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-after/public-after-utxorpc-readtip.body` | public-after-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-kupo-health returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-kupo-health.body` | public-kupo-health body and shape are valid JSON evidence |
| PASS | Require all public smoke routes in final public cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-kupo-matches returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-kupo-matches.body` | public-kupo-matches body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-rich-cnt-tokens returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-rich-cnt-tokens.body` | public-rich-cnt-tokens body and shape are valid JSON evidence |
| PASS | Verify public cutover does not change public ports or domains. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-rich-dex-pools returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-rich-dex-pools.body` | public-rich-dex-pools body and shape are valid JSON evidence |
| PASS | Switch preview public service to LSM. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-ogmios-tip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-ogmios-tip.body` | public-ogmios-tip body and shape are valid JSON evidence |
| PASS | Require all public smoke routes in final public cutover validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/statuses.tsv` | public-utxorpc-readtip returned 200 |
| PASS | Require captured JSON route bodies and shapes in final evidence validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public/public-utxorpc-readtip.body` | public-utxorpc-readtip body and shape are valid JSON evidence |
| PASS | Capture exact public cutover command, revision, or service state before public-after validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-cutover.properties` | verdict=pass |
| PASS | Capture exact public cutover command, revision, or service state before public-after validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-cutover.properties` | cutover_evidence=publish /home/angerman/cardano-bean/dist/cardano-bean-index-zz-lsm-706b33cb-linux-x86_64 and sudo systemctl restart bean-index-preview.service |
| PASS | Switch preview public service to LSM. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | status.verdict=pass |
| PASS | Switch preview public service to LSM. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | shape.verdict=pass |
| PASS | Switch preview public service to LSM. | `lode/reports/preview-lsm-smoke/20260625T202241Z/public-lsm-comparison/public-lsm-verdict.properties` | tip.verdict=pass |
| PASS | Keep snapshot service and data intact after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot/statuses.tsv` | file exists and is non-empty |
| PASS | Keep snapshot service and data intact after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-after/statuses.tsv` | file exists and is non-empty |
| PASS | Keep snapshot service and data intact after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | status.verdict=pass |
| PASS | Keep snapshot service and data intact after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | shape.verdict=pass |
| PASS | Require snapshot-after count verdict in snapshot intact validation. | `lode/reports/preview-lsm-smoke/20260625T202241Z/snapshot-intact/snapshot-intact.properties` | count.verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/evidence.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/restart-evidence.properties` | manifest_same_after_restart=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/restart-evidence.properties` | projection_bundle_same_after_restart=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/live-follow-evidence.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.body` | file exists and is non-empty |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | verdict=pass |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | mode=live |
| PASS | Require post-cutover FetchBlock hash to match post-cutover live-follow tip. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/lsm-utxorpc-fetchblock.properties` | hash matches live-follow-after.json |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_observed=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | overlay_reverted=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | projection_reverted=pass |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_from_slot=112320102 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_to_slot=1000 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback_source=synthetic |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback-evidence.properties` | rollback slot direction 112320102 -> 1000 |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-tip.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-tip.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-overlay.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-overlay.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/before-projection.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/after-projection.json` | file exists and is non-empty |
| PASS | Repeat restart, live-follow, and rollback-window checks after cutover. | `lode/reports/preview-lsm-smoke/20260625T202241Z/post-cutover/rollback/event.log` | file exists and is non-empty |
| PASS | Stop harness-started alternate-port runtimes with scripts/bean-index-preview-smoke.sh stop-started-runtimes. | `lode/reports/preview-lsm-smoke/20260625T202241Z/runtime/stop-evidence.properties` | verdict=pass |
| PASS | Record preview smoke results in lode/reports/. | `lode/reports/preview-lsm-smoke/20260625T202241Z/README.md` | file exists and is non-empty |
| PASS | Record preview smoke results in lode/reports/. | `lode/reports/preview-lsm-smoke/20260625T202241Z` | evidence bundle is under lode/reports/preview-lsm-smoke |
