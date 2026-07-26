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
> native-downcall code (`SodiumVrf`, plus `Bls12381` + `SchnorrBip340Native`); `crypto`
> is pure-JVM; the blanket `--enable-native-access=ALL-UNNAMED` is gone from the
> convention plugin. Decision items 1–3 are done — with the allow-list now also
> including `plutus-uplc` (it uses blst via `crypto-ffi-sodium` for BLS12-381),
> `benchmark`, `bean-wallet`, `bean-index`, `relay-runtime`, `relay-app`, and the
> two isolated CUT-04 external-consumer native-smoke fixtures, beyond the
> `crypto-ffi-sodium`/`node-app`/`storage` named below.
> **Item 4 is now done too:** `make verify-rules` runs `native-access-check`
> (`scripts/check-native-access.sh`) — it fails the build if `--enable-native-access`
> appears outside the allow-list {crypto-ffi-sodium, plutus-uplc, storage, node-app,
> benchmark, bean-wallet, bean-index, relay-runtime, relay-app,
> architecture-tests/external-consumer-kalxas,
> architecture-tests/external-consumer-bitgongjakso} or blanket in buildSrc.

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
   mechanically enforced going forward, not merely documented.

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
