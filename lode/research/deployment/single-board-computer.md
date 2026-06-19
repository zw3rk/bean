---
type: Research
title: "Single-board-computer (Raspberry Pi / RockPi) feasibility"
---

# Single-board-computer (Raspberry Pi / RockPi) feasibility

- **Date:** 2026-06-19
- **Question:** what does it take to build, deploy, and run cardano-bean on a
  Raspberry Pi or RockPi-class ARM single-board computer (SBC)?
- **Companion how-to:** [../../runbooks/sbc-deployment.md](../../runbooks/sbc-deployment.md)

## Verdict

| Target | Verdict | Gating factor |
|---|---|---|
| Follow only (no validation) | ✅ comfortable, even 4 GB | — |
| **Preview, validating** | ✅ feasible on an **8 GB** board + NVMe | on-heap UTxO (~1–2 GB heap) |
| Preprod, validating | ⚠️ borderline (8–16 GB) | on-heap UTxO size |
| **Mainnet, validating** | ❌ **not yet** | on-heap UTxO ≈ 24 GB until [ADR-0010](../../decisions/0010-off-heap-ledger-storage.md) lands |

**The blocker is memory, not architecture.** Everything architecture-specific
already supports `aarch64-linux` (verified below). The only thing keeping bean off
a Pi for mainnet is that the **UTxO/ledger state is still on-heap**.

## What is architecture-specific

bean is pure JVM bytecode (portable) plus a handful of **native crypto libraries**
loaded via FFM. The native libs are the only arch-bound runtime artifacts:

| Native lib | When loaded | SBC impact |
|---|---|---|
| **libsodium-vrf** (IOG fork) | **at boot — required** (VRF *and* CRY-1: consensus Ed25519 verify uses libsodium) | must ship the **aarch64** build |
| **blst** (`libblst`) | lazy — Plutus `bls12_381_*` (M5, phase-2) | aarch64 build needed once phase-2 runs |
| **libsecp256k1** | lazy/optional — BC-Schnorr is the active path | rarely needed |
| **ed25519-batch** (in-repo Rust cdylib) | optional — settled-history replay fast path only | not needed to follow/validate live; needs a Rust toolchain to build (`make ed25519-batch-lib`) |

Native loading is architecture-agnostic by construction: each lib resolves via
`System.mapLibraryName(...)` against the loader path (or an explicit
`-Dcardano.bean.lib*.path`), and sizes are queried from the library at load — no
hard-coded path, arch, or size. Supply the **aarch64** `.so`s and it works.

> **`libsodium-vrf` must be the IOG VRF fork** (`crypto_vrf_*` draft-03 symbols),
> not a distro's stock libsodium — stock libsodium lacks the VRF symbols, and
> since CRY-1 it is also required at boot for consensus Ed25519. It comes from the
> iohk-nix `crypto` overlay (`flake.nix`). The `make dist` bundle carries it.

## Evidence (verified 2026-06-19 on this aarch64-darwin host)

1. **The flake evaluates for `aarch64-linux`** — `nix eval
   .#devShells.aarch64-linux.default.name` ⇒ `cardano-bean`. No `meta.platforms`
   exclusion.
2. **Every toolchain/native derivation resolves for `aarch64-linux`** (valid drv
   path): `temurin-bin-25` ✓ (binary JDK fetch — Adoptium ships aarch64 Linux),
   `gradle_9` ✓, `jextract` ✓, `libsodium-vrf` ✓, `secp256k1` ✓ (and `blst` is in
   the same overlay).
3. **The Java build compiles on this Mac.** `gradle assemble` ⇒ `BUILD
   SUCCESSFUL`, including the `application` plugin's `installDist`/`distTar`. The
   produced jars + start scripts are architecture-neutral.
4. **FFM/Panama is finalized in JDK 25** and supported on aarch64 — the
   `--enable-native-access` downcall path is identical across arches.

## Can we build it on *this* machine?

Two halves, two answers:

- **Java / Gradle distribution — yes, fully, here.** `gradle assemble` /
  `installDist` produce portable jars on this aarch64-darwin host; nothing about
  the JVM build is arch-bound.
- **aarch64-linux *builds* — yes, this machine can.** Verified 2026-06-19: `nix
  build` of an aarch64-linux derivation runs a real aarch64-linux ELF builder and
  returns `uname -sm` = **`Linux aarch64`**. The builder is opaque at user level
  (`nix config show` lists no aarch64-linux platform and empty `builders`, and the
  build log shows no `ssh://`), so the capability lives in the **nix-daemon's own
  linux-builder path** — consistent with `apple-virt` in `system-features`. It was
  *intermittently down* during this investigation (a probe first failed with
  *"Failed to find a machine for remote build! required (system): (aarch64-linux)"*,
  then worked once the builder was brought online), so confirm it is up before
  relying on it. ⇒ The Pi's native libs (libsodium-vrf, blst, secp256k1) — and,
  with a packaged flake output, a whole closure — can be built **here**.
