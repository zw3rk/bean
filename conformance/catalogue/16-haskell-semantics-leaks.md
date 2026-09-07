# cardano-bean conformance catalogue — Haskell language and library semantics that leak into consensus

Source of truth: `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55`
and `/Users/angerman/Projects/iohk/ouroboros-consensus` @ `0ce94ef215312633d44d049ea1a7e30eb4b3deb6`.

This file is the *Haskell* half of the catalogue. Every entry here is true because of a
language rule, a `base`/`containers` instance, or a deriving strategy — not because of
anything a specification says. None of it is discoverable from the Conway/Shelley formal
specs or from CDDL. All of it is deterministic and load-bearing.

It extends `../JAVA-TRAPS.md`, whose twelve entries (unsigned hash comparison — §0, which is
HSK-01 promoted; unsigned `Word64`, exact rationals, floor division, deliberate imprecision,
non-transitive chain order, wire-bytes hashing, list-not-set, `Ord`-not-canonical map order,
strict Ed25519, `error` as a failure mode, `assert` compiled out) are **not** repeated —
HSK-01 excepted, since §0 is its promotion. Neither are findings already catalogued
elsewhere — `Ord Credential` (CBOR-05/06, SCR-32), `Ord Voter` and the redeemer-index order
(SCR-59, SCR-5x), `Ord Reward`'s pre-Allegra minimum (RWD-01), `MemoBytes` byte-equality
(CBOR-23, ADR-32), `shortLex` (SCR-*), `representationSize` (FEE-*), `reorderActions`
(GOV-*), `mkPtrNormalized` (CBOR-*). Where an entry below touches one of those, it states
the *additional* Haskell-level fact that the existing entry does not.

All paths are absolute. Line numbers refer to the commits above.

---

### HSK-01: Every hash ordering is UNSIGNED bytewise, because `Hash` packs big-endian `Word64`s — Java's `byte` is signed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the reach audit confirmed every claimed
  consumer down to the leaf comparator, but the consequence over-stated the `TxId` link: a
  *received* transaction's id is hashed over `originalBytes`, so a wrong comparator changes the
  id only of transactions the node *constructs*. The consequences that bite on the validation
  path are the redeemer indices, the overlay-schedule genesis key and the Plutus `txInfo`
  ordering. Corrected to agree with `../JAVA-TRAPS.md` §0. The overlay-schedule consumer, cited
  with no `file:line`, now has one and a vector.
- **Deviation**: MUST-INHERIT — the unsigned order fixes the serialisation order of every hash-keyed set and map and the redeemer indices, so it changes which script sees which redeemer, the Shelley overlay schedule's genesis key, and the ordering a Plutus script observes in its context. It changes the transaction id only for transactions Bean *constructs*: for a received transaction `txIdTxBody = TxId . hashAnnotated` hashes `originalBytes`, so the id survives any ordering mistake. Same correction as entry 0 of `JAVA-TRAPS.md`.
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
  Overlay-schedule site:
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:321-332`
  ```haskell
  classifyOverlaySlot firstSlotNo gkeys dval ascValue slot =
    if isActive
      then let genesisIdx = (position `div` ascInv) `mod` fromIntegral (length gkeys)
            in gkeys `getAtIndex` genesisIdx
      else NonActiveSlot
    where getAtIndex gs i = if i < length gs then ActiveSlot (Set.elemAt i gs) else NonActiveSlot
  ```
  with `gkeys = Map.keysSet genDelegs :: Set (KeyHash GenesisRole)` at `:256`, reached from
  `:263` via `lookupInOverlaySchedule`.
- **Consequence if wrong**: every `Set`/`Map` field re-encodes in a different order. For a
  transaction the node *constructs* (forging, mempool assembly, era translation) that is a
  different TxBody hash → a different `TxId` → a different block body hash. For a *received*
  transaction it is not: `txIdTxBody = TxId . hashAnnotated` (`Core.hs:667`) hashes
  `originalBytes` (`Hashes.hs:348-352`), the bytes as they arrived (`../JAVA-TRAPS.md` §6).
  Independently, and on the validation path: redeemer indices shift → `MissingRedeemers` /
  `ExtraRedeemers`, or the wrong redeemer is handed to the right script and phase-2 validity
  flips; the overlay-schedule genesis key changes, so valid OBFT blocks are rejected; and the
  Plutus `txInfo` input/withdrawal lists are handed to scripts in a different order.
- **Test vector**: two `TxIn`s whose 32-byte `TxId`s differ in the first byte —
  `A = 0x7f00…00`, `B = 0x8000…00`, both with `TxIx 0`. Haskell: `A < B`, so
  `getSpendingScriptsNeeded` assigns `Spending 0` to `A` and `Spending 1` to `B`, and the
  encoded input set is `[A, B]`. A signed Java comparison gives `B < A` and swaps both.
  Second vector, for the `long` fast path: `A = 0x7fffffffffffffff…`,
  `B = 0x8000000000000000…` — the first `long` is `+9223372036854775807` vs
  `-9223372036854775808` under signed comparison.
  Third vector, for the overlay schedule: two genesis keys `G_a = 0x7f00…`, `G_b = 0x8000…`
  and an active overlay slot whose `genesisIdx` is 0 — Haskell expects `G_a` to sign; a signed
  comparator expects `G_b`, so every overlay block in that slot is rejected with
  `WrongGenesisColdKeyOVERLAY`.
  Ground truth: `cabal repl cardano-ledger-core` then
  `compare (KeyHash (UnsafeHash "\127...")) (KeyHash (UnsafeHash "\128..."))` → `LT`.
- **Existing golden data**: NONE dedicated. Any golden `tx.cbor` under
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/*/impl/golden/` with more than one input
  exercises it incidentally, but not at the sign boundary.

---

### HSK-02: `Ord` on `UnitInterval` and friends is hand-written *because* `base`'s `Ord (Ratio Word64)` overflows — comparison must promote to `Integer`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the cited Ratify consumer does not use the
  instance (`Ratify.hs:130/175/235` promote to `Rational` first), and the original ordering-only
  test vector does not discriminate at the one surviving consumer, where only key *identity* is
  read. Replaced with a collision vector; the ratification half of the consequence is withdrawn.
- **Deviation**: MUST-INHERIT — the surviving consumer is `Map PParamsUpdate Word64` *equality* in PPUP, where a `Word64` cross-multiply collides two distinct proposals into one tally key and changes quorum; the ordering half reaches nothing observable (review-16).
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
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-224`
  (`Map (PParamsUpdate era) Word64`, whose key `Ord` reaches these fields). Note the
  *non*-site: Conway's ratification thresholds are **not** compared through this instance —
  `Ratify.hs:130`, `:175` and `:235` all read `acceptedRatio >= unboundRational r`, promoting
  the threshold to `Rational` first, so the comparison there is `Ord (Ratio Integer)` and
  cannot overflow. Grep over `libs/*/src` and `eras/*/impl/src` finds no `Map` or `Set` keyed
  on any interval type, and `Ppup.hs:218` is the only use of `Ord (PParamsUpdate era)` in the
  tree. The outermost comparator of that key is `Ord (StrictMaybe a)` — see HSK-27.
- **Consequence if wrong**: two genesis-key PPUP proposals that should tally as two different
  votes collide into one tally key (or vice versa), changing whether quorum is reached and
  which parameter set is enacted. Conway ratification is **not** affected: its thresholds
  promote to `Rational` before comparing.
- **Test vector**: `a = 1 % 3` and `b = 9223372036854775809 % 9223372036854775811`
  (`(2^63+1) / (2^63+3)`, coprime, in `[0,1]`, so both are decodable in-range
  `UnitInterval`s). Cross-products: `1 × (2^63+3) = 9223372036854775811` and
  `(2^63+1) × 3 = 27670116110564327427`. Their difference is exactly `2^64`, so a `long`
  cross-multiplication yields **identical** bit patterns and reports `EQ`, while the ledger
  reports `LT`. Put those two values in `ppuD` on two different genesis keys' PPUP proposals
  with `quorum = 2`: Haskell sees two distinct `Map (PParamsUpdate era) Word64` keys, each with
  tally 1, and enacts nothing; a `long` cross-multiplying implementation merges them into one
  key with tally 2 and **enacts a parameter update that never reached quorum**.
  An ordering-only vector — e.g. `a = 9223372036854775807 % 18446744073709551615` versus
  `b = 9223372036854775806 % 18446744073709551615`, which a wrapping multiply inverts — is
  *not* observable at this consumer, because `votedFuturePParams` reads only key identity, not
  key order (`Ppup.hs:225`, `[ppu] <- Just $ Map.keys consensus`). Ground truth:
  `cabal repl cardano-ledger-core` then
  `compare (unsafeBoundRational (1 % 3) :: UnitInterval) …`.
- **Existing golden data**: NONE. Existing `pparams.json` goldens under
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/*/impl/golden/` use small denominators.

---

### HSK-03: `Ord Reward` violates the `compare x y == EQ ⟺ x == y` law, so `Set Reward` silently drops rewards that differ only in amount
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the law violation, the inverted `Ord RewardType`
  and the size-1 test vector are all confirmed exact, but "which of the two survives depends on
  which side of the union it was on" left the actual site undetermined: at
  `PulsingReward.hs:182` the combining function is applied as `Set.union new old`, so the **new**
  reward wins. Stated below and split out as HSK-28.
- **Deviation**: MUST-INHERIT — the law-breaking `Ord` makes `Set Reward` drop rewards, which at pv ≤ 2 changes the amounts paid and hence the ledger state.
- **Leak kind**: DERIVED-ORD
- **Applies to**: Shelley onward; the `Set Reward` values inside `RewardUpdate.rs` and
  `RewardEvent`, at every protocol version
