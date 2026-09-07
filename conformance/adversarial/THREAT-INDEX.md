# What a hostile peer can do to us

The catalogue is organised by subsystem, which is the right shape for building
the node and the wrong shape for asking whether it can be attacked. This file
re-cuts the *existing* 857 findings by threat. It adds no new claims; every row
points at a finding that is already written up, cited and (mostly) reviewed.

It is a companion to `JAVA-TRAPS.md` and takes the same shape: each class names
the findings it governs and ends in a rule. Where `JAVA-TRAPS.md` asks *what is
hard to port*, this asks *what does an attacker get if you port it wrong*.

## The headline

A keyword sweep for adversarial vocabulary — exhaustion, crash, malformed,
overflow — flags around 133 findings (reproducing it here gives 142; the exact
membership does not matter). **Of those, 56 are genuinely driven by
attacker-controlled bytes. 86 are not.** They use the words because the ledger's
prose uses the words, not because a peer can reach them.

The scan is also wrong in the other direction. **50 findings that *are*
attacker-reachable use no adversarial vocabulary at all** — they are about byte
preservation, duplicate map keys, indefinite-length framing and the chain
order. That is the whole of the most dangerous class, and a keyword scan cannot
see it, because the ledger describes these as encoding details rather than as
attack surface.

Total judged reachable: **106**. By severity: 55 `CONSENSUS-CRITICAL`, 32
`VALIDITY`, 19 `INTEROP`. Forty already have a vector.

| Class | Listed | Of which already have a vector |
|---|---|---|
| 1. Divergence under hostile input | 57 (43 live, 14 historical) | 33 |
| 2. Crash rather than reject | 7 | 3 |
| 3. Resource exhaustion | 14 | 2 |
| 4. Integer behaviour | 9 | 3 |
| 5. Protocol abuse | 23 (13 inbound, 10 self-inflicted) | 2 |
| 6. Economic asymmetry | 6 | 2 |

Classes overlap by design — `SCR-16` is an integer bug that is also a resource
bug that is also economic, and appears in all three tables. The columns sum to
116; the 106 is the union.

## Three to read first

Ranked by how much they change the way the Java is written, not by severity.

1. **`CBOR-21` — hash the bytes that arrived.** This one decides the
   architecture, not a function. Parse-into-a-model and re-encode-from-the-model
   is the natural Java pipeline and it is wrong at four separate hash sites
   (`ADR-25` the tx id, `SCR-05` the script-integrity preimage, `PRA-29` the
   header hash, `CBOR-27`/`FEE-03` the size that sets the price). Getting it
   wrong is not a bug you patch afterwards; it is a rewrite. Decide the decoder's
   shape before writing any of it: every decoded structure that is ever hashed,
   sized or priced carries its original byte span, and the span is what you use.

2. **`CBOR-18` — a `Set` where the wire has a list.** The clearest single case
   of accepting what the network rejects, for one duplicated byte. The Haskell
   decoder *raises* on a repeated `invalid_transactions` index; a Java `Set`
   collapses it, the block decodes, and every transaction in it settles its
   phase-2 validity — collateral consumed or not — differently from the rest of
   the network. Read it as the worked example of the general rule, because the
   same mistake is waiting in `CBOR-04`, `CBOR-62`, `CBOR-76`, `CBOR-84`,
   `SCR-54`, `SCR-55`, `UTX-69`, `GOV-19` and `GOV-65`, each with a different
   answer.

3. **`ADR-33` — Ed25519 must be the strict profile.** The only entry here whose
   wrong answer is silent. A fork announces itself; a lax signature verifier does
   not. The JDK's own Ed25519 and BouncyCastle's default signer both accept
   small-order `R` and `A`, which makes them strictly *laxer* than the network —
   so every test built from valid signatures passes, and the node quietly follows
   a chain nobody else is on, on exactly the malleable inputs an attacker picks.
   Wrap the library with the four explicit rejection rules or verify it already
   has them.

`SEL-07` is a close fourth: it is the one place where Java's standard library
adds a crash the reference does not have, and where the natural implementation
(sort the candidates) is categorically the wrong shape.

---

## 1. Divergence under hostile input

The class that matters most here, and the one peculiar to this project. Every
other class has a defensive answer: reject harder. This one does not. An
attacker wins by finding *any* input the Haskell and Bean judge differently, in
either direction, and a Java node that is stricter than the Haskell has not
defended itself — it has forked itself off the network on an input of the
attacker's choosing.

Three mechanisms account for almost all of it. The ledger hashes **bytes as
received**, so any encoding freedom the sender exercises is load-bearing. Its
**duplicate-key and set semantics change at three protocol versions and differ
per field**, so "is this map well-formed" has no single answer. And the **chain
order is not a total order**, so "which chain wins" depends on how you ask.

### 1a. Live — a peer can send this today

