---
type: Research
title: "Native Mithril support for cardano-bean — research"
---

# Native Mithril support for cardano-bean — research

- **Status:** research (2026-06-09). **Superseded in part:** the "current baseline /
  what bean does today = external `mithril-client` binary (Option D)" framing below is
  **stale** — bean now does in-node **verification** ([ADR-0013](../../decisions/0013-genesis-sync-and-bootstrap-trust.md)
  track 1) **and** in-node **download** ([ADR-0014](../../decisions/0014-in-node-mithril-download.md):
  `MithrilAggregatorClient` + `SnapshotDownloader` + streaming `.tar.zst`; `make snapshot`
  uses it). This doc stands as the broader signer / full-client research.
- **Date:** 2026-06-09
- **Author:** Moritz Angermann (review-assisted)

---

## Overview

Mithril is a stake-based threshold multi-signature scheme that produces certified
blockchain snapshots. A network of **signer nodes** (run by SPOs) produces
individual signatures; an **aggregator** combines them into a single
multi-signature (the "certificate") that proves a quorum (proportional to stake)
endorsed a given snapshot. A **client** downloads and verifies snapshots; a
**signer** produces signatures that the aggregator collects.

This document researches what it would take for cardano-bean to natively
**consume and produce** Mithril snapshots — a full client + signer, with zero
external processes or Rust dependencies beyond the BLS crypto primitive.

**Conclusion: Option A — Java-native protocol logic over FFM-bound BLST — is the
recommended architecture.** It aligns with bean's existing patterns (FFM for
crypto, pure Java for everything else), keeps the build simple (a single C
library, no Rust/Tokio toolchain), and scales naturally from client to signer.

---

## Current state

### What bean does today

Bean uses the **external `mithril-client` binary** (Rust, version ~2617.0,
downloaded from GitHub releases) via `scripts/fetch-snapshot.sh`. The flow:

```
make snapshot NETWORK=preview
  → fetch-snapshot.sh
    → downloads mithril-client binary (or uses cached .cache/mithril-*/)
    → fetches genesis.vkey + ancillary.vkey from GitHub
    → runs: mithril-client cardano-db download latest --backend v2 --include-ancillary
    → downloads the full immutable DB + ledger-state ancillary files
    → picks the highest-slot snapshot dir under db/<net>/db/ledger/<slot>/
    → reports the path for `make node SNAPSHOT=...`
```

What bean uses from the downloaded artifact:
- `db/<net>/db/ledger/<slot>/state` — the CBOR-encoded `ExtLedgerState`
  (`[1, [ledgerState, headerState]]`). ~9 MB.
- `db/<net>/db/ledger/<slot>/tables` — the MemPack-encoded UTxO map. ~370 MB for Preview.

What bean **does not** verify today:
- The Mithril certificate chain (the shell-driven `mithril-client` does this)
- The ancillary file Ed25519 signature (`--ancillary-verification-key`)
- The Merkle proof for the immutable DB files

Bean also **does not sign** Mithril snapshots. To become an SPO that contributes
to the Mithril network, it must run a signer that:
- Registers with the aggregator (POSTs individual verification key + KES cert)
- Signs pending snapshot digests when selected by the lottery
- Evolves KES keys as periods advance

### What the external binary does

The `mithril-client cardano-db download latest` command:

1. Lists available Cardano database snapshots from the aggregator API
   (`GET /artifact/cardano-database` → a list of snapshot hashes with beacons
   showing epoch + immutable_file_number)
2. Gets the latest snapshot details (`GET /artifact/cardano-database/{hash}`)
3. Verifies the certificate chain:
   - Gets the certificate by hash (`GET /certificate/{certificate_hash}`)
   - Traverses backwards via `previous_hash` to the genesis certificate
   - Verifies each certificate's aggregate signature using the Mithril STM
     protocol (stake-based threshold multi-signature verification)
4. Downloads the immutable DB files (tarball from CDN) and the ancillary files
   (ledger state snapshot + last immutable file, Ed25519-signed separately)
