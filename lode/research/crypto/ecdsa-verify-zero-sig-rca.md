---
type: Research
title: "ECDSA verify returns False on a parseable non-verifying signature (RCA)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# RCA — `verifyEcdsaSecp256k1Signature` false-rejects an in-range non-verifying signature

**Status: FIXED** (branch `work/ecdsa-rca`). Root cause below; resolution in
[§Resolution](#resolution).

## Symptom

A complete from-genesis preprod phase-2 soak (`dangerous=0` over 3.47M redeemers) reported
**61 V2-SPEND safe-direction failures**: bean computes the script INVALID
(`Builtin VERIFY_ECDSA_SECP256K1_SIGNATURE failed: verifyEcdsaSecp256k1Signature: r out of range`)
while the chain marked the tx `is_valid=true`. All **61 share the identical error suffix**
(`r out of range`) — one root cause.

Primary target tx: `97b31e354e1946203be90ae78cc1cba21a70a5cbd7b39b6b82d273a98e323531`,
redeemer 0 (V2 SPEND, spends input #1, validator hash `9dd6dd04…`, a reference script).

## Captured `(pubKey, message, signature)` for redeemer 0

Captured by instrumenting bean's builtin (`-Dcardano.bean.ecdsa.rca=true`) on the **full
production 3-arg application** `(datum, redeemer, ctx)` (the harness `evalV2` mode applies only
2 args, so it never reaches a spending validator's body — masking the failure):

```
pubKey  (33) = 03128dce1f96967bb339202f6649cc7b3132585428a1d6f825349d8c98c656f707   (valid compressed point)
message (32) = d3444c2dad5f0229ca3e517eddddc8f61f53e804d8a0edb42c2d7bdb5dd05c00
signature(64)= 0000000000000000000000000000000000000000000000000000000000000000
               0000000000000000000000000000000000000000000000000000000000000000   (ALL ZERO ⇒ r=0, s=0)
```

The signature is **literally all zeros** in the on-chain redeemer (a placeholder / empty
signature slot — the redeemer CBOR carries exactly one 64-byte bytestring, all `00`).

## Reference-verify verdict — REJECT (both reference verifiers)

`lode/research/crypto/EcdsaRef.java` re-verifies the triple two independent ways:

| Reference | Result for the all-zero sig |
|---|---|
| **native libsecp256k1** (the exact lib cardano-base / the node use) | `pubkey_parse=1`, `sig_parse_compact=1`, **`verify=0` → REJECT** |
| BouncyCastle, no low-S enforcement | r=0, s=0 → **REJECT** |

Probing the parse/verify boundary against native libsecp256k1 pins the node's semantics exactly:

| Signature | `parse_compact` | `verify` | Plutus builtin result |
|---|---|---|---|
| r=0, s=0 (this tx) | **1 (OK)** | 0 | **`False`** (NOT an error) |
| r=1, s=1 | 1 (OK) | 0 | **`False`** (NOT an error) |
| r=N, s=1 (overflow) | **0 (fail)** | n/a | **script error** (`Nothing` → `failWithMessage`) |

## Root cause — bean's builtin uses the WRONG failure semantics (a bean bug)

Canonical Plutus denotation (`plutus-core/.../PlutusCore/Crypto/Secp256k1.hs`,
`verifyEcdsaSecp256k1Signature`):

1. `rawDeserialiseVerKeyDSIGN pk` → `Nothing` ⇒ **error** (bad key encoding only).
2. `rawDeserialiseSigDSIGN sig` (= `secp256k1_ecdsa_signature_parse_compact`) → `Nothing` ⇒
   **error**. **This fails ONLY on overflow (r≥N or s≥N)** — r=0/s=0 parse fine.
3. `toMessageHash msg` (length-32 check) → `Nothing` ⇒ **error**.
4. `verifyDSIGN … = Left _ ⇒ False`, `Right () ⇒ True`. **A non-verifying but well-formed
   signature yields `False`, NOT an error.**

So the value/range of r,s is a validity gate **only at the r≥N / s≥N overflow boundary**
(via parse). `r==0` / `s==0` are perfectly parseable; the builtin returns **`False`**, and the
validator continues. The on-chain validator `9dd6dd04…` evidently tolerates a `False` here
(an empty/optional signature slot — e.g. an oracle/multisig threshold check), so the tx is valid.

Bean instead **throws and aborts the script**. In
`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/Builtins.java`,
`verifyEcdsaSecp256k1(...)`:

```java
// lines 982–985 (post-instrumentation; the check itself is unchanged)
if (r.signum() <= 0 || r.compareTo(SECP256K1_N) >= 0)
  throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: r out of range");
if (s.signum() <= 0 || s.compareTo(SECP256K1_N) >= 0)
  throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: s out of range");
```

The **`r.signum() <= 0`** (and `s.signum() <= 0`) sub-conditions are the bug: for `r==0`/`s==0`
they throw a CekException (script error) where the node returns a **`False`** boolean. The
`compareTo(SECP256K1_N) >= 0` (overflow) sub-condition *does* match the node's parse-failure-→-error
behaviour and is arguably correct; it is the **`<= 0` (zero) case that diverges**.

The downstream low-S check (`Builtins.java:987`, `s > N/2 → return False`) is irrelevant here —
the throw at line 982 happens first, and low-S also returns `False` rather than throwing (so it is
not the safe-direction divergence class).

### Naming the exact divergence

- File/line: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/Builtins.java`,
  method `verifyEcdsaSecp256k1(...)`, lines **982–985** (the `signum() <= 0` branches).
- Class: **failure semantics**, not low-S / msg-length / parsing / decompression. bean **throws**
  where the canonical builtin returns **`False`**.
- The error string `r out of range` is misleading: the triggering condition for these 61 txs is
  `r.signum() <= 0` (r==0 from an all-zero signature), not r≥N.

## Production impact — YES (a follower would fall off the chain)

This is exactly the dangerous shape the soak is meant to catch in the *safe* direction: bean
computes a script INVALID that the node computed VALID. In **enforce mode**, a live follower would
**reject a valid block** that contains any such tx and fall off the chain. The fix must make
bean's builtin return `False` (not throw) when a well-formed-but-non-verifying signature is
presented — matching the canonical denotation: only an r≥N/s≥N overflow (parse failure), a bad
pubkey encoding, or a non-32-byte message are script errors; everything else is `False`.

## All 61 share this cause

darwin-1 soak log `/tmp/genesis-phase2-d1.log`: 61/61 V2-SPEND VERIFY failures end in
`verifyEcdsaSecp256k1Signature: r out of range` (single tally bucket). One root cause, one fix.

## Reproduce

```
# 1. Resolve + dump the tx and drive the FULL production 3-arg apply, capturing the ECDSA bytes:
nix develop -c gradle --no-daemon :node-ops-tools:v2CtxRca -Pv2Heap=4g -PecdsaRca=true \
  -Pv2Args="lean <preprod-immutable-dir> 97b31e354e1946203be90ae78cc1cba21a70a5cbd7b39b6b82d273a98e323531 /tmp/ecdsa-rca-out"
#   → prints  [ecdsa-rca] pubKey(33)=… message(32)=… signature(64)=000…0
#   → prints  PRODUCTION EVAL: ERROR — … r out of range  (redeemer 0)

# 2. Independently re-verify the captured triple (native libsecp256k1 + BouncyCastle):
BCJAR=$(find ~/.gradle -name 'bcprov-jdk18on*.jar' | head -1)
SECP=$(find /nix/store -name libsecp256k1.dylib | head -1)
nix develop -c bash -c "javac -cp $BCJAR -d /tmp lode/research/crypto/EcdsaRef.java && \
  java --enable-native-access=ALL-UNNAMED -Dlibsecp=$SECP -cp /tmp:$BCJAR EcdsaRef \
  03128dce1f96967bb339202f6649cc7b3132585428a1d6f825349d8c98c656f707 \
  d3444c2dad5f0229ca3e517eddddc8f61f53e804d8a0edb42c2d7bdb5dd05c00 \
  $(python3 -c 'print(\"00\"*64)')"
#   → [native libsecp256k1] … verify=0 -> REJECT     (returns False, not a parse error)
```

## Resolution

The fix is in `Builtins.verifyEcdsaSecp256k1(...)`: the **`signum() <= 0` (zero) sub-conditions
were dropped**; the **`compareTo(SECP256K1_N) >= 0` (overflow) throws are kept** (the only
range condition that is a script error, mirroring `secp256k1_ecdsa_signature_parse_compact`). A
well-formed compact signature that does not verify — including `r==0` / `s==0` — now flows to
BouncyCastle's `ECDSASigner.verifySignature`, which **returns `false`** (verified empirically: it
does not throw for any in-range non-verifying r/s, including all-zero), so the builtin yields the
boolean `False`. A script ERROR is reserved for: `r >= N` / `s >= N` (parse overflow), a non-32-byte
message, and a bad public-key encoding — unchanged.

**Sibling-builtin audit** (same throw-vs-False conflation): `verifySchnorrSecp256k1` (→
`SchnorrBip340`) and `verifyEd25519` (→ `Ed25519`) were both found **already correct** — they throw
only on wrong-length / unparseable inputs and return `False` for a well-formed non-verifying
signature. Guarded by regression cases so they cannot regress toward the ECDSA bug.

**Verification.** Regression `Regression_ecdsa_zero_sig` (red→green: only the zero-sig case failed
on the old code). UPLC conformance 999/999 and `CipReferenceVectorsTest` 96/96 unchanged. The target
tx `97b31e35…` flips from `PRODUCTION EVAL: ERROR — … r out of range` to
`PRODUCTION EVAL: SUCCESS` for all three V2-SPEND redeemers (the lean harness drives the full
production 3-arg apply; the `PRODUCTION EVAL` line is the authoritative before/after — the 2-arg
`evalV2` mode never reaches the validator body).

The diagnostic-only `-Dcardano.bean.ecdsa.rca` input-capture logging (and the `-PecdsaRca` gradle
forwarding) has been removed from the production builtin; the repro above is superseded — re-run the
`v2CtxRca lean` task and read the `PRODUCTION EVAL` line directly.