| ID | Domain | Sev | Why it is reachable | Vector |
|---|---|---|---|---|
| `CBOR-18` | cbor | CC | A duplicate index in `invalid_transactions` makes the Haskell decoder *raise*; a Java `Set` accepts the block and settles phase-2 validity differently. One byte. | yes |
| `CBOR-21` | cbor | CC | Segment and MemoBytes hashes are taken over the received byte span. The sender picks the framing; you must hash what arrived. | yes |
| `ADR-25` | address | CC | `TxId` is the hash of the exact wire bytes of the body. Two encodings of one logical tx are two different transactions. | yes |
| `SCR-05` | scripts | CC | Redeemers and datums feeding the script-integrity hash are as-received. A sender who uses `bf…ff` defeats a re-encoding port. | yes |
| `PRA-29` | praos | CC | The header hash is over the received header CBOR, not the body and not a re-encoding. Get it wrong and every `prev_hash` mismatches. | yes |
| `CBOR-04` | cbor | CC | Map duplicate keys: rejected below PV 2, silently last-wins PV 2–8, count-vs-size rejected from PV 9. Three answers, one wire shape. | no |
| `CBOR-84` | cbor | CC | The witness set has no single duplicate rule — Plutus keys reject from PV 9, everything else from PV 12. | no |
| `CBOR-62` | cbor | V | The redeemers *map* never rejects duplicates, PV 12 included. Applying the generic PV-9 rule rejects a tx the node accepts. | no |
| `SCR-54` | scripts | CC | Duplicate redeemer keys collapse last-wins, but the hashed bytes keep both — divergent `totExUnits`, divergent fee, divergent integrity hash. | yes |
| `SCR-55` | scripts | CC | `TxDats` tag-258 and duplicate handling change at PV 9 and again at PV 12. | yes |
| `CBOR-02` | cbor | CC | Set encoding has three regimes and tag 258 is *forbidden* in the middle one. | yes |
| `SCR-58` | scripts | CC | `Redeemer` and `ExUnits` accept indefinite-length arrays. A definite-only decoder rejects valid transactions. | yes |
| `CBOR-30` | cbor | V | Chunked bytestrings are accepted only from PV 12 in ordinary fields — but at *every* version inside `Metadatum`. | no |
| `CBOR-92` | cbor | V | Chunks inside a chunked metadatum must themselves be definite. Recursing accepts what the node rejects. | no |
| `CBOR-33` | cbor | V | `Metadatum`'s map is a list of pairs. Duplicates and order survive; modelling it as a Java `Map` changes the aux-data hash. | yes |
| `CBOR-87` | cbor | V | Non-minimal pointer varints are accepted at PV 9. Adding a canonicity check rejects a block the network accepts. | no |
| `ADR-06` | address | CC | The same rule from the address side: the strict decoder bounds the *value*, never the encoding length. | yes |
| `ADR-48` | address | CC | The lenient varint accumulates into a `Word64` and silently wraps. `BigInteger` and an overflow-checked `long` both diverge, in different directions. | yes |
| `CBOR-49` | cbor | V | `decodeFull` rejects leftover bytes. A parser that stops at the first complete value admits mutated transactions — tx-id malleability. | no |
| `CBOR-76` | cbor | V | Duplicate delegation certificates decode fine Shelley–Babbage and fail from Conway. | no |
| `UTX-69` | utxo | V | From Conway a duplicate certificate is a *decode* failure, not a rule failure. The observable is a decoder error with no `ApplyTxError` at all. | yes |
| `GOV-19` | governance | CC | A repeated `ProposalProcedure` makes the transaction undecodable; silently de-duplicating shifts every subsequent `GovActionId` index. | yes |
| `GOV-65` | governance | V | An *empty* `voting_procedures` or `proposal_procedures` field is a decode error. A body may omit it; it may not present it empty. | yes |
| `HFK-54` | hardfork | CC | Ten decoders change shape at PV 9 and twenty at PV 12, and none is named by a `hardfork*` predicate. Missing one is an accept-vs-reject before any rule runs. | no |
| `UTX-33` | utxo | CC | A bootstrap witness's key hash is rebuilt from the *witness's own* raw attribute bytes. Re-serialising them canonically fails the witness check. | no |
| `ADR-49` | address | CC | Byron enforces canonical CBOR only on the hash preimage. The outer array, the tag-24 string and the CRC all accept non-minimal encodings. | yes |
| `ADR-13` | address | CC | The Byron inner tag must be exactly 24. Accepting any tag accepts addresses the reference refuses. | yes |
| `ADR-03` | address | CC | Two address decoders exist with opposite strictness defaults, chosen by context. One unified parser is wrong whichever variant you pick. | yes |
| `ADR-09` | address | CC | `CompactAddr` preserves original bytes for every address shape *except* pointers, which are always canonically re-serialised. | yes |
| `ADR-33` | address | CC | Ed25519 is libsodium's strict profile. A stock JDK or BouncyCastle verifier accepts small-order points — signatures every reference node rejects, on exactly the malleable inputs an attacker controls. | yes |
| `SCR-49` | scripts | CC | `RequireMOf` takes a signed `Int`; a negative M makes the script unconditionally true, and `RequireMOf 0 []` is true. Parsing M as unsigned rejects a valid script. | yes |
| `FEE-32` | fees | V | Ada-minting is excluded by the mint field's *type*, not a rule. A Java `Value`-shaped mint field makes it representable and needs a check the reference has no counterpart for. | no |
| `FEE-03` | fees | CC | Min-UTxO measures the whole `TxOut` as it arrived. The sender's framing sets the price. | yes |
| `FEE-47` | fees | CC | Babbage+ `TxOut` has two legal wire shapes and each is priced by its own decoded span — 8,620 lovelace apart at mainnet parameters. | no |
| `CBOR-27` | cbor | V | `Sized` records the bytes *consumed while decoding*; `mkSized` re-encodes. Recomputing the size changes the min-UTxO verdict. | no |
| `CBOR-81` | cbor | CC | The size used for the min-fee is a synthetic 3-element re-serialisation *without* `is_valid`, at `eraProtVerLow`. Not the received length. | yes |
| `FEE-40` | fees | CC | The same rule from the fees side, and it governs `maxTxSize` too. | no |
| `FEE-39` | fees | CC | Block-level reference-script accounting is a static snapshot at PV ≤ 10 and a running accumulator from PV 11. A tx referencing a UTxO created earlier in the same block picks the two apart. | no |
| `UTX-08` | utxo | CC | `invalidBefore` is inclusive, `invalidHereafter` exclusive, and `lo > hi` is not malformed — it is merely always empty. An off-by-one at the boundary is an accept-vs-reject on one chosen slot. | yes |
| `SEL-06` | chainsel | CC | The Conway VRF tiebreaker arms only within 5 slots, inclusive. A block producer chooses the slot distance. | yes |
| `SEL-07` | chainsel | CC | That restriction makes the order non-transitive. `Collections.sort` may throw or mis-sort; `TreeSet` silently misbehaves. | no |
| `SEL-58` | chainsel | CC | Candidates are validated in `Ord` order, not `preferCandidate` order, and the list is re-sorted after truncation. Two honest nodes with the same candidates otherwise pick different chains — a fork with no invalid block in it. | no |
| `SEL-02` | chainsel | CC | Equal-preference chains never cause a switch. Switching on ties lets an adversary flip a node back and forth. | no |

