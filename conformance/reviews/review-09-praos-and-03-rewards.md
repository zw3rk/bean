# Adversarial review: `09-praos-vrf-nonces-opcert.md` (PRA-01..47) and `03-rewards-epoch-boundary.md` (RWD-01..50)

Ground truth used (read-only, working copies as checked out):

| repo | HEAD |
|---|---|
| `cl/` = cardano-ledger | `a8202cd7f36e7be1029a581c21c75ed85ecabc55` |
| `ol/` = ouroboros-consensus | `0ce94ef215312633d44d049ea1a7e30eb4b3deb6` |
| `cb/` = cardano-base | working copy |
| `cn/` = cardano-node | working copy (`master`) |

Method: every cited line was re-read; every numeric claim was recomputed in Python with
`fractions.Fraction`, `decimal` (80–120 digit contexts) and an independent re-implementation of
`Data.Fixed E34` + `Cardano.Ledger.NonIntegral` written for this review
(`scratchpad/review_fp.py`, `review_fp2.py`, `review_bytes.py`, `review_rwd.py`; all listed in
"Recomputed constants"). Byte-level claims were checked against the committed consensus goldens with
`hashlib.blake2b`, a pure-Python Ed25519 verifier (RFC 8032) and a Sum6KES verifier written for this
review. No Haskell toolchain is available on this machine; everything that depends on running GHC is
listed under UNVERIFIABLE.

---

## Verdict summary

### `09-praos-vrf-nonces-opcert.md` — 47 findings

| verdict | count | IDs |
|---|---|---|
| CONFIRMED | 40 | PRA-01, 04, 05, 06, 07, 08, 09, 10, 11, 12, 13, 14, 15, 17, 18, 19, 20, 21, 22, 24, 26, 27, 28, 29, 30, 31, 32, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 45, 46, 47 |
| CORRECTED | 7 | PRA-02 (error magnitude "9.4e26 ulps" is 9.4e8 ulps; both constants hold), PRA-03 (window is ~1.16e43, not ~1.16e19), PRA-16 (vector says epoch 208, must be 209), PRA-23 (slot 12831999 is period 99, not 98), PRA-25 (Praos-era golden KES signatures do not verify), PRA-33 (golden `block_body_size` does not match the golden body), PRA-44 (`x` is …282, not …283) |
| REFUTED | 0 | — |
| UNVERIFIABLE | 0 | — (residual items listed under "Gaps → Unverifiable residue") |
| DUPLICATE | 0 | — |

### `03-rewards-epoch-boundary.md` — 50 findings

| verdict | count | IDs |
|---|---|---|
| CONFIRMED | 43 | RWD-01, 03, 05, 06, 07, 08, 10, 11, 12, 13, 14, 15, 16, 17, 19, 20, 21, 22, 23, 24, 25, 26, 27, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 47, 48, 49, 50 |
| CORRECTED | 5 | RWD-02 (vector is self-contradictory), RWD-09 (two denominators, not three), RWD-18 (negative reward is unreachable), RWD-28 (TPraos and RUPD claims are wrong; only the Babbage-nonce claim stands), RWD-45 (golden format has 6 fields with `GT|LT`; rounding is floor, not truncation) |
| REFUTED | 0 | — |
| UNVERIFIABLE | 1 | RWD-04 (code-level discrepancy CONFIRMED and extended; whether it fired on mainnet cannot be decided from source) |
| DUPLICATE | 1 | RWD-46 (duplicates PRA-02; its own text is correct) |

---

## The RWD-28 vs PRA-14 contradiction

**Determination: PRA-14 is right about the epoch-nonce freeze. RWD-28 is wrong in two of its three
sentences.** The two catalogues talk about *three different fields* that both happen to be called
"(randomness) stabilisation window". Neither catalogue lists the consumer map, which is why they
collide.

### The three windows and every consumer

| value | definition | consumers (non-test) |
|---|---|---|
| `Globals.stabilityWindow` = `computeStabilityWindow k f` = ⌈3k/f⌉ | `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-21`; set in `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:786-787` (ledger Globals, all eras) and `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:417` (TPraos consensus Globals) | TPraos candidate-nonce freeze `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:64,72`; MIR deadline `…/Shelley/Rules/Deleg.hs:439`; genesis-delegation activation `…/Deleg.hs:344`; point of no return (×2) `cl/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:108-113`; ledger-view forecast range `ol/…/Shelley/Ledger/SupportsProtocol.hs:117,127`, `ol/…/Cardano/CanHardFork.hs:416`, `ol/…/Shelley/ShelleyHFC.hs:341-342` |
| `Globals.randomnessStabilisationWindow` = `computeRandomnessStabilisationWindow k f` = ⌈4k/f⌉ | `StabilityWindow.hs:28-35`; set in `Genesis.hs:788-789` (ledger Globals, **all eras, no Babbage exception**) and `TPraos.hs:418` | **only** `RUPD`: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:112` |
| `PraosParams.praosRandomnessStabilisationWindow` | `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:720-725` = 4k/f for the shared `praosParams`; **overridden to 3k/f at `Node.hs:818-828` for Babbage only**; Conway `Node.hs:845-847` and Dijkstra `Node.hs:864-866` use `praosParams` unchanged | **only** the Praos candidate-nonce freeze `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519` |

The exact predicates:

```haskell
-- cl/…/TPraos/Rules/Updn.hs:64,69-75   (Shelley, Allegra, Mary, Alonzo)
sp <- liftSTS $ asks stabilityWindow                       -- 3k/f
… (if s +* Duration sp < firstSlotNextEpoch then eta_v ⭒ eta else eta_c)

-- ol/…/Protocol/Praos.hs:506-521           (Babbage, Conway, Dijkstra)
reupdateChainDepState _cfg@(PraosConfig PraosParams{praosRandomnessStabilisationWindow} ei) b slot tcs = cs
  { …, praosStateCandidateNonce =
        if slot +* Duration praosRandomnessStabilisationWindow < firstSlotNextEpoch
          then newEvolvingNonce else praosStateCandidateNonce cs }

-- ol/…/Cardano/Node.hs:818-828             (Babbage override, 3k/f)
partialConsensusConfigBabbage = praosParams
  { praosRandomnessStabilisationWindow = SL.computeStabilityWindow (…sgSecurityParam…) (…sgActiveSlotsCoeff…) }

