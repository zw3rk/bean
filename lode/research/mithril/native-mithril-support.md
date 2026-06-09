# Native Mithril support for cardano-bean — research

- **Status:** research (not yet an ADR)
- **Date:** 2026-06-09
- **Author:** Moritz Angermann (review-assisted)

---

## Overview

Mithril is a stake-based threshold multi-signature scheme that produces certified
blockchain snapshots. A network of **signer nodes** (run by SPOs) produces
individual signatures; an **aggregator** combines them into a single
multi-signature (the "certificate") that proves a quorum (proportional to stake)
endorsed a given snapshot. A **client** downloads the snapshot from the
aggregator and verifies the certificate chain back to the genesis certificate.

This document researches what it would take for cardano-bean to natively consume
Mithril snapshots — replacing the current shell-script-driven external
`mithril-client` binary with Java-native code.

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

Key endpoints for a node bootstrapper:

| Endpoint | Purpose |
|---|---|
| `GET /` | Aggregator capabilities (which signed entity types are available) |
| `GET /status` | Current epoch, era, protocol parameters, signer counts |
| `GET /artifact/cardano-database` | List recent Cardano DB snapshots (hash, merkle_root, beacon, certificate_hash, size) |
| `GET /artifact/cardano-database/{hash}` | Snapshot details (download locations, compression, cardano_node_version) |
| `GET /certificate/{hash}` | Certificate details (multi_signature, aggregate_verification_key, protocol_message, previous_hash, metadata with epoch/k/m/phi_f/signers) |
| `GET /certificate/genesis` | The genesis certificate (trust anchor — verified against genesis.vkey) |
| `GET /artifact/cardano-database/digests` | Per-file digests for the immutable DB (for Merkle verification) |

### Certificate chain verification

Mithril certificates form a hash-linked chain. Verification:

1. **Genesis certificate** — verified against the hardcoded `genesis.vkey` (the
   "genesis verification key", a hex-encoded CBOR array of the verification key
   bytes). The genesis certificate is self-signed.
2. **Each subsequent certificate** — verified against the previous
   certificate's aggregate verification key:
   - Extract the *next aggregate verification key* from the previous
     certificate's `protocol_message.message_parts.next_aggregate_verification_key`
   - Verify the multi-signature over the protocol message against this key
   - Verify the snapshot digest in the protocol message matches the actual
     snapshot digest
   - Walk backwards until the genesis certificate

This requires **Mithril STM** (stake-based threshold multi-signature)
verification — the cryptographic core.

### Mithril V2 backend (cardano-database)

The V2 backend produces **cardano-database** snapshots that include:
- **Immutable DB files** — the chain's settled blocks, Merkle-verified against
  the certificate's `merkle_root`
- **Ancillary files** (`--include-ancillary`) — the ledger state snapshot
  (`state` + `tables`) + the last immutable file. These are NOT part of the
  Merkle tree but are separately Ed25519-signed against an **ancillary
  verification key** (a separate key pair, published alongside the genesis key).

### Mithril client library (Rust)

Available as:
- **Rust crate** (`mithril-client`) — used by `mithril-client-cli` and other Rust projects
- **WASM** (`@mithril-dev/mithril-client-wasm` on npm) — the same Rust crate compiled to WebAssembly, for browser/JS use
- **CLI** (`mithril-client-cli`) — the standalone binary

All three share the same Rust core.

---

## What "native" Mithril support means

Definition: **The node can download and verify a Mithril snapshot without
invoking an external process or relying on a pre-downloaded snapshot directory.**

The node boots directly from an aggregator URL (e.g.
`--mithril-aggregator https://aggregator.pre-release-preview.api.mithril.network/aggregator`)
and performs the full certificate chain + Merkle verification + download +
ancillary signature check internally.

---

## Options for implementation

### Option A: Pure Java — talk to the aggregator REST API directly