### 1b. Historical — the attacker is the archive

These are not live attack surface: no peer today can get a pre-Babbage decoder
to run on new bytes. They are here because the failure mode is the same shape —
a stricter Java rejects what the network accepts — and because the consequence
is total. A node that cannot decode a 2020 block cannot sync at all, which is a
denial of service you inflict on yourself and an attacker only has to *serve*
you the history to trigger.

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `ADR-04` | address | CC | Three leniency tiers keyed on the *decoder* version (era constant), not the live protocol version. Wiring it to `pvMajor` flips strictness mid-era. | yes |
| `CBOR-38` | cbor | CC | Pre-Babbage address decoding tolerated trailing garbage and cropped it. Mainnet UTxO entries contain such addresses. | no |
| `UTX-65` | utxo | V | The same gate, stated as the version-selection rule: decoder version is never 6, 8, 10 or 11. | yes |
| `UTX-49` | utxo | V | The three regimes plus the `Word32` slot truncation at `Ptr` construction. | no |
| `CBOR-39` | cbor | CC | Overflowing `Ptr` components normalise to `Ptr 0 0 0` before PV 9; failing or clamping to `maxBound` both diverge. | no |
| `CBOR-40` | cbor | V | The 7-bit varint's width check lives on the *first* byte of the last group, and the legacy `Word64` path has no bound at all. | no |
| `ADR-08` | address | CC | `mkPtrNormalized` zeroes **all three** fields when **any one** overflows. Per-field truncation, per-field rejection and whole-`Ptr` rejection are all wrong. | yes |
| `ADR-11` | address | I | `decompactAddr` always uses the maximally-lenient settings regardless of version, because the compact bytes may date from a lenient era. | yes |
| `ADR-51` | address | I | Ledger-*state* `TxOut` decoding is version-independent and always fully lenient. Applying Conway strictness to a snapshot rejects entries the reference reads back fine. | yes |
| `ADR-43` | address | CC | The pool reward-account network-id check did not exist before PV 5. Applying it unconditionally rejects historically valid registrations. | yes |
| `FEE-46` | fees | CC | The Mary min-UTxO rule is miswired in the *current* source and can never fire for a positive token. A port must implement the historical form, not the shipped one. | no |
| `SCR-34` | scripts | CC | In Alonzo and Babbage only, a duplicate certificate reuses the index of its first occurrence and the counter still advances — some indices are never produced. | yes |
| `UTX-37` | utxo | V | `InvalidMetadata` is unreachable before Alonzo. Mainnet accepted "malformed" Shelley metadata. | no |
| `PRA-36` | praos | CC | `isOverlaySlot` is an exact-rational ceiling comparison, exercised only while `d > 0` — Shelley through the Alonzo decentralisation ramp. | yes |

**Rule.** Match the Haskell's acceptance set exactly, in both directions,
including where it is more permissive than the specification. Concretely, three
sub-rules, because they are what these findings actually reduce to:

