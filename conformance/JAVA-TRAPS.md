# Where Java and Haskell come apart

The catalogue records what the Haskell node *does*. This file records the handful
of places where a faithful Java port is hard for reasons of language rather than
specification — where the natural Java construct is subtly the wrong one, and the
same mistake recurs across many findings at once.

Each entry names the findings it governs. Fixing the root cause fixes all of them;
fixing them one at a time does not, because the next one will be written the same
way.

## 0. Hashes compare unsigned, and every Java default is signed

`Ord (PackedBytes n)` — the ordering underneath *every* hash in Cardano —
compares the bytes as unsigned `Word64` words
(`cardano-base/cardano-crypto-class/src/Cardano/Crypto/PackedBytes.hs:84-91`, read from the
local `cardano-base` checkout at **2.2.2.0**; the instance head is line 84 and the `INLINE`
pragma line 91. Note the same version caveat `ADV-L-23` carries: this tree *builds* against
`cardano-crypto-class-2.5.1.0`, so confirm the range there before citing it as the reference's
line numbers. The clause below is **abridged** — the real instance matches `PackedBytes8`
first, then `PackedBytes28`, then `PackedBytes32`, then falls back to `unpackBytes`):

```haskell
instance Ord (PackedBytes n) where
  compare (PackedBytes8 x) (PackedBytes8 y) = compare x y
  compare (PackedBytes28 x0 x1 x2 x3) (PackedBytes28 y0 y1 y2 y3) =
    compare x0 y0 <> compare x1 y1 <> compare x2 y2 <> compare x3 y3
  compare (PackedBytes32 x0 x1 x2 x3) (PackedBytes32 y0 y1 y2 y3) =
    compare x0 y0 <> compare x1 y1 <> compare x2 y2 <> compare x3 y3
  compare x1 x2 = compare (unpackBytes x1) (unpackBytes x2)
  {-# INLINE compare #-}
```

Java's `byte` is signed. `Arrays.compare(byte[], byte[])` is signed. Reading
eight bytes into a `long` for a fast path is signed. Each of those orders
`0x80…` *before* `0x00…`, and the Haskell orders it after.

Measured over 200 000 random 32-byte pairs, **50.3% order differently**. The
smallest example is a one-byte difference:

| | `7f00…` vs `8000…` |
|---|---|
| unsigned — Haskell, and `Arrays.compareUnsigned` | `7f00… < 8000…` |
| signed — `byte`, `Arrays.compare`, a `long` fast path | `7f00… > 8000…` |

This one instance is the base of `Ord` for `TxId`, `ScriptHash`, `KeyHash`,
`PolicyID`, `DataHash`, `TxAuxDataHash`, `VRFVerKeyHash`, `GenDelegPair`,
`Credential`, `Voter` and `DRep` — every consumer confirmed to the leaf
comparator by review. So it decides the serialised order of every `Set` and
`Map` field keyed by a hash.

What that costs is worth stating precisely, because the obvious version is too
broad. For a transaction the node **constructs** — forging, mempool assembly,
era translation — a different order is a different TxBody hash, so a different
transaction id and a different block body hash. For a transaction the node
**receives** it is not: `txIdTxBody = TxId . hashAnnotated` hashes
`originalBytes`, the bytes as they arrived (see rule 6 below), so the id is
whatever the sender's ordering produced.

The consequences that do reach a received transaction are the sharper ones.
Redeemer indices are assigned by position over these orderings, so a wrong
comparator yields `MissingRedeemers` or `ExtraRedeemers` — or, worse, hands the
wrong redeemer to the right script and flips phase-2 validity. The Shelley
overlay schedule selects its genesis key by position in a `Set`
(`cardano-protocol-tpraos/.../Rules/Overlay.hs:321-332`), so valid OBFT blocks
are rejected. And the Plutus script context receives its input and withdrawal
lists in this order.

It is the most consequential entry in this file because it is silent, systemic,
and roughly a coin flip. A test suite built from a handful of hand-made hashes
has about even odds of passing.

*Governs:* `HSK-01`, and through it every ordering finding in the catalogue —
`CBOR-05`, `CBOR-06`, `SCR-32`, `SCR-59`, and the redeemer-index findings.

*Rule:* one comparator, `Arrays.compareUnsigned`, used for every hash type, and
never a raw `byte`, `Arrays.compare`, or a signed-`long` fast path. If the
codebase has more than one place that orders hashes, that is already the bug.

## 1. `Word64` is unsigned, and Java's `long` is not

Epoch numbers, slot numbers, coin quantities and certificate counters are all
unsigned 64-bit. Java's `long` holds the same 64 bits and wraps identically on
arithmetic — but **compares differently**. A single `<` where
`Long.compareUnsigned` was needed silently inverts every comparison against a
wrapped value.

The wrapping is not hypothetical. `computeDRepExpiry` with interval 1, current
epoch 0 and last-active epoch 5 must yield `18446744073709551612`, not `0` and not
an exception. In Haskell the type makes this impossible to get wrong, which is
exactly why no Haskell test covers it.

*Governs:* `GOV-58`, and through it `GOV-05`, `GOV-07`, `GOV-09`, `GOV-21`,
`GOV-35`, `GOV-36`. Also every slot and epoch boundary in `PRA-*` and `SEL-*`.

And the widths are not uniform, which is the second half of this trap.
`SlotNo` and `EpochNo` are `Word64`; `EpochInterval` — sitting right beside them
in the same structures, and reading like a sibling — is `Word32`
(`cardano-slotting/src/Cardano/Slotting/Slot.hs:127-129`). Treating the three
alike accepts `2^32 .. 2^64-1` where the ledger rejects it. The two `Word64`
fields even reach their width by different routes, so neither is evidence about
the third: read each one.

