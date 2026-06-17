---
type: Glossary
title: "Glossary"
---

# Glossary

- **UTxO** — Unspent Transaction Output. Cardano's accounting model (eUTxO).
- **Slot / Epoch** — a slot is the smallest time unit (1s on mainnet); an epoch
  is a fixed number of slots (432000 on mainnet, 86400 on Preview).
- **Praos** — Cardano's proof-of-stake consensus (Ouroboros Praos). Slot leaders
  are chosen privately via a VRF weighted by stake.
- **VRF** — Verifiable Random Function. Proves "I am the leader of slot N"
  without revealing the key. Cardano uses ECVRF-ED25519-SHA512-Elligator2.
- **KES** — Key Evolving Signature. Forward-secure signature whose key evolves
  each period so a compromised key cannot forge past blocks. Mainnet = Sum6KES.
- **Operational certificate (opcert)** — links a pool's cold key to its current
  KES (hot) key for a range of KES periods.
- **Nonce (η)** — epoch randomness folded from VRF outputs; seeds leader election.
- **mux / SDU** — the multiplexer runs many mini-protocols over one TCP bearer;
  an SDU (Service Data Unit) is one framed segment with an 8-byte header.
- **Mini-protocol** — a typed request/response state machine: Handshake,
  ChainSync, BlockFetch, TxSubmission2, KeepAlive, PeerSharing.
- **N2N / N2C** — Node-to-Node (peers over TCP) vs Node-to-Client (local apps
  over a Unix socket).
- **CBOR / CDDL** — Concise Binary Object Representation (RFC 8949), the wire +
  on-disk format; CDDL is its schema language. Cardano needs *canonical* CBOR.
- **Era** — a ledger ruleset version: Byron → Shelley → Allegra → Mary → Alonzo
  → Babbage → **Conway** (current) → Dijkstra (next). We start at Conway.
- **HFC** — Hard Fork Combinator: the consensus machinery that stitches eras
  into one chain and wraps blocks/headers/state in an era-indexed union.
- **Snapshot bootstrap** — start from a trusted Conway ledger-state snapshot
  (Mithril or a synced node) instead of replaying from genesis. Skips Byron.
- **ChainDB** — ImmutableDB (finalized blocks) + VolatileDB (recent, rollback-able)
  + LedgerDB (ledger state: anchor snapshot + in-memory diffs).
- **k (security parameter)** — depth (2160 blocks on mainnet) beyond which the
  chain is considered immutable (no rollback).
- **FFM (Panama)** — Java's Foreign Function & Memory API; we use it for native
  crypto (libsodium VRF) and off-heap mmap storage.
- **Cardano Blueprint** — the vendor-neutral, implementation-independent
  protocol spec effort (`cardano-scaling/cardano-blueprint`, Apache-2.0). We use
  it as a cross-check oracle, strongest for the network CDDL. See
  [research/specs/cardano-blueprint.md](research/specs/cardano-blueprint.md).
- **Golden / conformance vector** — a fixed input→expected-output pair we assert
  against (e.g. decode a known CBOR blob, re-encode, expect byte-identical).
  We port these from upstream where licensing permits; see
  [research/test-fixtures/](research/test-fixtures/fixture-sources.md).
- **Phase-1 / phase-2 validation** — phase-1 is deterministic ledger-rule
  checking (UTxO, fees, certs); phase-2 is Plutus **script execution** within a
  CPU/memory budget. We reach phase-2 at M3+ (see adversarial corpus plan).
