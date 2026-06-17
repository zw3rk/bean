---
type: Research
title: "CBOR — the subset we implement"
---

# CBOR — the subset we implement

We build our own CBOR (rule 10; [ADR-0002](../../decisions/0002-build-own-cbor-network-storage.md)).
Reference: RFC 8949. Cardano needs **canonical** CBOR plus a few specifics.

## Major types we must handle

- 0/1 unsigned/negative int (incl. 64-bit; bignum via tags 2/3 for overflow).
- 2 byte string, 3 text string (definite + indefinite).
- 4 array, 5 map (definite + indefinite).
- 6 tag (see below).
- 7 simple/float (false/true/null/undefined; float16/32/64).

## Canonical-encoding rules (Cardano)

- **Shortest-form** integer/length heads.
- **Definite length by default**; map keys **sorted by their encoded bytes**
  (not semantic value). `CanonicalEncoder` enforces this; round-trip identity is
  a property-test invariant.
- `seq<x>` uses **indefinite** arrays for ≥24 elements (block tx lists hit this).

## Tags we must support

- **24** — CBOR-in-CBOR: `#6.24(bstr .cbor X)`. **Preserve the original bytes**:
  block/header hashes are computed over the wrapped bytes, never a re-encoding.
  `CborReader.readCborInCbor()` returns the inner `MemorySegment` slice.
- **30** — rational / `unit_interval`.
- **258** — `set<x>` (an array with set semantics). Legacy untagged arrays must
  still decode; reject duplicates where the rule forbids them.
- **2 / 3** — positive / negative bignum.

## Design (target)

- Hot path: streaming `CborReader`/`CborWriter` over `MemorySegment`, zero-copy
  slices for byte strings, **no boxing** (primitive `long`).
- Cold path: a sealed `CborValue` tree for config, diagnostics, error reporting.

## Tests

- Positive: RFC 8949 examples; the Conway CDDL corpus (see
  [cddl-sources](cddl-sources.md)); canonical map ordering; tags 24/30/258;
  indefinite arrays.
- Negative: non-canonical integer heads (strict mode), truncated input,
  duplicate map keys, definite-length mismatch.