- **Behaviour**: `Reward` derives `Eq` **structurally** over all three fields
  (`rewardType`, `rewardPool`, `rewardAmount`) but its `Ord` is hand-written and ignores
  `rewardAmount` entirely. So for two rewards with the same type and pool but different
  amounts, `compare` says `EQ` while `==` says `False`. `Data.Set` is a `compare`-only
  structure, so `Set.insert`, `Set.member`, `Set.union` and `Set.fromList` treat those two
  values as the same element. `Set.union` is left-biased, so which of the two survives depends
  on which side of the union it was on; `Set.insert` replaces. At the site that builds these
  sets the answer is determined: `Map.insertWith Set.union account (packageLeaderReward poolRI)
  acc` (`PulsingReward.hs:182`) applies the combining function as `f new old`, i.e.
  `Set.union new old`, so the **new** reward is the one that survives (HSK-28).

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
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — which order compares `ExUnits` decides `ExUnitsTooBigUTxO`, and lexicographic accepts what pointwise rejects.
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

  Cross-reference: `06-utxo-witness-rules.md` UTX-23, `19-rule-boundaries.md` (the ExUnits
  limit checks) and `05-plutus-ledger-integration.md` already state that
  `pointWiseExUnits (<=)` is componentwise. What is new here is the *existence and shape of
  `OrdExUnits`* and why it exists — to make `deriving instance Ord (BabbagePParams …)`
  typecheck.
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
- **Verified**: CORRECTED by review 2026-09-07 — the skipped field, the derived
  `Ord (PParamsUpdate era)` chain and the `Map.insertWith (+) vote 1` tally are all confirmed
  exact, but the chain was described without its outermost link: every `PParamsUpdate` field is
  a `StrictMaybe`, so `Ord (StrictMaybe a)` is the comparator the tally key reaches first.
  Named below and split out as HSK-27.
- **Deviation**: MUST-INHERIT — the skipped field is what makes two cost-model proposals equal, and that equality decides PPUP quorum.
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

  The *outermost* link of that chain is `Ord (StrictMaybe a)`, because every `PParamsUpdate`
  field is a `StrictMaybe` and `SNothing < SJust x` for every `x`
  (`cardano-base/cardano-strict-containers/src/Data/Maybe/Strict.hs:35-48`). A comparator that
  is inconsistent with structural equality at that outermost level — one that ignores absent
  fields, or that substitutes a default for them — merges proposals the ledger keeps apart.
  See HSK-27.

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
- **Verified**: CORRECTED by review 2026-09-07 — no textual correction is on record for this id.
  The review's reach audit confirms both declarations exact (`DRep.hs:67-72`,
  `Credential.hs:98-101`), the `reDRepDistr` consumer and the test vector; its verdict table
  lists the finding as CORRECTED but defers to a "cluster note" that was never written. Nothing
  in the finding was shown to be wrong; treat it as verified as it stands.
- **Deviation**: CLIENT-CONTRACT — the ratification totals are sums, so no verdict reads this order; it fixes the `GetDRepStakeDistr` reply and the serialised distribution, which a client compares byte-for-byte.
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
- **Verified**: CORRECTED by review 2026-09-07 — the left-bias, all three sites and the
  `mapKeys` note are confirmed exact, but "`Ppup.hs:58` … unlike almost every other rule" named
  only one of the two lazy-`Data.Map` importers: `Shelley/Rules/Pool.hs:68` is the other, and
  they are the only two of the 40 rule modules (the review's gap G6 is folded in here).
- **Deviation**: MUST-INHERIT — left-bias is how a new proposal, genesis delegate or cost model replaces the old one in the state that results.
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
  Note that `Ppup.hs:58` and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:68`
  import `qualified Data.Map as Map` — the **lazy** module. They are the only two of the 40 rule
  modules that do; the other 38 import `Data.Map.Strict as Map`. `union` has the same bias
  either way, but the stored values are thunks — the PPUP proposal maps and the POOL rule's
  `psRetiring` insertions alike (see HSK-16).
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

### HSK-08: REFUTED — Alonzo does NOT accept a transaction whose Plutus context fails to translate; both `AlonzoContextError` constructors are pre-empted by phase-1 checks. Duplicate of SCR-46
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-07
- **Deviation**: MAY-HARDEN — the review broke this chain: both `AlonzoContextError` constructors are pre-empted by phase-1 checks (`OutsideForecast`, `BadInputsUTxO`), so the no-op `mapM_` never decides a transaction's fate (review-16; duplicate of SCR-46).
- **Leak kind**: LAZINESS
- **Applies to**: recorded here as a disproved claim, so the unreachable branch is not
  reimplemented as a live accept path. The live statement of the mechanism is **SCR-46**
  (`05-plutus-ledger-integration.md:1716-1717`), which the 2026-09-03 review already re-graded
  to **COSMETIC** on exactly these unreachability grounds.
- **Behaviour**: **The disproved claim** was that, because `Foldable (Either e)` makes
  `mapM_ f (Left …)` a no-op, an Alonzo transaction whose whole collect-error list is
  `BadTranslation` reaches `UTXOS`, is filtered to nothing by `isNotBadTranslation`, runs zero
  Plutus scripts and is applied as phase-2 valid — and that this "re-grades UTX-30 from INTEROP
  to a verdict change". Both halves are false.

  The *mechanism* is real and is not in dispute. `plutusScriptsWithContextStAnnTx` returns
  `Either (NonEmpty (CollectError era)) [PlutusWithContext]` (`Alonzo/Tx.hs:563`); the filter
  and the `mapM_` are verbatim at `Alonzo/Rules/Utxos.hs:175-187` (this finding originally cited
  `:174-186`, one line early); `Foldable (Either e)` does treat `Left _` as an empty container.

  What does not exist is a transaction that reaches `UTXOS` with an all-`BadTranslation`
  collect-error list and otherwise passes. `ContextError AlonzoEra` has exactly two
  constructors and no third (`Alonzo/Plutus/TxInfo.hs:244-247`), and each is pre-empted inside
  the same `UTXO` rule:
  - `TranslationLogicMissingInput txIn` requires an input outside the UTxO, which
    `validateBadInputsUTxO` rejects with `BadInputsUTxO`.
  - `TimeTranslationPastHorizon` requires the validity interval's upper bound to fail
    `epochInfoSlotToUTCTime` — which is exactly what `validateOutsideForecast` tests, run
    unconditionally at `Alonzo/Rules/Utxo.hs:539`. The two use the **same** `EpochInfo`:
    `ltiEpochInfo` is populated with `unsafeLinearExtendEpochInfo slot ei`
    (`Alonzo/Rules/Ledgers.hs:129`, `Alonzo.hs:88`) and `slotToPOSIXTime` is a thin wrapper on
    the same primitive (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/TxInfo.hs:169-171`).
    Any transaction whose upper bound fails to translate has an `SJust` upper bound and
    non-empty redeemers, so `OutsideForecast` fires and the transaction is rejected.

  The `Foldable (Either e)` language fact survives as a **porting note only**: `mapM_` over a
  `Left` is a no-op, so a Java port that writes `result.getOrThrow()` in that position throws
  where the Haskell does nothing. Nothing observable turns on it in Alonzo.
- **Naive-implementation trap**: n/a — the branch is unreachable. For the porting note, see
  SCR-46.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:390-397`
  ```haskell
  validateOutsideForecast ei slotNo sysSt tx =
    case tx ^. bodyTxL . vldtTxBodyL of
      ValidityInterval _ (SJust ifj)
        | not . null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL ->
            let ei' = unsafeLinearExtendEpochInfo slotNo ei
             in failureUnless (isRight (epochInfoSlotToUTCTime ei' sysSt ifj)) $ OutsideForecast ifj
      _ -> pure ()
  ```
  run at `:539`; the mechanism at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:175-187`;
  the two-constructor `ContextError` at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:244-247`;
  Babbage's contrasting `?!:` at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143`.
- **Consequence if wrong**: none — there is no divergence to reproduce. The claimed
  historical-replay divergence over "mainnet epochs 290–364" cannot occur, and UTX-30's INTEROP
  grading stands.
- **Test vector**: the original vector — an Alonzo transaction with `IsValid True`, one Plutus
  V1 spending script and a validity interval whose upper bound is beyond the forecast horizon —
  is **rejected** by the reference node with `OutsideForecast`. It never reaches `UTXOS`, so it
  demonstrates nothing about the `mapM_`. No constructible vector exhibits the claimed
  acceptance.
- **Existing golden data**: n/a — see SCR-46.

---

### HSK-09: The STS interpreter never short-circuits — a failing rule still produces state, and that state is threaded into the next rule's environment
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the state threading holds hop for hop, but the
  accept/reject claim breaks at the last one: `applySTSOptsEither` (`Extended.hs:604, 608`) and
  `applyBlockEither` (`Shelley/API/Validation.hs:157-158`) both discard the state whenever the
  failure list is non-empty, so the half-applied state never escapes the transition and the
  verdict is fixed. Only the failure *list* is observable — severity re-graded
  CONSENSUS-CRITICAL → INTEROP. The Conway `RegDRepTxCert` vector is dropped as vacuous.
- **Deviation**: CLIENT-CONTRACT — `applySTSOptsEither` discards the state whenever the failure list is non-empty (review-16), so the verdict is fixed and what remains is the `ApplyTxError` a client reads over node-to-client.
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
  Haskell produces several, and it never constructs the intermediate mutated state, so the
  *set* of downstream failures differs — including, through the CERTS→GOV environment path,
  which `GOV` failures appear. The transaction- or block-level accept/reject verdict does
  **not** change: `applySTSOptsEither`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/small-steps/src/Control/State/Transition/Extended.hs:604, 608`)
  and `applyBlockEither`
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:157-158`)
  both discard the resulting state whenever the failure list is non-empty, so the half-applied
  state never escapes the transition and a non-empty failure list is a rejection either way.
  The observable difference is the failure list only.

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
  every mempool client), and — via CERTS→GOV — which `GOV` failures appear differs, because
  `GOV` validates votes against a `CertState` a failed `CERTS` half-applied. The verdict does
  not differ: the state is discarded on any failure, so a non-empty failure list is a rejection
  either way.
