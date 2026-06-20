# First Preview Block — Evidence

> **All data here is public on-chain / public-key material** (pool IDs, tx hashes, block
> hashes, addresses, commit hashes). No private keys, mnemonics, or secrets appear.
> Source of chain truth: **koios** (`https://preview.koios.rest`), the public Cardano
> Preview API. Cross-checked: `unix_time = abs_slot + 1666656000` (1 Preview slot = 1 s),
> verified exact for every block below.

---

## TL;DR — the "we actually did it" moment

**cardano-bean's first block adopted by the Cardano Preview network was forged by pool
`BEAN2` and is block height `4393074`, slot `115095930`, on 2026-06-18 03:05:30 UTC.**

```
Was a block produced on preview?   YES — adopted onto the canonical chain (koios-confirmed)
Network:                            Preview (testnet-magic = 2)
Pool (issuer):                      BEAN2  pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g
Block number (height):             4393074
Absolute slot:                     115095930
Epoch / epoch-slot:                1332 / 11130
Block hash:                        8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918
Block time (UTC):                  2026-06-18 03:05:30 UTC   (unix 1781751930)
Software:                          cardano-bean (Java 25) — a build carrying the ADR-0017
                                   unified N2N diffusion layer (landed 2026-06-17)
Confidence:                        HIGH — koios pool_blocks attributes this canonical-chain
                                   block to BEAN2's pool id
```

