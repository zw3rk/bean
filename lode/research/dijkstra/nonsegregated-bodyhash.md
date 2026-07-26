---
type: Research
title: "Dijkstra non-segregated block_body_hash — the definite-vs-indefinite tx-array split (cross-impl)"
---

# Dijkstra non-segregated `block_body_hash`: the definite-vs-indefinite transactions-array split

> **The one byte.** For a CIP-176 **non-segregated** Dijkstra ranking block, two CBOR framings of the
> body's `transactions` array hash differently, and the network is currently split across them:
>
> - **DEFINITE** — `transactions` as a definite-length array (`0x99 <count:uint16>`, 3 framing
>   bytes). Block 67555 (330 txs) → **66007**-byte body → `18246303…c47` — the value that block's
>   **header commits**, and the framing the **progressing chain** (top 67776, built on 67555) accepts.
> - **INDEFINITE** — `transactions` as an indefinite-length array (`0x9f … 0xff`, 2 framing bytes).
>   Block 67555 → **66006**-byte body → `510373…f5` — the framing the body **circulates on the wire**
>   with, and the value a verifier that hashes the received bytes verbatim computes.
>
> The difference is exactly **one byte** (`0x99 01 4a` = 3 vs `0x9f`+`0xff` = 2) for any `>23`-tx
> block. **This convention is NOT settled** — it is an active cross-implementation discrepancy that
> cardano-ledger / ouroboros-consensus / cardano-node are reportedly being patched for. bean does not
> assert which side is "spec-correct"; it makes the framing a one-line switch and defaults to the
> convention the live chain accepts today.

## The concrete evidence — blocks 67555 and 67557

Block 67555 captured live from a magic-164 peer (`52.58.138.208:3001`) via BlockFetch
(`gradle :node-ops-tools:blockCapture`; fixture `network-protocols/src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor`):

| block | txs | declared header `block_body_hash` | declared `body_size` | on-wire body len | wire (indefinite) hash |
|---|---|---|---|---|---|
| 67555 (slot 1657673) | 330 | `18246303…c47` | 66007 | 66006 | `510373…f5` |
| 67557 | 389 | `4a4b4b69…` | 77807 | 77806 | `5ddd3f01…` |

(67557 per operator forensics.) Both counts are `> 23`, so both take the 2-byte `0x99` definite
count form when definite. Re-serialising the body with a **definite** `transactions` array reproduces
the committed header hash **exactly** for both blocks.

### The body layout and the exact diverging byte

On-wire `block_body` (66006 bytes, block 67555):

```
84            ; array(4)  block_body
   f6         ; nil       invalid_transactions
   9f         ; array(*)  transactions : INDEFINITE-length  ← 1 byte
      83 …    ; transaction[0] = [tx_body, tx_witness_set, aux/nil]
      …       ; 330 transactions, verbatim
   ff         ; break     close the indefinite transactions array  ← 1 byte
   f6         ; nil       leios_certificate
   f6         ; nil       peras_certificate
```

The **committed** (definite) preimage (66007 bytes) is byte-identical except the `transactions`
header: `84 f6  99 01 4a  <330 txs verbatim>  f6 f6` (`0x99 0x014a` = definite array(330), 3 bytes).
Everything else — the outer `0x84`, the three `0xf6` nils, every transaction's bytes — is identical.

### The three candidate hashes (block 67555)

| construction | len | Blake2b-256 | note |
|---|---|---|---|
| **definite tx-array** | 66007 | `18246303…c47` | **= the committed header** |
| verbatim wire (indefinite) | 66006 | `510373…f5` | what verbatim hashing computes |
| merkle-of-1-segment | — | `c1c015…20` | the Conway/segregated rule (wrong shape) |

## What the current Haskell reference does (evidence, not a verdict)

The `leios-prototype` cardano-ledger (authoritative-but-in-flux) is unambiguous in its *current* form:

- `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs`:
  `hashBlockBody (MkDijkstraBlockBody m) = extractHash $ getMemoBytesHash m` — the body hash is over
  the **MemoBytes**, i.e. the **verbatim** decoded/serialised bytes (`MemoBytes/Internal.hs`:
  `withSlice decCBOR` captures the original byte slice; the hash is `makeHashWithExplicitProxys … bs`
  over those bytes). No re-framing on hash.
- The body's `encCBOR` uses `encCBOR txs` for the `StrictSeq` of transactions
  (`Binary/Encoding/EncCBOR.hs`: `EncCBOR (StrictSeq a) → encodeStrictSeq encCBOR`), which is
  `encodeSeq` → `variableListLenEncoding` (`Binary/Encoding/Encoder.hs:457`, `lengthThreshold = 23`):
  **definite for ≤ 23 elements, indefinite (`0x9f … 0xff`) for > 23.**

So a **reference forge** of a 330-tx body produces an **indefinite** body and commits
`hashBlockBody` = `Blake2b256(indefinite bytes)` = `510373` — NOT `18246303`. Yet block 67555's
header commits `18246303` (the definite form) and the chain progressed on it. That is the
cross-implementation disagreement: **the committed header uses definite framing; the current Haskell
`encodeSeq`/verbatim-MemoBytes rule uses indefinite for `>23` txs.** Which convention "wins" is being
resolved upstream; this document is the byte-level basis for that coordination. **bean does not claim
either side is definitively right.**

### How bean's own block ended up self-inconsistent

