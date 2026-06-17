---
type: Overview
title: "Genesis sync — what it would take, and what it buys"
---

# Genesis sync — what it would take, and what it buys

Research digest reconciling four independent passes (2026-06-15) on the question
*"what is needed to let cardano-bean sync from genesis instead of from a Conway
snapshot, and what are the work implications?"* Feeds
[ADR-0013](../../decisions/0013-genesis-sync-and-bootstrap-trust.md) (revisits
[ADR-0004](../../decisions/0004-conway-snapshot-bootstrap.md)).

Passes: (1) bean-codebase bootstrap/era audit; (2) Byron-era requirements +
magnitude; (3) Shelley→Conway / TPraos marginal effort; (4) strategic
alternatives + how other nodes bootstrap. Passes 2–4 are grounded in current
upstream (`IntersectMBO/cardano-ledger` @ `cd8b7fab`, `ouroboros-consensus` @
main, fetched 2026-06-15) with the citations kept inline below. Pass 1 cites
bean source `file:line`. Where a pass self-corrected a wrong figure, the
correction is preserved (see *Corrections*).

---

## TL;DR

- **Genesis sync and bean's no-Byron design are mutually exclusive on mainnet.**
  You cannot validate from slot 0 without Byron. So "add genesis sync" is not a
  feature toggle — it is *first* "build a Byron node," *then* "build TPraos + the
  five intermediate-era codecs," *then* wire the hard-fork combinator.
- **Sizing:** Byron ≈ a second, distinct node (~20k LOC upstream: separate PBFT
  consensus + ledger + crypto + genesis format). Intermediate eras ≈ mostly small
  deltas off the existing Conway impl **except** the **TPraos** consensus
  discontinuity (a genuinely separate header + leader-election path). Net: two
  milestones, comparable to a large fraction of the original M1–M6, not a sprint.
- **Nothing is permanently lost by snapshot-bootstrapping.** Raw historical
  blocks are re-fetchable from peers (chain-sync/block-fetch) and from Mithril
  (incremental, by immutable-file range). What *requires* forward replay is
  *derived* historical state (point-in-time UTxO, per-epoch stake/rewards).
- **A full indexer needs all-era *decode*, not genesis *validation*.** db-sync
  explicitly omits crypto-signature validation; the Java Yaci-Store/Ledger-Sync
  does the same. So "full history index" argues for **all-era decoders** (a
  subset of the genesis-sync surface) — not for PBFT/TPraos consensus validation.
- **The real live decision is therefore not "genesis sync yes/no"** (it's off-
  mission per ADR-0004) **but "how much to harden the snapshot trust"** —
  in-node Mithril certificate verification — plus, separately, whether
  `bean-index` (ADR-0011) grows all-era decoders for full history.

---

## 1. What bean assumes today (Conway-snapshot lock-in)

Audit of the current tree. The network layer is already era-agnostic; everything
above the wire is Conway-only.

| Layer | State | Cite |
|---|---|---|
| Bootstrap | Ledger state loaded **only** from a Conway Mithril snapshot; HardFork telescope → Conway arm; era index hardcoded =6. No slot-0 path (the "from genesis" log line fires only when *no* snapshot loads). | `FullNodeMain.java:138-156`, `SnapshotLoader.java:439-457` |
| Era registry | `Era` enum = `CONWAY(6)`, `DIJKSTRA(7)` only. Non-Conway blocks/headers returned un-parsed or `requireConway()`-fail. Byron absent entirely. | `network-protocols/.../Era.java:52-61`, `BlockView.java:77-99`, `BlockHeader.java:99-130` |
| Nonces | Praos nonces read **only** from the snapshot `PraosState`; no genesis-seed path. | `SnapshotLoader.java:349-378` |
| Ledger | Strictly Conway phase-1; Conway `TxOut` only; Byron addresses → null payment credential (would fault). | `LedgerValidator.java:64-122` |
| Consensus | Praos-only (VRF/KES/ocert/leader). No OBFT/Byron; a Byron header has no ocert → instant fail. | `HeaderValidator.java`, `PeerHeaderValidator.java:177-180` |
| Mini-protocols | **Already era-agnostic** — stream opaque era-tagged bytes; ledger/consensus filter to Conway. No change needed. | `BlockView.java`, `BlockHeader.java` |
| Epoch schedule | Already encodes the Byron-epoch / Shelley-first-slot split per network (`byronSlotsPerEpoch`, `shelleyFirstSlot`). | `EpochSchedule.java:50-63` |

