# Changelog

All notable changes to `cardano-bean` are documented in this file.

---

## `v0.1.0-alpha.3` — 2026-12-08

Full release notes: [docs/releases/v0.1.0-alpha.3.md](docs/releases/v0.1.0-alpha.3.md).

### Distributions & Packaging
- **New `-standalone` edition (zero-JDK):** alongside the portable archive, `release.yml` / `release-smoke.yml` now builds and install-tests `cardano-bean-node-<ver>-<platform>-standalone.{tar.gz,zip}` bundling a minimal `jlink` Java 25 `runtime/` on clean hosts with no Java installed. Launchers automatically prefer `BEAN_JAVA` → bundled `runtime/bin/java` → `JAVA_HOME` → `PATH`.
- **`native-smoke` VRF check:** exercises `SodiumVrf` prove/verify so stock (non-VRF) `libsodium` fails fast at smoke time instead of on first header verification or forge.
- **Broken cross-module Javadoc `@link` fixes** for clean artifact cuts.

### Mainnet Performance & Memory Trim
- **Mainnet producer heap & GC-pause trim:**
  - Compact primitive per-output stake index (`CompactStakeIndex`, 48 B/slot, shared copy-on-write base) and primitive `CredentialLongMap` (`Credential[]` + `long[]`, zero `HashMap$Node` / boxed `Long`) + `Credential` canonicalization.
  - Per-epoch Mithril σ-gate verdict cache (eliminating periodic `+821 MiB` sweeps), 30m / epoch-boundary checkpoint throttle, and streaming CBOR checkpoint serialization (eliminating `+989 MiB` checkpoint spikes).
- **Mainnet `--from-genesis` CPU hotpath trims:**
  - Zero-copy fast paths in `MultiAsset.copyOf` and pre-sized working maps in `ConwayOutputCodec.decodeMultiAsset`.
  - Eliminated redundant per-block `Map.copyOf` in `LedgerAccountingProvider.state()` via `LedgerState.blocksThisEpochView()`.
  - Eliminated 1.3M-entry `HashSet` / full-map copies at epoch boundaries (`StakeSnapshot.totalStake()`, `LedgerState.registeredStakeCount()`, direct `*DepositsTotal()`).
- **Settled credential-map sharing** (`~0.36 GB` fewer duplicate instances).

### Devnet, Private Chains & N2C Operator UX
- **Conway-at-genesis protocol parameters:** `FromGenesisParamFollower` infers birth era from `Test*HardForkAtEpoch` and builds the full 31-entry Conway parameter state (including Alonzo/Conway Plutus cost models and preserving `protocolVersion.major`, e.g. PV11) from genesis files.
- **Config & genesis hardening:** honors `ShelleyGenesisFile` / `AlonzoGenesisFile` / `ConwayGenesisFile` / `DijkstraGenesisFile` paths in `config.json`, and verifies Blake2b-256 `*GenesisHash` values fail-closed when declared.
- **From-genesis single-peer validation:** new `--enforce-from-genesis` flag for phase-1 block enforcement + single-peer from-genesis `HeaderMonitor` (VRF + KES) wiring + updated `--peers` help text.
- **N2C `query leadership-schedule --next`:** `GetCBOR(GetPoolDistr2)` / `DebugChainDepState` (tag 13) + streaming `DebugEpochState` (tag 8), plus full structured failure lists on N2C tx rejections (`CN99`/`CN105`).
- **IOG Workbench integration:** flake package + shim, `locli` `LedgerMetrics` seam, and empty-chain `ChainSync` `AwaitReply` parking (block 0 propagation `3086 ms → 93–114 ms`).

### Leios W49 & Consensus / Forge Hardening
- **Full Leios W49 support:** uncompressed BLS keys + PoP (`#6290`), duplicate-BLS rule & W49 seating (`#6226`), `refInputsCostPerMultiAssetByte` (`#6304`), 369-param `PlutusV4` cost model, `POOLUPDATE` post-SNAP adoption (`#6310`), Dijkstra `POOLREAP` scoping, W49 `LeiosNotify` wire & `bean-wallet` BLS re-registration tooling, and enacted-major forge era lifting.
- **`offerOnly=true` fix in `closure-prefetch` / `SWEEP`:** stops blind un-offered EB requests to upstream Haskell relays (eliminating `ExnLeiosUnknownBlockRequested` disconnects).
- **Leios vote echo-storm mitigation:** hybrid exact+Bloom dedup guard and vote-delivery watchdog.
- **Forge safety & epoch-boundary fixes:** `f`-derived stale-tip veto (`--forge-veto-stale-p-bound`), partition/crossing-rejoin & no-delivery veto guards (default off), equal-height short-fetch reorg recovery, and epoch-boundary ticked stake-account / delegation / deposit fixes.

