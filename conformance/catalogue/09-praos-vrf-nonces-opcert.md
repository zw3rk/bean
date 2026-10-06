# Praos / TPraos conformance edge cases — leader election, nonces, opcerts, KES, header validation

Scope: `ouroboros-consensus/ouroboros-consensus-protocol/src/**`,
`cardano-ledger/libs/cardano-protocol{,-tpraos}/**`, `cardano-ledger/libs/non-integral/**`,
plus the consensus/ledger glue that decides header validity
(`ouroboros-consensus-cardano/src/shelley/**`, `Cardano/Ledger/Chain.hs`, `Rules/Bbody.hs`).

Repo roots referenced below (all read-only):
- `ol/` = `/Users/angerman/Projects/iohk/ouroboros-consensus`
- `cl/` = `/Users/angerman/Projects/iohk/cardano-ledger`
- `cb/` = `/Users/angerman/Projects/iohk/cardano-base`
- `cn/` = `/Users/angerman/Projects/iohk/cardano-node`

Hash constants used throughout: `HASH = Blake2b_256` (`cl/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:119`),
`VRF StandardCrypto = PraosVRF` (IETF draft-03 ECVRF: 32-byte vkey, **64-byte output**, 80-byte proof)
and `KES StandardCrypto = Sum6KES Ed25519DSIGN Blake2b_256`
(`cl/libs/cardano-protocol/src/Cardano/Protocol/Crypto.hs:47`).

A faithful executable model of the ledger's fixed-point arithmetic (used to derive the numeric
vectors below) was written to
`/private/tmp/claude-501/-Users-angerman-Projects-iohk-cardano-node/deb92e59-3ca5-45a2-9616-049e4b9e32d4/scratchpad/fixedpoint.py`.
It reproduces `mkNonceFromNumber 1` byte-for-byte against committed golden data (see PRA-13), which
cross-validates the hash/serialisation model.

---

### PRA-01: The leader check is a fixed-point Taylor comparison, not `1 - (1-f)^sigma`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the fixed-point Taylor comparison *is* the leader verdict, so any other arithmetic accepts or rejects blocks the network does not.
- **Applies to**: TPraos and Praos, all eras, all protocol versions
- **Behaviour**: `checkLeaderNatValue bn sigma f` never evaluates `1-(1-f)^sigma`. It computes, in
  `FixedPoint = Data.Fixed.Fixed E34` (34 decimal digits, resolution `10^34`):
  `c = activeSlotLog f` (a *stored* integer, see PRA-02);
  `recip_q = fromRational (certNatMax % (certNatMax - certNat))`;
  `x = -(fromRational sigma) * c`;
  then `taylorExpCmp 3 recip_q x`. `BELOW` ⇒ leader, `ABOVE` ⇒ not leader, `MaxReached` ⇒ not leader.
  Mathematically this decides `1/(1-p) < e^x` with `p = certNat/certNatMax`, but every quantity is a
  34-digit fixed-point number and every operation rounds a specific way.
