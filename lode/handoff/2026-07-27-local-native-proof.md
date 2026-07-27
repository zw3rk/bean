---
type: Report
title: "Local current-platform native split proof handoff"
date: 2026-07-27
---

# Local current-platform native split proof handoff

## Landing state

Work is on `split/local-native-proof-a022b34fb`, based exactly on
`a022b34fb1221b4d9157ce30d11797b997036083`. RED is the commit range
`2d7921a8be5e25e5ac0f5cad84c4115ee25a7d52..ed5331439`; GREEN is
`3418c9a8c830485292b836cc9c7b51ac4254278d`. It is not merged or pushed.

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

No production native proof was run. The production coordinator must wait for the final candidate C
so its source SHA/tree and current-platform evidence bind the actual candidate. The split acceptance
packager/runner must consume the independently reviewed immutable bundle before claiming these
three rows. Cross-platform D08 stays open.

## Verification

- `bash scripts/test/local-split-native-proof-test.sh` — PASS. This covers two no-local/no-hardlink
  fixture runs plus wrong source/platform/rows, every exact non-skipped JUnit testcase, missing
  secp loadability, forged/swapped logs and arguments, same/nested authority roots, colliding
  caches, clone alternates/shared inodes, native/tool mutation, extra/truncated/malformed payload,
  and writable/symlink/hardlink rejection.
- `/nix/store/5lr3z3mqgj186p8drycnnkxh7zs13kf0-shellcheck-0.11.0-bin/bin/shellcheck
  scripts/architecture/run-local-split-native-proof.sh
  scripts/architecture/verify-local-split-native-proof.sh
  scripts/test/local-split-native-proof-test.sh` — PASS.
- `bash -n` on all three shell files, `git diff --check`, and `bash scripts/lode-index.sh --check`
  after refreshing the index — PASS.

Scheduled forge-PDF regeneration was active during the synthetic work. No Nix environment, real
Gradle, Java, Cargo/Rust build, formatter, remote, deployment, or live action was started.

## Next safe move

Obtain an independent review of GREEN `3418c9a8c`, then rebase/linearize it with the other accepted
split proof slices. At final candidate C, run the real two-run current-platform proof with the exact
immutable Nix tools and bind its accepted bundle into the C/T acceptance evidence.
