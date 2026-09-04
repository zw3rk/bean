# cardano-bean conformance catalogue — Haskell language and library semantics that leak into consensus

Source of truth: `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55`
and `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6`.

This file is the *Haskell* half of the catalogue. Every entry here is true because of a
language rule, a `base`/`containers` instance, or a deriving strategy — not because of
anything a specification says. None of it is discoverable from the Conway/Shelley formal
specs or from CDDL. All of it is deterministic and load-bearing.

It extends `../JAVA-TRAPS.md`, whose eleven entries (unsigned `Word64`, exact rationals,
floor division, deliberate imprecision, non-transitive chain order, wire-bytes hashing,
list-not-set, `Ord`-not-canonical map order, strict Ed25519, `error` as a failure mode,
`assert` compiled out) are **not** repeated. Neither are findings already catalogued
elsewhere — `Ord Credential` (CBOR-05/06, SCR-32), `Ord Voter` and the redeemer-index order
(SCR-59, SCR-5x), `Ord Reward`'s pre-Allegra minimum (RWD-01), `MemoBytes` byte-equality
(CBOR-23, ADR-32), `shortLex` (SCR-*), `representationSize` (FEE-*), `reorderActions`
(GOV-*), `mkPtrNormalized` (CBOR-*). Where an entry below touches one of those, it states
the *additional* Haskell-level fact that the existing entry does not.

All paths are absolute. Line numbers refer to the commits above.

---

### HSK-01: Every hash ordering is UNSIGNED bytewise, because `Hash` packs big-endian `Word64`s — Java's `byte` is signed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DERIVED-ORD
- **Applies to**: all eras, all protocol versions
- **Behaviour**: `Hash h a` is `newtype Hash h a = UnsafeHashRep (PackedBytes (SizeHash h))`
  with `deriving (Eq, Ord, …)`. `PackedBytes` is a GADT whose 28- and 32-byte cases hold three
  or four `Word64` plus (for 28) a `Word32`, loaded **big-endian** by `indexWord64BE` /
  `indexWord32BE`. Its hand-written `Ord` compares those words with `compare` on `Word64` —
  i.e. **unsigned**. Because the load is big-endian, word-wise unsigned comparison is exactly
  unsigned lexicographic byte comparison, and the `PackedBytes#` fallback (`compare (unpackBytes
  x1) (unpackBytes x2)`, `Ord ShortByteString`) is unsigned lexicographic too, so the two
  representations agree.

  This single instance is the base of `Ord` for `TxId`, `ScriptHash`, `KeyHash r`,
  `PolicyID`, `DataHash`, `TxAuxDataHash`, `SafeHash`, `VRFVerKeyHash`, `GenDelegPair`, and
  through them for `TxIn`, `Credential`, `AccountAddress`, `Voter`, `DRep`, `GovActionId`,
  `Reward`, and every `Set`/`Map` keyed on any of those. It therefore decides:
  - the byte order of every `Set` and `Map` field on the wire (`encodeSet` / `encodeMap` fold
    in ascending `Ord` order);
  - every redeemer pointer index assigned by `zipAsIxItem` over `Set TxIn`, `Set PolicyID`,
    `Map AccountAddress Coin`, `Map Voter …`, and by `Set.lookupIndex` / `Map.lookupIndex` in
    the `Indexable` instances;
  - `Set.elemAt` in the Shelley overlay-schedule genesis-key selection;
  - the ordering of every Plutus `txInfo` list built from `Set.toList` / `Map.toList`.
- **Naive-implementation trap**: Java's `byte` is signed and every natural byte-array
  comparison inherits that. `Arrays.compare(byte[], byte[])` (Java 9+) is **signed**;
  a hand-rolled `a[i] - b[i]` is signed; `ByteBuffer.compareTo` is signed. Only
  `Arrays.compareUnsigned` (Java 9+) matches. Under a signed comparison, every hash whose
  first differing byte is `>= 0x80` sorts *before* every hash whose corresponding byte is
  `< 0x80` — the exact inverse for roughly half of all pairs. About 50% of randomly chosen
  hash pairs order differently.

  The second-order trap: `long`-based fast paths. A Java port that mirrors the Haskell
  by loading four big-endian `long`s and comparing them with `<` reproduces the *bug*
  (signed `long` comparison), not the behaviour. `Long.compareUnsigned` is required.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/dist-newstyle/src/cardano-b_-c0de99f0ccd585cd/cardano-crypto-class/src/Cardano/Crypto/PackedBytes.hs:80-87`
  (this is the vendored `cardano-crypto-class` source checkout under `cardano-ledger`'s
  `dist-newstyle`; the same instance is in every published version of the package):
  ```haskell
  instance Ord (PackedBytes n) where
    compare (PackedBytes8 x) (PackedBytes8 y) = compare x y
    compare (PackedBytes28 x0 x1 x2 x3) (PackedBytes28 y0 y1 y2 y3) =
      compare x0 y0 <> compare x1 y1 <> compare x2 y2 <> compare x3 y3
    compare (PackedBytes32 x0 x1 x2 x3) (PackedBytes32 y0 y1 y2 y3) =
      compare x0 y0 <> compare x1 y1 <> compare x2 y2 <> compare x3 y3
    compare x1 x2 = compare (unpackBytes x1) (unpackBytes x2)
  ```
  Big-endian load: `.../PackedBytes.hs:168-176` (`packBytes28` = four `indexWord64BE` /
  `indexWord32BE`) and `:178-186` (`packBytes32`).
  Derived onto `Hash`: `.../src/Cardano/Crypto/Hash/Class.hs:110-111`
  ```haskell
  newtype Hash h a = UnsafeHashRep (PackedBytes (SizeHash h))
    deriving (Eq, Ord, Generic, NoThunks, NFData)
  ```
  Sites where the order becomes an index:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:364-368`
  (`zipAsIxItem`), `:378` (`Set TxIn`), `:392` (`Map.keys` of withdrawals), `:409`
  (`Set PolicyID`);
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:550-577`
  (`Set.lookupIndex` / `Map.lookupIndex` / `Set.elemAt` / `Map.elemAt`).
- **Consequence if wrong**: every `Set`/`Map` field re-encodes in a different order → a
  different TxBody hash → a different `TxId` → a different block body hash. Independently,
  redeemer indices shift → `MissingRedeemers` / `ExtraRedeemers`, or the wrong redeemer is
  handed to the right script and phase-2 validity flips.
- **Test vector**: two `TxIn`s whose 32-byte `TxId`s differ in the first byte —
  `A = 0x7f00…00`, `B = 0x8000…00`, both with `TxIx 0`. Haskell: `A < B`, so
  `getSpendingScriptsNeeded` assigns `Spending 0` to `A` and `Spending 1` to `B`, and the
  encoded input set is `[A, B]`. A signed Java comparison gives `B < A` and swaps both.
  Second vector, for the `long` fast path: `A = 0x7fffffffffffffff…`,
  `B = 0x8000000000000000…` — the first `long` is `+9223372036854775807` vs
  `-9223372036854775808` under signed comparison.
  Ground truth: `cabal repl cardano-ledger-core` then
  `compare (KeyHash (UnsafeHash "\127...")) (KeyHash (UnsafeHash "\128..."))` → `LT`.
- **Existing golden data**: NONE dedicated. Any golden `tx.cbor` under
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/*/impl/golden/` with more than one input
  exercises it incidentally, but not at the sign boundary.

---

### HSK-02: `Ord` on `UnitInterval` and friends is hand-written *because* `base`'s `Ord (Ratio Word64)` overflows — comparison must promote to `Integer`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NUMERIC-TYPE
- **Applies to**: all eras; every `UnitInterval`, `PositiveUnitInterval`, `NonNegativeInterval`
  and `PositiveInterval` value, i.e. `d`, `a0`, `rho`, `tau`, `minPoolCost`'s margin, every
  Conway voting threshold, and every pool `margin`
- **Behaviour**: `BoundedRatio b a` is `newtype BoundedRatio b a = BoundedRatio (Ratio a)`
  instantiated at `a = Word64`. `Data.Ratio`'s `Ord (Ratio a)` compares `x % y` and `x' % y'`
  by cross-multiplying `x * y'` against `x' * y` **in the underlying type**, which for
  `Word64` wraps modulo 2^64. The ledger does not use it: it defines its own instance that
  promotes both sides to `Rational` (`Ratio Integer`) first, with a comment saying exactly
  why. `Eq` is still derived (structural on the normalised `Ratio`), so `Eq` and `Ord` agree,
  but only because `%` normalises by `gcd`.

  Numerator and denominator are both reachable from the wire as full `Word64`s: the CBOR
  decoder reads tag-30 `[numerator, denominator]` and only then checks the *value* is inside
  the interval bounds. So `(2^63 - 1) % (2^64 - 1)` is a decodable, in-range `UnitInterval`
  whose cross-products are ~2^127.
- **Naive-implementation trap**: representing a `UnitInterval` as a pair of `long`s and
  comparing by cross-multiplication — the direct transliteration of the textbook rational
  comparison, and the direct transliteration of `base`'s own instance. It silently wraps.
  A `double` conversion is wrong for the reason in `JAVA-TRAPS.md` §2; this entry is about
  the *integer* path, which looks exact and is not. The fix is to widen to `BigInteger` (or
  to 128-bit via `Math.multiplyHigh`) before comparing.

  Note the asymmetry a Java implementer will not expect: the ledger's *arithmetic* on these
  values goes through `unboundRational :: BoundedRational r a => r -> Rational`, which is
  already `Integer`-based; it is only the **comparison and the `Map`/`Set` key ordering**
  that needed the hand-written instance.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295-304`
  ```haskell
  newtype BoundedRatio b a = BoundedRatio (Ratio a)
    deriving (Eq)
    deriving newtype (Show, NoThunks, NFData)

  -- Deriving Ord instance can lead to integer overflow. We must go through Rational.
  instance Integral a => Ord (BoundedRatio b a) where
    compare (BoundedRatio a) (BoundedRatio b) = compare (promoteRatio a) (promoteRatio b)

  promoteRatio :: Integral a => Ratio a -> Rational
  promoteRatio r = toInteger (numerator r) % toInteger (denominator r)
  ```
  Newtypes that inherit it: `.../BaseTypes.hs:467-482` (`NonNegativeInterval`), `:489-505`
  (`PositiveInterval`), `:513-533` (`PositiveUnitInterval`), `:544-560` (`UnitInterval`) —
  all `deriving (Ord, Eq, Generic)` **stock** over the `BoundedRatio` field, so they pick up
  the hand-written instance.
  Decoder: `.../BaseTypes.hs:415-428` (`DecCBOR (BoundedRatio b a)`), reaching
  `decodeRational` at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:464-483`.
  A site where the order decides an outcome:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:259-283`
  (accepted-ratio compared against a `UnitInterval` threshold), and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-224`
  (`Map (PParamsUpdate era) Word64`, whose key `Ord` reaches these fields).
- **Consequence if wrong**: a governance action is ratified or not ratified against the wrong
  side of a threshold; two genesis-key PPUP proposals that should tally as the same vote
  tally as two different votes (or vice versa), changing whether quorum is reached.
- **Test vector**: `a = 9223372036854775807 % 18446744073709551615` (i.e. `(2^63-1)/(2^64-1)`,
  ~0.5) and `b = 9223372036854775806 % 18446744073709551615`. Correct: `a > b`. Under
  `long` cross-multiplication both products wrap; the observed sign is whatever the low 64
  bits happen to be. Simpler boundary that still overflows: `a = 1 % 3`,
  `b = 6148914691236517204 % 18446744073709551611`. Ground truth:
  `cabal repl cardano-ledger-core` then
  `compare (unsafeBoundRational (9223372036854775807 % 18446744073709551615) :: UnitInterval) …`.