- **Naive-implementation trap**: writing `double p = certNat / 2^n; return p < 1 - Math.pow(1-f, sigma);`
  or even a correctly-rounded `BigDecimal` version of the same closed form. Both differ from the
  Haskell answer inside a window of ~1.8e-24 relative (exact-math version) or ~1e-16 relative (double
  version) around the threshold, and the double version additionally cannot represent `certNat` at all
  (it is up to 2^512).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380`
  ```haskell
  checkLeaderNatValue bn σ f =
    if activeSlotVal f == maxBound
      then True
      else case taylorExpCmp 3 recip_q x of
        ABOVE _ _ -> False
        BELOW _ _ -> True
        MaxReached _ -> False
  ```
- **Consequence if wrong**: chain divergence — a block accepted by one implementation and rejected as
  `VRFLeaderValueTooBig` by the other; also silent loss/creation of forging opportunities.
- **Test vector** (Praos/Babbage+, `certNatMax = 2^256`, `f = 1/20`, `sigma = 1/1000`):
  - `certNat = 0x00035c895f38dbf790b5d2d04e005a769eff1e0a5310f4bb9d5aa111c0c53e5b`
    (= 5939205398991530234381696422225651352369740341546874764426561457582587483) ⇒ **BELOW (leader)**, 7 iterations.
  - `certNat = 0x...c53e5c` (that value + 1) ⇒ **ABOVE (not leader)**, 7 iterations.
  - Exact real-number arithmetic gives `floor(2^256 * (1-(19/20)^(1/1000))) =
    5939205398991530234381685543859922839726631303833192181444069811438729092`, i.e. exact math says
    *both* values are non-leading. Any implementation that is "mathematically correct" fails this vector.
  - Ground truth: `cabal repl cardano-protocol` then
    `checkLeaderNatValue (assertBoundedNatural (2^256) <certNat>) (1%1000) (mkActiveSlotCoeff (unsafeBoundRational (1%20)))`.
- **Existing golden data**: NONE for the boundary. Statistical/property tests only:
  `cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:146-219`,
  `cl/libs/non-integral/test/Tests/Cardano/Ledger/NonIntegral.hs:112-119`.

---

### PRA-02: `activeSlotLog` is `floor(10^34 * ln'(1-f))` where `ln'` is the ledger's own continued fraction
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the error magnitude is 9.4e8 ulps, not 9.4e26; both stored constants hold
- **Deviation**: MUST-INHERIT — the stored `ln'` constant is an input to every leader check, and a more accurate logarithm elects a different schedule.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: `mkActiveSlotCoeff` stores an `Integer` = `floor (fpPrecision * ln' (1 - f))`, where
  `ln'` is the `Cardano.Ledger.NonIntegral` continued-fraction logarithm evaluated *in `Fixed E34`*,
  not `Prelude.log`. `activeSlotLog f = fromIntegral thatInteger / fpPrecision`, which in `Fixed E34`
  is exactly `MkFixed thatInteger` (the multiply/divide by `fpPrecision` cancel exactly).
  For mainnet `f = 1/20` the stored integer is
  `-512932943875505334261962382072846` (i.e. `-0.0512932943875505334261962382072846`), whereas the true
  `ln(0.95) = -0.05129329438755053342619614425468724...`. **The ledger constant is wrong in the 26th
  decimal and that wrong value is consensus.**
  The error comes from `exp'`/`taylorExp` truncating at `eps = 1e-24`
  (e.g. the ledger's `exp' 1 = 2.7182818284590452353602874043083282`, true `e = 2.71828182845904523536028747135266...`,
  a difference of 670 443 342 ulps).
  **Consumer map** (there is no second precision anywhere): `ln'` is used only by `mkActiveSlotCoeff`
  (`cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:143` import, `:755` use); the stored
  integer is read back only by `activeSlotLog` (`BaseTypes.hs:761-762`), whose sole consumer is
  `checkLeaderNatValue` (`cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:395`),
  reached from `cl/libs/cardano-protocol-tpraos/.../Rules/Overlay.hs:213`,
  `cl/libs/cardano-protocol-tpraos/.../API.hs:634`, `ol/.../Protocol/Praos.hs:553,599` and
  `ol/.../Protocol/TPraos.hs:445`. The only other floating-point path in this area is the `Double` `**`
  in `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/PoolRank.hs:126-132`, which feeds `NonMyopic`
  only (RWD-44) and never a leader decision.
- **Naive-implementation trap**: `BigDecimal.valueOf(Math.log(1 - f))` or `MathContext`-based `ln`.
  Both give `-512932943875505334261961442546873` (the exact floor of `10^34 * ln 0.95`, where
  `ln 0.95 = -0.051293294387550533426196144254687238...`) — that is
  **939 525 973 ulps away (≈9.4e8 ulps, ≈9.4e-26 absolute)**, i.e. the ledger value first departs from
  the true value in the 26th decimal. (An earlier revision of this entry said "9.4e26 ulps"; that was
  wrong by the ulp scale.)
- **Evidence**: `cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:742`
  ```haskell
  mkActiveSlotCoeff v =
    ActiveSlotCoeff
      { unActiveSlotVal = v
      , unActiveSlotLog =
          if v == maxBound then 0
          else floor (fpPrecision * ln' ((1 :: FixedPoint) - fromRational (unboundRational v)))
      }
  ```
  and `cl/libs/non-integral/src/Cardano/Ledger/NonIntegral.hs:162-182` (`ln'`, `splitLn`, `exp'`, `taylorExp`).
- **Consequence if wrong**: chain divergence near the leader threshold; a systematic bias in the whole
  leader schedule if the error is large.
- **Test vector**: `unActiveSlotLog` (ledger value vs the exact floor an arbitrary-precision `ln`
  would produce — the pair is the discriminator):
  - `f = 1/20`  → `-512932943875505334261962382072846`   (exact floor `-512932943875505334261961442546873`)
  - `f = 1/10`  → `-1053605156578263012275011457218206`  (exact floor `-1053605156578263012275009808393128`)
  - `f = 1/2`   → `-6931471805599453094172321354910343`  (exact floor `-6931471805599453094172321214581766`)
  - `f = 1`     → `0` (special-cased)
  Ground truth: `unActiveSlotLog (mkActiveSlotCoeff (unsafeBoundRational (1%20)))` in GHCi, or the
  `fixedpoint.py` model. The reimplementation must port `ln'`/`exp'`/`lncf`/`cf`/`findE` literally.
- **Existing golden data**: NONE (no committed vector for `unActiveSlotLog`).

---

### PRA-03: Every `FixedPoint` operation rounds toward **negative infinity**, not toward zero
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the floor-versus-truncate disagreement window is ~1.16e43 VRF values, not ~1.16e19
- **Deviation**: MUST-INHERIT — the rounding direction moves the leader threshold, so every header straddling it changes acceptance.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: `FixedPoint = Data.Fixed.Fixed E34`. GHC's instances are
  `(MkFixed a) * (MkFixed b) = MkFixed (div (a*b) res)` and
  `(MkFixed a) / (MkFixed b) = MkFixed (div (a*res) b)` and
  `fromRational r = MkFixed (floor (r * res))`. `div`/`floor` round toward −∞, so **negative
  intermediates round away from zero**. This matters directly in `x = -fromRational σ * c`, which
  parses as `negate (fromRational σ * c)` (unary minus is precedence 6, `*` is 7) — the multiply is
  done on the *negative* `c` and then negated.
- **Naive-implementation trap**: Java `BigDecimal.multiply(...).setScale(34, RoundingMode.DOWN)` (or
  `HALF_UP`, or long arithmetic with `/`, which truncates toward zero in Java) instead of
  `Math.floorDiv`. One ulp difference here moves the leader boundary.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:400`
  ```haskell
    x = -fromRational σ * c
  ```
  (GHC `Data.Fixed` `Num`/`Fractional` instances define `*` and `/` via `div`.)
- **Consequence if wrong**: chain divergence.
- **Test vector**: `f = 1/20`, `sigma = 1/1000`.
  `fromRational sigma = MkFixed 10^31`; `c = MkFixed (-512932943875505334261962382072846)`.
  Correct: `x = MkFixed 512932943875505334261962382073` (= `0.0000512932943875505334261962382073`).
  Truncate-toward-zero gives `MkFixed 512932943875505334261962382072`, which moves the leader boundary
  from `5939205398991530234381696422225651352369740341546874764426561457582587483` to
  `5939205398991530234381696422214073331256625160504424715773463757413339070` —
  a deterministic disagreement window of exactly
  `11578021113115181042450048653097700169248413` ≈ **1.16e43** VRF values (≈2^143; relative width
  1e-34 of `certNatMax = 2^256`, i.e. one ulp of the 34-digit threshold). One `FixedPoint` ulp in `x`
  is 1e-34 of the threshold, and that is the whole window. (An earlier revision of this entry said
  ~1.16e19; that understated the window by 24 orders of magnitude.)
  Note this floor direction is the one the code has; RWD-45's earlier "truncates toward zero" wording
  contradicted it and has been corrected to agree with this finding.
- **Existing golden data**: NONE.

---

### PRA-04: `taylorExpCmp 3` early-exit error band; `MaxReached` fails closed
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the early-exit band and the fail-closed `MaxReached` are the leader answer itself, not an optimisation of it.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: The loop keeps `err` (the next Taylor term), `acc` (partial sum), `divisor`. Per
  iteration: `divisor' = divisor+1`, `nextX = err`, `err' = (err*x)/divisor'`, `acc' = acc + nextX`,
  `errorTerm = abs (err' * boundX)` with `boundX = 3`. Decisions:
  `cmp >= acc' + errorTerm → ABOVE`; `cmp < acc' - errorTerm → BELOW`; else iterate up to `maxN = 1000`
  and then `MaxReached`. Note the initial state is `go 1000 0 x 1 1` (`err = x`, `acc = 1`,
  `divisor = 1`), so the first `acc'` is `1 + x`. `MaxReached` is mapped to **not leader**.
- **Naive-implementation trap**: summing a fixed number of Taylor terms, or using a different error
  bound / a `<=` instead of `<`, or mapping `MaxReached` to "leader". Also: the accumulator is the
  *comparison* value, so once decided the loop stops — the number of iterations is data-dependent and
  the intermediate roundings depend on how many terms were summed.
- **Evidence**: `cl/libs/non-integral/src/Cardano/Ledger/NonIntegral.hs:196`
  ```haskell
  taylorExpCmp boundX cmp x = go 1000 0 x 1 1
    where
      go maxN n err acc divisor
        | maxN == n = MaxReached n
        | cmp >= acc' + errorTerm = ABOVE acc' (n + 1)
        | cmp < acc' - errorTerm = BELOW acc' (n + 1)
        | otherwise = go maxN (n + 1) err' acc' divisor'
  ```
- **Consequence if wrong**: valid block rejected / invalid block accepted.
- **Test vector**: with `f=1/20, sigma=1/1000`, `recip_q = 1.0000512946099110675129211999024013` ⇒
  `BELOW` at iteration 7; `recip_q = ...024014` ⇒ `ABOVE` at iteration 7. Ground truth:
  `taylorExpCmp 3 (1.0000512946099110675129211999024013 :: FixedPoint) 0.0000512932943875505334261962382073`.
- **Existing golden data**: property tests only, `cl/libs/non-integral/test/Tests/Cardano/Ledger/NonIntegral.hs:106-119`.

---

### PRA-05: `f == 1` short-circuits to "always leader", even with zero stake
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — on an `f = 1` network this short-circuit is the whole acceptance rule for a header.
- **Applies to**: TPraos and Praos; only reachable on test networks (mainnet `f = 0.05`)
- **Behaviour**: `checkLeaderNatValue` returns `True` unconditionally when
  `activeSlotVal f == maxBound` (i.e. `f == 1/1`), because `ln(1-f)` is undefined. It does **not**
  look at `sigma` or at the VRF value; `sigma = 0` with `f = 1` still yields `True`.
  Correspondingly `mkActiveSlotCoeff` stores `unActiveSlotLog = 0` for `f == 1`.
- **Naive-implementation trap**: computing `1 - (1-1)^0 = 1 - 1 = 0` and concluding "never leader"
  for `sigma = 0`, or throwing on `log(0)`.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388`
  ```haskell
    if activeSlotVal f == maxBound
      then -- ... we let the VRF leader check always succeed.
        True
  ```
- **Consequence if wrong**: test networks with `f = 1` diverge; ledger conformance tests fail.
- **Test vector**: `checkLeaderValue (mkTestOutputVRF 0) (1%2) (mkActiveSlotCoeff 1) == True`
  (this exact case is a committed unit test); additionally `sigma = 0, certNat = 0, f = 1` ⇒ `True`,
  while `sigma = 0, certNat = 0, f = 1/20` ⇒ `False`.
- **Existing golden data**: `cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:130-136`
  (`testVRFCheckWithActiveSlotCoeffOne`).

---

### PRA-06: `sigma == 0` yields `ABOVE` because `recip_q >= 1 == acc'` (`>=`, not `>`)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `>=` is what makes a zero-stake issuer never lead; loosening it accepts blocks the network rejects.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: With `sigma = 0`, `x = 0`, so on the first iteration `err' = 0`, `errorTerm = 0`,
  `acc' = 1`. `recip_q = certNatMax/(certNatMax-certNat) >= 1` always, so `cmp >= acc' + 0` holds and
  the result is `ABOVE` (not leader) — including the degenerate `certNat = 0` case where `recip_q = 1`
  exactly. The decision hinges on `>=` rather than `>`.
- **Naive-implementation trap**: implementing the comparison as `cmp > acc' + errorTerm`, which makes
  a zero-stake pool with a zero VRF value a leader.
- **Evidence**: `cl/libs/non-integral/src/Cardano/Ledger/NonIntegral.hs:201`
  ```haskell
        | cmp >= acc' + errorTerm = ABOVE acc' (n + 1)
  ```
- **Consequence if wrong**: invalid block accepted (unregistered/zero-stake issuer).
- **Test vector**: `certNat = 0`, `certNatMax = 2^256`, `sigma = 0`, `f = 1/20` ⇒ `False`.
  Also asserted by the property "With a stake of 0, cannot lead"
  (`cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:153-155`).
- **Existing golden data**: same file.

---

### PRA-07: `certNatMax` is 2^512 in TPraos but 2^256 in Praos
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `certNatMax` scales every leader value, so the wrong bound elects a different set of blocks in one protocol family.
- **Applies to**: TPraos (Shelley–Alonzo) vs Praos (Babbage+)
- **Behaviour**:
  - TPraos: `checkLeaderValue certVRF σ f` uses `certNat = getOutputVRFNatural certVRF` (big-endian
    unsigned of the **64-byte** raw VRF output) and `certNatMax = 2^(8*64) = 2^512`.
  - Praos: `vrfLeaderValue` uses `certNat = bytesToNatural (hashToBytes (blake2b256 ("L" <> vrfOutput)))`
    (**32 bytes**) and `certNatMax = 2^(8*32) = 2^256`.
  Both are big-endian unsigned (`bytesToNatural`, `cb/cardano-crypto-class/src/Cardano/Crypto/Util.hs:123`).
- **Naive-implementation trap**: reusing one normalisation constant for both protocols, or using
  `2^n - 1` as the divisor (the code divides by `2^n`, so `p` is in `[0, 1)` and never reaches 1).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:344`
  ```haskell
  checkLeaderValue certVRF σ f =
    checkLeaderNatValue (assertBoundedNatural certNatMax (VRF.getOutputVRFNatural certVRF)) σ f
    where certNatMax = (2 :: Natural) ^ (8 * VRF.sizeOutputVRF certVRF)
  ```
  and `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:114`
  ```haskell
  vrfLeaderValue p cvrf =
    assertBoundedNatural ((2 :: Natural) ^ (8 * hashSize (Proxy @HASH)))
      (bytesToNatural . hashToBytes $ hashVRF p SVRFLeader cvrf)
  ```
- **Consequence if wrong**: total divergence of the leader schedule in one of the two protocol families.
- **Test vector**: VRF output = `000102...3f` (64 bytes `0x00..0x3f`).
  TPraos `certNat = int(bytes,'big')`; Praos `certNat =
  0x5ac759eb0e7c23c36ce750660cfef3fc461f3d973202b094b7e45d435adc30ab`
  = 41060379530922644769937137305613421138016001788085101095142105769850366079147.
- **Existing golden data**: NONE.

---

### PRA-08: TPraos evaluates the VRF **twice** with two different seeds; Praos evaluates it once
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — evaluating the VRF once where TPraos evaluates it twice rejects every Shelley–Alonzo header.
- **Applies to**: TPraos (Shelley–Alonzo) vs Praos (Babbage+)
- **Behaviour**:
  - TPraos header carries two `CertifiedVRF`s: `bheaderEta` (seed `mkSeed seedEta slot eta0`) and
    `bheaderL` (seed `mkSeed seedL slot eta0`). Validation verifies **both** proofs, then applies the
    leader check to `bheaderL`'s output; the nonce contribution comes from `bheaderEta`'s output.
  - Praos header carries a single `hbVrfRes` over `mkInputVRF slot eta0`; leader value and nonce
    contribution are derived from that one output by domain-separated hashing (PRA-10).
- **Naive-implementation trap**: assuming the two schemes share a seed derivation, or forgetting that
  the TPraos leader VRF is verified against `seedL` (not `seedEta`).
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:172`
  ```haskell
  vrfChecks eta0 bhb = do
    unless (VRF.verifyCertified () vrfK (mkSeed seedEta slot eta0) (coerce $ bheaderEta bhb))
      (throwError $ VRFKeyBadNonce seedEta slot eta0 (coerce $ bheaderEta bhb))
    unless (VRF.verifyCertified () vrfK (mkSeed seedL slot eta0) (coerce $ bheaderL bhb))
      (throwError $ VRFKeyBadLeaderValue seedL slot eta0 (coerce $ bheaderL bhb))
  ```
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:593-600`.
- **Consequence if wrong**: valid block rejected / invalid block accepted.
- **Test vector**: see PRA-09 for the seeds.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Shelley`
  (15-element body, two `vrf_cert`s) vs `.../Header_Babbage` (10-element body, one `vrf_cert`).

---

### PRA-09: `mkSeed` / `mkInputVRF` byte preimage — and `NeutralNonce` contributes **nothing**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the seed preimage is the byte string the VRF proof is verified against; any other framing rejects every block.
- **Applies to**: TPraos (`mkSeed`) and Praos (`mkInputVRF`), all eras
- **Behaviour**: Both build the same inner preimage:
  `preimage = be64(slotNo) || (nonce == NeutralNonce ? "" : 32-byte nonce hash)`
  (8 or **40** bytes — a neutral nonce shortens the preimage, it does **not** contribute 32 zero bytes),
  then `inner = blake2b256(preimage)`.
  - `mkInputVRF slot eta0 = inner` (32 bytes). Its `SignableRepresentation` is those raw 32 bytes.
  - `mkSeed uc slot eta0 = uc_hash XOR inner` (bytewise XOR over 32 bytes) where `uc` is `seedEta`
    or `seedL`; if `uc == NeutralNonce` the XOR step is skipped. Its `SignableRepresentation` is the
    raw 32 bytes of the XOR result.
  `runByteBuilder (8 + 32)` is only a buffer size hint (`cl/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:103`).
- **Naive-implementation trap**: (a) padding a neutral nonce to 32 zero bytes; (b) little-endian slot;
  (c) CBOR-encoding the slot instead of a raw 8-byte big-endian integer; (d) hashing the XOR result
  again instead of XOR-ing the constant into the digest; (e) feeding the CBOR of the seed to the VRF
  instead of the raw 32 bytes.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:418`
  ```haskell
  mkSeed ucNonce (SlotNo slot) eNonce =
    Seed . (case ucNonce of NeutralNonce -> id; Nonce h -> Hash.xor (Hash.castHash h))
      . Hash.castHash . Hash.hashWith id . runByteBuilder (8 + 32)
      $ BS.word64BE slot
        <> (case eNonce of NeutralNonce -> mempty; Nonce h -> BS.byteStringCopy (Hash.hashToBytes h))
  ```
  `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:69` is the identical builder without the XOR.
- **Consequence if wrong**: every VRF proof fails to verify ⇒ every block rejected; cannot forge.
- **Test vector** (`slot = 42`, `eta0 = Nonce 1e39d102e52bfe9a37ef5e415f5da5f40c83465aa4c7d013f43c95f79f2f969f`):
  - preimage = `000000000000002a1e39d102e52bfe9a37ef5e415f5da5f40c83465aa4c7d013f43c95f79f2f969f`
  - `mkInputVRF` = `84cf4a082ffa7dc949c50355bf52f56437491a2e2711541978f69a5109fed260`
  - `mkSeed seedEta` = `052b3011c948e6c32c7c5a42dd9ca427da79ca08394c70ba58e1c80162de233c`
  - `mkSeed seedL`   = `9612406252f45fe3de576ef58589af135f9a06e9e2d3e9715017d02c2c04e800`
  - `mkInputVRF 42 NeutralNonce`: preimage = `000000000000002a` (8 bytes) ⇒
    `f3b5159bfc1a0af693fd21af8c8f3ffb8a71be9b236a3383e96f8339606ba32b`
  Ground truth: `hashToBytes . unInputVRF $ mkInputVRF 42 (Nonce …)` in GHCi.
- **Existing golden data**: NONE (no committed seed vectors).

---

### PRA-10: Praos domain separation is a **single ASCII byte** prefix, `"L"` (0x4C) / `"N"` (0x4E)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the one-byte domain tag feeds both the leader value and the nonce, so it decides acceptance now and the epoch nonce later.
- **Applies to**: Praos only (Babbage+)
- **Behaviour**: `hashVRF use certVRF = blake2b256 (tag <> getOutputVRFBytes (certifiedOutput certVRF))`
  where `tag = "L"` for the leader value and `"N"` for the nonce value. The VRF output is the raw
  64 bytes (not the proof, not CBOR). Then:
  - `vrfLeaderValue = bytesToNatural (blake2b256 ("L" || out64))`  — **one** hash.
  - `vrfNonceValue  = Nonce (blake2b256 (blake2b256 ("N" || out64)))` — **two** hashes; the comment in
    the source explicitly flags the double hashing as intentional.
- **Naive-implementation trap**: using a longer/UTF-8/length-prefixed tag; hashing the whole
  `CertifiedVRF` (output+proof); applying only one hash for the nonce (which is the natural reading of
  "range extension"); or reusing the TPraos `mkNonceFromOutputVRF` on the Praos output.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:105`
  ```haskell
        SVRFLeader -> castHash $ hashWith id $ "L" <> vrfOutputAsBytes
        SVRFNonce -> castHash $ hashWith id $ "N" <> vrfOutputAsBytes
  ```
  and `:121-134`
  ```haskell
  vrfNonceValue p =
    -- The double hashing below is perhaps a little confusing. ...
    Nonce . castHash . hashWith id . hashToBytes . hashVRF p SVRFNonce
  ```
- **Consequence if wrong**: chain divergence (wrong leader value ⇒ wrong acceptance; wrong nonce ⇒
  wrong epoch nonce a few epochs later, then total divergence).
- **Test vector** (VRF output = the 64 bytes `00 01 … 3f`):
  - `blake2b256("L"||out) = 5ac759eb0e7c23c36ce750660cfef3fc461f3d973202b094b7e45d435adc30ab`
  - `blake2b256("N"||out) = b1b5e04a37194304fe4c9b17730fc9c66eba188ceda47a566fe41c6515ac47c0`
  - `vrfNonceValue = blake2b256(that) = b19e65495ab5916dcb696eef8173ebe40aec344a1a4f627d64c8fd0738399248`
  - (for contrast) TPraos `mkNonceFromOutputVRF out = 10d8e6d534b00939843fe9dcc4dae48cdf008f6b8b2b82b156f5404d874887f5`
- **Existing golden data**: NONE.

---

### PRA-11: TPraos nonce contribution is `blake2b256(rawVRFOutput)` with no tag
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the nonce contribution becomes the epoch nonce every later leader check is computed against.
- **Applies to**: TPraos (Shelley–Alonzo)
- **Behaviour**: `bnonce bhb = mkNonceFromOutputVRF (certifiedOutput (bheaderEta bhb))` and
  `mkNonceFromOutputVRF = Nonce . castHash . hashWith VRF.getOutputVRFBytes`, i.e. exactly
  `blake2b256` of the 64 raw output bytes — no domain tag, no double hash. This is the `eta` fed into
  `UPDN`.
- **Naive-implementation trap**: reusing the Praos `"N"`-tagged double hash, or using the leader VRF
  output.
- **Evidence**: `cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:615`
  ```haskell
  mkNonceFromOutputVRF =
    Nonce . (castHash :: Hash Blake2b_256 (VRF.OutputVRF v) -> Hash Blake2b_256 Nonce)
      . hashWith VRF.getOutputVRFBytes
  ```
  used at `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:465`.
- **Consequence if wrong**: chain divergence at the next epoch boundary.
- **Test vector**: see PRA-10 last line.
- **Existing golden data**: NONE.

---

### PRA-12: `⭒` is `blake2b256(a || b)` with `NeutralNonce` as a two-sided identity; the operator is left-associative
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — nonce combination is a hash preimage; a different associativity or identity gives a different epoch nonce and a total fork.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**:
  ```
  Nonce a ⭒ Nonce b = Nonce (blake2b256 (hashToBytes a <> hashToBytes b))   -- 64-byte preimage
  x ⭒ NeutralNonce = x
  NeutralNonce ⭒ x = x
  ```
  There is no fixity declaration for `⭒`, so it defaults to `infixl 9`: `a ⭒ b ⭒ c` is `(a ⭒ b) ⭒ c`.
  This matters for the TPraos epoch nonce `ηc ⭒ ηh ⭒ extraEntropy` (PRA-16/PRA-19).
- **Naive-implementation trap**: XOR-ing nonces; treating `NeutralNonce` as 32 zero bytes and hashing;
  right-associating the three-way combine; hashing a CBOR encoding of the pair.
- **Evidence**: `cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:606`
  ```haskell
  (⭒) :: Nonce -> Nonce -> Nonce
  Nonce a ⭒ Nonce b = Nonce . castHash $ hashWith id (hashToBytes a <> hashToBytes b)
  x ⭒ NeutralNonce = x
  NeutralNonce ⭒ x = x
  ```
- **Consequence if wrong**: chain divergence at the first epoch boundary.
- **Test vector**: `a = 8928aae63c84d87ea098564d1e03ad813f107add474e56aedd286349c0c03ea4`,
  `b = 6e5c1f45cbaf19f94230ba3501c378a5335af71a331b5b5aed62792332288dc3` ⇒
  `a ⭒ b = 43145816c4f1efa1c8bda6dc342028e63cec088c591dfebac0ef70b4825b3c71`.
  Also `a ⭒ NeutralNonce = a` and `NeutralNonce ⭒ NeutralNonce = NeutralNonce`.
- **Existing golden data**: NONE for `⭒` itself; nonce CBOR appears in
  `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_*`.

---

### PRA-13: `seedEta` / `seedL` constants (and their derivation `mkNonceFromNumber`)
- **Severity**: CONSENSUS-CRITICAL (re-graded from INTEROP by review 2026-09-03: a wrong constant
  makes every TPraos VRF proof fail, which is chain-level, not interop)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the seed constants are preimage bytes of every TPraos VRF input.
- **Applies to**: TPraos only (Praos has no universal constants)
- **Behaviour**: `seedEta = mkNonceFromNumber 0`, `seedL = mkNonceFromNumber 1`, where
  `mkNonceFromNumber = Nonce . castHash . hashWith (BSL.toStrict . runPut . putWord64be)` —
  `blake2b256` of the **8-byte big-endian** encoding of the number.
  Concretely:
  - `seedEta = 81e47a19e6b29b0a65b9591762ce5143ed30d0261e5d24a3201752506b20f15c`
  - `seedL   = 12dd0a6a7d0e222a97926da03adb5a7768d31cc7c5c2bd6828e14a7d25fa3a60`
  The same function seeds the initial `UPDN`/`TICKN` state in the ledger STS (`mkNonceFromNumber 0`).
- **Naive-implementation trap**: hashing the ASCII "0"/"1", a minimal-length integer encoding, or a
  CBOR uint.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:404-408`
  ```haskell
  seedEta :: Nonce
  seedEta = mkNonceFromNumber 0
  seedL :: Nonce
  seedL = mkNonceFromNumber 1
  ```
  and `cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:622-626`.
- **Consequence if wrong**: all TPraos VRF proofs fail ⇒ every Shelley–Alonzo block rejected.
- **Test vector**: the two hex values above. **Cross-validated**: `12dd0a6a7d0e222a97926da03adb5a7768d31cc7c5c2bd6828e14a7d25fa3a60`
  appears verbatim as the nonce value in the committed golden
  `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_Shelley` (and `_Babbage`, `_Conway`),
  where the test fixture uses `mkNonceFromNumber 1` as the initial nonce.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_{Shelley,Babbage,Conway,…}`.

---

### PRA-14: The **candidate-nonce freeze** window is 3k/f up to and including Babbage and 4k/f from Conway — three different fields share the name "(randomness) stabilisation window"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the freeze window picks which headers enter the epoch nonce, and every subsequent leader check depends on it.
- **Applies to**: era-gated, and *only* the candidate-nonce freeze. Shelley–Alonzo (TPraos `UPDN`) and
  Babbage (Praos) freeze at **3k/f**; Conway and Dijkstra freeze at **4k/f**. The reward-update start
  (`RUPD`) is **4k/f in every era including Babbage** — see RWD-28, which this finding supersedes on
  that point.
- **Behaviour**: Three distinct fields carry near-identical names. Naming one of them "the
  stabilisation window" and wiring it to every consumer is the single easiest way to get this wrong;
  each has exactly one relevant reader:

  | field | value | set at | read by |
  |---|---|---|---|
  | `Globals.stabilityWindow` | `computeStabilityWindow k f = ceiling (3k/f)` | `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:786-787` (ledger `Globals`, every era) and `ol/.../Protocol/TPraos.hs:417` (TPraos consensus `Globals`) | the **TPraos candidate-nonce freeze** (`Updn.hs:64,72`); the MIR deadline (`Deleg.hs:439`, RWD-42); genesis-delegation activation (`Deleg.hs:344`); the point of no return, doubled (`Slot.hs:106-115`); the ledger-view forecast range (`SupportsProtocol.hs:117,127`, PRA-39) |
  | `Globals.randomnessStabilisationWindow` | `computeRandomnessStabilisationWindow k f = ceiling (4k/f)` | `Genesis.hs:788-789` and `TPraos.hs:418` — **every era, no Babbage exception** | **`RUPD` only** (`cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:112`) |
  | `PraosParams.praosRandomnessStabilisationWindow` | 4k/f in the shared `praosParams`, **overridden to 3k/f for Babbage only** | `ol/.../Cardano/Node.hs:720-725` (shared); `Node.hs:818-828` (Babbage override, field at `:824-827`); Conway `Node.hs:845-847` and Dijkstra `Node.hs:864-866` take `praosParams` unchanged | **the Praos candidate-nonce freeze only** (`ol/.../Protocol/Praos.hs:519`) |

  Per era, then:

  | era | candidate-nonce freeze | `RUPD` start | MIR deadline / forecast / point of no return |
  |---|---|---|---|
  | Shelley, Allegra, Mary, Alonzo (TPraos) | **3k/f** (`Globals.stabilityWindow`) | 4k/f | 3k/f (doubled for the point of no return) |
  | Babbage (Praos) | **3k/f** (`PraosParams` override) | 4k/f | 3k/f |
  | Conway, Dijkstra (Praos) | **4k/f** | 4k/f | 3k/f |

  For mainnet (`k = 2160`, `f = 1/20`): 3k/f = **129600**, 4k/f = **172800**.
- **Naive-implementation trap**: deriving one window from `k` and `f` and using it everywhere; using
  4k/f for the TPraos nonce freeze because the ledger `Globals` has a 4k/f field of a similar name (the
  nonce code never reads it); or letting the Babbage `PraosParams` override move the `RUPD` start,
  which it cannot, because it does not touch `Globals`. The Babbage exception is documented in the
  source as "erratum 17.3 in the Shelley ledger specs".
- **Evidence**: `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:818-828`
  (`:816` is the type signature; the assignment is the field at `:824-827`)
  ```haskell
  partialConsensusConfigBabbage =
    praosParams
      { -- For Praos in Babbage (just as in all TPraos eras) we use the
        -- smaller (3k/f vs 4k/f slots) stability window here for
        -- backwards-compatibility. See erratum 17.3 in the Shelley ledger specs
        praosRandomnessStabilisationWindow =
          SL.computeStabilityWindow (SL.unNonZero $ SL.sgSecurityParam genesisShelley) …
      }
  ```
  plus the shared default at `Node.hs:720-725`,
  `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-35`,
  `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:786-789`,
  `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:64`,
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519`
  and `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:112`.
- **Consequence if wrong**: the candidate nonce freezes at the wrong slot ⇒ a different epoch nonce ⇒
  total chain divergence one epoch later. Babbage folds 43 200 more slots (12 h) of headers into the
  epoch nonce than Conway does.
- **Test vector**: mainnet, epoch length 432000, epoch `e` first slot `S`, next epoch first slot
  `S+432000`. Last slot at which the candidate nonce is still updated:
  Shelley–Babbage `S + 432000 - 129600 - 1 = S + 302399`;
  Conway+ `S + 432000 - 172800 - 1 = S + 259199`.
  Concretely for epoch 208 (`S = 4492800`): **4795199** under 3k/f versus **4751999** under 4k/f.
  The `RUPD` start is unaffected by the era: the first pulse is always at `S + 172801`
  (4665601 for epoch 208), and forced completion from `S + 345601`.
- **Existing golden data**: NONE.

---

### PRA-15: Candidate-nonce freeze predicate is `slot + W < firstSlotNextEpoch` (strict `<`)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the strict `<` decides whether one more header is folded into the epoch nonce.
- **Applies to**: TPraos (`UPDN`) and Praos (`reupdateChainDepState`)
- **Behaviour**: The evolving nonce is updated on *every* header: `etaV' = etaV ⭒ eta`.
  The candidate nonce is set to the *new* evolving nonce iff `slot +* Duration W < firstSlotNextEpoch`,
  otherwise it keeps its old value. `firstSlotNextEpoch = epochInfoFirst ei (currentEpoch + 1)` —
  computed from the *header's* slot, not from the tick target. `(+*)` is plain `Word64` addition
  (`cl/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:59`), so it can overflow for absurd inputs.
- **Naive-implementation trap**: `<=`; or comparing against `lastSlotOfEpoch`; or freezing based on
  the *ticked* slot rather than the block's slot; or freezing the evolving nonce too.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:516`
  ```haskell
        , praosStateEvolvingNonce = newEvolvingNonce
        , praosStateCandidateNonce =
            if slot +* Duration praosRandomnessStabilisationWindow < firstSlotNextEpoch
              then newEvolvingNonce
              else praosStateCandidateNonce cs
  ```
  and `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:69-74`
  ```haskell
    UpdnState (eta_v ⭒ eta)
      (if s +* Duration sp < firstSlotNextEpoch then eta_v ⭒ eta else eta_c)
  ```
- **Consequence if wrong**: wrong epoch nonce ⇒ chain divergence.
- **Test vector**: mainnet Conway, `firstSlotNextEpoch = 432000`, `W = 172800`.
  Header at slot `259199` ⇒ candidate updated (259199+172800 = 431999 < 432000).
  Header at slot `259200` ⇒ candidate **not** updated (432000 < 432000 is false).
- **Existing golden data**: NONE.

---

### PRA-16: The epoch nonce mixes in a "previous epoch block hash" nonce that lags a **full epoch**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the test vector's epoch is 209, not 208
- **Deviation**: MUST-INHERIT — the lagged block-hash nonce is a term of the epoch nonce.
- **Applies to**: TPraos (`TICKN`) and Praos (`tickChainDepState`), all eras
- **Behaviour**: `TICKN`'s state is `TicknState { epochNonce, prevHashNonce }`. On a new epoch:
  ```
  epochNonce'    = ηc ⭒ ηh ⭒ extraEntropy      -- ηh is the *state's* prevHashNonce (previous boundary)
  prevHashNonce' = ηph                          -- ηph is the environment's csLabNonce (now)
  ```
  So the hash-nonce folded into the epoch nonce at the `e → e+1` boundary is the one captured at the
  `e-1 → e` boundary. Praos mirrors this exactly with `praosStateLastEpochBlockNonce`.
- **Naive-implementation trap**: reading the spec sentence "the previous epoch's last block header
  hash" and using the *current* boundary's value (one epoch too fresh). This is by far the easiest
  place to be off by one epoch.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Tickn.hs:72`
  ```haskell
  tickTransition = do
    TRC (TicknEnv extraEntropy ηc ηph, st@(TicknState _ ηh), newEpoch) <- judgmentContext
    pure $ if newEpoch
      then TicknState { ticknStateEpochNonce = ηc ⭒ ηh ⭒ extraEntropy, ticknStatePrevHashNonce = ηph }
      else st
  ```
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:457-469`
  ```haskell
            st { praosStateEpochNonce = praosStateCandidateNonce st ⭒ praosStateLastEpochBlockNonce st
               , praosStatePreviousEpochNonce = praosStateEpochNonce st
               , praosStateLastEpochBlockNonce = praosStateLabNonce st }
  ```
  The Agda spec agrees: `ol/docs/agda-spec/src/Spec/TickNonce.lagda:88`
  (`⟦ ηc , ηph ⟧ᵗᵉ ⊢ ⟦ η₀ , ηh ⟧ᵗˢ ⇀⦇ true ,TICKN⦈ ⟦ ηc ⋆ ηh , ηph ⟧ᵗˢ`).
- **Consequence if wrong**: chain divergence at the second epoch boundary after genesis/hard fork.
- **Test vector**: with `extraEntropy = NeutralNonce` and `ηh = NeutralNonce` (the state right after
  the Byron→Shelley translation), the first epoch nonce `TICKN` produces is exactly the candidate
  nonce (`x ⭒ NeutralNonce = x`). That first `TICKN` new-epoch transition happens at the boundary
  **into epoch 209**, so the value to check against is **epoch 209's** nonce: it must equal the
  candidate nonce frozen during epoch 208. Epoch **208**'s own nonce is not produced by `TICKN` at
  all — it is the genesis-hash nonce installed by the Byron→Shelley translation
  (`ol/.../Cardano/CanHardFork.hs:360-370`, PRA-42).
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_*`
  (the `TicknState` / `PraosState` nonce fields are visible in the CBOR).

---

### PRA-17: `labNonce` is the nonce of the **prev-hash field** of the last applied header, not the header's own hash
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `labNonce` is a term of the epoch nonce, so hashing the header itself instead diverges at the next boundary.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: On every header application, `csLabNonce` / `praosStateLabNonce` is set to
  `prevHashToNonce (bheaderPrev bhb)` — the hash of the header's **predecessor**, taken straight out of
  the header body. Combined with PRA-16, the value that eventually lands in the epoch nonce is the
  header hash of the block *before* the last block of the epoch before last.
- **Naive-implementation trap**: computing `hashHeaderToNonce (bhHash currentHeader)` — i.e. hashing
  the block you just applied — which is the intuitive reading of "last applied block nonce".
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:563`
  (the enclosing lambda starts at `:560`)
  ```haskell
        ( \newPrtclState -> cs { csProtocol = newPrtclState
                               , csLabNonce = prevHashToNonce (bheaderPrev . bhbody $ bh) } )
  ```
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:516`
  (`praosStateLabNonce = prevHashToNonce (Views.hvPrevHash b)`).
- **Consequence if wrong**: chain divergence at an epoch boundary.
- **Test vector**: apply header `B` whose `prev_hash` field is
  `bb30a42c1e62f0afda5f0a4e8a562f7a13a24cea00ee81917b86b89e801314aa` (from the committed golden
  `Header_Shelley`/`Header_Babbage`); the resulting `labNonce` must be
  `Nonce bb30a42c1e62f0afda5f0a4e8a562f7a13a24cea00ee81917b86b89e801314aa` (an unchanged cast, see PRA-30),
  **not** `blake2b256` of the header `B`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`.

---

### PRA-18: `prevHashToNonce GenesisHash = NeutralNonce` (not a hash of anything)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the genesis case fixes the first epoch nonce of a fresh chain.
- **Applies to**: TPraos and Praos; only reachable for the very first Shelley block
- **Behaviour**: `PrevHash` is `GenesisHash | BlockHash HashHeader`; `GenesisHash` is CBOR `null`
  (`encodeNull`). `prevHashToNonce GenesisHash = NeutralNonce`, whose `⭒` behaviour is the identity.
  The source comment explains that this only happens when starting Shelley from genesis and the first
  block lands in a later epoch.
- **Naive-implementation trap**: mapping the genesis prev-hash to 32 zero bytes and then hashing it,
  which produces a different (non-identity) nonce.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:286`
  ```haskell
  prevHashToNonce = \case
    GenesisHash -> NeutralNonce -- This case can only happen when starting Shelley from genesis, …
    BlockHash ph -> hashHeaderToNonce ph
  ```
- **Consequence if wrong**: wrong epoch nonce at the start of a fresh chain (affects testnets/devnets).
- **Test vector**: header body element 3 = CBOR `f6` (null) ⇒ `labNonce = NeutralNonce`
  (CBOR `81 00`). Compare against `ChainDepState_*` goldens which contain `8100` for neutral nonces.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_Babbage`
  (contains `8100 8100` for two neutral-nonce fields).

---

### PRA-19: `extraEntropy` is folded into the epoch nonce in TPraos but is **gone** in Praos
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — whether extra entropy is folded in changes the epoch nonce for every epoch that set it.
- **Applies to**: era-gated. Shelley–Alonzo: `epochNonce = ηc ⭒ ηh ⭒ extraEntropy`. Babbage+: `epochNonce = candidate ⭒ lastEpochBlockNonce` (no third term).
- **Behaviour**: `extraEntropy` (protocol parameter `d`-era `ppExtraEntropyL`) is a `Nonce` that is
  combined last (left-associated, PRA-12). From Babbage the parameter no longer exists
  (`hkdExtraEntropyL = notSupportedInThisEraL`) and the ledger view field is literally an `error`
  thunk; the Praos tick simply omits it.
- **Naive-implementation trap**: keeping a three-way combine in Praos with a hard-coded
  `NeutralNonce` is harmless, but *dropping* it from TPraos is not. Because `x ⭒ NeutralNonce = x`,
  the omission is invisible for every epoch in which `extraEntropy` is neutral — which is the
  genesis value (`cn/configuration/cardano/mainnet-shelley-genesis.json`:
  `"extraEntropy": {"tag": "NeutralNonce"}`) and therefore the value in almost all test fixtures. It
  becomes a hard divergence in any epoch where a governance update set a real nonce. Conversely,
  applying it in Babbage+ would diverge. Note also that `extraEntropy` is read from the *forecast
  ledger view* (`tplvExtraEntropy`), i.e. the value in force at the epoch boundary being ticked.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Tickn.hs:78`
  (`ticknStateEpochNonce = ηc ⭒ ηh ⭒ extraEntropy`) vs
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:461`
  (`praosStateEpochNonce = praosStateCandidateNonce st ⭒ praosStateLastEpochBlockNonce st`), and
  `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:211`
  ```haskell
        , lvExtraEntropy = error "Extra entropy is not set in the Babbage era"
  ```
  plus `cl/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:201` (`hkdExtraEntropyL = notSupportedInThisEraL`).
- **Consequence if wrong**: chain divergence for the epoch(s) in which extra entropy was set.
- **Test vector**: `ηc = a`, `ηh = b`, `ee = c` ⇒ TPraos epoch nonce `= blake2b256(blake2b256(a||b) || c)`.
  With `a`,`b` from PRA-12 and `c = blake2b256("c")`, the result must equal
  `blake2b256(43145816c4f1efa1c8bda6dc342028e63cec088c591dfebac0ef70b4825b3c71 || c)`.
- **Existing golden data**: NONE.

---

### PRA-20: `OCertSignable` is a raw 48-byte concatenation — no CBOR, no length prefixes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the 48-byte concatenation is what the opcert signature is verified over; any framing rejects every header.
- **Applies to**: TPraos and Praos, all eras (identical)
- **Behaviour**: The DSIGN (Ed25519) signature `ocertSigma` is over exactly
  ```
  rawSerialise(VerKeyKES)  (32 bytes for Sum6KES: it is a Blake2b_256 hash)
  || be64(ocertN)          (8 bytes, unsigned big-endian)
  || be64(ocertKESPeriod)  (8 bytes, unsigned big-endian; the field is a `Word`, widened to 64 bits)
  ```
  = 48 bytes, hashed by Ed25519 itself (no pre-hash by the caller).
- **Naive-implementation trap**: signing the CBOR of the opcert group (`[vkhot, n, period, …]`), using
  a 4-byte KES period, using little-endian, or including `ocertSigma` itself.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:141`
  ```haskell
  instance Crypto c => SignableRepresentation (OCertSignable c) where
    getSignableRepresentation (OCertSignable vk counter period) =
      runByteBuilder (fromIntegral $ fixedSize (Proxy @(VerKeyKES (KES c))) + 8 + 8)
        $ BS.byteStringCopy (rawEncodeFixedSized vk)
          <> BS.word64BE counter
          <> BS.word64BE (fromIntegral $ unKESPeriod period)
  ```
- **Consequence if wrong**: every opcert signature fails ⇒ `InvalidSignatureOCERT` for every block;
  cannot forge.
- **Test vector** (from the committed golden `Header_Babbage`, opcert = `[hotvkey, 0, 0, sigma]`):
  `hot_vkey = d298da3803eb9958f01c02e73f2410f2f9bb2ecbc346526b1b76772e1bdd7db5`, `n = 0`, `period = 0` ⇒
  preimage (48 bytes) =
  `d298da3803eb9958f01c02e73f2410f2f9bb2ecbc346526b1b76772e1bdd7db5` `0000000000000000` `0000000000000000`
  and `sigma = 940f8a3696847e4a238705bdd27a345086282067b9bc5cb7b69847ca8756085844d576f59ab056c169a504320cc1eab4c11fd529482b3c57da6fa96d44635b08`
  must verify under the issuer vkey `8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c`.
  It does verify over this preimage, and fails over a CBOR-shaped one and over one with a 4-byte
  period. **But it is endianness-blind**: with `n = 0` and `period = 0` all sixteen integer bytes are
  zero, so the little-endian preimage is byte-identical and verifies too. This golden therefore
  cannot discriminate byte order. A discriminating vector needs a non-zero counter and period —
  generate one with `cabal run … gen-header --generate 1`
  (`ol/ouroboros-consensus-cardano/src/unstable-cardano-tools/Cardano/Tools/Headers.hs:64-74`), record
  `hot_vkey`, `n = 1`, `period = 2`, `sigma` and the issuer key, and assert that
  `hot ‖ 0000000000000001 ‖ 0000000000000002` verifies while
  `hot ‖ 0100000000000000 ‖ 0200000000000000` does not.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_Babbage`
  (and `Header_Shelley` for the TPraos flat layout) — layout only; every committed `Header_*` golden
  has opcert `n = 0`, `period = 0` and so cannot test endianness.

---

### PRA-21: The "counter may only increase by one" rule exists in **Praos only**; TPraos enforces only `m <= n`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the counter rule is a header acceptance predicate that genuinely differs by protocol family, and must differ in Bean too.
- **Applies to**: era-gated. Shelley–Alonzo: only `m <= n`. Babbage+: `m <= n` **and** `n <= m + 1`.
- **Behaviour**:
  - TPraos `OCERT` rule: `m <= n ?! CounterTooSmallOCERT m n`. A block whose opcert counter jumps from
    3 to 99 is **valid** in Shelley–Alonzo.
  - Praos `doValidateKESSignature`: `m <= n ?! CounterTooSmallOCERT m n` **then**
    `n <= m + 1 ?! CounterOverIncrementedOCERT m n`.
- **Naive-implementation trap**: applying the Babbage+ rule retroactively to Shelley-era blocks when
  syncing from genesis (historical blocks would be rejected), or omitting it in Babbage+ (invalid
  block accepted).
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:101`
  ```haskell
    case currentIssueNo env cs hk of
      Nothing -> do failBecause $ NoCounterForKeyHashOCERT hk; pure cs
      Just m -> do m <= n ?! CounterTooSmallOCERT m n
                   pure (Map.insert hk n cs)
  ```
  vs `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:652-653`
  (the enclosing `case currentIssueNo of` is at `:648`)
  ```haskell
      Just m -> do
        m <= n ?! CounterTooSmallOCERT m n
        n <= m + 1 ?! CounterOverIncrementedOCERT m n
  ```
- **Consequence if wrong**: invalid block accepted (Babbage+) or valid historical block rejected (Shelley–Alonzo).
- **Test vector**: state counter `m = 10`. Header with `ocertN = 12`:
  Shelley/Alonzo ⇒ **valid**; Babbage/Conway ⇒ `CounterOverIncrementedOCERT 10 12`.
  Header with `ocertN = 9` ⇒ `CounterTooSmallOCERT 10 9` in both.
- **Existing golden data**: the `MutateCounterOver1` / `MutateCounterUnder` mutations in
  `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs:202-260`;
  generate a JSON sample with `cabal run … gen-header --generate N` (`ol/ouroboros-consensus-cardano/src/unstable-cardano-tools/Cardano/Tools/Headers.hs:64-74`).

---

### PRA-22: `currentIssueNo` defaults to `0` for a known issuer; TPraos also consults genesis delegates, Praos does not
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the default and the genesis-delegate lookup decide whether a first block from an issuer is accepted.
- **Applies to**: era-gated
- **Behaviour**: If the issuer key hash has no entry in the opcert-counter map, it is treated as `0`
  when the issuer is a **registered stake pool** (TPraos additionally: or a **genesis delegate**);
  otherwise the header fails with `NoCounterForKeyHashOCERT`.
  - TPraos `currentIssueNo (OCertEnv stPools genDelegs) cs hk`: checks `cs`, then `stPools`, then `genDelegs`.
  - Praos `doValidateKESSignature`: checks `ocertCounters`, then membership in the **pool distribution**
    only (there are no genesis delegates in Praos).
- **Naive-implementation trap**: defaulting an unknown issuer to `0` unconditionally (accepts blocks
  from unregistered issuers), or failing when the counter map is empty at the start of an era.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:74`
  ```haskell
  currentIssueNo (OCertEnv stPools genDelegs) cs hk
    | Map.member hk cs = Map.lookup hk cs
    | Set.member (coerceKeyRole hk) stPools = Just 0
    | Set.member (coerceKeyRole hk) genDelegs = Just 0
    | otherwise = Nothing
  ```
  vs `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:664`
  ```haskell
  currentIssueNo
    | r@Just{} <- Map.lookup hk ocertCounters = r
    | Map.member (coerceKeyRole hk) stakeDistribution = Just 0
    | otherwise = Nothing
  ```
  The TPraos `OCertEnv` is built in `Rules/Overlay.hs:276-280` from `Map.keysSet (unPoolDistr pd)` and
  `Set.map genDelegKeyHash (Map.elems genDelegs)`.
- **Consequence if wrong**: invalid block accepted, or the first block of a newly registered pool rejected.
- **Test vector**: empty counter map, issuer registered in `poolDistr`, `ocertN = 0` ⇒ valid;
  `ocertN = 1` ⇒ valid in TPraos, valid in Praos (`1 <= 0+1`); `ocertN = 2` ⇒ valid in TPraos,
  `CounterOverIncrementedOCERT 0 2` in Praos. Issuer absent from `poolDistr` ⇒ `NoCounterForKeyHashOCERT`.
- **Existing golden data**: NONE.

---

### PRA-23: Opcert KES window is `c0 <= kp` and `kp < c0 + MaxKESEvolutions` (strict), evolution `t = kp - c0`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — slot 12831999 is KES period 99, not 98
- **Deviation**: MUST-INHERIT — the window bounds and the evolution index decide whether the KES signature verifies at all.
- **Applies to**: TPraos and Praos (identical arithmetic)
- **Behaviour**: With `kp = slot div slotsPerKESPeriod` and `c0 = ocertKESPeriod`:
  1. `c0 <= kp` else `KESBeforeStartOCERT c0 kp`
  2. `kp < c0 + maxKESEvo` else `KESAfterEndOCERT kp c0 maxKESEvo` — so a certificate with
     `c0 = 100`, `maxKESEvo = 62` is valid for `kp ∈ [100, 161]` and invalid at `kp = 162`.
  3. `t = if kp >= c0 then kp - c0 else 0` (explicitly to avoid `Word` underflow; unreachable because
     of check 1, but the definition matters if you reorder the checks).
  Note `maxKESEvo` (mainnet 62) is **not** the KES scheme's `totalPeriodsKES` (64 for Sum6KES); the
  protocol window is deliberately narrower.
- **Naive-implementation trap**: `<=` in check 2 (accepts one period too many), or using
  `totalPeriodsKES` (64) instead of the genesis `maxKESEvolutions` (62), or computing `t` before
  check 1 with unsigned subtraction.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:636`
  ```haskell
    c0 <= kp ?! KESBeforeStartOCERT c0 kp
    kp_ < c0_ + fromIntegral praosMaxKESEvo ?! KESAfterEndOCERT kp c0 praosMaxKESEvo
    let t = if kp_ >= c0_ then kp_ - c0_ else 0
  ```
  identical to `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:86-97`.
- **Consequence if wrong**: valid block rejected at the last KES period, or an expired key accepted.
- **Test vector**: `slotsPerKESPeriod = 129600`, `maxKESEvo = 62`, `c0 = 100`.
  `slot = 20995199` ⇒ `kp = 161` ⇒ valid, `t = 61`.
  `slot = 20995200` ⇒ `kp = 162` ⇒ `KESAfterEndOCERT (KESPeriod 162) (KESPeriod 100) 62`.
  `slot = 12831999` ⇒ `kp = 99` (`129600 * 99 = 12830400 <= 12831999`) ⇒
  `KESBeforeStartOCERT (KESPeriod 100) (KESPeriod 99)`.
  For `kp = 98` use `slot = 12830399` ⇒ `KESBeforeStartOCERT (KESPeriod 100) (KESPeriod 98)`.
  (An earlier revision of this entry mapped slot 12831999 to period 98; that was off by one period.)
- **Existing golden data**: `MutateKESPeriod` / `MutateKESPeriodBefore` in
  `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs:177-201, 493-507`.

---

### PRA-24: KES period derivation is integer `div` of the slot, and `slotsPerKESPeriod == 0` is a hard error
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the KES period selects the evolution a header is verified at; only the reaction to a zero `slotsPerKESPeriod`, a config error reached before any block, is free.
- **Applies to**: TPraos and Praos
- **Behaviour**: `kesPeriod (SlotNo s) = KESPeriod (fromIntegral (s div slotsPerKESPeriod))`, with an
  explicit `error "kesPeriod: slots per KES period was set to zero"` guard. The same formula appears
  in `praosCheckCanForge`, `tpraosCheckCanForge`, and `verifyHeaderIntegrity` (three separate copies).
  The result is a `Word`; on the wire it is `uint .size 8`.
- **Naive-implementation trap**: rounding, or offsetting the period by an epoch/era start slot. KES
  periods are absolute from slot 0 of the *chain*, not per-era.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:130`
  ```haskell
  kesPeriod (SlotNo s) =
    asks slotsPerKESPeriod <&> \spkp ->
      if spkp == 0 then error "kesPeriod: slots per KES period was set to zero"
      else KESPeriod . fromIntegral $ s `div` spkp
  ```
  duplicated at `ol/.../Protocol/Praos.hs:659-662` and `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:88-90`.
- **Consequence if wrong**: cannot forge / all blocks rejected.
- **Test vector**: mainnet `slotsPerKESPeriod = 129600`. `slot 0 → 0`, `slot 129599 → 0`,
  `slot 129600 → 1`, `slot 4492800 → 34`.
- **Existing golden data**: NONE.

---

### PRA-25: `SumKES` binary-tree layout, sizes and verification recursion
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the Praos-era `Header_*` goldens' KES signatures verify at no evolution index
- **Deviation**: MUST-INHERIT — the binary-tree layout is the signature verification, so a different shape rejects every block.
- **Applies to**: both protocols; `KES StandardCrypto = Sum6KES Ed25519DSIGN Blake2b_256`
- **Behaviour**:
  - `SizeVerKeyKES (SumKES h d) = SizeHash h = 32`; `SizeSigKES (SumKES h d) = SizeSigKES d + 2*32`.
    Base `SingleKES Ed25519`: sig 64, vkey 32, `totalPeriodsKES = 1`.
    ⇒ Sum0..Sum6 signature sizes 64, 128, 192, 256, 320, 384, **448**; `totalPeriodsKES (Sum6) = 2^6 = 64`.
  - Wire layout of a `SigKES (SumKES h d)`: `rawSerialiseSigKES sigma || vk_0 (32) || vk_1 (32)`,
    applied recursively, so a Sum6 signature is
    `ed25519sig(64) || vk0^(0)(32) || vk1^(0)(32) || vk0^(1)(32) || vk1^(1)(32) || … || vk0^(5) || vk1^(5)`
    — the **innermost** signature first, then vkey pairs from the deepest level outwards.
    All twelve vkeys are 32 bytes, but they are not all the same *kind*: the first pair are raw
    Ed25519 verification keys, the other five pairs are `Blake2b_256` hashes.
  - `verifyKES ctxt (VerKeySumKES vk) t a (SigSumKES sigma vk_0 vk_1)`:
    reject if `hashPairOfVKeys (vk_0, vk_1) /= vk`; else recurse into `vk_0` with `t` when `t < T`,
    otherwise into `vk_1` with `t - T`, where `T = totalPeriodsKES (Proxy :: Proxy d)` (the *child's*
    total period count, i.e. 32 at the top level of Sum6).
- **Naive-implementation trap**: serialising the vkey pair before the signature; splitting the
  448-byte blob from the outside in; using `T = 2^level` counted from the wrong end; or verifying
  against `vk_1` when `t == T-1`.
- **Evidence**: `cb/cardano-crypto-class/src/Cardano/Crypto/KES/Sum.hs:182`
  ```haskell
  verifyKES ctxt (VerKeySumKES vk) t a (SigSumKES sigma vk_0 vk_1)
    | hashPairOfVKeys (vk_0, vk_1) /= vk = Left "Reject"
    | t < _T = verifyKES ctxt vk_0 t a sigma
    | otherwise = verifyKES ctxt vk_1 (t - _T) a sigma
    where _T = totalPeriodsKES (Proxy :: Proxy d)
  ```
  and `:196-214` (`SizeSigKES`, `rawSerialiseSigKES`), `:190` (`totalPeriodsKES _ = 2 * …`).
  Wire size confirmed by `cl/eras/conway/impl/cddl/data/conway.cddl:19` (`kes_signature = bytes .size 448`).
- **Consequence if wrong**: all KES signatures fail ⇒ every block rejected.
- **Test vector**: the layout is confirmed by the four **TPraos-era** goldens: `Header_Shelley`,
  `_Allegra`, `_Mary` and `_Alonzo` each carry a Sum6KES signature that verifies over their own
  544-byte body under the golden `hot_vkey` at evolution index **`t = 0`** — and only at `t = 0`.
  Flipping one bit of `protocol_version` breaks verification, which also demonstrates PRA-27.
  For the recursion, `t = 40` at Sum6: top-level `T = 32`, so recurse right with `t = 8`; Sum5
  `T = 16`, recurse left with `t = 8`; Sum4 `T = 8`, recurse right with `t = 0`; … — use a generated
  key for that path, since no committed golden exercises `t > 0`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_{Shelley,Allegra,Mary,Alonzo}`
  — valid Sum6KES signatures at `t = 0`; these are the positive vectors.
  **The Praos-era goldens `Header_{Babbage,Conway,Dijkstra}` are serialisation fixtures only: their
  448-byte KES signatures verify at no `t` in `[0,64)` over their own 397-byte bodies.** Their
  six-level vkey hash chain is internally consistent and their leaf key
  (`cc6a5ab5…30ac16`) is the same as the TPraos goldens', but the innermost Ed25519 signature does not
  verify. Use them for layout, and generate positive Praos vectors with `gen-header`
  (`ol/ouroboros-consensus-cardano/src/unstable-cardano-tools/Cardano/Tools/Headers.hs:64-74`).

---

### PRA-26: A `SumKES` verification key is `blake2b256(vk_0 || vk_1)`; `hashVerKeyKES` hashes it **again**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the double hash is the preimage of the key hash the opcert binds.
- **Applies to**: both protocols
- **Behaviour**: `VerKeyKES (SumKES h d) = Hash h (VerKeyKES d, VerKeyKES d)` with
  `hashPairOfVKeys = hashWith (\(a,b) -> rawSerialiseVerKeyKES a <> rawSerialiseVerKeyKES b)` —
  i.e. `blake2b256` of the 64-byte concatenation of the two children's raw serialisations.
  `rawSerialiseVerKeyKES` of a `SumKES` vkey is just those 32 hash bytes (so the opcert's `hot_vkey`
  field is already a hash). Separately, `hashVerKeyKES (VerKeySumKES vk) = castHash (hashWith hashToBytes vk)`
  applies a *second* hash — the source comment calls this out explicitly.
- **Naive-implementation trap**: using `hashVerKeyKES` (double-hashed) where the raw 32-byte vkey is
  required — in particular in the opcert signable preimage (PRA-20) and in the `SumKES` verification
  consistency check.
- **Evidence**: `cb/cardano-crypto-class/src/Cardano/Crypto/KES/Class.hs:601`
  ```haskell
  hashPairOfVKeys = hashWith $ \(a, b) -> rawSerialiseVerKeyKES a <> rawSerialiseVerKeyKES b
  ```
  and `cb/cardano-crypto-class/src/Cardano/Crypto/KES/Sum.hs:168-173`
  ```haskell
  -- The verification key in this scheme is actually a hash already
  -- however the type of hashVerKeyKES says the caller gets to choose … that's why we have to hash
  -- the hash here.
  hashVerKeyKES (VerKeySumKES vk) = castHash (hashWith hashToBytes vk)
  ```
- **Consequence if wrong**: all KES verifications fail.
- **Test vector**: `vk_0 = blake2b256("a")`, `vk_1 = blake2b256("b")` ⇒
  parent vkey `= 43145816c4f1efa1c8bda6dc342028e63cec088c591dfebac0ef70b4825b3c71`
  (same 64-byte-concat-then-hash construction as `⭒`, PRA-12), and
  `hashVerKeyKES` of that parent = `blake2b256(43145816…3c71)`.
- **Existing golden data**: NONE.

---

### PRA-27: The KES-signed bytes are the header body's CBOR **at the protocol major version declared inside that same header**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the signed bytes are chosen by a field inside the same header, so encoding at any other version fails every signature.
- **Applies to**: TPraos (`BHBody`) and Praos (`HeaderBody`)
- **Behaviour**: `getSignableRepresentation hb = serialize' (pvMajor (hbProtVer hb)) hb`. The encoder
  version is taken from the header's own `protocol_version` field, so the signed bytes are
  self-referential: change `protocol_version` and the signable representation changes (both because
  the field is part of the encoding and because the encoder version changes). The same version drives
  `mkMemoized` when a header is constructed locally.
- **Naive-implementation trap**: signing/verifying against a fixed encoder version, or against a
  canonical re-encoding rather than the version the header declares. Also: the signed bytes are a
  **re-encoding of the decoded body** (`serialize'` of the typed value), not the body sub-slice of
  the received bytes. The two are equal only for a canonical body (definite arrays, minimal integer
  heads, definite strings); a body that decodes but is not canonical (for example a `slot` with a
  nine-byte head, which `Word64` accepts) verifies upstream when signed over the canonical form.
  Bean (`HeaderValidator.kesSignatureValid`) accepts a signature over the canonical re-encoding
  (`PraosHeaderCodec.Header.canonicalBody`) **or** over the wire slice. The wire slice is wider
  than upstream and is kept until an oracle run against a Haskell node (a header with one
  non-minimal item signed over the canonical form, and one signed over its own wire bytes) shows
  whether upstream refuses it. Correction of an earlier text of this entry, which required the
  wire slice: the quoted `getSignableRepresentation` below says the opposite, and refusing the
  canonical form stalls a node on a block every Haskell node accepts (see PRA-29).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:170`
  ```haskell
  instance Crypto c => SignableRepresentation (BHBody c) where
    getSignableRepresentation bh = serialize' (pvMajor (bprotver bh)) bh
  ```
  and `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:119`
  ```haskell
    getSignableRepresentation hb = serialize' (pvMajor (hbProtVer hb)) hb
  ```
  plus `:160` (`Header body sig = mkMemoized (pvMajor (hbProtVer body)) $ HeaderRaw body sig`).
- **Consequence if wrong**: all KES signatures fail; or, subtly, a header whose declared version
  differs from the ledger's is accepted/rejected inconsistently.
- **Test vector**: `Header_Babbage` golden (849-byte header = `82` ‖ body ‖ `59 01c0` ‖ 448-byte sig):
  the KES-signed bytes are the **397**-byte slice `hdr[1 : 849-451]`, starting `8a 03 09 5820 bb30a4…`.
  For `Header_Shelley` (996-byte header) the signed slice is **544** bytes, starting `8f 03 09 5820 bb30a4…`.
  Both signatures are the trailing 448 bytes (`59 01c0` length prefix immediately before them).
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`.

---

### PRA-28: TPraos header body is a **flat 15-element** array; Praos header body is a **10-element** array with nested opcert/protver
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the array shapes decide whether a header decodes, and a header that does not decode is a header rejected.
- **Applies to**: era-gated (Shelley–Alonzo vs Babbage+)
- **Behaviour**:
  - TPraos `BHBody`: `encodeListLen (9 + listLen ocert + listLen protver)` = **15**, then the 9 scalar
    fields followed by the opcert's 4 fields and the protver's 2 fields spliced in **flat** (CBOR groups).
    Field order: blockNo, slot, prevHash, issuerVkey, vrfVkey, **nonce_vrf**, **leader_vrf**, bodySize,
    bodyHash, hotVkey, ocertN, kesPeriod, ocertSigma, pvMajor, pvMinor.
  - Praos `HeaderBody`: `encodeListLen 10`, with `hbOCert` encoded as a nested 4-element array
    (`CBORGroup` adds `encodeListLen 4`) and `hbProtVer` as a nested 2-element array; one `vrf_result`
    instead of two vrf certs.
  `vrf_cert = [bytes(64 output), bytes .size 80 (proof)]` in both.
- **Naive-implementation trap**: one decoder for both eras; assuming the opcert is always a nested
  array (it is a flat group in Shelley–Alonzo); or assuming `prev_hash` is always 32 bytes (it is
  `hash32 / nil`).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:175`
  ```haskell
    encCBOR bhBody =
      encodeListLen (9 + listLen (asProxy oc) + listLen (asProxy pv))
        <> encCBOR (bheaderBlockNo bhBody) <> … <> encCBORGroup oc <> encCBORGroup pv
  ```
  vs `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:192` (`encodeListLen 10`),
  and the CDDL: `cl/eras/shelley/impl/cddl/data/shelley.cddl:12-55` vs
  `cl/eras/conway/impl/cddl/data/conway.cddl:63-103`.
- **Consequence if wrong**: cannot decode headers at all for one era family.
- **Test vector**: committed goldens (era-index prefixed, tag-24 wrapped):
  `Header_Shelley` = `8201 d818 5903e4 82 8f 03 09 5820 bb30a4…` (996-byte header, `8f` = 15 elements);
  `Header_Babbage` = `8205 d818 590351 82 8a 03 09 5820 bb30a4…` (849-byte header, `8a` = 10 elements).
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_{Shelley,Allegra,Mary,Alonzo,Babbage,Conway,Dijkstra}`
  and `.../Block_*`.

---

### PRA-29: The header hash is `blake2b256` of the **original received** header CBOR, not of the body and not of a re-encoding
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the header hash is the chain's linkage and a nonce input, so re-encoding produces a different chain.
- **Applies to**: TPraos (`bhHash`) and Praos (`headerHash`)
- **Behaviour**: Both header types are `MemoBytes`-backed; `hashAnnotated = getMemoSafeHash` and
  `mkMemoBytesStrict` computes `makeHashWithExplicitProxys _ bs = SafeHash (castHash (hashWith originalBytes bs))`
  over the memoised bytes. For a decoded header those bytes are the exact wire slice (via the
  `Annotator` decoder), so **non-canonical CBOR is hashed as received**. `bhHash = HashHeader . extractHash . hashAnnotated`
  hashes the whole `[header_body, kes_signature]` array — the KES signature is inside the hash preimage.
- **Naive-implementation trap**: hashing only the header body; or decoding into a model and
  re-encoding before hashing (any encoder difference — indefinite-length arrays, non-minimal integer
  encodings — changes the block hash and therefore the whole chain).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:279`
  ```haskell
  bhHash :: BHeader c -> HashHeader
  bhHash = HashHeader . extractHash . hashAnnotated
  ```
  `cl/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:216-222` and
  `cl/libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:348-352`.
- **Consequence if wrong**: every `prev_hash` mismatches ⇒ chain cannot be built; also wrong nonces (PRA-17).
- **Test vector** (derived from committed goldens; strip the 7-byte `82 xx d8 18 59 LL LL` envelope):
  - `Header_Shelley` header bytes (996 B) ⇒ `bhHash = b12449231a06beffb390be14922317f85b91714771d04b3ff0c8dcb8b7af8c0c`
  - `Header_Babbage` header bytes (849 B) ⇒ `headerHash = e03813e4a83ce447580aba038b54ccc3cabb2c3023924cd74dfd348e299b8e79`
  Ground truth: `blake2b256` of the raw slice; verify in GHCi with
  `bhHash <$> decodeFullAnnotator … `.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`
  and (for a different fixture header) `ol/ouroboros-consensus-cardano/golden/shelley/disk/HeaderHash`.

---

### PRA-30: `hashHeaderToNonce` is a **pure type cast**, not a hash
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the cast is a nonce preimage; hashing instead diverges the epoch nonce.
- **Applies to**: TPraos and Praos
- **Behaviour**: `hashHeaderToNonce (HashHeader h) = Nonce (castHash h)` — the 32 header-hash bytes
  become the nonce bytes verbatim. There is no re-hashing and no domain separation.
- **Naive-implementation trap**: hashing the header hash again "to make a nonce" (by analogy with
  `mkNonceFromOutputVRF`, which *does* hash).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:283`
  ```haskell
  hashHeaderToNonce :: HashHeader -> Nonce
  hashHeaderToNonce (HashHeader h) = Nonce $ Hash.castHash h
  ```
- **Consequence if wrong**: chain divergence at the next epoch boundary.
- **Test vector**: `HashHeader bb30a42c1e62f0afda5f0a4e8a562f7a13a24cea00ee81917b86b89e801314aa`
  ⇒ `Nonce bb30a42c1e62f0afda5f0a4e8a562f7a13a24cea00ee81917b86b89e801314aa`
  (CBOR `8201 5820 bb30a4…14aa`).
- **Existing golden data**: NONE.

---

### PRA-31: The "obsolete node" check reads the **header's** protocol version in TPraos but the **ledger view's** in Praos
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — which protocol version the obsolete check reads decides whether a header is accepted, and the two families read different ones.
- **Applies to**: era-gated (Shelley–Alonzo vs Babbage+)
- **Behaviour**: `envelopeCheck maxpv ccd ehv` fails with `ObsoleteNode ehvProtVer maxpv` when
  `not (ehvProtVer <= maxpv)`. The two adapters supply different `ehvProtVer`:
  - TPraos: `ProtVer m _ = SL.bprotver bhb` — the **header body's** declared major version.
  - Praos: `ProtVer m _ = plvProtocolVersion lv` — the **ledger view's** (i.e. current protocol
    parameters') major version. The header's own `hbProtVer` is not consulted at all.
  The comment in `EnvelopeChecks.hs` states this explicitly. The ledger's own `chainChecks` (used by
  the STS CHAIN rule and conformance tests) uses the *pparams* version in both cases.
- **Naive-implementation trap**: using one source for both, in particular using the header's declared
  version in Babbage+ — a header can declare any version, so this would let a peer trigger
  `ObsoleteNode` at will, or hide a genuinely obsolete node.
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:74`
  ```haskell
  -- | Shared envelope-check logic between Praos and TPraos.
  --   'ehvProtVer' is the block header declared protocol version in TPraos, and
  --   the ledger view's protocol version in Praos - see docs for EnvelopeError
  ```
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/TPraos.hs:76`
  (`ProtVer m _ = SL.bprotver bhb`) vs
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:69`
  (`ProtVer m _ = plvProtocolVersion lv`), and `cl/eras/shelley/impl/src/Cardano/Ledger/Chain.hs:65-83`
  (`chainChecks`; its version comes from `ccProtocolVersion ccd` at `:83`).
- **Consequence if wrong**: valid header rejected (chain stalls) or an obsolete node keeps syncing.
- **Test vector**: `maxMajorProtVer = 10`. Babbage/Conway header declaring `protocol_version = [99, 0]`
  while the ledger view says `[9, 0]` ⇒ **accepted** by the envelope check. The same header in Alonzo
  (TPraos) ⇒ `ObsoleteNode 99 10`.
- **Existing golden data**: NONE.

---

### PRA-32: Envelope-check order and the exact size predicates
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the three inclusive predicates are header acceptance; only the order they are reported in is free (PRA-35).
- **Applies to**: TPraos and Praos
- **Behaviour**: In order: (1) `ObsoleteNode` if `not (protVer <= maxpv)`;
  (2) `HeaderSizeTooLarge` if `not (headerSize <= ccMaxBHSize)` where `headerSize` is
  `originalBytesSize` — the length in bytes of the **received header CBOR** (996 / 849 in the goldens),
  compared as `Int` against a `Word16` parameter;
  (3) `BlockSizeTooLarge` if `not (bodySize <= ccMaxBBSize)` where `bodySize` is the header's
  **declared** `block_body_size` field (`Word32`), not the actual body.
  All three comparisons are `<=` (inclusive).
- **Naive-implementation trap**: reordering (a peer sees a different error, and the ChainSync client
  reacts differently); measuring the header size by re-encoding; comparing the *actual* body size here
  (the actual-vs-declared check happens later in BBODY, PRA-33).
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:82`
  ```haskell
  envelopeCheck maxpv ccd EnvelopeHeaderView{ehvProtVer, ehvHeaderSize, ehvBodySize} = do
    unless (ehvProtVer <= maxpv) $ throwError $ ObsoleteNode ehvProtVer maxpv
    unless (ehvHeaderSize <= fromIntegral @Word16 @Int (ccMaxBHSize ccd)) $ throwError $ HeaderSizeTooLarge …
    unless (ehvBodySize <= ccMaxBBSize ccd) $ throwError $ BlockSizeTooLarge …
  ```
- **Consequence if wrong**: valid header rejected / invalid header accepted; different error surfaced
  to peers.
- **Test vector**: `maxBHSize = 1100`, `maxBBSize = 90112`. The golden `Header_Shelley` (996 bytes)
  passes; with `maxBHSize = 995` it must fail with `HeaderSizeTooLarge 996 995`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`.

---

### PRA-33: The declared `block_body_size` must match the actual size **exactly** (`==`, not `<=`)
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the `Block_*` goldens declare a fixture `block_body_size` that does not match their bodies
- **Deviation**: MUST-INHERIT — an equality against the declared body size accepts or rejects the block.
- **Applies to**: all Shelley-based eras (BBODY rule)
- **Behaviour**: `validateBlockBodySize` compares `blockBodySize protVer (blockBody block)` with the
  header's `block_body_size` for **equality**. `blockBodySize` is
  `BS.length (serialize' v (encCBORGroup body))`, and `encCBORGroup` for a Shelley/Alonzo block body
  is `encodePreEncoded (bodyBytes <> witsBytes <> auxDataBytes [<> isValidBytes])` — i.e. the sum of
  the lengths of the segregated-witness sub-arrays, **without** any enclosing array header.
- **Naive-implementation trap**: `<=`; or measuring the length of the whole block minus the header;
  or including a CBOR array header for the group.
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:261`
  ```haskell
  validateBlockBodySize block protVer =
    actualSize == sizeInBlockHeader ?! injectFailure (WrongBlockBodySizeBBODY $ Mismatch {…})
    where
      actualSize = blockBodySize protVer $ blockBody block
      sizeInBlockHeader = fromIntegral @Word32 @Int $ block ^. blockBodySizeBlockHeaderL
  ```
  and `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:111, 203-208`.
- **Consequence if wrong**: valid block rejected / invalid block accepted.
- **Test vector**: the committed `Block_*` goldens are **negative** vectors for this rule, not
  positive ones. Every era's golden declares `block_body_size = 2345` (`19 0929`) regardless of what
  its body actually is: `Block_Babbage`'s body measures **2985** bytes (2037 + 779 + 168 + 1, the
  last being the one-byte empty invalid-tx set `80`) and `Block_Shelley`'s measures **1520** bytes
  (945 + 546 + 29). Both would fail `WrongBlockBodySizeBBODY`. So assert
  `WrongBlockBodySizeBBODY (Mismatch {supplied = 2985, expected = 2345})` on `Block_Babbage` and
  `(Mismatch 1520 2345)` on `Block_Shelley`. For a *positive* vector, patch the header's size field to
  `19 0ba9` (2985) / `19 05f0` (1520) and re-sign. The segmentation itself is right: the same split
  reproduces the header's body hash exactly (PRA-34), so only the size field is a fixture constant.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`
  — usable only as negative vectors for this rule, per the measurements above.

---

### PRA-34: The block body hash is a hash **of three (or four) concatenated hashes**, not of the body
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the body hash preimage is a concatenation of segment hashes, so hashing the body instead rejects every block.
- **Applies to**: all Shelley-based eras; Alonzo+ adds a fourth part
- **Behaviour**: `hashShelleySegWits bodies wits md = blake2b256( h(bodies) || h(wits) || h(md) )`
  where each `h` is `blake2b256` of the CBOR bytes of that sub-sequence:
  - `bodies` = `serialize v (encodeFoldableEncoder encodePreEncoded (originalBytes <$> txBodies))`
  - `wits`   = same for the witness sets
  - `md`     = `serialize v (encodeFoldableMapEncoder metaChunk …)` — a **map** from tx index to
    auxiliary data (only present indices), not a list.
  Alonzo/Babbage/Conway (`hashAlonzoSegWits`) add a fourth part: the CBOR of the set of indices of
  phase-2-invalid transactions.
- **Naive-implementation trap**: hashing the concatenated body bytes directly; hashing a 3-element
  CBOR array of the parts; encoding auxiliary data as a list with nulls instead of a sparse map;
  forgetting the fourth (`isValid`) part in Alonzo+.
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:210`
  ```haskell
  hashShelleySegWits bodies wits md =
    coerce . hashLazy . toLazyByteString $ hashPart bodies <> hashPart wits <> hashPart md
    where
      hashLazy = Hash.hashWith id . BSL.toStrict
      hashPart = shortByteString . Hash.hashToBytesShort . hashLazy
  ```
  and `cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:253`
  (`hashAlonzoSegWits <$> bodiesAnn <*> witsAnn <*> auxDataAnn <*> isValAnn`).
- **Consequence if wrong**: every block fails `InvalidBodyHashBBODY`.
- **Test vector**: empty block body (no txs), Shelley: `bodies = 80`, `wits = 80`, `md = a0` ⇒
  `h(80)`, `h(80)`, `h(a0)` concatenated (96 bytes) then hashed.
  The committed goldens are positive vectors for *this* rule (unlike PRA-33): splitting
  `Block_Babbage`'s body into the four segments 2037 / 779 / 168 / 1 bytes and hashing
  `H(H(bodies) ‖ H(wits) ‖ H(aux) ‖ H(invalid))` gives `5e9f89d8…29c1`, exactly the `block_body_hash`
  in its header; `Block_Shelley`'s three segments 945 / 546 / 29 give `c6be5b19…0ff9`, likewise
  exactly its header field. Hashing the raw concatenation of the segments instead does **not** match —
  that is the discriminating check.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`
  (body *hashes* verified against the headers; note their `block_body_size` fields do not match — PRA-33).

---

### PRA-35: Validation **order** differs between TPraos and Praos — the error a peer sees is not the same
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — both orders reject exactly the same headers; only which failure surfaces first differs, so Bean must match the verdict, not the route.
- **Applies to**: era-gated
- **Behaviour**:
  - TPraos: `PRTCL` runs `UPDN` (nonce evolution, cannot fail) and then `OVERLAY`. `OVERLAY` runs the
    VRF checks first (`praosVrfChecks` / `pbftVrfChecks`) and **then** delegates to `OCERT`
    (KES/opcert). So a header that is bad in both ways reports a VRF failure.
  - Praos: `updateChainDepState` runs `validateKESSignature` **first**, then `validateVRFSignature`.
    So the same header reports a KES/opcert failure.
  Within Praos's KES check the order is: start-period, end-period, DSIGN opcert signature, KES
  signature, counter-too-small, counter-over-incremented.
  Within TPraos's VRF check the order is: unknown pool → wrong VRF key → nonce VRF proof → leader VRF
  proof → leader value.
- **Naive-implementation trap**: a single unified validation order. Conformance tests and peer-facing
  error reporting (and, for some clients, block-fetch punishment decisions) depend on which error fires.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:263-282`
  (`case lookupInOverlaySchedule … ; … ; trans @(OCERT c)`) vs
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:487`
  ```haskell
      -- First, we check the KES signature, which validates that the issuer is
      -- in fact who they say they are.
      validateKESSignature cfg lv (praosStateOCertCounters cs) b
      -- Then we examing the VRF proof, …
      validateVRFSignature (praosStateEpochNonce cs) lv praosLeaderF b
  ```
- **Consequence if wrong**: conformance/error-code mismatch; no chain divergence by itself.
- **Test vector**: a Babbage header with both a bad opcert counter and a bad leader value must return
  `CounterTooSmallOCERT`, not `VRFLeaderValueTooBig`. The equivalent Alonzo header returns the VRF
  failure.
- **Existing golden data**: `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs:240-260`
  (`expectedError` maps each mutation to the exact expected constructor).

---

### PRA-36: `isOverlaySlot` is `ceiling(s*d) < ceiling((s+1)*d)` over **exact rationals**
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — overlay-slot classification decides whether a Praos block is legal in that slot at all.
- **Applies to**: TPraos only (Shelley–Alonzo), while `d > 0`
- **Behaviour**: With `s = |slot - firstSlotOfEpoch|` (note: `(-*)` returns the **absolute**
  difference) and `d = unboundRational dval`:
  `isOverlaySlot firstSlotNo dval slot = ceiling (s*d) < ceiling ((s+1)*d)`.
  `d` is a `UnitInterval`, an exact `Ratio Word64`; `ceiling` here is exact rational ceiling.
- **Naive-implementation trap**: floating-point `Math.ceil(s * d)`. `d` is a decimal such as `0.07`
  that is not representable in binary, so `(s+1)*d` can land *just above* an integer and `Math.ceil`
  rounds up one too far. Also `(-*)` takes an **absolute** difference (a slot before the epoch start
  does not underflow), and `ceil` of an exactly-integral product must **not** round up.
- **Evidence**: `cl/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:125`
  ```haskell
  isOverlaySlot firstSlotNo dval slot = step s < step (s + 1)
    where
      s = fromIntegral $ slot -* firstSlotNo
      d = unboundRational dval
      step :: Rational -> Integer
      step x = ceiling (x * d)
  ```
- **Consequence if wrong**: a Praos block is rejected as `NotActiveSlotOVERLAY`, or a BFT slot is
  treated as a Praos slot ⇒ chain divergence during the Shelley decentralisation period.
- **Test vector** (`firstSlotNo = 0`):
  - `d = 1` ⇒ **every** slot is an overlay slot (mainnet's Shelley launch value).
  - `d = 1/10` ⇒ overlay slots in `[0..30]` are exactly `{0, 10, 20, 30}`.
  - `d = 7/10` ⇒ overlay slots in `[0..30]` are exactly
    `{0,1,2,4,5,7,8,10,11,12,14,15,17,18,20,21,22,24,25,27,28,30}`.
  - **Float discriminator**: `d = 7/100`, `slot = 99`. Exact: `ceil(99*7/100) = ceil(6.93) = 7`,
    `ceil(100*7/100) = ceil(7) = 7`, `7 < 7` is **false** ⇒ *not* an overlay slot.
    IEEE-754 double: `99*0.07 = 6.930000000000001` (ceil 7), `100*0.07 = 7.000000000000001`
    (ceil **8**), `7 < 8` is true ⇒ *is* an overlay slot. Wrong answer.
    (Other `d = n/100` failures at: `14/100 s=49`, `17/100 s=299`, `28/100 s=24`, `55/100 s=99`,
    `56/100 s=24`, `68/100 s=74`.)
  Ground truth: `overlaySlots (SlotNo 0) (unsafeBoundRational (7%100)) (EpochSize 200)`
  (`cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:352-359`).
- **Existing golden data**: NONE.

---

### PRA-37: `classifyOverlaySlot` — `ascInv = floor(1/f)`, index by `Set` element order
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the schedule assigns the slot to a genesis key, so it decides who may sign a historical Shelley block.
- **Applies to**: TPraos only, while `d > 0`
- **Behaviour**:
  ```
  position   = ceiling (fromIntegral (slot -* firstSlotNo) * d)     -- exact Rational
  ascInv     = floor (1 / unboundRational (activeSlotVal asc))      -- Integer, e.g. 20 for f=0.05
  isActive   = position `mod` ascInv == 0
  genesisIdx = (position `div` ascInv) `mod` length gkeys
  result     = if isActive then (if genesisIdx < length gkeys then ActiveSlot (Set.elemAt genesisIdx gkeys) else NonActiveSlot) else NonActiveSlot
  ```
  `gkeys` is a `Data.Set (KeyHash GenesisRole)`, so `Set.elemAt i` indexes in **ascending byte order
  of the 28-byte genesis key hashes**.
- **Naive-implementation trap**: `ascInv = round(1/f)` or `1/f` as a double; iterating the genesis
  keys in JSON/insertion order rather than sorted-by-hash order; using `position` = slot index rather
  than the `ceiling(s*d)` value.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:321`
  ```haskell
  classifyOverlaySlot firstSlotNo gkeys dval ascValue slot =
    if isActive then let genesisIdx = (position `div` ascInv) `mod` fromIntegral (length gkeys)
                      in gkeys `getAtIndex` genesisIdx
                else NonActiveSlot
    where
      d = unboundRational dval
      position = ceiling (fromIntegral (slot -* firstSlotNo) * d)
      isActive = position `mod` ascInv == 0
      getAtIndex gs i = if i < length gs then ActiveSlot (Set.elemAt i gs) else NonActiveSlot
      ascInv = floor (1 / unboundRational (activeSlotVal ascValue))
  ```
- **Consequence if wrong**: `NotActiveSlotOVERLAY` / `WrongGenesisColdKeyOVERLAY` on valid historical
  Shelley blocks — a from-genesis sync stalls in epoch 208–235.
- **Test vector**: mainnet-shaped: `f = 1/20` ⇒ `ascInv = 20`; `d = 1`, 7 genesis keys, `firstSlotNo = 0`.
  Slot 0 ⇒ position 0 ⇒ active, idx 0. Slot 19 ⇒ position 19 ⇒ `NonActiveSlot`.
  Slot 20 ⇒ position 20 ⇒ active, idx 1. Slot 140 ⇒ position 140 ⇒ active, idx `7 mod 7 = 0`.
- **Existing golden data**: NONE.

---

### PRA-38: Praos has **no overlay schedule at all**, and `d` is hard-wired to 0 from Babbage
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — Praos having no overlay is why a Babbage+ block in a would-be overlay slot is valid.
- **Applies to**: era-gated
- **Behaviour**: `Praos`'s `checkIsLeader` goes straight to `meetsLeaderThreshold` with no
  `lookupInOverlaySchedule`; `PraosLedgerView` carries no `d` and no `GenDelegs`. On the ledger side
  `ppDG = to (const minBound)` from Babbage, so `d = 0` unconditionally.
- **Naive-implementation trap**: keeping the overlay code path alive in Babbage+ "just in case" and
  reading `d` from a protocol-parameter map that no longer contains it.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:408-430`
  (no overlay lookup) vs
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:318-351`
  (`case SL.lookupInOverlaySchedule firstSlot gkeys d asc slot of …`), and
  `cl/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:199` (`ppDG = to (const minBound)`).
- **Consequence if wrong**: valid Babbage+ blocks rejected as `NotActiveSlotOVERLAY`.
- **Test vector**: any Babbage header in a slot that would be an overlay slot under `d = 1` must
  validate purely on the leader threshold.
- **Existing golden data**: NONE.

---

### PRA-39: Ledger-view forecast range is `at+1 … at+stabilityWindow` (exclusive upper bound `at+1+W`), and it always uses **3k/f**
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the forecast bound decides which ledger view a header is validated against, and widening it validates against a view no block has determined yet.
- **Applies to**: TPraos and Praos (identical)
- **Behaviour**:
  ```
  at     = ledgerTipSlot
  maxFor = addSlots swindow (succWithOrigin at)      -- exclusive
  for == at            -> currentForecast (no ticking)
  for <  maxFor        -> futureForecast globals for st
  otherwise            -> OutsideForecastRange
  ```
  `swindow = SL.stabilityWindow globals = computeStabilityWindow k f = ceil(3k/f)` — note this is the
  3k/f window in **both** protocols and **all** eras, unlike the randomness window (PRA-14).
  `succWithOrigin Origin = 0`, so at genesis `maxFor = W`.
- **Naive-implementation trap**: using `praosRandomnessStabilisationWindow` (4k/f in Conway+) as the
  forecast range; `<=` instead of `<`; forgetting the `for == at` special case (which must *not* tick).
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/SupportsProtocol.hs:100`
  ```haskell
  ledgerViewForecastAt cfg ledgerState = Forecast at $ \for ->
    if | NotOrigin for == at -> return $ Praos.forecastToPraosLedgerView (SL.currentForecast shelleyLedgerState)
       | for < maxFor        -> return $ futureLedgerView for
       | otherwise           -> throwError $ OutsideForecastRange {…}
   where … swindow = SL.stabilityWindow globals
         maxFor = addSlots swindow $ succWithOrigin at
  ```
- **Consequence if wrong**: header validation stalls (`OutsideForecastRange`) or validates headers
  against a ledger view that is not yet determined.
- **Test vector**: mainnet (`k = 2160`, `f = 1/20`, `W = 129600`), tip slot `at = 1000`.
  `for = 1000` ⇒ current view; `for = 130599` ⇒ ok (1000+1+129600 = 130601 > 130599);
  `for = 130600` ⇒ ok; `for = 130601` ⇒ `OutsideForecastRange`.
- **Existing golden data**: NONE.

---

### PRA-40: `praosCheckCanForge` only checks the **start** period, never the end
- **Severity**: COSMETIC (forging only)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the missing end-period check costs Bean a forging opportunity or produces a block others reject; it never changes what Bean accepts, so adding the check is right.
- **Applies to**: TPraos and Praos
- **Behaviour**: The only failure is `PraosCannotForgeKeyNotUsableYet` when
  `kesStartPeriod kesInfo > wallclockPeriod`. The "key expired" case is deliberately not handled here;
  it is caught when `HotKey.evolve` fails (`kesStatus … | cur >= hi = AfterKESEnd`, where
  `hi = start + maxKESEvolutions`, i.e. **exclusive**). TPraos additionally checks the genesis-delegate
  VRF hash when the slot is in the overlay schedule (`TPraosCannotForgeWrongVRF`); Praos has no such case.
- **Naive-implementation trap**: adding an end-period check here and reporting a different error, or
  using `cur > hi` in `kesStatus` (off by one, letting a key be used one period past its end).
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:702`
  ```haskell
  praosCheckCanForge PraosConfig{praosParams} curSlot kesInfo
    | let startPeriod = HotKey.kesStartPeriod kesInfo
    , startPeriod > wallclockPeriod = throwError $ PraosCannotForgeKeyNotUsableYet wallclockPeriod startPeriod
    | otherwise = return ()
  ```
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/HotKey.hs:109-118, 259-268`.
- **Consequence if wrong**: cannot forge (or forges with an expired key that peers reject).
- **Test vector**: `maxKESEvolutions = 62`, opcert `start = 100` ⇒ `kesEndPeriod = 162`;
  `kesStatus` at `cur = 161` ⇒ `InKESRange 61`; at `cur = 162` ⇒ `AfterKESEnd`.
- **Existing golden data**: NONE.

---

### PRA-41: `verifyHeaderIntegrity` is a **weaker** check than header validation — it must not be used as validation
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the integrity check only separates "corrupt, refetch" from "invalid, punish"; full header validation still decides acceptance, so Bean may check more here as long as it checks everything there.
- **Applies to**: TPraos and Praos
- **Behaviour**: `verifyHeaderIntegrity slotsPerKESPeriod header` verifies only the KES signature over
  the header body using the **header's own** `ocertVkHot` and `t = max 0 (kp - c0)`. It does not check
  the opcert DSIGN signature, the counter, the KES window, the VRF, or the leader value. It is used by
  `verifyBlockIntegrity` (`… && blockMatchesHeader`) to distinguish "corrupted on disk / by a peer"
  from "genuinely invalid".
- **Naive-implementation trap**: treating a successful `verifyHeaderIntegrity` as header validity —
  it accepts a self-consistent header signed by any KES key whatsoever.
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:79`
  ```haskell
  verifyHeaderIntegrity slotsPerKESPeriod header =
    isRight $ KES.verifySignedKES () ocertVkHot t headerBody headerSig
  ```
  and `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Integrity.hs:20-22`.
- **Consequence if wrong**: invalid block accepted.
- **Test vector**: take the golden `Header_Babbage`, replace the opcert `sigma` with random bytes:
  `verifyHeaderIntegrity` still returns `True`, `doValidateKESSignature` returns `InvalidSignatureOCERT`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/test/shelley-test/Test/Consensus/Shelley/Serialisation.hs:107-128`.

---

### PRA-42: The initial nonce is `blake2b256` of the **Shelley genesis file bytes**, not of its parsed content
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the initial nonce is a hash of genesis *file bytes* and seeds every epoch nonce from 208 onwards.
- **Applies to**: TPraos (used only in the Byron→Shelley chain-dep-state translation)
- **Behaviour**: `genesisHashToPraosNonce (GenesisHash h) = Nonce (castHash h)` where `h` is the hash
  the node computed over the raw genesis JSON file. That nonce becomes both the evolving and candidate
  nonce, and the epoch nonce, of the initial `ChainDepState`;
  `ticknStatePrevHashNonce` and `csLabNonce` start as `NeutralNonce`.
- **Naive-implementation trap**: hashing a re-serialised/canonicalised JSON, or hashing a parsed
  `ShelleyGenesis` structure. Whitespace and key order in the file are load-bearing.
- **Evidence**: `cn/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:103`
  ```haskell
  genesisHashToPraosNonce :: GenesisHash -> Nonce
  genesisHashToPraosNonce (GenesisHash h) = Nonce (Crypto.castHash h)
  ```
  and `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:360`
  ```haskell
    TPraosState (PBftState.lastSignedSlot pbftState) $
      SL.ChainDepState
        { SL.csProtocol = SL.PrtclState Map.empty nonce nonce
        , SL.csTickn = SL.TicknState { SL.ticknStateEpochNonce = nonce, SL.ticknStatePrevHashNonce = SL.NeutralNonce }
        , SL.csLabNonce = SL.NeutralNonce }
  ```
- **Consequence if wrong**: every leader check from epoch 208 onwards is computed against the wrong
  epoch nonce ⇒ total divergence.
- **Test vector** (verified in-repo): `blake2b256` of the **2486 bytes** of
  `cn/configuration/cardano/mainnet-shelley-genesis.json` =
  `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81`, which is exactly the
  `"ShelleyGenesisHash"` value in `cn/configuration/cardano/mainnet-config.json:28`. Hence the mainnet
  initial nonce is `Nonce 1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81`
  (CBOR `8201 5820 1a3be38b…6d81`).
- **Existing golden data**: `cn/configuration/cardano/mainnet-shelley-genesis.json`
  + `cn/configuration/cardano/mainnet-config.json:28`. That genesis file also fixes the mainnet
  constants used throughout this document: `activeSlotsCoeff = 0.05` (parsed as the exact `1 % 20`),
  `securityParam = 2160`, `epochLength = 432000`, `slotsPerKESPeriod = 129600`,
  `maxKESEvolutions = 62`, `maxBlockHeaderSize = 1100`, `decentralisationParam = 1`,
  `extraEntropy = NeutralNonce`.

---

### PRA-43: `PraosState` and `TPraosState` CBOR layouts (needed for chain-dep-state snapshots)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — a chain-dep-state snapshot is local storage no peer reads; the nonces inside it are MUST-INHERIT, the container is not.
- **Applies to**: era-gated (TPraosState for Shelley–Alonzo, PraosState for Babbage+)
- **Behaviour**:
  - `PraosState`: `encodeVersion 0 (encodeListLen 8 <> lastSlot <> ocertCounters <> evolving <>
    candidate <> epoch <> previousEpoch <> lab <> lastEpochBlock)`. The eight nonce/aux fields are
    encoded with the **Shelley-era** CBOR version regardless of the current era (`toEraCBOR @ShelleyEra`).
    `praosStatePreviousEpochNonce` is a Praos-only field (added for Peras) with no TPraos counterpart;
    the TPraos→Praos translation seeds it with the *current* epoch nonce.
  - `TPraosState`: `encodeVersion 1 (encodeListLen 2 <> withOrigin slot <> ChainDepState)`, and
    `ChainDepState = [PrtclState, TicknState, labNonce]` where
    `PrtclState = [counters, evolving, candidate]` and `TicknState = [epochNonce, prevHashNonce]`.
    The slot encoding changed to `[] / [slot]` (from `[0] / [1, slot]`) in `ouroboros-consensus-protocol` 0.13.0.0.
  - `Nonce` CBOR: `81 00` for `NeutralNonce`, `82 01 5820 <32 bytes>` for `Nonce h`.
- **Naive-implementation trap**: assuming the eight PraosState fields are era-versioned, or that the
  Praos and TPraos states have the same shape; assuming `NeutralNonce` is `null` or `f6`.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:298-337`
  ```haskell
      encodeVersion 0 $ mconcat
        [ CBOR.encodeListLen 8, toCBOR praosStateLastSlot, toCBOR praosStateOCertCounters
        , toEraCBOR @ShelleyEra praosStateEvolvingNonce, … ]
  ```
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:281-296`,
  `cl/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:575-577`,
  `ol/ouroboros-consensus-protocol/CHANGELOG.md` (0.13.0.0 entry).
- **Consequence if wrong**: cannot load/store snapshots; no consensus impact by itself.
- **Test vector**: golden `ChainDepState_Babbage` tail decodes as
  `82 00` (version 0) `88` (8 fields) `8201 01` (lastSlot = At 1)
  `a2 581c a646…520a 02 581c e0a7…2541 01` (counters)
  `8201 5820 12dd…3a60` (evolving) `8201 5820 12dd…3a60` (candidate)
  `81 00` (epoch = Neutral) `81 00` (previousEpoch = Neutral)
  `8201 5820 12dd…3a60` (lab) `8201 5820 12dd…3a60` (lastEpochBlock).
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_{Shelley,Babbage,Conway,Dijkstra,…}`
  and `ol/ouroboros-consensus-cardano/golden/shelley/disk/ChainDepState`.

---

### PRA-44: `sigma` is an exact `Rational` from the pool distribution, floored to 34 digits by `fromRational`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — `x` for `sigma = 1/3` ends `…282`, not `…283`
- **Deviation**: MUST-INHERIT — the floor taken when `sigma` enters fixed point moves the leader threshold.
- **Applies to**: TPraos and Praos
- **Behaviour**: `IndividualPoolStake`'s `individualPoolStake` is a `Rational` (pool stake / total
  active stake) with a very large denominator. `checkLeaderNatValue` converts it with
  `fromRational :: Rational -> FixedPoint`, i.e. `MkFixed (floor (sigma * 10^34))` — a **floor**, so
  the effective sigma is always ≤ the true sigma. A pool with zero entry in the distribution gets
  `sigma = 0` via `maybe 0 SL.individualPoolStake`.
- **Naive-implementation trap**: converting the stake ratio to `double` before the fixed-point step, or
  rounding half-up to 34 digits, or computing `sigma` as `poolStake / totalStake` in a different
  denominator (e.g. total supply vs total *active* stake).
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:400`
  (`x = -fromRational σ * c`) and
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:558-561`
  ```haskell
    SL.PoolDistr poolDistr _totalActiveStake = plvPoolDistr
    r = maybe 0 SL.individualPoolStake $ Map.lookup keyHash poolDistr
  ```
- **Consequence if wrong**: chain divergence near the threshold.
- **Test vector**: `sigma = 1/3` ⇒ `fromRational sigma = MkFixed 3333333333333333333333333333333333`
  (floor, 34 threes), **not** `…334` (round-half-up). With `f = 1/20`,
  `c = MkFixed (-512932943875505334261962382072846)`:
  `x = MkFixed 170977647958501778087320794024282`.
  (An earlier revision of this entry said `…283`, one ulp too high. `|c| * (10^34 - 1) / 3 / 10^34` is
  `…281.999…`; the floor of the negative product is `-…282`, and the negation is `…282`.)
  Because `|c| / 3` is exact here, floor and truncate happen to agree on this input, so it does not by
  itself discriminate PRA-03's rounding direction; add `sigma = 1/7`, where floor gives
  `ceil(|c|/7)` and truncation gives `floor(|c|/7)`.
- **Existing golden data**: NONE.

---

### PRA-45: `isNewEpoch` uses `EpochNo 0` as the reference at `Origin`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `EpochNo 0` reference decides when the first nonce rotation fires on a fresh chain.
- **Applies to**: TPraos and Praos
- **Behaviour**: `isNewEpoch ei Origin newSlot` treats the reference epoch as `EpochNo 0` and computes
  `newEpoch = addEpochs (countSlots newSlot firstSlot0 `div` epochSize0) 0`, returning
  `newEpoch > oldEpoch`. It deliberately avoids `epochInfoEpoch ei newSlot` (limited-range `EpochInfo`).
  Consequence: the very first block, if it lands in epoch ≥ 1, *does* trigger a new-epoch tick, with
  `labNonce`/`prevHashNonce` still `NeutralNonce` (see PRA-18).
- **Naive-implementation trap**: treating `Origin` as "no epoch" and never ticking, or calling
  `epochInfoEpoch` on the target slot (which can throw `PastHorizonException` across eras).
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/Util.hs:29`
  ```haskell
  isNewEpoch ei reference newSlot = runIdentity $ do
    oldEpoch <- case reference of Origin -> return $ EpochNo 0; NotOrigin s -> epochInfoEpoch ei s
    epochSize <- epochInfoSize ei oldEpoch
    firstSlot <- epochInfoFirst ei oldEpoch
    let epochsAfter = (countSlots newSlot firstSlot) `div` unEpochSize epochSize
        newEpoch = addEpochs epochsAfter oldEpoch
    pure $ newEpoch > oldEpoch
  ```
- **Consequence if wrong**: wrong initial epoch nonce on a fresh chain.
- **Test vector**: epoch size 100. `isNewEpoch Origin (SlotNo 99) = False`;
  `isNewEpoch Origin (SlotNo 100) = True`; `isNewEpoch (NotOrigin 100) (SlotNo 199) = False`.
- **Existing golden data**: NONE.

---

### PRA-46: VRF verification re-derives the output and compares it — the header's output field is authenticated
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — re-deriving the output is what authenticates the leader value, so skipping it accepts forged headers.
- **Applies to**: TPraos and Praos
- **Behaviour**: `verifyCertified ctxt vk a (CertifiedVRF {certifiedOutput, certifiedProof})` calls
  `verifyVRF` (which recomputes the output from the proof) and then requires
  `output == certifiedOutput`. So the 64-byte output carried in the header is *not* trusted — but it
  *is* the value the leader check and the nonce use, so an implementation that trusts the field
  without the equality check accepts forged leader values. In addition, before the proof check, both
  protocols require the header's VRF verification key to hash to the pool's **registered** VRF key
  hash (`VRFKeyWrongVRFKey`).
- **Naive-implementation trap**: using libsodium's `crypto_vrf_verify` (which returns the output) but
  discarding it and using the header's field; or skipping the registered-key comparison and letting
  a block issuer supply any VRF key.
- **Evidence**: `cb/cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:355`
  ```haskell
  verifyCertified ctxt vk a CertifiedVRF {certifiedOutput, certifiedProof} =
    case verifyVRF ctxt vk a certifiedProof of
      Nothing -> False
      Just output -> output == certifiedOutput
  ```
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:584-600`.
- **Consequence if wrong**: invalid block accepted (arbitrary leader value).
- **Test vector**: take a valid Babbage header, replace the 64-byte `vrf_result[0]` with a value that
  passes the leader check, leave the proof intact ⇒ must fail with `VRFKeyBadProof`.
- **Existing golden data**: NONE (the `Header.hs` mutation set does not include this mutation — worth adding).

---

### PRA-47: The chain-selection VRF tiebreaker uses **different** values in TPraos and Praos
- **Severity**: CONSENSUS-CRITICAL (chain selection, not header validity)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT (selection) — a different tiebreak value puts Bean on a different fork at equal length; every block on both forks stays valid, which is why this shows up as lost blocks rather than a rejection.
- **Applies to**: era-gated
- **Behaviour**: `pTieBreakVRFValue` is
  - TPraos: `certifiedOutput . bheaderL` — the **leader** VRF output (64 bytes). The source notes this
    gives small pools an advantage in multi-leader slots and that it was unintentional.
  - Praos: `certifiedOutput . hbVrfRes` — the single **unified** VRF output, *before* range extension.
  Comparison is on `Down . ptvTieBreakVRF`, i.e. **lower** raw output bytes win, and only after the
  opcert issue-number rule (armed only when slot **and** issuer are identical). `VRFTiebreakerFlavor`
  additionally restricts the comparison to slot distances ≤ maxDist from Conway onwards
  (`RestrictedVRFTiebreaker`), which makes the order non-transitive by design.
- **Naive-implementation trap**: comparing the range-extended leader value in Praos, comparing as
  unsigned integers with different lengths, or preferring the *higher* value.
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/TPraos.hs:134`
  ```haskell
    -- As this is the leader VRF value, which is used for slot election in the
    -- first place, it gives an advantage to smaller pools in a multi-leader slot.
    -- This was not an intentional decision, …
    pTieBreakVRFValue = certifiedOutput . SL.bheaderL . SL.bhbody
  ```
  vs `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:137-142`
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs:125-168`.
- **Consequence if wrong**: two honest nodes settle on different chains of equal length (short-lived
  divergence, lost blocks).
- **Test vector**: two Babbage headers, same block number, different issuers, VRF outputs
  `00…` and `01…` ⇒ the `00…` header wins. Two Alonzo headers with equal `bheaderEta` but different
  `bheaderL` ⇒ the comparison must use `bheaderL`.
- **Existing golden data**: `ol/ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs`.

---

### PRA-48: There are three "stabilisation window" constants and each has exactly one relevant reader — wiring one to the wrong consumer moves a deadline by 43 200 slots
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — each of the three windows is a deadline inside a rule that decides a nonce, a reward or a transaction's validity.
- **Applies to**: all eras, both protocols; the values differ per era only for the candidate-nonce
  freeze (PRA-14)
- **Behaviour**: PRA-14 gives the per-era *values*. This finding gives the complete **consumer map**,
  which is what a reimplementation actually has to wire up. Only two window functions exist
  (`computeStabilityWindow k f = ceiling (3k/f)` and
  `computeRandomnessStabilisationWindow k f = ceiling (4k/f)`), but three fields carry their results:
  - `Globals.stabilityWindow` (3k/f) is read by the TPraos candidate-nonce freeze
    (`Updn.hs:64`, used at `:72`); the MIR certificate deadline (`Deleg.hs:439`); genesis-delegation
    activation, which schedules the new delegate at `slot + stabilityWindow` (`Deleg.hs:344`); the
    point of no return, which uses **twice** the window (`Slot.hs:106-115`); and the ledger-view
    forecast range (`SupportsProtocol.hs:117,127`, plus `CanHardFork.hs:416` and
    `ShelleyHFC.hs:341-342`) — see PRA-39, which is why the forecast range is 3k/f in *every* era
    including Conway.
  - `Globals.randomnessStabilisationWindow` (4k/f) has exactly **one** non-test reader in either
    repository: `RUPD` (`Rupd.hs:112`). Nothing else consults it, and nothing overrides it per era.
  - `PraosParams.praosRandomnessStabilisationWindow` has exactly **one** reader: the Praos
    candidate-nonce freeze (`Praos.hs:519`). This is the field Babbage overrides.
  Consequently the Babbage override cannot move the reward-update start, and the ledger's 4k/f
  `Globals` field cannot move any nonce freeze — the two are not connected by any code path.
- **Naive-implementation trap**: a single `stabilityWindow` constant in the config object, passed to
  the nonce code, the MIR check, the forecast and the reward-update timer alike. On mainnet that is a
  43 200-slot (12 h) error in whichever consumer got the wrong one. The mirror-image trap is applying
  Babbage's 3k/f override to `RUPD` because both fields contain the phrase
  "randomnessStabilisationWindow".
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:786-789`
  ```haskell
      stabilityWindow =
        computeStabilityWindow (unNonZero k) (sgActiveSlotCoeff genesis)
      randomnessStabilisationWindow =
        computeRandomnessStabilisationWindow (unNonZero k) (sgActiveSlotCoeff genesis)
  ```
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:417-418`
  (the same two assignments for the TPraos consensus `Globals`),
  `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:112`
  ```haskell
      sr <- asks randomnessStabilisationWindow
  ```
  `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:64` (`asks stabilityWindow`),
  `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:344, :439`,
  `cl/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:106-115`
  (`pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)`),
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/SupportsProtocol.hs:117,127`,
  and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519`.
- **Consequence if wrong**: chain divergence one epoch later (wrong nonce freeze), a differing
  `nesRu` and differing frozen reward inputs (wrong `RUPD` start), differing transaction validity
  (wrong MIR deadline), or a stalled header pipeline (wrong forecast range) — depending on which
  consumer got the wrong constant.
- **Test vector**: mainnet (`k = 2160`, `f = 1/20`, epoch length 432000, epoch 208 first slot
  `S = 4492800`). All four deadlines must come out differently:
  candidate nonce last updated at `S + 302399 = 4795199` (Shelley–Babbage) or
  `S + 259199 = 4751999` (Conway+); first `RUPD` pulse at `S + 172801 = 4665601` in **every** era,
  forced completion from `S + 345601 = 4838401`; last valid MIR slot `S + 302399 = 4795199`;
  forecast upper bound (exclusive) `tip + 1 + 129600`.
- **Existing golden data**: NONE.

---

### PRA-49: An unknown opcert issuer is an *accumulating* failure in TPraos and a *throwing* one in Praos
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — both protocols reject the header; only whether the failure accumulates with others differs.
- **Applies to**: era-gated (Shelley–Alonzo vs Babbage+)
- **Behaviour**: Both protocols reject a header whose issuer has no opcert counter and is not a
  registered pool (nor, in TPraos, a genesis delegate — PRA-22). They differ in how the failure is
  reported. TPraos's `OCERT` rule calls `failBecause` and then `pure cs`, so the transition continues
  and any *other* predicate failure in the same header is collected alongside it. Praos's
  `doValidateKESSignature` calls `throwError`, which abandons the rule at that point, so
  `NoCounterForKeyHashOCERT` is the only failure ever reported for such a header.
- **Naive-implementation trap**: returning a single error from both paths, or a list from both. A
  conformance harness that compares failure *lists* against the Haskell node will mismatch on
  Shelley–Alonzo headers that are bad in more than one way.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:101-107`
  ```haskell
    case currentIssueNo env cs hk of
      Nothing -> do
        failBecause $ NoCounterForKeyHashOCERT hk
        pure cs
      Just m -> do
        m <= n ?! CounterTooSmallOCERT m n
        pure (Map.insert hk n cs)
  ```
  vs `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:648-653`
  ```haskell
    case currentIssueNo of
      Nothing -> do
        throwError $ NoCounterForKeyHashOCERT hk
      Just m -> do
        m <= n ?! CounterTooSmallOCERT m n
        n <= m + 1 ?! CounterOverIncrementedOCERT m n
  ```
- **Consequence if wrong**: differing failure lists for the same bad header; no chain divergence by
  itself, but conformance and peer-facing error reporting mismatch (compare PRA-35, which is the
  ordering half of the same problem).
- **Test vector**: an Alonzo header from an unregistered issuer that *also* has a body size exceeding
  the declared one ⇒ TPraos reports both `NoCounterForKeyHashOCERT` and the second failure. The
  equivalent Babbage header reports `NoCounterForKeyHashOCERT` alone.
- **Existing golden data**: NONE (the `Header.hs` mutation set has no unknown-issuer mutation).

---

### PRA-50: `praosStatePreviousEpochNonce` is a Praos-only state field that never feeds the epoch nonce
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the field is written and serialised but never read by any nonce or leader computation, so it reaches only the snapshot bytes.
- **Applies to**: Praos only (Babbage+); TPraos has no counterpart
- **Behaviour**: `PraosState` carries a ninth conceptual nonce, `praosStatePreviousEpochNonce`, that
  `TPraosState` does not have. On a new-epoch tick it is set to the *outgoing* epoch nonce
  (`praosStatePreviousEpochNonce = praosStateEpochNonce st`) at the same time as
  `praosStateEpochNonce` is recomputed as `candidate ⭒ lastEpochBlockNonce`. It is a pure record of
  history: no leader check, no VRF input and no nonce combination ever reads it, so it cannot affect
  header validity. It is, however, serialised (it is one of the eight encoded fields, PRA-43), so it
  is part of any chain-dep-state comparison. The TPraos→Praos translation seeds it with the *current*
  epoch nonce rather than with a genuine previous one.
- **Naive-implementation trap**: folding it into the epoch-nonce computation by analogy with the
  TPraos three-way combine (PRA-19); or omitting it from the CBOR, which shifts every later field of
  the 8-element array.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:280`
  (field declaration), `:306` and `:318` (encoder — note it is written with `toEraCBOR @ShelleyEra`
  like the other nonces), `:461-465`
  ```haskell
              { praosStateEpochNonce =
                  praosStateCandidateNonce st
                    ⭒ praosStateLastEpochBlockNonce st
              , praosStatePreviousEpochNonce =
                  praosStateEpochNonce st
  ```
  and `:776` (`praosStatePreviousEpochNonce = epochNonce -- same as current epoch nonce`, the
  TPraos→Praos translation).
- **Consequence if wrong**: chain-dep-state serialisation mismatch and failed snapshot comparison;
  no consensus impact — unless it is wrongly *read*, which would diverge the epoch nonce.
- **Test vector**: tick a `PraosState` across an epoch boundary twice. After the second boundary,
  `praosStatePreviousEpochNonce` must equal the epoch nonce computed at the *first* boundary, and
  `praosStateEpochNonce` must equal `candidate ⭒ lastEpochBlockNonce` with no third operand.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_{Babbage,Conway,Dijkstra}`
  (the field is the sixth of the eight, `81 00` in those fixtures — see PRA-43's decode).

---

### PRA-51: On an `f = 1` network the `PoolDistr` **domain** becomes validity-relevant, because the leader check no longer looks at stake
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — on an `f = 1` network the pool-distribution domain is the only acceptance test a header still faces.
- **Applies to**: test networks with `activeSlotsCoeff = 1`; unreachable on mainnet (`f = 0.05`)
- **Behaviour**: Two separately harmless behaviours combine. PRA-05: with `f = 1` the leader check
  short-circuits to `True` without reading `sigma` or the VRF value, so *any* issuer that gets past
  the key lookup leads in every slot. RWD-22: `calculatePoolDistr'` admits a pool to the distribution
  on `spssNumDelegators spss > 0` — the count of *registered delegators*, not of delegators with
  stake — so a pool whose delegators all hold zero stake is present with
  `individualPoolStake = 0`, while a pool with no delegator records at all is absent. On a normal
  network the difference is invisible: a zero-stake pool can never lead anyway. With `f = 1` the
  domain alone decides the outcome — present with zero stake means every block from that issuer is
  accepted; absent means `VRFKeyUnknown` (and, via PRA-22, `NoCounterForKeyHashOCERT` for its opcert).
- **Naive-implementation trap**: "optimising" the pool distribution by dropping zero-stake pools —
  which RWD-22 already flags as a serialisation difference, but which becomes a *validity*
  difference on an `f = 1` test network, i.e. exactly the networks conformance suites run on.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388`
  (the `activeSlotVal f == maxBound` short-circuit, quoted in PRA-05) together with
  `cl/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:471-488`
  ```haskell
  calculatePoolDistr' includeHash (SnapShot _ activeStake stakePoolSnapShot) =
    let toIndividualPoolStake poolId spss = do
          guard (includeHash poolId)
          guard (spssNumDelegators spss > 0)
  ```
  and the pool lookup that consumes the domain,
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:558-561`
  (`r = maybe 0 SL.individualPoolStake $ Map.lookup keyHash poolDistr`, PRA-44).
- **Consequence if wrong**: on an `f = 1` conformance network, every block from a zero-stake pool is
  accepted by one implementation and rejected by the other.
- **Test vector**: `f = 1`. Pool `P` with one registered delegator holding `Coin 0`, and pool `Q` with
  no delegator record. `P` must be in `nesPd` with `individualPoolStake = 0` and its headers must
  validate (`sigma = 0`, leader check `True`); `Q` must be absent and its headers must fail
  `VRFKeyUnknown`. With `f = 1/20` both pools' headers fail the leader check instead (PRA-06).
- **Existing golden data**: `cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:130-136`
  (`testVRFCheckWithActiveSlotCoeffOne`) covers the `f = 1` half only.

---

### PRA-52: `checkLeaderNatValue` has a degenerate `certNat == certNatMax` branch that does not use `fromRational`
- **Severity**: COSMETIC (unreachable by construction)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the branch is unreachable while `certNat < certNatMax` holds, so Bean may assert or reject there instead of reproducing the fallback.
- **Applies to**: TPraos and Praos, all eras
- **Behaviour**: `recip_q` is *not* unconditionally
  `fromRational (certNatMax % (certNatMax - certNat))` as PRA-01's paraphrase suggests. The code first
  tests whether `certNatMax - certNat` is non-zero; only then does it take that ratio. When
  `certNat == certNatMax` it falls back to `fromIntegral @Natural @FixedPoint certNatMax` — a
  different conversion of a different quantity, and one that would make the comparison
  `2^256 >= acc'` trivially `ABOVE` (not a leader). The branch is unreachable in practice:
  `assertBoundedNatural` guarantees `certNat < certNatMax` because the value is a big-endian reading
  of a fixed-width byte string and `certNatMax = 2^(8*len)`.
- **Naive-implementation trap**: implementing the paraphrase and dividing by zero, or trapping the
  degenerate case with a different fallback (e.g. "leader") than the ledger's. Also: assuming the
  bound is `2^n - 1` rather than `2^n` (PRA-07), which would make the branch reachable.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:396-399`
  ```haskell
    recip_q =
      case nonZero . toInteger $ certNatMax - certNat of
        Just d -> fromRational (toInteger certNatMax %. d)
        Nothing -> fromIntegral @Natural @FixedPoint certNatMax
  ```
- **Consequence if wrong**: none on any real input; a crash or a wrong answer only if the caller
  supplies `certNat == certNatMax`, which `assertBoundedNatural` prevents.
- **Test vector**: `certNat = certNatMax = 2^256` ⇒ `recip_q = MkFixed (2^256 * 10^34)` and the
  result is `ABOVE` (not leader) at iteration 1 for any `sigma`. Reaching it requires bypassing
  `assertBoundedNatural`.
- **Existing golden data**: NONE.

---

## Reusable golden data (paths)

| What | Path |
|---|---|
| Era-tagged header CBOR, all 7 Shelley-based eras | `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*` (KES signatures valid only in the four TPraos-era files, and only at `t = 0` — PRA-25) |
| Full blocks (body **hash** cross-check; the size field is a fixture constant) | `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*` (PRA-34 positive, PRA-33 negative) |
| `ChainDepState` / `PraosState` / `TPraosState` CBOR (nonces, opcert counters) | `ol/ouroboros-consensus-cardano/golden/cardano/disk/ChainDepState_*`, `ol/ouroboros-consensus-cardano/golden/shelley/disk/ChainDepState` |
| Header hash + `AnnTip` | `ol/ouroboros-consensus-cardano/golden/{shelley,cardano}/disk/{HeaderHash,AnnTip}*` |
| Mutated-header generator + expected error map (Praos only) | `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs`, driver `ol/ouroboros-consensus-cardano/src/unstable-cardano-tools/Cardano/Tools/Headers.hs` (`gen-header --generate N` emits JSON with hex CBOR headers + all signing keys) |
| Header CDDL (per era) | `cl/eras/{shelley,allegra,mary,alonzo,babbage,conway,dijkstra}/impl/cddl/data/*.cddl` |
| Leader-check property/unit tests | `cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:130-219`, `cl/libs/non-integral/test/Tests/Cardano/Ledger/NonIntegral.hs` |
| Chain-order / tiebreaker tests | `ol/ouroboros-consensus-protocol/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs` |

**Gap**: there is **no** committed golden for `unActiveSlotLog`, for `mkSeed`/`mkInputVRF`, for `⭒`,
for the `"L"`/`"N"` range extension, or for a leader-check boundary value. Those are exactly the
places a reimplementation is most likely to be silently wrong, so they should be the first vectors
generated from GHCi and committed to the Java project. Add an opcert with non-zero `n` and `period`
to that list (PRA-20).

**Golden data that is not what it looks like** (verified byte by byte, 2026-09-03; do not reach for
these without reading the corresponding finding first):

| Golden | What it actually is |
|---|---|
| `Header_{Babbage,Conway,Dijkstra}` | serialisation fixtures. Their 448-byte KES signatures verify at **no** evolution index `t ∈ [0,64)` over their own bodies, although the vkey hash chain is consistent. Only `Header_{Shelley,Allegra,Mary,Alonzo}` carry signatures that verify, and only at `t = 0`. (PRA-25) |
| `Block_*`, `block_body_size` | every era declares `2345`, while the bodies measure 2985 (Babbage) and 1520 (Shelley) bytes. Negative vectors for PRA-33. The body *hashes* over the same segmentation match the headers exactly, so PRA-34 is fully confirmed by them. |
| `Header_*` opcert | `n = 0`, `period = 0`, so all sixteen integer bytes of the signable preimage are zero and a little-endian implementation verifies it too. Cannot discriminate byte order. (PRA-20) |