5. Verifies the Merkle proof for the immutable files against the certificate's
   merkle_root
6. Unpacks everything into `db/<net>/`

---

## Mithril architecture (relevant parts)

### The aggregator REST API

Base URL: `https://aggregator.<network>.api.mithril.network/aggregator`

Key endpoints for a node bootstrapper + signer:

| Endpoint | Purpose |
|---|---|
| `GET /` | Aggregator capabilities (which signed entity types are available) |
| `GET /status` | Current epoch, era, protocol parameters, signer counts |
| `GET /artifact/cardano-database` | List recent Cardano DB snapshots |
| `GET /artifact/cardano-database/{hash}` | Snapshot details (download locations, compression, cardano_node_version) |
| `GET /certificate/{hash}` | Certificate details (multi_signature, aggregate_verification_key, protocol_message, previous_hash, metadata with epoch/k/m/phi_f/signers) |
| `GET /certificate/genesis` | The genesis certificate (trust anchor) |
| `GET /artifact/cardano-database/digests` | Per-file digests for the immutable DB (for Merkle verification) |
| `GET /epoch-settings` | Current signers, next signers, registration protocol parameters |
| `POST /register-signer` | Register a signer (party_id, verification_key, operational_certificate, kes_period, verification_key_signature) |
| `POST /register-signatures` | Submit individual signatures for pending snapshots |

### Certificate chain verification

Mithril certificates form a hash-linked chain. Verification:

1. **Genesis certificate** — verified against the hardcoded `genesis.vkey` (a
   hex-encoded CBOR array of BLS12-381 verification key bytes).
2. **Each subsequent certificate** — verified against the previous
   certificate's aggregate verification key:
   - Extract the *next aggregate verification key* from the previous
     certificate's `protocol_message.message_parts.next_aggregate_verification_key`
   - Verify the multi-signature over the protocol message against this key
   - Verify the snapshot digest matches the actual snapshot digest
   - Walk backwards until the genesis certificate

This requires **Mithril STM** (stake-based threshold multi-signature) — a
protocol built on BLS12-381 single-signer signatures.

### What Mithril uses under the hood

The Mithril STM Rust crate (`mithril-stm`, Cargo.toml) depends on:
- **`blst = "0.3.16"`** — Supranational's C library for BLS12-381, the only
  BLS cryptographic primitive in the entire Mithril stack
- **`blake2 = "0.10.6"`** — Blake2b hashing (bean already has this via BouncyCastle)
- **`num-bigint`, `num-integer`, `num-rational`** — arbitrary-precision integer
  arithmetic used in the lottery and stake-proportional selection logic
- **`rayon`** — parallel computation (for batch signature verification)

The critical insight: **the Mithril protocol logic is ~5,000 lines of Rust that
orchestrate exactly one crypto primitive — BLST**. Everything else is
well-understood protocol math (lottery selection, stake ratios, Merkle trees)
and REST/HTTP.

### Mithril V2 backend (cardano-database)

The V2 backend produces **cardano-database** snapshots that include:
- **Immutable DB files** — the chain's settled blocks, Merkle-verified against
  the certificate's `merkle_root`
- **Ancillary files** (`--include-ancillary`) — the ledger state snapshot
  (`state` + `tables`) + the last immutable file. These are NOT part of the
  Merkle tree but are separately Ed25519-signed against an **ancillary
  verification key** (a separate key pair, published alongside the genesis key).

---

## What "native" Mithril support means

**The node can download, verify, and produce Mithril snapshots without invoking
an external process or relying on a pre-downloaded snapshot directory.**

For the client (consume):
- Boot from an aggregator URL
- Verify the certificate chain back to genesis
- Verify ancillary Ed25519 signatures
- Load the snapshot into the ledger

For the signer (produce):
- Generate BLS12-381 key pairs
- Register with the aggregator (submit verification key + KES operational cert)
- Monitor the aggregator for pending snapshot digests
- When selected by the lottery, produce individual BLS signatures
- Submit signatures to the aggregator
- Evolve KES keys as periods advance

