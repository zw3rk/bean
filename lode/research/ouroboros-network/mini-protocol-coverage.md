---
type: Report
title: "Mini-protocol coverage — state of the union (2026-06-27)"
scope: master (N2N + N2C) + leios-m8 (Leios)
---

# Ouroboros mini-protocol coverage — 2026-06-27 snapshot

A graded, evidence-based assessment of every Ouroboros mini-protocol bean
implements: maturity, role coverage, and the precise gaps. Grades:
**A** = spec-complete + live-proven (real node/testnet); **B** = complete +
unit/loopback-tested; **C** = core/demo, pre-freeze; **F** = stub/missing.

> Snapshot, not a contract: re-survey when the network layer changes materially.
> Authored on leios-m8 (sees both branches); N2N+N2C content belongs on master.

## Verdict

**Excellent for the N2N + N2C core; Leios is deliberately demo-grade; the gaps are
specific and tracked.** All 11 N2N+N2C mini-protocols are implemented (6 live-proven,
5 solid); the 4 Leios protocols are codec/state-machine-complete but pre-CIP-0164-freeze;
the mux is proven under load. No *fundamental* network-layer gap for an M1–M4 node.

## Coverage table

| Protocol | id | role(s) | maturity | grade | top gap |
|---|---|---|---|---|---|
| N2N Handshake | 0 | init+resp | live-proven (Preview; `PreviewHandshakeIT`) | A | — |
| ChainSync | 2 | init+resp | live-proven (Preview; rollback; indefinite-intersect regression) | A | — |
| BlockFetch | 3 | init+resp | live-proven (Preview; range+batch; `PreviewBlockHashIT`) | A | (the #89 re-serve double-wrap was fixed this session) |
| TxSubmission2 | 4 | init+resp | **live-proven on-chain** (this session #86/#32: bean's txs land on magic-164 via the real relay) | **A** | explicit live-roundtrip IT still nice-to-have |
| KeepAlive | 8 | init+resp | unit-tested; runs live (heartbeats on follows) | B | no explicit timeout/peer-hang IT → **task #103** |
| PeerSharing | 10 | init+resp | unit-tested (codec+state machine) | B | **not wired into the peer-selection governor** → **task #100** (bean uses bootstrap-only peers) |
| N2C Handshake | 0 | init+resp | live-proven (M4.5; stock cardano-cli) | A | — |
| LocalTxSubmission | 6 | init+resp | live-proven (M4.2; cardano-cli submit → mempool) | A | reject reason is a placeholder, not real Conway ApplyTxErr → **task #102** |
| LocalStateQuery | 7 | resp | **partial** — tip/era/era-history/pparams/utxo(by-addr,by-txin) live-verified; delegations stubbed-empty | B→ | **staking queries** (stake-pools/pool-state/stake-snapshot/stake-distribution/stake-address-info) → **IN FLIGHT** ([n2c-staking-queries.md](../../plan/n2c-staking-queries.md), tasks #90–#99) |
| LocalChainSync | 5 | resp | loopback-tested (reuses ChainSync; full block in RollForward) | B | no integration/live test → **task #101** |
| LocalTxMonitor | 9 | resp | live-proven (M4.4; cardano-cli query tx-mempool) | A | — |
| LeiosAnnounce | 16 | init+resp | loopback-tested (leios-m8) | C | pre-freeze wire tags; consensus integration |
| LeiosBlockNotify | 17 | init+resp | loopback-tested; streaming fixed this session (#88) | C | pre-freeze; CIP-0164 not frozen |
| LeiosFetch | 18 | init+resp | loopback-tested | C | pre-freeze; roaring-bitmap tx-index req is a plain array (demo) |
| LeiosVotes | 19 | init+resp | loopback-tested | C | pre-freeze; cert path is prototype |
| network-mux | — | both | live-proven under load; concurrent-channels flake **fixed this session (#89)** | A | — |

## Maturity tiers

- **Tier 1 — live-proven (A):** N2N Handshake, ChainSync, BlockFetch, TxSubmission2; N2C Handshake, LocalTxSubmission, LocalTxMonitor; mux. Production-grade for following, fetching, diffusing, and being the node cardano-cli talks to — verified against mainnet-class peers / a stock cli.
- **Tier 2 — solid (B):** KeepAlive, PeerSharing, LocalStateQuery (partial), LocalChainSync. Functionally correct; an integration gate or a feature slice pending.
- **Tier 3 — demo / pre-freeze (C):** the four Leios protocols. Codec + state machine complete; gated on the CIP-0164 freeze + consensus integration (M8 track, leios-m8).

## The full N2N set is covered

Per the Ouroboros Network spec the N2N mini-protocols are exactly {0 Handshake, 2 ChainSync, 3 BlockFetch, 4 TxSubmission2, 8 KeepAlive, 10 PeerSharing}. **bean implements all six** — no omissions. N2C: {Handshake, 5 LocalChainSync, 6 LocalTxSubmission, 7 LocalStateQuery, 9 LocalTxMonitor} — **all five implemented**.

## Gap backlog (what we don't fully implement), prioritized

1. **LSQ staking queries** — *in flight* (n2c-staking-queries.md; tasks #90–#99). Closes LocalStateQuery's biggest gap + unblocks `transaction build` / `stake-address-info` / `stake-pools`.
2. **PeerSharing → governor wiring** (#100) — codec done, not wired; enables live peer discovery beyond bootstrap.
3. **LocalTxSubmission reject-reason enumeration** (#102) — map mempool/ledger rejections to the node's ApplyTxErr CBOR.
4. **LocalChainSync integration/live test** (#101); **KeepAlive timeout test** (#103) — low-risk test gaps.
5. **Leios CIP-0164 freeze + re-pin + consensus integration** — the large M8/leios-m8 item; gates Leios → production.

## Evidence pointers
- M1 live gates: `PreviewHandshakeIT`, `PreviewChainSyncIT`, `PreviewBlockFetchIT`, `PreviewBlockHashIT`.
- M4 N2C gates: `NodeToClientServerTest`, `make verify-n2c-cli` (stock cardano-cli 10.15.1).
- This session: TxSubmission2 on-chain diffusion (#86 tx + #32 5-tx braid landed on magic-164); BlockFetch re-serve double-wrap fixed (#89, `Regression_89_blockfetch_reserved_double_wrap`); Leios streaming-credit fixed (#88); mux concurrent-channels deflaked (#89).
- Network research: `lode/research/ouroboros-network/{mini-protocols,handshake,node-to-client,peer-sharing,tx-submission2}.md`.
