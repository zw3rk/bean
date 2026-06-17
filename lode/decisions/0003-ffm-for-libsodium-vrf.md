---
type: ADR
title: "ADR-0003: VRF via the IOG libsodium fork through Java FFM"
---

# ADR-0003: VRF via the IOG libsodium fork through Java FFM

- **Status:** Accepted
- **Date:** 2026-06-07
- **Related:** [vrf-kes](../research/crypto/vrf-kes.md), rule 10

## Context

Cardano Praos uses ECVRF-ED25519-SHA512-Elligator2 (IETF draft-03, 80-byte
proof — StandardCrypto's `PraosVRF`, confirmed against a live node; the 128-byte
draft-13 batch-compat variant is a separate, currently-unused type). No pure-Java
library implements this construction, and rule 10 forbids
rolling our own crypto. The reference implementation lives in IOG's libsodium
fork (`input-output-hk/libsodium`, rev `dbb48cce…`), pinned by `iohk-nix`.

## Decision

We will bind the IOG `libsodium-vrf` fork via the **Foreign Function & Memory
API** (finalized in JDK 22), generating bindings with **jextract**. `flake.nix`
provides the library through `iohkNix.overlays.crypto`. The FFM call surface is
confined to the `crypto-ffi-sodium` module (`--enable-native-access`).

## Consequences

- Byte-identical VRF to the Haskell node (audited construction).
- A native dependency + per-call FFM boundary (~50 ns, negligible vs the crypto).
- Needed only from **M3** (leader election / block production); M1/M2 do not call VRF.

## Alternatives considered

- Standard libsodium / BouncyCastle — rejected: neither implements this VRF.
- JNI — rejected: FFM is faster, type-safe, and needs no C glue (jextract).
