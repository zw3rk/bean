// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// The SECOND Koios-parity target: the bean-index interop servers.
//
// Kalxas is not just the Cloudflare Worker. The `bean-index` node component already ships four
// first-class interop servers (BeanIndexMain wires them on dedicated ports), and between them they
// ALREADY answer a large slice of the Koios surface — the UTxO / datum / script / asset / tip families
// the Worker does NOT route. The product rule (from the user): if the stack serves a Koios endpoint
// through ANY surface, we HAVE it; the Worker does not need to re-implement or proxy it.
//
//   Kupo HTTP        (--kupo-port 1442)   : /matches[/{pattern}], /datums/{hash}, /scripts/{hash},
//                                           /metadata/{slot}, /checkpoints, /patterns, /health, /metrics
//   Ogmios JSON-RPC  (--ogmios-port 1337  : queryNetwork/tip, queryLedgerState/utxo,
//                     --ogmios-ws-port      queryLedgerState/governanceProposals(stub), submitTransaction,
//                     1338)                 findIntersection, nextBlock  (HTTP POST + WebSocket firehose)
//   UtxoRPC (Connect)(--utxorpc-port 50051): query.QueryService/{ReadUtxos,SearchUtxos,ReadData},
//                                           sync.SyncService/{ReadTip,FetchBlock,DumpHistory}, watch.WatchService
//   Rich HTTP        (--rich-port 1443)   : /address/{addr}, /transaction/{txid}, /asset/{policy.name},
//                                           /policy/{policyId}, /output/{ix@txid}, /handle/{name}, /tokens, /dex/*
//
// These surfaces are themselves tested in the Java module (KupoHttpServerTest, OgmiosServerTest,
// OgmiosConformanceTest, UtxoRpcServerTest, UtxoRpcServiceTest). This manifest maps each Koios endpoint
// onto whichever bean-index server route serves it, so the parity scorecard can credit the WHOLE STACK
// (Worker ∪ bean-index), not just the Worker. koios-parity-stack.test.ts validates and scores it.
//
// IMPORTANT: a route here means "the data is served live by a running bean-index", proven by the Java
// tests above. The pure-node parity suite cannot boot the JVM, so it asserts the MAPPING is well-formed
// (every cited route is a real server route) + the combined scorecard; scripts/koios-parity-bean-index-live.sh
// is the runtime smoke against an actual bean-index instance.

export type BeanServer = "kupo" | "ogmios" | "utxorpc" | "rich" | "n2c-lsq";

export interface BeanServe {
  server: BeanServer;
  /** The exact server route / JSON-RPC method / Connect path that serves it. Must be in BEAN_SERVER_ROUTES. */
  route: string;
  /** covered = substantially the same info; partial = narrower (by-slot not by-txid, derive vs direct, …). */
  level: "covered" | "partial";
  note: string;
}

// The actual served routes of each bean-index server (from a full read of the server sources). The
// stack test asserts every BEAN_INDEX_COVERAGE entry cites a route in here — so a typo/invented route
// cannot silently inflate coverage.
export const BEAN_SERVER_ROUTES: Record<BeanServer, readonly string[]> = {
  kupo: [
    "/matches",
    "/matches/{pattern}",
    "/datums/{hash}",
    "/scripts/{hash}",
    "/metadata/{slot}",
    "/checkpoints",
    "/patterns",
    "/health",
    "/metrics",
  ],
  ogmios: [
    "queryNetwork/tip",
    "queryLedgerState/utxo",
    "queryLedgerState/governanceProposals",
    "submitTransaction",
    "findIntersection",
    "nextBlock",
  ],
  utxorpc: [
    "query.QueryService/ReadUtxos",
    "query.QueryService/SearchUtxos",
    "query.QueryService/ReadData",
    "sync.SyncService/ReadTip",
    "sync.SyncService/FetchBlock",
    "sync.SyncService/DumpHistory",
    "watch.WatchService/WatchTx",
  ],
  rich: [
    "/address/{addr}",
    "/transaction/{txid}",
    "/asset/{policy.name}",
    "/policy/{policyId}",
    "/output/{ix@txid}",
    "/handle/{name}",
    "/tokens",
    "/asset/{policy.name}/history",
    "/policy/{policyId}/mints",
    "/tx/metalabels",
    "/tx/by-metalabel/{label}",
    "/addresses",
    "/accounts",
    "/account/{stake}/updates",
    "/epoch/{e}/tx-outs",
    "/epoch/{e}/block-protocols",
    "/dex/pools",
    "/dex/pool/{id}",
    "/dex/pairs",
    "/dex/volume",
    "/dex/trades/{pair}",
    "/dex/ohlc/{pair}",
    // WS-1 pool registry (LedgerProjection-backed)
    "/pools",
    "/pools/retired",
    "/pool/{id}",
    "/pool/{id}/delegators",
    "/pool/{id}/updates",
    // WS-2 governance (LedgerProjection-backed)
    "/gov/proposals",
    "/gov/votes",
    "/gov/dreps",
    "/gov/dreps/{id}",
    "/gov/dreps/{id}/votes",
    "/gov/committee/votes",
    "/gov/pool-votes/{id}",
  ],
  // N2C LocalStateQuery — bean-index IS the node cardano-cli talks to (M4.3); LocalStateQueryDispatcher
  // answers these ledger-state queries, byte-cross-checked vs a stock cardano-node.
  "n2c-lsq": [
    "GetCurrentPParams",
    "GetSystemStart",
    "GetInterpreter", // era summaries / era history
    "GetCurrentEra",
    "GetChainBlockNo",
    "GetChainPoint",
    "GetStakePools",
  ],
} as const;