---

## The crypto dependency question: is there a Java BLS12-381 library?

> **Update 2026-06-15:** Superseded by reality. Since this doc was written, the
> M5 Plutus BLS12-381 work added **blst via FFM** as `Bls12381` in
> `crypto-ffi-sodium` (G1/G2 add, scalar/multi-scalar-mul, hash-to-group G1+G2,
> `millerLoop`, `finalVerify`, aggregate helpers). The proposed *new
> `crypto-ffi-blst` module is therefore unnecessary* — the BLS primitive Mithril
> STM needs (minimal-pubkey-size: pubkey G1, sig G2, hash-to-G2) is already
> bound. The Tier-2 verification in
> [../../plan/mithril-in-node-verification.md](../../plan/mithril-in-node-verification.md)
> reuses `Bls12381` directly. The market survey below is retained for history.

Maven Central was searched for BLS12-381, BLS signature, BLST, and related
terms. Result: **no mature, maintained pure-Java BLS12-381 library exists.**

| Artifact | What it is | Status |
|---|---|---|
| `foundation.icon:blst-java:0.3.2` | JNI bindings to BLST C library (ICON Foundation) | Single release, 2023, niche |
| `org.dashj:dashj-bls:1.0.1` | Dash's BLS scheme (not BLS12-381 — Dash uses a different BLS variant over secp256k1) | Irrelevant |
| Everything else | No BLS12-381 on Maven Central | — |

The Ethereum Java ecosystem (Teku, Web3Signer) bundles BLST as a native
`.so`/`.dylib` and calls it via JNI — nobody has a pure-Java implementation.
BLST is a ~20,000 line C/asm library with hand-optimized assembly for the
pairing-friendly curve operations. Porting it to Java would be a multi-year
effort and would violate Rule 10 (implementing crypto).

**But BLST is exactly the crypto primitive bean already bridges via FFM.**
Just as `libsodium-vrf` is bound via `crypto-ffi-sodium`, BLST can be bound
via a new `crypto-ffi-blst` module. The pattern is identical:

```
crypto-ffi-sodium/               crypto-ffi-blst/
├── SodiumVrf.java               ├── Blst.java
├── sodium-vrf.h (jextract)      ├── blst.h (jextract)
└── libsodium-vrf (nix)          └── blst (nix)
```

BLST's C API is stable and well-documented:
```c
// Key generation
void blst_keygen(blst_p1 *pk, blst_scalar *sk,
                 const byte *ikm, size_t ikm_len);

// Core signature verification (BLS12-381, minimal-pubkey-size variant)
void blst_core_verify_pk_in_g1(const blst_p1 *pk, const blst_p2 *sig,
                                int hash_or_encode,
                                const byte *msg, size_t msg_len,
                                const byte *dst, size_t dst_len);

// Aggregate verification key and signature accumulation
void blst_p1_add_or_double(blst_p1 *out, const blst_p1 *a, const blst_p1 *b);
void blst_p2_add_or_double(blst_p2 *out, const blst_p2 *a, const blst_p2 *b);

// Hash-to-curve (for protocol messages)
void blst_hash_to_g2(blst_p2 *out, const byte *msg, size_t msg_len,
                     const byte *dst, size_t dst_len,
                     const byte *aug, size_t aug_len);
```

This gives bean the same BLS cryptographic capability that the Mithril Rust
crate has — without any Rust dependency.

---

## Options for implementation

### Option A (RECOMMENDED): Java-native protocol logic + FFM-bound BLST

**What to build:**