-- cl/…/Shelley/Rules/Rupd.hs:112-119       (RUPD, every era)
sr <- asks randomnessStabilisationWindow                   -- 4k/f from Genesis.hs:788-789
let slot = epochInfoFirst ei e +* Duration sr … (slotsPerEpoch, slot, slot +* Duration sr, …)
```

So, per era:

| era | candidate-nonce freeze window | RUPD start window | MIR deadline / forecast / point-of-no-return |
|---|---|---|---|
| Shelley, Allegra, Mary, Alonzo (TPraos) | **3k/f** (`Globals.stabilityWindow`, `Updn.hs:64`) | 4k/f | 3k/f (×2 for point of no return) |
| Babbage (Praos) | **3k/f** (`Node.hs:824-827`) | 4k/f | 3k/f |
| Conway, Dijkstra (Praos) | **4k/f** (`Node.hs:720-725`, `:847`, `:866`) | 4k/f | 3k/f |

RWD-28's sentence "For all TPraos eras it is `computeRandomnessStabilisationWindow k f = ceiling (4k/f)`"
is true only for the *ledger* `Globals` field, which the nonce code never reads; the TPraos nonce
freeze reads `stabilityWindow` (3k/f). Its sentence "This changes both when `RUPD` starts pulsing and
when the epoch nonce is frozen" is false for RUPD: the Babbage override lives in the consensus
`PraosParams` and does not touch `Globals.randomnessStabilisationWindow`, so RUPD starts at 4k/f in
Babbage exactly as in every other era. PRA-14 is correct as written (its `Node.hs:816` cite is the type
signature; the assignment is at 818-828). PRA-39's separate claim that the *forecast* range always uses
3k/f is also correct (`SupportsProtocol.hs:117,127`).

### Mainnet slot numbers (k = 2160, f = 1/20, epoch length 432000, epoch 208 starts at slot 4492800)

3k/f = ⌈3·2160·20⌉ = **129600**; 4k/f = **172800**. With `S` = first slot of epoch `e`,
`S(e) = 4492800 + 432000·(e − 208)`:

| quantity | formula | epoch 208 | epoch 365 (first Babbage, external fact) | epoch 507 (first Conway, external fact) |
|---|---|---|---|---|
| first slot `S` | | 4 492 800 | 72 316 800 | 133 660 800 |
| last slot that still updates the candidate nonce, 3k/f (Shelley–Babbage) | `S + 432000 − 129600 − 1 = S + 302399` | 4 795 199 | 72 619 199 | (n/a, Conway) 133 963 199 |
| candidate frozen from, 3k/f | `S + 302400` | 4 795 200 | 72 619 200 | — |
| last updating slot, 4k/f (Conway+) | `S + 259199` | (n/a) 4 751 999 | (n/a) 72 575 999 | 133 919 999 |
| candidate frozen from, 4k/f | `S + 259200` | — | — | 133 920 000 |
| RUPD: `RewardsTooEarly` while `slot <= S + 172800`; first pulse at | `S + 172801` (every era) | 4 665 601 | 72 489 601 | 133 833 601 |
| RUPD forced completion from | `S + 345601` | 4 838 401 | 72 662 401 | 134 006 401 |
| MIR certificate last valid slot (`slot < S_next − 129600`) | `S + 302399` | 4 795 199 | 72 619 199 | — |

Python used:

```python
k=2160; f=Fraction(1,20); sw=ceil(3*k/f); rsw=ceil(4*k/f)          # 129600, 172800
for e in (208,365,507): S=4492800+432000*(e-208); print(S, S+432000-sw-1, S+432000-rsw-1, S+rsw+1, S+2*rsw+1)
```

Difference between the two nonce windows: 43 200 slots (12 h) of headers that Babbage folds into the
epoch nonce and Conway does not.

---

## Recomputed constants

Model (independent of the catalogue's `fixedpoint.py`; the two agree on every value below):

```python
# review_fp.py — Data.Fixed E34 + Cardano.Ledger.NonIntegral (cl a8202cd7, NonIntegral.hs:18-209)
RES = 10**34
class FP:                                   # MkFixed raw
    I  = lambda n: FP(n*RES)                # fromInteger
    Q  = lambda q: FP((q.numerator*RES)//q.denominator)     # fromRational = floor
    __mul__     = lambda a,b: FP((a.r*b.r)//RES)             # div  -> floor
    __truediv__ = lambda a,b: FP((a.r*RES)//b.r)             # div  -> floor
    ceiling = lambda a: -((-a.r)//RES); floor = lambda a: a.r//RES
EPS = ONE / hpow(FP.I(10), 24)             # eps = 1/10^24  -> raw 10^10 (asserted)
def taylorExp(maxN,n,x,lastX,acc,divisor):  # NonIntegral.hs:184-190 (guard order preserved)
    while True:
        nextX=(lastX*x)/divisor
        if maxN==n: return acc
        if abs(nextX)<EPS: return acc
        n+=1; lastX=nextX; acc=acc+nextX; divisor=divisor+ONE
def exp_(x):                                # :176-182
    if x<ZERO: return ONE/exp_(-x)
    n,x_=scaleExp(x)                        # (ceiling x, x / fromIntegral (ceiling x))
    if n==0: return ONE                     # ipow x' 0 == 1, x' never forced
    return ipow(taylorExp(1000,1,x_,ONE,ONE,ONE), n)
EXP1=exp_(ONE)
def cf(maxN,x):                             # :89-111 with as = x : map (*x) (logAs 1), bs=[1,2..]
    ... aN=bn*aNm1+an*aNm2; bN=bn*bNm1+an*bNm2; xn=aN/bN
    ... return xn when maxN==n or (lastVal and abs(lastVal-xn)<EPS)
def findE(e,x): l,u=bound(e,x,ONE/e,e,-1,1); return contract(e,x,l,u)   # :117-158
def ln_(x): n,xp=splitLn(x); return FP.I(n)+lncf(1000,xp)             # :162-174
FP_PRECISION=hpow(FP.I(10),34)
def unActiveSlotLog(f): return (FP_PRECISION*ln_(ONE-FP.Q(f))).floor()   # BaseTypes.hs:742-756
def taylorExpCmp(boundX,cmp_,x):             # :196-209
    maxN=1000;n=0;err=x;acc=ONE;divisor=ONE
    while True:
        if maxN==n: return ('MaxReached',n,None)
        divisor2=divisor+ONE; nextX=err; err2=(err*x)/divisor2; acc2=acc+nextX
        errorTerm=abs(err2*boundX)
        if cmp_>=acc2+errorTerm: return ('ABOVE',n+1,acc2)
        if cmp_<acc2-errorTerm:  return ('BELOW',n+1,acc2)
        n+=1;err=err2;acc=acc2;divisor=divisor2
def checkLeaderNatValue(certNat,certNatMax,sigma,f):   # BlockHeader.hs:380-402
    c=FP(unActiveSlotLog(f)); d=certNatMax-certNat
    recip_q=FP.Q(Fraction(certNatMax,d)) if d else FP.I(certNatMax)
    x=-(FP.Q(sigma)*c)                                  # -fromRational σ * c  == negate (… * c)
    return taylorExpCmp(FP.I(3),recip_q,x)
```

Cross-validation of the model: it reproduces, digit for digit, line 1 of
`cl/libs/non-integral/reference/golden_tests_result.txt` (generated by the independent C
reference) — see the RWD-45 row — and the catalogue's own model gives identical values.

| ID | claimed value | expression evaluated | my value | agree? |
|---|---|---|---|---|
| PRA-02 | `exp' 1 = 2.7182818284590452353602874043083282` | `exp_(ONE).show()` | `2.7182818284590452353602874043083282`; true e = 2.71828182845904523536028747135266…, diff −670 443 342 ulps (−6.7e−26) | **agree** |
| PRA-02 | `unActiveSlotLog (1/20) = -512932943875505334261962382072846` | `unActiveSlotLog(Fraction(1,20))` | `-512932943875505334261962382072846` | **agree** |
| PRA-02 | exact `floor(10^34·ln 0.95) = -512932943875505334261961442546873` | `int((Decimal(19)/Decimal(20)).ln()*10**34).to_integral_value(ROUND_FLOOR)` at prec 80 | `-512932943875505334261961442546873` (ln 0.95 = −0.051293294387550533426196144254687238…) | **agree** |
| PRA-02 | "9.4e26 ulps away" | ledger − exact | **−939 525 973 ulps = −9.395e−26 absolute** (the 26th decimal, as the finding also says) | **disagree on the magnitude wording only** |
| PRA-02 | `f = 1/10 → -1053605156578263012275011457218206` | `unActiveSlotLog(Fraction(1,10))` | same; exact floor is `-1053605156578263012275009808393128` | **agree** |
| PRA-02 | `f = 1/2 → -6931471805599453094172321354910343` | `unActiveSlotLog(Fraction(1,2))` | same; exact floor is `-6931471805599453094172321214581766` | **agree** |
| PRA-02 | `f = 1 → 0` | `unActiveSlotLog(1)` (special case `v == maxBound`) | `0` | **agree** |
| PRA-01 | boundary `certNat = 0x00035c895f38dbf790b5d2d04e005a769eff1e0a5310f4bb9d5aa111c0c53e5b` = `5939205398991530234381696422225651352369740341546874764426561457582587483` ⇒ BELOW, 7 iterations; +1 ⇒ ABOVE, 7 iterations | binary search on `checkLeaderNatValue(n, 2**256, 1/1000, 1/20)` for the largest BELOW | identical integer and hex; `b` → `('BELOW', 7)`, `b+1` → `('ABOVE', 7)` | **agree** |
| PRA-01 | exact `floor(2^256·(1−(19/20)^(1/1000))) = 5939205398991530234381685543859922839726631303833192181444069811438729092` | `Decimal` prec 120 | identical; ledger boundary − exact = 10878365728512643109037713682582982491646143858391 (≈1.09e49, i.e. relative 9.4e−29) | **agree** |
| PRA-03 | `fromRational (1/1000) = MkFixed 10^31`; `x = MkFixed 512932943875505334261962382073` | `FP.Q(1/1000).r`; `(-(FP.Q(1/1000)*c)).r` | `10^31`; `512932943875505334261962382073` | **agree** |
| PRA-03 | truncation gives `…072` | `-((-(s.r*c.r))//RES)` negated | `512932943875505334261962382072` | **agree** |
| PRA-03 | truncation moves the boundary to `5939205398991530234381696422214073331256625160504424715773463757413339070` | same binary search with `x_trunc` | identical | **agree** |
| PRA-03 | "disagreement window of ~1.16e19 VRF values" | `b_floor − b_trunc` | **11578021113115181042450048653097700169248413 ≈ 1.158e43** (≈2^143; = 1e−34 of 2^256, i.e. exactly one E34 ulp of the threshold) | **disagree** |
| PRA-04 | `recip_q = 1.0000512946099110675129211999024013 ⇒ BELOW @7`, `…024014 ⇒ ABOVE @7` | `taylorExpCmp(FP.I(3), FP(int("10000512946099110675129211999024013")), x)` | `('BELOW', 7)` / `('ABOVE', 7)`; these are exactly the `recip_q` of `b` and `b+1` above | **agree** |
| PRA-06 | `sigma = 0` ⇒ ABOVE, including `certNat = 0` (`recip_q = 1`) | `taylorExpCmp(3, recip_q, ZERO)` for certNat ∈ {0, 12345, 2^256−1} | all `('ABOVE', 1)`; `recip_q(0) = 1.000…0` exactly | **agree** |
| PRA-05 | `f = 1` ⇒ `True` unconditionally | code path `activeSlotVal f == maxBound` (`BlockHeader.hs:381-388`) + `unActiveSlotLog = 0` | confirmed | **agree** |
| PRA-44 | `fromRational (1/3) = MkFixed 3333333333333333333333333333333333` | `FP.Q(Fraction(1,3)).r` | 34 threes | **agree** |
| PRA-44 | `x = MkFixed 170977647958501778087320794024283` | `(-(FP.Q(1/3)*c)).r` | **`170977647958501778087320794024282`** (|c|/3 = …282 exactly; |c|·(10^34−1)/3/10^34 = …281.999…; floor of the negative product is −…282; negate → …282). The catalogue's own `fixedpoint.py` also yields …282 | **disagree (off by one ulp)** |
| PRA-07 | `certNat_Praos(00..3f) = 41060379530922644769937137305613421138016001788085101095142105769850366079147` | `int.from_bytes(blake2b256(b"L"+bytes(range(64))),'big')` | identical | **agree** |
| PRA-13 | `seedEta = 81e47a19…f15c`, `seedL = 12dd0a6a…3a60` | `blake2b256(be64(0))`, `blake2b256(be64(1))` | identical; `seedL` occurs 4× in `ChainDepState_Babbage`, and in `_Shelley`, `_Conway` | **agree** |
| PRA-09 | preimage `000000000000002a‖1e39d1…969f` (40 B); `mkInputVRF = 84cf4a08…d260`; `mkSeed seedEta = 052b3011…233c`; `mkSeed seedL = 96124062…e800`; neutral: `f3b5159b…a32b` | `blake2b256(be64(42)+eta0)`, XOR with seeds, `blake2b256(be64(42))` | all identical | **agree** |
| PRA-10/11 | `H("L"‖out) = 5ac759eb…30ab`, `H("N"‖out) = b1b5e04a…47c0`, `H(H("N"‖out)) = b19e6549…9248`, `H(out) = 10d8e6d5…87f5` | hashlib | all identical | **agree** |
| PRA-12 | `a ⭒ b = 43145816…3c71` (and `a = H("a")`, `b = H("b")`) | `blake2b256(a+b)` | identical; `a == H(b"a")`, `b == H(b"b")` | **agree** |
| PRA-19 | (formula only) `H(H(a‖b)‖c)` with `c = H("c")` | computed | `c = ed540229…978a`; `(a⭒b)⭒c = 350bf288…bc8c`; `a⭒(b⭒c) = 1a51916a…71e5` (differ ⇒ associativity matters) | n/a (values now available) |
| PRA-26 | parent vkey `= 43145816…3c71`, `hashVerKeyKES = H(that)` | computed | `H(parent) = c454cffc…f46c` | **agree** |
| PRA-29 | `bhHash(Header_Shelley 996 B) = b1244923…8c0c`; `headerHash(Header_Babbage 849 B) = e03813e4…8e79` | `blake2b256(file[7:])` | identical; envelope lengths (`5903e4` = 996, `590351` = 849) match | **agree** |
| PRA-27/28 | signed slices 397 B (`8a 03 09 5820 bb30a4…`) and 544 B (`8f 03 09 5820 …`); `59 01c0` + 448 B | CBOR walk of the goldens | body item `[1,398)` / `[1,545)`, 10 / 15 elements, signature item ends exactly at file end | **agree** |
| PRA-20 | 48-byte preimage `d298da38…7db5 ‖ 00×8 ‖ 00×8`, `sigma` verifies under issuer `8a88e3dd…6f5c` | pure-Python Ed25519 (RFC 8032) | `True`; CBOR-shaped and 4-byte-period preimages `False`; **little-endian preimage also `True`** (n = period = 0 is endianness-blind — see Vector quality) | **agree** |
| PRA-25 | Sum6 layout `ed25519(64) ‖ (vk0,vk1)×6`, verification recursion | Sum6KES verifier over the golden bodies | `Header_Shelley/Allegra/Mary/Alonzo`: verify **True at t = 0** (and only t = 0); **`Header_Babbage/Conway/Dijkstra`: verify for no t ∈ [0,64)** although the 6-level vkey hash chain is consistent and the leaf key (`cc6a5ab5…30ac16`) equals the TPraos goldens' leaf key | layout **agree**; golden claim **disagree** |
| PRA-34 | body hash = `H(H(bodies)‖H(wits)‖H(aux)[‖H(invalid)])` | segment split by CBOR walk | `Block_Babbage`: `H(2037 B ‖ 779 B ‖ 168 B ‖ 1 B hashes) = 5e9f89d8…29c1` = header field; `Block_Shelley`: 3 parts (945/546/29) → `c6be5b19…0ff9` = header field; hashing the raw concatenation does not match | **agree** |
| PRA-33 | golden `block_body_size = 2345` "must equal" the body length | sum of segment lengths | **Babbage 2985, Shelley 1520** — the goldens declare a fixture constant; they would fail `WrongBlockBodySizeBBODY` | **disagree** |
| PRA-42 | `blake2b256(mainnet-shelley-genesis.json, 2486 B) = 1a3be38b…6d81` = `mainnet-config.json:28` | hashlib | identical; genesis constants (`activeSlotsCoeff 0.05`, `securityParam 2160`, `epochLength 432000`, `slotsPerKESPeriod 129600`, `maxKESEvolutions 62`, `maxBlockHeaderSize 1100`, `decentralisationParam 1`, `extraEntropy NeutralNonce`) all present at lines 2, 8, 10-12, 15, 62, 64, 66, 67 | **agree** |
| PRA-43 | `ChainDepState_Babbage` tail `82 00 88 8201 01 a2… 8201 5820 12dd… ×2 8100 8100 8201 5820 12dd… ×2` | hex dump | identical; `ChainDepState_Shelley` tail is `82 01 82 81 01 83 83 …` (version 1, `[slot]`, 3-field `ChainDepState`, 3-field `PrtclState`, 2-field `TicknState` with `8100`) | **agree** |
| PRA-14/15 | 3k/f = 129600, 4k/f = 172800; last update slot `S+302399` / `S+259199`; `259199+172800 = 431999 < 432000`, `259200+172800 = 432000 ≮ 432000` | `ceil(3*2160/Fraction(1,20))` etc. | identical | **agree** |
| PRA-23 | `c0 = 100`, `maxKESEvo = 62`: valid `kp ∈ [100,161]`; slot 20995199 → 161, 20995200 → 162; **slot 12831999 → 98** | `s // 129600` | 161, 162, **99** (129600·99 = 12830400 ≤ 12831999) | **disagree on the third** |
| PRA-24 | slot 0→0, 129599→0, 129600→1, 4492800→34 | `s // 129600` | identical | **agree** |
| PRA-36 | `d=1/10`: `{0,10,20,30}`; `d=7/10`: 22 listed slots; `d=7/100, s=99`: exact False, double True; other failures at (14,49),(17,299),(28,24),(55,99),(56,24),(68,74) | `ceil(s*d) < ceil((s+1)*d)` exact vs `float` | identical sets; float sweep over `n<100, s<500` also finds (34,149), (54,449), (81,299) | **agree** (list not exhaustive, which it does not claim) |
| PRA-37 | slot 0 → idx 0; 19 → NonActive; 20 → idx 1; 140 → idx 0 (7 keys, `ascInv = 20`) | exact ceiling/mod | identical | **agree** |
| PRA-39 | tip 1000: `maxFor = 130601`; 130600 ok, 130601 outside | `1000+1+129600` | identical | **agree** |
| PRA-40 | `start=100 ⇒ kesEndPeriod=162`; `cur=161 ⇒ InKESRange 61`; `cur=162 ⇒ AfterKESEnd` | `HotKey.hs:109-118, 264` | confirmed | **agree** |
| RWD-45 | golden line 1 (f = 1/10) | model on `x=316062503231783982496461919898042368, a=5865013193009163321692591692447744, b=1895918630561931913234392819957760` | `exp'(x) = 53262323617465.7447904084995145700716043256147105`, `-ln'(a) = 0.5335803614437092257576190187695274`, `1-(1-f)***b = 0.0197773080577809000171249624626691`, `taylorExpCmp 3 (1/(1-a)) (-b·ln'(1-f)) = ABOVE @1 acc 1.0199754964561285025944175825768071` — all six golden fields reproduced (`GT 1`) | **agree** (and the format claim is corrected below) |
| RWD-08 | `maxP = 812500` (`= 10562500/13`); saturation `1653846` for `σ = 1/500` and `1/200` | `maxPool'` in `Fraction` | `812500` exactly (10562500/13 is an integer); `21500000/13 = 1653846.15… → 1653846` both | **agree** |
| RWD-10 | `d = 4/5 ⇒ 1`; `d = 79999/100000 ⇒ 1/10` | `mkApparentPerformance` | identical | **agree** |
| RWD-11 | `appPerf = 3`, `poolR = 2437500` | `Fraction(30,1000)/Fraction(1,100)`, `floor(3·812500)` | identical | **agree** |
| RWD-13 | `272500`; `12500`; `0` | `12500 + floor(800000·(1/10 + 9/10·(1/4000)/(1/1000)))` | `800000·0.325 = 260000` → `272500`; boundaries `12500`, `0` | **agree** |
| RWD-14 | `90000` | `floor(800000·9/10·(1/8000)/(1/1000))` | `90000` exactly | **agree** |
| RWD-16 / appendix | `expectedBlocks 21600`, `eta 35/36`, `deltaR1 29_166_666_666_666`, `rPot 29_166_667_666_666`, `deltaT1 5_833_333_533_333`, `_R 23_333_334_133_333`; `blocksMade 30000 ⇒ min 1 eta = 1` | `Fraction` + `floor` | identical (`35/36·3/1000·1e16 = 87500000000000/3 = 29166666666666.67`) | **agree** |
| RWD-17 | `deltaR1 + ssFee == rPot` | | `True` | **agree** |
| RWD-09 | `sigma = 2/1000`, `sigmaA = 70/22000` | `Fraction(70e12, 35e15)`, `Fraction(70e12, 22e15)` | `1/500`, `7/2200` | **agree** (but see the denominator correction) |
| RWD-48 | `sigma' = 1/2000` with `l = 10, pR = 1/20000` | `min(1/1000, 1/500, 10/20000)` | `1/2000`; resulting `maxP = 387283` vs `774855` with `SNothing` (a0 = 3/10, nOpt = 500, R = 1e9) | **agree** |
| Appendix (PoolLifetime cross-check) | `deltaT8' = 317333333333`, `rewardPot8 = 1269333333333`, `deltaR8 = −330026666665`, `aliceRAcnt8 = 11654787878`, `bobRAcnt8 = 1038545454` | reconstruct with `testGlobals` (`activeSlotCoeff 0.9`, `EpochSize 100`, `cl/libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Core/Utils.hs:41,49`), `ppEx` (`d = 0.5`, `tau = 0.2`, `rho = 0.0021`), `reserves7 = 33999999999999900`, 1 block | `expectedBlocks = floor(0.5·0.9·100) = 45`, `eta = 1/45`, `deltaR1 = floor((1/45)(21/10000)·33999999999999900) = 1586666666666`, `deltaT1 = floor(0.2·1586666666666) = 317333333333 = deltaT8'`, `_R = 1269333333333 = rewardPot8`, `sum rs = 12693333332`, `deltaR2 = 1256640000001`, `deltaR = −1586666666666 + 1256640000001 = −330026666665 = deltaR8` (⇒ `ssFee = 0`) | **agree end-to-end**, with the note that `rewardPot8` is `_R` (it is stored as `rewardPotNM`, `PoolLifetime.hs:695-698`), not `rPot` |
| RWD-35 | `cEpoch = 100, eMax = 18`: 100 ✗, 101 ✓, 118 ✓, 119 ✗ | `cE < e <= cE + eMax` | identical | **agree** |
| RWD-26 | slot `2^32 + 7` → `7` | `& 0xffffffff` | `7` | **agree** |
| RWD-27/28/42 | RUPD `S+172800 ⇒ SNothing`, `S+172801 ⇒ start`, `S+345601 ⇒ force`; MIR `S−129601` valid / `S−129600` invalid | `determineRewardTiming` / `slot < firstSlot − sp` | identical | **agree** |
| RWD-31 | `d = 1/2`: even offsets are overlay slots | exact | `[0,2,4,6,8,10]` | **agree** |
| RWD-43 | (no numeric claim) | sample `l(0.005)` at `blocks=1, m=99, t=0.01` | double `−5.303267490302161` → float32 `0xc0a9b45e` (−5.303267478942871) → ×0.9f → `0xc098bbee` (−4.772940635681152) | n/a |

---

## Byte layouts (confirmed field by field)

All offsets are byte ranges `[start, end)`.

**`mkInputVRF slot eta0`** (`cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/VRF.hs:64-78`) and the inner
hash of **`mkSeed uc slot eta0`** (`cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:411-431`):

| offset | length | content |
|---|---|---|
| `[0,8)` | 8 | `slot` as unsigned **big-endian** `Word64` (`BS.word64BE`) |
| `[8,40)` | 32 or **absent** | `hashToBytes h` if `eta0 = Nonce h`; `mempty` if `NeutralNonce` (preimage is then 8 bytes) |

`inner = blake2b-256(preimage)`; `mkInputVRF = inner` (its `SignableRepresentation` is the raw 32 bytes,
`VRF.hs:60-61`); `mkSeed = uc_hash XOR inner` bytewise over `[0,32)` (`Hash.xor`), XOR skipped when
`uc = NeutralNonce`; `Seed`'s `SignableRepresentation` is the raw 32 bytes (`BaseTypes.hs:633-634`).
`runByteBuilder (8 + 32)` is a size hint only (`cl/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:103-105`).
Verified by the four PRA-09 vectors.

**`seedEta` / `seedL`** = `blake2b-256(be64 n)`, `n ∈ {0,1}` (`BaseTypes.hs:622-626`, `BlockHeader.hs:404-408`). Verified.

**Praos range extension** (`VRF.hs:97-134`):

| offset | length | content |
|---|---|---|
| `[0,1)` | 1 | ASCII `L` (0x4C) or `N` (0x4E) |
| `[1,65)` | 64 | `getOutputVRFBytes (certifiedOutput cert)` — the raw VRF output, not the proof |

`vrfLeaderValue = bytesToNatural(blake2b-256(...))` (big-endian, `cb/cardano-crypto-class/src/Cardano/Crypto/Util.hs:123-124`) against `2^256`;
`vrfNonceValue = Nonce(blake2b-256(blake2b-256("N"‖out)))` — two hashes. Verified.

**TPraos nonce contribution** `mkNonceFromOutputVRF = Nonce . castHash . hashWith getOutputVRFBytes`
(`BaseTypes.hs:615-619`): one blake2b-256 over the 64 raw bytes, no tag. Verified.

**`⭒`** (`BaseTypes.hs:607-612`): `[0,32) = hashToBytes a`, `[32,64) = hashToBytes b`, one blake2b-256;
`NeutralNonce` is a two-sided identity; no fixity declaration ⇒ `infixl 9`. Verified (and the two
associations of the PRA-19 triple differ).

**`OCertSignable`** (`cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:138-151`):

| offset | length | content |
|---|---|---|
| `[0,32)` | `fixedSize (VerKeyKES (KES c))` = 32 for `Sum6KES` (`SizeVerKeyKES (SumKES h d) = SizeHash h`, `cb/…/KES/Sum.hs:196`; `rawSerialiseVerKeyKES (VerKeySumKES vk) = hashToBytes vk`, `:207`) | the hot vkey — already a Blake2b-256 hash |
| `[32,40)` | 8 | `ocertN :: Word64`, big-endian |
| `[40,48)` | 8 | `unKESPeriod :: Word` widened, big-endian |

Ed25519 over the 48 bytes, no pre-hash. Verified: the golden `sigma` verifies under the golden
issuer key over exactly this preimage, and fails over a CBOR-shaped or 4-byte-period preimage.

**Header wire layout** (both protocols): file = `82 <era-index> d8 18 59 LL LL` (7 B) ‖ header;
header = `82` ‖ body ‖ `59 01 c0` ‖ 448-byte KES signature. Babbage: body `[1,398)` = 397 B, header 849 B;
Shelley: body `[1,545)` = 544 B, header 996 B. `bhHash`/`headerHash` = blake2b-256 over the whole
header bytes (`BlockHeader.hs:279-280`, `Praos/BlockHeader.hs:169-172`, `MemoBytes/Internal.hs:216-222`,
`Hashes.hs:348-352`). Verified against both goldens. Body element counts 15 (`8f`) / 10 (`8a`) verified.

**`Sum6KES` signature** (448 B; `cb/…/KES/Sum.hs:182-214`):

| offset | length | content |
|---|---|---|
| `[0,64)` | 64 | innermost Ed25519 signature |
| `[64,128)` | 32+32 | `vk0`, `vk1` of the deepest `Sum1` level (raw Ed25519 verification keys) |
| `[128,192)` … `[320,384)` | 32+32 each | levels 2..5 (Blake2b-256 hashes) |
| `[384,448)` | 32+32 | top-level pair; `blake2b-256(vk0‖vk1)` must equal the opcert `hot_vkey` |

Verification recursion: at a level with child period count `T`, go left with `t` if `t < T`, else right
with `t − T`. Verified: the four TPraos-era golden headers verify at `t = 0` with the golden `hot_vkey`;
a one-bit change in `protocol_version` breaks verification.

**Block body hash** (`cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:210-216`,
`cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:187-, :253`): blake2b-256 over the
concatenation of the blake2b-256 of each segment's CBOR (`bodies ‖ wits ‖ auxdata-map [‖ invalid-tx set]`).
Verified on `Block_Shelley` (3 segments: 945/546/29 B) and `Block_Babbage` (4 segments: 2037/779/168/1 B).

**`ChainDepState_Babbage` tail** = `82 00` (version 0) `88` (8) `82 01 01` (`At 1`) `a2 …` (2 counters)
`8201 5820 12dd…` (evolving) `8201 5820 12dd…` (candidate) `81 00` (epoch) `81 00` (previous epoch)
`8201 5820 12dd…` (lab) `8201 5820 12dd…` (last-epoch-block). `ChainDepState_Shelley` tail = `82 01`
(version 1) `82` `81 01` (`[slot]`) `83` `83 a2… 8201… 8201…` (`PrtclState`) `82 8100 8201…` (`TicknState`)
`8201…` (`labNonce`). The `[] / [slot]` encoding change is in `ol/ouroboros-consensus-protocol/CHANGELOG.md:6,35`
(0.13.0.0). Verified.

---

## Corrections

Each entry: catalogue text → actual truth → evidence → exact replacement text.

**PRA-02** — "Both give `-512932943875505334261961442546873` (floor of the true value) — 9.4e26 ulps away."
→ The two integers are right; the distance is 939 525 973 ulps (≈9.4e8 ulps, 9.4e−26 absolute).
Evidence: recomputation above. Replacement: "— 939 525 973 ulps (≈9.4e−26) away, i.e. the 26th decimal."
Also: `ln'` is consumed only by `mkActiveSlotCoeff` (`BaseTypes.hs:143,755`), `activeSlotLog` only by
`checkLeaderNatValue` (`BlockHeader.hs:395`), whose callers are `Overlay.hs:213`, `API.hs:634`,
`ol/…/Protocol/Praos.hs:553,599`, `ol/…/Protocol/TPraos.hs:445`; no other precision exists (the `Double`
`**` in `PoolRank.hs:126-132` feeds only `NonMyopic`, RWD-44). Add this consumer map to the finding.

**PRA-03** — "a deterministic disagreement window of ~1.16e19 VRF values." → The window is
`11578021113115181042450048653097700169248413 ≈ 1.16e43` values (≈2^143, i.e. one E34 ulp of the
threshold, relative 1e−34). Evidence: both boundaries recomputed exactly. Replacement: "a deterministic
disagreement window of ≈1.16e43 VRF values (≈2^143; relative width 1e−34 = one ulp of the 34-digit
threshold)."

**PRA-16** — Test vector: "checkable against mainnet epoch 208's nonce." → Epoch 208's nonce is the
genesis-hash nonce (`ol/…/Cardano/CanHardFork.hs:360-370`, PRA-42). The first `TICKN` new-epoch
transition happens at the boundary into **209**, where `ηh = NeutralNonce` and `extraEntropy = NeutralNonce`
give `epochNonce(209) = candidate nonce`. Replacement: "the first epoch nonce produced by `TICKN` —
epoch 209's — is exactly the candidate nonce frozen during epoch 208; epoch 208's nonce is the
genesis-hash nonce of PRA-42."

**PRA-23** — "`slot = 12831999` ⇒ `kp = 98` ⇒ `KESBeforeStartOCERT (KESPeriod 100) (KESPeriod 98)`."
→ `12831999 div 129600 = 99` (129600·99 = 12830400). Replacement: "`slot = 12831999` ⇒ `kp = 99` ⇒
`KESBeforeStartOCERT (KESPeriod 100) (KESPeriod 99)`" (or use slot `12830399` for `kp = 98`).

**PRA-25** — "Existing golden data: the `Header_*` golden files (full 448-byte signatures over real
bodies)." → Only the TPraos-era goldens carry valid signatures: `Header_Shelley`, `_Allegra`, `_Mary`,
`_Alonzo` verify at `t = 0` (only). `Header_Babbage`, `_Conway`, `_Dijkstra` verify at no `t ∈ [0,64)`
over their own 397-byte bodies (vkey hash chain consistent; leaf Ed25519 signature does not verify).
Evidence: `review_bytes.py`, Sum6 verifier. Replacement: "Existing golden data: `Header_{Shelley,Allegra,Mary,Alonzo}`
(valid Sum6KES signatures at `t = 0`). The Praos-era `Header_{Babbage,Conway,Dijkstra}` goldens are
serialisation fixtures whose KES signatures do **not** verify over their bodies; use them only for layout,
or generate positive Praos vectors with `gen-header`."

**PRA-33** — Test vector: "the header's `block_body_size` field (`19 0929` = 2345 in `Header_Babbage`)
must equal the byte length of `bodies_array || wits_array || auxdata_map` of the corresponding block."
→ The goldens declare `2345` in every era, but `Block_Babbage`'s body is 2037+779+168+1 = **2985** B and
`Block_Shelley`'s is 945+546+29 = **1520** B; both goldens would fail `WrongBlockBodySizeBBODY`.
Replacement: "The committed `Block_*` goldens declare `block_body_size = 2345` regardless of their actual
body (2985 B for Babbage incl. the 1-byte invalid-tx set `80`; 1520 B for Shelley), so they are
*negative* vectors for this rule. Positive vector: re-encode with the measured sizes, or assert
`WrongBlockBodySizeBBODY (Mismatch 2985 2345)` on `Block_Babbage`." Note the Alonzo+ segment set is
confirmed to include the invalid-tx segment (`Alonzo/BlockBody/Internal.hs:181-185`, `listLen 4`).

**PRA-44** — "`x = MkFixed 170977647958501778087320794024283`." → `170977647958501778087320794024282`
(`|c|·(10^34−1)/3` divided by `10^34` is `…281.999…`; floor of the negative product is `−…282`;
negated `…282`). The catalogue's own `fixedpoint.py` also gives `…282`. Replacement: "`x = MkFixed 170977647958501778087320794024282`."

**PRA-14** (minor, no verdict change) — evidence cite `Node.hs:816` is the type signature; the override
is `Node.hs:818-828` (field at 824-827); shared default at `Node.hs:720-725`; Conway `:845-847`,
Dijkstra `:864-866`.

**PRA-17** (minor) — `API.hs:560` → the assignment is `API.hs:563`. **PRA-21** — `Praos.hs:648` → the
two counter checks are at `Praos.hs:652-653`. **PRA-31** — `Chain.hs:71-82` → `chainChecks` spans
`cl/eras/shelley/impl/src/Cardano/Ledger/Chain.hs:65-83` (the version comes from `ccProtocolVersion ccd`).

**RWD-02** — Test vector: "`Set.fromList [Reward LeaderReward p 5, Reward LeaderReward p 7]` has size 1
and its single element has amount 5 (first inserted wins for `fromList`… verify … last-wins for
`fromList`, left-wins for `union`)." → Self-contradictory. Per `containers` (`Data.Set.insert`: "If the
set already contains an element equal to the given value, it is replaced with the new value";
`fromList` folds `insert`; `union` prefers the left set) the element has amount **7**, and
`Set.union {5} {7}` keeps **5**. (Not executed here — no GHC; see UNVERIFIABLE residue.) Replacement:
"`Set.fromList [Reward LeaderReward p 5, Reward LeaderReward p 7]` has size 1 with amount 7 (last
insert replaces); `Set.union (singleton (… 5)) (singleton (… 7))` has amount 5 (left-biased). The ledger
only ever builds these sets with `Set.singleton` + `Map.insertWith Set.union` / `Map.unionWith Set.union`
(`PulsingReward.hs:182, 262`), i.e. the *new* leader set is the left operand."

**RWD-04** (graded UNVERIFIABLE for its mainnet consequence; the description needs these fixes) —
"The historical implementation … aggregated per pool and then combined the per-pool maps with a
left-biased `Map.union` in a right-associative fold over the pool map in ascending pool-id order, so the
smallest pool id won regardless of leader/member." → Incomplete. The code that ran for the whole
mainnet Shelley era (`git show e06a1b1c98:shelley/chain-and-ledger/executable-spec/src/Shelley/Spec/Ledger/Rewards.hs`,
2020-09-14; identical shape at `f8f7bd0552` 2020-07-29 and `a041bd1c24` 2020-10-14; `6e30ecf73c`
2020-12-15 adds only the `aggregatedRewards` switch) did three things:
(1) within a pool, `potentialRewards = Map.insert rewardAccount lReward mRewards` — the leader reward
*overrides* a member reward of the same credential (`:412-416`);
(2) **`rewards' = Map.filter (/= Coin 0) …` per pool** (`:417`) — zero rewards, including zero leader
rewards, are dropped *before* the cross-pool union;
(3) `rewards' = fold $ catMaybes …` over `Map.toList poolParams` (ascending pool id) — `Map`'s
`Monoid` is left-biased `union`, so the smallest pool id wins across pools.
The current `Set.deleteFindMin` rule (`Rewards.hs:176-181`, `Ord` at `libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80-83`)
therefore disagrees with history in **two** configurations, not one:
(a) member of pool A, leader of pool Z only, A < Z: history pays the member reward (700), current pays
the leader reward (300);
(b) **zero** leader reward from pool A and a non-zero member reward from a different pool B (either
order): history pays the member reward (its zero was filtered per pool), current pays 0 (the zero
`LeaderReward` is the `Set` minimum). This contradicts the rationale recorded in `5d1ed3ec00`
("zero values can serve as evidence that a member reward was overridden"), which is only valid
*within* one pool.
The flip in `5d1ed3ec00` (2021-03-02: `Ord` reversed and `Set.findMax` → `Set.findMin`) moved the
`TwoPools` expectation from `carlLeaderRewardsFromBob` to `carlLeaderRewardsFromAlice`, i.e. it fixed
the smallest-pool tie-break but not (a)/(b). The pv-2 `oldEqualsNew` property that existed at that
commit (random 200-block chains, `new = Map.filter (/= Coin 0) new_with_zeros`) was removed in
`2814c7a4b7`; the current suite runs the comparison only at v3 and v7
(`eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rewards.hs:815-818`), and the current
`rewardOld` reference (`:466-520`, `Map.unions` over `VMap.toAscList`, `Map.filter (/= Coin 0)` per pool
at `:438`) still encodes the historical rule.
What would settle it: a db-sync (or replay) query over reward updates computed with `prevPParams`
major ≤ 2 — those built during epochs 209..236 and applied at the boundaries into 210..237 (note the
one-epoch lag of `prevPParams`, RWD-07) — for any credential holding a member reward and a leader
reward from a different pool with the leader pool's id larger, or a zero leader reward plus a member
reward from another pool. Absent that, the only inference is indirect: a divergent reward changes an
account balance and `deltaR2`, and every mainnet withdrawal must equal the full balance
(`Ledger.hs:338`), so the current node syncing mainnet is strong but not conclusive evidence that neither
configuration was paid out. Replacement for the "Behaviour" paragraph: the three-point description above
plus both vectors (a) and (b).

**RWD-09** — Title "`sigma` and `sigmaA` have DIFFERENT denominators, and `individualPoolStake` has a
third" and "Note also the asymmetric zero guards: … `sigmaA` uses `%.` on a `NonZero`". → There are
**two** denominator formulas, not three. `sigmaA = poolTotalStake %. unCoinNonZero totalActiveStake`
(`Rewards.hs:394`, `totalActiveStake` = `ssTotalActiveStake` of `ssStakeGo`, `PulsingReward.hs:100,152`)
and `spssStakeRatio = unCoin stake %. unCoinNonZero totalActiveStake` (`SnapShots.hs:207`, the
`ssTotalActiveStake` of the snapshot being built — `ssStakeMark` at `SNAP`, which becomes `nesPd` one
boundary later) are the *same* formula with the *same* `%.` guard; they differ only in which snapshot
they are taken from (go vs mark). Exact denominators: `sigma`: `maxLovelaceSupply − casReserves`
(current `EpochState` at `startStep`, `PulsingReward.hs:144,304-306`), guard `%?` → 0;
`sigmaA`: `unNonZero (ssTotalActiveStake (ssStakeGo ss))` (`sumAllActiveStake`, clamped ≥ 1,
`libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:157-160`); `individualPoolStake`:
`unNonZero (ssTotalActiveStake snap)` of the snapshot `calculatePoolDistr` ran on (`SnapShots.hs:471-488`).
Replacement title: "`sigma` (circulation) and `sigmaA`/`individualPoolStake` (snapshot total active
stake) use two different denominators; the latter two share a formula but come from different snapshots."