- **Existing golden data**: NONE. Existing `pparams.json` goldens under
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/*/impl/golden/` use small denominators.

---

### HSK-03: `Ord Reward` violates the `compare x y == EQ ⟺ x == y` law, so `Set Reward` silently drops rewards that differ only in amount
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DERIVED-ORD
- **Applies to**: Shelley onward; the `Set Reward` values inside `RewardUpdate.rs` and
  `RewardEvent`, at every protocol version
- **Behaviour**: `Reward` derives `Eq` **structurally** over all three fields
  (`rewardType`, `rewardPool`, `rewardAmount`) but its `Ord` is hand-written and ignores
  `rewardAmount` entirely. So for two rewards with the same type and pool but different
  amounts, `compare` says `EQ` while `==` says `False`. `Data.Set` is a `compare`-only
  structure, so `Set.insert`, `Set.member`, `Set.union` and `Set.fromList` treat those two
  values as the same element. `Set.union` is left-biased, so which of the two survives
  depends on which side of the union it was on; `Set.insert` replaces.

  Separately — and this is the part not visible from `RewardType`'s own instances — `Ord
  Reward` **inverts** `Ord RewardType`. `RewardType` derives `Ord` and `Enum` with
  `MemberReward = 0 < LeaderReward = 1`, matching its CBOR tags exactly. `Ord Reward`
  reverses that: `LeaderReward < MemberReward`. A Java implementation that builds the
  `Reward` comparator out of the enum's natural order gets the reward-type dimension exactly
  backwards, which is precisely the dimension `Set.deleteFindMin` selects on (RWD-01).
- **Naive-implementation trap**: three separate ones. (a) `HashSet<Reward>` with a structural
  `equals`/`hashCode` — keeps both rewards where Haskell keeps one. (b) `TreeSet<Reward>`
  with `Comparator.comparing(Reward::type).thenComparing(Reward::pool).thenComparing(Reward::amount)`
  — the "obviously more correct" comparator, which also keeps both and additionally breaks
  `deleteFindMin`. (c) ordering `RewardType` by its ordinal/CBOR tag, which puts
  `MemberReward` first.

  The correct Java shape is a `TreeSet` with a comparator that (i) puts `LEADER` before
  `MEMBER` and (ii) compares only the pool hash after that, plus the awareness that the set
  is therefore *not* a set of distinct `Reward` values.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:41`
  ```haskell
  data RewardType = MemberReward | LeaderReward
    deriving (Eq, Show, Ord, Bounded, Enum, Generic)
  ```
  with `encCBOR MemberReward = encodeWord 0` / `encCBOR LeaderReward = encodeWord 1` at
  `.../Rewards.hs:50-52`; and `.../Rewards.hs:69-83`
  ```haskell
  data Reward = Reward
    { rewardType :: !RewardType, rewardPool :: !(KeyHash StakePool), rewardAmount :: !Coin }
    deriving (Eq, Show, Generic)

  instance Ord Reward where
    compare (Reward MemberReward _ _) (Reward LeaderReward _ _) = GT
    compare (Reward LeaderReward _ _) (Reward MemberReward _ _) = LT
    compare (Reward _ pool1 _) (Reward _ pool2 _) = compare pool1 pool2
  ```
  Sites that build the sets with `Set.union`:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:182`
  (`Map.insertWith Set.union account (packageLeaderReward poolRI) acc`) and `:262-269`
  (`Map.unionWith Set.union rs' lrewards`).
  Site where the set reaches CBOR:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/RewardUpdate.hs:110-130`
  (`rs :: !(Map (Credential Staking) (Set Reward))`, encoded by `EncCBOR RewardUpdate`).
- **Consequence if wrong**: at pv ≤ 2 the wrong reward is delivered (see RWD-01). At every
  protocol version, the serialised `RewardUpdate` inside `NewEpochState` has a different
  `Set Reward` element order and possibly a different cardinality — so a ledger-state
  snapshot written by the Java node cannot be read back by the Haskell node, and any
  state-hash comparison diverges.
- **Test vector**: `Set.fromList [Reward MemberReward P (Coin 10), Reward MemberReward P (Coin 20)]`
  has **size 1** in Haskell (the second insert replaces the first, so the surviving element
  carries `Coin 20`), and size 2 under a structural Java `equals`.
  Ordering vector: `Set.toList (Set.fromList [Reward MemberReward A c1, Reward LeaderReward B c2])`
  with `A < B` yields `[Reward LeaderReward B c2, Reward MemberReward A c1]` — leader first
  despite `B > A` and despite `LeaderReward`'s CBOR tag being the larger one.
  Ground truth: `cabal repl cardano-ledger-core`.
- **Existing golden data**: NONE for the law violation.
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Imp/PoolSpec.hs:420-536`
  covers the ordering but not the collapse.

---

### HSK-04: `ExUnits` deliberately has NO `Ord`; the `OrdExUnits` newtype that PParams actually stores is *lexicographic*, not the pointwise order the rules use
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: Alonzo onward
- **Behaviour**: `ExUnits` has instances for `Eq`, `Show`, `Semigroup`, `Monoid` — and
  pointedly not for `Ord`, with a source comment saying so. Every rule comparison goes
  through `pointWiseExUnits (<=)`, which is `mem₁ <= mem₂ && steps₁ <= steps₂` — a **partial
  order**, not a total one. Two `ExUnits` can be mutually incomparable.

  But `AlonzoPParams`, `BabbagePParams` and `DijkstraPParams` cannot derive `Ord` without an
  `Ord` for their `maxTxExUnits`/`maxBlockExUnits` fields, so those fields are typed
  `OrdExUnits` — a newtype whose `Ord` is `coerce (zipSemiExUnits compare)`, i.e.
  `compare mem₁ mem₂ <> compare steps₁ steps₂` under `Semigroup Ordering`. That is the
  ordinary **lexicographic** order: memory first, steps only as a tiebreak. It exists solely
  to make `deriving instance Ord (BabbagePParams …)` typecheck, and it is *not* the order any
  rule uses. The two orders disagree on exactly the incomparable pairs.

  `OrdExUnits` also appears in a predicate-failure payload (`TooManyExUnits (Mismatch RelLTEQ
  OrdExUnits)`), where it is only a wrapper for CBOR and `Ord` is irrelevant.
- **Naive-implementation trap**: Java's `Comparable` invites a total order. An `ExUnits
  implements Comparable<ExUnits>` with the natural lexicographic `compareTo`, used as
  `total.compareTo(max) <= 0`, accepts `ExUnits{mem=1, steps=10_000_000_000_000}` against a
  limit of `ExUnits{mem=14_000_000, steps=10_000_000_000}` because memory alone decides it.
  Haskell rejects it on the steps dimension. FEE-42 already warns against collapsing the two
  dimensions into "a single combined scalar (e.g. weighted sum)"; lexicographic is a
  *different* wrong answer that a Java implementer is far more likely to write, because
  `Comparator.comparingLong(…).thenComparingLong(…)` is idiomatic and reads as correct.

  The right Java shape mirrors the Haskell: `ExUnits` must not implement `Comparable` at all,
  and the limit check must be a named `fitsWithin(ExUnits limit)` returning
  `mem <= limit.mem && steps <= limit.steps`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:104-106`
  ```haskell
  newtype ExUnits = WrapExUnits {unWrapExUnits :: ExUnits' Natural}
    deriving (Eq, Generic, Show)
    deriving newtype (Monoid, Semigroup)
  ```
  and `.../ExUnits.hs:145-168`
  ```haskell
  -- | It is deliberate that there is no `Ord` instance for `ExUnits`. Use this function to
  --   compare if one `ExUnit` is pointwise compareable to another. …
  pointWiseExUnits :: (Natural -> Natural -> Bool) -> ExUnits -> ExUnits -> Bool
  pointWiseExUnits f ex1 ex2 = getAll (zipSemiExUnits (\x y -> All (f x y)) ex1 ex2)

  zipSemiExUnits :: Semigroup a => (Natural -> Natural -> a) -> ExUnits -> ExUnits -> a
  zipSemiExUnits f (ExUnits m1 s1) (ExUnits m2 s2) = (m1 `f` m2) <> (s1 `f` s2)

  newtype OrdExUnits = OrdExUnits {unOrdExUnits :: ExUnits}
    deriving (Eq)
    deriving newtype (Show, NoThunks, NFData, DecCBOR, EncCBOR, FromJSON, ToJSON)

  instance Ord OrdExUnits where
    compare = coerce (zipSemiExUnits compare)
  ```
  PParams fields typed `OrdExUnits`:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:126-128`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:160-162`.
  Rule sites:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:472-476`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:166-176`.
- **Consequence if wrong**: a transaction or block that exceeds one budget dimension while
  being under on the other is accepted → a block the network rejects is produced, or a
  transaction the network rejects is admitted to the mempool and relayed.
- **Test vector**: `maxTxExUnits = ExUnits {mem = 14_000_000, steps = 10_000_000_000}`.
  Transaction total `ExUnits {mem = 1, steps = 10_000_000_001}`.
  `pointWiseExUnits (<=)` → `False` → `ExUnitsTooBigUTxO`. Lexicographic `compare` →
  `compare 1 14000000 = LT` → "less than the limit" → accepted.
  Mirror vector: total `ExUnits {mem = 14_000_001, steps = 0}` → Haskell rejects; a
  lexicographic implementation also rejects, so only the first vector discriminates.
- **Existing golden data**: NONE at this boundary.

---

### HSK-05: `Eq` and `Ord` for `CostModel` deliberately skip a record field, and that equality decides PPUP vote tallying
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DERIVED-ORD
- **Applies to**: Alonzo onward for `CostModel` itself; Shelley through Babbage for the PPUP
  tally that consumes it
- **Behaviour**: `CostModel` has three fields — `cmLanguage`, `cmValues :: [Int64]`, and
  `cmEvalCtx :: P.EvaluationContext`. `Eq` and `Ord` are hand-written to compare only the
  first two; `EvaluationContext` (an opaque Plutus type with no `Eq`) is skipped. This is a
  case where a record field exists, is `!`-strict, is part of the value, and is *invisible*
  to both equality and ordering.

  `Ord CostModel` is not decoration. `CostModels` is `(Map Language CostModel, Map Word8
  [Int64])` with a stock-derived `Ord`, `PParamsUpdate` has a `StrictMaybe CostModels` field
  and a fully derived `Ord`, and `votedFuturePParams` tallies genesis-key votes in a
  `Map (PParamsUpdate era) Word64` built with `Map.insertWith (+) vote 1`. So "did two genesis
  nodes propose the same update?" is answered by `Ord PParamsUpdate`, which bottoms out in
  `compare` on the raw `[Int64]` parameter list and *not* on the derived evaluation context.

  Note the consequence in the other direction: two cost models with the same `cmValues` but
  produced by different `mkEvaluationContext` code paths (e.g. a truncated parameter list
  padded with `maxBound`) compare equal, so the tally counts them as one vote.
- **Naive-implementation trap**: a Java `CostModel` record with a generated `equals`/`hashCode`
  over all fields, including a materialised machine-cost table or a memoised evaluation
  context. Two proposals whose parameter lists are identical then compare unequal, quorum is
  never reached, and the protocol-parameter update silently does not happen. The mirror
  trap is comparing the *derived* table instead of the *raw* `[Int64]` — the raw list is
  retained specifically because it may be shorter than the current parameter count
  (see the comment on `cmValues`).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:105-131`
  ```haskell
  data CostModel = CostModel
    { cmLanguage :: !Language
    , cmValues :: ![Int64]
    , cmEvalCtx :: !P.EvaluationContext
    }
    deriving (Generic)

  -- | Note that this Eq instance ignores the evaluation context, …
  instance Eq CostModel where
    CostModel l1 x _ == CostModel l2 y _ = l1 == l2 && x == y

  -- | Note that this Ord instance ignores the evaluation context, …
  instance Ord CostModel where
    compare (CostModel l1 x _) (CostModel l2 y _) = compare l1 l2 <> compare x y
  ```
  Consumer: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-224`
  ```haskell
  votedFuturePParams (ProposedPPUpdates pppu) pp quorumN = do
    let votes = Map.foldr (\vote -> Map.insertWith (+) vote 1)
                          (Map.empty :: Map.Map (PParamsUpdate era) Word64) pppu
        consensus = Map.filter (>= quorumN) votes
  ```
  `Ord (PParamsUpdate era)` for Alonzo:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:306`
  (`deriving instance Ord (AlonzoPParams StrictMaybe era)`).
- **Consequence if wrong**: a PPUP update that reached quorum on mainnet does not reach it in
  the Java node (or vice versa) → different protocol parameters from the next epoch onward →
  every subsequent fee, deposit and threshold diverges.
- **Test vector**: two `PParamsUpdate` values that differ only in a `CostModels` whose
  `cmValues` are identical. In Haskell they are the *same* `Map` key and the tally is 2. Any
  Java implementation whose `CostModel.equals` also inspects a derived structure produces two
  keys with tally 1 each. Concretely, with `quorum = 2` and 3 genesis keys, two of which
  submit `mkCostModel PlutusV3 [<197 identical Int64s>]`: Haskell enacts the update, a
  full-field-equality Java does not.
- **Existing golden data**: NONE.

---

### HSK-06: `DRep`'s derived `Ord` puts the key hash FIRST — the exact inverse of `Credential`'s, which the same value is otherwise interchangeable with
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DERIVED-ORD
- **Applies to**: Conway onward
- **Behaviour**: `DRep` is declared `DRepKeyHash | DRepScriptHash | DRepAlwaysAbstain |
  DRepAlwaysNoConfidence` and derives `Ord`, so the order is key-hash < script-hash <
  abstain < no-confidence — the same as its CBOR tags 0/1/2/3. `Credential` is declared
  `ScriptHashObj | KeyHashObj` and derives `Ord`, so script sorts *first* there.

  The trap is that the two are treated as the same thing everywhere else: the bidirectional
  pattern `DRepCredential` maps a `Credential DRepRole` to and from a `DRep`, `dRepToCred` /
  `credToDRep` convert freely, and `DecShareCBOR DRep` interns through
  `Interns (Credential DRepRole)`. A Java implementation that models `DRep` as a sealed
  interface over `Credential` plus two singletons — the natural design, and the one the
  pattern synonym encourages — and reuses the `Credential` comparator will order every DRep
  key/script pair backwards.

  `Map DRep (CompactForm Coin)` (`reDRepDistr`) is the DRep stake distribution; it is
  CBOR-encoded in `Ord DRep` order both inside `NewEpochState`/`DRepPulsingState` and as the
  reply to the `GetDRepStakeDistr` local-state query.
- **Naive-implementation trap**: sharing one `CREDENTIAL_COMPARATOR` between `Credential`,
  `Voter` and `DRep`. It is correct for the first two and wrong for the third. The second
  trap is deriving the order from the CBOR tag for `Credential` (which would be wrong) after
  discovering that it *is* the tag order for `DRep` (which is right) — the two types are
  genuinely inconsistent with each other and each must be encoded separately.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:67-72`
  ```haskell
  data DRep
    = DRepKeyHash !(KeyHash DRepRole)
    | DRepScriptHash !ScriptHash
    | DRepAlwaysAbstain
    | DRepAlwaysNoConfidence
    deriving (Show, Eq, Ord, Generic, NoThunks, NFData)
  ```
  The interchangeability that sets the trap: `.../DRep.hs:120-127` (`dRepToCred` /
  `credToDRep`), `:155-161` (`pattern DRepCredential`), `:113-119`
  (`DecShareCBOR DRep` with `Share DRep = Interns (Credential DRepRole)`).
  Contrast: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101`.
  Map site: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:557`
  (`reDRepDistr :: Map DRep (CompactForm Coin)`), populated at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:207-240`.
- **Consequence if wrong**: the serialised DRep stake distribution differs in element order →
  a `NewEpochState` snapshot the Haskell node cannot read identically, and a
  `GetDRepStakeDistr` query reply whose bytes differ from the reference node's. The
  ratification *totals* are unaffected (the fold is a sum), so this is INTEROP rather than
  CONSENSUS-CRITICAL — but only until some future rule folds over the map non-commutatively.
- **Test vector**: `Set.toList (Set.fromList [DRepScriptHash h, DRepKeyHash h'])` with any
  `h`, `h'` yields `[DRepKeyHash h', DRepScriptHash h]` — key first, unconditionally, even
  when `h < h'`. The same two hashes as a `Credential` yield `[ScriptHashObj h, KeyHashObj h']`.
- **Existing golden data**: NONE.

---

### HSK-07: `Data.Map.union` is LEFT-biased, and three rules depend on it to mean "the new value replaces the old"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Shelley onward (genesis delegations, PPUP); Alonzo onward (cost models)
- **Behaviour**: `Data.Map.union a b` keeps `a`'s value on every key present in both. This
  is the opposite of `Map.putAll`, `Map.merge` with a last-wins remapping, and of the
  right-biased `union` that Haskell's own `Data.Map` documentation contrasts it with. Three
  load-bearing sites rely on it:

  1. **`adoptGenesisDelegs`** (`Map.union genDelegs' genDelegs`): the newly-matured future
     delegations override the current ones. The `genDelegs'` map is itself built by a fold
     that keeps, per genesis key, the entry with the greatest `FutureGenDeleg` slot —
     the fold is `Map.foldrWithKey latestPerGKey Map.empty curr` with a strict `s > t`
     comparison, so a later slot wins and an equal slot keeps the incumbent.
  2. **`PPUP`** (`ProposedPPUpdates (Map.union pup pupS)` and `Map.union pup fpupS`): the
     proposals in *this transaction* override the already-accumulated proposals from the same
     genesis key. A genesis node can therefore change its vote, and only its latest proposal
     counts toward quorum.
  3. **`updateCostModels`** (`Map.union modValid oldValid`, and
     `Map.union modUnk oldUnk Map.\\ Map.mapKeys languageToWord8 newValid`): the update's
     cost models win over the existing ones, and any language that has just acquired a
     *valid* cost model is removed from the "unknown" map.
- **Naive-implementation trap**: `existing.putAll(incoming)` is right-biased and happens to
  match sites 1–3; `incoming.putAll(existing)` matches none. The real trap is that a Java
  implementer reading `Map.union pup pupS` left-to-right reads it as "pup then pupS", i.e.
  right-biased, and writes `newMap = new HashMap<>(pup); newMap.putAll(pupS);` — which keeps
  the *stale* proposal. The mnemonic that fails here is exactly the one that works for
  `Set.union` (where bias is invisible).

  The `Map.\\` in site 3 is `difference`, which removes keys, not values; and
  `Map.mapKeys languageToWord8` re-keys with a function that `error`s above 255 languages
  (unreachable) but is not injective in general — `Data.Map.mapKeys` keeps the value of the
  **greatest** original key on a collision.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:111-138`
  ```haskell
  (curr, fGenDelegs') = Map.partitionWithKey (\(FutureGenDeleg s _) _ -> s <= slot) fGenDelegs
  latestPerGKey (FutureGenDeleg s genKeyHash) delegate latest =
    case Map.lookup genKeyHash latest of
      Nothing -> Map.insert genKeyHash (s, delegate) latest
      Just (t, _) -> if s > t then Map.insert genKeyHash (s, delegate) latest else latest
  genDelegs' = Map.map snd $ Map.foldrWithKey latestPerGKey Map.empty curr
  …
  , dsGenDelegs = GenDelegs $ Map.union genDelegs' genDelegs
  ```
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:184`
  (`let curProposals = ProposedPPUpdates (Map.union pup pupS)`) and `:199`
  (`sgsFutureProposals = ProposedPPUpdates (Map.union pup fpupS)`).
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:405-415`
  ```haskell
  updateCostModels (CostModels oldValid oldUnk) (CostModelsUpdate (CostModels modValid modUnk)) =
    CostModels newValid (Map.union modUnk oldUnk Map.\\ Map.mapKeys languageToWord8 newValid)
    where newValid = Map.union modValid oldValid
  ```
  Note that `Ppup.hs:58` imports `qualified Data.Map as Map` — the **lazy** module — unlike
  almost every other rule; `union` has the same bias either way, but the stored values are
  thunks (see HSK-16).
- **Consequence if wrong**: (1) the wrong genesis delegate is active for an epoch → the wrong
  key is expected to sign an OBFT/overlay block → valid blocks rejected. (2) a genesis node's
  superseded PPUP proposal is counted → quorum reached on the wrong parameter set, or not
  reached at all. (3) an old cost model survives a `ParameterChange` → every subsequent
  Plutus script's ExUnits and hence every script-integrity hash and fee is computed against
  the wrong table.
- **Test vector**: PPUP. Genesis key `G` proposes `minFeeA = 44` in tx1 and `minFeeA = 45` in
  tx2, both in the same epoch and both before `slotOfNoReturn`. After tx2,
  `sgsCurProposals ! G` must be the update carrying **45**. A right-biased `putAll(existing)`
  leaves 44.
  Genesis delegations: `dsFutureGenDelegs = {FutureGenDeleg 100 G ↦ D1, FutureGenDeleg 200 G ↦ D2}`,
  `dsGenDelegs = {G ↦ D0}`, tick to slot 250 → `dsGenDelegs = {G ↦ D2}`.
- **Existing golden data**: NONE for the bias specifically.

---

### HSK-08: `Foldable (Either e)` makes `mapM_` a silent no-op — in Alonzo a transaction whose Plutus context fails to translate is accepted with zero scripts run
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: LAZINESS
- **Applies to**: Alonzo only (protocol versions 5–6). Babbage onward reports the errors.
- **Behaviour**: `scriptsTransition` computes
  `scriptsWithContext :: Either (NonEmpty (CollectError era)) [PlutusWithContext]`, then
  (a) raises `CollectErrors` only for the errors that satisfy `isNotBadTranslation`, and
  (b) runs `mapM_ (action . evalPlutusScripts) scriptsWithContext`.

  In Alonzo, `ContextError AlonzoEra` has exactly two constructors,
  `TranslationLogicMissingInput` and `TimeTranslationPastHorizon`, and *every* translation
  failure is wrapped as `BadTranslation`. So if all collect errors are translation errors,
  step (a) filters the list to empty and raises nothing.

  Step (b) is where the Haskell instance leaks. `mapM_` is `Foldable`-polymorphic, and
  `Foldable (Either e)` treats `Left _` as an **empty container**: `foldr _ z (Left _) = z`.
  So `mapM_ f (Left errs)` does nothing at all — `action` is never called, `Passes`/`Fails`
  is never observed, `ValidationTagMismatch` is never raised. The `UTXOS` rule then succeeds,
  PPUP runs, and the transaction is applied as phase-2 valid **without a single Plutus script
  having been executed**. The `IsValid False` path (`alonzoEvalScriptsTxInvalid`) is the
  mirror image: `PassedUnexpectedly` is never raised, and collateral is taken.

  UTX-30 already records the `isNotBadTranslation` filter and grades it INTEROP ("extra
  failures reported in Alonzo"). That grading is too low: combined with the `Foldable (Either
  e)` no-op, the outcome is not a different error but a different *verdict*.
- **Naive-implementation trap**: the idiomatic Java is
  `if (result.isError()) { return fail(new CollectErrors(result.errors())); }` — which
  rejects the transaction. Or, having correctly implemented the `BadTranslation` filter,
  `for (var pwc : result.getOrThrow()) { … }` — which throws. Neither reproduces "silently
  skip". The correct Java shape is: filter the errors, raise only the survivors, and then
  **iterate over the success list only if the result is a success, doing nothing otherwise**
  — an explicit `result.ifRight(list -> list.forEach(…))`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:174-186`
  ```haskell
  scriptsTransition stAnnTx action = do
    let scriptsWithContext = plutusScriptsWithContextStAnnTx stAnnTx
    failOnNonEmpty
      (either (NonEmpty.filter isNotBadTranslation) (const [])  scriptsWithContext)
      CollectErrors
    when2Phase $
      whenFailureFree $
        mapM_ (action . evalPlutusScripts) scriptsWithContext
    where
      -- BadTranslation was introduced in Babbage, thus we need to filter those failures out.
      isNotBadTranslation = \case
        BadTranslation {} -> False
        _ -> True
  ```
  Callers: `.../Alonzo/Rules/Utxos.hs:207-220` (`alonzoEvalScriptsTxValid`, which then runs
  `trans @(EraRule "PPUP" era)` regardless) and `:229-243` (`alonzoEvalScriptsTxInvalid`).
  Alonzo's only context errors:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:244-247`.
  Contrast, Babbage:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143`
  (`(() <$ scriptsWithContextEither) ?!: (injectFailure . Alonzo.CollectErrors)`).
- **Consequence if wrong**: a Java node rejects a transaction that Alonzo-era mainnet
  accepted, or accepts one it rejected. This is a historical-replay divergence in the
  protocol-version 5–6 range (mainnet epochs 290–364) — a hard fork's worth of blocks that
  cannot be replayed.
- **Test vector**: an Alonzo transaction with `IsValid True`, one Plutus V1 spending script,
  and a validity interval whose upper bound is beyond the epoch forecast horizon, so that
  `toPlutusTxInfo` fails with `TimeTranslationPastHorizon`. Expected Haskell result: the
  `UTXOS` transition **succeeds**, no `CollectErrors`, no `ValidationTagMismatch`, no script
  executed, `SuccessfulPlutusScriptsEvent` not emitted. Expected naive-Java result:
  `CollectErrors [BadTranslation (TimeTranslationPastHorizon …)]`.
  Ground truth: apply the tx through `applySTS @(AlonzoUTXOS AlonzoEra)` directly.
- **Existing golden data**: NONE. UTX-30 documents the filter but no vector exercises the
  all-`BadTranslation` case.

---

### HSK-09: The STS interpreter never short-circuits — a failing rule still produces state, and that state is threaded into the next rule's environment
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: LAZINESS
- **Applies to**: all eras, every STS rule
- **Behaviour**: `runClause (Predicate cond orElse val)` on failure does
  `modify (…) >> pure val` — it records the failure and **returns the placeholder value**.
  There is no `ExceptT` at the rule level; the whole free-monad program is interpreted to
  completion by `foldF runClause`. `runClause (SubTrans …)` likewise does `pure $ next ss`
  after appending the sub-rule's failures, so the parent continues with the sub-rule's
  state whether or not the sub-rule failed; and `successOrFirstFailure` returns
  `fst s'` — the state of the *first* (failing) alternative — together with the
  concatenation of *all* alternatives' failures.

  The consequences are structural, not cosmetic:
  - A rule body's later predicates are evaluated against a state that earlier, failed
    predicates already mutated. `POOL`'s `RetirePool` branch inserts an unregistered pool
    into `psRetiring` after having failed `StakePoolNotRegisteredOnKeyPOOL`.
  - Conway's `LEDGER` feeds `certStateAfterCERTS` into `GOV`'s **environment**. If `CERTS`
    failed, `GOV` still runs, and it validates votes against a half-applied `CertState` —
    so which `GOV` failures appear depends on how far `CERTS` got.
  - Shelley's `LEDGER` drains the withdrawal accounts and calls `DELEGS` even when
    `testIncompleteAndMissingWithdrawals` failed.

  The *only* short-circuits are explicit and named: `whenFailureFree` (which consults an
  `isFailing` flag threaded down through `SubTrans`, so it also sees failures raised in a
  sibling rule earlier in the same transition) and `labeled`/`ValidateSuchThat`.
- **Naive-implementation trap**: `if (!check) return Result.fail(…)` at the first failing
  predicate — the default shape of every Java validator. It produces one failure where
  Haskell produces several, and, far worse, it never constructs the intermediate mutated
  state, so the *set* of downstream failures differs and, through the CERTS→GOV environment
  path, so can the accept/reject verdict for rules that read that state.

  The correct Java shape is a rule interpreter with an explicit failure accumulator plus a
  state that keeps being threaded, and an explicit `whenFailureFree` guard at exactly the
  places the Haskell has one — not "everywhere" and not "nowhere".
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/small-steps/src/Control/State/Transition/Extended.hs:703-708`
  ```haskell
  runClause (Predicate cond orElse val) =
    case vp of
      ValidateNone -> pure val
      _ -> case cond of
        Success x -> pure x
        Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
  ```
  and `:713-723` (`SubTrans`: `pure $ next ss` regardless of `sfails`), `:747-757`
  (`successOrFirstFailure` returning `fst s'` with `concatMap snd xs`),
  `:479-487` + `:689-702` (`whenFailureFree` / `isFailing`).
  Sites: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:307-324`;
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:410-437`
  (`certStateAfterCERTS` passed as part of `GovEnv`);
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledger.hs:338-354`.
- **Consequence if wrong**: `ApplyTxError` carries a different failure list (CBOR-visible to
  every mempool client), and — via CERTS→GOV — a governance action can be reported as
  nonexistent in one implementation and as existing in the other, changing which of two
  failing paths the node takes.
- **Test vector**: a Conway transaction with (a) a `RegDRepTxCert` for an already-registered
  DRep — `CERTS` fails with `ConwayDRepAlreadyRegistered` — and (b) a vote cast by that same
  DRep. Haskell: `CERTS` fails *and* `GOV` runs against the `CertState` in which the DRep is
  present, so the vote is accepted by `GOV` and only the `CERTS` failure appears. A
  short-circuiting Java implementation stops after (a) and never learns whether the vote
  would have been rejected — which matters as soon as either rule's outcome is compared.
  Simpler, self-contained vector: a Shelley `RetirePool` for an unregistered pool with an
  out-of-range epoch → Haskell yields **both** `StakePoolNotRegisteredOnKeyPOOL` and
  `StakePoolRetirementWrongEpochPOOL`; a short-circuiting implementation yields only the first.
- **Existing golden data**: NONE dedicated; `whenFailureFree` is covered by
  `06-utxo-witness-rules.md` but the state-threading is not.

---

### HSK-10: Predicate failures come out reverse-chronologically inside a rule and chronologically across a `trans` boundary
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: LAZINESS
- **Applies to**: all eras, every `ApplyTxError` and every `BlockTransitionError`
- **Behaviour**: the interpreter accumulates failures by **prepending** to a list, in two
  different shapes. A rule's own predicates prepend `reverse (NE.toList errs)` — so within
  one rule body, failures come out in reverse order of evaluation. A sub-rule's failures are
  prepended one at a time by `traverse_ (\a -> modify (first (a :)))`, which is equivalent to
  prepending the reversal — so crossing a `trans` boundary reverses them *again*, back to
  chronological. Alternative `transitionRules` are concatenated in declaration order.

  On top of that, `CERTS` is right-recursive: it recurses on the sequence prefix and then
  applies `CERT` to the **last** certificate. So for certificates `[c₁ … cₙ]`, `cₙ`'s
  failures end up near the head of the list and `c₁`'s near the tail.

  The composite result is a list order that is neither evaluation order nor certificate
  order, and that flips parity with nesting depth. It is CBOR-encoded and sent to every
  mempool client as `ApplyTxError`.
- **Naive-implementation trap**: appending each failure to an `ArrayList` in evaluation order
  — the only natural Java shape — produces the chronological list, which is the reverse of
  what a rule's own predicates produce and the same as what a sub-rule's produce. Neither
  "always reverse" nor "never reverse" is right; the parity must be tracked per nesting
  level. A `Deque.addFirst` at the leaf plus a second `addFirst` per `trans` level reproduces
  it exactly.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/small-steps/src/Control/State/Transition/Extended.hs:708`
  (`modify (first (map orElse (reverse (NE.toList errs)) <>))`) versus `:721`
  (`traverse_ (\a -> modify (first (a :))) $ wrapFailed @sub @s <$> sfails`) and `:753`
  (`concatMap snd xs`).
  Right-recursion: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:246-251`
  ```haskell
  gamma :|> txCert -> do
    certState' <- trans @(CERTS era) $ TRC (env, certState, gamma)
    trans @(EraRule "CERT" era) $ TRC (CertEnv …, certState', txCert)
  ```
  The `Validation` applicative used by `runTest`/`sequenceA_` accumulates left-to-right and
  is then reversed at `:708`; see
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:202-212`.
  Wire type: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:326-328`.
- **Consequence if wrong**: the CBOR bytes of a `MsgRejectTx` differ from the reference
  node's. No consensus effect, but every conformance test that compares failure lists, and
  every client that displays "the first error", disagrees.
- **Test vector**: a Shelley transaction whose UTXO rule fails two predicates in a body,
  e.g. `ValueNotConservedUTxO` (evaluated first) and `OutputTooSmallUTxO` (evaluated second),
  with no sub-rule between them. Haskell yields `[OutputTooSmallUTxO, ValueNotConservedUTxO]`.
  A Conway transaction with three invalid certificates `[c₁, c₂, c₃]` yields the `c₃` failure
  first.
- **Existing golden data**: `04-conway-governance.md:2565-2581` pins the *relative* order of
  two governance checks; nothing pins the list-construction parity.

---

### HSK-11: `TxInfoResult` builds every Plutus language's script context eagerly-looking but lazily — forcing them all rejects valid Conway governance transactions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: LAZINESS
- **Applies to**: Babbage onward; the failure mode is Conway-specific
- **Behaviour**: `mkTxInfoResult` names the V1, V2 and V3 translations of the *same*
  transaction in one constructor application:
  ```haskell
  mkTxInfoResult lti = ConwayTxInfoResult
    (toPlutusTxInfo SPlutusV1 lti) (toPlutusTxInfo SPlutusV2 lti) (toPlutusTxInfo SPlutusV3 lti)
  ```
  The record's fields carry no bang, and the source comment on the declaration says
  "Fields must be kept lazy". `lookupTxInfoResult` then pulls out only the field matching the
  script's own language.

  This is not an optimisation. In Conway, `toPlutusTxInfo SPlutusV1` and `SPlutusV2` both
  call `guardConwayFeaturesForPlutusV1V2`, which returns `Left` for **any** transaction that
  carries voting procedures, proposal procedures, a non-zero treasury donation, or a
  `currentTreasuryValue`. So for every governance transaction, the V1 and V2 fields are
  `Left (ContextError …)` values that are never demanded, because the transaction's scripts
  are all V3.

  The same shape appears one level up: `AlonzoStAnnTx` has one strict field (`asatTx`) and
  five lazy ones, including `asatPlutusScriptsWithContext ::
  Either (NonEmpty (CollectError era)) [PlutusWithContext]`.
- **Naive-implementation trap**: a Java `TxInfoResult` record whose constructor computes all
  three translations, or a `Map<Language, TxInfo>` built eagerly in `mkStAnnTx`. Every Conway
  transaction that votes, proposes, or donates to the treasury then fails at construction
  time — including the ones whose only scripts are PlutusV3, which is the normal case for
  governance. This is the single most likely way to reject valid mainnet Conway blocks.

  The correct Java shape is a per-language `Supplier`/memoised lazy holder, computed on first
  demand from `lookupTxInfoResult`, with the translation errors surfacing only when the
  matching language is actually needed.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:159-163`
  (`ConwayTxInfoResult` declaration with the "Fields must be kept lazy" comment) and `:177-180`
  (`mkTxInfoResult`); the guard at `:368-397`, invoked at `:423` (V1) and `:467` (V2) and
  **absent** from the V3 instance.
  Same comment in Babbage:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:243-246`;
  Dijkstra: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:289-294`.
  The lazy-field record:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:556-565`
  (only `asatTx` is `!`), populated at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:152-161`,
  demanded at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:176`.
- **Consequence if wrong**: every Conway governance transaction whose scripts are V3-only is
  rejected → the Java node cannot follow the chain past the first block containing a vote or
  a proposal.
- **Test vector**: a Conway transaction with one PlutusV3 spending script, one
  `VotingProcedure`, and no V1 or V2 scripts at all. Haskell: `UTXOS` succeeds, the V3 script
  runs. Eager Java: `ContextError` (Conway's `PlutusPurposeNotSupported` / the
  `guardConwayFeaturesForPlutusV1V2` failure) raised before any script runs.
  A treasury-donation variant with `treasuryDonation = Coin 1` and a V3 minting script
  exercises the same path with no governance state involved.
- **Existing golden data**: `05-plutus-ledger-integration.md` records
  `guardConwayFeaturesForPlutusV1V2` itself; no vector covers the laziness that makes it
  harmless.

---

### HSK-12: `getMinFeeTxUtxo` — one shared `feesOK` line resolves to two different fee formulas in Babbage and Conway
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DISPATCH
- **Applies to**: Shelley through Dijkstra; the divergence is at the Babbage/Conway boundary
- **Behaviour**: `EraUTxO` has a method `getMinFeeTxUtxo :: PParams era -> Tx l era -> UTxO era
  -> Coin`. Shelley, Allegra, Mary, Alonzo and Babbage all instantiate it as
  `getMinFeeTxUtxo pp tx _ = getShelleyMinFeeTxUtxo pp tx` — the `UTxO` argument is
  **discarded**. Conway instantiates it as `getConwayMinFeeTxUtxo`, which walks the UTxO to
  measure the reference scripts reachable from the transaction's inputs and reference inputs,
  and adds the tiered reference-script fee.

  The call site is a single line in `feesOK`, and Conway's `UTXO` rule reuses Babbage's rule
  body verbatim (`type instance EraRule "UTXO" ConwayEra` chains through). So the same source
  line, in the same module, computes two different minimum fees depending only on the era
  type parameter.

  The measurement function has its own two-part semantics that a `Set`-based Java
  implementation gets wrong: `txNonDistinctRefScriptsSize` counts a reference script **once
  per input that carries it** (duplicates are counted repeatedly), but the input set itself is
  `referenceInputs ∪ inputs`, so an input appearing in both is counted once.
- **Naive-implementation trap**: a single `Coin computeMinFee(PParams pp, Tx tx, UTxO utxo)`
  used for all eras, with the reference-script term either always on (over-charges Babbage) or
  always off (under-charges Conway). Under-charging is the dangerous direction: the Java node
  admits and relays transactions the network rejects with `FeeTooSmallUTxO`, and produces
  blocks containing them.

  Second trap: deduplicating the reference scripts into a `Set<Script>` before summing their
  sizes. Two inputs carrying the same reference script must be counted twice.
- **Evidence**: class method at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:285`.
  Instances: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:179`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:59`,
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:134`
  with the implementation at `:149-170`:
  ```haskell
  getConwayMinFeeTxUtxo pparams tx utxo =
    getMinFeeTx pparams tx $ txNonDistinctRefScriptsSize utxo tx

  txNonDistinctRefScriptsSize utxo tx = getSum $ foldMap (Sum . originalBytesSize . snd) refScripts
    where
      inputs = (tx ^. bodyTxL . referenceInputsTxBodyL) `Set.union` (tx ^. bodyTxL . inputsTxBodyL)
      refScripts = getReferenceScriptsNonDistinct utxo inputs
  ```
  Shared call site:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:201`
  (`minFee = getMinFeeTxUtxo pp tx u`).
- **Consequence if wrong**: every Conway transaction that reads a reference script is
  under-priced → `FeeTooSmallUTxO` divergence → the Java node forges invalid blocks and
  accepts invalid ones.
- **Test vector**: a Conway transaction with one reference input whose output carries a
  1000-byte reference script, `minFeeRefScriptCostPerByte = 15`. Babbage's formula gives
  `minFeeA * size + minFeeB`; Conway's adds `tierRefScriptFee` over 1000 bytes. Same
  transaction bytes, two different `minFee` values in two adjacent eras.
  Duplicate-counting vector: two inputs whose outputs carry the *same* 1000-byte reference
  script → `txNonDistinctRefScriptsSize = 2000`, not 1000.
- **Existing golden data**: NONE for the dispatch; the tiered fee formula itself is FEE-35.

---

### HSK-13: `getWitsVKeyNeeded` — Conway ignores the `CertState` argument entirely, so genesis-delegate witnesses vanish and voter witnesses appear
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DISPATCH
- **Applies to**: Shelley through Dijkstra; the divergence is at the Babbage/Conway boundary
- **Behaviour**: `EraUTxO`'s `getWitsVKeyNeeded :: CertState era -> UTxO era -> TxBody l era ->
  Set (KeyHash Witness)` has three distinct implementations behind one call site in
  `validateNeededWitnesses`:
  - Shelley/Allegra/Mary → `getShelleyWitsVKeyNeeded`, which reads `dsGenDelegs` out of the
    `CertState` to add genesis-delegate witnesses for MIR and genesis-key-delegation
    certificates;
  - Alonzo/Babbage → `getAlonzoWitsVKeyNeeded`, the same plus `reqSignerHashes`;
  - Conway → `getWitsVKeyNeeded _ = getConwayWitsVKeyNeeded` — the `CertState` argument is
    **pattern-matched away**. Conway uses `getShelleyWitsVKeyNeededNoGov` (no genesis
    delegates at all, because Conway has no genesis-key governance), plus `reqSignerHashes`,
    plus `voterWitnesses`, which folds the `Map Voter …` and adds a key hash for every
    `CommitteeVoter`/`DRepVoter` with a key credential and for every `StakePoolVoter`.

  The `_` in Conway's instance head is the whole finding: the argument is still *passed* at
  the call site, so a reader of `Shelley/Rules/Utxow.hs:432` cannot tell that Conway drops it.
- **Naive-implementation trap**: a single
  `Set<KeyHash> requiredKeyWitnesses(CertState cs, UTxO utxo, TxBody body)` with the union of
  everything. It demands genesis-delegate witnesses in Conway (where the certificates do not
  exist, so the set is empty and it happens to be harmless) — but the reverse composition,
  a shared method that omits `voterWitnesses`, under-demands in Conway and accepts
  transactions with unsigned votes. Splitting by era is required, not optional.
- **Evidence**: class method at
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:281`.
  Shelley: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:253-263`
  (`… \`Set.union\` witsVKeyNeededGenDelegs txBody (dsGenDelegs (certState ^. certDStateL))`).
  Conway: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:132`
  (`getWitsVKeyNeeded _ = getConwayWitsVKeyNeeded`) with `:172-194`:
  ```haskell
  getConwayWitsVKeyNeeded utxo txBody =
    getShelleyWitsVKeyNeededNoGov utxo txBody
      `Set.union` Set.map asWitness (txBody ^. reqSignerHashesTxBodyG)
      `Set.union` voterWitnesses txBody

  voterWitnesses txb = Map.foldrWithKey' accum mempty (unVotingProcedures (txb ^. votingProceduresTxBodyL))
    where accum voter _ khs = maybe khs (`Set.insert` khs) $ case voter of
            CommitteeVoter cred -> credKeyHashWitness cred
            DRepVoter cred -> credKeyHashWitness cred
            StakePoolVoter poolId -> Just $ asWitness poolId
  ```
  Shared call site:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:432`
  (`let needed = getWitsVKeyNeeded certState utxo txBody`), reached from Shelley `:323`,
  Alonzo `.../Alonzo/Rules/Utxow.hs:363`, Babbage `.../Babbage/Rules/Utxow.hs:384`,
  Dijkstra `.../Dijkstra/Rules/Utxow.hs:293`.
- **Consequence if wrong**: either spurious `MissingVKeyWitnessesUTXOW` (rejecting valid
  transactions) or a missing witness requirement (accepting a transaction whose vote nobody
  signed).
- **Test vector**: a Conway transaction containing one `DRepVoter (KeyHashObj kh)` vote and
  no certificates. `getWitsVKeyNeeded` must contain `asWitness kh`. The same transaction
  shape in Babbage has no votes, so an implementation that never adds voter witnesses passes
  every pre-Conway test and fails the first Conway vote.
  Mirror vector: a Shelley transaction with a `GenesisDelegCert` — the needed set must
  contain the genesis delegate key hash read from `dsGenDelegs`, i.e. from the *state*, not
  from the transaction.
- **Existing golden data**: NONE for the dispatch.

---

### HSK-14: `EraRule` aliasing means Mary executes Allegra's UTXO body with Mary's `Val` instance — the same source lines, different arithmetic
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: DISPATCH
- **Applies to**: Mary (UTXO), Babbage (BBODY), Conway (LEDGERS, UTXO), Dijkstra (nine rules)
- **Behaviour**: `type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra`. Mary has no
  UTXO rule of its own: it runs Allegra's transition body, parameterised by `MaryEra`. The
  value-conservation predicate inside that body is
  `getConsumedValue pp lookupKeyDeposit … == getProducedValue pp isStakePool txBody`, and
  those are `EraUTxO` methods. Allegra instantiates them with `getConsumedCoin` /
  `shelleyProducedValue` — plain `Coin`. Mary instantiates them with the multi-asset
  versions. So one source line means "compare two `Coin`s" in Allegra and "compare two
  `MaryValue`s pointwise" in Mary.

  The pattern recurs: Babbage reuses Alonzo's `BBODY`; Conway reuses Babbage's `LEDGERS` and
  Babbage's `UTXO` body while overriding `getProducedValue` with `conwayProducedValue`, which
  adds `treasuryDonationTxBodyL` to the produced side; Dijkstra reuses Conway's NEWEPOCH,
  ENACT, UTXOS, TICKF, RATIFY, CERTS, DELEG and HARDFORK, and Babbage's LEDGERS. Conway
  additionally maps `EraRule "PPUP"`, `"UPEC"`, `"NEWPP"`, `"MIR"` and `"DELEGS"` to
  `VoidEraRule` — rules that exist in the type index and have no inhabitants.
- **Naive-implementation trap**: modelling era rules as a Java class hierarchy where
  `MaryUtxoRule extends AllegraUtxoRule` and inheriting the conservation check. The inherited
  method closes over `Coin` arithmetic at compile time; there is no late binding of the
  *value type*. Every multi-asset transaction then conserves only its ADA component and the
  token quantities are unchecked — minting is unbounded.

  Conway's `conwayProducedValue` is the same trap in the fee direction: an inherited
  `producedValue()` without the treasury-donation term makes every donation transaction fail
  `ValueNotConservedUTxO`.

  The correct Java shape is composition, not inheritance: the rule body takes a
  `ValueOps<V>`-style strategy object selected per era, and the era table names which
  strategy each rule gets. `VoidEraRule` must be a hard error, not an empty method.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:71`
  (`type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra`) with the differing
  instances at `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:42-44`
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/UTxO.hs:26-28`.
  Conway's produced-value override:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:107-124`
  ```haskell
  conwayProducedValue pp isStakePool txBody =
    getProducedMaryValue pp isStakePool txBody
      <+> inject (txBody ^. treasuryDonationTxBodyL)
  ```
  Other aliases: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Era.hs:84`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:244`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:210-292`.
  `VoidEraRule` mappings: `.../Conway/Era.hs:72, 78, 84, 90, 96`.
  Conway's `UTXOS` `State` is `()` where Alonzo's and Babbage's is `ShelleyGovState era`:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:184`.
- **Consequence if wrong**: unchecked minting in Mary (an attacker creates tokens from
  nothing), or every Conway treasury donation rejected.
- **Test vector**: a Mary transaction whose ADA in and out balance exactly but which mints
  1000 units of a policy it does not hold a script for, with the minted tokens sent to an
  output. Haskell: `ValueNotConservedUTxO` from the multi-asset comparison. A Coin-only
  inherited check: accepted (and then `ScriptWitnessNotValidatingUTXOW` from a different
  rule, which is a different failure and, if the policy *is* witnessed, no failure at all).
  Conway: a transaction with `treasuryDonation = Coin 1_000_000` and inputs exceeding outputs
  plus fee by exactly that amount — Haskell balances, Babbage's formula reports
  `ValueNotConservedUTxO`.
- **Existing golden data**: NONE for the aliasing.

---

### HSK-15: `ExUnits` fields are `Natural` — unbounded — so the per-transaction and per-block totals cannot overflow; a Java `long` wraps
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NUMERIC-TYPE
- **Applies to**: Alonzo onward
- **Behaviour**: `ExUnits` wraps `ExUnits' Natural`. `Natural` is arbitrary precision. Its
  `Semigroup`/`Monoid` is derived through the newtype, so `<>` adds componentwise with no
  bound. `totExUnits tx = foldMap snd (redeemers)` sums the redeemer ExUnits of one
  transaction; `validateExUnits txs ppMax` computes `foldMap totExUnits txs` over an entire
  block. Both sums are exact.

  The *inputs* to those sums are bounded only by the decoder, which rejects any single
  `ExUnits` component above `maxBound :: Int64` = 9 223 372 036 854 775 807. A transaction may
  carry many redeemers and a block many transactions, so both sums can exceed 2⁶⁴ while every
  individual field is decodable. The per-transaction check
  (`validateExUnitsTooBigUTxO`, in `UTXO`) and the per-block check (`validateExUnits`, in
  `BBODY`) then compare the exact sum pointwise against the parameter and reject.

  Note the ordering that makes the overflow reachable rather than academic: in
  `alonzoBbodyTransition` the per-block check runs **after** `LEDGERS`, so both checks are
  performed on the same block; an implementation that wraps on the per-transaction sum also
  wraps on the per-block sum, and both comparisons pass.
- **Naive-implementation trap**: `long mem` / `long steps` — the obvious Java field type,
  since each decoded component provably fits a `long`. Two redeemers with
  `mem = 9_223_372_036_854_775_807` sum to `-2` in Java, which is `<=` any positive
  `maxTxExUnits`, so the transaction passes. Haskell computes 18 446 744 073 709 551 614 and
  rejects. `Math.addExact` throwing is also wrong — Haskell does not throw, it produces a
  large number and *rejects the transaction*, which is a different outcome from "block failed
  to process". The correct Java shape is `BigInteger`, or a `long` with a saturating add that
  clamps at `Long.MAX_VALUE` (safe only because every real limit is far below that).
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:104-106`
  (`newtype ExUnits = WrapExUnits {unWrapExUnits :: ExUnits' Natural}` … `deriving newtype
  (Monoid, Semigroup)`), `:136-144` (`pattern ExUnits :: Natural -> Natural -> ExUnits`),
  and the decoder bound at `:206-231`:
  ```haskell
  decNat = do
    x <- decCBOR
    when (x > fromIntegral (Prelude.maxBound :: Int64))
      (cborError $ DecoderErrorCustom "ExUnits field" "values must not exceed maxBound :: Int64")
    pure $ wordToNatural x
  ```
  Sums: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:460-464`
  (`totExUnits tx = foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL`) and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:166-176`
  (`let txTotal = foldMap totExUnits txs in pointWiseExUnits (<=) txTotal ppMax ?! …`),
  with the ordering at `.../Alonzo/Rules/Bbody.hs:213-223` (LEDGERS first, `validateExUnits`
  after).
- **Consequence if wrong**: a block whose transactions collectively (or a transaction whose
  redeemers collectively) declare more than 2⁶⁴ execution units is accepted where the network
  rejects it. Cheap to construct: two redeemers is enough.
- **Test vector**: one Alonzo/Conway transaction with two redeemers, both declaring
  `ExUnits {mem = 9223372036854775807, steps = 1}`. Decoding succeeds (each field is exactly
  `maxBound :: Int64`). `totExUnits` = `ExUnits {mem = 18446744073709551614, steps = 2}`.
  `pointWiseExUnits (<=) totExUnits maxTxExUnits` → `False` → `ExUnitsTooBigUTxO`.
  A Java `long` sum gives `mem = -2`, `steps = 2` → passes. A third redeemer with the same
  mem makes the Java sum `9223372036854775805`, still positive, still under nothing sensible
  — so the vector must be exactly two.
- **Existing golden data**: NONE. FEE-42 covers the two-level structure but only with
  realistic magnitudes.

---

### HSK-16: partial functions hidden inside lenses and getters throw at force time, not at call time
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: LAZINESS
- **Applies to**: all eras
- **Behaviour**: several `Lens'`/`SimpleGetter` definitions in the ledger's public API contain
  `error` in their bodies. Because a lens *setter* builds a value rather than forcing one, the
  exception surfaces when the resulting structure is next forced — which may be in a different
  rule, a different module, or never.
  - `coinTxOutL` and `compactCoinTxOutL` set through `toCompactPartial`, which is
    `fromMaybe (error $ "Illegal value in TxOut: " <> show v) . toCompact`. Setting a
    `Coin` that exceeds `maxBound :: Word64` on a `TxOut` succeeds; forcing that `TxOut`
    throws.
  - `wireSizeTxF` contains `error $ "Impossible: Size of the transaction is too big: " ++ show n`.
  - `lookupTxInfoResultImpossible` is an `error` reached by a fall-through in
    `lookupTxInfoResult`.
  - Reward arithmetic: `calcStakePoolOperatorReward` and `calcStakePoolMemberReward` divide by
    `sigma` guarded only by `f <= cost`, not by `sigma /= 0`; a zero `sigma` throws
    `Ratio has zero denominator` from inside a lazily-consumed reward map. `mkApparentPerformance`
    *does* guard `sigma == 0` but only on one branch, and `beta` is a `where` binding evaluated
    only on the other.
  - `Set.deleteFindMin` in `filterRewards` is applied through `Data.Map.Strict.map`, which
    **does** force to WHNF — so this one throws eagerly if a reward set is empty.

  Assertions are a different story and are covered by `JAVA-TRAPS.md` §11: `throw $!
  AssertionException` fires only when `globalAssertionPolicy` is not `AssertionsOff`, and the
  default is off.
- **Naive-implementation trap**: Java throws at the assignment. A `txOut.setCoin(hugeCoin)`
  that throws immediately is *more* correct than the Haskell and therefore wrong: the Haskell
  code paths that build such a `TxOut` and then discard it without forcing complete
  successfully. Conversely, a Java implementation that stores the value and never validates it
  never throws at all. Neither matches. Where this matters is in era translation
  (`upgradeTxOut \`Map.map\` unUTxO utxo` uses `Data.Map.Strict.map`, so it *is* forced per
  entry at the hard-fork boundary) versus in speculative construction inside the mempool,
  where it is not.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:456-458`
  (`toCompactPartial`), used by `coinTxOutL` at `:428` and `compactCoinTxOutL` at `:437`;
  `.../Core.hs:678-681` (`wireSizeTxF`);
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:251-254`;
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:92-97`
  (guarded) versus `:122-125` and `:152-155` (unguarded division by `sigma`);
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:180`
  (`Map.map Set.deleteFindMin rewards`).
  Hard-fork forcing site:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:194`.
  There is **no** `unsafePerformIO` anywhere in `eras/*/impl/src` or
  `libs/cardano-ledger-core/src` — the only hits in the repository are in
  `libs/cardano-ledger-test/`.
- **Consequence if wrong**: a node that throws eagerly crashes where the reference node
  proceeds; a node that never checks silently stores a value the reference node cannot
  represent, and the divergence surfaces later as a serialisation mismatch.
- **Test vector**: build a Mary `TxOut` with `coinTxOutL .~ Coin (2^64)`. Haskell: the
  assignment succeeds and returns a `TxOut`; `seq` on it (or `Map.insert` into a
  `Data.Map.Strict` UTxO) throws `Illegal value in TxOut: Coin 18446744073709551616`.
  A Java setter that validates eagerly throws at the assignment; a Java setter that stores a
  `BigInteger` never throws.
- **Existing golden data**: NONE.

---

### HSK-17: `merge` in the Plutus script collector reverses both the script list and the error list
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Alonzo onward
- **Behaviour**: `scriptsWithContextFromLedgerTxInfoWithResult` walks the
  `[(PlutusPurpose AsIxItem era, SupportedPlutusRunnable era)]` list left to right but builds
  its accumulator by **consing**. Successes come out as `[cₙ, …, c₁]` and errors as
  `aₙ :| [… , a₁]` — both **reversed** relative to `getScriptsNeeded`, whose own order is the
  `<>`-concatenation spending → withdrawing → certifying → minting (→ voting → proposing in
  Conway).

  Two further wrinkles in the same six lines:
  - `gg (Right t) (Right cs)` with `f t = Left e` returns `Left [e]`, **discarding** every
    success accumulated so far — the first translation failure resets the accumulator to a
    singleton.
  - `gg (Right _) (Left cs) = Left cs` — a success encountered after an error is dropped
    silently.

  `evalPlutusScriptsWithLogs` then consumes the reversed list, forcing each result with a bang
  before recursing (so the eventlog `BEGIN`/`END` markers bracket correctly) and combining with
  `Semigroup ScriptResult`, which concatenates both the passes and the failures. There is no
  short-circuit: **every** script runs even after the first failure.
- **Naive-implementation trap**: `for (var s : scriptsNeeded) { if (!eval(s)) return FAIL; }`
  — stops at the first failure and reports it. Haskell runs all of them and reports them in
  reverse `scriptsNeeded` order. The `TagMismatchDescription` inside
  `ValidationTagMismatch (FailedUnexpectedly …)` is CBOR-encoded, so the order is wire-visible.
  The natural Java `ArrayList.add` also produces forward order.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:171-185`
  ```haskell
  merge _f [] answer = answer
  merge f (x : xs) zs = merge f xs (gg x zs)
    where
      gg (Right t) (Right cs) =
        case f t of
          Right c -> Right $ c : cs
          Left e -> Left [e]
      gg (Left a) (Right _) = Left [a]
      gg (Right _) (Left cs) = Left cs
      gg (Left a) (Left cs) = Left $ NonEmpty.cons a cs
  ```
  and `:191-207` (`evalPlutusScriptsWithLogs`, `!res` then `<> evalPlutusScriptsWithLogs rest`).
  `Semigroup ScriptResult`:
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:174-178`.
  Order of `scriptsNeeded`:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:319-322`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:67-73`.
  Wire-visible consumer:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:154`.