**What to build:**
- HTTP client for the aggregator REST API (plain REST/JSON)
- Certificate chain verification (Mithril STM protocol)
- Merkle tree verification for the immutable DB files
- Zstandard decompression (the snapshot archives are `.tar.zst`)
- Ed25519 signature verification for ancillary files
- Download orchestration (HTTP range requests, retry, progress)

**Sub-components:**

1. **Aggregator HTTP client** — `java.net.http.HttpClient` (JDK 11+). Simple
   REST calls, JSON parsing (Jackson or manual with `CborReader`?). The
   aggregator returns JSON; the certificates/protocol messages use CBOR-in-JSON
   (hex-encoded blobs).

2. **Certificate chain verification** — this is the heavy lift:
   - **Mithril STM** (stake-based threshold multi-signature) — requires
     elliptic curve operations on **Bls12-381** (the Mithril protocol uses
     BLS12-381 for aggregate signatures). This is a pairing-friendly curve.
     Java has no built-in BLS12-381 support. Options:
     - **FFM bindings to a native BLS library** (e.g., `blst` via FFM, or
       `milagro-bls` via JNI) — similar to how bean already uses
       `libsodium-vrf` via FFM.
     - **Pure Java BLS12-381** — there exist Java implementations
       (ConsenSys/Web3j's `bls` module, though it's mostly Ethereum-focused;
       `com.nimbusds/nimbus-bls` exists but may not be maintained).
       **Not recommended** — performance and maintenance cost.
   - The Mithril STM protocol itself is implemented in
     [`mithril-stm`](https://github.com/input-output-hk/mithril/tree/main/mithril-stm)
     as a Rust crate. It handles:
     - Lottery-based signer selection (proportional to stake)
     - Individual signature verification (BLS signatures)
     - Aggregate signature verification
     - Registration protocol (individual signers → aggregate verification key)
   - This is a non-trivial protocol with complex math. Porting it to Java would
     be a significant effort (est. 2-4 weeks of dedicated work, plus ongoing
     maintenance as the protocol evolves).

3. **Merkle tree verification** — the immutable DB files are verified against a
   Merkle root in the certificate. This is standard Merkle tree logic, doable
   in pure Java (Blake2b-256 is already available via BouncyCastle).

4. **Zstandard decompression** — the snapshot archives use zstd. Java zstd
   bindings exist (`com.github.luben:zstd-jni`). Requires a native library.
   Or use FFM bindings to `libzstd`.

5. **Ancillary Ed25519 signature verification** — already available via
   BouncyCastle's `Ed25519Signer`.

**Effort estimate: High** (4-8 weeks). The Mithril STM protocol port is the
dominant cost.

**Risk:** High maintenance burden — the Mithril protocol is evolving, and Java
port would need to track upstream changes.

---

### Option B: FFM bindings to the mithril-client Rust library

**What to build:**
- Build the `mithril-client` Rust crate as a **C-compatible shared library**
  (`libmithril_client.so` / `.dylib`) exposing a minimal FFI surface
- Use Java's Foreign Function & Memory API (FFM) to call into it — same pattern
  as the existing `crypto-ffi-sodium` module for `libsodium-vrf`
- Java wrapper layer that presents a clean API to the node

**FFI surface needed:**

A minimal C API covering what bean needs:
```c
// Create/destroy a client context
mithril_client_t* mithril_client_create(
    const char* aggregator_endpoint,
    const char* genesis_verification_key,
    const char* ancillary_verification_key);
void mithril_client_destroy(mithril_client_t* client);

// List and get snapshots
mithril_snapshot_list_t* mithril_list_cardano_db_snapshots(mithril_client_t* client);
mithril_snapshot_t* mithril_get_cardano_db_snapshot(
    mithril_client_t* client, const char* hash);

// Download and verify
int mithril_download_cardano_db_snapshot(
    mithril_client_t* client,
    const char* hash,
    const char* target_dir,
    bool include_ancillary,
    uint64_t start_immutable_file);

// Free returned data
void mithril_free_snapshot_list(mithril_snapshot_list_t* list);
void mithril_free_snapshot(mithril_snapshot_t* snapshot);

// Get progress (callback-driven or polling)
const char* mithril_last_error(mithril_client_t* client);
```

**Advantages:**
- Leverages the existing, maintained, upstream Rust implementation
- Certificate chain verification comes "for free"
- No porting of Mithril STM protocol
- The Rust crate is already a high-quality library with async support

**Challenges:**
- Building a Rust shared library from the mithril-client crate requires:
  - Add a `cdylib` target to the mithril-client crate (or create a new
    `mithril-client-ffi` crate in the Mithril repo or a fork)
  - Expose a C-compatible API (no async — or use a C-compatible callback
    mechanism; the download is the only long-running operation)
  - Handle cross-compilation for macOS arm64, Linux x86_64, Linux aarch64
  - Wire into `flake.nix` (like `libsodium-vrf` is today)
- The Mithril client's HTTP layer is async (Tokio). Need to either:
  - Embed a Tokio runtime and expose synchronous wrappers (block_on)
  - Or use a C callback mechanism for async progress
- Versioning: the Rust crate releases independently; need to pin a compatible
  version and update periodically

**Effort estimate: Medium** (2-4 weeks). Existing FFM patterns in the codebase
(crypto-ffi-sodium) provide a template. The main work is:
1. Creating the Rust FFI crate (1 week)
2. Nix packaging (2-3 days, following the libsodium-vrf pattern)
3. Java FFM bindings + integration into node boot (1-2 weeks)

---

### Option C: Java calls the Mithril WASM library via Wasmtime/GraalVM

**What to build:**
- Embed the `@mithril-dev/mithril-client-wasm` npm package
- Use a WASM runtime from Java:
  - **GraalWasm** (part of GraalVM) — can run WASM in the JVM
  - **Wasmtime** via FFM bindings (Wasmtime has a C API)
  - **Chicory** — pure-Java WASM interpreter (no native deps)
- Java wrapper for the WASM API

**Advantages:**
- The WASM library already exists and is maintained upstream
- No native compilation needed for the Mithril part (WASM is portable)
- Can use GraalVM's polyglot embedding

**Challenges:**
- The WASM library needs HTTP access — WASI or browser fetch. In a JVM context,
  this requires WASI HTTP support, which is limited.
- The WASM library may have a reduced feature set compared to the Rust crate
  (e.g., the WASM library lists cardano-database "list and get" but not
  "download")
- GraalVM is not the JDK used by cardano-bean (bean uses Temurin 25)
- Additional runtime dependency (Wasmtime, Chicory, etc.)

**Effort estimate: Medium-High** (3-5 weeks). Uncharted territory.

---

### Option D: Hybrid — Java orchestrator + external binary as a library

Keep the external `mithril-client` binary but invoke it from Java via
`ProcessBuilder` (instead of shell script), parse its JSON output (`--json`
flag), and integrate more tightly.

**What to build:**
- Java `MithrilClientProcess` that:
  - Manages the binary location (bundled, cached, or discovered)
  - Invokes `mithril-client cardano-db snapshot list --json`
  - Invokes `mithril-client cardano-db download --include-ancillary --json`
  - Parses JSON output
  - Reports progress
- Configuration: aggregator URL, network magic → auto-resolve the right
  aggregator + verification keys

**Advantages:**
- Minimal implementation effort (1-3 days)
- Certificate verification is still handled by the external binary
- The binary is already signed and maintained upstream
- JSON output is stable

**Challenges:**
- Still requires the external binary at runtime
- Process management is less clean than pure-Java or FFM
- The binary is platform-specific and must be obtained/bundled
- Not truly "native" (still an external process)

**Effort estimate: Very Low** (1-3 days).

---

## What bean specifically needs from Mithril

Bean is not a generic Mithril client. It needs only:

1. **Cardano database snapshots (V2 backend)** — specifically the **ancillary
   ledger state** (`state` + `tables` files, `utxohd-mem` flavor)
2. **Certificate chain verification** — to trust the snapshot
3. **Ancillary signature verification** — Ed25519, trust-on-first-use or
   verified against the ancillary verification key published on GitHub

Bean does **not** need:
- Cardano transaction proofs
- Cardano stake distribution queries
- Mithril stake distribution queries
- Snapshot download statistics reporting
- Immutable DB file Merkle verification (bean doesn't use the immutable DB —
  it follows the chain from the snapshot point via Ouroboros ChainSync)

This means the minimal Mithril integration is actually quite small: download
the ancillary files from the CDN (already done), verify their Ed25519
signatures against the ancillary key, and verify the certificate chain to
establish trust in the snapshot digest.

---

## Recommended approach: Phased, starting with the simplest

### Phase 1: Tighten the existing shell-script approach (0 effort — done)

The current `fetch-snapshot.sh` already works. The certificate chain is
verified by `mithril-client`.

### Phase 2: Java orchestrator replacing the shell script (Option D)

Replace `fetch-snapshot.sh` with a Java-based orchestrator that:
- Invokes `mithril-client` as an external process
- Parses JSON output
- Manages the snapshot cache
- Is callable from the node's boot path (not just from `make snapshot`)

This is viable for M4/M5 timeframe and provides a clean Java API while keeping
the heavy crypto in the upstream binary.

### Phase 3 (medium-term, M5+): FFM bindings to mithril-client library (Option B)

Once the Rust FFI surface stabilizes, build `libmithril_client` as a native
shared library and bind via FFM. This eliminates the external process and
enables tighter integration (progress callbacks, cancellation, etc.).

This is the recommended **long-term architecture** because:
- It reuses the existing Mithril crypto (no porting)
- It follows the existing `crypto-ffi-sodium` pattern
- It gives the node full control over the download and verification lifecycle

### Phase 4 (optional, distant): Pure Java (Option A)

Only if the FFM approach proves unworkable (e.g., the Rust crate is too
tightly coupled to async Tokio to expose a clean C API). Not recommended.

---

## Detailed Phase 3 design sketch (FFM bindings)

### Rust FFI crate (`mithril-client-ffi`)

New crate in a fork of `input-output-hk/mithril` or in `angerman/mithril`:

```rust
// Cargo.toml
[lib]
crate-type = ["cdylib"]

[dependencies]
mithril-client = { path = "../mithril-client" }
tokio = { version = "1", features = ["rt", "rt-multi-thread"] }
# ... FFI-safe types
```

FFI surface (C ABI):
```rust
#[no_mangle]
pub extern "C" fn mithril_client_new(
    aggregator_endpoint: *const c_char,
    genesis_vkey_hex: *const c_char,
    ancillary_vkey_hex: *const c_char,
) -> *mut MithrilClientHandle { ... }

#[no_mangle]
pub extern "C" fn mithril_client_download_latest_ancillary(
    handle: *mut MithrilClientHandle,
    target_dir: *const c_char,
    progress_callback: extern "C" fn(phase: u8, pct: u8, message: *const c_char),
) -> i32 { ... } // 0 = success, -1 = error

#[no_mangle]
pub extern "C" fn mithril_client_last_error(
    handle: *mut MithrilClientHandle,
    buf: *mut c_char,
    buf_len: usize,
) -> usize { ... }

#[no_mangle]
pub extern "C" fn mithril_client_free(handle: *mut MithrilClientHandle) { ... }
```

The async Tokio code runs inside `std::thread::spawn` with a local runtime;
the FFI call to download blocks until complete, calling the progress callback
periodically.

### Java FFM module (`crypto-ffi-mithril` — or a new `mithril-client-ffi` module)

Following the `crypto-ffi-sodium` pattern:

```
mithril-client-ffi/
├── build.gradle.kts    # Gradle module (no tests compile; jextract during build)
└── src/main/java/com/zw3rk/bean/mithril/
    ├── MithrilClientHandle.java   # Arena-confined native handle
    ├── MithrilClient.java         # Public API
    └── MithrilException.java
```

The Java API:
```java
public final class MithrilClient implements AutoCloseable {
    public static MithrilClient create(
        String aggregatorUrl, String genesisVkey, String ancillaryVkey);

    public Path downloadLatestAncillary(
        Path targetDir, ProgressCallback progress);

    public void close();
}
```

### Nix packaging

Add a `mithril-client-ffi` derivation to `flake.nix`:
```nix
mithril-client-ffi = pkgs.rustPlatform.buildRustPackage {
    pname = "mithril-client-ffi";
    version = "2617.0";
    src = ./mithril-client-ffi;  # or fetchFromGitHub
    cargoHash = "...";
    nativeBuildInputs = [ pkgs.pkg-config ];
    buildInputs = [ pkgs.openssl ];
};
```

And add to the dev shell's `LD_LIBRARY_PATH` and `buildInputs`.

### Node integration

In `FullNodeMain`, replace the `--snapshot` CLI flag with:
- `--mithril-aggregator <url>` — download snapshot on boot
- `--snapshot <path>` — use pre-downloaded snapshot (existing behavior)

On boot with `--mithril-aggregator`:
1. Create `MithrilClient` with aggregator URL + verification keys (fetched from
   GitHub or bundled)
2. Call `downloadLatestAncillary(walletDir.resolve("db"), progressCallback)`
3. Resolve the snapshot path from the downloaded files (same as the shell script
   does)
4. Proceed with existing `SnapshotLoader.loadChainPoint()` boot flow

---

## Open questions

1. **Verification key distribution:** Should bean bundle the Mithril genesis and
   ancillary verification keys, or fetch them from GitHub on each boot (as the
   shell script does)? Bundling removes a network dependency at boot but means
   key rotation requires a bean update. Fetching on boot is simpler.

2. **Rust FFI crate maintenance:** Can we contribute the FFI crate upstream to
   `input-output-hk/mithril`? This would reduce maintenance burden. Until then,
   a fork or a thin wrapper crate in the bean repo works.

3. **Platform support:** The Rust crate already supports macOS arm64, Linux
   x86_64, and Linux aarch64 (matching bean's current mithril-client binary
   support). Windows would need the WASM path or `num-integer-backend`.

4. **Async vs sync:** The Mithril client library is async (Tokio). The FFI
   should present a synchronous interface (block_on) since bean's boot is
   inherently sequential (download → load → follow). Progress callbacks handle
   the long download without needing Java-side async.

5. **Incremental snapshots:** The V2 backend supports incremental immutable file
   ranges (`ImmutableFileRange::From(N)`). Bean doesn't use the immutable DB
   files (it follows via ChainSync from the snapshot point), so we only need
   the ancillary files. This means we can potentially download _only_ the
   ancillary files, not the full immutable DB. The current `--start` flag in
   the shell script already does this for the immutable tail. A native client
   could request `?ancillary_only=true` or equivalent.

6. **Snapshot format evolution:** Bean currently reads the `utxohd-mem` flavor
   (`state` + `tables` files). If Mithril adds new snapshot flavors (e.g.,
   `utxohd-lmdb`), bean would need to either support them or use the Mithril
   `snapshot-converter` tool. The current setup handles this transparently since
   bean's `SnapshotLoader` reads the `InMemory` flavor directly.

---

## References

- Mithril documentation: https://mithril.network/doc/manual/welcome
- Mithril aggregator API: https://mithril.network/doc/aggregator-api/current
- Mithril client library (Rust): https://github.com/input-output-hk/mithril/tree/main/mithril-client
- Mithril client WASM: https://github.com/input-output-hk/mithril/tree/main/mithril-client-wasm
- Mithril networks status: https://mithril.cronitorstatus.com/
- Bean's snapshot format doc: `lode/research/ledger/snapshot-format.md`
- Bean's snapshot fetch script: `scripts/fetch-snapshot.sh` (103 lines)
- Bean's crypto FFM pattern: `crypto-ffi-sodium/` (the template for Option B)