- *Never re-encode anything that is hashed, sized or priced.* Keep the received
  byte span beside every decoded structure and use the span. This governs
  `CBOR-21`, `ADR-25`, `SCR-05`, `PRA-29`, `CBOR-27`, `FEE-03`, `FEE-47`,
  `CBOR-81`, `FEE-40`, `UTX-33`, `ADR-09` — and is `JAVA-TRAPS` rule 6.
- *Model each wire field with the collection type the decoder uses, per field
  and per protocol version.* Never one duplicate rule for a whole structure.
  This governs `CBOR-04`, `CBOR-18`, `CBOR-62`, `CBOR-76`, `CBOR-84`, `SCR-54`,
  `SCR-55`, `UTX-69`, `GOV-19`, `GOV-65`, `CBOR-33` — and extends `JAVA-TRAPS`
  rule 7 from one finding to eleven.
- *Gate every decoder on the era constant, never on the live protocol version.*
  They agree on mainnet by accident. This governs `ADR-04`, `UTX-65`, `CBOR-38`,
  `UTX-49`, `HFK-54`.

---

## 2. Crash rather than reject

Untrusted input reaching a partial function or a throwing arithmetic operation.
Small class, and smaller than the keyword scan suggests: most of the catalogue's
"crash" language describes a *Haskell* `error` whose observable effect is that
the block is rejected, which is exactly what a Java `throw` would also do.

The dangerous ones are where Java's own libraries add a crash the Haskell does
not have.

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `SEL-07` | chainsel | CC | The headline. `java.util.Comparator` *requires* transitivity; the chain order is deliberately not transitive. `TimSort` throws `IllegalArgumentException` on data an attacker composes by picking three slots whose adjacent gaps are inside the five-slot window and whose outer gap is not — the catalogue's worked example is slots 0, 3, 6. The Haskell has no crash here at all; this one is manufactured entirely by the Java standard library. | no |
| `SCR-49` | scripts | CC | Native-script nesting depth is unbounded in the evaluator; only the script-size limit and the decoder's recursion bound it. A recursive Java evaluator meets `StackOverflowError` on a small script. | yes |
| `CBOR-18` | cbor | CC | The mirror case: here the *Haskell* raises (`Data.Sequence.replicate` on a negative count) and a graceful Java accepts. Where the reference raises, reject. | yes |
| `SEL-10` | chainsel | CC | Byron-vs-Shelley tiebreaks are always `EQ` via `NoTiebreakerAcrossEras`. Inventing a rule, or crashing on the mixed case, breaks the most-replayed boundary on mainnet. | no |
| `SEL-36` | chainsel | V | `countSlots` is `assert (to >= fr) $ to - fr` and the assert is compiled out. Without the upstream `AbsToRel` guard you get a slot near 2^64 and the era search picks a wrong era — a crash far from the cause. | no |
| `PRA-15` | praos | CC | `(+*)` is plain `Word64` addition, so `slot + W` overflows for a header with an absurd slot. Reject the header before you do the arithmetic. | yes |
| `FEE-09` | fees | — | **WITHDRAWN 2026-09-07.** This row read `cardano-ledger-mary.cabal:104` (`ghc-options: -fno-ignore-asserts`) without the `if flag(asserts)` guard on `:103`. That flag defaults off, so the `assert` is **not** live in a release build and there is no `AssertionFailed` crash to reach. The decode-time bound is the whole enforcement. Not attacker-reachable; do not count it. | no |

**Rule.** Two directions, and they are not symmetric. Where the Haskell raises,
reject — do not improve on it (`JAVA-TRAPS` rule 10). Where Java's libraries
impose a contract the Haskell does not have — `Comparator` transitivity, bounded
stack depth, checked arithmetic — do not reach for those libraries at all.
Chain selection is a fold of pairwise comparisons, never a sort. Script
evaluation is an explicit worklist, never recursion.

---

## 3. Resource exhaustion

