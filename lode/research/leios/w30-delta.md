---
type: Research
title: "Leios prototype-2026w30 delta — pool_params leios_key, announcement payload, certify+announce"
date: 2026-07-27
---

# prototype-2026w30 delta — what changed since bean's w27/w28 pin

> **Supersedes nothing.** This is the *incremental* delta on top of
> [respin-wire-2026-07.md](respin-wire-2026-07.md) (the w27/w28 wire), which remains the
> authoritative description of the vote / certificate / EB / RB formats. **Those formats are
> UNCHANGED at w30** — the whole `LeiosDemoTypes.hs` diff over the range is +9/−1 lines.

## Source pins — what "w30" is

Today is ISO week 2026-W30. The week-30 cut is `IntersectMBO/cardano-node@leios-prototype`
`7002fd09162b438b963536b960c6cd42bef022a3` — *"Update SRPs to include bls key registration"*,
2026-07-24. Its `cabal.project` re-pins:

| dependency | bean's w27/w28 pin | w30 |
|---|---|---|
| `ouroboros-consensus` | `e013c2003` | `e790deca7` (branch tip `0acc63c84` at time of writing) |
| `cardano-ledger` | `9edd1c664` | **`fb8d6f8a8`** |
| `cardano-api` | `28e2f4f08` | `cc4dfe715` |
| `cardano-cli` | `97a1258f9` | `2377354ca` |

`cardano-node --version` still reports `11.1.0.164`; the published Musashi getting-started guide
still advertises `prototype-2026w27` binaries and **lags** — the SRP bump is the authority.

---

## 1. `pool_params` gains an optional `leios_key` — DECODE-BREAKING for bean

