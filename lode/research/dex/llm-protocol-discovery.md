---
type: Research
title: "LLM-assisted DEX and protocol discovery"
---

# LLM-assisted DEX and protocol discovery

Question: can we use a fast local model, such as a small Gemma-class model, to detect DEXs and similar
protocols from transactions, datums, redeemers, and scripts?

Short answer: yes, but only as a discovery and triage layer. The production analytics path still needs
deterministic `DexDef` decoders, real golden vectors, and oracle cross-checks. An LLM can reduce the
research time needed to find unknown protocols and likely datum layouts; it should not be the source of
truth for reserves, fees, swaps, or public analytics.

## Recommended boundary

Use deterministic scanning to mine candidates, then ask the LLM to classify compact cluster summaries.
Do not run an LLM over every transaction in the live serving path.

```
settled chain scan
  -> deterministic protocol-candidate features
  -> cluster by script hash / behavior / datum shape
  -> LLM labels and explains clusters
  -> reviewer accepts candidate protocols
  -> deterministic DexDef + tests
  -> backfill/export into ClickHouse
```

This keeps the expensive, fuzzy step out of consensus-adjacent or public-serving logic. The model helps
answer "what should we inspect next?", not "what happened in this swap?".

## Deterministic candidate mining

Before any model call, build protocol-shaped summaries from chain data:

- Cluster by payment script hash, full address where useful, policy IDs, and recurring asset names.
- Detect pool-like behavior:
  - one script UTxO consumed and one script UTxO recreated in the same transaction;
  - stable identity asset or LP asset present across the pool chain;
  - two reserve assets whose quantities move in opposite directions;
  - high churn, many users, repeated batcher-style transactions.
- Detect order-like behavior:
  - user-created script UTxOs later consumed by batcher transactions;
  - inline datums with repeated shapes;
  - payouts to user addresses after a pool UTxO update.
- Fingerprint datums and redeemers:
  - constructor tags;
  - field counts;
  - byte/int/list/map positions;
  - asset-like byte fields;
  - repeated field paths that correlate with reserve assets, fees, deadlines, or recipients.
- Summarize script behavior:
  - script hash;
  - script type/size;
  - rough UPLC builtins used, if available;
  - common redeemer tags and datum constructors.

These features are deterministic and reproducible. They also make model input small enough for a fast
local classifier.

## LLM input shape

Feed the model structured summaries, not raw chain bytes. A useful input record for one cluster:

```json
{
  "cluster_id": "script:...",
  "network": "mainnet",
  "script_hash": "...",
  "tx_count": 128934,
  "unique_users": 43122,
  "pool_like_updates": 98211,
  "order_like_utxos": 64320,
  "asset_pairs_seen": [
    ["lovelace", "policy.assetNameHex"],
    ["policyA.nameA", "policyB.nameB"]
  ],
  "datum_shapes": [
    {"constructor": 0, "fields": ["bytes", "bytes", "int", "int", "list"], "count": 98111}
  ],
  "redeemer_shapes": [
    {"constructor": 1, "fields": ["int", "bytes"], "count": 12230}
  ],
  "sample_txs": [
    {
      "tx_id": "...",
      "consumes_script_utxos": 3,
      "creates_script_utxos": 1,
      "reserve_delta_summary": "assetA increases, assetB decreases",
      "payout_count": 2
    }
  ]
}
```

For UPLC, prefer a compact feature digest over raw decompiled text. Raw decompilation can be noisy and
large; the more reliable signal is often UTxO behavior plus datum shape.

## Prompt contract

Ask the model for a constrained classification:

```text
Classify this Cardano eUTxO protocol cluster.

Allowed labels:
- constant-product AMM pool
- stable-swap AMM pool
- concentrated-liquidity pool
- DEX order
- NFT marketplace listing
- lending/borrowing protocol
- staking/vault protocol
- launchpad
- unknown

Return JSON only:
{
  "label": "...",
  "confidence": 0.0-1.0,
  "evidence": ["..."],
  "likely_protocol_family": "... or null",
  "candidate_pool_fields": {"asset_a": "...", "asset_b": "...", "reserve_a": "...", "reserve_b": "...", "fee": "..."},
  "candidate_order_fields": {"offered_asset": "...", "wanted_asset": "...", "min_receive": "...", "receiver": "..."},
  "golden_vector_candidates": ["txhash#index", "..."],
  "risks": ["..."]
}
```