| Component | Implementation | Effort |
|---|---|---|
| BLST crypto primitive | FFM bindings to `libblst.so` (new `crypto-ffi-blst` module) | 3-5 days |
| Aggregator HTTP client | `java.net.http.HttpClient` (JDK 11+) — JSON REST calls | 2-3 days |
| Mithril STM protocol | Pure Java — lottery selection, stake-proportional threshold, individual/aggregate signature orchestration, certificate chain verification | 2-3 weeks |
| Merkle tree verification | Pure Java — Blake2b-256 via BouncyCastle | 1-2 days |
| Zstandard decompression | FFM bindings to `libzstd` (or `com.github.luben:zstd-jni`) | 1-2 days |
| Ancillary Ed25519 | BouncyCastle `Ed25519Signer` — already available | 0 days |
| Download orchestration | Pure Java — HTTP range requests, retry, progress callbacks | 3-5 days |
| **Client total** | | **4-5 weeks** |
| Signer key generation | BLST FFM — `blst_keygen` | 0 days (same module) |
| Signer registration | HTTP POST to aggregator, KES certificate provisioning | 2-3 days |
| Signer lottery loop | Pure Java — compute individual lottery indices, check selection | 3-5 days |
| Signature production | BLST FFM — `blst_sign_pk_in_g2` (or equivalent) | 1-2 days |
| KES evolution | Already implemented (`Sum6Kes.evolve`) | 0 days |
| **Signer total** | | **+1-2 weeks** |
| **Combined total** | | **5-7 weeks** |

**Why this works:**

1. **The crypto is FFM, not ported.** BLST is wrapped in a thin FFM module just
   like `libsodium-vrf` today — Rule 10 compliant, no crypto implementations in
   Java.