- **A *relocatable, no-nix-needed* Linux/aarch64 bundle — `make dist-linux-aarch64`.**
  Plain `make dist` (`scripts/make-dist.sh`) assembles in the *current shell*
  (aarch64-darwin) — host `gradle` + `$JAVA_HOME` + dev-shell dylibs — so it emits a
  **darwin/arm64** bundle. The cross target builds the arch-neutral jars on the host
  and pulls the **aarch64-linux** JDK + native libs from the flake's
  `packages.bean-runtime-linux-aarch64` derivation (`scripts/make-dist-cross.sh`),
  then **patchelf-relocates the ELFs off `/nix/store`** and zips a Pi-ready bundle.
  Statically verified: `bin/java`'s loader is the system `/lib/ld-linux-aarch64.so.1`,
  every NEEDED lib is base-system glibc (`libc/libm/libpthread/librt/libdl` — not even
  `libstdc++`/`libgcc`), and the bundle has **zero `/nix/store` references**. (One
  honest gap: actual JVM boot on physical Pi hardware is unverified from a Mac.)

  Two issues had to be solved to get here, both root-caused 2026-06-19:
  - **`separateDebugInfo` vs the nlb virtiofs store.** The builder is IOG's
    `nix-linux-builder` (nlb) **v0.3.0** (latest), which *by design* mounts `/nix/store`
    over **virtiofs**; Apple virtiofs does not honor `chmod`/`DAC_OVERRIDE` for the
    uid-0 build (nlb's `nixbld` is uid 0, identity uid_map — verified: ext4 `/build`
    write-after-0444 OK, virtiofs `$out` DENIED). `libsodium-vrf` is the **only** dep
    with `separateDebugInfo = true`; its `-debug` source overlay's read-only
    `install-sh` must be rewritten by `patch-shebangs` in `$out` → fails. Almost no
    package enables it, so nlb builds everything else (and IOG's CI) fine — a narrow
    intersection, no upstream issue. **Fix:** the bundle's libsodium-vrf uses
    `separateDebugInfo = false` (a deployment bundle never needs `-debug`; compiled VRF
    unchanged).
  - **Nix binaries are `/nix/store`-bound.** The nixpkgs JDK's ELF loader is a
    `/nix/store` `ld-linux` and its tools are bash wrappers with `/nix/store` shebangs,
    so the raw bundle only ran where the nix closure existed. **Fix:** the binaries
    need only `GLIBC ≤ 2.33` (JDK 2.17, libsodium 2.33) — under any current Pi OS
    (`≥ 2.36`) — so patchelf repoints each loader to the system `ld-linux`, replaces the
    wrappers with their real binaries, strips the `/nix/store` rpaths, and the launcher
    sets `LD_LIBRARY_PATH` to the bundled JDK libs.

## The memory reality (the real constraint)

- **Block store is already off-heap** — `storage/ImmutableDb` keeps only an offset
  index on heap and reads block bytes from disk
  ([ADR-0006](../../decisions/0006-off-heap-storage.md), done).
- **UTxO/ledger state is still on-heap** —
  [ADR-0010](../../decisions/0010-off-heap-ledger-storage.md) (off-heap UTxO via
  `MemorySegment`) is *implementation in progress*. The canonical Haskell node
  needs ~24 GB for the mainnet UTxO; bean's ~256 MB target depends on this landing.
- **Preview** UTxO is ~370 MB MemPack on disk → roughly **1–2 GB on the Java heap**
  as live objects. Fits an 8 GB board with headroom; a 4 GB board is risky for
  validating.

**Heap on the node run path is not yet capped.** A JVM hardening flag set
(`-XX:+UseZGC -Xmx<n>g -XX:+ExitOnOutOfMemoryError -Xss<n>m` + confined native
access) is a Tier-0 *recommendation* in
[java-hardening-toolchain.md](../tooling/java-hardening-toolchain.md) but **not yet
wired** into `make node` / `run-node.sh`. For SBC, set the heap explicitly:

- **`make dist` bundle:** `BEAN_JAVA_OPTS="-Xmx3g" ./bin/cardano-bean …` (the
  launcher now forwards `BEAN_JAVA_OPTS` to the JVM).
- **`make node` (dev/nix run):** no heap knob today — wiring the planned hardening
  flags would add one; until then the JVM default (¼ of RAM) applies.

## Hardware recommendations

- **64-bit OS, mandatory** — JDK 25 + FFM need `aarch64`. Pi OS 64-bit / Ubuntu
  arm64 / NixOS aarch64. No 32-bit, no Pi 3 / Pi Zero.
- **8 GB+ board** for Preview validating (Pi 5 8 GB, RockPi 8–16 GB).
- **NVMe SSD strongly recommended** — `ImmutableDb` does random block reads from
  disk; SD cards are slow and wear out. RockPi or Pi 5 + NVMe HAT.
- **Disk budget (Preview):** snapshot ~400 MB + chain tail (~1.3 GB minimal fetch,
  ~14 GB full immutable DB).

## Open items (need real hardware — could not verify from this Mac)

1. **Actual build + run on aarch64 hardware** (we proved evaluation + the Java
   build, not on-device execution) — in particular a `make dist` run on an
   aarch64-linux box producing a Linux/arm64 bundle.
2. Whether substituters **cache** the aarch64 derivations or build from source
   (affects first-run time only).
3. **Real heap/RSS** of a Preview validating sync on-device, to fix the right
   `-Xmx` per board (feeds the planned hardening-flag values).
