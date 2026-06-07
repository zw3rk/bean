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
