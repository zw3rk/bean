---
type: Research
title: "Native pooltool.io tip notification for cardano-bean — research"
---

# Native pooltool.io tip notification for cardano-bean — research

- **Status:** research
- **Date:** 2026-06-09

---

## Overview

[pooltool.io](https://pooltool.io) is a Cardano stake pool analytics and
monitoring service. SPOs send "tip notifications" — a JSON payload containing
the pool's latest forged block — so pooltool can track pool performance, slot
battles, block propagation, and uptime.

The canonical way to send tips is via [CNCLI](https://github.com/cardano-community/cncli),
a Rust tool that queries a local `cardano-node`'s tip via the node-to-client
protocol and POSTs the data to pooltool's API. Bean, as a self-contained node,
can do this natively — no external tool needed.

---

## The pooltool.io API

### Endpoints

| Version | Endpoint | When used |
|---------|----------|-----------|
| v0 | `POST https://api.pooltool.io/v0/sendstats` | Shelley/early eras (no block VRF) |
| v1 | `POST https://api.pooltool.io/v1/sendstats` | Babbage/Conway (block VRF present) |

**Bean should use v1** — it only operates in the Conway era.

The request is a plain JSON POST with `Content-Type: application/json` and
`Accept: application/json`. No HTTP auth header — the API key is in the body.

### Authentication

Obtained from the pooltool.io profile page:

- **`apiKey`** — a per-account API key (format: `xxxx-xx-xx-xx-xxxx`)
- **`poolId`** — the pool's hex ID (28 bytes, Bech32-decoded)

Both go in the JSON body.

### v1 payload structure

```json
{
  "apiKey": "xxxx-xx-xx-xx-xxxx",
  "poolId": "abc123def456...",
  "data": {
    "nodeId": "",
    "version": "bean/0.1.0:abc1234",
    "at": "2025-06-09T12:34:56.789Z",
    "blockNo": 123456,
    "slotNo": 78901234,
    "slotInEpoch": 345678,
    "blockHash": "ab12cd34...",
    "parentHash": "fe98dc76...",
    "leaderVrf": "hex_leader_vrf_output_64bytes",
    "blockVrf": "hex_block_vrf_result_64bytes",
    "blockVrfProof": "hex_block_vrf_proof_80bytes",
    "nodeVKey": "hex_operational_cert_hot_vkey",
    "protocolMajorVersion": 10,
    "protocolMinorVersion": 0,
    "platform": "cardano-bean"
  }
}
```

### Field descriptions

| Field | Source in bean | Notes |
|---|---|---|
| `apiKey` | Config (CLI flag or env var) | Required |
| `poolId` | Config (CLI flag or derived from cold key) | Required |
| `data.nodeId` | `""` | Reserved, always empty |
| `data.version` | Bean version + git rev | `bean/<major.minor.patch>:<git_rev>` |
| `data.at` | `Instant.now()` at time of POST | ISO 8601 with millis |
| `data.blockNo` | `Forged.blockNo()` / `StoredBlock.blockNo()` | From forged or followed block |
| `data.slotNo` | `Forged.slot()` / `StoredBlock.slotNo()` | Absolute slot |
| `data.slotInEpoch` | `slotNo % slotsPerEpoch` | Optional, not in all cncli versions |
| `data.blockHash` | `Forged.hash()` / `StoredBlock.hash()` | 32-byte Blake2b-256 hex |
| `data.parentHash` | Header `prev_hash` field (or null→zero hash) | Previous block hash |
| `data.leaderVrf` | VRF cert `output` (header_body[5][0]) | 64 bytes hex, from forged/synced block |
| `data.blockVrf` | VRF cert `output` (header_body[5][0]) | Same as leaderVrf in Conway |
| `data.blockVrfProof` | VRF cert `proof` (header_body[5][1]) | 80 bytes hex (draft-03) |
| `data.nodeVKey` | Operational cert `hot_vkey` (header_body[8][0]) | Hot KES verification key |
| `data.protocolMajorVersion` | Header `protocol_version[0]` | Always 10 for Conway |
| `data.protocolMinorVersion` | Header `protocol_version[1]` | Varies per HF |
| `data.platform` | `"cardano-bean"` | Identifier string |

---

## What bean already has

Bean already generates or receives all required data through its existing code
paths — no new data collection infrastructure is needed.

### For forge mode

In `ForgeLoop.forgeSlot()` (line 111-181):

| Field | How bean gets it |
|---|---|
| `blockNo` | `tip.map(b -> b.blockNo() + 1).orElse(0L)` — line 135 |
| `slot` | `slot` parameter — the slot being forged |
| `hash` | `Blake2b.hash256(header)` — line 165 |
| `parentHash` | `tip.map(StoredBlock::hash).orElse(null)` — line 136 |
| `leaderVrf` / `blockVrf` | `cert.output()` — from `evaluateVrf()` line 118 |
| `blockVrfProof` | `cert.proof()` — from `evaluateVrf()` line 118 |
| `nodeVKey` | `opcert.hotKesVkey()` — the operational cert carries it |
| `protocolMajor/Minor` | `ForgeLoop` constructor params — lines 62-63 |

Everything needed is already in `ForgeLoop`'s local scope at the point where
`forgeSlot` returns `Optional.of(new Forged(...))`.

### For follow (relay) mode

In `NodeFollower.persistRolledForwardBlock()` (line 200-230):

| Field | How bean gets it |
|---|---|
| `blockNo` | `header.blockNo()` — from decoded `BlockHeader` |
| `slotNo` | `header.slot()` — from decoded `BlockHeader` |
| `hash` | `header.headerHash()` — the tag-24 preserved hash |
| `parentHash` | `header.prevHash()` — from decoded `BlockHeader` |
| `leaderVrf` / `blockVrfProof` | Decode from `rollForward.header()` bytes — the header_body CBOR |
| `nodeVKey` | Decode from `rollForward.header()` bytes — the header_body CBOR |
| `protocolMajor/Minor` | Decode from `rollForward.header()` bytes |

For follow mode, bean would need to decode the Conway header body from the
wrapped header bytes (the `#6.24(header)` bytes received via ChainSync) to
extract the VRF cert and KES vkey. The `BlockHeader` class already decodes
the header wrapper; extracting the header_body fields is a small addition.

---

## Integration design

### New module: `pooltool-notify`

```
node-app/src/main/java/com/zw3rk/bean/node/pooltool/
├── PooltoolTip.java          # Data record for a tip notification
├── PooltoolClient.java       # HTTP client: constructs JSON, POSTs to API
└── PooltoolNotifier.java     # Triggers: listens for new blocks, calls client
```

### `PooltoolTip` — the data record

```java
public record PooltoolTip(
    long blockNo,        // block number
    long slotNo,         // absolute slot
    byte[] blockHash,    // 32-byte header hash
    byte[] parentHash,   // 32-byte previous header hash (or zeros for genesis)
    byte[] leaderVrf,    // 64-byte VRF output
    byte[] blockVrfProof,// 80-byte VRF proof (draft-03)
    byte[] nodeVKey,     // hot KES verification key
    int protocolMajor,   // 10 for Conway
    int protocolMinor    // varies
) {}
```

### `PooltoolClient` — the HTTP client

```java
public final class PooltoolClient {
    private final String apiKey;
    private final String poolId;
    private final HttpClient http = HttpClient.newHttpClient();

    public PooltoolClient(String apiKey, String poolId) { ... }

    /** POST a tip notification to pooltool.io v1/sendstats. */
    public void sendTip(PooltoolTip tip) throws IOException, InterruptedException {
        String json = toJson(tip);
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("https://api.pooltool.io/v1/sendstats"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("pooltool reported " + resp.statusCode() + ": " + resp.body());
        }
    }

    private String toJson(PooltoolTip tip) {
        // Manual JSON construction (no Jackson dependency — Rule 10)
        // or use a lightweight JSON writer.
    }
}
```

### `PooltoolNotifier` — the wiring

Two integration points depending on mode:

**Forge mode** (`ForgeServeMain` or `ForgeLoop`):
```java
// In ForgeLoop.forgeSlot(), after successful forge:
Optional<Forged> result = forgeSlot(slot, epochNonce, sigma, activeSlotCoeff, bodyTxs);
result.ifPresent(forged -> {
    pooltoolNotifier.notify(new PooltoolTip(
        forged.blockNo(), forged.slot(), forged.hash(),
        parentHash, cert.output(), cert.proof(),
        opcert.hotKesVkey(), protocolMajor, protocolMinor));
});
```

**Follow (relay) mode** (`NodeFollower.persistRolledForwardBlock`):
```java
// After persisting the followed block:
if (pooltoolNotifier != null && header.isConway()) {
    pooltoolNotifier.notify(fromHeader(header, rollForward.header()));
}
```

### Optional: rate limiting and retry

pooltool.io is a free community service. To be a good citizen:

- **Rate limit:** At most one POST per block forged/adopted (natural limit — one
  block per slot). No additional throttling needed.
- **Retry:** On transient HTTP failure (5xx, timeout), retry up to 3 times with
  exponential backoff (1s, 2s, 4s).
- **Background:** Send on a virtual thread so a slow pooltool response never
  delays block adoption or the next forge slot.

```java
// In PooltoolNotifier:
private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

public void notify(PooltoolTip tip) {
    executor.submit(() -> sendWithRetry(tip));
}
```

---

## Configuration

Minimal additions to `FullNodeMain` (or a config module):

| CLI flag | Env var | Default | Description |
|---|---|---|---|
| `--pooltool-api-key` | `POOLTOOL_API_KEY` | (none) | API key from pooltool.io profile. If unset, tip notification is disabled. |
| `--pooltool-pool-id` | `POOLTOOL_POOL_ID` | (none) | Hex pool ID (28 bytes). Required when api-key is set. |
| `--pooltool-platform` | — | `"cardano-bean"` | Platform identifier sent in the `platform` field. |

If `--pooltool-api-key` is not provided, no HTTP calls are made — the feature is
opt-in and zero-cost when disabled.

The `--pooltool-pool-id` can optionally be derived from the pool's cold
verification key hash when a `PoolKeys` is loaded, but an explicit flag is
simpler and matches how CNCLI is configured.

---

## What is NOT needed

- **No signature production** — the tip notification is a plain JSON POST. It is
  not cryptographically signed. pooltool trusts the API key.
- **No leader log calculation** — pooltool has a separate API for leader logs
  (`/v0/sendslots`). Bean does not need to implement leader log submission for
  tip notification. That is a separate feature.
- **No stake distribution queries** — the tip payload only needs the pool's own
  block data, not the full stake distribution.
- **No websocket or persistent connection** — one HTTP POST per block, fire and
  forget (with retry).

---

## Implementation checklist

1. **[ ] Add `pooltool-notify` package** under `node-app/src/main/java/.../pooltool/`
2. **[ ] Implement `PooltoolTip` record** — the data object
3. **[ ] Implement `PooltoolClient`** — JSON construction + HTTP POST + retry
4. **[ ] Implement `PooltoolNotifier`** — virtual-thread executor + wiring hooks
5. **[ ] Wire into forge path** — `ForgeLoop.forgeSlot()` calls notifier on success
6. **[ ] Wire into follow path** — `NodeFollower.persistRolledForwardBlock()` extracts VRF/opcert from the followed header
7. **[ ] Add CLI flags** — `--pooltool-api-key`, `--pooltool-pool-id`
8. **[ ] Test** — unit test JSON serialization; integration test against pooltool's sandbox or with a mock HTTP server

---

## Effort estimate

| Component | Effort |
|---|---|
| `PooltoolTip` + `PooltoolClient` + JSON building | 1 day |
| `PooltoolNotifier` + virtual-thread executor + retry | 1 day |
| Forge wiring (data is already in scope) | 0.5 day |
| Follow wiring (decode header_body fields from raw header) | 1 day |
| CLI flags + config | 0.5 day |
| Tests | 1 day |
| **Total** | **~5 days** |

---

## References

- pooltool.io: https://pooltool.io
- pooltool.io GitHub: https://github.com/papacarp/pooltool.io
- CNCLI (reference tip sender): https://github.com/cardano-community/cncli
  - Key file: `cncli/src/nodeclient/sync/pooltool.rs` — constructs the v0/v1 POST
- Guild Operators `cncli.sh`: https://github.com/cardano-community/guild-operators
- Bean's forge loop: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeLoop.java`
- Bean's node follower: `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java`
- Bean's block header decoder: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java`