- **Test vector**: a Shelley `RetirePool` for an unregistered pool with an out-of-range epoch
  → Haskell yields **both** `StakePoolNotRegisteredOnKeyPOOL` and
  `StakePoolRetirementWrongEpochPOOL`; a short-circuiting implementation yields only the first.
  Both reject the transaction; the lists differ.
  (The Conway `RegDRepTxCert`-plus-vote vector this finding originally carried is **vacuous**
  and has been removed: if the registration fails because the DRep is *already* registered,
  the DRep is present in the unmodified state too, so `GOV` accepting the vote demonstrates
  nothing about half-applied state.)
- **Existing golden data**: NONE dedicated; `whenFailureFree` is covered by
  `06-utxo-witness-rules.md` but the state-threading is not.

---

### HSK-10: Predicate failures come out reverse-chronologically inside a rule and chronologically across a `trans` boundary
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the prepending mechanism holds, but three
  things did not: `c₁`'s failures land in the *middle* of the CERTS-local list, not at the tail;
  the cited Shelley vector does have a sub-rule between its two predicates
  (`trans @(EraRule "PPUP")`, `Shelley/Rules/Utxo.hs:396-398`); and the `Validation`-applicative
  sentence is not the mechanism for that vector. Certs citation `:246-251` → `:251-255`.
- **Deviation**: CLIENT-CONTRACT — every ordering rejects the same transaction; what differs is the order of the failures inside the `ApplyTxError` a client sees in `MsgRejectTx`.
- **Leak kind**: LAZINESS
- **Applies to**: all eras, every `ApplyTxError` and every `BlockTransitionError`
- **Behaviour**: the interpreter accumulates failures by **prepending** to a list, in two
  different shapes. A rule's own predicates prepend `reverse (NE.toList errs)` — so within
  one rule body, failures come out in reverse order of evaluation. A sub-rule's failures are
  prepended one at a time by `traverse_ (\a -> modify (first (a :)))`, which is equivalent to
  prepending the reversal — so crossing a `trans` boundary reverses them *again*, back to
  chronological. Alternative `transitionRules` are concatenated in declaration order.

  On top of that, `CERTS` is right-recursive: it recurses on the sequence prefix and then
  applies `CERT` to the **last** certificate. So for certificates `[c₁ … cₙ]` the CERTS-local
  list obeys `Aₙ = reverse(F_cₙ) ++ reverse(Aₙ₋₁)`, giving `A₂=[f₂,f₁]`, `A₃=[f₃,f₁,f₂]`,
  `A₄=[f₄,f₂,f₁,f₃]`, `A₅=[f₅,f₃,f₁,f₂,f₄]`: `cₙ`'s failures are at the head and `c₁`'s land
  in the *middle*, not at the tail. Each enclosing `trans` boundary reverses the whole list
  again, so the wire order depends on the nesting depth to the top rule — Conway's is
  MEMPOOL → LEDGER → CERTS (`Cardano/Ledger/Conway.hs:57`, `Conway/Rules/Mempool.hs:96-144`),
  two further reversals, which restores `Aₙ`.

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
  Right-recursion: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:251-255`
  ```haskell
  gamma :|> txCert -> do
    certState' <- trans @(CERTS era) $ TRC (env, certState, gamma)
    trans @(EraRule "CERT" era) $ TRC (CertEnv …, certState', txCert)
  ```
  Where several failures come out of a **single** `runTest`, the `Validation` applicative
  accumulates them left-to-right and `:708` then reverses them — see
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:202-212`.
  That is not the mechanism for the Shelley vector below, whose two failures come from two
  separate `runTest` calls (`Shelley/Rules/Utxo.hs:394` and `:401`), each a singleton, so the
  order there comes from repeated prepending rather than from the reversal.
  Wire type: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:326-328`.
- **Consequence if wrong**: the CBOR bytes of a `MsgRejectTx` differ from the reference
  node's. No consensus effect, but every conformance test that compares failure lists, and
  every client that displays "the first error", disagrees.
- **Test vector**: a Shelley transaction whose UTXO rule fails two predicates in a body,
  e.g. `ValueNotConservedUTxO` (evaluated first) and `OutputTooSmallUTxO` (evaluated second),
  with a `trans @(EraRule "PPUP")` sub-rule between them
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:396-398`)
  that raises no failure of its own, and two `trans` hops (UTXO → UTXOW → LEDGER) to the wire.
  Haskell yields `[OutputTooSmallUTxO, ValueNotConservedUTxO]`.
  A Conway transaction with three invalid certificates `[c₁, c₂, c₃]` yields the CERTS-local
  list `[f₃, f₁, f₂]` — `c₃` first and `c₁` in the *middle*.
- **Existing golden data**: `04-conway-governance.md:2565-2581` pins the *relative* order of
  two governance checks; nothing pins the list-construction parity.

---

### HSK-11: `TxInfoResult` builds every Plutus language's script context eagerly-looking but lazily — forcing them all rejects valid Conway governance transactions
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — the accept verdict is fixed (a translation failure for a language no script uses must not reject the transaction); whether Bean gets there by laziness or by building only the contexts its scripts need is free.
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

### HSK-12: Folded into FEE-38 / UTX-16 / RUL-03
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-07 — merged into FEE-38 / UTX-16 / RUL-03; nothing in it was wrong
- **Deviation**: n/a — folded into `FEE-38` / `UTX-16` / `RUL-03`, which carry the MUST-INHERIT grade and the vectors.
- **Leak kind**: DISPATCH
- **Applies to**: n/a — see FEE-38 (`02-fees-value-arithmetic.md:825`), UTX-16
  (`06-utxo-witness-rules.md:607-658`) and RUL-03 (`19-rule-boundaries.md:112`)