- **Consequence if wrong**: the `ApplyTxError` bytes for a phase-2-failing transaction differ
  from the reference node's; conformance tests that compare failure payloads disagree. No
  accept/reject change, because `Fails` in any position makes the whole result `Fails`.
- **Test vector**: a Conway transaction with two failing Plutus scripts, one spending
  (purpose index `Spending 0`) and one minting (`Minting 0`). `scriptsNeeded` order is
  spending-then-minting; the `FailedUnexpectedly` list must be **minting first**.
- **Existing golden data**: NONE.

---

### HSK-18: `PVCannotFollowPPUP` reports whichever illegal proposal `Data.Foldable.find` reaches first — ascending genesis-key-hash order
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Shelley through Babbage (the eras with a PPUP rule)
- **Behaviour**: the illegal-protocol-version check is a `Data.Foldable.find` over
  `pup :: Map (KeyHash Genesis) (PParamsUpdate era)`. `Foldable` for `Data.Map` folds over
  **values in ascending key order**, so `find` returns the proposal belonging to the
  numerically smallest genesis key hash among those proposing an illegal version. That
  `ProtVer` is then embedded in the `PVCannotFollowPPUP` failure and CBOR-encoded.

  The same `Foldable (Map k)` instance is the reason `Map.foldr` in `votedFuturePParams`
  iterates values without keys, and the reason `length`/`sum`/`elem` on a ledger `Map` speak
  about values rather than keys.
