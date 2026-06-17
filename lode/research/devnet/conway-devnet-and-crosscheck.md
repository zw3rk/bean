---
type: Research
title: "Conway devnet & the M3 interop cross-check"
---

# Conway devnet & the M3 interop cross-check

The M3 acceptance gate (CLAUDE.md milestones): a **stock cardano-node accepts a
block cardano-bean forged**, on a private Conway devnet. This is the byte-exact
interop proof for everything in [../consensus/header-and-forge.md](../consensus/header-and-forge.md)
— KES signature, vrf_cert, body hash, header_body layout, leader threshold.

## The devnet (done)

`scripts/devnet/setup.sh` + `run.sh` stand up a one-pool Conway devnet from
prebuilt native binaries; recipe + gotchas in the `cardano-node-devnet-recipe`
memory. Pure Praos (`decentralisationParam=0`), Conway from epoch 0, magic 42,
1s slots, `activeSlotsCoeff=0.1`. **Verified:** the stock node forges Conway
blocks via Praos and extends its chain. "pool1" (`devnet/data/pools-keys/pool1/`)
is the block producer; **cardano-bean reuses pool1's cold/VRF/KES/opcert** to
forge a block the stock node must accept.

## The three phases

- **Phase 1 — devnet produces blocks (DONE).** Validates genesis + config + the
  whole toolchain; gives us a real Conway chain and real headers/blocks to test
  against.
- **Phase 2 — cardano-bean *consumes* the devnet (consumption cross-check).**
  cardano-bean connects to the devnet node as an N2N initiator (handshake →
  ChainSync → BlockFetch — the M1 client path) and runs each real Conway block
  through our decoder + `HeaderValidator`. Proves our *decode + validate* matches
  real node output byte-for-byte. Lower risk; exercises the era-wrapper/CBOR/
  KES-VRF-verify path against authoritative bytes. The devnet's epoch context
  (nonce, σ, f) comes from querying the node (`cardano-cli query protocol-state`
  / `ledger-state`) or recomputing from genesis.
- **Phase 3 — the stock node *accepts* cardano-bean's forged block (the gate).**
  cardano-bean forges with pool1's keys, extending the devnet chain, and the
  stock node validates + adopts it. Two wirings:
  1. cardano-bean as **responder/relay** (its `RelayServer` serving ChainSync +
     BlockFetch), with the stock node configured to peer with it and sync — the
     stock node pulls our block, validates, and `AddedToCurrentChain`.
  2. cardano-bean connects to the stock node and diffuses (harder; needs the
     submit/relay direction).
  Wiring (1) reuses what we have (`ForgeDiffuseTest` already does this between two
  cardano-bean instances). **Acceptance is observed** in the stock node's log:
  `ChainDB.AddBlockEvent.AddedToCurrentChain` with *our* block's hash (not a
  `Rejected`/`InvalidBlock`).

## Bindings cardano-bean must take from the devnet (Phase 3)

Forging a block the stock node accepts means matching the devnet's parameters
exactly — the forge is correct in isolation (tests), but interop pins these:

- **systemStart + slotLength** (shelley genesis) → `SlotClock`; forge at a slot
  we currently lead.
- **epoch nonce η** — at epoch 0 the initial nonce derives from the shelley
  genesis hash; cardano-bean's `vrfInput(slot, η)` and leader value must use the
  same η the node uses. *Nail this first — a wrong nonce ⇒ a wrong VRF ⇒ reject.*
- **f = activeSlotsCoeff, σ = pool1 relative stake** (from the genesis stake
  distribution) → the leader threshold.
- **slotsPerKESPeriod = 129600** → opcert window / KES evolution period.
- **prev_hash** — extend the node's current tip (or genesis for block 1); the
  body hash + header_body layout must be byte-exact (the produce side).

## Dependencies on items 1 & 2

Phase 3 needs the **real-time forge runner** (item 2: `ForgeService` + the live
epoch context above) so cardano-bean forges at the right wall-clock slot. Empty
blocks suffice for the first acceptance (a valid empty Conway block is valid);
**mempool-fed bodies** (item 1) then prove the body/witness/aux byte-exactness
with real transactions submitted to the devnet.

## Result — gate PASSED (2026-06-08)

Wiring (1): `make forge-serve` runs `ForgeServeMain` (a `RelayServer` over the
forged chain + `ForgeLoop` forging each led wall-clock slot with pool1's
cold/VRF/KES/opcert). A stock `cardano-node` peers as a relay and **adopts our
blocks byte-for-byte** — its `ChainDB.AddBlockEvent.AddedToCurrentChain` tips
equal our forged hashes exactly (e.g. `b3190c68…`@7207, `674ea632…`@7224,
`6b9c568e…`@7228). That validates handshake (v14), ChainSync, the header crypto
(KES 448B, VRF draft-03, opcert, leader threshold), prev-hash linkage, the block
envelope, and body-hash — end to end against the real ledger.

Three byte-format corrections were needed once a *real* node (not our own
loopback) drove the exchange — each a place our encode was self-consistent but
diverged from the wire:

1. **ChainSync `MsgFindIntersect` points are an indefinite-length array**
   (`0x9f … 0xff`) on the wire from cardano-node, not the definite form we emit.
   `ChainSync.decodeRequest` must accept both (RFC 8949 §3.4); reading the points
   with a definite loop left the array + break unconsumed and misaligned the next
   message. Fixed + regression `Regression_chainsync_indefinite_find_intersect`.
2. **Block identity hash = `Blake2b256(full header CBOR)`** — the whole
   `[header_body, kes_signature]`, per `Praos/Header.hs`
   (`headerHash = extractHash . hashAnnotated`) and our `BlockHeader.headerHash`.
   Hashing only `header_body` (what `ForgeLoop` did) kept our own chain consistent
   but tripped the peer's `UnexpectedPrevHash` linkage check.
3. **Block wire envelope = the `cardanoBlock` union arm `[7, conway_block]`**
   (`BlockView.CONWAY_BLOCK`, era block inline), not the bare 5-element
   `conway_block`. Serving the raw block made the node's CardanoBlock decoder fail
   `Size mismatch … Expected 2, but found 5`. (Contrast the header: ns8 arm 6,
   tag-24-wrapped — see [../consensus/header-and-forge.md](../consensus/header-and-forge.md).)

A clean methodology note: when interop fails, capture the *exact* bytes off the
wire (a temporary mux SDU/payload hex dump) and decode them by hand — all three
bugs were invisible in loopback (encode and decode shared the same wrong
assumption) and obvious from six bytes on the wire (`82049f8080ff`).

## Non-empty blocks adopted (2026-06-08)

The gate above used empty blocks; the produce side then proved *real
transactions*. `ForgeServeMain` takes an optional `[tx-file]` (one standalone tx
CBOR, hex, per line); `ForgeService` consults a tx supplier each tick and the
runner drains it once forged, so only the first led block carries the txs.

Built a signed Conway tx with cardano-cli spending utxo1's genesis UTxO
(self-send minus a 200000-lovelace fee, far-future TTL), fed its CBOR to
forge-serve, and a stock relay node **adopted the non-empty block byte-for-byte**:
`forged block 0 … (1 tx) … 370d7e79…` equals its `AddedToCurrentChain` tip. The
node also **applied** the tx — querying its UTxO shows utxo1's genesis input
`463738d7…#0` spent and replaced by `3831dfbd…#0` = 4499999999800000 (the 200000
fee consumed). So the body / witness / auxiliary segments are byte-exact under a
real transaction, not only empty blocks. Reproduce via `make forge-serve
TX_FILE=…` (recipe in USAGE.md).