---

## 2. Byron — a second node, not an increment

Upstream wires Byron in **only** through the Hard Fork Combinator as a fully
separate `(block, ledger, protocol)` triple — it shares almost no code with the
Shelley-based eras.

- **Consensus = Permissive BFT, not Praos.** Round-robin over ~7 federated
  genesis keys (`slot mod numCoreNodes`); validation = Ed25519 sig + slot
  monotonicity + issuer-is-current-genesis-delegate (a delegate→genesis bimap) +
  a bounded per-key signing quota over a sliding `k`-window. **No VRF/KES/ocert.**
  Plus a **DELEG state machine** (heavyweight certs scheduled, activated `2k`
  slots later) that must be replayed from genesis.
  (`ouroboros-consensus-cardano/.../byron`, `Protocol/PBFT.hs`,
  `Byron/Protocol.hs`.)
- **Different crypto:** extended Ed25519 (`XPub`/`XSignature` — verify is plain
  Ed25519 over the first 32B); key/address hash is a **double hash
  `Blake2b224(SHA3-256(·))`** (SHA3 is new to bean); **CRC32** in every address;
  **Base58** text; **canonical-JSON** (Galois variant) for the genesis hash.
  Three genuinely new primitives. (`cardano-crypto`, `Byron/Crypto/DSIGN.hs`,
  `Common/Address.hs`, `Common/KeyHash.hs`.)
- **Different ledger:** `TxOut = (Address, Word64)` — no multi-asset, no datum,
  no script; addresses are `[#6.24(bstr .cbor [root,attrs,type]), crc32]`;
  witnesses are bootstrap or AVVM-redeem; linear fee; its **own on-chain
  update-proposal system** (whose protocol-version bump to major 2 *triggers* the
  Byron→Shelley fork). (`eras/byron/.../UTxO/`, `Update/`.)