- **Behaviour**: this finding duplicated all three. They already state
  `txNonDistinctRefScriptsSize`'s "count once per input that carries it, over the deduplicated
  `referenceInputs ∪ inputs` set" semantics with the same code block, UTX-16 carries the golden
  data this finding said did not exist
  (`eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Imp/UtxoSpec.hs:143-192`, three cases),
  and FEE-35 owns the tiered formula. Two details from this finding now live there: the
  dispatch is **two-level** — `getMinFeeTxUtxo` hands the measured size to `getMinFeeTx`, itself
  an `EraTx` method (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:216`) whose pre-Conway
  instances also discard the size argument, so the reference-script term is disabled twice over
  — and Conway reaches Babbage's `feesOK` line (`Babbage/Rules/Utxo.hs:201`) by *calling*
  `Babbage.babbageUtxoValidation` (`Conway/Rules/Utxo.hs:253`), not by aliasing the rule:
  `EraRule "UTXO" ConwayEra = UTXO ConwayEra` (`Conway/Era.hs:216`) with
  `transitionRules = [conwayUtxoTransition]` (`Conway/Rules/Utxo.hs:297`).
- **Naive-implementation trap**: see FEE-38 / UTX-16 / RUL-03.
- **Evidence**: see FEE-38 / UTX-16 / RUL-03.
- **Consequence if wrong**: n/a — see FEE-38 / UTX-16 / RUL-03.
- **Test vector**: see FEE-38 / UTX-16 / RUL-03.
- **Existing golden data**: see UTX-16.

---

### HSK-13: `getWitsVKeyNeeded` — Conway pattern-matches the `CertState` away; the state-derived PPU genesis-delegate term is dropped (vacuously) and `voterWitnesses` is added
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the `CertState` term is **protocol-parameter
  update** witnesses, not MIR or genesis-delegation: `witsVKeyNeededGenDelegs`
  (`Shelley/UTxO.hs:188-201`) reads only `updateTxBodyL`. `GenesisDelegCert` witnesses come from
  the certificate (which Conway computes too) and MIR certificates need no vkey witness there
  at all, so the old mirror vector tested the wrong thing and the old title's "genesis-delegate
  witnesses vanish" is vacuous (Conway has no `updateTxBodyL`). Title, behaviour and mirror
  vector replaced; the Conway and Dijkstra call sites added.
- **Deviation**: MUST-INHERIT — the witness set Conway actually requires decides `MissingVKeyWitnessesUTXOW` in both directions.
- **Leak kind**: DISPATCH
- **Applies to**: Shelley through Dijkstra; the divergence is at the Babbage/Conway boundary
- **Behaviour**: `EraUTxO`'s `getWitsVKeyNeeded :: CertState era -> UTxO era -> TxBody l era ->
  Set (KeyHash Witness)` has three distinct implementations behind one call site in
  `validateNeededWitnesses`:
  - Shelley/Allegra/Mary → `getShelleyWitsVKeyNeeded`, which reads `dsGenDelegs` out of the
    `CertState` and, **for a protocol-parameter update proposal only**, requires the genesis
    *delegate* key hash of every genesis key appearing in the proposal's `ProposedPPUpdates`
    map (`witsVKeyNeededGenDelegs`,
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:188-201`):
    ```haskell
    witsVKeyNeededGenDelegs txBody (GenDelegs genDelegs) =
      asWitness `Set.map` proposedUpdatesWitnesses (txBody ^. updateTxBodyL)
      where
        proposedUpdatesWitnesses = \case
          SNothing -> Set.empty
          SJust (Update (ProposedPPUpdates pup) _) ->
            Set.fromList $ map (asWitness . genDelegKeyHash) $ Map.elems $ Map.intersection genDelegs pup
    ```
    Genesis-delegation certificates carry their own witness through `getVKeyWitnessTxCert`
    inside `getShelleyWitsVKeyNeededNoGov` (`Shelley/TxCert.hs:597`), which Conway also runs,
    and MIR certificates need no vkey witness there at all (`:598`,
    `ShelleyTxCertMir {} -> Nothing`) — their genesis quorum is the separate
    `validateMIRInsufficientGenesisSigs` (`Shelley/Rules/Utxow.hs:460-482`, called at `:335`);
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
  Conway (which routes through that same Babbage `:384`, because
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:209`
  is `transitionRules = [Babbage.babbageUtxowTransition @era]`),
  Dijkstra `.../Dijkstra/Rules/Utxow.hs:293` and
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxow.hs:249`.
- **Consequence if wrong**: either spurious `MissingVKeyWitnessesUTXOW` (rejecting valid
  transactions) or a missing witness requirement (accepting a transaction whose vote nobody
  signed).
- **Test vector**: a Conway transaction containing one `DRepVoter (KeyHashObj kh)` vote and
  no certificates. `getWitsVKeyNeeded` must contain `asWitness kh`. The same transaction
  shape in Babbage has no votes, so an implementation that never adds voter witnesses passes
  every pre-Conway test and fails the first Conway vote.
  Mirror vector: a Shelley transaction carrying `Update (ProposedPPUpdates {gk ↦ ppu}) e`
  where the state's `dsGenDelegs` maps `gk ↦ GenDelegPair d vrf`. The needed set must contain
  `asWitness d` — read from the *state*, not from the transaction. (`GenesisDelegCert` is the
  wrong mirror: its witness comes from the certificate, which Conway computes too.)
- **Existing golden data**: NONE for the dispatch.

---

### HSK-14: `EraRule` aliasing means Mary executes Allegra's UTXO body with Mary's `Val` instance — the same source lines, different arithmetic
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the headline observable is refuted:
  `validateValueNotConservedUTxO` is parametric in `era` (`Shelley/Rules/Utxo.hs:513-527`), so
  at `era ~ MaryEra` the dictionary supplies `getConsumedMaryValue`/`getProducedMaryValue` and
  the `==` is a pointwise `MaryValue` comparison. **The value-conservation check is genuinely
  era-parameterised**; there is no Haskell input that produces unchecked minting in Mary, and
  that half is a porting-design warning about Java `extends`, not a language-semantics leak.
  What *is* observable is Mary's `PredicateFailure` type being `AllegraUtxoPredFailure MaryEra`.
  Also: Conway's `UTXO` is **not** aliased — its `UTXOW` **body** is.
- **Deviation**: MUST-INHERIT (was CLIENT-CONTRACT; re-graded 2026-09-07 because the label covered only half the finding) — the review broke the "unchecked minting" chain (value conservation is genuinely era-parameterised), leaving Mary reporting Allegra's predicate-failure constructors: wire-visible over the mempool and local-state-query protocols, same verdict, and CLIENT-CONTRACT on its own. But this finding still carries the Conway `conwayProducedValue` treasury-donation trap, which the review did not touch and which *does* flip accept/reject — that half is MUST-INHERIT, so the finding as a whole is.
- **Leak kind**: DISPATCH
- **Applies to**: Mary (UTXO, UTXOW), Babbage (BBODY), Conway (LEDGERS, UTXOW), Dijkstra (nine
  rules)
- **Behaviour**: `type instance EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra`. Mary has no
  UTXO rule of its own: it runs Allegra's transition body, parameterised by `MaryEra`. The
  value-conservation predicate inside that body is
  `getConsumedValue pp lookupKeyDeposit … == getProducedValue pp isStakePool txBody`, and
  those are `EraUTxO` methods. Allegra instantiates them with `getConsumedCoin` /
  `shelleyProducedValue` — plain `Coin`. Mary instantiates them with the multi-asset
  versions. So one source line means "compare two `Coin`s" in Allegra and "compare two
  `MaryValue`s pointwise" in Mary. The dispatch is real, and in Haskell it is also *correct*:
  `validateValueNotConservedUTxO` is parametric in `era`
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:513-527`),
  so Mary's dictionary supplies the multi-asset comparison and nothing goes unchecked.

  The observable consequence of the aliasing is elsewhere, and it is a *reporting* one: because
  Mary's UTXO rule **is** Allegra's, Mary's `PredicateFailure` type is
  `AllegraUtxoPredFailure MaryEra`
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:74`,
  encoder `:352`, decoder `:372`). Mary's ledger errors therefore serialise with **Allegra's**
  constructor tags — Mary reports `OutsideValidityIntervalUTxO` and never Shelley's
  `ExpiredUTxO`. That is wire-visible over the mempool and local-state-query protocols.

  The pattern recurs: Babbage reuses Alonzo's `BBODY`; Conway reuses Babbage's `LEDGERS` by
  aliasing (`Conway/Era.hs:244`) and Babbage's **UTXOW body** by delegation — `Conway/Era.hs:208`
  declares its own `UTXOW ConwayEra` but `Conway/Rules/Utxow.hs:209` is
  `transitionRules = [Babbage.babbageUtxowTransition @era]`. Conway's `UTXO` is neither: it has
  its own rule type and body (`Conway/Era.hs:216`; `Conway/Rules/Utxo.hs:250, 297`) that *calls*
  `Babbage.babbageUtxoValidation` and `Babbage.updateUTxOState` (`:253`, `:256`). Conway also
  overrides `getProducedValue` with `conwayProducedValue`, which
  adds `treasuryDonationTxBodyL` to the produced side; Dijkstra reuses Conway's NEWEPOCH,
  ENACT, UTXOS, TICKF, RATIFY, CERTS, DELEG and HARDFORK, and Babbage's LEDGERS. Conway
  additionally maps `EraRule "PPUP"`, `"UPEC"`, `"NEWPP"`, `"MIR"` and `"DELEGS"` to
  `VoidEraRule` — rules that exist in the type index and have no inhabitants.
- **Naive-implementation trap**: modelling era rules as a Java class hierarchy where
  `MaryUtxoRule extends AllegraUtxoRule` and inheriting the conservation check. The inherited
  method closes over `Coin` arithmetic at compile time; there is no late binding of the
  *value type*. Every multi-asset transaction would then conserve only its ADA component and
  the token quantities would be unchecked — minting unbounded. Note the standing of this trap:
  it is a **porting-design warning about Java `extends`**, not a divergence the Haskell can
  exhibit. The reference implementation gets this right, because the check is
  era-parameterised. The trap that *is* a reproduction obligation is the failure-constructor
  one above: a Java port that gives Mary its own `UtxoPredicateFailure` enum emits tags Mary
  never emits.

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
- **Consequence if wrong**: Mary's ledger errors carry the wrong constructor tags on the wire,
  so `MsgRejectTx` and every local-state-query reply from a Mary-era transaction differ from
  the reference node's. In a Java port built by inheritance rather than composition, the same
  aliasing invites unchecked minting in Mary and rejects every Conway treasury donation — the
  first of those is a port defect with no Haskell counterpart, the second is real.
- **Test vector**: a Mary transaction whose validity interval has already expired. Haskell
  reports `OutsideValidityIntervalUTxO` — **Allegra's** constructor — and never Shelley's
  `ExpiredUTxO`; assert the CBOR tag, not just the rejection.
  Port-defect vector (no Haskell divergence, but it discriminates a Java `extends` port): a
  Mary transaction whose ADA in and out balance exactly but which mints 1000 units of a policy
  it does hold a witnessed script for, with the minted tokens sent to an output.
  Haskell: `ValueNotConservedUTxO` from the multi-asset comparison. A Coin-only inherited
  check: accepted.
  Conway: a transaction with `treasuryDonation = Coin 1_000_000` and inputs exceeding outputs
  plus fee by exactly that amount — Haskell balances, Babbage's formula reports
  `ValueNotConservedUTxO`.
- **Existing golden data**: NONE for the aliasing.

---

### HSK-15: `ExUnits` fields are `Natural` — unbounded — so the per-transaction and per-block totals cannot overflow; a Java `long` wraps
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — unbounded `Natural` totals decide the per-transaction and per-block `ExUnits` limits, and a wrapping `long` accepts what the network rejects.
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
- **Verified**: CORRECTED by review 2026-09-07 — three items. It was `coinTxOutL`'s *setter* and
  `compactCoinTxOutL`'s *getter* that go through `toCompactPartial`, not both setters. The
  zero-`sigma` division is **unreachable** on the ledger's reward path (both call sites are
  dominated by `f <= cost`, which `mkApparentPerformance`'s first guard forces when
  `sigma == 0`, and a zero-stake pool cannot appear in `BlocksMade`). And
  `Map.map Set.deleteFindMin` does **not** throw eagerly — `Set.deleteFindMin ∅` returns a
  lawful pair whose first component is `error`, so the throw is one line later, and the input
  sets are never empty anyway. `unsafePerformIO`'s absence is independently confirmed.
