---
type: Research
title: "Musashi w32 respin (2026-08-07): why bean desynced, and the two independent causes"
---

# Musashi w32 respin — desync RCA

> **Outcome.** Fixed 2026-08-11. The leios producer resynced from genesis and reached the network
> tip: `tip 395124 (behind wall-clock 1s, network 0)`, zero protocol violations, adopting from two
> peers. Two independent causes, one operational and one in bean.

## Network facts (verified 2026-08-11)

| | old (pre-respin) | **new (w32)** |
|---|---|---|
| systemStart | 2026-07-01T00:00:00Z | **2026-08-07T00:00:00Z** |
| epochLength | 86400 | **21600** |
| securityParam | 432 | **108** |
| networkMagic | 164 | 164 (unchanged) |
| η₀ = Blake2b256(genesis bytes) | `e533fe77…` | **`735d3f9f…`** |

**The book.play mirror LAGGED the respin, then caught up mid-incident. Timestamps matter here.**

| when (2026-08-11 UTC) | `book.play…/environments-pre/leios/shelley-genesis.json` |
|---|---|
| ~11:00 | systemStart **2026-07-01**, epochLength **86400**, η₀ `e533fe77…` — the OLD network |
| ~13:50 | systemStart **2026-08-07**, epochLength **21600**, η₀ `735d3f9f…` — correct |

Both readings were taken directly and both are real; the mirror was re-pinned between them. During
the outage it served the old network's genesis, which is what the box had. It now agrees
byte-for-byte with the upstream source:
```
https://raw.githubusercontent.com/input-output-hk/ouroboros-leios/main/testnet/config/
    shelley-genesis.json  byron-genesis.json  alonzo-genesis.json  conway-genesis.json
    dijkstra-genesis.json config.json  topology.json
```
Upstream's own `pin-config.sh` still *defaults* to the book.play mirror, so upstream does not treat
that host as wrong — it lagged. **Do not treat either URL as authoritative on its own.** The only
reliable check is the genesis hash against what the chain actually validates: η₀ =
`Blake2b256(raw genesis bytes)`, and a wrong η₀ fails VRF on every header.

## Cause 1 (operational) — stale genesis ⇒ wrong η₀

bean derives the initial epoch nonce as η₀ = `Blake2b256(raw shelley-genesis file bytes)`
(`consensus/.../TPraosVrf.java` `initialNonce`). With the old genesis, η₀ = `e533fe77…` while the
chain uses `735d3f9f…`, so the VRF input was wrong for **every** header. Symptom:

```
[hdr-diag] REJECT slot 0 VRF (proof-valid=false output-matches=false) — epochNonce e533fe77…
[hdr-diag] peer-validator REJECT slot 0 … opcertOk=true cryptoOk=false | σ=0/1
```

Note `opcertOk=true`: KES and the operational cert were fine. Only the VRF failed. Installing the
w32 genesis cleared it instantly — 0 violations, sync began.

## Cause 2 (bean) — hardcoded epochLength on the follow path

With the right genesis, bean adopted all of epoch 0 and then stalled **exactly** at the epoch-1
boundary, rejecting every header at slot 21601 while its tip sat at 21599.

`FullNodeMain.followMultiPeer` seeded the per-peer header validator from
`EpochSchedule.forNetwork(network)` — a fixed per-magic table hardcoding epochLength 86400 for
`leios`. The forge seed (`ProducerWiring` `forgeEpochs`) and the leadership emitter
(`scheduleEpochs`) already derived it from the loaded shelley-genesis; only the follow path did not.
With the stale length every epoch boundary sat in the wrong place, so η was never rolled at the real
one.

Fixed in **`957fd827`** by using the same from-genesis guard as the branch below it:
```java
final EpochSchedule epochs =
    (fromGenesisSeed != null && shelleyGenesis.isPresent())
        ? EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength())
        : EpochSchedule.forNetwork(network);
```
`k` and `f` already came from the genesis (`FromGenesisEpochNonce` takes `securityParam` and
`activeSlotsCoeff`), so `epochLength` was the last hardcoded consensus input on this path. Named
networks are unaffected — without a from-genesis seed it still resolves through `forNetwork`.

## Why it never self-healed

**Causal ordering matters: defect 3 alone was sufficient.** `python3` has been failing on darwin-2
since at least 2026-08-01 (13 occurrences in `node.log`, latest 2026-08-11 04:16:50), so the genesis
refresh never ran successfully *across* the 2026-08-07 respin. Defects 1 and 2 never got the chance
to fire — each would independently have produced the same outcome, but they are latent traps, not the
proximate cause. Fixing only the URL, or only the reset detection, would have left the outage intact.