- **Epoch Boundary Blocks (the "Byron-hash gotcha"):** one unsigned EBB per
  epoch, sharing a slot with the next block and a block-number with its
  predecessor; hashed over **tag-prefixed bytes** (`\130\NUL` EBB / `\130\SOH`
  main). Historically bites every reimplementation (and bean's devnet memory).
  (`Byron/Ledger/Integrity.hs`, `Byron/EBBs.hs`.)
- **Byron→Shelley transition:** translate every Byron `TxOut` into a Shelley
  **bootstrap address** (byte-for-byte rewrap); seed initial Shelley nonce η₀ =
  `Blake2b256(raw shelley-genesis.json bytes)` (**not** the last Byron header —
  a common misconception); switch slot length 20s→1s; EBBs stop.
  (`shelley/.../API/ByronTranslation.hs`, `CanHardFork.hs`.)

**Magnitude (measured upstream):** production Byron ≈ **20–22k LOC Haskell**
(ledger ~13.7k + consensus ~5.2k + crypto). A *verify-only* Java follower drops
forging/wallet/HD-derivation but must still implement all decoders, PBFT, the
UTXO/UTXOW rules, the DELEG machine, the genesis loader, and the transition.
**A standalone milestone, not an increment.**

---

## 3. Shelley→Conway — mostly deltas, except TPraos

The dominant cost here is **one consensus discontinuity**, not re-implementing
the ledger (Conway upstream *is* "Babbage + governance", so a Conway-complete
node already implements the deterministic phase-1 superset).

- **TPraos ≠ Praos (the discontinuity).** Shelley/Allegra/Mary/Alonzo use
  **TPraos**; Babbage/Conway use **Praos** — selected by the era, regardless of
  `d`.
  - **Header differs structurally.** TPraos `BHBody` is **11 fields with TWO
    VRF certs** — `bheaderEta` (nonce, idx 5) + `bheaderL` (leader, idx 6);
    Praos `HeaderBody` is **10 fields with ONE** `hbVrfRes` (idx 5). The Praos
    CDDL comment is verbatim *"nonce_vrf and leader_vrf are replaced by
    vrf_result"*. A Praos decoder mis-aligns every field from idx 6 on. (`cardano-
    protocol-tpraos/.../BHeader.hs:139-162`, `ouroboros-consensus-protocol/.../
    Praos/Header.hs:86-107`.)
  - **VRF computed differently.** Praos = one `mkInputVRF`, then leader/nonce by
    hashing the single output with `"L"`/`"N"` prefixes (exactly bean's Conway
    code). TPraos = **two** VRF evals against two seeds (`seedEta=0`, `seedL=1`
    domain-separated via `mkSeed`). bean's `"L"/"N"` path **cannot** be reused for
    TPraos. Same underlying libsodium VRF (draft-03, 80B) + KES, so no new crypto.
    (`Praos/VRF.hs:64-106`, `TPraos.hs:360-364`, `BHeader.hs:403-430`.)
  - **Overlay schedule / `d` / OBFT slots.** While `d>0`, a `d`-fraction of slots
    are reserved for genesis delegates (`ActiveSlot gkey` / `NonActiveSlot`),
    validated by a genesis-delegate *identity* check, not the stake lottery.
    `d=0` ⇒ empty overlay ⇒ pure stake election — but still the 2-VRF-cert TPraos
    header. (`TPraos.hs:314-366`, `Overlay.hs:199-303`.)
  - **Mainnet timeline:** `d→0` at **epoch 257, 2021-03-31**; **TPraos→Praos at
    Vasil = Alonzo→Babbage, epoch 365, 2022-09-22**. So the overlay is non-empty
    only over epochs 208–256; TPraos-with-empty-overlay runs 257–364; Praos from
    365. ([IOHK d=0 day](https://iohk.io/en/blog/posts/2021/03/04/not-long-till-d-0-day/),
    [CF Vasil](https://www.cardanofoundation.org/blog/the-vasil-hard-fork-a-new-update-to-scale-and-optimize-the-cardano).)
- **Per-era codecs:** **Babbage ≈ free** off Conway (decode-leniency only: accept
  tx-body key 6 `update`, cert tags 5/6, no set-258 wrapper). **Alonzo** = Conway
  tx layer works (is_valid/redeemers/plutus_v1/collateral/value/optional-datum
  TxOut) **+ the TPraos header**. **Shelley/Allegra/Mary** are genuine structural
  variants: TPraos header + smaller block envelope + array-only TxOut + coin-only
  value (pre-Mary) + 3-key witness set + Shelley `ttl`. (Per-era CDDL under
  `eras/<era>/impl/cddl`.)
- **Per-era phase-1 rule deltas (small, ~80% shared via `cardano-ledger-core`):**
  min-output-value has 4 formula bodies (flat / Mary-scaled / `coinsPerUTxOWord`
  Alonzo / `coinsPerUTxOByte` Babbage=Conway); ref-script fee tier is **Conway-
  only** (pass refScriptsSize=0 for Babbage and earlier); Shelley-only TTL
  predicate; Alonzo collateral is ada-only / no return (vs Babbage=Conway);
  Plutus/datum/`is_valid` two-path update is Alonzo+. The one **net-new backward**
  chunk: Shelley **MIR + genesis-delegation certs + the genesis-quorum witness
  rule** (cert tags 5/6 that a strict Conway decoder rejects).
  (`Core.hs:386-396`, `Conway/Tx.hs`, `Alonzo/Rules/Utxo.hs:304-324`,
  `Shelley/Rules/Utxow.hs:271-327`.)
- **Genesis configs:** shelley-genesis (clock constants, f, k, KES params,
  `genDelegs` driving the overlay, initial PParams incl. `d`/`extraEntropy`,
  initialFunds), alonzo-genesis (cost models, prices, exunits — the Mary→Alonzo
  translation context), conway-genesis (gov params + PlutusV3 cost model — bean
  already has the *materialized* result of these in its snapshot).
- **Era-boundary translations:** five HFC hard forks; almost all cheap
  injective embeddings. The one expensive one is **Shelley→Allegra AVVM cleanup**
  (`returnRedeemAddrsToReserves` partitions the whole UTxO).
  (`eras/<era>/impl/.../Translation.hs`.)

**Marginal effort (Conway already done):** Babbage near-free; Alonzo ≈ "Conway
tx + TPraos header"; Allegra/Mary deceptively small (multi-asset value + native
scripts already exist); **TPraos header + overlay/`d` election is the single
largest, highest-risk line item** (a new protocol, not a delta). Upstream
per-era LOC: shelley ~15.1k, allegra ~2.6k, mary ~2.5k, alonzo ~9.3k, babbage
~5.1k, conway ~16k — but only a fraction is net-new given Conway.

---

## 4. Strategy — what genesis sync buys, and what others do

- **Trust root.** Genesis-sync trusts *only* the genesis files (+ their pinned
  hashes); everything after is self-derived. Snapshot-bootstrap additionally
  trusts the snapshot producer (for Mithril: the aggregator + genesis verification
  key). It defends against the **long-range / weak-subjectivity** attack — a fresh
  PoS node cannot otherwise distinguish the real history from a plausible
  adversarial one. **Ouroboros Genesis** (GDD) makes from-genesis trustless:
  *"one honest peer suffices … to disconnect from every peer advertising an
  alternative chain"* — but **today's sync still talks only to trusted bootstrap
  peers**; Genesis-without-trust is being rolled out, not yet universal.
  ([GDD design](https://ouroboros-consensus.cardano.intersectmbo.org/docs/references/miscellaneous/genesis_design/),
  [Genesis paper IACR 2018/378](https://eprint.iacr.org/2018/378),
  [IOG full-P2P](https://iohk.io/en/blog/posts/2024/03/14/approaching-full-p2p-node-operations/).)
- **Mithril** = stake-based threshold BLS multi-signature certifying snapshots;
  trust = honest-majority of *signing stake*. Key nuances (from IOG advisories):
  the multi-sig covers the **immutable block files**, **not** the ledger-state
  ("ancillary") files — those are protected by a *separate IOG Ed25519 key* (May
  2025 patch, `ANCILLARY_VERIFICATION_KEY`); and operationally there is today a
  **single IOG aggregator** assumed honest. IOG's own advisory states a tampered
  snapshot could enable *"long-range attacks that might not be corrected by honest
  nodes, even if they sync from genesis."* So Mithril is a **performance**
  substitute for genesis sync, **security-equivalent only under an honest
  aggregator + client-side certificate verification.**
  ([STM paper IACR 2021/916](https://eprint.iacr.org/2021/916.pdf),
  [advisory GHSA-qv97-5qr8-2266](https://github.com/input-output-hk/mithril/security/advisories/GHSA-qv97-5qr8-2266),
  [GHSA-724h-fpm5-4qvr](https://github.com/input-output-hk/mithril/security/advisories/GHSA-724h-fpm5-4qvr).)
- **How others bootstrap:**

  | Node | Default | Genesis-sync | Byron / pre-Conway |
  |---|---|---|---|
  | cardano-node (Haskell) | genesis (>24h mainnet); Mithril <30min | yes | **all eras incl. Byron** |
  | **Amaru** (Rust, PRAGMA) | **snapshot only** — *"not capable of validating the historical chain"* | **no** | **no Byron** (the precedent for bean) |
  | Dingo/gouroboros (Go) | either (built-in Mithril) | yes ("days") | **yes, incl. Byron OBFT**; testnet-only |
  | cardano-db-sync | follows a node; *omits* crypto validation | indexes from Byron | indexes all eras |

  ([developers.cardano.org](https://developers.cardano.org/docs/get-started/infrastructure/node/running-cardano/),
  [pragma.builders/amaru](https://pragma.builders/projects/amaru/),
  [dingo](https://github.com/blinklabs-io/dingo),
  [gouroboros](https://github.com/blinklabs-io/gouroboros),
  [db-sync validation.md](https://github.com/IntersectMBO/cardano-db-sync/blob/master/doc/validation.md).)
- **Practicalities (mainnet):** full genesis sync **>24h**; Mithril **<30min**;
  chain `db/` ~215 GB (req. 300/350 GB); ~13.5M blocks; Byron = epochs 0–207,
  ending slot 4,492,800 (Shelley fork 2020-07-29). cardano-node is **archival by
  default — keeps all block bodies**; ledger snapshots are an optimization to
  avoid replay-on-restart, not a substitute for retaining blocks.

---

## 5. Indexer / "all history" — the user's question, answered

- **Raw block/tx history is never unrecoverable.** Every block from slot 0 is
  served on demand by peers and distributed by Mithril (incremental, by
  immutable-file range). Snapshot-bootstrapping loses *no* data.
- **A full indexer needs all-era *decode*, not genesis *validation*.** db-sync
  *"can omit validation of the cryptographic signatures"*; the CF Java
  **Yaci-Store / Ledger-Sync** (closest to bean's stack) follows the same
  consume-decode-derive pattern. So "full history index" ⇒ build **all-era
  decoders** (Byron…Conway) — a *subset* of the genesis-sync surface — and feed
  them to `bean-index` (ADR-0011), **without** PBFT/TPraos consensus validation.
- **What genuinely needs forward replay** (cannot be reconstructed trustlessly
  from a recent snapshot alone): point-in-time historical **UTxO set**, **per-
  epoch stake distribution**, **rewards**, **historical protocol parameters** —
  i.e. *derived* state. The blocks to recompute them remain available, but the
  recomputation needs all-era decode + the relevant ledger arithmetic.

So: **full validated history from genesis** ⇒ full genesis sync (Byron + TPraos
+ all eras). **Full queryable history index** ⇒ all-era decoders only (much
smaller; no consensus validation). These are different asks and should not be
conflated.

---

## Corrections (preserved for honesty)

- η₀ is **`Blake2b256(shelley-genesis.json bytes)`**, *not* derived from the last
  Byron header hash (pass-2/3 corrected an initial hypothesis).
- The GDD rule is parameterized by `Kcp`/`Sgen` and the Honest Availability
  Assumption — **not** a literal "2161-block window" (pass-4 corrected a search
  summary; do not cite 2161).
- "4–6× faster Mithril" is a 2023 IOG-blog figure not independently re-confirmed;
  the robust headline is the verbatim ">24h vs <30min".
- Byron-vs-Shelley *replay-time split* is architectural inference, not a measured
  benchmark; ~215 GB / ~13.5M blocks are point-in-time figures that rise.

---

## Bottom line for the decision

bean's no-Byron design (ADR-0004) and mainnet genesis-sync are **mutually
exclusive**. The live questions are therefore:
1. **Harden the snapshot trust** — in-node Mithril certificate-chain + ancillary-
   key verification (bean already has BLS12-381 via blst). Closes most of the
   gap ADR-0004 accepted, cheaply, without genesis sync.
2. **All-era decoders for `bean-index`** (ADR-0011) — if/when full *history*
   (not full *validation*) is a goal. A bounded, validation-free subset.
3. **Full genesis sync** — only if bean wants to be a maximally-trustless
   reference verifier; costs the Byron node + TPraos + intermediate eras.

See [ADR-0013](../../decisions/0013-genesis-sync-and-bootstrap-trust.md).
