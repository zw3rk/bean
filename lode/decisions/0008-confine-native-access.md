---
type: ADR
title: "ADR-0008: Confine native access to a `crypto-ffi-sodium` leaf module"
---

# ADR-0008: Confine native access to a `crypto-ffi-sodium` leaf module

- **Status:** Accepted (implemented — see Update)
- **Date:** 2026-06-10
- **Related:** [ADR-0003](0003-ffm-for-libsodium-vrf.md) (VRF via libsodium through FFM),
  [ADR-0009](0009-extract-consensus-module.md) (the synergistic consensus split),
  execution plan [../plan/module-boundaries-refactor.md](../plan/module-boundaries-refactor.md),
  audit [../audit-2026-06-10.md](../audit-2026-06-10.md)

> **Update (implemented).** The `crypto-ffi-sodium` leaf exists and holds the only
> native-downcall code (`SodiumVrf`, plus `Bls12381`; `SchnorrBip340Native` was later REMOVED
> along with its fixed FFM bug — L-06 — so no current native downcall depends on it); `crypto`
> is pure-JVM; the blanket `--enable-native-access=ALL-UNNAMED` is gone from the
> convention plugin. Decision items 1–3 are done. In the retained zw3rk repository the allow-list
> contains `crypto-ffi-sodium`, `plutus-uplc`, `storage`, `node-app`, `node-diagnostics`, and
> `benchmark`; owner-specific native checks now live in the real downstream repositories.
> **Item 4 is done, but not where this said it was:** the gate is
> `scripts/check-native-access.sh`, and it fails the build if `--enable-native-access` appears
> outside the allow-list {crypto-ffi-sodium, plutus-uplc, storage, node-app, node-diagnostics,
> benchmark} or blanket in buildSrc. It is **not** run by `make verify-rules` — no such target
> exists here; see the correction below.

> **Update (2026-09-16) — what this ADR's enforcement actually is.** Two of the four Decision
> items are checked mechanically, one is checked only in part, and the `make verify-rules`
> wrapper named above has not existed since 2026-08-02. Corrected, item by item:
>
> - **Where the gate runs.** `scripts/check-native-access.sh` is invoked by `make policy-check`
>   (`Makefile:112`), and its self-test `scripts/test/native-access-check-test.sh` by
>   `make boundary-check` (`Makefile:74`); `policy-check` also runs in CI
>   (`.github/workflows/ci.yml:46-49`). There is no `verify-rules` target in this repository —
>   split commit `ee45c36b1` (2026-08-02, *refactor(split): retain only zw3rk node source*)
>   deleted it along with the rest of the pre-split governance aggregate
>   (`ee45c36b1^:Makefile:765`), and `scripts/tech-debt-check.sh:6-7` records the same absence.
>   [ADR-0009](0009-extract-consensus-module.md)'s companion gate went with it and is **not**
>   restored; this one survived. Read every remaining `make verify-rules` in these decisions as
>   "the check named next to it, run from `policy-check`" — or, for ADR-0009, as nothing at all.
> - **What the gate proves (items 2-4, build-file half).** It reads build files only: scan (1)
>   rejects a blanket grant in the `buildSrc` convention plugins, scan (2) rejects the flag on any
>   tracked `*/build.gradle.kts` outside the six-module allow-list
>   (`scripts/check-native-access.sh:17`, scans at `:46` and `:68`). Both scan `git ls-files`
>   output and abort rather than pass when the listing fails. This catches a module that *asks*
>   for native access.
> - **What it did NOT prove.** Until 2026-09-16 the checker never read a Java source, so a module
>   that simply wrote a `Linker`/`SymbolLookup` downcall without adding the flag tripped nothing.
>   Decision item 2 — "`crypto` becomes **pure JVM**" — was therefore convention plus review, not
>   a check. The gap was real, not theoretical: the ArchUnit rule that once claimed to enforce
>   this imported zero classes under the Java 25 toolchain and passed over an empty set
>   (`config/architecture/crypto-sodium-consumers.txt:4-8`).
> - **What closes it (landing as this update was written).** A source-side scan (3) is present in
>   the working tree at `scripts/check-native-access.sh:102-146`: no tracked `*.java` outside
>   {allow-list + `node-diffusion`} may name `java.lang.foreign.Linker`, `SymbolLookup`,
>   `System.load` or `System.loadLibrary`. It was **uncommitted** at the time of writing — verify
>   it is in `HEAD` before relying on this bullet. Independently of it, the consumer set of the
>   native package is pinned both ways by `ArchitectureTest`
>   (`node-app/src/test/java/com/zw3rk/bean/node/ArchitectureTest.java:137-193`) against
>   `config/architecture/crypto-sodium-consumers.txt`: adding a consumer is a reviewable edit and
>   a stale entry fails.
> - **The blind spot both of those share.** The manifest rule keys on the package prefix
>   `com.zw3rk.bean.crypto.sodium.` (`ArchitectureTest.java:59`), not on the module. A type
>   that lives in `crypto-ffi-sodium` under a *different* package is invisible to it — which was
>   exactly the state of `BlsVote` until the deviation below was closed. The blind spot itself
>   remains: the rule still keys on the package, so a future type placed outside it would again be
>   invisible. What changed is that no such type exists any more.

