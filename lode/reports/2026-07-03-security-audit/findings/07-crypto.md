---
type: Report
title: "CRYPTO / FFM findings"
---

# CRYPTO / FFM findings

Scope: deep read of every `*.java` under `crypto/src/main/` (`Blake2b`, `Blake2s`, `Sha3`, `Ed25519`,
`Sum6Kes`, `OperationalCert`, `Secp256k1`, `SchnorrBip340`) and `crypto-ffi-sodium/src/main/`
(`SodiumVrf`, `SodiumLibrary`, `SodiumEd25519`, `SodiumBlake2b`, `Bls12381`, `Ed25519BatchNative`,
`SchnorrBip340Native`, `BlsVote`). I also cross-read the production call sites that decide fail-open
vs fail-closed: `node/NativeCrypto`, `node/replay/DalekBatchVerifier`, `plutus/uplc/BuiltinCrypto`,
`consensus/HeaderValidator`, `consensus/TPraosVrf`, `consensus/ForgeLoop` (KES evolution + `synchronized`
contract). Overall the verification paths correctly fail closed and the FFM bindings are tidy
(confined arenas, sizes queried, subgroup checks on BLS uncompress, batch-verify authoritative
re-check on libsodium). The findings below are the residual defects.

---

### [MEDIUM] Hand-rolled BIP340 Schnorr verification equation (rule-10-adjacent) is the wired production verifier
- **ID:** CRYPTO-1
- **Location:** crypto/src/main/java/com/zw3rk/bean/crypto/SchnorrBip340.java:39-96 (challenge tagged-hash, `R = sG + (N-e)·Pk`, x(R)/even-y check); wired at plutus-uplc/.../BuiltinCrypto.java:169
- **Category:** crypto
- **Confidence:** medium
- **Description:** The Plutus `verifySchnorrSecp256k1Signature` builtin (a phase-2, consensus-critical
  operation) routes to `SchnorrBip340.verifyOrThrow`, which does **not** delegate to a vetted Schnorr
  routine — it re-implements the BIP340 verification arithmetic by hand: it forms the tagged
  challenge, computes `R = sumOfTwoMultiplies(G, s, Pk, N-e)`, and checks `x(R) == r` with even-y.
  Only the low-level EC point ops come from BouncyCastle. This is the exact class of "compose the
  scheme ourselves over EC primitives" that rule 10 lists as sanctioned *only* as a documented
  composition (like KES-over-Ed25519), but a signature-verification predicate is far more subtle than
  a Merkle sum: an error in the challenge encoding, the `x(R)==r` mod-p vs mod-n handling, or the
  y-parity branch is a silent mis-verify. A **native** libsecp256k1 Schnorr binding
  (`SchnorrBip340Native`) exists and is the correct byte-identical oracle, but it is **not wired
  anywhere in production** (see CRYPTO-2). So the divergence-prone hand-rolled path is authoritative.
