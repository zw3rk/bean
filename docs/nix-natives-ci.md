# Nix portable natives: CI wiring

The release packages bundle three native libraries (libsodium-vrf, blst, libsecp256k1).
They are built portably in CI by the `natives` job of
[.github/workflows/release-smoke.yml](../.github/workflows/release-smoke.yml), one job per
platform, and consumed downstream by the `assemble` job exactly as before.

## Producers

Primary: flake `packages.<system>.portable-natives` (Nix). The per-platform matrix column
`nix_package` in release-smoke.yml is the contract the flake must satisfy:

| platform | runner | flake output |
|---|---|---|
| linux-x86_64 | ubuntu-22.04 | `packages.x86_64-linux.portable-natives` |
| linux-aarch64 | ubuntu-22.04-arm | `packages.aarch64-linux.portable-natives` |
| darwin-aarch64 | macos-15 | `packages.aarch64-darwin.portable-natives` |
| windows-x86_64 | ubuntu-22.04 (MinGW-w64 cross) | `packages.x86_64-linux.portable-natives-windows-x86_64` |

Every output is a directory with `lib-native/` (the shared libraries as regular files, plus the
versioned alias names) and `natives.properties` carrying the same metadata keys
`scripts/build-portable-natives.sh` emits: `platform`, `build_host`, `cc`, and per component
`native.<name>.{version,source,source_sha256,build}` (darwin additionally
`macosx_deployment_target`), with the pinned sources from `config/natives/native-sources.tsv`.

Fallback: `scripts/build-portable-natives.sh` (pinned-source build, no Nix). The workflow tries
`nix build` first and falls back to the script on failure, with a `::warning::` annotation, so a
missing or red Nix build never blocks a release. The fallback — and the stock-toolchain steps
that serve it — stay until the Nix build is green on all four platforms; then the fallback
branch is removed and `scripts/build-portable-natives.sh` is marked deprecated.

## Gates (fail the natives job)

`scripts/check-natives-portable.sh <dir> --platform <platform>` runs in the natives job, before
the artifact upload, and fails closed unless:

* `natives.properties` carries the script-identical metadata above, with `platform` matching the
  matrix platform and 64-hex `source_sha256` digests;
* the optimisation guard holds: the autotools builds (libsodium, libsecp256k1) name an `-O`
  level in their recorded build flags, and the blst build string carries `__BLST_PORTABLE__`
  (without it, build.sh bakes in the build host's ADX and the library dies with SIGILL elsewhere);
* `lib-native/` passes `scripts/check-distribution-portable.sh`: no `/nix/store` byte string in
  any file, ELF with a system loader / glibc-base-only `DT_NEEDED` / `GLIBC <= 2.35`, Mach-O
  with system/`@rpath`-only loads and minimum macOS 11.0, PE with Windows-system-only imports.

The `install-test` jobs keep running the same portability gate on the unpacked package, so a
violation is caught twice: at the natives build and at the installed package.

## Owner CI rule

Nix in CI is stock `cachix/install-nix-action` plus `nix-community/cache-nix-action`, through
the local `.github/actions/setup-nix` composite action (pinned SHAs, flake `nixConfig`
substituters, store cache keyed on `flake.lock`). Nothing from DeterminateSystems or FlakeHub
is used, here or anywhere in CI.
