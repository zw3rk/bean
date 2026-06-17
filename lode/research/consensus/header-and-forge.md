---
type: Research
title: "Praos header: forge & validation (M3.5)"
---

# Praos header: forge & validation (M3.5)

How cardano-bean produces and checks Conway block headers. Reference trail:
`ouroboros-consensus/.../Protocol/Praos/{Header,VRF,Common}.hs`, cardano-ledger
`checkLeaderNatValue` / `taylorExpCmp`, and the Conway CDDL.
See [../crypto/vrf-kes.md](../crypto/vrf-kes.md) for the primitives,
[../crypto/praos-nonce.md](../crypto/praos-nonce.md) for the nonces, and
[../storage/chaindb-and-relay.md](../storage/chaindb-and-relay.md) for where
blocks land and how they diffuse.

Code: `ledger-conway/BlockForge.java` (produce), `HeaderValidator.java` (verify),
`LeaderElection.java` (the threshold math), `node-app/.../forge/ForgeLoop.java`
(the slot-driven driver). The Praos pieces live in ledger-conway pragmatically;
a `consensus` module is their eventual home.

## Header layout (Conway)

- `header = [header_body, kes_signature]`; `kes_signature` is the 448-byte
  `Sum6KES` signature.
- `header_body` is a **10-field** array:
  `[block_number, slot, prev_hash/null, issuer_vkey(32, the cold vkey),
  vrf_vkey(32), vrf_cert=[output(64), proof(80, draft-03)], block_body_size,
  block_body_hash(32), operational_cert=[hot_vkey(32), seq_no, kes_period,
  sigma(64 cold sig)], [protocol_version=(major, minor)]]`.
- **The KES key signs the CBOR bytes of the `header_body` array** (not a raw
  concat) — `Praos/Header.hs`. So produce and verify both treat the encoded
  `header_body` as the signed message.
- Block: `[header, transaction_bodies, transaction_witness_sets,
  auxiliary_data_set, invalid_transactions]` (5 elements). `block_body_hash`
  (`hashAlonzoTxSeq`) = `Blake2b256( Blake2b256(tx_bodies) ‖ Blake2b256(tx_wits)
  ‖ Blake2b256(aux) ‖ Blake2b256(invalid) )`, each segment's CBOR hashed.
- For ChainSync the header is wrapped in the era arm `[6, #6.24(bstr .cbor
  header)]` (ns8 / Conway); for BlockFetch the block is the `cardanoBlock` union
  arm `[7, conway_block]` (era block **inline**, arm **7** — *not* the header's
  6), which BlockFetch then wraps in tag-24. The block's identity hash — the
  ChainDB key and a peer's `prev_hash` target — is `Blake2b256` of the **full
  header CBOR** `[header_body, kes_signature]` (`Praos/Header.hs`
  `headerHash = extractHash . hashAnnotated`), **not** of `header_body` alone.
  (Both confirmed by the M3.5 gate — see
  [../devnet/conway-devnet-and-crosscheck.md](../devnet/conway-devnet-and-crosscheck.md).)

## Produce — `BlockForge` + `ForgeLoop`

`BlockForge` is the per-block mechanism:
1. `evaluateVrf(slot, epochNonce, vrfSk)` → `VrfCert(output64, proof80)` (draft-03)
   over `input = Blake2b256(word64BE(slot) ‖ epochNonce)` (deterministic).
2. `isLeader(cert, σ, f)` — leader value vs threshold (below).
3. `headerBody(…)` encodes the 10 fields; `forgeHeader(headerBody, kesKey,
   period)` KES-signs it at the key's current period; `assembleBlock(…)` splices
   the body segments verbatim.

`ForgeLoop` is the slot-driven driver around it: per slot it tests leadership and,
when the pool leads, forges a block **chained onto the current ChainDB tip**
(next `block_number`, `prev_hash` = parent's full-header `Blake2b256`, null at
genesis) and appends it — so the pool *grows* the chain, and the relay diffuses
what lands in the ChainDB. The KES key is **forward-secure**: the loop evolves it
forward as slots cross KES-period boundaries (`Sum6Kes.update`) and refuses any
period outside the opcert's `[0, 64)` window or already spent.

