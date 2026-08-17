---
type: Research
title: "Leios testnet wire — the live prototype (vs the CIP / bean)"
---

# Leios testnet wire — the live prototype (vs the CIP / bean)

- **Status:** research (source-verified against the running testnet's code).
- **Date:** 2026-06-17
- **Relay:** `leios-node.play.dev.cardano.org:3001` (`3.131.54.190`), the bootstrap relay;
  fans out via ledger peers after sync. Local relay default port 3010.
- **Network magic = 164.** **Confirmed live (2026-06-17):** an N2N handshake from a probe
  was **ACCEPTed at version 15** with magic 164 (`[1, 15, [164, False, 0, False]]` —
  InitiatorAndResponder, PeerSharing enabled); a wrong-magic propose was refused with the
  reason leaking `networkMagic = 164`. Also stated in the testnet README and
  `buddhisthead/leios-tools` `net-rs/.../leios-dev.toml` (`network_magic = 164`). So **bean
  can already negotiate the handshake** against the testnet with `--magic 164`.
- **Genesis / timing:** `slot_duration_ms = 1000` (1 s slots), `genesis_time_unix =
  1780012800`, `security_param_k = 2160`, `leios_enabled = true`. The live node uses the
  **cardano-playground `next-2026-05-15`** config (`testnet/config/`); the net-rs toml adds
  sim params: `stage_length_slots = 20`, committee `StakeCentile top_centile_of_stake = 0.99`
  (σ_c ≈ 0.99), `vote_generation_probability = 0.8`, `rb_generation_probability = 0.05`.
- **Node implementations:** the testnet runs **`cardano-node` patched on the
  `leios-prototype` branch** (Haskell; this is the `ouroboros-consensus` code below). A
  separate **Rust `net-rs` / net-node** (`buddhisthead/leios-tools`) is the other tooling.
  Live trace events `LeiosFetch.Remote` + `LeiosNotify.Remote` confirm the two mini-protocols.
- **Code behind it:** `IntersectMBO/ouroboros-consensus` PR **#2074**
  (`ch1bo/staging-area-fixes`, "Leios: EB Fetching and staging area fixes"), modules
  `LeiosDemoOnlyTestNotify`, `LeiosDemoOnlyTestFetch`, `LeiosDemoTypes`, `LeiosDemoLogic`,
  `LeiosDemoDb`, `LeiosStagingArea`, `LeiosVoteState`, `LeiosVoting`.

> **Live probe (2026-06-17, `LeiosTestnetIT`):** bean **handshakes** the relay (N2N v14
> negotiated — bean's max; the relay offers v15), **chain-syncs the tip** (e.g. blockNo
> 80633 @ slot 1674308), and **block-fetches** the tip (869 B). The RB chain is **era index
> 7 / block-arm 8 = DIJKSTRA** — bean's Era registry names it correctly but returns
> *sentinels* (header/body unparsed), since Dijkstra codecs are deferred. So: bean's **base
> N2N works against the live testnet today**; following the RB chain needs the **Dijkstra
> header/block codec (M7.1)**, and the Leios EB layer (mux 18/19 below) rides on top of that.
>
> **EB layer observed live (`LeiosNotifyTestnetIT`):** bean opens **LeiosNotify (mux 18)** against
> the testnet and decodes **real EB block-offers + committee votes** (e.g. EBs @ slots
> 1675781/1675795, ~62–65 KB; voters 0/1/2) via the demo codec + a lenient reader — the testnet's
> cborg emits **non-canonical fixed-width ints** that bean's strict reader rejects, so
> `MuxChannel.receiveItem()` + `DemoCbor` do lenient framing/decoding.
>
> **Full follow proven (`LeiosFollowTestnetIT`):** bean (1) **follows the RB chain forward** —
> decodes the Dijkstra header (now parsed via the Praos layout, `BlockHeader`) and block-fetches
> each RB; (2) **downloads EB bodies** — `LeiosFetch` (mux 19) `BlockRequest → Block` returns the
> EB's transaction-reference map (e.g. one EB: **304 tx refs, 60800 B**); and (3) **downloads EB
> transaction bodies** — `BlockTxsRequest → BlockTxs` returns the raw txs selected by `TxBitmaps`
> (verified live: **64/64 txs, 12 800 B** per request). So bean **properly follows the live Leios
> network** (RB chain + EB bodies + EB txs) today. Still mocked/throwaway demo wire; *applying*
> certified EBs to ledger state needs the Dijkstra ledger codec + the CIP BLS cert path.
>
> **EB-tx fetch is offer-driven (verified):** the relay serves `BlockTxs` **only for an EB it has
> first offered txs for** via `MsgLeiosBlockTxsOffer` (LeiosNotify key 3) — the `missingEbTxs` /
> `LeiosOutstanding` flow. Requesting txs for an EB known only from a `BlockOffer` (key 2) makes the
> relay **hard-close the TCP connection** (handler rejects, not a CBOR error — our request decodes
> cleanly under cborg). So: drive `BlockTxsRequest` off a `BlockTxsOffer` point, fetch the body to
> learn the tx count, then select with `TxBitmaps`. The bitmap convention is **LSB-first within each
> chunk** (`selectFirst`: chunk 0 = `0xFFFFFFFFFFFFFFFF` requests tx indices 0–63) — confirmed by the
> relay returning exactly 64 txs.
>
> **Runnable follower (`make leios-follow` / `LeiosFollowMain`):** bean runs as a live follower —
> handshakes (v14) and **follows + persists the RB chain to `ChainDb`** (e.g. blockNo 80819→80832),
> reconnecting with backoff. The EB-layer consumers (LeiosNotify/Fetch) are wired + IT-proven, but in
> the running multi-protocol follower the prototype relay was observed **not to stream LeiosNotify**
> on that connection (it does in the focused IT) — a relay/peer-state behaviour, not a codec bug.
> **OPEN:** why the relay withholds LeiosNotify when bean also runs continuous chain-sync/block-fetch
> (likely peer-state / pipelining expectations); the EB-layer follow is best demonstrated via the IT
> until then.

> **Headline:** the testnet is a **prototype** — the module names say `…DemoOnlyTest…` and the
> certificate is **`trustNoVerify` — `LeiosCertificate { ebPoint }` ("FIXME Mocked")** with no
> aggregate/quorum check. **CORRECTION (verified live 2026-06-18):** the committee **votes are
> signed with real BLS12-381** — each vote signature is a **48-byte G1 point** (min-sig) that bean's
> blst-backed `Bls12381.g1Uncompress` accepts (on-curve + prime-order subgroup;
> `LeiosVoteIT`/`LeiosVoteBlsTest`). The older `LeiosDemoTypes` snapshot said `encodeSigDSIGN`
> (Ed25519, 64B); the **live testnet supersedes it with BLS G1 (48B)**. The *certificate* layer is
> still mocked (trustNoVerify), so the protocol still **diverges from CIP-0164** there. The wire is
> **pre-freeze and will change**.

## Mini-protocols — TWO, not four

The prototype combines announcements+offers+votes into **one** protocol:

| Protocol | Mux id | Carries |
|---|---|---|
| **LeiosNotify** | **18** | `MsgLeiosNotificationRequestNext`, `MsgLeiosBlockAnnouncement`, `MsgLeiosBlockOffer`, `MsgLeiosBlockTxsOffer`, `MsgLeiosVotes`, `MsgDone` |
| **LeiosFetch** | **19** | `MsgLeiosBlockRequest`, `MsgLeiosBlock`, `MsgLeiosBlockTxsRequest`, `MsgLeiosBlockTxs`, `MsgDone` |

(bean currently has **four** at ids 16–19 — Announce/BlockNotify/Fetch/Votes — see the
divergence table below.)

## LeiosNotify wire (`codecLeiosNotify`, mux 18) — `[key, …]`

- `MsgLeiosNotificationRequestNext` = `[0]`
- `MsgLeiosBlockAnnouncement ann` = `[1, ann]`
- `MsgLeiosBlockOffer point sz` = `[2, point, word32 sz]`
- `MsgLeiosBlockTxsOffer point` = `[3, point]`
- `MsgLeiosVotes [vote]` = `[4, [* vote]]`
- `MsgDone` = `[5]`

## LeiosFetch wire (`codecLeiosFetch`, mux 19) — `[key, …]`

- `MsgLeiosBlockRequest point` = `[0, point]`
- `MsgLeiosBlock eb` = `[1, eb]`
- `MsgLeiosBlockTxsRequest point txBitmaps` = `[2, point, txBitmaps]`
- `MsgLeiosBlockTxs point txBitmaps [tx]` = `[3, point, txBitmaps, [* tx]]`
- `MsgDone` = `[9]`  *(note: 9, not 4/5)*
- **`TxBitmaps`** = an **indefinite** CBOR map (`encodeMapLenIndef … encodeBreak`) of `(word16
  chunk, word64 bitmap)` pairs — roaring-bitmap-style selection of tx indices within an EB
  (`decodeMapLenIndef *> decodeSequenceLenIndef (decodeWord16 <*> decodeWord64)`). **LSB-first within
  a chunk:** bit `j` of chunk `c`'s bitmap selects tx index `c*64 + j` (verified live — chunk 0 =
  `0xFF..FF` returns txs 0–63). `BlockTxsRequest` is **only honoured after a `BlockTxsOffer`** for
  that point (see the offer-driven note above).