Attacker-chosen sizes driving allocation or work. This is the class where the
Haskell node has the most explicit, deliberate defence, and where "we omitted
it because the specification does not mention it" is the whole risk.

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `MEM-12` | mempool | I | The `MempoolTimeoutConfig` soft/hard/capacity budget (1 s / 1.5 s / 5 s) exists because of two named mainnet incidents. A technically-valid transaction that is disproportionately slow to *validate* stalls the mempool and the forging thread. Omitting it reopens an exploited vector. | no |
| `SCR-16` | scripts | CC | `ExUnits` fields are decode-bounded to `maxBound :: Int64` and then accumulated as unbounded `Natural`. A Java `long` accumulator wraps and a block over `maxBlockExUnits` passes. Two maxed transactions are enough to turn a signed `long` negative. | yes |
| `SCR-49` | scripts | CC | Unbounded nesting depth: a small script, arbitrarily deep. | yes |
| `FEE-08` | fees | CC | `maxValSize` is measured in *real CBOR bytes*, not the `Val.size` word count. Conflating the two lets a blob past the blob-size guard. | no |
| `MEM-24` | mempool | I | The P2P inbound path pre-filters already-known transactions via `mempoolHasTx`. Omit it and every peer offering the same tx costs you a full validation. | no |
| `MEM-20` | mempool | I | Admission is a two-tier FIFO: all remote peers *combined* get the same weight as one local client. A single global lock lets a swarm dilute local submission. | no |
| `MEM-05` | mempool | V | Mempool capacity is multi-dimensional and recomputed against the live ledger state. Scaling only bytes admits far more ex-units and reference-script bytes than upstream. | no |
| `NET-06` | network | I | Per-protocol ingress queue limits (ChainSync 462000, BlockFetch 23068694, TxSubmission2 721424, KeepAlive 1408, PeerSharing 5760). Overrun kills the whole connection, not one protocol. | no |
| `NET-03` | network | I | SDU payload is capped at 12288 on TCP. The demuxer processes one whole SDU at a time, so oversized SDUs starve the other mini-protocols. | no |
| `NET-43` | network | I | Byte limits are per *message*, over the chunks fed to the decoder, and the last chunk is allowed to exceed. Per-connection or per-SDU accounting gives no protection. | no |
| `SEL-16` | chainsel | CC | `k` counts blocks, never slots — a 20× error at mainnet parameters, in the direction of an unbounded VolatileDB. | no |
| `STO-33` | storage | V | `olderThanImmTip` compares `BlockNo`, with an EBB carve-out. Getting the field or direction wrong admits ancient re-added blocks without bound. | no |
| `STO-22` | storage | V | The invalid-block cache is bounded only by being pruned on the same slot cutoff as VolatileDB GC. Never pruning it grows it without bound. | no |
| `UTX-04` | utxo | V | `whenFailureFree` stops script evaluation once an earlier `UTXOS` predicate has failed. Always evaluating spends CPU on a transaction that is already invalid. | no |

**Rule.** Never derive an allocation from a declared length. Never treat
validation as an untimed operation. Every one of these limits is a number the
reference node chose; port the number, not your judgement of it — and where the
reference bounds a queue, a budget or a retention set, reproduce the bound even
when nothing in the specification mentions it.

---

## 4. Integer behaviour

Overflow, wraparound and truncation on numbers an attacker picks. `JAVA-TRAPS`
rule 1 already states the general problem (`Word64` is unsigned; Java's `long`
compares differently). These are the places a *peer* supplies the operand.

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `SCR-16` | scripts | CC | The strongest of the class, and the only one that is cheap: decode-time bound at 2^63−1 per field, unbounded accumulation across a block. A `long` sum wraps. | yes |
| `ADR-48` | address | CC | The lenient pointer varint is unchecked wraparound in 64-bit two's complement, applied *before* the range test. `BigInteger` gives `Ptr 0 0 0`; the reference gives `Ptr 0 txIx certIx`. | yes |
| `CBOR-36` | cbor | V | Mint quantities accept only CBOR major types 0 and 1, bounded to `Int64`. A generic `BigInteger` decoder accepts tag-2/3 bignums the node rejects. | no |
| `CBOR-32` | cbor | V | Metadatum integers span exactly −2^64 … 2^64−1. A signed 64-bit model cannot hold the top; an unbounded one accepts bignum forms. | no |
| `FEE-34` | fees | CC | Wire `Coin` is decoded strictly as an unsigned CBOR integer. A negative or bignum amount is a *parse* failure, not a rule failure. | no |
| `FEE-12` | fees | CC | A `TxOut`'s asset quantities decode unsigned; only the mint field's decoder is signed. One shared decoder gets one of the two wrong. | no |
| `FEE-31` | fees | I | Interval parameters are `Ratio Word64` compared by promotion to arbitrary precision — precisely to avoid the cross-multiplication overflow a fixed-width Java comparison would have near `maxBound`. | no |
| `FEE-50` | fees | CC | The size term multiplies a `Word32` by a `Word64` price. Narrowing either operand, or storing the fee in an `int`, overflows on adversarial parameter values. | no |
| `GOV-58` | governance | V | All epoch arithmetic is unchecked `Word64`; `computeDRepExpiry` must yield 18446744073709551612, not 0 and not an exception. Reachable only through governance, so not cheap — but the comparison bug it causes is everywhere. | yes |

**Rule.** Two operations, kept apart. *Bounds are enforced at decode, in the
decoder's own width* — reproduce the exact accept/reject boundary there.
*Arithmetic after decode is unbounded* — `BigInteger`, not `long` — except
where the reference deliberately wraps, in which case wrap in exactly 64 bits
and in exactly the same order relative to the range test. `ADR-48` is the case
that shows the two are not interchangeable: the wrap happens *before* the
bounds check, and computing the true value first gives a different answer.

---

## 5. Protocol abuse

Peer-level misbehaviour, and its mirror. The mirror is the more likely failure
for this project: a stricter implementation disconnects honest peers, loses
connectivity, and eclipses itself without any attacker involved.

Findings whose only failure mode is "you cannot connect at all" are excluded —
that is conformance, not threat, and no adversary is required. What is here is
where a peer's *choices* decide the outcome.

