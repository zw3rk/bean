---
type: Research
title: "CBOR integer decode leniency — bean accepts non-canonical integers (the chain does)"
---

# CBOR integer decode leniency — bean accepts non-canonical integers (the chain does)

> **Decision (2026-06-12):** `CborReader` **decodes** integer arguments leniently — it
> accepts non-minimal ("non-canonical") encodings — while `CborWriter` still **encodes**
> canonically (shortest form). This matches Cardano's wire decoder (Haskell `cborg`
> `decodeFull`), which encodes canonically but never *rejects* a non-minimal integer on
> decode. See also the project memory `conway-decode-leniency` (the standing directive:
> *match the ledger's leniency, not the strict CDDL/RFC; loosen over-strict decode, don't
> assume the chain is wrong*).

## The example that forced it — PreProd block at slot 125238426

During the van Rossem cross-fork soak ([../../runbooks/preprod-vanrossem-fork-soak.md])
bean caught up from the e293 PV10 snapshot and then **wedged** at slot 125238393, looping
forever (1386 reconnects) on:

```
block-fetch returned a corrupt block at
Point(slot=125238426, hash=7c88a31a6481ed14a5a3995463c5f8fdb51684771f042ed5caf0d20a3f4f7617)
on all 3 attempts: non-canonical integer: 32-bit argument fits in 16 bits
```

bean's `CborReader.readArgument` threw on a `major-type-0` integer encoded with a **4-byte
argument** (`0x1a XX XX XX XX`) whose value fits in 16 bits — e.g. `1a 00 00 04 d2` for
1234, where the minimal form is the 2-byte `19 04 d2`. **The stock cardano-node oracle on
the same chain was at slot 125557398 — far past 125238426 — so it accepted the block.**
The block is valid; bean's rejection was the bug.

## What CBOR the network accepts that a *strict* decoder rejects

CBOR encodes an unsigned integer as an initial byte (major type 0) plus an *argument*. The
argument width is chosen by the 5-bit "additional info":

| additional info | argument | minimal range it should carry |
|---|---|---|
| `0..23`  | none (value is the info) | `0 .. 23` |
| `24`     | 1 byte  | `24 .. 255` |
| `25`     | 2 bytes | `256 .. 65535` |
| `26`     | 4 bytes | `65536 .. 2³²−1` |
| `27`     | 8 bytes | `2³² .. 2⁶⁴−1` |

A **non-canonical** integer uses a *wider* argument than necessary. All of these encode the
same value and appear on the Cardano wire:

| value | minimal (canonical) | non-canonical (network also produces these) |
|---|---|---|
| 10    | `0a`            | `18 0a`, `19 00 0a`, `1a 00 00 00 0a`, … |
| 24    | `18 18`         | `19 00 18`, `1a 00 00 00 18`, … |
| 1234  | `19 04 d2`      | `1a 00 00 04 d2` ← **the slot-125238426 case** |

A strict decoder (RFC 8949 §4.2.1 *preferred serialization* / "core deterministic
encoding") **rejects** the right-hand forms, requiring the shortest argument.

## Why a strict decoder *would* reject them — and why we don't

Canonical/deterministic CBOR exists so that a given value has **exactly one** byte
representation. That matters wherever bytes are compared or hashed:

- **Hashing / ids:** a block id, tx id, or auxiliary-data hash must be stable; if a value
  had two encodings, two byte strings would hash differently for "the same" data.
- **Signatures / malleability:** a witness signs bytes; non-determinism would let a third
  party re-encode and change the bytes without changing the meaning.
- **Set / map key ordering:** deterministic encoding underpins canonical set and map
  ordering.

So a *validator that re-serialises and compares* needs determinism. **bean never relies on
re-serialisation for any of these.** It preserves the **original wire bytes** for hashing
via CBOR-in-CBOR (tag 24) — block and header hashes are taken over the bytes as received,
never over a re-encoding (see CLAUDE.md "CBOR-in-CBOR (tag 24): preserve the original bytes
for hashing"). Therefore **decode leniency cannot change any hash bean computes**: a
non-minimal integer decodes to the same numeric value, and the bytes that get hashed are
the untouched originals.

Cardano's own decoder makes the same choice: `cborg` decodes any well-formed integer
(minimal or not); the ledger's `decodeFull'` does **not** enforce minimal-integer form.
Block producers / tooling occasionally emit non-minimal integers, and the network accepts
them. A node that must **follow** the chain has to accept exactly what the chain contains —
"don't assume the chain is wrong."

## What bean does now

- **`CborWriter` still encodes canonically** (shortest form) — bean's *own* output remains
  RFC-8949 preferred serialisation (the `encodesRfc8949UnsignedVectors` test is unchanged).
- **`CborReader.readArgument` decodes leniently** — it reads the 1/2/4/8-byte argument and
  returns the value without rejecting a wider-than-minimal encoding. The only argument
  forms still rejected are genuinely malformed CBOR: reserved additional-info `28..30`, and
  the indefinite marker `31` where a definite argument is required (these are *ill-formed*,
  not merely non-canonical).
- A regression test (`Regression_preprod_noncanonical_integer`) pins the slot-125238426
  pattern and the other non-minimal forms; `CborIntegerTest` asserts acceptance (was
  rejection).

### If a strict mode is ever needed

bean does not currently need to *reject* non-canonical CBOR anywhere (it follows and serves;
it does not gate on encoding determinism). Should a future feature need it — e.g. asserting
that a locally-produced structure is canonical before hashing a re-encoding, or a
conformance check that flags non-deterministic encodings — add an explicit opt-in strict
decode path rather than making the wire decoder strict again; the wire decoder must stay
lenient to follow the chain.