`~/bean/leios/leios-supervisor.sh` (was **untracked**; being adopted into `ops/`) has three defects:
1. `GEN_URL` points at the stale `book.play` path.
2. Reset detection compares only the genesis **`systemStart` string**. A respin that changes other
   bytes — or reuses a start — is invisible. It must compare a **hash of the file bytes**, since that
   is exactly what determines η₀.
3. The refresh shells out to `python3`, which is **broken on darwin-2**
   (`xcode-select: no developer tools`). Every refresh since at least 2026-08-01 failed into
   `genesis refresh failed (network?); using existing local genesis` — a real failure logged as a
   benign fallback.

## Cause 3 (bean, found 2026-08-20) — `MsgLeiosBlockAnnouncement` now carries the RB header

Independent of causes 1 and 2, and still live after both were fixed: **LeiosNotify key 1 changed
shape in w32.** It is no longer `[1, [ebHash: bytes32, ebSize: uint]]`; it is
`[1, [eraIdx: uint, #6.24(rbHeader)]]` — the **announcing ranking-block header**, era-tagged exactly
as ChainSync's `MsgRollForward` carries one.

Captured live from `leios-node.play.dev.cardano.org:3001` on 2026-08-20 (one raw notify item):

```
82 01 82 07 d818 590380   828c 19cae6 1a00113 01d …
│  │  │  │  └ tag 24, bytes(896) = [header_body(12), kes_sig]
│  │  │  └ era index 7 (Dijkstra)
│  │  └ array(2)
│  └ key 1 = MsgLeiosBlockAnnouncement
└ array(2)
```

The header is `blockNo=51942 slot=1126429`. Its `leios_announcement` (field 11) is
`[659c6a28…56ce0, 46335]` — **exactly** the `MsgLeiosBlockOffer` that followed it on the wire — and
its Blake2b-256 `008908c1…733dd2` is **exactly** the `announcing_rb_hash` the committee votes that
followed it bound. So the header *is* the announcement; the old pair is now a field inside it.

`DemoLeiosNotify.decode` read element 0 of the inner array as the `ebHash` byte string and raised
`IllegalStateException: expected byte string (major 2) but found major 0` on the era index. **Nothing
on the notify path guards one message**: `LeiosEbFollower.followIntoImpl` has no per-message try, and
`LeiosFollowMain`'s notify thread catches `Throwable` and *returns*. So the first announcement —
roughly one per ranking block — permanently killed bean's LeiosNotify consumer: no more EB offers, no
more committee votes, for the life of the connection. Keys 2/3/4/5 were unchanged.

Fixed in `DemoLeiosNotify` (one token of lookahead separates the two shapes: element 0 is a byte
string in the old form, a uint in the new one), with both shapes accepted. Pinned offline by
`Regression_w32_leios_notify_announcement_is_an_rb_header` over the captured wire bytes
(`network-protocols/src/test/resources/leios/notify-w32-announcement-rb51942.cbor`).

## Ruled out with evidence — do not re-investigate

- **Block decoding.** bean decodes a real w32 block byte-perfectly. Probed `BlockView.decode` against
  the upstream fixture `ouroboros-consensus-cardano/test/cardano-test/leios-fork/
  block-67555-70c34f39-original.cbor` @ `6dc84b8fe`: era 8, blockNo 67555, slot 1657673,
  `isNonSegregatedDijkstra=true`, and **computedBodyHash == header.bodyHash**. The envelope did change
  to `[8,[header,body]]` (inner arity 2) but bean already handles it.
- **ChainSync header decoding.** bean decodes both the w27 and w32 N2N `Header_Dijkstra` goldens
  identically and correctly (`eraIndex=7`, parsed, correct fields).
- **Header field count.** `array(12)` header_body in **both** pins; bean's positional read of the
  first 10 fields tolerates the extra two.
- **Stale local state.** A full `db/leios` wipe alone did not help.
- **The `HEADER_CRYPTO … slot 0 … issuer 747aca09…` line is cause 1, not a parse bug** (re-confirmed
  2026-08-20). `747aca09f322d2dfc56243b839e2d573ab92287684e5e37d66ec0f87` is the *genuine* issuer of
  the live chain's block 0 — `Blake2b224(c38b7183…ff7f8f)`, its real `issuer_vkey` — and slot 0 is
  its real slot; the node simply never got past the first header, so every line looks identical.
  Probed against the live block-0 header: with η₀ = `735d3f9f…` all three σ-independent checks pass
  (`ocert.verify=true`, `Sum6Kes.verify(keyPeriod=0)=true`, `SodiumVrf.verify` output matches the
  carried `9daa3de2…`). A constant issuer + slot 0 is a *stuck follower*, not a mis-parse.