## Type encodings (`LeiosDemoTypes`)

- **`LeiosPoint`** = `[slot, ebHash]` — `encodeListLen 2 <> slot <> ebHash` (32-byte hash).
  *Everything is point-addressed (slot+hash), not bare ebHash.*
- **`EbAnnouncement`** = `[ebHash, ebSize]` (`toCBOR`).
- **`LeiosVote`** = `[slot, ebHash, voterId, sig]` — `encodeListLen 4 <> slot <>
  encodeEbHash <> encodeVoterId(word16) <> sig`. **voterId is word16; the signature is a
  48-byte BLS12-381 G1 point (min-sig) — verified live (NOT the Ed25519/DSIGN the older snapshot
  showed).** Points are flattened into the vote for size.
- **`LeiosEb`** = a CBOR **map** `{ txHash => word32 size }` — `encodeMapLen N <> (encodeBytes
  txHash <> encodeWord32 size)*`, where **`encodeWord32` is the fixed 4-byte form** (cborg,
  non-canonical). **EB hash = `Blake2b256(serialize'(encodeLeiosEb eb))`** — over those exact bytes.
  **VERIFIED byte-exact live:** bean preserves the verbatim `eb` map bytes from the `MsgLeiosBlock`
  message and `Blake2b256`-hashes them; the result equals the `ebHash` in the offered/served point
  (`DemoLeiosFetch.Block.computeEbHash` / `LeiosFollowTestnetIT`). Crucially the hash must be over
  the **original bytes, not a re-encoding** — bean's canonical re-encode (minimal-width sizes)
  produces a *different* hash, so the fixed `word32` width matters (CLAUDE.md tag-24 principle
  applies to the EB map too). bean's `EndorserBlock` uses the same `tx_hash → tx_size` map shape.