**Peers misbehaving at us**

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `NET-31` | network | I | The outbound side's `TxSubmission2` invariants — acked-too-many, requested-too-many, requested-nothing, wrong blocking mode. These are the anti-abuse checks; omitting them lets a peer drive your FIFO into an inconsistent state. | no |
| `NET-32` | network | I | The symmetric inbound checks: more ids than requested, a transaction that was not requested, a size mismatch. | no |
| `NET-30` | network | I | The announced size is checked to ±32 bytes and a violation is a disconnect plus a score penalty. | no |
| `NET-36` | network | I | Returning more peers than requested is a `PeerSharingProtocolViolation`; the reference server caps its own answers at 10 regardless of the request. | no |
| `NET-43` | network | I | Per-message byte accounting, letting the last chunk finish so "too big" stays distinguishable from "malformed". | no |
| `NET-06` | network | I | Ingress queue overrun tears down the connection. | no |
| `SEL-55` | chainsel | V | The Genesis density rule. Requiring peer1 to be *strictly* denser leaves an adversarial dynamo and objector both alive; including header-less peers disconnects one the reference leaves to the timeouts. | no |
| `SEL-54` | chainsel | V | The LoE trim is a prefix operation on the *applied candidate*. Applying it to the diff suffix leads a syncing node onto an adversarial chain — the exact thing Genesis exists to prevent. | no |
| `STO-36` | storage | CC | The ChainDB does not itself check clock skew; it is a caller precondition, with a known startup gap where a future block already in the VolatileDB reaches initial chain selection. | no |
| `STO-32` | storage | V | Of the three "ignore this block" branches, only the known-invalid one punishes the sender. Collapsing them changes peer punishment. | no |
| `STO-22` | storage | V | An invalid block forgotten by GC and resent is fully re-validated and can re-trigger punishment. | no |
| `MEM-35` | mempool | V | Transactions from remote peers have `isValid` forced to `True` and a phase-2 failure is re-admitted with `isValid = False` so the block can take the collateral. Rejecting instead propagates a smaller set than the network and declines to collect. | no |
| `PRA-23` | praos | CC | The opcert KES window is `c0 <= kp < c0 + maxKESEvo` with the genesis `maxKESEvolutions` (62), not the scheme's `totalPeriodsKES` (64). A `<=` in the upper check accepts an expired key. | yes |

**Us eclipsing ourselves**

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `NET-24` | network | I | The `MsgAwaitReply` timeout is *randomised* in [601, 911] s specifically to de-synchronise mass disconnects during empty-slot streaks, and is absent entirely for a trusted peer. A fixed timeout, or applying the 10 s `CanAwait` limit after `MsgAwaitReply`, disconnects every peer that is simply at the tip. | no |
| `NET-49` | network | I | The peer's keep-alive responder starts on traffic to *any* on-demand protocol and then holds a 97 s deadline. Treating keep-alive as optional kills every connection 97 s in — reliably enough to be diagnosed as network flakiness. | no |
| `NET-33` | network | I | Blocking `TxSubmission2` states have no timeout at all. Timing them out disconnects quiet-but-honest leaf nodes. | no |
| `NET-26` | network | I | BlockFetch streaming allows 2,500,000 bytes; applying the 65535 idle limit to `MsgBlock` disconnects on every mainnet block. | no |
| `NET-47` | network | I | 60 s TIME-WAIT after your own clean shutdown. Reconnecting from the same port looks like a ban. | no |
| `NET-22` | network | CC | The header era-index table and the block era-tag table differ by one for every Shelley-and-later era. Get it wrong and you fail header validation on honest peers and disconnect them. | yes |
| `SEL-60` | chainsel | V | Intersection points are offered only from the current fragment, at Fibonacci offsets, at most `k` deep. Offering the whole ImmutableDB keeps peers you can never follow; disconnecting below `k` drops honest peers legitimately behind. | no |
| `SEL-20` | chainsel | V | Envelope checks run blockNo → slotNo → prevHash → checkpoints → era-specific, short-circuiting. A different order surfaces a different error and therefore a different punishment. | no |
| `SEL-61` | chainsel | V | A wrong-era header fails twice, in two layers, with two error types. Collapsing them misclassifies. | no |
| `MEM-14` | mempool | I | A hard mempool timeout with no representable soft error throws and kills the connection; the graceful downgrade is conditional on *both* caller identity and era support. | no |

**Rule.** Timeouts and limits are protocol, not policy. Port every constant,
including the randomisation and including the cases where the reference has *no*
limit — an absent timeout is as load-bearing as a present one. And keep error
*classification* faithful even where the accept/reject verdict is identical,
because the classification is what decides whether a peer is punished.

---

## 6. Economic asymmetry

Cheap to produce, expensive to validate. Every finding here is a place where the
Haskell node has already priced the asymmetry, and a port that prices it
differently either subsidises the attacker or overcharges honest users.