- **Naive-implementation trap**: iterating a `HashMap<KeyHash, PParamsUpdate>` and returning
  the first illegal proposal found — the iteration order of a `HashMap` is unspecified and of
  a `LinkedHashMap` is insertion order (i.e. wire order). Either reports a different
  `ProtVer` when two genesis nodes propose two different illegal versions in the same
  transaction. A `TreeMap` with the correct unsigned-byte comparator (HSK-01) matches.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:169-174`
  ```haskell
  let firstIllegalProtVerUpdate = do
        ppu <- F.find (not . hasLegalProtVerUpdate pp) pup
        -- SNothing is considered legal
        SJust newBadProtVer <- Just (ppu ^. ppuProtocolVersionL)
        Just newBadProtVer
  failOnJust firstIllegalProtVerUpdate PVCannotFollowPPUP
  ```
  Note also that the `do` block is in `Maybe`: if `find` locates an illegal proposal whose
  `ppuProtocolVersion` is `SNothing`, the pattern-match failure makes the whole block
  `Nothing` and **no failure is raised at all**, even though a *later* key in the map may
  carry an illegal `SJust`. `MonadFail Maybe` is doing load-bearing work here.
- **Consequence if wrong**: a different `PVCannotFollowPPUP` payload, or — through the
  `MonadFail Maybe` short-circuit — a raised failure where the reference node raises none.
  The latter is a validity difference, not merely a reporting one.
- **Test vector**: two genesis keys `G₁ < G₂` (unsigned byte order) both proposing in one
  transaction, `G₁` with `protocolVersion = SNothing` but an otherwise-illegal update and
  `G₂` with `protocolVersion = SJust (ProtVer 9 0)` when the current version is 2.
  Construct `hasLegalProtVerUpdate` to be `False` for both. Haskell: `find` returns `G₁`'s
  update, the `SJust` pattern fails, `firstIllegalProtVerUpdate = Nothing`, **no failure**.
  An implementation that scans for the first proposal with an illegal `SJust` raises
  `PVCannotFollowPPUP (ProtVer 9 0)`.
- **Existing golden data**: NONE.

---

### HSK-19: the compact `MaryValue` layout assigns policy offsets in ASCENDING order and asset-name offsets in DESCENDING order
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Mary onward, wherever a `CompactValue` is built or read
- **Behaviour**: `to :: MaryValue -> Maybe CompactValue` lays out five regions in one
  `ByteArray` and uses three *different* orderings to do it:
  - **Region D (policy ids)**: offsets are `abcRegionSize, +28, +56, …` assigned by
    `Map.fromList (zip (Set.toList pids) offsets)` — i.e. in **ascending** `PolicyID` order.
  - **Region E (asset names)**: offsets are a running sum assigned over
    `Set.toDescList (Set.fromList assetNames)` — **descending** `AssetName` order,
    deliberately, so that the empty asset name (the minimum) lands last and its offset points
    at the end of the array. The source comment says exactly this.
  - **Regions A/B/C (entries)**: `zip [0..] . sortOn (\(_, x, _) -> x)` over the prepared
    triples, i.e. sorted by *asset-name offset*, using Haskell's **stable** `sortOn`.
  The input triples come from `flattenMultiAsset`, which is `assocs` of the nested maps —
  ascending policy, then ascending asset name.

  The decoder `from` depends on all of this: it recovers each asset name's length as the
  *difference between consecutive distinct offsets* (`nubOrd` on the offsets, then
  `zip ixs (drop 1 ixs ++ [end])`). That only works if the offsets are non-decreasing along
  the entry order, which is exactly what the descending-name assignment plus the `sortOn`
  guarantees.
- **Naive-implementation trap**: laying the asset names out in ascending order, or in
  first-seen order — both produce a valid-looking array whose decoder computes negative or
  wrong lengths, so `from . to` is no longer the identity and token names come back as
  garbage bytes. Using an unstable sort for the entry table breaks ties between two entries
  with the same asset-name offset (the same asset name under two policies), which shuffles
  regions A/B/C relative to each other.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:600-712`
  ```haskell
  preparedTriples <- zip [0 ..] . sortOn (\(_, x, _) -> x) <$> traverse prepare triples
  …
  pidOffsetMap =
    let offsets = enumFromThen (fromIntegral abcRegionSize) (fromIntegral (abcRegionSize + pidSize))
     in Map.fromList (zip (Set.toList pids) offsets)
  …
  -- Putting asset names in descending order ensures that the empty string
  -- is last, so the associated offset is pointing to the end of the array
  assetNames = Set.toDescList $ Set.fromList $ (\(_, an, _) -> an) <$> triples
  …
  assetNameOffsetMap =
    let offsets = scanl (+) (abcRegionSize + pidBlockSize) assetNameLengths
     in fromIntegral <$> Map.fromList (zip assetNames offsets)
  ```
  and `:741-800` (`from`, with the consecutive-offset length recovery).
  `flattenMultiAsset`: `.../Value.hs:935-939`.