- **`LeiosTx`** = `newtype { cbor :: ByteString }` — the raw tx bytes.
- **`LeiosCertificate`** = `{ leiosCertificateEbPoint :: LeiosPoint }` — **mocked**
  (`trustNoVerifyLeiosCertificate`); a CertRB just names the certified EB point.

## On-chain Ranking Block (Dijkstra block arm 8) — VERIFIED live

The Leios EB layer is **not purely off-chain**: the testnet **Ranking Block is a Dijkstra-era
block** that embeds the Leios fields on-chain as extra segregated-witness body segments. Captured +
decoded from the live relay (`DijkstraBlock` + golden fixture `rb-81117`; `make` test
`DijkstraBlockTest` / live `LeiosRankingBlockIT`):

```
#6.24( [ 8, [ praos_header,                                  ← block arm 8 (Conway=7)
              tx_bodies, tx_witness_sets,                     ← the 4 Conway body segments
              auxiliary_data_set, invalid_transactions,
              leios_cert, peras_cert ] ] )                    ← 2 certificate body segments
```

- The block-fetch result is **CBOR-in-CBOR (tag 24)** wrapped, like every era.
- The header is a **standard Praos `[header_body(10), kes_sig]`** — same layout as Conway, only the
  era label differs (`BlockHeader.decodeDijkstra`). So bean parses it via the existing Praos reader.
  **The EB *announcement* (`[ebHash, ebSize]`) lives in the header, NOT the body** (see
  `LeiosRbFields` for the producer side).