- **Deviation**: MECHANISM-FREE — the review broke the reachable halves (both divisions are dominated by `f <= cost`; `deleteFindMin`'s input is never empty), leaving only when an unrepresentable value throws, and Bean may reject it eagerly.
- **Leak kind**: LAZINESS
- **Applies to**: all eras
- **Behaviour**: several `Lens'`/`SimpleGetter` definitions in the ledger's public API contain
  `error` in their bodies. Because a lens *setter* builds a value rather than forcing one, the
  exception surfaces when the resulting structure is next forced — which may be in a different
  rule, a different module, or never.
  - `coinTxOutL`'s **setter** goes through `toCompactPartial` (`Core.hs:428`), and
    `compactCoinTxOutL`'s **getter** does (`Core.hs:437`, on the non-compact `Left` branch).
    `toCompactPartial` is
    `fromMaybe (error $ "Illegal value in TxOut: " <> show v) . toCompact`. Setting a
    `Coin` that exceeds `maxBound :: Word64` on a `TxOut` succeeds; forcing that `TxOut`
    throws.
  - `wireSizeTxF` contains `error $ "Impossible: Size of the transaction is too big: " ++ show n`.
  - `lookupTxInfoResultImpossible` is an `error` reached by a fall-through in
    `lookupTxInfoResult`.
  - Reward arithmetic: `calcStakePoolOperatorReward` (`Shelley/Rewards.hs:122-125`) and
    `calcStakePoolMemberReward` (`:152-155`) divide by `sigma` with no `sigma /= 0` guard —
    only `f <= cost`. In the ledger's own reward path this is *not* reachable:
    `mkApparentPerformance` (`:92-97`) returns `0` on its **first** guard when `sigma == 0`, so
    `poolR` is `Coin 0`, so `f <= cost` fires and the division is dead; and a zero-stake pool
    cannot appear in `BlocksMade`. The `f <= cost` guard is what makes these functions total —
    a Java port that reorders or drops it divides by zero where Haskell does not. (The one
    unguarded caller is `PoolRank.hs:430`, `calcNonMyopicMemberReward`, which is query code.)
  - `Map.map Set.deleteFindMin rewards` (`Shelley/Rewards.hs:180`) is `Data.Map.Strict.map`,
    but `Set.deleteFindMin ∅` returns a lawful pair with `error` in its *first component*, so
    `:180` forces only the pair constructor. The throw happens at `:181`,
    `Map.map (Set.singleton . fst) mp`, because `Data.Set`'s element field is strict. Both are
    unreachable on the ledger path: the input reward map is built only from non-empty sets
    (`LedgerState/IncrementalStake.hs:169`).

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
- **Test vector**: build a Mary `TxOut` with `coinTxOutL .~ Coin (2^64)`, on the
  already-compact (`Right`) branch of the setter — that is the branch that reaches
  `toCompactPartial` (`Core.hs:427-428`). Haskell: the assignment succeeds and returns a
  `TxOut`; `seq` on it (or `Map.insert` into a `Data.Map.Strict` UTxO) throws
  `Illegal value in TxOut: Coin 18446744073709551616`.
  A Java setter that validates eagerly throws at the assignment; a Java setter that stores a
  `BigInteger` never throws.
- **Existing golden data**: NONE.

---

### HSK-17: `merge` in the Plutus script collector reverses both the script list and the error list
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: CLIENT-CONTRACT — any `Fails` makes the whole result `Fails`, so the verdict is fixed and only the order of the errors inside the client-visible failure payload differs.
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
- **Verified**: CORRECTED by review 2026-09-07 — the iteration-order half is confirmed; the
  `MonadFail Maybe` half is refuted. `hasLegalProtVerUpdate` (`Shelley/PParams.hs:313-318`)
  returns `True` for every proposal whose `ppuProtocolVersion` is `SNothing`, so
  `F.find (not . hasLegalProtVerUpdate pp)` can never select one and the failable pattern
  cannot fail. The old test vector required constructing that function to be `False` for a
  `SNothing` proposal, which is impossible — it is a total function, not a parameter. Citation
  `Ppup.hs:169-174` → `:170-175`.
- **Deviation**: CLIENT-CONTRACT — the `MonadFail Maybe` half is unreachable (`hasLegalProtVerUpdate` is total, review-16), leaving ascending-key iteration to pick which `ProtVer` a client sees named in a failure that fires either way.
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
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:170-175`
  ```haskell
  let firstIllegalProtVerUpdate = do
        ppu <- F.find (not . hasLegalProtVerUpdate pp) pup
        -- SNothing is considered legal
        SJust newBadProtVer <- Just (ppu ^. ppuProtocolVersionL)
        Just newBadProtVer
  failOnJust firstIllegalProtVerUpdate PVCannotFollowPPUP
  ```
  The `do` block is in `Maybe`, so `SJust newBadProtVer <- Just (ppu ^. ppuProtocolVersionL)`
  is a failable pattern that would yield `Nothing` via `MonadFail Maybe`. That branch is
  **unreachable**: `hasLegalProtVerUpdate`
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:313-318`)
  returns `True` whenever `ppuProtocolVersion` is `SNothing`, so
  `F.find (not . hasLegalProtVerUpdate pp)` can never select such a proposal. The pattern is
  defensive; the only real leak here is the iteration order of `find`. The `MonadFail Maybe`
  idiom *is* load-bearing elsewhere — see HSK-29.
- **Consequence if wrong**: a different `PVCannotFollowPPUP` payload when two genesis keys
  propose two different illegal versions in one transaction. Reporting only; no validity
  difference.
- **Test vector**: two genesis keys `G₁ < G₂` (unsigned byte order) proposing in one
  transaction, both with `SJust` protocol versions that fail `pvCanFollow` against the current
  version — e.g. current `ProtVer 2 0`, `G₁` proposing `ProtVer 9 0` and `G₂` proposing
  `ProtVer 7 0`. Haskell raises `PVCannotFollowPPUP (ProtVer 9 0)` — `G₁`'s, because
  `Foldable (Map k)` visits ascending keys. A `LinkedHashMap` in wire order, or a `HashMap`,
  can report `ProtVer 7 0` instead.
- **Existing golden data**: NONE.

---

### HSK-19: the compact `MaryValue` layout assigns policy offsets in ASCENDING order and asset-name offsets in DESCENDING order
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the three orderings and the decoder's
  consecutive-offset length recovery are confirmed, but the counter-example arithmetic was
  wrong: under ascending assignment the empty name and `"\xff"` get the **same** offset (the
  empty name contributes length 0 to the running `scanl`), so `nubOrd` collapses them and the
  two assets *merge with their quantities summed* — a negative length arises only from the
  other naive error, skipping the `sortOn`. A second vector added for the `sortOn` half, which
  `Eq` cannot see. `to` starts at `:591`, not `:600`; `flattenMultiAsset` is `:935-940`.
- **Deviation**: MUST-INHERIT — the two offset orders are what make the compact form round-trip; a wrong one corrupts token names, and every balance and conservation check that reads such an entry diverges.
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
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:591-712`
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
  `flattenMultiAsset`: `.../Value.hs:935-940`.
- **Consequence if wrong**: a wrong *layout* alone is invisible to `Eq`, `Ord` and `EncCBOR`
  on `CompactValue`, which all route through `from` (`Mary/Value.hs:416-417, 475-479`). What
  breaks is `from . to`: a layout that violates the decoder's non-decreasing-offset assumption
  makes the round-trip lossy, so every balance and every `ValueNotConservedUTxO` check on a
  compacted entry diverges. Separately, `MemPack` packs the raw `rep` bytes verbatim
  (`Mary/Value.hs:440-470`), so a differently-but-self-consistently laid-out store is
  byte-incompatible with the reference node's on-disk UTxO even when its own round-trip is
  lossless.
- **Test vector**: `MaryValue (Coin 0)` with one policy `P` and two assets under it:
  `AssetName ""` (empty) with quantity 1 and `AssetName "\xff"` with quantity 2. Descending
  order is `["\xff", ""]`, so `"\xff"` gets the lower offset and `""` gets the offset
  pointing at the array end. The recovered length of `""` is `end - offset("") = 0`.
  Ascending assignment gives the empty name and `"\xff"` the **same** offset 52 — the empty
  name contributes length 0 to the running `scanl` (`offsets = scanl (+) 52 [0,1] = [52,52,53]`).
  Both prepared entries then carry offset 52, `nubOrd` collapses them to `ixs = [52]`, the only
  pair is `(52, 53)` (53 = `SBS.length rep`), and `assetLen 52 = 1`. Both entries decode as
  `AssetName "\xff"`, and `multiAssetFromList`'s `insertMultiAsset (+)`
  (`Mary/Value.hs:912-916`) merges them: `from (to v) = MaryValue (Coin 0) {P ↦ {"\xff" ↦ 3}}`
  — one asset where there were two, quantities silently summed. A *negative* length arises only
  from the other naive error: skipping the `sortOn`, which leaves the entry offsets non-monotone,
  so `b - a` underflows `Word16`.
  Second vector, for the `sortOn` half, which `Eq` cannot see:
  `{P1 ↦ {"A" ↦ 1}, P2 ↦ {"A" ↦ 2}}` with `P1 < P2` — two entries sharing one asset-name
  offset, so an unstable sort reorders regions A/B/C. Assert the raw `rep` **bytes** match, not
  the `MaryValue`.
  Ground truth: `to` then `from` in `cabal repl cardano-ledger-mary`, asserting
  `from (fromJust (to v)) == v`.
- **Existing golden data**: NONE for the layout. `02-fees-value-arithmetic.md` covers
  `representationSize` (the *size* of this layout, which is consensus-critical via
  `scaledMinDeposit`) but not the byte arrangement.

---

### HSK-20: `CompactForm Coin` derives its `Semigroup` from `Sum Word64` — wrapping addition, with a documented unchecked subtraction beside it
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the deriving, the codec asymmetry and the test
  vector's arithmetic are all confirmed exact, but the "reachable wherever a refund exceeds a
  deposit" consequence is refuted: `subtractCompactCoin` has exactly one consumer,
  `applyWithdrawals` (`State/Account.hs:291`), and it is not a deposit-refund path. Pre-Dijkstra
  eras never reach it, Dijkstra's ENTITIES rule pre-guards it, and the one unguarded site is a
  future era that maps the failure to `impossible`. Treat this as a type-shape obligation, not
  a currently reachable divergence. Line numbers: `via Sum Integer` at `:105`, the `Compactible`
  instance at `:147-154`, `subtractCompactCoin` at `:217-218`.
- **Deviation**: MECHANISM-FREE — every live call site is pre-guarded by `validateWithdrawals` and the one unguarded site is a future era mapped to `impossible` (review-16), so Bean may throw where the reference wraps.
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
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:105`
  (`deriving (Semigroup, Monoid, Group, Abelian) via Sum Integer` for `Coin`; `:104` is
  `deriving (Show) via Quiet Coin`), `:147-154` with `via Sum Word64` at `:151`
  ```haskell
  instance Compactible Coin where
    newtype CompactForm Coin = CompactCoin {unCompactCoin :: Word64}
      deriving stock (Show, Generic)
      deriving newtype (Eq, NoThunks, NFData, Prim, Ord, ToCBOR, ToJSON, FromJSON, HasZero, Storable)
      deriving (Semigroup, Monoid, Group, Abelian) via Sum Word64

    toCompact (Coin c) = CompactCoin <$> integerToWord64 c
  ```
  and `:202-218` (`subtractCompactCoin` itself is at `:217-218`)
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
  the wrap is unreachable for real balances. `subtractCompactCoin` has exactly one consumer,
  `applyWithdrawals`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:291`),
  and it is not a deposit-refund path at all. Pre-Dijkstra eras never reach it — they use
  `drainAccounts` (`Account.hs:278`), which sets the balance to `mempty` without subtracting.
  Dijkstra's ENTITIES rule reaches it but pre-guards at `Dijkstra/Rules/Entities.hs:288` with
  `withdrawalsThatExceedAccountBalance` (`Account.hs:228`), so `amount <= source` is established
  before the call. The one unguarded call site is Dijkstra's SUBENTITIES sub-transaction rule
  (`Dijkstra/Rules/SubEntities.hs:263`), which checks only account existence and balance
  intervals — and which maps `ExceededBalancesInWithdrawals _ -> impossible` (`:325`). Treat
  this finding as a *type-shape* obligation (two distinct arithmetics, one wrapping and one
  exact) rather than a currently reachable divergence.
- **Test vector**: `subtractCompactCoin (CompactCoin 5) (CompactCoin 3)` = `CompactCoin
  18446744073709551614`, not `-2` and not an exception — the argument order is
  `subtract amount source = source - amount`, so this is `3 - 5 :: Word64`.
  `sumCompactCoin [CompactCoin maxBound, CompactCoin 1]` = `CompactCoin 0`.
  `toCompact (Coin (-1))` = `Nothing`; `compactCoinOrError (Coin (-1))` throws
  `Invalid ADA value: Coin (-1)`.
  Codec: `serialize' v (Coin (-1))` succeeds and produces a negative CBOR integer;
  `decodeFull' v` of those bytes at type `Coin` fails.