> **Deviation from Decision item 1 (recorded 2026-09-16) — `BlsVote` was in the wrong package.
> CLOSED the same day (T9/F5c).** Item 1 specifies package `com.zw3rk.bean.crypto.sodium` for
> the native leaf; `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:17`
> declared `package com.zw3rk.bean.crypto;`, so two modules contributed one package. The two
> harms were (a) a split package, which blocks a JPMS module descriptor and makes the owning module
> unguessable from the fully-qualified name, and (b) a native-reaching type sitting outside the
> `…crypto.sodium.` prefix the consumer manifest rule scans.
>
> **How it was closed.** The type was split along the line the harm actually followed — `BlsVote`
> made *no* native call itself; all of its curve arithmetic went through `Bls12381`. The blst-backed
> half is now `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/SodiumBlsVote.java`,
> in the package item 1 names, implementing the `BlsVote.Backend` interface; the pure-JVM half — the
> sizes, the `PopDst` tag selection and the `cardano.bean.leios.pop.dst` flip switch, the seed and
> pool-id scalar derivations, the Fait-Accompli index scalar, and the malformed-input rejections —
> is `crypto/src/main/java/com/zw3rk/bean/crypto/BlsVote.java`, a latched facade of the same
> shape as `Ed25519` and `Blake2b`. `crypto-ffi-sodium` now declares nothing in
> `com.zw3rk.bean.crypto`, main or test: the split package is gone in both directions, and
> every call site keeps the name it already used.
>
> The sibling seam landed with it: `crypto/src/main/java/com/zw3rk/bean/crypto/Vrf.java` does
> the same for the Praos VRF over `SodiumVrfBackend`. Both differ from `Ed25519`/`Blake2b` in one
> respect only — `:crypto` has no pure-JVM implementation to default to (rule 10 forbids rolling
> one), so the default is a `java.util.ServiceLoader` *discovery* of a provider rather than a
> fallback implementation, and the unarmed state throws with an actionable message instead of
> degrading. An explicit `setBackend` before first use pre-empts discovery; after first use the
> backend is latched exactly as the other two are.
>
> **What moved as a result.** `consensus` main no longer names `com.zw3rk.bean.crypto.sodium`
> at all and has been removed from `config/architecture/crypto-sodium-consumers.txt`; its
> `build.gradle.kts` demotes the native module to `runtimeOnly` (plus `testImplementation`, for
> `LeiosVoteBlsTest`'s raw-primitive comparison). `consensus/src/test/java/com/zw3rk/bean/
> consensus/VrfSeamWithoutNativeLibraryTest.java` drives the production leadership predicate on a
> fake VRF in a classloader with `crypto-ffi-sodium` removed — the thing that was impossible before.
> The ADR-0037 entry **ADR8-DEV-1** is retired accordingly.

## Context

The Foreign Function & Memory (FFM) surface — native `dlopen`/downcalls into the
IOG libsodium fork for the Praos VRF (ADR-0003) — is the one place that
concentrates JVM-crash and memory-safety risk, and the one place that needs
`--enable-native-access`. The original module design (CLAUDE.md) confined it to
two leaf modules so that (a) `--enable-native-access` is granted *narrowly*, (b)
native-safety review has a small, fixed surface, and (c) the flag's presence on a
module is a meaningful signal that "this module touches native code."

That boundary has eroded:

- The planned `crypto-spi` / `crypto-bc` / `crypto-ffi-sodium` / `crypto-kes`
  split collapsed into a single `crypto` module, so `SodiumVrf` now shares a
  module with pure-JVM crypto (Ed25519, Blake2b, BLS12-381, secp256k1, Schnorr,
  Sum6KES). Every module that depends on `crypto` (network-protocols,
  ledger-conway, plutus-uplc, bean-wallet, …) transitively pulls the native
  dependency.
- `--enable-native-access=ALL-UNNAMED` is set in the **buildSrc convention
  plugin** (`cardano-bean.java-conventions.gradle.kts`), i.e. it is granted to
  *every* module's JVM, not to a confined leaf.

CLAUDE.md still asserted *"Only `crypto-ffi-sodium` and `storage` touch native
code (confines `--enable-native-access`)"* — a claim that was simply false
(`crypto-ffi-sodium` no longer existed). This ADR records the decision to make
that statement true again.

Verified facts (read-only, re-runnable — see the plan's *Verified findings*):

- **Exactly one file does native downcalls:** `crypto/.../SodiumVrf.java`
  (`Linker`/`SymbolLookup`/`crypto_vrf_*`). `Blake2b.java` only *accepts* a
  `MemorySegment` argument for zero-copy hashing over BouncyCastle — no `dlopen`,
  so it does **not** require `--enable-native-access`. Everything else in `crypto`
  is pure JVM (BouncyCastle / our Sum6KES composition).

The crypto-policy (rule 10) is unchanged by this ADR: VRF still comes from
libsodium via FFM (ADR-0003); we only relocate *where* that single native module
lives and *who* is granted the flag.

## Decision

We will **re-confine native access to a dedicated `crypto-ffi-sodium` leaf
module** and grant `--enable-native-access` narrowly.

1. Extract a new `crypto-ffi-sodium` module containing only `SodiumVrf` (and its
   FFM bindings + tests), package `com.zw3rk.bean.crypto.sodium`.
2. `crypto` becomes **pure JVM** — no `dlopen`, no `--enable-native-access`.
3. Remove the blanket `--enable-native-access=ALL-UNNAMED` from the convention
   plugin. Grant it only to: `crypto-ffi-sodium` (its test JVM), the application
   module(s) that load the VRF at runtime (`node-app`), and `storage` once it
   mmaps via FFM (ADR-0006).
4. Add a **native-access-scope check** to `make verify-rules` that fails if any
   module other than the allow-list carries the flag — so the boundary is
   mechanically enforced going forward, not merely documented. **(The check exists and is
   enforced; the wrapper does not. It runs from `make policy-check` — `Makefile:112`. See the
   2026-09-16 Update.)**

The native dependency then flows only to the modules that genuinely need the VRF:
after ADR-0009 that is `consensus` (leader election + header validation) and
`node-app` at runtime.

## Consequences

**Positive**
- Native-safety review has a small, fixed surface again (one tiny module).
- Non-consensus modules (`cbor`, `network-mux`, `ledger-conway`, `plutus-uplc`,
  `bean-wallet`) stop compiling against / pulling the native dependency.
- The `--enable-native-access` flag becomes a true signal.
- CLAUDE.md's native-confinement statement becomes accurate.

**Negative / cost**
- One more module; mechanical import churn at the call sites of `SodiumVrf`.
- **Transitional state:** until ADR-0009 moves the VRF users (`HeaderValidator`,
  `LeaderElection`) out of `ledger-conway`, `ledger-conway` depends on
  `crypto-ffi-sodium`. ADR-0009 then removes that dep as a visible win.

**Follow-ups**
- `bean-wallet` should drop its `--enable-native-access` grant if it has no VRF
  use — **coordinate with that team** (bean-wallet is separately maintained).

## Alternatives considered

- **Fix the docs only, leave the structure.** Rejected: abandons the enforced
  boundary that is the entire point; the false claim would just become a true
  claim about a weaker architecture.
- **Package-level split inside `crypto`** (a `crypto.sodium` package, no new
  module). Rejected: package boundaries are convention-only; Gradle enforces the
  dependency direction and the flag scope at the *module* boundary.
- **One shared `native` module for `SodiumVrf` + `storage`'s mmap.** Rejected:
  conflates two unrelated native concerns (VRF vs mmap) into one module and one
  blast radius; they have different dependents and lifecycles.