- **The chain's era index changes from 6 to 7 mid-chain and that is fine.** Blocks 0…4328
  (slots 0…86406, i.e. through epoch 3) are served with header era index **6** and block arm **7**
  (Conway) yet already carry the **12-field** Leios `header_body` and `protocol_version [12,0]`;
  from block 4329 / slot 86407 (the epoch-4 boundary) they are era **7** / arm **8** (Dijkstra).
  bean parses both correctly and the fetched bodies hash to their committed `block_body_hash` in
  both ranges (checked on blocks 0 and 1). Do not "fix" the era registry for this.

## Method notes (these cost time — read before the next one)

- **A CBOR structure diff is not a decode test.** I "proved" a block-envelope RCA from a structure
  diff and a two-minute decode probe refuted it. Probe recipe:
  ```bash
  CP=$(find . -path '*/build/classes/java/main' -type d | tr '\n' ':')
  BC=$(find ~/.gradle -name 'bcprov*.jar' | head -1)   # Blake2b needs BouncyCastle
  nix develop -c javac -cp "$CP" -d /tmp/probe Probe.java
  nix develop -c java  -cp "/tmp/probe:$CP$BC" Probe
  ```
- **Make the node tell you.** `-Dcardano.bean.header.diag=true` prints
  `opcertOk / cryptoOk / σ / η / snap / headerEpoch / settledFrontier` and named the failing check in
  one run, after a lot of fruitless inference. A throwaway non-producer instance (own `--db-dir`,
  own `--listen`) gets it without touching the live producer. On a snapshot-less net it needs
  `--producer` for the from-genesis seed.
- **Never deploy one jar across a package split** (`io.iohk` → `io.iog`, and since the 2026-11-12
  rename `io.iog` → `com.zw3rk.bean`). At the time darwin-2 bundles were `io.iohk` and master built
  `io.iog`; master now builds `com.zw3rk.bean`. Swapping a single jar produced
  `NoClassDefFoundError: io/iog/.../RelayHealthCheck$Host` and crash-looped the producer. Replace the
  **whole** `lib/` with one consistent build, keeping a `lib.bak-<ts>` for rollback.
- `timeout(1)` does not exist on macOS; `python3` is broken on darwin-2.

## Still open

- **Task #47** — BLS vote key. w32 builds the committee from BLS keys in `PoolDistr` and requires
  `--shelley-bls-key`; bean's derived key was deleted upstream (`49bb070ef`). bean can follow but
  cannot vote. bean's on-chain `leios_key` decode (96B pubkey + 48B possession proof) is already
  correct. Partial implementation committed (`c5a646bab`, gate `cardano.bean.leios.w32.enforce`,
  default false). **Blocker for the next step:** bean's `PoolDistribution.PoolStake` carries no BLS
  key — that is upstream's breaking change ("PoolDistr now carries the per-pool BLS keys") not yet
  mirrored. `LeiosBlsStake.fromRegistration` is the bridge, tested, but **has no call site**; join
  `poolDistributionForEpoch` with `ledger.snapshot().poolParams()` to build it.

### Two corrections established while implementing #47 — read before touching Leios voting

**The vote wire did NOT change in w32.** `LeiosVoterId` → `LeiosSeatId` and `encodeSigDSIGN` →
`encodeFixedSized` read like a wire break in the diff, but the deleted `encodeLeiosVoterId` was
already `encodeWord16 idx`, and `encodeSigDSIGN = encodeBytes . rawSerialiseSigDSIGN` while
`encodeFixedSized = encodeBytes . rawEncodeFixedSized` — byte-identical for a fixed-size signature.
Proven empirically: bean's **existing, unmodified** codec round-trips upstream's real golden
`ouroboros-consensus-cardano/golden/cardano/leios/LeiosVote` (88 bytes) byte-for-byte. The vote
shape is `[ bytes32 announcing-RB-hash, word16 seat, bytes48 compressed-G1-sig ]`.

**The proof-of-possession has TWO incompatible forms and using the wrong one fails silently.**
bean's existing `makeLeiosPop` produces the CIP-0164 **96-byte** `mu1‖mu2`. What goes on-chain in
`leios_key` is cardano-base's **48-byte** `createPossessionProofDSIGN` = `signDSIGN minSigPoPDST
(compressed 96-byte vkey) sk`. Registering the 96-byte form makes the network drop the pool to
**keyless**: bean would appear seated and never cast a verifiable vote, with no error anywhere. A
test pins this.

**Method note.** Three times this session a CBOR/type diff was read as a behaviour change and was
wrong (block envelope; header field count; this vote wire). Each was settled in minutes by decoding
or round-tripping a **real artifact**. Diff first to find candidates, then prove with bytes.
- Re-registration of the 20 pools with a `leios_key`, faucet funding, delegation — see
  `lode/runbooks/musashi-w32-refund-and-delegate.md`.