### Full Codebase Audit Remediation (`audit/suite-2026-11-21`, Waves 1–4)
- **All 385 audit findings reconciled (0 unplaced):** 246 FIXED, 20 GATED (count-first default-off + counters), 11 PARTIAL, 1 COUNTERS_ONLY, 56 WONTFIX_GUARD, 9 FALSE_POSITIVE, 4 ALREADY_FIXED, 20 UPCOMING_UPSTREAM, 7 NOT_REPRODUCED/LATENT, 1 DOC_ONLY, 9 low NEEDS_OWNER_DECISION, 1 BLOCKED — integrated gate green (25,247 tests, 0 failures, 0 errors across 15 modules).
- Highlights:
  - **Storage (`CN30`):** `UtxoRun` v3 adds CRC32C integrity verification over `.dat` value bytes (v1/v2 backward-compatible on open; downgrading to a pre-v3 binary after v3 runs are written requires rebuilding those runs).
  - **Mempool (`CN78`):** held duplicates now refused (matching upstream `MEMPOOL`); relayed N2N duplicates return `UNKNOWN` without peer penalty.
  - **Ledger & Consensus (`CN18`, `CN2`, `CN16`, `CN20`, `CN44`, `CN130`, `CN137`, `CN160`, `CN182`):** crossing-block DRep-delegation major applied at tick, gated wrong-era & missing-script-witness checks, leadership verdict counters, anchored-branch boundary judging, Byron shortest-uint testnet AVVM magic, strict Mithril u64 decimal refusal, exact `POOLREAP` (`v == e`), and pre-Conway `maxTx + maxBH < maxBB` adoption guard.

---

## `v0.1.0-alpha.2` — 2026-11-23 (`c7936877d..093640123`, 241 commits)

### Portable Distributions & Packaging
- **Nix-built portable native libraries** (`packages.<system>.portable-natives`) across all 4 platforms (`linux-x86_64`, `linux-aarch64`, `darwin-aarch64`, `windows-x86_64`) with automated `release-smoke` verification.
- **Portable `libsodium` `-O2` fix** (previously built at `-O0`, giving ~12× faster VRF on Apple Silicon and ~3× on `x86_64`), plus MinGW `_FORTIFY_SOURCE` fix.

### Ledger, Accounting & Storage
- **From-genesis mainnet accounting fold** (Koios-exact across epochs 209–669), streaming accounting checkpoints past Java array size limits, and `Babbage+` `d = 0` genesis seeding.
- **History truncation & TRUST resume alignment** (`--history-retention`, shutdown seal/UTxO/nonce/checkpoint alignment, 44/44 TRUST resumes with 0 refusals).
- **LSM compaction safety:** UTxO run mappings released only once no reader is inside them.
- **Strict era output decoding:** Babbage outputs at version 7 (0 disagreements across 181M historical outputs), post-Conway outputs at version 9, and historical-era tx matching on N2C/N2N (`zw3rk/bean#1`).

### LocalStateQuery (N2C), Mithril & Leios
- **Past-point LocalStateQuery** (`HC21` per-pin undo logs behind `-Dcardano.bean.n2c.lsq.pastPoints`, default off; tip-only fallback when chain store has not folded blocks).
- **Mithril transaction-certificate hash reproduction** (`MithrilBacktestMain`: 12,353 matches / 0 mismatches), `mithril-download --artifact`, and preview backfill.
- **Leios W47 vote-window parity:** relay votes only for the newest 8 blocks (≤3 per seat), compressed-G1 signature checks, and disconnect on in-window off-curve signatures.
- **Runtime robustness:** stray interrupts no longer silently kill follow/forge/chain-select loops; `bean.block.Adopted` metric wired on all adoption paths.

---

## `v0.1.0-alpha.1` — 2026-11-15 (`c7936877d`)

Initial alpha release of `cardano-bean`.