- **Existing golden data**: `02-fees-value-arithmetic.md:608-624` already covers
  `subtractCompactCoin`'s wrap with its own vector, and `addCompactCoin` with it. What is new
  here — and unpinned by any vector — is the `via Sum Word64` deriving and the
  `EncCBOR`/`DecCBOR` asymmetry.

---

### HSK-21: `NonZero a` newtype-derives its encoder from the wrapped type but defines its decoder by hand — the invariant is enforced in only one direction
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — every citation is exact and the wire path is
  confirmed end to end (`Dijkstra/PParams.hs:689-701` registers tag 36 with
  `ppEraDecoder = Nothing`, so `Core/PParams.hs:283-297`'s `mkField Nothing` decodes at
  `NonZero Word32` via the hand-written `DecCBOR`). One claim was wrong: the downstream failure
  is not a division by zero. `tierRefScriptFee` takes the stride as a loop *decrement* and
  guards it explicitly with `error`. The Dijkstra CDDL also states the constraint, so the trap
  catches only implementations that do not follow it.
- **Deviation**: MUST-INHERIT — the hand-written decoder rejects `0` where the derived encoder would emit it, so a decoder without the check accepts a transaction the reference rejects.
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
  update that the reference node rejects. Note the downstream failure is *not* a division by
  zero: `tierRefScriptFee`
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:133-141`)
  takes the stride as a loop decrement, not a divisor, and guards it at `:134` with
  `| multiplier <= 0 || sizeIncrement <= 0 = error "Size increment and multiplier must be
  positive"` — so a zero stride that slipped past the decoder would crash the node via `error`,
  not produce a wrong fee. The Dijkstra CDDL does state the constraint
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:714`
  `? 36 : positive_word32`, `:778` `positive_word32 = 1 .. max_word32`), so this trap catches
  only implementations that do not follow the CDDL.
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
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: CLIENT-CONTRACT — the transaction is rejected either way; concatenating rather than merging fixes the length and order of the failure list in `MsgRejectTx`, which clients count.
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

### HSK-23: `Duration` newtype-derives `Num`/`Integral`/`Enum` and `SlotNo` derives `Num`/`Enum`/`Bounded` from `Word64` — arithmetic wraps, and the three helper operators each treat the boundary differently
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the title and body over-stated the deriving
  lists, verified directly in `cardano-base/cardano-slotting/src/Cardano/Slotting/Slot.hs`:
  `SlotNo` has `Num`/`Enum`/`Bounded` but **not** `Integral` or `Real`, and `EpochNo` has **no
  `Num` at all** (the only `Num EpochNo` in the three repos is a testlib orphan). All three
  test-vector results are correct as written; the reachability of each operator is now stated,
  and the `(*-)` MIR clamp promoted to the headline vector.
- **Deviation**: MUST-INHERIT — wrapping slot arithmetic and the two clamping operators put the epoch, KES-period, validity-interval and DRep-expiry comparisons on a definite side of their boundaries.
- **Leak kind**: NEWTYPE-DERIVING
- **Applies to**: all eras
- **Behaviour**: `Duration` is `newtype Duration = Duration Word64` with
  `deriving (Eq, Generic, Ord, NoThunks, Num, Integral, Real, Enum)` — every arithmetic
  operation is `Word64`'s and therefore wraps. `SlotNo`
  (`/Users/angerman/Projects/iohk/cardano-base/cardano-slotting/src/Cardano/Slotting/Slot.hs:36-40`)
  derives `(Enum, Bounded, Num, …)` — but **not** `Integral` or `Real`. `EpochNo` (`:116-120`)
  derives **no `Num` at all**; the only `Num EpochNo` is a test-only orphan at
  `cardano-slotting/testlib/Test/Cardano/Slotting/Numeric.hs:13`. Production epoch arithmetic
  therefore goes through explicit `Word64` helpers — `binOpEpochNo` (`Slot.hs:135-136`) and
  `addEpochInterval` (`:139-140`) — which still wrap, but are opt-in rather than inherited.
  Only `Duration` derives the full `Num, Integral, Real, Enum` set. The three slot/duration
  operators are *not* uniform in how they treat the boundary:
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
- **Test vector**: the headline vector is the one reachable boundary. `(*-)` is consumed at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:442`
  (`tooLate = firstSlot *- Duration sp`) and read at `:445`: on a short-epoch network the clamp
  makes `tooLate = SlotNo 0`, so `slot < tooLate` is always `False` and **every MIR certificate
  in that epoch is rejected**. A Java `long` subtraction that goes negative accepts them.
  The three arithmetic identities are correct as written but are not by themselves observable:
  `SlotNo 3 -* SlotNo 10` = `Duration 7` (not `-7`, not `2^64 - 7`);
  `SlotNo 3 *- Duration 10` = `SlotNo 0` (clamped);
  `SlotNo (maxBound) +* Duration 1` = `SlotNo 0` (wrapped).
  All three from the same pair of numbers, giving three different boundary behaviours.
  Reachability of each: `(-*)` has two use sites (`Overlay.hs:329`, `Slot.hs:127`), both with
  `slot >= firstSlotNo`, so the absolute-value branch is not reachable; `(+*)` has six, all
  adding a stability window to a current slot, so its wrap is not reachable on a real chain.
- **Existing golden data**: NONE.

---

### HSK-24: the redeemer index is `Word32` widened to a 64-bit `Int` — Java's signed `int` turns the range check inside out
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — every citation is exact, but the test vector
  under-stated the reference node's answer: an index that resolves to nothing is also absent
  from `scriptsNeeded`, so `hasExactSetOfRedeemers` raises `ExtraRedeemers` in UTXOW first, and
  because the STS does not short-circuit (HSK-09) `UTXO`→`UTXOS` still runs and adds
  `CollectErrors` in Babbage onward. The reference `ApplyTxError` carries **two** failures, not
  one.