- The era block is a **6-segment segwit body** (Conway has 4). The two extra segments are
  the **`leios_cert`** then the **`peras_cert`** (Dijkstra also carries Ouroboros **Peras**). Per the
  authoritative `dijkstra.cddl` (`cardano-ledger@leios-prototype`) each is `leios_certificate / nil`
  (resp. `peras_certificate / nil`), encoded with `encodeNullStrictMaybe`, so the **canonical no-cert
  form is CBOR `nil` (`0xf6`)**. A real cert is a populated structure (`leios_certificate =
  [signers, aggregated_signature]`). `peras_cert` is `nil` (`0xf6`) on **every** sampled RB.
  > **CORRECTION (#158, 2026-07-06) — the canonical no-cert form is `nil`, not `[]`.** The live
  > magic-164 **Musashi** net uses `leios_certificate : leios_certificate/ nil` (authoritative
  > `dijkstra.cddl` + `BlockBody/Internal.hs` on `cardano-ledger@leios-prototype`, which encodes the
  > field with `encodeNullStrictMaybe encodeLeiosCert` and decodes with `decodeNullStrictMaybe
  > decodeLeiosCert`). So a **no-cert RB serializes `leios_cert` as CBOR `nil` (`0xf6`)** — the form
  > **every real SPO emits**. bean previously forged the empty array `[]` (`0x80`), the superseded
  > **play.dev** prototype form of #125 (golden `rb-81117`, `0x80`) — a genuine wire divergence on
  > Musashi:
  > - **Explorer mis-flag.** KleioScan (which treats only `nil` as absent) reads `[]` as a *present*
  >   cert. Verified live via the KleioScan block API (2026-07-05): real-SPO no-cert RB **#134985**
  >   (`Pool-563b55bc…`) ⇒ `has_leios_cert=false`; bean's no-cert RB **#134982** (`Pool-49ce724c…` =
  >   **BEAN1**) ⇒ `has_leios_cert=true`. Two no-cert RBs, different flags ⇒ real SPOs emit `nil`,
  >   bean emitted `[]`.
  > - **Latent adoption hazard.** A canonical node decoding `leios_certificate` with
  >   `decodeNullStrictMaybe decodeLeiosCert` routes the non-`nil` `[]` to `decodeLeiosCert`, which
  >   requires a populated array and rejects the empty array. (On the observed net bean's `[]` RBs are
  >   still adopted — e.g. #134982 has a next block — so `[]` is not the *dominant* orphan cause, but
  >   it is a forward-compat reject risk and a hygiene defect.) Emitting `nil` removes both.
  > - **Fix.** `ForgeLoop` now emits `DijkstraBlock.absentLeiosCertSegment()` = `nil` (`0xf6`)
  >   (renamed from `emptyLeiosCertSegment()`), keeping `peras_cert = nil`. `DijkstraBlock.strictMaybe`
  >   stays lenient — **both** `nil` and a legacy `[]` decode as "no cert" — so following a peer that
  >   still emits `[]` never misreads it as a cert. Regression: `Regression_158_leios_nil_cert`.
  > **CORRECTION (#125, 2026-07-01) — superseded by #158 above.** bean's forge originally emitted
  > CBOR `null` (`0xf6`) for the no-cert `leios_cert` slot; on the **play.dev** prototype the CDDL was
  > `leios_cert = []` decoded with cborg's `decodeListLen`, so `null` failed with `DeserialiseFailure
  > "expected list len"` and `ShutdownPeer`'d. #125 fixed that by emitting `[]` (`0x80`). The Musashi
  > net then changed the field to `leios_certificate/ nil` (#158), reversing the correct byte back to
  > `nil` (`0xf6`) — the play.dev `[]` requirement no longer applies. (bean-index's independent
  > `CardanoBlockDecode.strictMaybe` now also treats both `nil` and `[]` as absent.)
  > **CORRECTION (2026-06-22).** An earlier draft of this section labelled seg4/seg5
  > `announced_eb`/`certificate`. The authoritative `cardano-ledger@leios-prototype`
  > (`DijkstraBody/Internal.hs`) shows they are **`leios_cert` + `peras_cert`**, with the EB
  > announcement in the header — `DijkstraBlock`'s body-hash matched either way (it hashes raw
  > segments), so following was unaffected; only the labels were wrong. Fixed in `DijkstraBlock`
  > (fields `leiosCert`/`perasCert`, accessors `carriesLeiosCert()`/`carriesPerasCert()`).
- **`block_body_hash` binds all six segments** the usual segwit way — `Blake2b256( ‖ Blake2b256(segᵢ) )`.
  bean's `SegwitBlock.computedBodyHash()` matches the header's declared hash **byte-for-byte on real
  testnet RBs, including blocks with transactions** — proving the whole structure is understood.
- The inner shape of `leios_cert`/`peras_cert` is still mocked + pre-freeze (the Leios cert is
  `trustNoVerify`), so `DijkstraBlock` preserves them as raw CBOR rather than parsing them. bean-index
  surfaces `leios_cert` presence per RB (`OnChainLeiosIndex`); the RB→certified-EB join is deferred to
  the CDDL freeze (see the indexer's Leios integration plan, Phase C; not retained in this repository).

## Serving as a relay + verify-before-apply (following IOG)

Beyond following, bean does as much of the **producer/relay** + **EB-apply** path as the prototype
permits, mirroring IOG's demo wire:

- **Serving (relay):** `DemoLeiosFetchServer` (mux 19) + `DemoLeiosNotifyServer` (mux 18) are the
  responder sides — IOG's `leiosFetch/leiosNotify` server peers. They serve EB bodies + txs +
  notifications from a local store/source so bean can diffuse the Leios layer to a downstream peer.
  Proven byte-exact over a loopback mux (`DemoLeiosRelayLoopbackTest`); the served EB hashes back to
  the point bean offered it by. *(The live relay won't dial us — peering is owner-gated — so this is
  loopback-proven, not live.)*
- **EB-tx integrity (verify-before-apply):** each downloaded EB tx hashes to its EB reference —
  `tx_hash = Blake2b256(serialize' tx)` over the **full tx bytes** (IOG's `forgeLeiosEb` convention),
  and `selectFirst` preserves index order so tx[i] ↔ reference[i]. Verified live (64/64) in
  `LeiosFollowTestnetIT`; the runnable follower reports `n/n hash-verified`.
- **EB-tx *contents* are synthetic on the prototype (finding, 2026-06-19):** the downloaded EB tx
  bytes **hash-verify** (64/64) but do **not** decode as Conway transactions — the follower's L4
  `LeiosEbTx.inspect` reports `⊢ EB txs decoded: 0/64 (0 in, 0 out, 0 fees)`. The prototype is a
  network/throughput demo, so its EB payloads are **synthetic load** (sized blobs whose hash matches
  the reference), not real ledger txs. bean's decoder is therefore *correct* — it is the prototype
  that carries no real txs; the decode (and apply) hold for the real CIP/Dijkstra transactions. A
  one-shot hex dump (`🔬`, behind the follower's `EB_TX_DUMPED` flag) captures a sample for
  confirmation whenever the prototype next enters an EB-producing window (its EB output is sporadic;
  long stretches are empty RBs).
- **Committee voting key:** `make leios-keygen` generates a BLS12-381 voting key (`LeiosVotingKey`)
  — the min-sig scheme the testnet's votes use — separate from the Preview SPO keys, no-clobber.
- **Still gated (external, not code):** *applying* EB txs to ledger state needs a ledger snapshot for
  the Leios network (magic 164) to apply against — none exists for this fresh prototype net — plus
  the Dijkstra tx codec at CDDL freeze. *Certificate-quorum* verification needs the committee key
  registry (per `voter_id`), which the mocked prototype does not expose, and the on-chain cert is
  `trustNoVerify` upstream anyway; bean keeps the CIP-faithful `EbCertVerifier`/`EbCertifier` (real
  BLS aggregate + quorum) ready for the freeze. Following IOG, we do **not** build a speculative cert
  decoder ahead of an observed format (every sampled RB cert segment was `null`).

## Casting votes (participation Level 2) — what bean does + what is unconfirmed

bean can **cast + diffuse** its own committee votes (`LeiosVoteCaster` + `LeiosFollowMain
--vote-key <dir> --voter-id <n>`): on each validated EB it BLS-signs the bound message and pushes a
`DemoLeiosNotify.Vote` over `LeiosNotify` (Level 1's serve side + `store.putVotes`). The crypto +
diffusion are pure bean code and tested end-to-end — a cast vote verifies under bean's own voting key
and is a valid prime-order G1 point, the same structural check the live relay applies
(`LeiosVoteCasterTest`, `LeiosVoteDiffuseTcpTest`).

### CONFIRMED (2026-06-19) — pinned from `intersectmbo/ouroboros-consensus@leios-prototype`

Read the actual source (`LeiosDemoTypes.hs`, `LeiosVoting.hs`, `Shelley/Ledger/Ledger.hs`). bean's
earlier guesses (DST `"Leios"`, `slot_be8 ‖ ebHash`, standalone keygen) are **all wrong for the
prototype**. The exact scheme:

- **Crypto:** `type LeiosDSIGN = BLS12381MinSigDSIGN` — BLS12-381 **min-sig** (48-byte G1 sig, 96-byte
  G2 vkey). ✓ matches the live 48B observation.
- **Sign context:** `minSigPoPDST = BLS12381SignContext (Just
  "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_") Nothing` — the **IETF POP** ciphersuite as the DST,
  and **NO augmentation** (the second field is `Nothing`). (Ironically this is bean's *deleted* legacy
  `BlsVote.sign` DST — not the `"Leios"` DST from `crypto-benchmarks.rs`, which is the CIP end-state.)
- **Signed message** = `getSignableRepresentation(point)` = `toStrictByteString (encode slotNo <>
  encodeBytes ebHash)` — a **flat concat** of `CBOR-uint(slot)` (canonical minimal width, *not*
  fixed 8-byte) and `CBOR-bytes(ebHash)` (`0x58 0x20 ‖ 32 bytes`). `signDSIGN minSigPoPDST point sk`.
- **Vote key derivation (the credentials answer):** every pool's BLS **signing key is DERIVED from
  its pool id** — `getLeiosCommittee` (Dijkstra instance) does
  `deriveVerKeyDSIGN (rawDeserialiseSignKeyDSIGN (blake2b224(coldVKey)[28B] <> 0x00000000))` for each
  pool in `nesPd` (the stake-pool distribution). Flagged `-- FIXME: REMOVE THIS. Interprets cold key
  hashes as signing keys`. ⇒ **there is NO separate BLS key and NO registration** on the prototype —
  your **pool cold key IS your vote key** (its 28-byte hash, zero-padded to 32, read as the BLS
  scalar). `make leios-keygen` (a standalone key) is the CIP end-state, **not** the prototype.
- **Committee / voter_id:** `mkCommitteeEveryoneVotes` — **every** pool in `nesPd` votes (no σ_c, no
  sortition — the demo is "everyone votes"); weight = normalized stake; `voterId` =
  `findIndex (== vk)` in the **stake-weight-sorted** committee (`sortOn fst`). So to compute its
  `voterId` bean needs the magic-164 **pool distribution** (still stake-snapshot-gated).
- **Vote wire** = `[slot, ebHash, word16 voterId, sig]` (`encodeLeiosVote`) — bean's
  `DemoLeiosNotify.Vote` already matches; only the **signature** was wrong.
- **Validation** (`validateLeiosVote`): `verifyDSIGN minSigPoPDST vk point sig` + the signer's
  `voterId` must resolve in the committee. So a vote is accepted iff the signature matches the derived
  vk and the pool is in `nesPd`.

**What bean must change to cast accepted votes:** (1) derive the voting key as
`pad32(blake2b224(coldVKey))` read as a BLS min-sig scalar (match cardano-base
`rawDeserialiseSignKeyDSIGN` endianness/reduction — pin a golden vector); (2) sign with the **IETF POP
DST, no augmentation**, over `CBOR(slot) ‖ CBOR_bytes(ebHash)` (restore the deleted `sign` path as a
demo signer); (3) compute `voterId` as the index in the stake-weight-sorted `nesPd` committee.
These are the only blockers — the wire shape + diffusion are already correct.

## Onboarding reality (2026-06-19) — two distinct artifacts; the deployed net IS registerable

**Do not confuse two things** in `input-output-hk/ouroboros-leios`:

- **`demo/proto-devnet`** — a *local, reproducible* 3-pool demo (`create-testnet-data --pools 3`,
  committed keys, no faucet). This is **not** the deployed network — an early review mistook it for it.
- **`testnet/`** — the *deployed* magic-164 network behind `leios-node.play.dev.cardano.org:3001`.
  Its genesis/config is **pinned from `cardano-playground` branch `next-2026-05-15`,
  `docs/environments-pre/leios/`** (`testnet/pin-config.sh`) — the same place Preview/Preprod
  environments live. Standard Byron→Dijkstra genesis; `shelley-genesis.json` has a **~30-quadrillion-
  lovelace genesis reserve (the faucet account)** + a bootstrap genesis pool + a 3-delegate federation.
  systemStart 2026-05-29, epochLength 86400, k=432, magic 164. The `testnet/` README ships a
  **non-block-producing relay** (no KES/VRF/opcert), but the *network* is an ordinary registerable
  Cardano testnet — a faucet + standard genesis ⇒ **you can fund an address and register a pool**,
  exactly like Preview/Preprod (registration is a permissionless ledger feature, not gated).

- **Credentials:** the cold/VRF/KES key *files* are network-agnostic — reuse across
  preview/preprod/Leios. With **faucet access** you fund a magic-164 payment+stake address, submit a
  pool-registration cert (deposit from faucet funds), and delegate stake — the standard SPO flow
  (bean did the analogue on Preview at M4.5). **The `d`/decentralisation param does NOT apply here
  (corrected 2026-06-30):** `d` is a *Shelley-era-only* knob, **removed at the Alonzo→Babbage hard
  fork** (cardano-ledger `eras/babbage/.../PParams.hs:187,211` — `UpgradePParams (BabbageEra) = ()`,
  `ppDG = to (const minBound)` = 0; absent in Conway/Dijkstra PParams). Dijkstra runs on **Praos**
  (`Shelley/HFEras.hs:60`), whose `checkIsLeader` (`Protocol/Praos.hs:403,548-551`) is pure VRF-vs-σ
  with **no overlay / no `lvD`** — the `d`-keyed OBFT overlay only ever existed in TPraos
  (Shelley–Alonzo). So magic-164's genesis `decentralisationParam: 1` is **inert**: every registered
  pool forges RBs on VRF leader election. Do not gate forging on the genesis `d` post-Babbage.
- **The one genuinely-new credential is the Leios BLS voting key.** The genesis/config carries **no
  committee/vote-key material** and the demo pools have **no BLS file**, so the patched node either
  **derives** the vote key from existing pool key material (ideal — then your existing keys suffice)
  **or** expects a new registration cert. **This is THE open question** — pin it from PR #2074 /
  the patched `cardano-cli`.
- **P2P:** Leios reuses Praos P2P (ledger peers / stake-weighted discovery; VRF + Fait-Accompli are
  stake-driven) — **no Leios-specific topology**. So on this net, **enough faucet-funded stake ⇒
  discovered + committee + leader-eligible** (declare relays in the reg cert + be reachable; add the
  bootstrap relay to `localRoots`). See [../../plan/leios-participation.md](../../plan/leios-participation.md)
  §"Deep review (2026-06-19)".

## bean (CIP-faithful) vs the testnet demo

| Aspect | bean today (M9, CIP-0164) | testnet demo (PR #2074) |
|---|---|---|
| mini-protocols | 4 (Announce 16 / BlockNotify 17 / Fetch 18 / Votes 19) | **2** (Notify **18** / Fetch **19**) |
| point | bare `ebHash` (32B) | **`[slot, ebHash]`** |
| announcement | `[slot, ebHash, height]` | **`[ebHash, ebSize]`** |
| vote | `[slot, ebHash, voterId, sig]`, **BLS** | `[slot, ebHash, word16, **BLS G1 48B**]` (verified) |
| certificate | bitfield + **BLS aggregate**, quorum-verified | **`trustNoVerify { ebPoint }`** (mocked) |
| EB | map `{hash → uint}` ✓ | map `{hash → word32}` |
| fetch | `MultiBlockRequest([ebHash])` + index list | **point-addressed + `TxBitmaps`** (word16/word64) |
| fetch Done tag | 5 | **9** |

## Implication — a decision (see plan §10 / OPEN)

bean's Leios is **CIP-faithful** (the real BLS scheme, real certificates, 4 protocols) — the
correct *end state*, but **not what the testnet speaks today**. Following the live testnet
requires a **demo-wire compatibility layer** (2 protocols at 18/19, point/`TxBitmaps`
addressing, DSIGN votes, trust-no-verify certs) that is **throwaway** the moment the testnet
moves to the real protocol. **OPEN:** reshape bean to the demo wire to follow the live
testnet now, vs. keep bean CIP-faithful and track the testnet until it adopts the real
scheme. bean's `EndorserBlock` (map hash→size + hash-of-encoding) is already wire-close; the
rest (protocol split, point shape, vote crypto, cert, fetch addressing) would need a demo
adapter.