- **Consequence if wrong**: `CompactValue` round-trips corrupt token names, so every UTxO
  entry stored in the compact form has a different `MaryValue` when read back — every
  balance and every `ValueNotConservedUTxO` check that touches such an entry diverges. The
  compact form is also what `MemPack` serialises for the on-disk UTxO, so an
  incorrectly-laid-out store is unreadable by the reference node.
- **Test vector**: `MaryValue (Coin 0)` with one policy `P` and two assets under it:
  `AssetName ""` (empty) with quantity 1 and `AssetName "\xff"` with quantity 2. Descending
  order is `["\xff", ""]`, so `"\xff"` gets the lower offset and `""` gets the offset
  pointing at the array end. The recovered length of `""` is `end - offset("") = 0`.
  Ascending assignment gives `""` the lower offset and computes
  `length("\xff") = offset("") + 0 - offset("\xff")`, which is negative.
  Ground truth: `to` then `from` in `cabal repl cardano-ledger-mary`, asserting
  `from (fromJust (to v)) == v`.
- **Existing golden data**: NONE for the layout. `02-fees-value-arithmetic.md` covers
  `representationSize` (the *size* of this layout, which is consensus-critical via
  `scaledMinDeposit`) but not the byte arrangement.

---

### HSK-20: `CompactForm Coin` derives its `Semigroup` from `Sum Word64` — wrapping addition, with a documented unchecked subtraction beside it
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: all eras; every account balance, deposit and stake quantity held in the
  `Accounts`/`UMap`/`InstantStake` structures