- **Deviation**: MUST-INHERIT — the widened index must yield `RedeemerPointerPointsToNothing`, and that failure is what rejects the transaction; a signed `int` reaches a negative lookup instead.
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
  specific `ContextError` that the Alonzo path then filters where Babbage reports it
  (SCR-46; HSK-08 records why nothing observable turns on that difference). The correct Java
  shape is `long index` (or an `int` compared with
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
  `transTxRedeemers` returns
  `Left (RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 3000000000)))`. Note the
  reference node reports **two** failures for this transaction: the same index is absent from
  `scriptsNeeded`, so `hasExactSetOfRedeemers` raises `ExtraRedeemers` in UTXOW
  (`/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:356`,
  Babbage `.../Babbage/Rules/Utxow.hs:376`), and because the STS does not short-circuit
  (HSK-09) `UTXO`→`UTXOS` still runs and adds `CollectErrors [BadTranslation …]` in Babbage
  onward. A Java `int` implementation reaches `elemAt(-1294967296)` on the second of those,
  and crashes instead of producing the second failure.
  Boundary: index `2147483647` (`Integer.MAX_VALUE`) behaves identically in both; index
  `2147483648` is the first divergence.
- **Existing golden data**: NONE.

---

### HSK-25: `RequireMOf`'s threshold is a 64-bit `Int`, and narrowing it to a Java `int` can turn an unsatisfiable script into an unconditionally true one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the 64-bit threshold decides whether a native script is satisfiable, hence whether its UTxO can be spent without witnesses.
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

### HSK-26: `Foldable (StrictMaybe)` makes `forM_` over `SNothing` a silent no-op — two production rules skip a check outright when the optional field is absent
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review-16 gap analysis (G1)
- **Deviation**: MUST-INHERIT — whether the check runs at all decides `PoolMedataHashTooBig` and the Conway registration-deposit check, so it decides whether the certificate's transaction is accepted.
- **Leak kind**: LAZINESS
- **Applies to**: Shelley onward (POOL metadata hash, once `restrictPoolMetadataHash` is on);
  Conway onward (`ConwayRegCert` deposit)
- **Behaviour**: `StrictMaybe` derives `Foldable`, so `SNothing` is an **empty container**:
  `forM_ SNothing f` does nothing at all, exactly as `mapM_ f (Left …)` does nothing (HSK-08).
  Unlike HSK-08's case, both rule sites are reachable and in production:
  - `Shelley/Rules/Pool.hs:245-250`. When a pool registers with **no** metadata, the
    `PoolMedataHashTooBig` check is skipped entirely — the `forM_` body never runs, so there
    is nothing to compare a hash size against.
  - `Conway/Rules/Deleg.hs:236-237`. A `ConwayRegCert` with an `SNothing` deposit skips
    `checkDepositAgainstPParams` and takes the deposit from `PParams` instead.

  This is not laziness in the thunk sense — it is a `Foldable` instance that treats the absent
  case as zero elements rather than as a case to handle. The check is *conditional on presence*,
  and the condition is invisible at the call site because `forM_` reads as a loop.
- **Naive-implementation trap**: a Java `Optional` used the same way behaves identically, so
  `metadata.ifPresent(this::checkHashSize)` is correct. The trap is modelling these as a plain
  nullable field and writing `if (metadata.hashSize() > 32) fail(...)` — which either throws an
  NPE on the absent case, or (with a null-safe default) applies the check unconditionally and
  rejects a pool registration the network accepts. The same shape in Conway rejects a
  `ConwayRegCert` that omits its deposit.

  The correct shape is to make absence a first-class branch that does nothing, never a default
  value fed into the check.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-base/cardano-strict-containers/src/Data/Maybe/Strict.hs:35-48`
  ```haskell
  data StrictMaybe a
    = SNothing
    | SJust !a
    deriving
      ( Eq, Ord, Show, Generic, Functor, Foldable, Traversable, NoThunks, NFData )
  ```
  Site 1: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:245-250`
  ```haskell
  when (SoftForks.restrictPoolMetadataHash pv) $
    forM_ sppMetadata $ \pmd ->
      let s = sizeofByteArray $ pmHash pmd
       in s
            <= fromIntegral (hashSize ([] @HASH))
              ?! injectFailure (PoolMedataHashTooBig sppId s)
  ```
  Site 2: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:236-237`
  (`ConwayRegCert stakeCred sMayDeposit -> do` / `forM_ sMayDeposit checkDepositAgainstPParams`).
- **Consequence if wrong**: an unconditional check rejects every pool registration that carries
  no metadata and every `ConwayRegCert` that omits its deposit — both ordinary, common
  transactions — so the node cannot follow the chain. An NPE crashes it instead.
- **Test vector**: (1) a Shelley/Conway `RegPoolTxCert` whose `PoolParams` has
  `ppMetadata = SNothing`, at a protocol version where `restrictPoolMetadataHash` is on. The
  `POOL` rule must **succeed**; no `PoolMedataHashTooBig`. (2) a `ConwayRegCert` with
  `SNothing` deposit against a `PParams` whose `ppKeyDeposit` is non-zero. `DELEG` must succeed
  and register the account with the `PParams` deposit; no `IncorrectDepositDELEG`.
  Mirror vectors: the same two with `SJust` values, where the checks do run.
- **Existing golden data**: NONE for the absent case at either site.

---

### HSK-27: `Ord (StrictMaybe a)` puts `SNothing` first, and that is the outermost comparator of `Ord (PParamsUpdate era)`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review-16 gap analysis (G2)
- **Deviation**: MUST-INHERIT — the equality this comparator induces is what decides whether two genesis-key PPUP proposals are one tally key or two, hence whether a parameter update is enacted.
- **Leak kind**: DERIVED-ORD
- **Applies to**: all eras; every `StrictMaybe` field, and in particular every field of every
  `PParamsUpdate`
- **Behaviour**: `StrictMaybe` derives `Ord` stock over `SNothing | SJust a`, so absence sorts
  **before** every present value: `SNothing < SJust x` for all `x`, and two `SJust`s compare on
  their contents.

  Every `PParamsUpdate` field is a `StrictMaybe`, so this is the *first* comparator a
  `PParamsUpdate` key reaches — ahead of `Ord CostModel` (HSK-05), ahead of the hand-written
  `Ord (BoundedRatio b Word64)` (HSK-02), ahead of everything those two findings describe.
  Neither of them names it.

  Note precisely what is and is not observable, because the two are easy to conflate. A merely
  *inverted* absent/present order reaches nothing: at the one consumer of
  `Ord (PParamsUpdate era)` in the tree (`Shelley/Rules/Ppup.hs:218`) the tally map's key order
  is never read — `votedFuturePParams` pattern-matches `Map.keys consensus` to exactly one
  element at `:225`. What *is* observable is the **equality** the comparator induces: a
  comparator that returns `EQ` for two `PParamsUpdate`s the ledger keeps apart merges two
  genesis votes into one tally key, and one that returns non-`EQ` for two the ledger treats as
  one splits a quorum that was reached.
- **Naive-implementation trap**: `Comparator.nullsLast(...)` — the default in several Java
  idioms — inverts the absent/present order. That alone is harmless here, but it signals the
  more dangerous habit: building the `PParamsUpdate` comparator out of a per-field helper that
  substitutes a default for the absent case (`Objects.requireNonNullElse(field, 0)`), or that
  skips absent fields entirely. Either makes `compare` return `EQ` for values that differ only
  in which fields are present, and the PPUP tally then merges proposals the ledger counts
  separately.

  The correct Java shape is a field-by-field comparator in which absence is its own rank,
  ordered before every present value, applied to *every* field in declaration order — and it
  must agree with `equals` exactly.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-base/cardano-strict-containers/src/Data/Maybe/Strict.hs:35-48`
  (`data StrictMaybe a = SNothing | SJust !a` with `Ord` in the stock deriving list —
  constructor order fixes `SNothing < SJust`).
  The consumer: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-225`
  (`Map.insertWith (+) vote 1` into a `Map (PParamsUpdate era) Word64`, then
  `[ppu] <- Just $ Map.keys consensus`).
  `Ord (PParamsUpdate era)` for Alonzo:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:306`.
- **Consequence if wrong**: a PPUP update reaches quorum where the reference node says it did
  not, or fails to where it did → different protocol parameters from the next epoch onward.
  Same outcome as HSK-05, reached through a different link of the same comparator chain.
- **Test vector**: two `PParamsUpdate` values that are identical except that one sets
  `ppuMinFeeA = SJust 44` and the other leaves it `SNothing`, every other field `SNothing` in
  both. Haskell: `compare a b = LT` (the `SNothing` field sorts first) and `a /= b`, so with
  `quorum = 2` and one genesis key submitting each, the tally is two keys of 1 and **nothing is
  enacted**. A comparator that defaults the absent field to `0` reports `GT` and, worse, one
  that skips absent fields reports `EQ` — one key with tally 2, and the update is enacted.
  Ordering-only mirror: `compare SNothing (SJust minBound)` is `LT` for every field type.
- **Existing golden data**: NONE.

---

### HSK-28: `Data.Map.insertWith f k new old` applies `f new old` — the new value is the FIRST argument, and the combining functions the ledger passes are order-sensitive
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review-16 gap analysis (G3)
- **Deviation**: MUST-INHERIT — combined with `Set.union`'s left bias this decides which of two `Ord`-equal rewards survives, which at pv ≤ 2 changes the amounts paid and at every pv changes the serialised `RewardUpdate`.
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Shelley onward, wherever a reward or stake map is built by `insertWith` /
  `unionWith`
- **Behaviour**: two library facts compose, and each finding that touches one of them misses
  the other.
  1. `Data.Map.insertWith f k new old` calls the combining function as `f newValue oldValue` —
     the *incoming* value first. `Data.Map.unionWith f left right` likewise calls
     `f leftValue rightValue`.
  2. `Set.union` is left-biased: on two elements that `compare` `EQ` but are not `==`, the
     element from the **left** operand survives.

  At `PulsingReward.hs:182` the two combine to `Set.union new old`, so on an
  `Ord`-equal-but-`Eq`-different `Reward` (HSK-03 — same type and pool, different amount) the
  **new** reward wins and the accumulated one is dropped. The same holds at `:262-263`, where
  `Map.unionWith Set.union rs' lrewards` puts the freshly-pulsed map on the left.

  HSK-03 states the law violation and HSK-07 states `union`'s bias; neither states which
  operand the ledger actually puts on the left, which is the only thing that determines the
  outcome.
- **Naive-implementation trap**: Java's `Map.merge(k, value, remappingFunction)` calls the
  function as `f(oldValue, newValue)` — the **opposite** order. So the direct transliteration
  `map.merge(account, newRewards, (a, b) -> union(a, b))` puts the *accumulated* set on the
  left and keeps the **stale** reward. `Map.compute` and `computeIfPresent` have the same
  hazard: the lambda receives the existing value, and the incoming one is captured.

  The correct Java shape is to write the argument order out explicitly —
  `map.merge(k, v, (old, incoming) -> union(incoming, old))` — and to give the union helper a
  name that says which side wins.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:182`
  ```haskell
  then Map.insertWith Set.union account (packageLeaderReward poolRI) acc
  ```
  and `:262-263`
  ```haskell
  let rs'' = Map.unionWith Set.union rs' lrewards
  let !events' = Map.unionWith Set.union events lrewards
  ```
  The law violation that makes the bias observable:
  `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:69-83`
  (HSK-03). Where `f` is commutative the order does not matter — e.g.
  `Map.insertWith (+) vote 1` in `votedFuturePParams`
  (`Shelley/Rules/Ppup.hs:216`) — which is why the hazard is easy to miss on a first reading.
- **Consequence if wrong**: at pv ≤ 2 the wrong reward amount is delivered (RWD-01). At every
  protocol version the `Set Reward` inside the serialised `RewardUpdate` carries a different
  element, so a `NewEpochState` snapshot and any state hash diverge.
- **Test vector**: start from `acc = {A ↦ {Reward LeaderReward P (Coin 10)}}` and apply
  `Map.insertWith Set.union A {Reward LeaderReward P (Coin 20)} acc`. Haskell yields
  `{A ↦ {Reward LeaderReward P (Coin 20)}}` — size 1, carrying **20**, because the new set is
  the left operand of `Set.union`. A Java `merge` with the natural
  `(a, b) -> union(a, b)` yields `Coin 10`.
  Mirror vector, to show the argument order alone: `Map.insertWith (,) k "new" {k ↦ "old"}`
  yields `("new", "old")`.
- **Existing golden data**: NONE.

---

### HSK-29: `MonadFail Maybe` pattern-match failure is an idiom in the rules, not a one-off — a failable pattern inside a `Maybe` do-block means "raise nothing"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review-16 gap analysis (G4)
- **Deviation**: MUST-INHERIT — the failable pattern is how "no supplied refund" becomes "no failure"; unwrapping it instead rejects an ordinary de-registration certificate.
- **Leak kind**: LAZINESS
- **Applies to**: Conway onward for the deposit/refund checks; the idiom itself is used
  throughout the rules
- **Behaviour**: a `do` block whose monad is `Maybe` turns a **failable pattern** into
  `Nothing` via `MonadFail Maybe`, rather than into a runtime error. The rules use this
  deliberately, as an "and there is nothing to check here" short-circuit, and then feed the
  resulting `Maybe (PredicateFailure …)` to `failOnJust`.

  The pattern is easy to read as an unwrap, because it looks like one. It is not: it is a
  guard whose failure case is *silence*.

  `checkInvalidRefund` in Conway's `DELEG` rule is the clearest instance and stacks three of
  them — the failable `SJust` pattern, a `Maybe`-returning state lookup, and a `guard`:
  ```haskell
  checkInvalidRefund = do
    SJust suppliedRefund <- Just sMayRefund   -- no supplied refund  -> no failure
    accountState <- mAccountState             -- credential not registered -> no failure
    let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
    guard (suppliedRefund /= expectedRefund)  -- refund matches -> no failure
    Just $ …
  ```
  HSK-18 shows the mirror case: the same idiom at `Ppup.hs:173`, where the failable pattern is
  *defensive* and provably cannot fail. Both shapes appear, and only reading the guard that
  dominates the pattern tells them apart.
- **Naive-implementation trap**: reading `SJust x <- Just m` as "unwrap `m`" and writing
  `var refund = sMayRefund.orElseThrow();` or `sMayRefund.get()`. That throws where Haskell
  returns `Nothing` and raises nothing — so an ordinary `ConwayUnRegCert` that omits its refund
  crashes the node. The other half of the trap is supplying a default
  (`sMayRefund.orElse(ZERO)`) and then comparing it against the expected refund, which raises
  `IncorrectDepositDELEG` on every certificate that omits the field.

  The correct Java shape is a short-circuiting `Optional` chain that yields "no failure" —
  `sMayRefund.flatMap(r -> accountState.map(s -> …)).filter(…)` — never `get`, never a default.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-262`
  (`ConwayUnRegCert stakeCred sMayRefund` and `checkInvalidRefund`, with the failable pattern
  at `:246`); the defensive mirror at
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:170-175`
  (HSK-18), which `hasLegalProtVerUpdate`
  (`.../Shelley/PParams.hs:313-318`) makes unreachable.
- **Consequence if wrong**: a `ConwayUnRegCert` with no supplied refund — the ordinary shape —
  is rejected or crashes the node, where the reference node accepts it. Every stake-key
  de-registration written by a wallet that omits the optional refund is affected.
- **Test vector**: a Conway `ConwayUnRegCert cred SNothing` for a registered credential whose
  account deposit is `Coin 2_000_000`. Haskell: `checkInvalidRefund = Nothing`, `DELEG`
  succeeds, the account is unregistered and the deposit refunded from state. An implementation
  that unwraps throws; one that defaults to `Coin 0` raises
  `RefundIncorrectDELEG (Mismatch {supplied = 0, expected = 2000000})`.
  Mirror vectors, where the check *does* fire: `ConwayUnRegCert cred (SJust (Coin 1))` against
  the same account → the mismatch failure; and `ConwayUnRegCert cred (SJust (Coin 2_000_000))`
  → success.
- **Existing golden data**: NONE for the `SNothing` case.

---

### HSK-30: `mapM` in the `Either` monad short-circuits, so only the FIRST redeemer-pointer context error is reported — and "first" is `Ord (PlutusPurpose AsIx era)`, not wire order
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-07, added from review-16 gap analysis (G5)
- **Deviation**: CLIENT-CONTRACT — the transaction is rejected either way; which single `ContextError` names the failure is what a client reads out of `CollectErrors`.
- **Leak kind**: ITERATION-ORDER
- **Applies to**: Babbage onward (`CollectErrors` carries the `ContextError`); Alonzo
  translation errors are filtered out before they surface (HSK-08, SCR-46)
- **Behaviour**: `transTxRedeemers` traverses the redeemers map with `mapM` in the `Either`
  monad. `Either`'s `Monad` short-circuits on the first `Left`, so with **two** bad redeemer
  pointers only one `ContextError` is produced and the second is never computed.

  Which one that is comes from two composed orderings, neither of them the wire order:
  `Map.toList` yields ascending key order, and the key is a `PlutusPurpose AsIx era` whose
  `Ord` is derived — constructor rank first (spending, minting, certifying, withdrawing in
  Alonzo; plus voting and proposing in Conway), then the `Word32` index. So the reported error
  is the one at the smallest key under that order, which is *not* the first bad pointer in the
  transaction's CBOR.
- **Naive-implementation trap**: collecting every context error into a list and reporting them
  all — the natural Java shape once `CollectErrors` is known to carry a list — puts two errors
  on the wire where the reference node puts one. The mirror trap is short-circuiting correctly
  but over a `LinkedHashMap` in wire order, or a `HashMap`, which reports whichever bad pointer
  happens to come first rather than the `Ord`-smallest.

  The correct Java shape is a `TreeMap` keyed by an explicit `PlutusPurpose` comparator —
  constructor rank in *declaration* order, then the index as an unsigned 32-bit value (HSK-24)
  — iterated in order, returning at the first failure.
- **Evidence**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:232-236`
  ```haskell
  transTxRedeemers proxy pv tx utxo =
    PV2.unsafeFromList
      <$> mapM
        (toPlutusRedeemerPointer proxy pv (tx ^. bodyTxL) scriptHashes)
        (Map.toList $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL)
  ```
  with the per-entry function at `:211-216` (`transRedeemerPointerV2V3`, whose `SNothing` case
  is `Left $ inject $ RedeemerPointerPointsToNothing ptr`).
  The key order: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:344-349`
  (`AlonzoSpending | AlonzoMinting | AlonzoCertifying | AlonzoWithdrawing`, each over
  `f Word32 …`) with `deriving instance Ord (AlonzoPlutusPurpose AsIx era)` at `:353`; Conway's
  at `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:202-208`
  and `:213`.
  Wire-visible consumer:
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143`.
- **Consequence if wrong**: the `CollectErrors` payload inside `ApplyTxError` names a different
  `ContextError`, or carries more than one. The transaction is rejected either way; the bytes
  differ, so every conformance test that compares failure payloads disagrees.
- **Test vector**: a Babbage or Conway transaction whose redeemers map has two keys that both
  resolve to nothing — `AlonzoMinting (AsIx 0)` and `AlonzoSpending (AsIx 3000000000)` — with
  no minting policy and one input. Haskell reports exactly one error, and it is
  `RedeemerPointerPointsToNothing (AlonzoSpending (AsIx 3000000000))`, because `AlonzoSpending`
  is the *first* constructor and so the smaller key — even though the minting entry has the
  smaller index and may come first in the CBOR. An implementation that collects both reports
  two; one that iterates in wire order reports the minting one.
- **Existing golden data**: NONE.

---

## Summary

| Leak kind | Count | Ids |
|---|---:|---|
| DERIVED-ORD | 5 | HSK-01, HSK-03, HSK-05, HSK-06, HSK-27 |
| ITERATION-ORDER | 6 | HSK-07, HSK-17, HSK-18, HSK-19, HSK-28, HSK-30 |
| LAZINESS | 7 | HSK-08, HSK-09, HSK-10, HSK-11, HSK-16, HSK-26, HSK-29 |
| DISPATCH | 3 | HSK-12, HSK-13, HSK-14 |
| NUMERIC-TYPE | 4 | HSK-02, HSK-15, HSK-24, HSK-25 |
| NEWTYPE-DERIVING | 5 | HSK-04, HSK-20, HSK-21, HSK-22, HSK-23 |
| **Total** | **30** | |

By severity, after the 2026-09-07 review: CONSENSUS-CRITICAL — HSK-01, HSK-02, HSK-07, HSK-11,
HSK-13, HSK-14, HSK-15, HSK-24, HSK-25, HSK-26, HSK-29. VALIDITY — HSK-03, HSK-04, HSK-05,
HSK-16, HSK-20, HSK-21, HSK-23, HSK-27, HSK-28. INTEROP — HSK-06, HSK-09, HSK-10, HSK-17,
HSK-18, HSK-19, HSK-22, HSK-30. REFUTED — HSK-08. FOLDED — HSK-12.

The review re-graded HSK-09 from CONSENSUS-CRITICAL to INTEROP (the STS discards the state on
any failure, so only the failure *list* differs), refuted HSK-08 (a duplicate of SCR-46, whose
observable the 2026-09-03 review had already shown unreachable), and folded HSK-12 into
FEE-38 / UTX-16 / RUL-03.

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