*Rule:* wrap unsigned 64-bit quantities in a type whose comparison operators are
unsigned. Never compare them with `<`.

## 2. Exact rational arithmetic, never floating point

The ledger computes fees, rewards and thresholds over `Rational` — arbitrary
precision, exact, with a single explicit rounding at the end. `double` disagrees
in the low digits, and the low digits decide accept-or-reject at a boundary.

*Governs:* every `FEE-*` and `RWD-*` finding involving a threshold or a
proportion.

*Rule:* `BigInteger` numerator and denominator, or a rational type. Round once,
where the Haskell rounds, in the direction the Haskell rounds.

## 3. Rounding is toward negative infinity, not toward zero

Haskell's `div` and `floor` round toward minus infinity. Java's integer `/` and
`BigDecimal`'s default truncate toward zero. They agree on non-negative operands
and disagree on negative ones, and the leader-check path has negative operands.

*Governs:* `PRA-03`, `RWD-45`, and the fixed-point arithmetic generally.

*Rule:* use `Math.floorDiv` / `RoundingMode.FLOOR`. Never `/` on a possibly
negative value.

## 4. Being more accurate than the Haskell is a bug

`libs/non-integral` is a hand-rolled 34-decimal-digit fixed-point library. Its
`exp'` differs from true exponentiation by about 3.1e-11 and its `ln'` by about
1.7e-26. Those errors are consensus: they decide leader election. The shipped
`activeSlotLog` constant for mainnet is likewise wrong in its 26th decimal
against the exact value, and the wrong one is what the chain uses.

*Governs:* `RWD-45`, `PRA-01`, `PRA-02`, `PRA-03`.

*Rule:* port the algorithm, not the mathematics. Reaching for `BigDecimal`,
`Math.exp` or any correctly-rounded library produces a better answer and a
different chain.

## 5. Some orderings are deliberately not transitive

From Conway, the chain-order VRF tiebreaker applies only when two blocks' slots
are within five of each other. That makes the order non-transitive: `B` can beat
`A` and `C` beat `B` while `A` and `C` compare equal.

Java's `Comparator` contract *requires* transitivity, and `Collections.sort`
may throw or return an arbitrary order when it is violated.

*Governs:* `SEL-06`, `SEL-07`.

*Rule:* chain selection is a fold of pairwise comparisons against the current
chain. It is never a sort.

## 6. Bytes as received, not bytes as re-encoded

Transaction ids, script integrity hashes and several other digests are taken over
the bytes that arrived on the wire, preserved through decoding. Two valid CBOR
encodings of the same logical value have different hashes, and the network's
answer is the one that came in.

A parse-into-a-model, re-encode-from-the-model pipeline is the natural Java design
and is wrong here.

*Governs:* `ADR-25`, `CBOR-06`, `CBOR-21`, `CBOR-24`, `SCR-05`.

*Rule:* retain the original byte span alongside every decoded structure that is
ever hashed, and hash the span.

## 7. A Haskell list is not a set, even when it looks like one

`invalid_transactions` is a plain list of indices. The decoder checks each is in
range but never checks order or duplicates, and the fold that consumes it raises
on a duplicate. Modelling it as a `Set` — the obvious reading — silently accepts a
block the Haskell node cannot decode.

*Governs:* `CBOR-18`.

*Rule:* model each wire field with the collection type the *decoder* uses, not the
one the field name suggests.

## 8. Map ordering is Haskell's `Ord`, which is not canonical CBOR order

Ordinary map fields are emitted in Haskell's `Ord` order for the key type. For
variable-length keys such as `AssetName` that is *not* canonical CBOR order.
Separately, `Credential` derives `Ord` with the script constructor first, which is
the opposite of the serialised reward-account byte order.

*Governs:* `CBOR-05`, `CBOR-06`, `SCR-32`.

*Rule:* implement Haskell's `Ord` for each key type explicitly. Do not sort by
encoded bytes, and do not assume the sort matches the wire representation.

## 9. Ed25519 must be the strict profile

The node verifies through upstream libsodium 1.0.18: reject `S >= L`, reject
small-order `R` and `A`, reject a non-canonical `A` encoding, and compare
`[S]B - [h]A` against `R` bytewise without cofactoring. An RFC 8032-only verifier
accepts small-order points and will accept signatures the network rejects.

*Governs:* `ADR-33`.

*Rule:* verify the library's acceptance criteria against those four rules, or wrap
it with the missing checks.

## 10. `error` is a failure mode too

Several decode paths raise a Haskell `error` rather than returning a decoder
failure. The observable outcome is usually the same — the block is rejected — but
not always, and an implementation that handles the input gracefully where the
Haskell raises has *accepted something the network cannot process*.

*Governs:* `CBOR-18`, `ADR-38`.

*Rule:* where the Haskell raises, reject. Do not improve on it.

## 11. Some checks in the source do not run in a release build

The mirror image of the previous entry. A check written with `assert` is compiled
out unless a cabal flag is set, and the shipped node does not set it — so the
check exists in the source, reads as authoritative, and never executes.

The Shelley genesis `epochLength >= 3k/f` validation is one: the node-level
validator is reached only from a function with no callers, and the consensus-side
call is an `assertWithMsg` behind the `asserts` flag, which defaults off. A
release node accepts a genesis file that violates it.

Not every such claim survives scrutiny — the KES period bound was thought to rest
on a stripped `assert` and turns out to be enforced by the certificate rule before
verification runs. Check where else the value is constrained before concluding a
check is absent.

*Governs:* `CFG-25`; contrast `ADR-38`, where the same suspicion was refuted.

*Rule:* before implementing a validation found in the source, confirm it is
reachable in a release build. Enforcing something the network does not enforce
rejects data the network accepts.