2. **The protocol logic is finite and well-specified.** The Mithril STM protocol
   is documented in the [Mithril paper](https://eprint.iacr.org/2021/916.pdf)
   and the [protocol specification](https://mithril.network/doc/mithril/intro).
   The `mithril-stm` Rust crate is ~5,000 lines that orchestrate the BLST
   primitive through well-defined steps: lottery index computation, individual
   signature, aggregation, and threshold verification. This is protocol math, not
   crypto — it can and should live in idiomatic Java.

3. **It scales naturally from client to signer.** The client needs
   `blst_core_verify_pk_in_g1` (verify aggregate signature); the signer needs
   `blst_keygen` + `blst_sign_pk_in_g2` (generate keys, produce individual
   signatures) — all from the same FFM module. The protocol orchestration
   (lottery, registration, KES management) is Java all the way down.

4. **No Rust toolchain, no Tokio, no cross-compilation.** A single C library
   (`blst`) — already packaged in nixpkgs — is the only native dependency. The
   build stays simple: `nix` provides `blst`, `jextract` generates the FFM
   bindings, `javac` compiles the Java. This is the same toolchain bean already
   uses for `libsodium-vrf`.

**Risk:** The Mithril protocol specification evolves (Pythagoras era, new signed
entity types). The Java protocol code must track these changes. Mitigation:
factor the protocol logic into a clearly bounded `mithril-stm` Java package
(corresponding 1:1 to the Rust crate), and contribute test vectors upstream.

---

### Option B: FFM bindings to the entire mithril-client Rust crate

**What to build:**
- Build the `mithril-client` Rust crate as a `cdylib` exposing a C FFI surface
- FFM bindings from Java to that shared library
- (For signer: same for `mithril-signer` crate)

**Advantages:**
- No porting of Mithril STM protocol — the Rust code runs verbatim

**Challenges:**
- Requires Rust toolchain, Tokio runtime, cross-compilation for 3 platforms
- The Mithril client is async (Tokio) — must embed a Tokio runtime and bridge
  synchronous C calls to async Rust. This is fragile (Tokio panics across FFI
  boundaries are undefined behavior).
- A `cdylib` with Tokio's multi-threaded runtime cannot simply be loaded and
  called — it needs careful lifecycle management.
- Adds a complex Rust build to flake.nix (Rust `buildRustPackage`, OpenSSL,
  platform-specific features)
- **Forking requirement:** the FFI crate must be maintained either as a fork of
  `input-output-hk/mithril` or as a separate repo — creating an ongoing
  maintenance obligation to track upstream releases.

**Compared to Option A:** Option B trades ~3 weeks of Java protocol porting for
an indefinite Rust maintenance burden + a fragile FFI boundary. The protocol
port (Option A) is a one-time cost; the Rust FFI maintenance is perpetual.

**Effort estimate: Medium** (2-4 weeks initial, plus ongoing Rust maintenance).

---

### Option C: Java calls the Mithril WASM library

Embed the `@mithril-dev/mithril-client-wasm` npm package and run it through a
WASM runtime accessible from Java (GraalWasm, Wasmtime via FFM, or Chicory).

**Not viable:**
- The WASM library has no download capability (lists and gets only)
- No signer WASM package exists
- Adds an entirely new runtime dependency
- **Rejected.**

---

### Option D: Java orchestrator over external binary (current baseline)

Keep the external `mithril-client` binary, invoke via `ProcessBuilder`, parse
JSON output. For signer: invoke `mithril-signer` binary.

**Viable as interim step.** The binary is signed and maintained upstream. But
this is not "native" — still requires external processes and platform-specific
binaries.

**Effort: 1-3 days.**

---

## Recommended phased approach

```
Phase 1 (done)     Shell script → external mithril-client binary
                   ─────────────────────────────────────────────
Phase 2 (now)      Java orchestrator (Option D)
                   `make snapshot` → `FullNodeMain` boot flag
                   Download on `--mithril-aggregator <url>`
                   ─────────────────────────────────────────────
Phase 3 (M5)       crypto-ffi-blst module
                   BLST FFM bindings (same pattern as sodium-vrf)
                   Ed25519 ancillary verification in Java
                   ─────────────────────────────────────────────
Phase 4 (M5–M6)    Java Mithril STM protocol (client)
                   Certificate chain verification
                   Merkle tree verification
                   Download from CDN with progress
                   → full native client, no external binary
                   ─────────────────────────────────────────────
Phase 5 (M6+)      Java Mithril signer
                   BLS key generation + registration
                   Lottery evaluation + signature production
                   KES evolution integration
                   → bean contributes to Mithril as an SPO
```

Phase 2 gives immediate value (clean boot UX) with minimal effort. Phase 3 is
the hard prerequisite for Phase 4 — once BLST is bound via FFM, the protocol
port can proceed incrementally. Each certificate verification step, each lottery
computation, each Merkle proof can be tested against the Rust implementation's
output using cross-implementation golden vectors.

---

## Detailed design: Option A architecture

### Module layout

```
crypto-ffi-blst/                        # NEW — FFM bindings to libblst
├── build.gradle.kts
├── src/main/java/com/zw3rk/bean/crypto/blst/
│   ├── Blst.java                       # Public API (keygen, sign, verify, aggregate)
│   └── BlstHandle.java                 # Arena-confined native handle (if any state)

mithril-client/                         # NEW — Java Mithril client
├── build.gradle.kts
└── src/main/java/com/zw3rk/bean/mithril/
    ├── client/
    │   ├── AggregatorClient.java       # REST API client (list, get, download)
    │   ├── CertificateChain.java       # Certificate chain verification
    │   ├── CardanoDbSnapshotV2.java    # Snapshot download + unpack
    │   └── AncillaryVerifier.java      # Ed25519 ancillary signature check
    ├── stm/
    │   ├── StmParameters.java          # k, m, phi_f protocol parameters
    │   ├── StakeDistribution.java      # {party_id → stake} map
    │   ├── Lottery.java                # Lottery index computation
    │   ├── IndividualSignature.java    # Single-signer BLS signature
    │   ├── AggregateSignature.java     # Multi-signature aggregation + verification
    │   └── Registration.java           # Signer registration protocol
    ├── signer/
    │   ├── SignerLoop.java             # Main signer event loop
    │   ├── PendingSnapshot.java        # Snapshot digest awaiting signature
    │   └── SignerRegistration.java     # Keygen + registration flow
    └── MithrilNode.java                # Top-level: "start client", "start signer"

node-app/                               # Integration into FullNodeMain
└── src/main/java/com/zw3rk/bean/node/
    └── FullNodeMain.java               # --mithril-aggregator, --mithril-signer flags
```

### BLST FFM surface (crypto-ffi-blst)

The BLST C library provides everything needed:

```java
// crypto-ffi-blst/src/main/java/.../Blst.java
public final class Blst {
    // Key generation: derive BLS12-381 keypair from IKM (RFC 9380)
    public static KeyPair keyGen(byte[] ikm);

    // Core signature verification (minimal-pubkey-size, G1 pubkey, G2 signature)
    // This is the BLS scheme Mithril uses.
    public static boolean coreVerify(
        byte[] publicKey,       // 48 bytes, compressed G1 point
        byte[] signature,       // 96 bytes, compressed G2 point
        byte[] message,
        byte[] dst);            // Domain separation tag

    // Produce an individual signature
    public static byte[] sign(
        byte[] secretKey,       // 32 bytes, scalar
        byte[] message,
        byte[] dst);

    // Aggregate verification keys (G1 point addition)
    public static byte[] aggregatePublicKeys(byte[][] publicKeys);

    // Aggregate signatures (G2 point addition)
    public static byte[] aggregateSignatures(byte[][] signatures);

    // Hash to G2 (for protocol message hashing)
    public static byte[] hashToG2(byte[] message, byte[] dst);

    // Serialization helpers
    public static byte[] serializePublicKey(byte[] uncompressed);  // 48B compressed
    public static byte[] serializeSignature(byte[] uncompressed);  // 96B compressed
}
```

### Mithril STM protocol port (mithril-client)

The STM protocol is structured as defined in the Mithril specification. A
minimal verification flow (sufficient for the client):

```java
// Verify a certificate chain, returning true if the snapshot digest is trusted
public boolean verifyCertificateChain(
    String snapshotDigest,
    String certificateHash,
    StmParameters params,
    Map<String, Long> stakeDistribution  // party_id → stake (lovelace)
);
// Internally:
// 1. Fetch certificate by hash from aggregator
// 2. Walk chain backwards to genesis via previous_hash
// 3. For each certificate:
//    a. Compute lottery indices for each signer
//    b. Verify each signer's individual signature against their vkey
//    c. Aggregate verified signatures → multi-signature
//    d. Verify multi-signature against aggregate_verification_key
//    e. Verify protocol_message matches certificate metadata
// 4. Genesis: verify self-signature against genesis.vkey
// 5. Verify the final certificate's snapshot digest matches
```

For the signer:

```java
// Main signer loop — runs on a virtual thread
public void runSignerLoop() {
    while (running) {
        // 1. Fetch epoch settings from aggregator
        // 2. Check if we need to (re)register (new KES period, new epoch)
        // 3. Fetch pending snapshots
        // 4. For each pending snapshot:
        //    a. Check if we're in the lottery (compute individual index)
        //    b. If selected: produce BLS signature, submit to aggregator
        // 5. Sleep until next polling interval
    }
}
```

### Certificate chain data model

```java
// Mirrors the Mithril certificate JSON structure
record Certificate(
    String hash,
    String previousHash,
    long epoch,
    SignedEntityType signedEntityType,  // CardanoDatabase, CardanoTransactions, etc.
    CertificateMetadata metadata,       // network, version, parameters, signers, timestamps
    ProtocolMessage protocolMessage,    // message_parts (snapshot_digest, next_aggregate_verification_key)
    String signedMessage,               // hex-encoded
    String aggregateVerificationKey,    // hex-encoded CBOR of BLS G1 point
    String multiSignature               // hex-encoded CBOR of BLS G2 point (or array of points)
) {}

record CertificateMetadata(
    String network,
    String version,
    StmParameters parameters,
    String initiatedAt,
    String sealedAt,
    int totalSigners,
    List<Signer> signers  // each with party_id, verification_key, stake
) {}

record ProtocolMessage(
    MessageParts messageParts
) {}

record MessageParts(
    String snapshotDigest,
    String nextAggregateVerificationKey
) {}
```

---

## Open questions

1. **Verification key distribution:** Should bean bundle the Mithril genesis and
   ancillary verification keys, or fetch them from GitHub on each boot? Bundling
   removes a network dependency but means key rotation requires a bean update.
   **Recommendation:** fetch on boot (as the shell script does), with a
   configurable fallback path for offline/air-gapped operation.

2. **Signer registration — KES operational certificate:** The Mithril signer
   must present a valid KES operational certificate to the aggregator. Bean
   already manages KES keys (`Sum6Kes`, `OperationalCert`, `ForgeLoop.evolveTo`).
   The signer can reuse this infrastructure directly — no new crypto needed.

3. **BLST packaging in nixpkgs:** BLST is already in nixpkgs
   (`pkgs.blst`). The `crypto-ffi-blst` module uses `jextract` to generate
   bindings from `blst.h`, following the same pattern as `crypto-ffi-sodium`.

4. **Signer vs forge KES key separation:** The forge's KES key pair and the
   signer's KES key pair are independent — they sign different things (blocks vs
   Mithril snapshots). They can share the same operational certificate
   infrastructure but must use separate hot key pairs. The `PoolKeys` record
   already carries both a KES and VRF key pair; Mithril needs an additional BLS
   key pair + a second KES key pair (or reuse the forge's KES if the operational
   cert permits multiple hot keys... which it doesn't — a separate operational
   cert for Mithril signing is needed).

5. **Protocol evolution:** The Mithril protocol has active development
   (Pythagoras era, incremental Cardano DB, Cardano block proofs). The Java STM
   protocol code should be structured as a port of the Rust `mithril-stm` crate's
   modules, making it straightforward to track upstream changes. **Recommendation:**
   contribute cross-implementation test vectors upstream so the Mithril team can
   validate their changes against bean's implementation.

6. **Ancillary-only download:** Bean does not use the immutable DB files (it
   follows via ChainSync from the snapshot point). The Mithril aggregator API
   currently requires downloading the full snapshot archive to get the ancillary
   files — there is no `?ancillary_only=true` flag. **Recommendation:** either
   (a) download the full archive and discard the immutable files, or (b) propose
   an `ancillary_only` query parameter upstream. The ancillary files are small
   (~380 MB) compared to the full immutable DB (~14 GB), but they're bundled
   in the same `.tar.zst` archive today.

7. **Zstandard vs tar.zst:** The snapshot archives are `.tar.zst` (tar +
   Zstandard). Decompression requires both tar extraction and zstd
   decompression. Java has no built-in zstd support. Options:
   - FFM bindings to `libzstd` (cleanest — same pattern as BLST)
   - `com.github.luben:zstd-jni` (mature, widely used, but JNI-based, not FFM)
   - Pipe through the system `zstd` binary (works, but external process)
   **Recommendation:** FFM to `libzstd`, since the pattern is already established.

---

## References

- Mithril documentation: https://mithril.network/doc/manual/welcome
- Mithril protocol: https://mithril.network/doc/mithril/intro
- Mithril paper: https://eprint.iacr.org/2021/916.pdf
- Mithril aggregator API: https://mithril.network/doc/aggregator-api/current
- Mithril STM crate: https://github.com/input-output-hk/mithril/tree/main/mithril-stm
  (depends on `blst = "0.3.16"` — the only BLS crypto primitive)
- Mithril client library (Rust): https://github.com/input-output-hk/mithril/tree/main/mithril-client
- BLST library: https://github.com/supranational/blst
  (C library, BLS12-381, Apache-2.0 or MIT)
- BLST in nixpkgs: `pkgs.blst`
- Bean's crypto FFM pattern: `crypto-ffi-sodium/` (template for `crypto-ffi-blst`)
- Bean's snapshot format doc: `lode/research/ledger/snapshot-format.md`
- Bean's snapshot fetch script: `scripts/fetch-snapshot.sh` (103 lines)