| ID | Domain | Sev | Why | Vector |
|---|---|---|---|---|
| `MEM-12` | mempool | I | The canonical case, and the only one in the catalogue with named incidents behind it: validation *time* is the scarce resource, it is not priced by fees, and the only defence is the timeout budget. | no |
| `FEE-35` | fees | CC | Conway's reference-script fee is tiered and grows exponentially — 1.2× per 25,600 bytes — precisely because reference scripts were cheap to include and expensive to serve. Flooring per tier instead of once at the end underprices. | yes |
| `FEE-37` | fees | CC | The per-block reference-script cap that the tiering sits beside. | no |
| `FEE-38` | fees | V | `txNonDistinctRefScriptsSize` deliberately does **not** deduplicate by script hash. A "smarter" deduplicated total is systematically lower and accepts underpaid transactions. | no |
| `SCR-41` | scripts | CC | The same rule from the scripts side, plus the PV 10 → 11 change in block-level accumulation. | yes |
| `MEM-11` | mempool | V | Nothing checks the assembled block's body size after the fact; the capacity estimate is the only defence. Without the drop-on-failure path a margin bug re-forges the same invalid block at every leadership slot. | no |

Also economic, listed under their primary class: `SCR-16` (attacker-chosen work
budget), `FEE-08` and `FEE-09` (blob-size caps), `MEM-24` (N peers, N
validations), `UTX-04` (do not run scripts on an already-doomed transaction),
`CBOR-49` (two bytes buy you a different tx id), `FEE-03` and `FEE-47` (the
sender's framing sets the min-ada price), `SCR-49` (a small script, unbounded
depth).

**Rule.** Where the reference charges for something, charge for exactly the same
thing by exactly the same measure — including where the measure is deliberately
crude, deliberately double-counting, or deliberately not deduplicated. Every
"improvement" to a cost formula is a discount to whoever is trying to exhaust
you.

---

## Reachable versus incidental

Of the 142 findings an adversarial keyword sweep flags, **86 are not attack
surface**. They are worth stating individually, because the value of this index
is in what it removes.

**Not reachable because nothing outside chooses the input.** The largest group.
`RWD-08`, `RWD-10`, `RWD-40`, `RWD-45`, `RWD-49`, `PRA-02`, `PRA-03`, `PRA-44`
are the highest-severity arithmetic in the catalogue — exact rationals, the
34-digit fixed point, the leader threshold — and every one of them is
consensus-critical without being attackable. An attacker does not choose the
stake distribution, the reserves, or the epoch nonce. They belong to
`JAVA-TRAPS` rules 2, 3 and 4, and putting them in a threat index would only
dilute it. `SCR-26` (slot → POSIX truncation) is arguably an exception, since a
script author picks the boundary, but the exploit requires you to have written
the script whose verdict flips, which is a much narrower claim than the entry
supports.

**Not reachable because the input is the operator's.** The whole of `CFG-*`
except one. `CFG-12`, `CFG-13`, `CFG-36`, `CFG-38`, `CFG-39`, `CFG-40`,
`CFG-44`, `CFG-51`, `CFG-56`, `HFK-44`, `HFK-55` describe config and genesis
parsing. `CFG-33` — genesis hash checking is opt-in, so a swapped genesis file
with the hash key removed is undetected — reads as the most alarming finding in
the catalogue and is genuinely a security property, but its threat model is *an
attacker who already has write access to your config directory*. That is a real
concern and a different document. Naming it here without naming the
precondition would be misleading.

**Not reachable because the storage layer is local.** `STO-01`, `STO-07`,
`STO-08`, `STO-09`, `STO-14`, `STO-18`, `STO-20`, `STO-23`, `STO-26`, `STO-28`,
`STO-29`, `STO-31`, `STO-34`, `STO-38`, `STO-41`, `STO-42`, `STO-43` are
byte-for-byte crash-recovery conformance. They matter — a node that cannot
recover is a node that is down — but the input is your own disk after your own
crash, not a peer's bytes. `STO-22`, `STO-32`, `STO-33` and `STO-36` are the
four that *are* reachable, and they are in classes 3 and 5 above.

**Not reachable because it is a client-facing encoding.** `SCR-62`, `SCR-07`,
`UTX-38`, `GOV-69`, `GOV-55`, `HFK-59`, `SEL-25`, `SEL-32`, `SEL-34`, `SEL-35`,
`SEL-47`, `CBOR-89`, `NET-07`, `NET-34`, `UTX-62`. Predicate-failure tags,
node-to-client shapes, on-disk formats. Getting these wrong breaks wallets and
conformance harnesses. It does not break consensus and it gives an attacker
nothing.

**Not reachable because the code path does not exist.** `CBOR-50` is the clean
example and the reason this section exists. It documents chunked allocation to
defeat a length-driven OOM — textbook adversarial language, `COSMETIC` severity
— and its own `appliesTo` says *"no ledger wire type — general implementation
guidance only"*; `decodeVector` has no callers in the ledger. The **rule** it
states (never pre-allocate from a CBOR length header) is essential and appears
in class 3. The **finding** is not an attack surface, and listing it as one
would be padding. `PRA-52` is the same shape: a division-by-zero branch that
`assertBoundedNatural` makes unreachable by construction. `ADR-38` is stronger
still — it is a `REFUTED` claim, recorded specifically so the leniency is not
reimplemented, and it appears in adversarial keyword scans purely because it
discusses one. `CBOR-45` likewise refutes a blanket duplicate rule; it prevents
a divergence rather than describing one.

