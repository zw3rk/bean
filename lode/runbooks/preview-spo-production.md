# Runbook — block production on Preview (beyond the devnet)

The M3.5 gate proved cardano-bean forges Conway blocks a **stock cardano-node adopts
byte-for-byte** on a private devnet, and the consume side (ChainSync/BlockFetch +
TxSubmission2) interoperates with a stock node. Taking that to the **public Preview
testnet** is not more *code* — the forge is network-agnostic — it is **stake, epoch
timing, and winning a slot**, which are externally gated and span days. This runbook
records the path and what blocks it.

## What already works (network-agnostic, proven)

- **Forge**: KES (Sum6, 448 B) / VRF (draft-03) / opcert / leader election /
  header_body / block body — byte-exact, adopted by a stock node (the devnet gate).
- **Follow Preview**: `make run NETWORK=preview` connects to
  `preview-node.play.dev.cardano.org:3001` (magic 2), negotiates the handshake,
  ChainSyncs, and persists real Preview Conway blocks (M1). **Verified live
  (2026-06-08):** handshake **v14**, followed to Preview's tip
  (blockNo 4359719 @ slot 114228652), persisted real Preview blocks — so the byte
  format works on the public network, not just the devnet.
- **Real-time runner**: `ForgeService` forges at the right wall-clock slot given the
  live epoch context (nonce η, σ, f). On the devnet it forged + a node adopted.

## What Preview production additionally requires (externally gated)

1. **Faucet ADA.** Get Preview test ada (https://docs.cardano.org/cardano-testnets/tools/faucet)
   for the pool deposit (~500 ada), pledge, and fees. *External; rate-limited.*
2. **Pool keys + opcert.** Cold/VRF/KES keys + an operational certificate — exactly
   the cardano-cli files `PoolKeys.loadFrom` already reads (the devnet uses the same).
3. **Register the pool + delegate stake.** Submit a stake-pool registration
   certificate (pledge, cost, margin, VRF key hash, reward account) and delegate
   stake to it. *On-chain; needs the faucet ada.*
4. **Stake activation delay.** A pool's stake is only *active* two epochs after
   registration (snapshot → mark → set). Preview epoch ≈ 1 day, so **σ = 0 for
   ~2 days** after registration — and σ = 0 never leads (`p = 1−(1−f)^σ`,
   [../consensus/header-and-forge.md](../consensus/header-and-forge.md)).
5. **Live epoch context.** Feed `ForgeService` the Preview chain's **η** (from the
   header state / `cardano-cli query protocol-state`), the pool's **active σ**
   (`cardano-cli query stake-snapshot`), and Preview's **f** (`activeSlotsCoeff`,
   shelley genesis = 0.05). The Praos nonces live in the snapshot's headerState —
   see [../crypto/praos-nonce.md](../crypto/praos-nonce.md).
6. **Win a slot.** With a small delegated σ, leadership is rare and stochastic; it
   may take many epochs. More delegated stake ⇒ more slots led.
7. **Forge + diffuse.** On a led slot, forge (proven) and serve via the relay
   (`forge-serve`, proven) or diffuse via TxSubmission2/BlockFetch; a stock Preview
   peer validates and adopts it — the same byte-exact interop the devnet gate showed.

## Why this is not a single-session task

Steps 1, 3, 4, 6 are external and time-bound: faucet rate limits, on-chain
registration, a ~2-day stake-activation delay, then a stochastic wait to lead a slot.
The cardano-bean side is ready (forge + runner + follow); the gating is the Preview
chain's economics and timing, not our code. **Recommended:** register a small Preview
pool, wire `ForgeService` to the live Preview η/σ/f once stake is active, and let the
real-time runner forge when it leads — verifying adoption in a stock Preview node's
`AddedToCurrentChain` log, exactly as on the devnet.