There is a **plot twist** the talk should keep (it's the honest, funnier version): bean's
**first *forged* block was orphaned** two days earlier — it forged a valid block the network
*would* have accepted, then never told anyone. See §3.

---

## 1. The headline facts (the first ADOPTED block)

| Field | Value | Evidence |
|---|---|---|
| Produced on Preview? | **yes — on the canonical chain** | koios `pool_blocks` |
| Network | Preview, magic `2` | `lode/runbooks/preview-spo-production.md:108` |
| Issuer pool (bech32) | `pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g` (ticker BEAN2) | `lode/runbooks/preview-pool-registry.md:93` |
| Block number | **4393074** | koios `pool_blocks` |
| Absolute slot | **115095930** | koios `pool_blocks` |
| Epoch / epoch-slot | 1332 / 11130 | koios `pool_blocks` |
| Block hash | `8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918` | koios `pool_blocks` |
| Block time | **2026-06-18 03:05:30 UTC** (unix 1781751930) | koios + slot↔time check |
| Tx count / body size | UNKNOWN (not queried; likely an empty/near-empty block) | — |
| Explorer link | `https://preview.cexplorer.io/block/8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918` (verify; cexplorer indexes Preview) | — |

### Verify it yourself

```bash
# Every canonical-chain block BEAN2 has minted, oldest first:
curl -s 'https://preview.koios.rest/api/v1/pool_blocks?_pool_bech32=pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g&order=abs_slot.asc' | jq .
# -> first entry: block_height 4393074, abs_slot 115095930, hash 8bb143b0...
```

Raw capture: `presentation_expose/raw/koios_first_adopted_block_sweep.txt`.

---

## 2. The whole production record on Preview (koios, all 20 bean-operated pools)

A koios sweep of every pool the project runs (BEAN1–10 + JAVA0–9) for **canonical** (adopted)
blocks. **12 blocks total, from 7 pools, all in the BEAN family.** The JAVA pools and
BEAN4/5/6 have landed nothing yet (low / not-yet-active stake).

| Pool | # adopted blocks | First adopted block — height / slot / UTC |
|---|---|---|
| **BEAN2** | 2 | **4393074 / 115095930 / 2026-06-18 03:05:30** ← **network's first bean block** |
| BEAN1 | 2 | 4396476 / 115182889 / 2026-06-19 03:14:49 |
| BEAN9 | 2 | 4396589 / 115185640 / 2026-06-19 04:00:40 |
| BEAN8 | 2 | 4396646 / 115187313 / 2026-06-19 04:28:33 |
| BEAN3 | 1 | 4399679 / 115265018 / 2026-06-19 04:43:38 |
| BEAN7 | 1 | 4397027 / 115196665 / 2026-06-19 07:04:25 |
| BEAN10 | 2 | 4398374 / 115230955 / 2026-06-19 16:35:55 |
| BEAN4, BEAN5, BEAN6 | 0 | — |
| JAVA0 … JAVA9 (all 10) | 0 | — |

No pool's history was truncated (max 2 per pool), so **12 is exact**, not a lower bound.
Reading: the first block landed **2026-06-18**, then production opened up the next day
(2026-06-19, epochs 1333–1334) as more pools' stake activated and diffusion was hardened.

Source: koios `pool_blocks` per pool; pool ids from `lode/runbooks/preview-pool-registry.md`.

---

## 3. The arc — registered → forged-but-orphaned → adopted

This is the presentation-worthy narrative, every step pinned to evidence.

### (a) The forge was proven *network-agnostic* first — M3.5 (2026-06-08, day 2)

Before Preview, a **stock cardano-node adopted bean's forged block byte-for-byte** on a
private Conway devnet — the KES (Sum6, 448 B) / VRF (draft-03) / opcert / leader-election /
header_body / block-body machinery is byte-exact.
Evidence: `lode/runbooks/preview-spo-production.md:56-61`; M3.5 gate in `CLAUDE.md`;
integration tests `DevnetForgeAsPoolIT` / `DevnetValidateIT`. Bean was also following Preview
live the same day (handshake v14, tip blockNo 4359719 — `preview-spo-production.md:60-61`).

### (b) BEAN1 pool registered on Preview — through bean's own socket (2026-06-09, day 3)

A stock `cardano-cli 10.15.1` registered the BEAN stake pool on Preview by submitting the
registration tx **through cardano-bean's N2C socket** — bean admitted it, diffused it over
N2N TxSubmission2, and it landed on-chain (the **M4.5 gate**, the inverse of M3.5).

- koios `pool_updates` first registration cert: tx `3f22591b0cf3be752b480d957c26bd087af6655fe04b031b697c37b28e085e13`, block_time **2026-06-09 02:13:19 UTC**, active epoch 1325.
- Evidence: `CLAUDE.md` M4.5; `lode/runbooks/preview-spo-production.md`; raw `presentation_expose/raw/koios_pool_updates.txt`.
- Then a ~2-epoch stake-activation wait (`σ = 0` never leads; `preview-spo-production.md:533-538`).

### (c) The first *forged* block was ORPHANED — it never reached the network (2026-06-16)

bean forged a **valid** block on Preview at **slot 114954827** (2026-06-16 11:53:47 UTC) — but
`FullNodeMain` ran **no responder mini-protocols**, so the block was added to bean's own
`ChainDb` and *never served to any peer*. N2N propagation is **pull-based**; a peer learns our
block only by running *its* ChainSync against *our* ChainSyncServer — which didn't exist on the
connection. **Koios never saw the hash.** The canonical block 4387560 was a different pool's.

> "First diagnosed as a 'lost height battle' — it was worse: the block never reached the
> network at all." — `lode/plan/n2n-multipeer-diffusion.md:46-50`

Evidence: `lode/decisions/0017-unified-n2n-diffusion-layer.md:17-30`;
`lode/plan/n2n-multipeer-diffusion.md:37-59`. (Slot→time via `114954827 + 1666656000`.)

### (d) The diffusion fix — one duplex connection (ADR-0017, 2026-06-17)

The three half-implemented paths (`NodeFollower` = initiators only; `RelayServer` =
responders only; `MultiPeerFollower` = initiators + fork choice, serves nothing) were
converged onto **one duplex bundle, `N2nDuplex`**: after the single handshake, the same
connection runs the full mini-protocol set in *both* directions, so a forged block is served
back to the upstream relay **over the connection bean dialed — diffusion behind NAT, no
inbound listener.**
Evidence: `lode/decisions/0017-unified-n2n-diffusion-layer.md:38-71`.

Follow-on live work (2026-06-17/18) fixed producer-η under multi-peer, inbound handshake junk
handling, a loopback per-IP cap, and a **self-loop** (the governor was sampling bean's *own*
registered relays and bean dialed itself). After these, "real external peers DO pull our
forged blocks" for the first time. `lode/plan/n2n-multipeer-diffusion.md:251-305`.

### (e) The first ADOPTED block — BEAN2, 2026-06-18 03:05:30 UTC

With diffusion wired, **BEAN2's block 4393074 (slot 115095930) landed on the canonical
Preview chain** — the first bean block the network kept. koios attributes it to BEAN2's pool
id. The next day six more BEAN pools followed (§2).

```
before:  bean forges valid blocks → nobody hears them → orphaned (2026-06-16)
fix:     ADR-0017 duplex N2nDuplex — serve our chain back over the dialed connection (06-17)
after:   BEAN2 block 4393074 on the canonical chain, koios-confirmed (2026-06-18 03:05:30 UTC)
why it proves production: koios /pool_blocks returns ONLY canonical-chain blocks and ties
                         this hash to BEAN2's pool id — i.e. the network adopted bean's block.
```

---

## 4. Slide version

> **Slide claim:** "Starting from an empty repo on 2026-06-07 (Day 1), the Java node had a stock
> cardano-node adopting its forged blocks byte-for-byte on a devnet by **Day 2** (M3.5),
> registered a pool on Preview *through its own socket* on **Day 3**, and landed its first block
> on the **canonical Preview chain on Day 12** (BEAN2, block 4393074, 2026-06-18)."

*(Day counting: Day 1 = 2026-06-07, the first commit. There is no Day 0 — consistent with the
rest of this pack. The first-day forge existed but was not yet node-adoptable; the only block the
public network kept is the Day-12 one above.)*

**Evidence:**
1. First commit `9135bb9a` 2026-06-07 11:32 (empty repo, Day 1).
2. M3.5 byte-for-byte adoption on devnet, Day 2 / 2026-06-08 (`CLAUDE.md`; `DevnetForgeAsPoolIT`).
3. Pool registered on Preview via cardano-cli through bean, 2026-06-09 (koios tx `3f22591b…`).
4. First adopted Preview block: koios `pool_blocks` → BEAN2 height 4393074, slot 115095930, hash `8bb143b0…`, 2026-06-18 03:05:30 UTC.

**Confidence: HIGH.** The one honest caveat to keep on the slide: **reach, not correctness, was
the last hurdle** — the *forge* was correct on day 2; getting a block to actually propagate and
win the canonical slot took the diffusion layer (ADR-0017) and adequate stake. Many forged
blocks still orphan on propagation race / low stake (12 adopted to date; `n2n-multipeer-diffusion.md:286-305`).

---

## 5. Open items / honesty notes

- **Exact deployed commit for the BEAN2 forge:** the running node was a `make dist` bundle
  built from a master commit carrying ADR-0017 (2026-06-17) and at/after the producer-η and
  self-loop fixes. The precise bundle hash for the 06-18 03:05 forge is not recorded in-repo
  per-block — bracketed between ADR-0017 (06-17) and the block (06-18). Marked **UNKNOWN** at
  per-block precision; the *capability* commit (ADR-0017 wiring) is dated.
- **Tx count / body size** of block 4393074: not fetched (would need `block_info`/`block_txs`);
  likely empty or near-empty. Marked UNKNOWN.
- **Local log evidence:** the live forge/diffusion logs (`📤 [diffuse] … is pulling our chain`,
  the orphan diagnosis) are described in `lode/plan/n2n-multipeer-diffusion.md`; raw node logs
  live under `node-app/db/preview/` (gitignored, not committed). Not captured here.