**Reachable but the attacker pays more than we do.** Worth separating, because
"possible" and "worth doing" are different. `GOV-50` (`ppuWellFormed`'s no-zero
list) and `SCR-11` (extra cost-model parameters) are both reachable only through
a governance action, which costs the `govActionDeposit`. `GOV-58`'s epoch
wraparound needs a `govActionLifetime` near 2^32 to be *enacted*. These are in
the index where they belong, flagged as expensive. `FEE-31`'s overflow near
`maxBound :: Word64` is cheaper — a parameter-change proposal is checked by
`ppuWellFormed` at submission, so the comparison runs whether or not the
proposal ever enacts — but it still costs a deposit.

**Reachable and costs the attacker nothing, and we should say when that is also
true of the defence.** `CBOR-32`, `CBOR-36`, `FEE-12` and `FEE-34` all describe
decoders that reject bignums or negative integers. An attacker sending one gets
a decode failure from the reference node and, if you use a generic `BigInteger`
decoder, an *acceptance* from yours — but only up to the point where the value
fails a subsequent rule. In most of these the transaction is rejected either
way, and the divergence is confined to *which* failure is reported and at what
altitude. That is a real conformance requirement and a weak attack. They are
listed under class 4 at their true weight, not inflated to the top.

**Finally, the ones we would not have found by looking.** The 50 reachable
findings the scan misses are not marginal. `CBOR-21` — hash the bytes as
received — is the most consequential entry in this whole index and contains no
adversarial vocabulary at all; nor do `SCR-05`, `PRA-29` or `CBOR-04`.
`CBOR-18`, the sharpest single accept-versus-reject in the catalogue, is
invisible to the scan because it is written up as a note about `Data.Sequence`.
`SEL-02`, `CBOR-62` and `ADR-51` are the same story. The lesson is that this
codebase does not describe its attack surface in the vocabulary of attacks; it
describes it in the vocabulary of encoding.

---

## What this index does not cover

**Everything the catalogue never looked at.** This is a re-cut, not a sweep. The
concurrent `sweep-ledger.md` and `sweep-consensus-network.md` are reading the
Haskell from the attacker's side for the first time; anything they find is by
definition outside this file. If those files exist by the time you read this,
read them first for *new* surface and this one for *known* surface.

**Container-level acceptance rules.** `ADR-54` says it outright: `ADR-10`
establishes that an `AccountAddress` key is decoded strictly, and says nothing
about the withdrawal *map* that holds them. Whether a duplicate-key withdrawal
map is rejected, last-wins, or version-gated is a real malformed-input case with
a real reference answer, and it is not answered anywhere in the catalogue. The
same gap probably exists for several other `Map`-shaped body fields. A further
pass should enumerate every `Map` and `Set` on the wire and resolve each against
`CBOR-04` and `CBOR-84` explicitly rather than by inheritance.

**Plutus itself.** The catalogue covers the *ledger's* view of scripts — the
context translation, the cost models, the integrity hash, the ExUnits accounting.
It does not cover the evaluator: builtin semantics, the CEK machine's own budget
accounting, deserialisation of `Data` beyond `CBOR-93`, or the behaviour of any
builtin on adversarial arguments. That is the single largest untouched attacker
surface in the node and it is not in scope for any of the fourteen files.

**The VRF and KES primitives.** `ADR-33` establishes the Ed25519 acceptance
profile in detail. There is no equivalent finding for the VRF verifier's
acceptance set, nor for KES verification beyond the period bound (`PRA-23`,
`ADR-38`). A malleable-input analysis of the libsodium VRF fork — which *is* a
fork, unlike Ed25519 — has not been done.

**Concurrency.** Nothing in the catalogue examines what an attacker gets by
racing two code paths: the mempool sync against the forging loop, the ChainDB
GC against an open iterator (`STO-38` describes the race but only as a
correctness note), or the LedgerDB snapshot against chain selection. Java's
memory model differs from GHC's and the reference relies on STM invariants that
have no direct Java equivalent.

**Quantitative limits.** Several network constants carry a `⚠` in the catalogue
— `NET-24`, `NET-26`, `NET-33`, `NET-43` all say *"unconfirmed against
ouroboros-network 1.2; read from the 1.1.0.0 tip"*. Class 3 and class 5 rest on
those numbers. They should be re-read against the pinned revision before any
vector is written from them.

**Cost, quantified.** This file says "cheap" and "expensive" and does not put
numbers on either. A worthwhile further pass would price the top of class 6:
what does it actually cost, in lovelace, to construct a transaction that
maximises validation time under `MEM-12`'s budget, or to fill a block's
reference-script tiers under `FEE-35`? Those two numbers would tell you whether
the reference node's chosen constants are the right ones, which is a question
this catalogue has never asked.