// Koios path -> the bean-index server route that serves it. Only endpoints a bean-index server actually
// answers appear here; absence means no bean-index surface serves it (it stays a stack gap).
export const BEAN_INDEX_COVERAGE: Readonly<Record<string, BeanServe>> = {
  // --- Network ---
  "/tip": {
    server: "ogmios", route: "queryNetwork/tip", level: "covered",
    note: "Real chain tip (slot+id) — fuller than the Worker's windowed /v1/chain. Also UtxoRPC ReadTip, Kupo /checkpoints, N2C GetChainPoint/BlockNo.",
  },
  "/cli_protocol_params": {
    server: "n2c-lsq", route: "GetCurrentPParams", level: "covered",
    note: "The full 31-field deployed-Conway protocol parameters, served to cardano-cli via N2C LocalStateQuery (M4.3), byte-cross-checked vs a stock cardano-node.",
  },
  "/era_summaries": {
    server: "n2c-lsq", route: "GetInterpreter", level: "covered",
    note: "Era summaries / era history via N2C GetInterpreter (the cardano-cli era-history query), per-network bounds.",
  },
  "/genesis": {
    server: "n2c-lsq", route: "GetSystemStart", level: "partial",
    note: "System-start (the genesis start time) via N2C GetSystemStart; the full genesis config (per-era params) is not a single N2C reply.",
  },
  "/epoch_params": {
    server: "n2c-lsq", route: "GetCurrentPParams", level: "partial",
    note: "Current-epoch protocol params via N2C GetCurrentPParams; historical per-epoch params are out of parity (ADR-0031 C).",
  },

  // --- Block (raw blocks by hash/height; chain-sync firehose) ---
  "/blocks": {
    server: "utxorpc", route: "sync.SyncService/DumpHistory", level: "partial",
    note: "Blocks by height range (DumpHistory); also the Ogmios nextBlock firehose. Not a Koios-shaped paginated summary.",
  },
  "/block_info": {
    server: "utxorpc", route: "sync.SyncService/FetchBlock", level: "partial",
    note: "Block by hash (FetchBlock) returns the block; lacks Koios's enriched epoch/leader fields.",
  },
  "/block_txs": {
    server: "utxorpc", route: "sync.SyncService/FetchBlock", level: "partial",
    note: "FetchBlock returns the block incl. its transactions.",
  },
  "/block_tx_cbor": {
    server: "utxorpc", route: "sync.SyncService/FetchBlock", level: "partial",
    note: "FetchBlock returns raw block CBOR (per-tx CBOR not split out).",
  },
  "/block_tx_info": {
    server: "rich", route: "/transaction/{txid}", level: "partial",
    note: "Per-tx detail via the Rich transaction entity; or FetchBlock for the whole block.",
  },

  // --- Transactions ---
  "/utxo_info": {
    server: "utxorpc", route: "query.QueryService/ReadUtxos", level: "covered",
    note: "UTxO by output ref (ReadUtxos); also Ogmios queryLedgerState/utxo[outputReferences] and Kupo /matches/{ix@txid}.",
  },
  "/tx_cbor": {
    server: "utxorpc", route: "sync.SyncService/FetchBlock", level: "partial",
    note: "Raw CBOR is block-level (FetchBlock), not a per-txid lookup.",
  },
  "/tx_info": {
    server: "rich", route: "/transaction/{txid}", level: "covered",
    note: "Transaction entity by txid (Rich /transaction/{txid}).",
  },
  "/tx_metadata": {
    server: "kupo", route: "/metadata/{slot}", level: "partial",
    note: "Metadata by SLOT (Kupo /metadata/{slot}), not by tx hash like Koios.",
  },
  "/tx_metalabels": {
    server: "rich", route: "/tx/metalabels", level: "covered",
    note: "Distinct top-level metadata labels (Rich /tx/metalabels), decoded from indexed aux-data (WS-4).",
  },
  "/tx_by_metalabel": {
    server: "rich", route: "/tx/by-metalabel/{label}", level: "covered",
    note: "Tx hashes carrying a metadata label (Rich /tx/by-metalabel/{label}) (WS-4).",
  },
  "/submittx": {
    server: "ogmios", route: "submitTransaction", level: "covered",
    note: "NODE write op — the bean-index node submits (Ogmios submitTransaction / UtxoRPC SubmitTx, 40+ typed ApplyTxErr). Served by the stack but OUTSIDE the read-only market-API (Worker) boundary.",
  },
  "/tx_status": {
    server: "rich", route: "/transaction/{txid}", level: "partial",
    note: "Block height of a tx via the Rich entity; confirmation depth derivable from tip.",
  },
  "/tx_utxos": {
    server: "utxorpc", route: "query.QueryService/ReadUtxos", level: "covered",
    note: "Deprecated alias of utxo_info; same ReadUtxos path.",
  },

  // --- Address (Kupo /matches pattern engine + Rich entity) ---
  "/address_info": {
    server: "rich", route: "/address/{addr}", level: "covered",
    note: "Address entity: balance + assets + ada-handles (Rich /address/{addr}).",
  },
  "/address_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "UTxOs by address (Kupo /matches/{addr}); also Ogmios queryLedgerState/utxo[addresses] + UtxoRPC SearchUtxos{address}.",
  },
  "/address_outputs": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Kupo /matches with ?spent surfaces consumed outputs too.",
  },
  "/credential_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Payment-credential pattern (Kupo /matches/{payment}/{*}).",
  },
  "/address_txs": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Tx ids derivable from created_at/spent_at on the by-address matches.",
  },
  "/credential_txs": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Same, keyed by payment credential.",
  },
  "/address_assets": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "value.assets across the by-address matches; or Rich /address.",
  },
  "/address_list": {
    server: "rich", route: "/addresses", level: "partial",
    note: "Paged distinct used addresses via a heap-safe distinct-key iterator (Rich /addresses, increment B). Cursor paging, not the Koios Range header.",
  },

  // --- Stake Account (Kupo resolves stake1… → stake-credential pattern) ---
  "/account_info": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Controlled UTxO + assets under the stake credential (Kupo stake pattern); delegation/rewards not on these servers.",
  },
  "/account_info_cached": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Koios's cached account_info; same data (controlled UTxO + assets under the stake credential).",
  },
  "/account_list": {
    server: "rich", route: "/accounts", level: "partial",
    note: "Paged distinct stake credentials (Rich /accounts, increment B) — bech32 stake addresses + raw credential.",
  },
  "/account_updates": {
    server: "rich", route: "/account/{stake}/updates", level: "partial",
    note: "Reg/dereg/deleg event index per stake credential (Rich /account/{stake}/updates, increment C); withdrawals excluded (need reward state).",
  },
  "/account_update_history": {
    server: "rich", route: "/account/{stake}/updates", level: "partial",
    note: "Koios's non-deprecated successor to account_updates; same event index (increment C).",
  },
  "/epoch_block_protocols": {
    server: "rich", route: "/epoch/{e}/block-protocols", level: "partial",
    note: "Per-epoch block counts by header protocol version (Rich /epoch/{e}/block-protocols, increment D). Captured on both the live-follow N2N path and the from-genesis fold (BlockView.header).",
  },
  "/tx_outs_epoch": {
    server: "rich", route: "/epoch/{e}/tx-outs", level: "partial",
    note: "Cursor-paged outputs in an epoch via a by-slot output index + epoch→slot range (Rich /epoch/{e}/tx-outs, increment E).",
  },
  "/account_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Stake-credential pattern (stake1…) → UTxOs (Kupo); also UtxoRPC SearchUtxos.",
  },
  "/account_txs": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Tx ids from the matches under a stake credential.",
  },
  "/account_addresses": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Distinct payment addresses under the stake credential, from matches.",
  },
  "/account_assets": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Native assets across the stake credential's UTxOs.",
  },

  // --- Asset (Rich entity + Kupo by-policy/by-asset) ---
  "/asset_list": {
    server: "rich", route: "/tokens", level: "covered",
    note: "Token rankings (Rich /tokens, by supply/holders); also Worker /v1/cnt/tokens.",
  },
  "/policy_asset_list": {
    server: "rich", route: "/policy/{policyId}", level: "covered",
    note: "Policy entity (Rich); also Kupo /matches/{policy} + UtxoRPC SearchUtxos{policyId}.",
  },
  "/asset_token_registry": {
    server: "rich", route: "/asset/{policy.name}", level: "partial",
    note: "Per-asset registry metadata via the Rich asset entity.",
  },
  "/asset_info": {
    server: "rich", route: "/asset/{policy.name}", level: "covered",
    note: "Asset entity (Rich): supply, holders, first-mint, registry metadata.",
  },
  "/asset_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Asset pattern policy.name (Kupo); also UtxoRPC SearchUtxos{asset}.",
  },
  "/asset_addresses": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Holders' addresses from the by-asset matches; or the Rich asset entity.",
  },
  "/asset_nft_address": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Single unspent holder of an NFT (asset pattern, ?unspent).",
  },
  "/policy_asset_addresses": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "Policy pattern → holders + quantities.",
  },
  "/policy_asset_info": {
    server: "rich", route: "/policy/{policyId}", level: "partial",
    note: "Policy entity (Rich).",
  },
  "/asset_summary": {
    server: "rich", route: "/asset/{policy.name}", level: "partial",
    note: "Holder count via the Rich asset entity; tx-count not exposed.",
  },
  "/asset_txs": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Tx ids from the by-asset matches.",
  },
  "/asset_history": {
    server: "rich", route: "/asset/{policy.name}/history", level: "covered",
    note: "Per-event mint/burn history (slot, tx, signed quantity, action) — indexed mint-event store (WS-3).",
  },
  "/policy_asset_mints": {
    server: "rich", route: "/policy/{policyId}/mints", level: "covered",
    note: "Per-asset mint/burn counts under a policy, from the indexed mint-event store (WS-3).",
  },

  // --- Script / datum (Kupo by-hash) ---
  "/script_info": {
    server: "kupo", route: "/scripts/{hash}", level: "covered",
    note: "Script by hash → {language, script CBOR} (Kupo /scripts/{hash}) — fuller than the Worker's /v1/scripts list.",
  },
  "/script_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "covered",
    note: "UTxOs at a script address (payment credential = script hash) via Kupo /matches.",
  },
  "/datum_info": {
    server: "kupo", route: "/datums/{hash}", level: "covered",
    note: "Datum by hash (Kupo /datums/{hash}); also UtxoRPC ReadData.",
  },
  "/script_redeemers": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Redeemers on spent_at of matches; no dedicated by-script-hash redeemer index.",
  },
  "/reference_script_utxos": {
    server: "kupo", route: "/matches/{pattern}", level: "partial",
    note: "Matches carry script_hash (reference script); no direct server-side filter by it.",
  },

  // --- Pool registry (Rich /pool/*, from LedgerProjection — WS-1) ---
  "/pool_list": {
    server: "rich", route: "/pools", level: "covered",
    note: "All registered/retired pools with core params (Rich /pools).",
  },
  "/pool_info": {
    server: "rich", route: "/pool/{id}", level: "covered",
    note: "Pool entity: pledge/cost/margin/owners/relays/vrf/metadata/retirement (Rich /pool/{id}). Live stake/rewards omitted (ledger state).",
  },
  "/pool_relays": {
    server: "rich", route: "/pool/{id}", level: "partial",
    note: "Relays are a field of the Rich pool entity; not a dedicated all-pools relay list.",
  },
  "/pool_metadata": {
    server: "rich", route: "/pool/{id}", level: "covered",
    note: "On-chain metadata url+hash on the Rich pool entity (off-chain SMASH fetch is separate).",
  },
  "/pool_retirements": {
    server: "rich", route: "/pools/retired", level: "covered",
    note: "Pools with a scheduled retirement epoch (Rich /pools/retired).",
  },
  "/pool_delegators": {
    server: "rich", route: "/pool/{id}/delegators", level: "partial",
    note: "Current delegator credentials (reverse delegations index); live stake amount needs ledger state.",
  },
  "/pool_updates": {
    server: "rich", route: "/pool/{id}/updates", level: "partial",
    note: "Current folded params as the latest update; per-epoch update history needs ledger state.",
  },
  "/pool_owner_history": {
    server: "rich", route: "/pool/{id}", level: "partial",
    note: "Current pool owners on the Rich pool entity; per-epoch owner-stake history needs ledger state.",
  },
  "/pool_registrations": {
    server: "rich", route: "/pools", level: "partial",
    note: "Current active pool registrations (Rich /pools); per-epoch registration history needs ledger state.",
  },

  // --- Governance (Rich /gov/*, from LedgerProjection.governance() — WS-2) ---
  "/proposal_list": {
    server: "rich", route: "/gov/proposals", level: "covered",
    note: "Tabled proposals with action payload, return account, anchor, and embedded votes (Rich /gov/proposals).",
  },
  "/proposal_votes": {
    server: "rich", route: "/gov/proposals", level: "covered",
    note: "Per-proposal votes are embedded in each Rich /gov/proposals row.",
  },
  "/proposal_voting_summary": {
    server: "rich", route: "/gov/proposals", level: "partial",
    note: "Each proposal carries a yes/no/abstain vote COUNT; stake-weighted power needs ledger state.",
  },
  "/voter_proposal_list": {
    server: "rich", route: "/gov/proposals", level: "partial",
    note: "All tabled proposals (the set any voter can vote on); not filtered per voter.",
  },
  "/vote_list": {
    server: "rich", route: "/gov/votes", level: "covered",
    note: "Every on-chain vote keyed to its proposal (Rich /gov/votes).",
  },
  "/drep_list": {
    server: "rich", route: "/gov/dreps", level: "covered",
    note: "Registered DRep credentials + metadata anchors (Rich /gov/dreps).",
  },
  "/drep_info": {
    server: "rich", route: "/gov/dreps/{id}", level: "covered",
    note: "DRep registration + anchor (Rich /gov/dreps/{id}). Live voting power needs ledger state.",
  },
  "/drep_metadata": {
    server: "rich", route: "/gov/dreps/{id}", level: "covered",
    note: "DRep metadata anchor (url+hash) on the Rich DRep entity.",
  },
  "/drep_updates": {
    server: "rich", route: "/gov/dreps/{id}", level: "partial",
    note: "Current registration only; per-epoch DRep update history needs ledger state.",
  },
  "/drep_votes": {
    server: "rich", route: "/gov/dreps/{id}/votes", level: "covered",
    note: "Votes cast by one DRep (Rich /gov/dreps/{id}/votes).",
  },
  "/committee_votes": {
    server: "rich", route: "/gov/committee/votes", level: "partial",
    note: "All CC-hot votes (Rich /gov/committee/votes); CC member identity mapping is not tracked.",
  },
  "/pool_votes": {
    server: "rich", route: "/gov/pool-votes/{id}", level: "covered",
    note: "Votes cast by one stake pool (Rich /gov/pool-votes/{id}).",
  },

  // --- Ogmios (bean-index IS an Ogmios server) ---
  "/ogmios": {
    server: "ogmios", route: "queryNetwork/tip", level: "partial",
    note: "bean-index IS an Ogmios JSON-RPC server (HTTP + WS): tip, queryLedgerState/utxo, submitTransaction, findIntersection/nextBlock — a read+submit SUBSET of the Ogmios method set.",
  },
};

/** Does any bean-index server serve this Koios endpoint? */
export function beanCovers(koios: string): BeanServe | undefined {
  return BEAN_INDEX_COVERAGE[koios];
}