The **decode→re-serialize round-trip** is where a correctly-produced block gets corrupted: a block
whose `transactions` were encoded **definite** (matching the committed header) is decoded fine, but a
re-serializer using `encodeSeq` re-emits them **indefinite** (for `>23` txs) — 1 byte shorter — while
keeping the definite header. The re-served body then no longer hashes to the header, so a
verbatim-hashing verifier rejects it. This is why bean (which received the **indefinite** re-served
body of a **definite**-committed block) stranded, and why the operator observed indefinite bodies in
circulation for definite-headed blocks.

bean's own **forge** is self-consistent DEFINITE: `ForgeLoop` computes
`bodyHash = Blake2b256(NonSegregatedBlockBody.assemble(...))` (definite `writeArrayHeader`) and
splices those same definite bytes onto the wire; git history confirms `assemble` never emitted
indefinite. bean's **store** preserves the received body bytes verbatim
(`BlockView.unwrapFetchedBlock` strips only the tag-24 wrapper). So the indefinite corruption enters
bean from upstream (a re-serializing peer), not from bean's forge or store.

## What bean does — one switch, both call-sites, default DEFINITE

bean routes **produce, verify, and serve** through ONE serializer,
`network-protocols/.../blockfetch/DijkstraNonSegregatedBody`, whose `Framing FRAMING` is the single
switch:

- `Framing.DEFINITE` (**default**) — always definite. Current-network-empirical: matches the
  committed headers and the progressing chain, so a bean producer following that chain adopts block
  67555 and rejoins.
- `Framing.ENCODE_SEQ` — cardano-ledger's rule (definite ≤ 23, indefinite > 23). Provided so a
  one-line change (`FRAMING = …`, re-baseline goldens) aligns bean if the coordinated patch pins that
  convention.

Two behaviours, both routed through `FRAMING`:

1. **verify-canonicalize (the unstick)** — `BlockView.computedBodyHash()` →
   `DijkstraNonSegregatedBody.bodyHash(wireBody)` = `Blake2b256(canonicalize(wireBody))`: it re-frames
   the wire `transactions` array to `FRAMING` before hashing, so bean **accepts** the
   indefinite-served block 67555 (canonicalises → definite → `18246303` = header). This is a
   deliberate, documented tolerance of the corrupted wire bodies the network serves today — **not a
   silent canonicalisation**. (Arguably the correct block-body-hash semantics is "hash the canonical
   encoding, not the wire bytes"; that is exactly the point under upstream discussion.)
2. **serve-egress emit-definite (stop propagating corruption)** —
   `BlockView.canonicalBareBlock(bareBlock)`, applied on the `BlockFetchServer` egress, re-frames a
   forwarded non-segregated body to `FRAMING` (identity/header unchanged). bean thus stops forwarding
   an indefinite-corrupted body downstream; a no-op for Conway, segregated Dijkstra, and
   already-canonical bodies (bean's own forges, ≤23-tx bodies).

Produce (`consensus/.../NonSegregatedBlockBody.assemble` → `serialize`) uses the same `FRAMING`. So
produce, verify, and serve **cannot diverge**.

### Verify-tolerance decision — explicit

Hashing the **raw received bytes** is the strict/reference-today behaviour, but on a network serving
indefinite-corrupted bodies for definite-committed headers it makes bean reject forever. bean
therefore **canonicalises before hashing** by default, which is REQUIRED to rejoin the two-node
(bean + Haskell) live chain. When the cross-impl convention is pinned, revisit: if it lands on
verbatim/indefinite, flip `FRAMING` to `ENCODE_SEQ` (which changes what bean **forges** — a
hard-fork-grade change, gated on the freeze, never silent).

## Other places bean re-encodes a block/tx (audited)

- **Store path** (`NodeFollower`, `MultiPeerFollower`, `N2nFollowEngine`, `RelayBlockPushServer`, …):
  stores `BlockView.unwrapFetchedBlock(view.raw())` **verbatim** — no body re-encode, so it neither
  corrupts nor heals. The serve-egress canonicalisation (above) is where bean emits the definite form;
  the **relay** and **N2C LocalChainSync** egresses are NOT yet routed through
  `BlockView.canonicalBareBlock` — a follow-up if bean must also heal on those surfaces.
- **Forge** (`ForgeLoop`): definite, self-consistent (above).
- **tx diffusion** (`TxSubmission2`) legitimately uses indefinite lists at the *protocol* layer — a
  different concern from the block-body hash preimage; unaffected.

## Tests / provenance

- Real-block regression (`Regression_dijkstra_nonseg_bodyhash_definite_txarray`, network-protocols):
  block 67555 header commits `18246303`/66007; `computedBodyHash()` reproduces it (verify unstick);
  `FetchedBlockVerifier.verify` accepts it; `canonicalBareBlock` re-frames the served body to match
  the header; verbatim wire hash is `510373` (documents both conventions); Conway + segregated
  serve-egress are byte-identical no-ops.
- Codec unit tests (`DijkstraNonSegregatedBodyTest`): the `FRAMING` switch logic (definite always;
  encodeSeq threshold 23); produce↔verify agreement for any wire framing; the +1-byte delta;
  byte-identical round-trip of a default-framed body (guards the decode→re-serialize corruption);
  indefinite→default re-framing; empty body; present cert/invalid-set fields; fail-closed on a
  non-4-field body.
- Segregated + Conway guards (unchanged path): `BlockViewDijkstraTest` (rb-81117, 6-segment → merkle)
  and `Regression_184c_leios_body_hash_nonsegregated` (Conway merkle + empty non-seg body) still pass.
- Fixture capture: `gradle :node-ops-tools:blockCapture -PcaptureArgs="--peer 52.58.138.208:3001 --magic 164 --slot 1657673 --out network-protocols/src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor"`.