- **Behaviour**: `Coin` is `newtype Coin = Coin Integer` with
  `deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer` — unbounded, exact, and
  able to go negative through `Group`'s `invert`/`~~`. Its compact form is a *different*
  numeric type with a *different* monoid:
  ```haskell
  newtype CompactForm Coin = CompactCoin {unCompactCoin :: Word64}
    deriving (Semigroup, Monoid, Group, Abelian) via Sum Word64
  ```
  `Sum Word64`'s `<>` is `Word64` addition, which **wraps modulo 2⁶⁴** with no check.
  `addCompactCoin` and `sumCompactCoin` are thin wrappers over it, and
  `subtractCompactCoin` carries an explicit warning that it does not protect against
  underflow. Conversion in the other direction *is* checked: `toCompact = integerToWord64`
  returns `Nothing` for negative or over-large values, and `compactCoinOrError` turns that
  `Nothing` into an `error`.

  So the same conceptual quantity has three arithmetics in the ledger — exact-signed
  (`Coin`), exact-signed with an explicit delta type (`DeltaCoin`), and wrapping-unsigned
  (`CompactForm Coin`) — and which one applies is decided by the type at the call site.

  A second asymmetry in the same file: `EncCBOR Coin` is newtype-derived from `Integer` (so
  it would happily emit a negative), while `DecCBOR Coin` goes through
  `Plain.decodeWord64`. A `Coin` outside `[0, 2⁶⁴)` encodes but does not decode.
