---
type: Runbook
title: "Genesis-sync fixtures (M8.0d) — how the gate artifacts are produced"
---

# Genesis-sync fixtures (M8.0d) — how the gate artifacts are produced

> **Purpose.** The byte-level stages of the genesis-sync plan
> ([sync-from-genesis.md](../plan/sync-from-genesis.md), M8.1–M8.11) are gated by
> golden vectors and per-era ledger-state snapshots that this repo does **not**
> vendor. This runbook is the **gate enabler** (M8.0d): the exact, reproducible
> procedure to generate them, so the codec/validator/replay stages are "run the
> procedure + implement against the output," never "guess a byte format."
>
> **Status:** procedure (not yet executed in CI — the snapshot steps require a
> **synced archive `cardano-node`**, which is an operator resource, not a build
> input). The genesis-config steps are self-contained and verifiable now.

---

## 0. What each gate needs

| Gate (plan §5) | Artifact | Source |
|---|---|---|
| **G-CODEC** | per-era block/header/tx/pparams **golden CBOR** (positive + negative) | upstream `cardano-ledger` / `ouroboros-consensus` test corpora (port), or real on-chain bytes (round-trip) |
| **G-CONSENSUS** | per-protocol header vectors + a real testnet **header range** | a synced node's ImmutableDB, or block-fetch from peers |
| **G-REPLAY** | per-era **`NewEpochState` snapshot brackets** (era start + era end) | a synced archive `cardano-node` (`query ledger-state`), or Mithril ancillary snapshots |
| **G-REWARD** | per-epoch `nesRu` inside the bracket snapshots | (same as G-REPLAY) |

---

## 1. Genesis configs (self-contained — do this now)

Each network publishes its era genesis files. They are small, public, and their
hashes are pinned in the node config. bean's `ShelleyGenesis` (M8.0c) already
parses the Shelley one; Byron/Alonzo/Conway loaders follow the same pattern.

```
NET=preview   # or preprod, mainnet
base=https://book.world.dev.cardano.org/environments/$NET
for g in byron-genesis shelley-genesis alonzo-genesis conway-genesis; do
  curl -fsSL "$base/$g.json" -o "node-app/src/test/resources/genesis/$NET-$g.json"
done
# Pin each file's hash against the network config's *GenesisHash field:
curl -fsSL "$base/config.json" | grep -i genesishash
```

- **Byron** hash = `blake2b256(canonical-JSON(byron-genesis))` (the Galois
  canonical-JSON variant — implement per CIP/`cardano-ledger`); **Shelley/Alonzo/
  Conway** hash = `blake2b256(raw bytes)`. Verify the computed hash equals the
  config's pinned `…GenesisHash` before trusting a fetched file.
- **Provenance:** the configs are the public network parameters (no license
  restriction on the data); record the source URL + retrieval date alongside each
  committed fixture. Already partly fetched by `scripts/run.sh` for `make run`.

**Verifiable now:** the committed `preview-shelley-genesis.json` +
`ShelleyGenesisTest` (M8.0c) is the first instance.

---

## 2. Golden codec vectors (G-CODEC / G-CONSENSUS)

Two grounding routes; prefer (a) where the upstream corpus exists, use (b) to
broaden coverage with real on-chain bytes.

**(a) Port upstream test vectors** (rule 3: study, don't transliterate; rule 4/8:
positive + negative). Pin the upstream commit in the vector file.
- `ouroboros-consensus`: `…/Test/Consensus/Cardano/Examples.hs`,
  `…/Cardano/Golden/*`, `cddl/{node-to-node,node-to-client}/*` — header/block/tx
  round-trip + CDDL.
- `cardano-ledger`: `eras/<era>/impl/cddl/` + the era's `…/test/…/Golden*` /
  `…/CDDL*` fixtures — tx body / witness / pparams.
- These ship as Haskell-constructed values + binary `.cbor` goldens, so port them
  by **running the upstream test suite once** to emit the bytes (or copy the
  committed `.cbor` files), not by transcribing hex from a web page.

