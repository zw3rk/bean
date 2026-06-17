---
type: Research
title: "Block-producer identity — how a forged block reveals (or hides) its implementation"
---

# Block-producer identity — how a forged block reveals (or hides) its implementation

How does a Cardano block say "I was produced by implementation X"? Short answer: the
network protocol gives it **almost no room**, by design — which is exactly why alternative
nodes interoperate. What little room exists is one unchecked byte in the header, and the
ecosystem is moving the real mechanism into the block body (CIP-0180).

## The header offers no name — only protocol numbers + keys

The N2N/N2C handshake carries **no software identity** (no user-agent/name): just supported
protocol version numbers + `VersionData` (network magic, diffusion mode, peer-sharing, query).
A node is identified only by protocol behaviour, so bean is indistinguishable-by-name from a
stock `cardano-node` — the property that lets it interop.

In a forged block, the producer controls only:
- **`issuer_vkey` / `vrf_vkey` / `operational_cert`** — identify the *pool* (its keys), not the
  software.
- **`protocol_version = [major, minor]`** (Conway `header_body` idx 9) — the one version field.

## The `protocol_version` fields: major is load-bearing, minor is a free fingerprint

cardano-node forges with `protocol_version` taken from `cardanoProtocolVersion` /
`shelleyProtocolVersion` — a value **hardcoded in the node-software build** ("the highest
protocol version this node supports"), stamped verbatim into every block. It is **not** read
from the ledger's enacted protocol parameters.

- **major** — bounded by the obsolete-node check (`pvMajor` must not exceed the ledger's max),
  and in practice equals the chain's **enacted** major (a hard fork bumps it and subsequent
  blocks carry it). So a producer cannot stamp an arbitrary major; it must match the network.
- **minor** — **never validated** by consensus (cardano-ledger checks only the major; Amaru's
  header rule likewise ignores the minor). It is therefore a free `uint` = a de-facto
  **producer-software fingerprint**. cardano-node hardcodes `0`.

There is nothing else free-form: no Byron-era `ApplicationName`/`SoftwareVersion` survives into
Shelley+ (Praos) headers, and a producer cannot add block-level metadata (the only metadata is
per-tx `auxiliary_data`, set by tx authors, committed to by the body hash).

The node **software** version (e.g. `10.1.4`) is **not on-chain at all**. pooltool.io's
"version distribution" is **self-reported telemetry**: SPOs run `cncli sendtip`, which shells out
to `cardano-node --version` and POSTs `"<semver>:<gitrev>"` to `api.pooltool.io/v1/sendstats`
(that payload *also* carries the header's `protocolMajor/MinorVersion` as separate fields).

## Who stamps what (the minor)

| Implementation | header minor | Notes |
|---|---|---|
| cardano-node | `0` | hardcoded `cardanoProtocolVersion` minor |
| Dingo (Go, blinklabs-io) | `69` | deliberate marker: `const BlockHeaderProtocolMinor = 69`, [PR #1968](https://github.com/blinklabs-io/dingo/pull/1968) — *"to identify Dingo easily on preview"*; forges on testnets today |
| Amaru (Rust, pragma-org) | — | does not forge yet (block-producer milestone ~2026-07); no marker decided |
| **cardano-bean** | **`67`** | our fingerprint — `BlockForge.BEAN_PROTOCOL_MINOR` |

There is **no registry or CIP** reserving these minors; each is an informal choice. This is why
our soak saw a Preview block with header minor `69` (a Dingo-forged block) while the oracle
served enacted minor `0`.

## The proper mechanism: CIP-0180 (the minor trick is interim)

[CIP-0180 "Block Producer Identification"](https://github.com/cardano-foundation/CIPs/pull/1157)
proposes the durable solution: an **optional ≤32-byte free-form text field** (compared to an HTTP
`User-Agent` / Ethereum "graffiti") in the **block body** (new 6th element), Dijkstra era, purely
informational, opt-out via nil. Motivation explicitly names the multi-implementation world
(cardano-node, Amaru, Dingo, Torsten, Gerolamo). A reviewer even proposes dropping the header
`protocol_version` from `[major, minor]` to just `[major]` since the minor "has never actually
been used" — i.e. retiring the very trick Dingo/bean use. The header-minor fingerprint is a
**preview-era wink**; CIP-0180 is the thing to adopt when Dijkstra lands.

## bean's decisions

1. **As a follower (serving pparams):** *ignore* the followed header's minor; the served
   `protocol_version` tracks only the enacted **major** (a hard fork) and keeps the enacted minor
   (governance-set, ~always 0). The header minor is a producer fingerprint, not the ledger minor —
   serving it was a real bug a soak caught (bean served `69`, oracle served `0`).
   See `ProtocolVersionEnactor`.
2. **As a producer (forging):** stamp `protocol_version.minor = `**`67`** (`BlockForge.BEAN_PROTOCOL_MINOR`),
   a fixed fingerprint, while the **major** tracks the chain. The major is **not** a fingerprint:
   it must equal the network's enacted major or the block is rejected. `ForgeServeMain` defaults
   it to the Conway devnet bootstrap (`DEFAULT_FORGE_PROTOCOL_MAJOR = 9`) and accepts a
   `-Dcardano.bean.forge.protocol-major=<n>` override per network; a real-network SPO forge path
   should instead derive the major from the loaded snapshot's enacted protocol parameters
   (`Enact.protocolVersionOf`). Stamping `67` is interop-safe (the minor is consensus-irrelevant).
3. **Future:** adopt CIP-0180's block-body identification field (`"cardano-bean/<version>"`) when
   the Dijkstra era introduces it; that supersedes the `67` minor.

## Sources

- cardano-node / ouroboros-consensus forging: `shelleyProtocolVersion`/`cardanoProtocolVersion`
  ("highest protocol version this node supports… stored in produced blocks"); minor not validated
  (obsolete-node check is major-only).
- Dingo: `internal/version/version.go` (`BlockHeaderProtocolMinor = 69`), `ledger/forging/builder.go`,
  PR #1968.
- Amaru: `pragma-org/amaru` milestones (block-producer ~2026-07); header rule checks major only.
- pooltool/cncli: `cardano-community/cncli` `src/nodeclient/sync/pooltool.rs` (`sendstats` payload;
  `version` = `cardano-node --version`), v5.0.5 "Send protocol versions to pooltool".
- CIP-0180: `cardano-foundation/CIPs#1157`.