- **Naive-implementation trap**: a single Java `Coin` class backed by `long` used everywhere.
  It silently gets the compact-form wrapping semantics for the exact-form operations (so a
  reward or deposit computation that should go negative and be caught instead wraps to a huge
  positive), and it gets exception-throwing semantics for the compact-form ones if
  `Math.addExact` is used. The correct shape is two types: an exact `BigInteger`-backed
  `Coin`, and a `CompactCoin` that is explicitly documented as wrapping.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:104`
  (`deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer` for `Coin`), `:145-155`
  ```haskell
  instance Compactible Coin where
    newtype CompactForm Coin = CompactCoin {unCompactCoin :: Word64}
      deriving stock (Show, Generic)
      deriving newtype (Eq, NoThunks, NFData, Prim, Ord, ToCBOR, ToJSON, FromJSON, HasZero, Storable)
      deriving (Semigroup, Monoid, Group, Abelian) via Sum Word64

    toCompact (Coin c) = CompactCoin <$> integerToWord64 c
  ```
  and `:202-215`
  ```haskell
  addCompactCoin (CompactCoin x) (CompactCoin y) = CompactCoin (x + y)
  sumCompactCoin = F.foldl' addCompactCoin (CompactCoin 0)

  -- | /Warning/ - Be careful about integer overflow.
  -- Amount to be subtracted must be smaller or equal to the value that is being adjusted.
  -- This function does not protect against this.
  subtractCompactCoin (CompactCoin amount) (CompactCoin source) = CompactCoin $ subtract amount source
  ```
  Codec asymmetry: `.../Coin.hs:106-113` (`deriving newtype (… ToCBOR, EncCBOR)` versus
  `fromCBOR = Coin . toInteger <$> Plain.decodeWord64`).
  A `Sum Word64` consumer:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:232`
  (`Map.insertWith (<>) dRep (stakeAndDeposits <> balance) distr`).
- **Consequence if wrong**: total ADA is about 4.5 × 10¹⁶ and 2⁶⁴ is about 1.8 × 10¹⁹, so
  the wrap is unreachable for real balances — but `subtractCompactCoin`'s underflow is
  reachable wherever a refund exceeds a deposit, and a Java `Math.subtractExact` throws where
  Haskell produces a very large `Word64` that then fails a later `<=` check. The observable
  difference is "block rejected with a specific failure" versus "node crashed".
- **Test vector**: `subtractCompactCoin (CompactCoin 5) (CompactCoin 3)` = `CompactCoin
  18446744073709551614`, not `-2` and not an exception.
  `sumCompactCoin [CompactCoin maxBound, CompactCoin 1]` = `CompactCoin 0`.
  `toCompact (Coin (-1))` = `Nothing`; `compactCoinOrError (Coin (-1))` throws
  `Invalid ADA value: Coin (-1)`.
  Codec: `serialize' v (Coin (-1))` succeeds and produces a negative CBOR integer;
  `decodeFull' v` of those bytes at type `Coin` fails.
- **Existing golden data**: `02-fees-value-arithmetic.md` covers `subtractCompactCoin` and
  `addCompactCoin`; no vector pins the `via Sum Word64` wrap.

---

### HSK-21: `NonZero a` newtype-derives its encoder from the wrapped type but defines its decoder by hand — the invariant is enforced in only one direction
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: Conway onward (`refScriptCostStride`), plus every internal `NonZero` in the
  reward and stake-distribution code
- **Behaviour**: `NonZero a` derives `Eq`, `Ord`, `EncCBOR`, `ToCBOR`, `ToJSON`, `NoThunks`,
  `NFData` and `Storable` **from the wrapped type** — so encoding a `NonZero` is exactly
  encoding the `a` and performs no check. Its `DecCBOR`, `FromCBOR` and `FromJSON` are
  hand-written and run `nonZeroM`, which `fail`s on zero. The wrapper is therefore
  asymmetric: a zero can be constructed in memory (`unsafeNonZero`, `nonZeroOr` with a zero
  default, or `coerce`) and serialised without complaint, but cannot be read back.

  The `HasZero` class that decides "is this zero" has a `default isZero = (== 0)` for `Num`
  types and one non-obvious instance: `HasZero (Ratio a)` is `isZero = isZero . numerator` —
  a rational is zero when its numerator is, regardless of the denominator.

  `ppRefScriptCostStrideG` is a `SimpleGetter` returning a *constant*
  `knownNonZeroBounded @25_600` in Conway, while Dijkstra makes it a real, decodable
  `NonZero Word32` protocol parameter with a `PParamsUpdate` field — so from Dijkstra the
  zero check becomes reachable from a governance action.
- **Naive-implementation trap**: a Java `NonZero<T>` whose constructor validates. That is
  stricter than the Haskell in the encode direction (it cannot represent the values
  `unsafeNonZero` produces) and identical in the decode direction. The consequential trap is
  the opposite one: treating `NonZero` as a documentation-only alias for the wrapped type and
  omitting the decoder check, which accepts a `refScriptCostStride = 0` protocol-parameter
  update that the reference node rejects — and which would then divide by zero in the tiered
  reference-script fee.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:76-78`
  ```haskell
  newtype NonZero a = NonZero {unNonZero :: a}
    deriving (Show)
    deriving newtype (Eq, Ord, EncCBOR, ToCBOR, ToJSON, NoThunks, NFData, Storable)
  ```
  with `:80-100` (`class HasZero`, including `instance HasZero a => HasZero (Ratio a)` where
  `isZero = isZero . numerator`) and `:102-110`
  ```haskell
  instance (Typeable a, DecCBOR a, HasZero a) => DecCBOR (NonZero a) where
    decCBOR = decCBOR >>= nonZeroM
  ```
  Reachable-from-the-wire field:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:197`
  (`dppRefScriptCostStride :: !(THKD … f (NonZero Word32))`) and `:1134`
  (`Lens' (PParamsUpdate era) (StrictMaybe (NonZero Word32))`).
  Conway's constant: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:985`.
- **Consequence if wrong**: a Dijkstra `ParameterChange` proposal setting
  `refScriptCostStride = 0` is decoded successfully by the Java node and rejected by the
  reference node — a transaction-level accept/reject divergence at the decoder, before any
  rule runs.
- **Test vector**: CBOR `00` decoded at type `NonZero Word32` must **fail** with
  "Encountered zero while trying to construct a NonZero value"; the same bytes at `Word32`
  succeed. Encoding `unsafeNonZero (0 :: Word32)` must produce `00` with no error.
  `isZero (0 % 5 :: Ratio Word64)` is `True`; `isZero (1 % 0)` — unrepresentable, since `%`
  throws — but `isZero . numerator` means the denominator is never consulted.
- **Existing golden data**: NONE.

---

### HSK-22: `ApplyTxError` newtype-derives `Semigroup` from `NonEmpty`, so combining two rejections concatenates the failure lists
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: all eras
- **Behaviour**: each era declares
  `newtype ApplyTxError <Era> = <Era>ApplyTxError (NonEmpty (…PredFailure <Era>))`
  with `deriving newtype (EncCBOR, DecCBOR, Semigroup, Generic)`. The `Semigroup` inherited
  from `NonEmpty` is list **concatenation** — left operand's failures first — not "keep the
  first", not "keep the most severe", not a set union. Duplicates are preserved.

  The `EncCBOR`/`DecCBOR` are likewise the `NonEmpty` ones, so the wire form is a bare list
  with no wrapper — the newtype adds no tag.
- **Naive-implementation trap**: a Java `ApplyTxError` that stores a `Set<PredicateFailure>`
  (deduplicating), or that keeps only the first failure, or that adds a discriminator field
  around the list. All three change the CBOR bytes of `MsgRejectTx` in the local-tx-submission
  mini-protocol. Combined with HSK-10's ordering, the failure list is the most
  implementation-sensitive wire value in the node.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:326-328`
  ```haskell
  newtype ApplyTxError ShelleyEra = ShelleyApplyTxError (NonEmpty (ShelleyLedgerPredFailure ShelleyEra))
    deriving stock (Eq, Show)
    deriving newtype (EncCBOR, DecCBOR, Semigroup, Generic)
  ```
  identical shapes at `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary.hs:45-47`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage.hs:61-63`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:80-82`.
- **Consequence if wrong**: `MsgRejectTx` bytes differ from the reference node's. Clients that
  count failures see a different count.
- **Test vector**: `ShelleyApplyTxError [a] <> ShelleyApplyTxError [a]` is
  `ShelleyApplyTxError [a, a]` — length 2, with the same failure twice. A set-backed Java
  implementation yields length 1.
- **Existing golden data**: `12-mempool-forging.md` covers `ApplyTxError` as a type; no
  vector pins the `Semigroup`.

---

### HSK-23: `SlotNo`, `EpochNo` and `Duration` newtype-derive `Num`, `Integral` and `Enum` from `Word64` — arithmetic wraps, and two of the three helper operators clamp instead
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: all eras
- **Behaviour**: `Duration` is `newtype Duration = Duration Word64` with
  `deriving (Eq, Generic, Ord, NoThunks, Num, Integral, Real, Enum)` — every arithmetic
  operation is `Word64`'s and therefore wraps. `SlotNo` and `EpochNo` (from `cardano-slotting`)
  are the same shape. The three slot/duration operators are *not* uniform in how they treat
  the boundary:
  - `(-*) :: SlotNo -> SlotNo -> Duration` computes the **absolute** difference:
    `Duration (if s > t then s - t else t - s)`. It never wraps and it never goes negative;
    it also loses the sign, so `a -* b == b -* a`.
  - `(+*) :: SlotNo -> Duration -> SlotNo` is plain `Word64` addition and **does** wrap.
  - `(*-) :: SlotNo -> Duration -> SlotNo` **clamps at zero**:
    `SlotNo (if s > d then s - d else 0)`.
  So of the three, one is absolute-value, one wraps and one saturates. There is no single rule.
  `Semigroup Duration` is ordinary `Word64` addition.
- **Naive-implementation trap**: a Java `long`-backed `SlotNo` with `plus`/`minus` that
  behave uniformly. Subtraction that produces a negative `long` diverges from `(-*)`'s
  absolute value and from `(*-)`'s clamp; `Math.addExact` in `(+*)` throws where Haskell
  wraps. All three operators need separate implementations, and `Long.compareUnsigned` for
  the `s > t` / `s > d` tests (`JAVA-TRAPS.md` §1).

  The `Enum` derivation is a second, quieter trap: `[a .. b]` over a `Word64` newtype is
  legal and `succ maxBound` throws `bad argument`, so a Java `for (long i = a; i <= b; i++)`
  loop over slot numbers near `maxBound` neither throws nor terminates.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:46-65`
  ```haskell
  newtype Duration = Duration {unDuration :: Word64}
    deriving (Eq, Generic, Ord, NoThunks, Num, Integral, Real, Enum)

  instance Semigroup Duration where
    (Duration x) <> (Duration y) = Duration $ x + y

  (-*) :: SlotNo -> SlotNo -> Duration
  (SlotNo s) -* (SlotNo t) = Duration (if s > t then s - t else t - s)

  (+*) :: SlotNo -> Duration -> SlotNo
  (SlotNo s) +* (Duration d) = SlotNo (s + d)

  -- | Subtract a duration from a slot
  (*-) :: SlotNo -> Duration -> SlotNo
  (SlotNo s) *- (Duration d) = SlotNo (if s > d then s - d else 0)
  ```
- **Consequence if wrong**: a slot arithmetic result that differs by 2⁶⁴ (or by a sign) feeds
  the epoch computation, the validity-interval check, the KES period, and the DRep expiry —
  all of which then compare against the wrong side of a boundary.