**(b) Real on-chain bytes, round-trip** (the grounding bean already uses for the
Byron address codec): decode a real item, assert `encode(decode(x)) == x`. Because
a wrong codec almost never re-encodes to the original bytes, this validates the
codec against reality without an external "expected" structure.
- A transaction's raw CBOR: koios `POST /tx_cbor` (body `{"_tx_hashes":["…"]}`),
  or Ogmios, or a Blockfrost `…/cbor` endpoint.
- A block's raw CBOR for the header/segwit layout: from a synced node's ImmutableDB
  (§3) or an Ogmios `queryNetwork`/dump.
- Pick items from each target era (Babbage ≈ Conway; Alonzo = "Conway tx + TPraos
  header"; Shelley/Allegra/Mary the structural variants — plan §2).

> **Note:** round-trip validates **decode/encode**, not **consensus**. Header
> *leadership* verification (G-CONSENSUS) additionally needs the epoch nonce +
> stake distribution from the ledger state (§3) — a header cannot be validated in
> isolation.

---

## 3. Per-era ledger-state snapshot brackets (G-REPLAY) — needs a synced node

The keystone gate: replay an era's span and assert the resulting `NewEpochState`
equals a trusted snapshot, field-for-field (UTxO, `nesRu`, `nesPd`, nonces,
pparams, pots). Each era is bracketed by a snapshot at its **start** and **end**.

**Prerequisite:** a **synced archive `cardano-node`** for the network (keeps all
block bodies; ledger state reachable at any point). Export
`CARDANO_NODE_SOCKET_PATH` and use the matching `cardano-cli`.

```
# Pick the bracket points from the network's HF schedule (config.json /
# byron|shelley genesis + the *HardForkAtEpoch settings). Example shape:
for slot in <era-start-slot> <era-end-slot>; do
  # roll the node to <slot> (sync to it), then dump the ledger state:
  cardano-cli <era> query ledger-state --testnet-magic "$MAGIC" \
    --out-file "fixtures/$NET/ledger-$slot.json"
done
cardano-cli query tip --testnet-magic "$MAGIC"   # records point/epoch/era
```

**Open design decision (settle when implementing M8.1/M8.3):** which snapshot
format the brackets use —
- **(i) Mithril ancillary CBOR** (`state` + MemPack `tables`) — *what bean's
  `SnapshotLoader` already reads*; available only at recent points, and only for
  eras Mithril still serves. Cheapest to consume.
- **(ii) `cardano-cli query ledger-state --out-file` JSON** — available at any
  point/era from a synced node, but a different shape; bean would add a
  JSON-`NewEpochState` reader (or a field-wise comparator) for the gate.
Recommendation: (ii) for arbitrary historical era boundaries (the brackets), (i)
for the recent turbodaedalus default — and the G-REPLAY comparator reads both into
the same in-memory `NewEpochState` for the field-for-field diff.

**Cross-check oracle:** the same synced node *is* the oracle for G-ORACLE — run it
beside bean on the same `db/` and diff `tip`/`utxo`/`protocol-parameters` across
the boundary (extends [m6-soak-crosscheck](m6-soak-crosscheck.md) to span a fork).

---

## 4. Where fixtures live + provenance

- Genesis configs + small golden CBOR: committed under
  `…/src/test/resources/{genesis,golden}/<net>/…` (small, license-free network
  data / Apache-2.0 upstream vectors).
- Large per-era ledger snapshots: **not committed** (GB-scale) — generated by §3
  into a gitignored `fixtures/` dir; the runbook + the exact bracket points are the
  reproducible record. Catalog provenance (source, commit/date, network, point) in
  `lode/research/test-fixtures/`.

---

## 5. Bootstrapping order (matches plan §6)

1. **Now:** §1 genesis configs per network (verifiable without a node).
2. **With a synced node:** §3 brackets for the target era boundary → unblocks that
   era's M8.3–M8.8 G-REPLAY gate.
3. **Per era:** §2(a) port the upstream codec goldens (or §2(b) real bytes) →
   G-CODEC, then implement the codec, then the §3 bracket replay.
4. Consensus (M8.2): §2 header vectors + §3 ledger state (nonce/stake) for
   leadership.
