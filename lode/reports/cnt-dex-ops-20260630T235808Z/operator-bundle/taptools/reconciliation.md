---
type: Report
title: "TapTools-plus reconciliation draft 20260630T235808Z"
---

# TapTools-Plus Reconciliation Draft

This draft reconciles the CNT/DEX evidence bundle with the TapTools-plus roadmap. It is artifact-backed
status only; blocked rows below are not public capability claims.

## Lane State

| Lane | State | Evidence |
| --- | --- | --- |
| Worker/static routes | accepted | `worker/status.json`, deploy evidence, observatory HTML, ClickHouse counts |
| CNT/CIP-26 labels | accepted | `cip26/public-evidence.txt`, `cip26/cnt-label-audit.json`, `cnt_cip26=7450` |
| Collector/R2 body capture | accepted internal | body fetch samples and ClickHouse `tx_body_seen=38`; raw payloads are not committed |
| Public `/v1/mempool` body-backed rows | blocked | `collector-r2/public-mempool-evidence.json` is `[]`, so public body-backed rows are not accepted |
| WingRiders public rows | accepted | corrected off-heap export, guarded ClickHouse load, Worker coverage deploy, and `wingriders/public-route-evidence.txt` |
| Minswap V2 pending intent runtime | accepted | deployed `CachedMinswapV2PoolPairResolver` evidence and non-empty pool-pairs source |
| Live pending/filled proof | best-effort warning | Minswap V2 runtime is ready, but the original 40m09s read-only alpha SSE capture and review-fix supplemental capture `cnt-dex-review-fixes-20260701T211032Z/realtime-best-effort-20260701T235401Z` saw no real pending/filled pair, pending/spending CBOR pair, or UI replacement proof |
| Full-index protocol audits | complete with protocol blockers | Review-fix rerun `cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9` completed MuesliSwap order-book, MuesliSwap AMM, GeniusYield, and Splash/Spectrum audits with command status `0`; MuesliSwap/GeniusYield remain blocked by missing accepted vectors, while Splash has a same-tx consumed-order proof |
| Source/protocol inference | accepted inferred | Splash/Spectrum and VyFinance inferred manifests are accepted for current lanes; Danogo is recorded as a candidate-only inferred source for future scanning; source authority is not claimed |
| Final landing | blocked | worktree is dirty and branch is ahead of `master` |

## Capability Matrix

| TapTools-style capability | Current Kalxas state | Classification | Next unblocker |
| --- | --- | --- | --- |
| Token metadata and labels | Public CNT rows are CIP-26 enriched; HOSKY label audit passes. | accepted | Keep recurring CNT reload evidence after each refresh. |
| Token supply and holder counts | `cnt_asset` rows are loaded in ClickHouse and public CNT evidence passes. | accepted | Add token search/screener/product pages outside this CNT/DEX gate. |
| DEX pools, pairs, volume, trades | Public rows cover Minswap V1, Minswap V2, SundaeSwap V3, and WingRiders V2. | accepted for current public set | Keep label audits and route evidence on every reload. |
| WingRiders DEX coverage | Off-heap full-chain export produced `filtered_pool_rows=560921` and `filtered_swap_rows=485887`; canonical ClickHouse has `wingriders_v2_dex_pool_state=550` latest pools and `wingriders_v2_dex_swap=485887`; public required-DEX evidence passes. | accepted | Keep the off-heap datum index requirement and latest-state pool verification in future reruns. |
| MuesliSwap/GeniusYield order books | Mainnet audit JSON is archived. MuesliSwap found `486,539` candidates and `483,027` spent orders, but current redeemer decoding classified all spent redeemers as malformed. GeniusYield decoded `3` configs and found `289` references but `0` order candidates. | blocked | RCA live Muesli redeemer/datum shape and confirm/derive current GeniusYield order credentials before decoder/export/load work. |
| Splash/Spectrum and VyFinance | Research/fixtures exist, and inferred manifests are accepted for alpha planning. The review-fix Splash rerun completed with `requirements_satisfied=true`, `consumed_txs_with_before_and_after_pool_context=1`, and tx id `288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`. Durable source authority is not claimed. | accepted inferred, not public coverage | Keep public registration blocked until inferred decoders produce broader positive real-vector/load evidence and the alpha policy accepts chain-derived inference for that protocol. |
| Danogo / Dano Finance | Candidate source inference exists from public Danogo docs, Cardano app catalog, DefiLlama, and `dano-finance/bond-dex`; no deployed script-hash mapping or real-vector audit has been accepted. | blocked candidate | Build/derive validator hashes from the Aiken source, scan mainnet UTxOs/spends read-only, decode datum/redeemer shapes, and classify accepted fills as `dex_orderbook_fill` or a separate AMM/CLP lane only after positive real vectors. |
| Pending mempool/body evidence | Internal collector/R2 body capture and body route samples are archived as hashes/status/byte counts, but public `/v1/mempool` body-backed row evidence is empty. | internal accepted, public blocked | Capture non-empty public body-backed rows, or archive a passing public recheck summary with `body_samples_ok>=2`. |
| Live pending/filled DEX overlay | Code paths exist and local tests cover pending/filled replacement. Read-only alpha capture attempts are archived, including the review-fix supplemental stream with status `0`, 7,328,978 bytes, and `pending_order_frames=0`; no organic pending/filled pair was observed. | best-effort warning | Keep capturing read-only SSE/body evidence as mempool coverage improves; accept the lane only when one real pending order and matching filled event appear organically. |
| Read-only market intelligence boundary | Roadmap explicitly excludes transaction construction, signing, submission, custody, and swap execution. | accepted | Preserve this boundary in API and UI review. |
| NFT, lending, wallet profiler, PnL, money flow | Roadmap-defined but outside this CNT/DEX evidence bundle. | out-of-scope for this gate | Start separate protocol/data-model evidence packages when prioritized. |
| Open API/productization | Public routes exist, but no complete TapTools-style OpenAPI/tier/product contract. | blocked outside this gate | Add OpenAPI, route contracts, freshness metadata, and usage policy. |

## Implementation Progress

Kalxas is past the substrate phase for CNT and the current public AMM set: index, ClickHouse, Worker
routes, CIP-26 labels, public DEX/CNT routes, and observatory evidence are present.

TapTools parity is not close to complete as a product. The largest missing pieces are DEX breadth,
price/candle/market marts, liquidity-event facts, wallet/PnL intelligence, NFT marketplace facts,
lending facts, and API productization. The current CNT/DEX bundle advances the foundation and the
evidence workflow; it does not complete the broader TapTools-plus roadmap.