- **Impact:** If the hand-rolled equation diverges from libsecp256k1 on any input (e.g. an edge case
  the CIP vector corpus doesn't cover), a Plutus script's Schnorr check accepts/rejects differently
  from cardano-node → phase-2 divergence → chain split on any tx whose validator calls the builtin.
- **Recommendation:** Migrate the builtin to the native `SchnorrBip340Native` (after fixing CRYPTO-2)
  so the accept set is byte-identical to cardano-node by construction, keeping the BC path only as a
  cross-check. At minimum, run a differential fuzz of `SchnorrBip340` vs libsecp256k1 across random
  keys/messages/signatures (not just the transcribed CIP vectors) and pin it in CI.

### [MEDIUM] SchnorrBip340Native passes a raw 32-byte x-only key where libsecp256k1 expects a parsed `secp256k1_xonly_pubkey` struct
- **ID:** FFM-1
- **Location:** crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/SchnorrBip340Native.java:56-96
- **Category:** crypto | memory-safety
- **Confidence:** medium
- **Description:** `secp256k1_schnorrsig_verify(ctx, sig64, msg32, const secp256k1_xonly_pubkey *pubkey)`
  takes a pointer to a **parsed 64-byte `secp256k1_xonly_pubkey`** struct (produced by
  `secp256k1_xonly_pubkey_parse` from the 32-byte serialized x-only key), not the raw 32 serialized
  bytes. This binding allocates a **32-byte** segment `pkSeg`, copies the raw public key into it, and
  passes it directly as the `pubkey` argument. libsecp256k1 will read 64 bytes of internal-format
  struct from a 32-byte buffer — an **out-of-bounds native read** past the confined segment, and it
  interprets 32 bytes of raw serialized key + 32 bytes of adjacent arena memory as a magnetic-format
  point, so the verify result is undefined (could false-accept or false-reject). The binding is
  currently dormant (nothing in production calls it — see impact), which is the only reason this
  isn't already exploitable. `secp256k1_xonly_pubkey_parse` and the 64-byte struct size are also
  missing from the bound symbols.
- **Impact:** As soon as this native path is wired in (the stated migration target for CRYPTO-1), a
  BIP340 verify over an FFM buffer would OOB-read and mis-verify — a phase-2 consensus split and a
  native memory-safety violation. Today: latent, no runtime impact.
- **Recommendation:** Bind `secp256k1_xonly_pubkey_parse`, allocate a 64-byte `secp256k1_xonly_pubkey`
  segment, parse the 32 serialized bytes into it (fail closed if parse != 1), and pass *that* to
  `schnorrsig_verify`. Add a positive+negative test with a known BIP340 vector before wiring it in.

### [LOW] `Secp256k1.verifyOrThrow` shared utility enforces no low-S / no compact-canonicalization; correctness depends entirely on the single external caller
- **ID:** CRYPTO-2
- **Location:** crypto/src/main/java/com/zw3rk/bean/crypto/Secp256k1.java:64-88 (DER *or* compact path, no s ≤ N/2 check); low-S is enforced only at plutus-uplc/.../BuiltinCrypto.java:150
- **Category:** crypto
- **Confidence:** high
- **Description:** The CLAUDE.md crypto policy says the secp256k1 ECDSA path "enforces canonical
  low-S (s ≤ N/2), matching libsecp256k1 / Cardano." `Secp256k1` itself does **not** — it decodes r,s
  (compact *or* DER) and calls `ECDSASigner.verifySignature` with no low-S gate, and additionally
  *accepts DER-encoded signatures*, which the Plutus builtin must reject (Cardano's builtin is
  compact-64-only). Low-S and the 64-byte/range checks are implemented in the *caller*
  (`BuiltinCrypto.verifyEcdsaSecp256k1`, lines 135-150), so the currently-wired consensus path is
  correct. The defect is that `Secp256k1.verify`/`verifyOrThrow` is a general-purpose public API whose
  name implies a complete, canonical ECDSA verify; a second caller that trusts it (e.g. a future
  witness-verify or tooling path) would silently accept high-S / DER-malleable signatures.
- **Impact:** No consensus impact today (sole caller compensates). Malleability/foot-gun risk if the
  utility is reused without re-deriving the low-S + compact-only rules.
- **Recommendation:** Either fold the low-S + compact-only enforcement into `Secp256k1` (and have
  `BuiltinCrypto` rely on it), or rename/Javadoc the method to make explicit that it performs a bare
  ECDSA verify with no canonicalization and must not be used on a consensus path directly.

### [LOW] KES on-disk `kes.skey` is loaded at period 0 and never rewritten as the in-memory key evolves — no forward security across a process restart
- **ID:** CRYPTO-3
- **Location:** crypto/src/main/java/com/zw3rk/bean/crypto/Sum6Kes.java:36-42 (documented); consensus/.../ForgeLoop.java:221-222,543-545 (evolves in memory only); node-app/.../forge/PoolKeys.java:54 (loads at period 0)
- **Category:** crypto
- **Confidence:** high
- **Description:** In-memory KES evolution (`ForgeLoop.evolveKesTo` → `Sum6Kes.update`) correctly
  zeroizes spent subtrees for forward security *within a run*, but the on-disk `kes.skey` always holds
  the period-0 key and is never re-serialized/re-written as periods advance. After any producer
  restart the key is reloaded at period 0 — i.e. the full un-evolved secret persists on disk for the
  whole KES-key lifetime. Forward security (the point of KES: an attacker who compromises the node at
  period t cannot forge blocks for periods < t) is therefore only a per-process property; a disk
  disclosure recovers *all* periods. The code documents this and defers to an operator rotation
  runbook, so it is a known gap rather than a silent one.
- **Impact:** Disk/backup compromise of `kes.skey` lets an attacker forge blocks for any past period
  in the key's window (equivocation), which forward-secure KES is specifically designed to prevent.
- **Recommendation:** Persist the evolved key (re-serialize on evolution, or store the current period
  and evolve-forward on load) and shred the period-0 file, or at minimum surface this prominently in
  the SPO runbook as an operational requirement. Long-term: the mlocked/off-heap KES storage tracked
  as CRY-7.

### [LOW] KES secret material lives on the GC heap; in-place `Arrays.fill` cannot reach GC-relocated copies
- **ID:** CRYPTO-4
- **Location:** crypto/src/main/java/com/zw3rk/bean/crypto/Sum6Kes.java:38-40, 284-291 (`zeroize`); Ed25519 secret-key `byte[]` throughout
- **Category:** crypto
- **Confidence:** high
- **Description:** KES leaf secret keys, right-subtree seeds, and Ed25519 signing seeds are plain
  Java `byte[]` on the managed heap. `zeroize`/`Arrays.fill` wipe the *current* array, but a moving
  GC may have already relocated the object, leaving one or more stale copies of the secret in
  reclaimed-but-not-overwritten heap regions that the fill cannot reach. This is explicitly
  acknowledged in the class Javadoc (the residual gap vs cardano-base's mlocked memory). Same class
  of issue for the VRF/Ed25519 secret-key `byte[]` returned by `SodiumVrf.KeyPair` and held by
  `PoolKeys`.
- **Impact:** A heap dump / memory disclosure of a running producer could recover KES/Ed25519/VRF
  secret key bytes despite the zeroization, weakening the forward-security and key-confidentiality
  guarantees.
- **Recommendation:** Move KES/DSIGN/VRF secret material to a zeroizable off-heap `MemorySegment`
  (the CRY-7 hardening already tracked), or at least keep the secret arrays in long-lived,
  non-relocating buffers. Low priority given the documented tracking.

### [INFO] `OperationalCert` compact constructor NPEs on a null `coldSignature` (validation asymmetry)
- **ID:** CRYPTO-5
- **Location:** crypto/src/main/java/com/zw3rk/bean/crypto/OperationalCert.java:40-48
- **Category:** error-handling
- **Confidence:** high
- **Description:** The compact constructor validates `hotKesVKey` (null/length check with a clear
  message) but then does `coldSignature = coldSignature.clone()` with no null guard, so constructing
  with a null signature throws a bare `NullPointerException` instead of a descriptive
  `IllegalArgumentException`. Not a security hole (an opcert with a null signature would fail `verify`
  anyway), just an inconsistent, less-diagnosable failure at a CBOR-decode boundary.
- **Impact:** Unhelpful exception on malformed input; no correctness/consensus impact.
- **Recommendation:** Null-check `coldSignature` in the compact constructor with the same style as
  `hotKesVKey`.

---

## Notes / things that looked OK

- **VRF fail-closed (SodiumVrf):** `verify` returns `Optional` only on `rc == 0` and hands back the
  certified output; the consensus caller (`HeaderValidator:159-166`, `TPraosVrf:101-107`) re-derives
  leader/nonce from that certified output and `Arrays.equals`-checks it against the header's claimed
  output — no fail-open, no proof-vs-output confusion. Native sizes are queried and pinned
  (`requireSize`, proof 80B / output 64B), so an ABI mismatch aborts at class-init.
- **Ed25519 accept-set (CRY-1):** the live follow/forge/relay entry points (`FullNodeMain`, `Main`,
  `ForgeServeMain`, `LocalNodeMain`) all call `requireLibsodiumEd25519()` (fail *loudly* if libsodium
  is missing, refusing the divergent BouncyCastle-cofactored path). Best-effort `install…` is used
  only on settled-history replay/tools, which is acceptable per the CRY-1 analysis.
- **Ed25519 batch (DalekBatchVerifier / Ed25519BatchNative):** correctly scoped to settled history;
  libsodium stays authoritative — a batch *accept* on torsion-free settled input is taken, any batch
  *reject* or malformed element defers to the per-signature libsodium verify. So the batch can only
  speed up an accept, never flip an answer. Length-checked per element; overflow-safe `(long)` size
  math on the arena allocations.
- **BLS12-381 (Bls12381 / BlsVote):** `g1/g2Uncompress` do the explicit `blst_p1_in_g1`/`p2_in_g2`
  subgroup check that blst's encoding check omits, and `BlsVote.validG1/validG2` additionally reject
  the identity before any pairing/aggregation, so rogue small-subgroup/identity points can't be
  smuggled in. Every FFM op uses its own confined `Arena` and `invokeExact`; input lengths are
  checked (`bytesIn`, `fp12`); scalars are reduced mod r. Pairing/verify results are booleans from
  blst (`finalVerify`), no fail-open. All compares are over public data.
- **KES concurrency:** `ForgeLoop.forgeSlot` and `warmKesKey` are `synchronized` on the same monitor,
  `kesKey`/`kesKeyPeriod` are `volatile`, and evolution is monotonic — the in-place zeroization of
  spent subtrees during `update` is safe (no other thread reads the mutated key). The `Sum6Kes`
  record accessors return internal refs but the doc warns callers, and the sole mutator is guarded.
- **Sum6Kes.verify:** length/period bounds checked up front; the vk-hash chain compare uses
  `Arrays.equals` over *public* verification keys (no secret-dependent timing).
- **SodiumEd25519 / SodiumBlake2b scratch arenas:** the per-thread `ThreadLocal<Scratch>` confined
  arenas are never shared across threads (each pool thread gets its own), so no cross-thread arena
  access; they intentionally outlive per-call scope for throughput and are bounded (a few small
  buffers per worker). `SodiumEd25519.verify` fails closed (`return false`) on any native throw.
- **Hash primitives (Blake2b/Blake2s/Sha3):** all delegate to BouncyCastle (rule 10); the pluggable
  libsodium Blake2b backend is byte-identical and only swapped for speed. `copyIn` uses
  `Math.max(1, len)` to dodge the zero-length `allocate(0)` rejection with a correct 0-length copy.
- **SodiumLibrary loader:** resolves an absolute path from a system property or the `*_LIBRARY_PATH`
  env vars (attacker cannot influence these in the trust model); no injection surface beyond the
  operator's own environment.