Ledger commit `e1bdd8b49` ("Add `LeiosKey` to `StakePoolParams` and `StakePoolState`"), merged as
`fb8d6f8a8` (PR #5940).

### Wire

`eras/dijkstra/impl/cddl/data/dijkstra.cddl`:

```cddl
pool_registration_cert = (3, pool_params)

pool_params =
  (   operator       : pool_keyhash
  ,   vrf_keyhash    : vrf_keyhash
  , ? leios_key      : leios_key/ nil     ; NEW — position 3
  ,   pledge         : coin
  ,   cost           : coin
  ,   margin         : unit_interval
  ,   reward_account : reward_account
  ,   pool_owners    : set<addr_keyhash>
  ,   relays         : [* relay]
  ,   pool_metadata  : pool_metadata/ nil
  )

leios_key = [leios_pubkey : bytes .size 96, leios_possessionproof : bytes .size 48]
```

Semantics, from `withStakePoolParamsFlatEncoding` / `decodeStakePoolParamsFlat`
(`libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs`):

- **Gated on protocol version ≥ 12** — Dijkstra / Musashi only. Conway (pv-11) is byte-unchanged,
  so preview / preprod / mainnet are unaffected.
- The encoder **omits the slot entirely** when the key is absent. The flattened
  `pool_registration` cert array is therefore **10 elements** (tag + 9 params) or **11**
  (tag + 10). `nil` is *accepted* by the decoder but **never emitted**.
- The decoder peeks the token at position 3:
  - `TypeListLen` / `TypeListLen64` / `TypeListLenIndef` ⇒ a `leios_key`, slot consumed;
  - `TypeNull` ⇒ absent, slot still consumed (array length 11);
  - anything else (i.e. the `pledge` uint) ⇒ field absent, array length 10.
- `StakePoolParams` lost its `CBORGroup`-derived instances (`e19df063a`) because the group length
  is now version-dependent; `EncCBOR PoolCert` moved to `cardano-ledger-conformance` (`76845a180`).

### What is *not* enforced yet

- **The ledger does not validate the possession proof.** There is no `sppLeiosKey` reference in
  any era's STS rules — only in the state/serialisation layer, the canonical-state namespace, and
  test generators.
- **Consensus does not use the on-chain key.** `getLeiosCommittee` still derives each pool's
  signing key from its pool-id hash (the upstream `FIXME: REMOVE THIS`); the only `sppLeiosKey`
  occurrences in `ouroboros-consensus@leios-prototype` are two testlib sites setting `SNothing`.
  KleioScan's `bls_key: null` therefore persists until that flips.

⇒ **Registering the key is forward-compatibility prep. Decoding it is urgent.**

### Where bean breaks

All four sites read/write `pool_params` **positionally**, hard-assuming exactly 9 params:

| site | what it does | failure mode |
|---|---|---|
| `ledger-conway/…/StakeDelegationCerts.java:482` | `case 3` → `long pledge = r.readUInt()` immediately after `vrf` | `CborException` when position 3 is a 2-element array; the metadata index test `(read + 8) < n` is also off by one |
| `ledger-conway/…/ConwayTx.java:585` | `case 3` witness path, same `r.readUInt()`; then `skipItems(r, rest - 9)` | same throw, then reader desync across the remaining certs |
| `node-app/…/localclient/StakingQueryCodec.java:333` | `writeArrayHeader(9)` for the `GetStakePoolParams` / `GetPoolState` replies | byte-exactness vs a stock cardano-node breaks for any pool carrying a leios key |
| ⚠️ **unverified locally** | the exact `EncCBOR` shape upstream emits for `LeiosKey` | the pinned `cardano-ledger` checkout predates the Leios prototype branch, so `withStakePoolParamsFlatEncoding` could not be read directly. bean re-emits the **verbatim registration bytes**, which is byte-exact for anything upstream itself encoded; a pool that registered a non-canonical (e.g. indefinite-length) key would diverge from a node that re-encodes canonically. No such registration is known — confirm against `fb8d6f8a8` when it is available |
| `bean-wallet/…/reg/PoolRegistration.java:138` | `writeArrayHeader(10)` for `[3, …9 params]` | bean cannot register a BLS key for any of its 20 magic-164 pools |

`PoolParameters` (the record) has no field for it, and `SnapshotLoader.loadPoolParameters` /
the canonical-state `StakePoolState` decode changed upstream too.

Both broken decoders sit on the **live fold path** — `LedgerStateTracker.java:311/321` calls
`ConwayTx.decodeBody` and `StakeDelegationCerts.fromTxBody` for Dijkstra blocks as well. The first
pv-12 pool-registration tx carrying a leios key that lands on Musashi will throw inside the block
that contains it.

### Producing a valid `leios_key`, when we get there

- `leios_pubkey` — compressed **G2**, 96 bytes, `BLS12381MinSigDSIGN`
  (`rawSerialiseVerKeyDSIGN`).
- `leios_possessionproof` — compressed **G1**, 48 bytes:
  `createPossessionProofDSIGN ctx sk = signDSIGN ctx (rawEncodeFixedSized vk) sk`
  (`cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs`), with
  `ctx = minSigPoPDST = BLS12381SignContext (Just "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_") Nothing`.
  I.e. **a plain BLS signature over the 96-byte compressed verification-key bytes**, the same DST
  bean already uses for demo-wire votes, **no augmentation**; the infinity point is rejected on
  decode.
- ⚠️ This is **not** bean's existing `BlsVote.makeLeiosPop`, which is the CIP-0164 reference
  `make_pop`: 96 bytes of `mu1 ‖ mu2`, `mu1` signed with augmentation `"PoP"` over the
  **192-byte uncompressed** key. A separate 48-byte function is needed. bean already has every
  blst primitive required (`Bls12381`, `BlsVote.signLeios` under the same DST).
- CLI equivalent: `cardano-cli … stake-pool registration-certificate --bls-signing-key-file`
  (`cardano-cli@848ac0233`, `cardano-api` `blsSigningKeyToLeiosKey`). Key envelope type
  `BlsSigningKey_…`; bech32 prefixes `bls_sk` / `bls_vk`.

---

## 2. `MsgLeiosBlockAnnouncement` payload `()` → `Header blk`

Consensus PR #2142 (`ad268a260`, merged `b71bd2c89`). The LeiosNotify key-1 handler went from

```haskell
MsgLeiosBlockAnnouncement{} -> error "Demo does not send EB announcements!"
```

to accept-and-trace (logging the header's `Point`, `headerContainsLeiosCert`, and
`headerLeiosAnnouncement`). The protocol type parameter changed from `()` to `Header blk`
throughout `Handlers`.

Nobody sends it yet — the change exists so PR #2132 can be exercised on the testnet without
constant disconnections. But bean's decoder still expects the **pre-respin** payload:

```java
// network-protocols/…/leios/demo/DemoLeiosNotify.java:187
case 1 -> {
  r.readArrayLen();          // [ebHash, ebSize]
  byte[] ebHash = r.readBytes();
  long ebSize = r.readUInt();
  …
}
```

A real serialised header here throws. Latent today, cheap to harden (accept-and-ignore, mirroring
upstream).

---

## 3. Forge now certifies **AND** announces

`9e80abe7e` ("leios: forge blocks that certify AND announce") — this is PR #2105, which
[respin-wire-2026-07.md](respin-wire-2026-07.md) recorded as an *open draft*. The w28
**cert XOR announce** rule is gone. When the forge loop decides to certify a previously-announced
EB, it builds the freshly-announced EB's transactions against the ledger state **after** the
certified EB is applied, so they stay valid at apply time. `5da83ab06` adds a ThreadNet assertion
that blocks do both.

bean pins the XOR rule (`consensus/…/ForgeLoop.java:915`, `:1010`). Practically harmless for
bean's own forge — bean announces no EB pre-#115, so a bean certifying block trivially never does
both. The action item is on the **validate** side: bean must not reject, or mis-attribute, an
inbound RB that carries a certificate *and* a non-nil `leios_announcement` in header field 11.

---

## 4. Dijkstra tx-list framing / body-hash mangling — bean is already aligned

Ledger issue [#5937](https://github.com/IntersectMBO/cardano-ledger/issues/5937) ("Stop using
`EncCBORGroup` for `BlockBody` in Dijkstra era", open). Upstream nodes were converting a
**definite**-length tx sequence to **indefinite** between receiving `MsgBlock` and writing it to
disk, then serving those bytes onward — so the body no longer hashed to the header's committed
`hbBodyHash` and syncs got stuck.

Two workarounds landed (`b1094a0a7`, PR #2140):

- `3ebaa3862` — `Ouroboros/Consensus/Cardano/LeiosWibble.hs`: on the block-fetch path, detect a
  mishapen Dijkstra block purely from its own contents (rewrite the tx sequence to definite; accept
  iff the rewrite reproduces the committed hash) and de-mangle it, so a patched node stays
  connected to unpatched upstreams.
- `66dfe76f8` — stop mangling on the way in, so the node stops *emitting* the bad framing.

**bean already handles this.** `network-protocols/…/blockfetch/DijkstraNonSegregatedBody.java`
implements accept-either verification (`bodyHashMatches`: verbatim first, then the definite
rewrite) and explicitly cites nfrisby's `LeiosWibble`; `Framing.DEFINITE` is the produce framing
and `bodyMatchingCommitment` heals a reframed body. No change needed. Keep accept-either until the
convention converges across implementations; the single-mode `Framing` values remain as
tighteners for afterwards.

---

## 5. Everything else — internal, no bean action

- `ae97ad941` — resolve EB closures by `EbHash` instead of `LeiosPoint` (DB API only, no wire change).
- `0acc63c84` (#2144) — fix EB diffusion of already-complete closures; `49aa53bec` notifies
  `AcquiredEBTxs` when a complete closure is inserted; SQLite `LeiosDb` single-row checks and
  prepared complete-EB scans.
- `b74cc5bf5` — `LeiosFetch` uses `FreshestLast` while the wall clock is beyond the forecast range.
- `7a8d200ee` — cap `LeiosKernelMsg` for `LeiosFetchLogic` outstanding/offerings.
- A large `CallTrace`-based forge refactor (`ad120102c` … `a7fa6b6f6`) — instrumentation and
  restructuring only.

Vote shape, vote preimage, DST, committee construction, `voter_id` ordering, τ = 3/4, certificate
bitfield/aggregate layout, EB map encoding and `eb_size` formula, and the 12-field header /
4-element non-segwit body are **all unchanged from w28**.

---

## Suggested order of work

1. ~~Make both `pool_registration` cert decoders length-tolerant and peek-based
   (`StakeDelegationCerts`, `ConwayTx`), with positive/negative tests and a regression for an
   11-element pv-12 cert.~~ **DONE** — `PoolParameters.readOptionalLeiosKey` (peek-based, was
   `skipOptionalLeiosKey`) + `Regression_w30_pool_params_leios_key`.
2. ~~Add `Optional<LeiosKey>` to `PoolParameters` and thread it through `StakingQueryCodec`
   (9-or-10 element `StakePoolParams` at pv ≥ 12).~~ **DONE** — captured as
   `PoolParameters.rawLeiosKey` (the verbatim slot bytes, like `rawRelays`/`rawMetadata`, so no
   guess is made about upstream's encoder shape), re-emitted by `StakingQueryCodec.writeStakePool`
   between `vrf_keyhash` and `pledge`, and persisted by `LedgerStateCheckpointCodec` v4 (the
   pool-params entry is 8 elements without a key and 9 with, so v2/v3 checkpoints still decode) —
   otherwise a restart would silently downgrade a key-bearing pool's reply back to 9 elements.
3. Add the 48-byte ledger possession proof to `BlsVote` and the `leios_key` slot to
   `bean-wallet`'s `PoolRegistration`. **Not in this repository** — `bean-wallet` is outside the
   retained zw3rk node boundary; only the `BlsVote` half is in scope here, and it is a *produce*-side
   concern (registering a key), not a decode/serve one.
4. Harden `DemoLeiosNotify` key 1 to accept-and-ignore an arbitrary payload. **Open.**
5. Drop the cert-XOR-announce assumption on bean's validate side. **Open.**

## Open / unverified

- Whether any pv-12 pool registration carrying a `leios_key` has landed on magic-164 yet. The node
  SRP bump is 2026-07-24; the relays must be redeployed before one can appear. **Check before
  assuming bean's current follow is safe.**
- Whether the Musashi relays actually run w30 (the same "which release is deployed" gap
  [respin-wire-2026-07.md](respin-wire-2026-07.md) §UNCONFIRMED records for w27/w28).
- What PR #2132 does once it lands — it is the reason the announcement payload changed.