- **Test vector**: `SlotNo 3 -* SlotNo 10` = `Duration 7` (not `-7`, not `2^64 - 7`).
  `SlotNo 3 *- Duration 10` = `SlotNo 0` (clamped).
  `SlotNo (maxBound) +* Duration 1` = `SlotNo 0` (wrapped).
  All three from the same pair of numbers, giving three different boundary behaviours.
- **Existing golden data**: NONE.

---

### HSK-24: the redeemer index is `Word32` widened to a 64-bit `Int` — Java's signed `int` turns the range check inside out
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NUMERIC-TYPE
- **Applies to**: Alonzo onward
- **Behaviour**: `AsIx ix it` is instantiated at `ix = Word32` in every era, and its `DecCBOR`
  is newtype-derived, so a redeemer key carries an unsigned 32-bit index straight off the
  wire with no bound beyond the type (CDDL agrees: `index : uint .size 4`).

  `fromIndex` — the inverse direction, which turns a wire index back into the thing it points
  at — converts that `Word32` to `Int` and then compares against the container size:
  ```haskell
  fromIndex (AsIx w32) s =
    let i = fromIntegral @Word32 @Int w32
     in if i < Set.size s then SJust $ AsIxItem w32 (Set.elemAt i s) else SNothing
  ```
  On a 64-bit build, `Word32 → Int` is a **widening** into a signed 64-bit type, so the
  conversion is lossless and non-negative. An index of 3 000 000 000 is simply larger than
  any container and yields `SNothing`.

  This is not a diagnostic path. `redeemerPointerInverse` is what builds
  `PV2/PV3.txInfoRedeemers`: `transRedeemerPointerV2V3` maps every entry of the transaction's
  `Redeemers` map through it, and `SNothing` becomes
  `RedeemerPointerPointsToNothing` — a `ContextError`, which aborts the whole script-context
  translation.
- **Naive-implementation trap**: `int index` — the obvious Java field for a "uint .size 4",
  and the type `Set.elemAt`'s Java equivalents want. `(int) 3_000_000_000L` is
  `-1_294_967_296`, and `if (i < set.size())` is **true** for any negative `i`. The
  implementation then indexes with a negative position: an `ArrayIndexOutOfBoundsException`
  if it is lucky, a wrapped or masked index if it is not. Either way it does not produce
  `RedeemerPointerPointsToNothing`.

  The mirror trap is bounding the decoded index to `Integer.MAX_VALUE` and rejecting above
  it: Haskell accepts the value at decode time and rejects it at *resolution* time, with a
  specific `ContextError` that the Alonzo path then treats differently from Babbage's
  (HSK-08). The correct Java shape is `long index` (or an `int` compared with
  `Integer.toUnsignedLong`), decoded without a range check, and an explicit unsigned
  comparison against the container size.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:283-285`
  (`newtype AsIx ix it = AsIx {unAsIx :: ix}` with `deriving newtype (… DecCBOR)`),
  instantiated at `Word32` in `.../Alonzo/Scripts.hs:344-349`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:202-208`,
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:119-125`.
  Group decoder with no range check:
  `.../Alonzo/Scripts.hs:405-413`.
  The widening comparison:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:546-581`
  ```haskell
  instance Ord k => Indexable k (Set k) where
    fromIndex (AsIx w32) s =
      let i = fromIntegral @Word32 @Int w32
       in if i < Set.size s then SJust $ AsIxItem w32 (Set.elemAt i s) else SNothing

  instance Ord k => Indexable k (Map.Map k v) where
    fromIndex (AsIx w32) mp =
      let i = fromIntegral @Word32 @Int w32
       in if i < fromIntegral (Map.size mp) then SJust . AsIxItem w32 . fst $ Map.elemAt i mp else SNothing
  ```
  Consensus path:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:211-216`
  (`transRedeemerPointerV2V3`) and `:231-239` (`transTxRedeemers`, which maps it over every
  entry of `unRedeemersL`); Dijkstra's equivalent at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:598`.
  The forward direction narrows the other way:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:364-367`
  (`fromIntegral @Int @Word32`).
- **Consequence if wrong**: a transaction carrying an out-of-range redeemer index either
  crashes the node (exception on a negative array index) or resolves to the wrong item and
  hands a script the wrong purpose — instead of producing the `RedeemerPointerPointsToNothing`
  context error that makes the reference node reject the transaction.
- **Test vector**: a Babbage or Conway transaction with one PlutusV2 script and a redeemers
  map containing the single key `[0, 3000000000]` (`Spending`, index 3 × 10⁹, encoded as
  `82 00 1a b2d05e00`). Decoding succeeds. `redeemerPointerInverse` returns `SNothing`, so
  `transTxRedeemers` returns `Left (RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 3000000000)))`,
  the context translation fails, and `CollectErrors [BadTranslation …]` rejects the
  transaction. A Java `int` implementation reaches `elemAt(-1294967296)`.
  Boundary: index `2147483647` (`Integer.MAX_VALUE`) behaves identically in both; index
  `2147483648` is the first divergence.
- **Existing golden data**: NONE.

---

### HSK-25: `RequireMOf`'s threshold is a 64-bit `Int`, and narrowing it to a Java `int` can turn an unsatisfiable script into an unconditionally true one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-04, from the Haskell-semantics pass
- **Leak kind**: NUMERIC-TYPE
- **Applies to**: Shelley (`MultiSig`) and Allegra onward (`Timelock`), all protocol versions
- **Behaviour**: the `M` of `RequireMOf M scripts` is a Haskell `Int` — machine-word width, so
  **64-bit signed** on every platform the node runs on. Its decoder is `decCBOR @Int` =
  `decodeInt`, with no range check; CDDL states the field as `int64`. The evaluator is
  `isValidMOf n SSeq.Empty = n <= 0`, so any non-positive `M` makes the script
  unconditionally true and any `M` greater than the number of sub-scripts makes it false.

  SCR-49 already records the *sign* half of this: `M <= 0` is vacuously true and a Java
  implementation that parses `M` as unsigned or rejects negatives is wrong. The *width* half
  is separate and sharper. Because the accept/reject verdict hinges on `n <= 0`, a narrowing
  conversion does not merely lose precision — it can move the value across zero:
  - `4294967296` (2³²) truncates to `int` as `0` → `n <= 0` → **always true**.
  - `-4294967296` truncates to `0` → also true, and here Haskell agrees.
  - `2147483648` (2³¹) truncates to `-2147483648` → **always true**, where Haskell says
    false (2³¹ > any plausible sub-script count).
  So the single most dangerous input is `M = 2³¹` or `M = 2³²` with a non-empty script list
  and no witnesses at all: Haskell rejects the script, a 32-bit Java field accepts it.
- **Naive-implementation trap**: `int m` for a field the CDDL calls `int64` and the CBOR
  encodes as a plain integer. Java's narrowing cast is silent; `(int) 4294967296L == 0`. Even
  a `Math.toIntExact` that throws is wrong, because Haskell does not throw — it evaluates the
  script to `False` and the transaction fails validation with
  `ScriptWitnessNotValidatingUTXOW`, not with a decode error.

  The correct Java field is `long`, decoded from any CBOR integer in the `int64` range, with
  the `m <= 0` test done on the `long`.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:183-184`
  ```haskell
  | TimelockMOf !Int !(StrictSeq (Timelock era))
  | -- Note that the Int may be negative in which case (TimelockMOf (-2) [..]) is always True
  ```
  decoder at `.../Allegra/Scripts.hs:242` (`Ann (SumD TimelockMOf) <*! Ann From <*! …`,
  i.e. `decCBOR @Int` = `decodeInt`,
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1419-1421`);
  evaluator at `.../Allegra/Scripts.hs:483-497`.
  Shelley equivalent: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:103`
  and `:305-307`.
  CDDL: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:402-408`
  (`script_n_of_k = (3, n : int64, [* native_script])`).
- **Consequence if wrong**: a native script that the network treats as unsatisfiable is
  treated as always-satisfied — any UTxO locked by such a script becomes spendable without
  witnesses in the Java node's view, so it accepts a transaction the network rejects and, if
  it is a block producer, forges an invalid block.
- **Test vector**: script `[3, 4294967296, [[0, <keyhash>]]]` (`RequireMOf 2^32` over one
  `RequireSignature`), transaction supplying **no** witnesses. Haskell:
  `isValidMOf 4294967296 [sig]` → `4294967296 <= 0` is False, `go sig` is False, recurse
  `isValidMOf 4294967296 []` → False → script fails. Java `int`: `m == 0` → `m <= 0` → True.
  Second vector at the `int` sign boundary: `[3, 2147483648, [[0, <keyhash>]]]` — Haskell
  False, Java `int` `-2147483648 <= 0` → True.
  Third vector confirming the two implementations agree where they should:
  `[3, -1, [[0, <keyhash>]]]` → True in both (SCR-49).
- **Existing golden data**: NONE. SCR-49 covers the sign, not the width.

---

## Summary

| Leak kind | Count | Ids |
|---|---:|---|
| DERIVED-ORD | 4 | HSK-01, HSK-03, HSK-05, HSK-06 |
| ITERATION-ORDER | 4 | HSK-07, HSK-17, HSK-18, HSK-19 |
| LAZINESS | 5 | HSK-08, HSK-09, HSK-10, HSK-11, HSK-16 |
| DISPATCH | 3 | HSK-12, HSK-13, HSK-14 |
| NUMERIC-TYPE | 4 | HSK-02, HSK-15, HSK-24, HSK-25 |
| NEWTYPE-DERIVING | 5 | HSK-04, HSK-20, HSK-21, HSK-22, HSK-23 |
| **Total** | **25** | |

By severity: CONSENSUS-CRITICAL — HSK-01, HSK-02, HSK-07, HSK-08, HSK-09, HSK-11, HSK-12,
HSK-13, HSK-14, HSK-15, HSK-24, HSK-25. VALIDITY — HSK-03, HSK-04, HSK-05, HSK-16, HSK-20,
HSK-21, HSK-23. INTEROP — HSK-06, HSK-10, HSK-17, HSK-18, HSK-19, HSK-22.

### What to encode explicitly rather than hope to get right

Three of these are not "implement carefully" items; they are "make the wrong thing
unrepresentable" items, because the wrong version compiles, passes every ordinary test, and
fails only on inputs an adversary chooses.

The first is **byte ordering** (HSK-01). Java's `byte` is signed, so every comparator that
touches a hash is wrong by default, and roughly half of all randomly chosen pairs order
differently. There must be exactly one `HashComparator` in the codebase, built on
`Arrays.compareUnsigned`, and no type carrying a hash may implement `Comparable` any other
way. Every derived order in the ledger — `TxIn`, `Credential`, `AccountAddress`, `Voter`,
`DRep`, `PolicyID` — is a lexicographic tuple whose leaves are that comparator, and each of
those tuples must be written out as an explicit `Comparator` with the constructor ranks
spelled as integers in *declaration* order, not tag order, not alphabetical order. The two
places where declaration order and tag order disagree (`Credential`, and `Reward`'s
hand-written instance) are the ones that will be discovered last and cost the most.

The second is **numeric type identity** (HSK-02, HSK-15, HSK-20, HSK-23, HSK-24, HSK-25).
Haskell distinguishes `Integer`, `Natural`, `Word64`, `Word32`, `Int` and `Ratio Word64` at
the type level and the ledger relies on that distinction: `ExUnits` sums must not overflow,
`CompactForm Coin` addition must wrap, rational comparison must promote to `Integer`, a
`Word32` redeemer index must widen rather than narrow, `RequireMOf`'s threshold is 64-bit
signed, and three slot operators saturate, wrap and take absolute values respectively. A Java
codebase with one `long`-backed money type, one `long`-backed slot type and `int` for
everything that CDDL calls a small `uint` collapses all of that into a single arithmetic and
gets the majority of it wrong. The types must be separate classes with no implicit conversion
between them, and the overflow discipline stated on each one — `BigInteger` for exact
quantities, an explicitly wrapping `CompactCoin`, `long` for every field the source types as
`Int` or `Word32`, and unsigned comparison throughout. "Use `BigInteger` to be safe" is not a
universal answer: where the reference implementation wraps (`CompactForm Coin`,
`addEpochInterval`, the pre-PV-9 pointer varint), reproducing consensus means reproducing the
wrap.

The third is **the absence of an ordering** (HSK-04). `ExUnits` has no `Ord` on purpose; Java's
`Comparable` invites one, and the natural lexicographic implementation accepts blocks the
network rejects. The same shape recurs for the STS interpreter (HSK-09): the natural Java
validator short-circuits and the reference implementation does not, so the failure
accumulation and the state threading have to be built deliberately rather than emerging from
early returns. In both cases the correct design is to *withhold* the convenient API — no
`compareTo` on `ExUnits`, no `return fail(...)` inside a rule body — so that the wrong code
cannot be written by accident.