The result should be treated as a ranked research queue. Low-confidence or high-risk clusters stay
unknown until a human or deterministic verifier proves them.

## Where this helps

This can accelerate:

- non-Minswap DEX discovery and prioritization;
- identifying protocol versions under one brand;
- finding common AMM shapes that could share a generic adapter;
- spotting NFT marketplaces, lending protocols, launchpads, and vaults;
- choosing real on-chain golden-vector transactions;
- drafting a first-pass decoder hypothesis before reading protocol source code.

It is especially useful when protocol docs are incomplete or stale but the on-chain behavior is highly
regular.

## Where this must not be used

Do not use LLM output directly for:

- reserve accounting;
- fee math;
- trade reconstruction;
- public ClickHouse rows;
- `/v1/dex/*` responses;
- rollback behavior;
- production protocol identification without a deterministic decoder.

Reasons:

- UPLC is compiled and often not semantically obvious.
- Models can hallucinate labels or field meanings.
- Malicious contracts can mimic known shapes.
- Analytics need deterministic replay and reproducible exports.
- Exact arithmetic and datum parsing require byte-for-byte tests, not probabilistic classification.

## Verification path

Every accepted LLM-discovered candidate must become normal deterministic work:

1. Research the protocol identifiers: payment script hashes, policies, asset names, datum schemas, and
   order addresses.
2. Capture real on-chain golden vectors.
3. Add a `DexDef` or protocol adapter with positive and negative tests.
4. Add regression tests for any ambiguity found during discovery.
5. Run the decoder against a bounded chain window and compare to external oracle data where available.
6. Backfill ClickHouse only after the decoder is deterministic and tested.

This matches the existing DEX testing strategy in [differential-harness.md](differential-harness.md).

## Implementation sketch

Add a separate offline command, not a runtime dependency:

```text
bean-index protocolDiscover \
  --network=mainnet \
  --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
  --out-dir=protocol-candidates \
  --max-samples-per-cluster=20
```

Outputs:

- `clusters.jsonl`: deterministic feature summaries.
- `samples/<cluster-id>/*.json`: representative transactions and datum/redeemer summaries.
- `llm-labels.jsonl`: model classifications, prompts, model name, model digest, and timestamp.
- `accepted-candidates.md`: human-reviewed candidates promoted to decoder work.

Run the LLM as an optional second pass:

```text
protocol-candidates/clusters.jsonl
  -> local model runner
  -> protocol-candidates/llm-labels.jsonl
```

The model runner should record enough metadata to make the triage reproducible:

- model family and version;
- model file hash or container digest;
- prompt template version;
- input cluster hash;
- output JSON;
- reviewer decision.

## Suggested first milestone

Start with a non-mutating report over mainnet:

- top 100 script clusters by pool-like update count;
- top 100 script clusters by order-like UTxO count;
- top 50 unknown clusters that most resemble AMMs;
- top 50 unknown clusters that most resemble NFT marketplaces;
- one page per high-confidence candidate with sample transactions.

Then use the report to choose the next deterministic decoder after Minswap. SundaeSwap and WingRiders
should still be researched from source/docs first, but the discovery report can confirm coverage and
find additional versions or addresses.

## Open questions

- How much UPLC feature extraction is worth doing before diminishing returns?
- Can datum-shape clustering infer common AMM field paths well enough to generate adapter skeletons?
- Should we maintain a curated "known protocol cluster" registry beside `DexRegistry` for non-DEX
  protocols too?
- What confidence threshold is acceptable for automatic issue/todo creation, versus human review only?
- Which local model gives the best throughput/quality tradeoff on compact structured summaries?

