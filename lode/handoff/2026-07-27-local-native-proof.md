---
type: Report
title: "Local current-platform native split proof handoff"
date: 2026-07-27
---

# Local current-platform native split proof handoff

## Landing state

Work is on `split/local-native-proof-a022b34fb`, based exactly on
`a022b34fb1221b4d9157ce30d11797b997036083`. It is not merged or pushed.

## Read first

- `config/architecture/r12-native-proof-rows.tsv`
- `scripts/test/local-split-native-proof-test.sh`
- `lode/plan/2026-07-18-repository-boundaries-and-lean-execution.md`

## Accepted design

The proof format is `bean-local-split-native-proof-v1` and closes exactly the current-platform
machine-evidence rows `NATIVE-CRYPTO`, `NATIVE-NODE.DIFFUSION`, and `NATIVE-STORAGE`. It repeats the
fixed test commands in two fresh no-local clones with separate initially absent Gradle, Cargo, and
Rust target directories. The executing tool checkout and candidate source checkout are themselves
separate clean exact-SHA no-local/no-hardlink clones. It binds and rechecks the source commit/tree,
canonical immutable tool path/mode/device/inode/bytes/version and exact expected arguments, native
library source identities and private sealed no-hardlink snapshots, command logs, JUnit XML, result
properties, and complete bundle inventory.

Crypto evidence exercises libsodium Ed25519, blst BLS12-381, the Rust-built ed25519-dalek batch
cdylib, and `NodeDistributionNativeSmokeMain`, including `System.load` of libsecp256k1. The active
production secp256k1 implementation remains the reviewed BouncyCastle composition; this proves the
packaged native library is loadable, not that production Plutus secp calls use it.

The `NATIVE-NODE.DIFFUSION` census row remains owned by the `node-diffusion` module. Its present
current-platform process-memory probe is compiled and run from `node-app`; that evidence location
does not transfer ownership of the row. The verifier requires every exact testcase in the three
crypto classes, including all five non-skipped `Ed25519BatchNativeTest` methods.

## Blockers and pickup points

The proof is current-platform only: Darwin or Linux on aarch64 or x86_64. Cross-platform decision
D08 remains OPEN. No remote, deployment, durable publication, live-system, or credential authority
is granted.

At the RED checkpoint, the fixture contract exists and the coordinator/verifier intentionally do
not. Implement those scripts without weakening the adversarial checks.

## Verification

The RED fixture must fail because the coordinator is absent. Scheduled forge-PDF regeneration was
active, so no Nix, Gradle, Java, Rust build, or formatter was started.

## Next safe move

Implement the source-bound coordinator and verifier, run the synthetic fixture and static shell
checks, freeze GREEN, then obtain an independent review before any integration.
