---
type: ADR
title: "ADR-0002: Build our own CBOR, networking, and storage"
---

# ADR-0002: Build our own CBOR, networking, and storage

- **Status:** Accepted
- **Date:** 2026-06-07
- **Related:** [crypto policy](../research/crypto/vrf-kes.md), rule 10

## Context

Rule 10: "no external tools other than cryptography libraries; never build our
own crypto." This is a deliberate footprint + control decision — every non-crypto
runtime dependency is a liability for a lean node.

## Decision

We will implement **CBOR, the Ouroboros networking/mux layer, and the on-disk
storage engine ourselves**. The only runtime dependencies are crypto:
BouncyCastle (pure-JVM) and the libsodium VRF fork via FFM. JUnit 5 + jqwik are
**test-only** dependencies.

## Consequences

- Full control over canonical CBOR (Cardano hashes depend on byte-exact, and on
  *preserving original bytes* under tag 24 — a library would fight us here).
- We own the mmap/off-heap storage tuning that delivers the small footprint.
- More code to write and test — mitigated by TDD + the CDDL conformance corpus.

## Alternatives considered

- A CBOR library (jackson-dataformat-cbor, cbor-java) — rejected: canonical form
  + original-byte preservation + zero-copy over `MemorySegment` are easier to get
  exactly right in-house, and rule 10 forbids non-crypto runtime deps.
- LMDB for the UTxO store — rejected for the same rule-10 reason; we build an
  mmap/FFM backing store instead.