**RWD-18** — "`maxPool'` with `sigma = 0` also produces a negative `factor3`/`factor2` …, hence a
negative `maxP` and, via `f <= cost`, a negative operator reward." → Unreachable. If `totalStake == 0`,
forcing `maxP` forces `p' = min pR z0` (`SnapShots.hs:137,142`) which forces `poolRelativePledge = pledge % 0`
(`Rewards.hs:391`) and throws first (when the pledge test passes; when it fails, `maxP = 0`). If
`totalStake ≠ 0` and `sigma == 0` then `poolTotalStake == 0`, so `sigmaA == 0` and
`mkApparentPerformance … | sigma == 0 = 0` (`Rewards.hs:92-93`) gives `poolR = floor(0 · maxP) = 0`;
`calcStakePoolOperatorReward 0 cost …` returns `0`. Replacement: delete the negative-reward sentence;
keep the `%` vs `%?` asymmetry and the exception path.

**RWD-28** — see the contradiction section. Replacement for "Applies to": "Candidate-nonce freeze
window: 3k/f in Shelley–Alonzo (TPraos `UPDN`, `Globals.stabilityWindow`) **and** Babbage (Praos,
`PraosParams` override); 4k/f from Conway. `RUPD` uses `Globals.randomnessStabilisationWindow` = 4k/f in
**every** era, Babbage included." Replacement for "Behaviour": "The consensus layer supplies two
different values: `Globals.randomnessStabilisationWindow` (`Genesis.hs:788-789`, always 4k/f, read only
by `Rupd.hs:112`) and `PraosParams.praosRandomnessStabilisationWindow` (`Node.hs:720-725` = 4k/f,
overridden to 3k/f at `Node.hs:818-828` for Babbage, read only by `Praos.hs:519`). TPraos eras freeze
the candidate nonce with `Globals.stabilityWindow` = 3k/f (`Updn.hs:64`)." Delete "This changes both when
`RUPD` starts pulsing and …"; the consequence is the epoch nonce only.