`BlockForge.body(List<RawTx>)` assembles a body's four parallel segments
byte-exactly: `transaction_bodies`/`transaction_witness_sets` (ordered arrays),
`auxiliary_data_set` (a map keyed by ascending tx index — canonical — for the
txs that carry aux) and `invalid_transactions` (the phase-2-invalid indices).
`RawTx` holds each tx's raw CBOR parts, spliced verbatim. `ForgeLoop` currently
passes `List.of()` (the empty body) through this same path; feeding it the
mempool is just supplying the list — capturing raw tx bytes into the mempool and
a live tx source (TxSubmission2) are the remaining wiring.

The wall-clock layer sits above this: `SlotClock` maps time to slots
(`slot = ⌊(t − systemStart) / slotLength⌋`; 1-second slots, one linear segment
since we skip Byron), and `ForgeService.tick` forges the current slot **at most
once** — a non-led slot is consumed, never retried, and slots only advance. The
per-epoch context (nonce, σ, f) is passed in per tick, leaving epoch-transition
tracking to the caller; a real-time runner is then `tick` + sleep to the next
slot's start. Both read time through an injected `java.time.Clock`, so forging is
deterministic under test.

## Verify — `HeaderValidator`

`verify(header, epochNonce, σ, f, slotsPerKesPeriod)` decodes
`[header_body, kes_signature]` and the 10 fields, then runs the chain of trust a
node applies to a peer's header (any failed step ⇒ reject):
1. **operational cert** — the issuer's cold key signed the opcert (over
   `hot_kes_vkey ‖ word64BE(seq) ‖ word64BE(kes_period)`), and the block's KES
   period `slot / slotsPerKesPeriod` is within the cert's evolution window.
2. **KES signature** over the `header_body`, at period
   `blockKesPeriod − ocert.kesPeriod` (must match the forge's signing period).
3. **VRF cert** — `SodiumVrf.verify(vrf_vkey, vrfInput(slot, nonce), proof)`
   succeeds and its 64-byte output equals the carried `vrf_cert.output`.
4. **leadership** — the leader value clears the stake threshold.

This is the header's internal cryptographic + leadership consistency. The
external bindings (the issuer is a registered pool; its registered VRF key equals
the header's) are a ledger-state lookup to layer on top.

## Leadership threshold — `LeaderElection`

A pool of relative stake `σ` leads a slot iff
`leaderValue / 2^256 < 1 − (1 − f)^σ`, where
`leaderValue = bytesToNatural(Blake2b256("L"(0x4C) ‖ vrfOutput))` and `f` is the
active-slot coefficient. We decide the irrational threshold exactly as the ledger
does (`checkLeaderNatValue`): compare `certNatMax/(certNatMax − leaderValue)`
against `e^x` with `x = −σ·ln(1 − f)`, via a Taylor expansion of `e^x` with an
error-bound early exit (`taylorExpCmp 3`). High-precision `BigDecimal`
(`MathContext(50)`); byte-exact agreement with the ledger's fixed-point is part
of the M3.5 devnet cross-check.

⚠️ **Guard order (fixed bug):** since `p = 1 − (1 − f)^σ`, a zero-stake pool
(`σ = 0`) has `p = 0` and never leads — **even at `f = 1`**, where `0^0 = 1`.
The `σ ≤ 0 → false` guard must therefore precede the `f ≥ 1 → true` shortcut.
The original order returned `true` for `(σ = 0, f = 1)`; reordering fixed it.
Regression: `LeaderElectionTest.boundaryCoefficients` (the `σ=0, f=1` corner).

## Status & the devnet cross-check

Produce and verify are mutually consistent and tested end-to-end: a forged header
passes `HeaderValidator`; a forged block round-trips the relay (`ForgeDiffuseTest`);
the forge loop grows a multi-block chain across KES periods (`ForgeLoopTest`).
The **external** acceptance — a stock `cardano-node` accepting our forged block on
a private Conway devnet — is byte-exact interop and cannot be run in the
autonomous loop; it is the remaining M3.5 gate, blocked only on infrastructure.