**RWD-45** — "every arithmetic operation truncates toward zero to 1e-34" → floors toward −∞ (`div`),
exactly as PRA-03 states; the two catalogues currently contradict each other here. Also the corpus
format: "result file lines are `exp'(x) -ln'(a) 1-(1-1/10)^b <ABOVE|BELOW|MaxReached> <iterations>`"
→ six fields: `exp'(x)`, `-ln'(a)`, `1 - (1-1/10)***b`, the Taylor accumulator `approx`, `GT`/`LT`,
`iterations` (`non_integral_test.cpp:85-95, 98-111, 159-161`); the tag is `LT` for "leader" and `GT`
otherwise, never `MaxReached`; values are printed by `mpz_tdiv_qr` (`:10-29`, truncating, sign-magnitude).
The corpus was produced by the C reference `non_integral.c`, whose fixed-point `div` truncates toward zero
(`non_integral.c:25-33`) while its `scale` floors negatives (`:57-68`); it is not consumed by any Haskell
test (no reference to `golden_tests` under `libs/non-integral`). Replacement: the sentence "`FixedPoint` …
so every arithmetic operation rounds toward −∞ (GHC `div`/`floor`), see PRA-03" and the six-field
format above.

---

## Refutations

No finding is refuted in its entirety. The following *sub-claims* are refuted with proof:

| ID | sub-claim | proof |
|---|---|---|
| RWD-28 | "For all TPraos eras it [the nonce window] is `computeRandomnessStabilisationWindow` (4k/f)" | `Updn.hs:64` reads `stabilityWindow`; `TPraos.hs:417` sets it to `computeStabilityWindow` (3k/f). |
| RWD-28 | "This changes … when `RUPD` starts pulsing" | `Rupd.hs:112` reads `Globals.randomnessStabilisationWindow`; `Genesis.hs:788-789` sets it to 4k/f with no era condition; `Node.hs:818-828` only overrides the `PraosParams` field, whose sole reader is `Praos.hs:519`. |
| RWD-09 | "`individualPoolStake` has a third [denominator]" | `SnapShots.hs:207` and `Rewards.hs:394` both divide by `unCoinNonZero totalActiveStake` with `%.`. |
| RWD-18 | "hence a negative `maxP` and … a negative operator reward" | reachable only when `sigma == 0`; then either `pledge % 0` throws (`Rewards.hs:391` forced via `SnapShots.hs:137`) or `sigmaA == 0 ⇒ appPerf = 0 ⇒ poolR = 0` (`Rewards.hs:92-93, 364`). |
| RWD-45 | "every arithmetic operation truncates toward zero" | GHC `Data.Fixed` uses `div`; the model with floor semantics reproduces the corpus and the catalogue's own vectors; PRA-03 in the sibling catalogue says the opposite of RWD-45 and is the one consistent with the code. |
| PRA-03 | "~1.16e19 VRF values" | exact difference of the two recomputed boundaries is ≈1.158e43. |
| PRA-25 | Praos-era goldens carry "full 448-byte signatures over real bodies" | `Header_Babbage/Conway/Dijkstra` verify at no `t ∈ [0,64)`; the four TPraos-era goldens verify at `t = 0`. |
| PRA-33 | golden `block_body_size` "must equal" the golden body length | 2345 declared vs 2985 (Babbage) / 1520 (Shelley) measured; the body hashes over the same segmentation match the header exactly, so the segmentation is right and the size field is a fixture constant. |
| PRA-44 | `x = …283` | `…282` by exact arithmetic (and by the catalogue's own model). |
| PRA-23 | `12831999 ⇒ kp 98` | `12831999 div 129600 = 99`. |

---

## Severity re-grades

| ID | current | correct | why |
|---|---|---|---|
| PRA-13 | INTEROP | **CONSENSUS-CRITICAL** | The finding's own consequence: wrong `seedEta`/`seedL` ⇒ every TPraos VRF proof fails (`Overlay.hs:172-188`) ⇒ Shelley–Alonzo history cannot be validated. That is chain-level, not interop. |
| RWD-02 | CONSENSUS-CRITICAL | **INTEROP** | The catalogue itself says the `(type, pool)` collision is "currently benign"; one delegation per credential and one reward account per pool make it unreachable. Keep as a modelling constraint. |
| RWD-18 | VALIDITY | **COSMETIC** | Requires `totalStake == 0` (reserves equal to `maxLovelaceSupply`, i.e. no UTxO at all) and the negative-reward path is unreachable (see correction). Keep only as a robustness note. |
| RWD-46 | CONSENSUS-CRITICAL | **DUPLICATE of PRA-02** | Same claim, same evidence line (`BaseTypes.hs:742`); merge and keep the PRA-02 numbers. |
| RWD-28 | CONSENSUS-CRITICAL | CONSENSUS-CRITICAL (after correction) | The Babbage-vs-Conway nonce difference is real and consensus-critical; the wrong TPraos/RUPD sentences must go. |
| PRA-33 | VALIDITY | VALIDITY (vector removed) | The rule is right; only its golden vector is wrong. |

---

## Vector quality

Non-discriminating or wrong vectors, each with a concrete improvement:

| ID | problem | improved vector |
|---|---|---|
| PRA-20 | With `n = 0` and `period = 0` the 16 integer bytes are all zero: a little-endian implementation verifies the golden `sigma` too (checked: LE preimage → `True`). | Generate an opcert with `n = 1`, `period = 2` (`cabal run … gen-header --generate 1`, `ol/ouroboros-consensus-cardano/src/unstable-cardano-tools/Cardano/Tools/Headers.hs:64-74`) and record `hot_vkey`, `n`, `period`, `sigma`, issuer key; the preimage `hot ‖ 0000000000000001 ‖ 0000000000000002` must verify and `hot ‖ 0100000000000000 ‖ 0200000000000000` must not. |
| PRA-25 | Praos-era goldens do not verify. | Use `Header_Shelley` (`t = 0`) as the positive Sum6 vector — already verified here — and a `gen-header` Babbage header for `t > 0`; for the recursion, use `t = 40` on a generated key and check the left/right path `(right 8) → (left 8) → (right 0)`. |
| PRA-33 | Golden size field is a fixture constant. | Assert `WrongBlockBodySizeBBODY (Mismatch {supplied = 2985, expected = 2345})` for `Block_Babbage` and `(Mismatch 1520 2345)` for `Block_Shelley`; for a positive vector patch the header field to `19 0ba9` (2985) / `19 05f0` (1520) and re-sign. |
| PRA-44 | `x` value off by one ulp — an implementation with the wrong rounding would "pass" the wrong number. | `x = MkFixed 170977647958501778087320794024282`; add the truncating result `…282` vs floor result: here both agree (`|c|/3` is exact), so add `sigma = 1/7` where they differ: floor gives `x = ceil(|c|/7)`, truncation `floor(|c|/7)` (compute with the model). |
| PRA-23 | Third slot wrong. | `slot 12831999 ⇒ kp 99 ⇒ KESBeforeStartOCERT 100 99`; `slot 12830399 ⇒ kp 98`. |
| PRA-16 | Wrong epoch. | Epoch 209's nonce (see correction). |
| RWD-01 | The vector `{L poolB 100, L poolA 50, M poolA 900}` gives 50 under **both** the current rule and the 2020 rule (A first; leader overrides member within A), so it does not exercise the disputed ordering. | Keep it, and add RWD-04's (a) `{M A 700, L Z 300}`, A < Z → current 300 / history 700, and (b) `{L A 0, M B 1000}`, A < B → current 0 / history 1000. |
| RWD-02 | Self-contradictory. | `fromList [L p 5, L p 7]` → amount 7; `union {L p 5} {L p 7}` → amount 5. |
| RWD-09 | "Feed both into `maxPool'`/`mkApparentPerformance` and assert they are not interchangeable" — with the finding's own `nOpt = 500`, both `σ = 1/500` and `σA = 7/2200` saturate at `z0` and give the identical `maxP = 1653846`. | Use `nOpt = 150` (`z0 = 1/150`), `a0 = 3/10`, `R = 1e9`, `pR = 1/2000`: `maxP(σ = 1/500) = 1567019`, `maxP(σA = 7/2200) = 2498098`; and `mkApparentPerformance 0 σ 20 10000 = 1` vs `… σA … = 22/35`. |
| RWD-45 | Vector describes the corpus with the wrong field count and tags. | Use line 1 as reproduced above (six fields); note the `LT`/`GT` mapping (`LT` ⇔ leader). |
| RWD-16/appendix | Fine, but the PoolLifetime cross-check labels `rewardPot8` as if it were `rPot`. | State: `rPot = 1586666666666`, `deltaT1 = 317333333333`, `_R = rewardPot8 = 1269333333333` (`rewardPotNM`), `ssFee = 0`, `deltaR2 = 1256640000001`, `deltaR = −330026666665`. |

---

## Missing golden data

Every path claimed by either catalogue exists in the working copies:
`cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs` (130-136, 142, 153-163),
`cl/libs/non-integral/test/Tests/Cardano/Ledger/NonIntegral.hs` (13-27, 106-119),
`ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/{Header,Block}_*`,
`ol/…/golden/cardano/disk/{ChainDepState,HeaderHash,AnnTip,ExtLedgerState}_*`,
`ol/…/golden/shelley/disk/{AnnTip,Block,ChainDepState,ExtLedgerState,HeaderHash,LedgerState}`,
`ol/…/unstable-protocol-testlib/…/Praos/Header.hs` (mutations 164-213, `expectedError` 240-260),
`ol/…/unstable-cardano-tools/Cardano/Tools/Headers.hs` (64-74),
`ol/…/test/protocol-test/Test/Consensus/Protocol/Praos/SelectView.hs`,
`ol/…/test/shelley-test/Test/Consensus/Shelley/Serialisation.hs` (107-130),
`ol/docs/agda-spec/src/Spec/TickNonce.lagda` (86-88), all seven `cl/eras/*/impl/cddl/data/*.cddl`,
`cl/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/{PoolSpec,DelegSpec}.hs`,
`cl/eras/{conway,dijkstra}/impl/testlib/…/Imp/SnapSpec.hs` (187/199/205/213/221/228 and 73/78),
`cl/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Examples/{PoolLifetime,Updates,Mir,MirTransfer}.hs`,
`cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/AdaPots.hs` (`sumAdaPots` at 74),
`cl/docs/adr/2022-12-05_005-remove-ptr-addresses.md`, `cl/docs/adr/2022-12-12_007-optimize-ledger-view.md`,
and the historical `TwoPools.hs` at `5d1ed3ec00`.

Golden data that exists but is **not what the catalogue says it is**:
- `Header_{Babbage,Conway,Dijkstra}`: KES signatures invalid over their bodies (PRA-25).
- `Block_*`: `block_body_size = 2345` in every era regardless of body (PRA-33); body *hashes* are correct (PRA-34).
- `Header_*` opcert: `n = 0`, `period = 0` (endianness-blind, PRA-20).

**Shape of the non-integral golden corpus** (`cl/libs/non-integral/reference/`):
- `golden_tests.txt`: 100 000 lines, 3 space-separated integers `x a b`, each a fixed-point value scaled
  by 10^34 (line 1: `x ≈ 31.606`, `a ≈ 0.5865`, `b ≈ 0.1896`); generated by `randomize.cpp`.
- `golden_tests_result.txt`: 100 000 lines, **6** fields: `exp'(x)`, `-ln'(a)`, `1 - (1-1/10)***b`,
  Taylor accumulator at the decision, `GT`|`LT`, iteration count; 94 900 `GT` / 5 100 `LT`; every value
  printed with exactly 34 fractional digits using truncating `mpz_tdiv_qr` (sign-magnitude).
- Producer: `non_integral_test.cpp` + `non_integral.c` (GMP; `f` hard-wired to 1/10; `bound = 3`).
  Not referenced by any Haskell test or cabal file in `libs/non-integral`. Line 1 is reproduced exactly by
  the floor-semantics model (see table), so for positive operands the C reference and GHC `Data.Fixed`
  agree; the C fixed-point division truncates (`non_integral.c:25-33`) while `scale` floors negatives
  (`:57-68`), so the corpus is not a witness for negative-dividend division (which the leader check never
  performs).

Still missing everywhere (both catalogues are right about this): committed vectors for
`unActiveSlotLog`, `mkSeed`/`mkInputVRF`, `⭒`, the `"L"`/`"N"` range extension, a leader-check boundary,
a discriminating pre-pv3 reward aggregation case, and an opcert with non-zero `n`/`period`. The numbers
in this review's tables can be committed directly.

---

## Gaps

Behaviours neither catalogue states, with evidence and risk:

1. **Consumer map of the three windows** (`stabilityWindow` → `Updn.hs:64`, `Deleg.hs:344,439`,
   `Slot.hs:113` (×2), `SupportsProtocol.hs:117,127`, `CanHardFork.hs:416`, `ShelleyHFC.hs:341-342`;
   `Globals.randomnessStabilisationWindow` → `Rupd.hs:112` only; `praosRandomnessStabilisationWindow` →
   `Praos.hs:519` only). Risk: exactly the RWD-28/PRA-14 confusion — wiring one constant to the wrong
   consumer moves the nonce freeze or the reward-update start by 43 200 slots.

2. **`prevPParams` lag across hard forks** (RWD-07 understates it). `EPOCH` sets `prevPParams := pp`
   (`Epoch.hs:182`), `startStep` reads `prevPParams` (`PulsingReward.hs:120`) and `RUPD` runs during the
   epoch, so the update built in the *first* epoch after a fork still uses the *pre-fork* major version:
   Allegra (pv 3 at the boundary into 236): the update built during 236 and paid at the boundary into
   **237** still uses `pvMajor = 2` (`filterRewards`); Vasil (pv 7 at 365): the update paid at the
   boundary into **366** still uses the pv-6 prefilter. Risk: a reimplementation that switches on
   `curPParams` diverges one boundary after every reward-affecting fork.

3. **Second pre-pv3 discrepancy** (zero leader reward across pools) — see RWD-04 correction. Risk: silent
   payout difference on replay if it ever occurred.

4. **Order inside `TICK`** (`Tick.hs:259-278`): `NEWEPOCH` first (`:178` via `validatingTickTransition`),
   then `RUPD` with `RupdEnv bprev es` bound from the *pre-tick* `nes0` (`:260, :273-275`). RWD-27 states
   this correctly; PRA has no counterpart. Risk: feeding post-boundary `bprev`/`es` to a reward update that
   starts in the same tick (only matters if a reimplementation ticks the boundary and the first pulse in
   one step).

5. **TPraos `OCERT` accumulates, Praos throws** for `NoCounterForKeyHashOCERT`: `OCert.hs:101-104`
   (`failBecause … pure cs`, other predicate failures in the same header are still collected) vs
   `Praos.hs:648-650` (`throwError`). Risk: INTEROP — different failure lists for the same bad header.

6. **Dijkstra runs `HARDFORK` before `SNAP`** (`Dijkstra/Rules/Epoch.hs:226-230` then `:231-237`),
   so a Dijkstra snapshot sees post-hard-fork state; RWD-21 mentions only `POOLREAP`, enactment,
   withdrawals and refunds. Risk: wrong ordering at the Dijkstra boundary.

7. **`praosStatePreviousEpochNonce`** (`Praos.hs:464-465`, `:306,318`) is a Praos-only field with no
   TPraos counterpart; PRA-43 mentions it, PRA-16 does not say it never feeds the epoch nonce. Risk:
   INTEROP only (state CBOR).

8. **`ssTotalActiveStake` used by `sigmaA` is the *go* snapshot's, by `individualPoolStake` the *mark*
   snapshot's** — two snapshots two epochs apart with the same formula (RWD-09 correction). Risk: using
   one snapshot's total for both.

9. **The `PoolDistr` domain is validity-relevant only on `f = 1` networks**: with `f = 1` PRA-05 makes
   every registered issuer a leader regardless of stake, so RWD-22's zero-stake-pool-with-delegators
   rule decides `VRFKeyUnknown` vs. accept on such testnets. Neither catalogue connects the two.

10. **`checkLeaderNatValue` degenerate branch** `certNat == certNatMax` → `recip_q = fromIntegral certNatMax`
    (`BlockHeader.hs:396-399`); unreachable (`certNat < 2^n` by construction) but PRA-01's paraphrase
    `recip_q = fromRational (certNatMax % (certNatMax − certNat))` omits it. Risk: none in practice.

### Unverifiable residue (stated, not guessed)

- GHC `base` `Data.Fixed` instance bodies (`(*)`, `(/)` via `div`; `fromRational` via `floor`) could not
  be read locally (no GHC, no `base` source in `/nix/store` or `~/.cabal`). Evidence that the model has
  the right semantics: exact reproduction of the independent C-reference corpus line, of every number the
  catalogue derived with its own model, and the ledger test-suite's `FP.Fixed E34` alias
  (`NonIntegral.hs` test, lines 13-18). The floor-vs-truncate direction for *negative* operands
  (PRA-03) is not exercised by the corpus and rests on `Data.Fixed` using `div`.
- `Data.Set.fromList` last-wins / `Set.union` left-wins (RWD-02) — from `containers` documentation, not
  executed.
- Whether RWD-04's configurations (a)/(b) occurred on mainnet in epochs 209..236 — needs db-sync or a
  replay with both rules.
- Mainnet era→epoch mapping used only for illustration in the slot table (Babbage from 365, Conway from
  507) — external facts, not derived from the repositories.
- Why the Praos-era golden KES signatures do not verify (fixture construction) — not needed for the
  verdict; the fact itself is verified.
