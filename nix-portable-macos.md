<!-- Copyright 2026 zw3rk pte. ltd. -->
<!-- Copyright 2026 Moritz Angermann <moritz@zw3rk.com> -->

# nix-portable-macos — darwin-aarch64 natives progress

Owner: macOS aarch64 slice. Disjoint from the Linux/Windows/CI slices:
new files only under `nix/portable/` and `scripts/`; no shared file touched.

## (1) Nix libs built (aarch64-darwin, flake + iohkNix overlays)

Resolved via `nix develop --command` (flake's own overlay composition):

| component | store path | version |
|---|---|---|
| libsodium-vrf | `/nix/store/9wp71p8zasg9j84d6r9pr45vdir66gs1-libsodium-vrf-1.0.18/lib` | 1.0.18 |
| libsecp256k1 | `/nix/store/5hy5ffwjzxprrbvpz6vjribh60m274k8-secp256k1-0.3.2/lib` | 0.3.2 |
| blst | `/nix/store/5n9iiqf7k4j9xvikinca13zjp0n9f4xh-blst-0.3.16/lib` | 0.3.16 |

Versions match `config/natives/native-sources.tsv` exactly (1.0.18 / 0.3.2 / 0.3.16).

`otool -L` (install name + dependencies):

- `libsodium.23.dylib`: id `/nix/store/…-libsodium-vrf-1.0.18/lib/libsodium.23.dylib`, needs only `/usr/lib/libSystem.B.dylib`.
- `libsecp256k1.2.dylib`: id `/nix/store/…-secp256k1-0.3.2/lib/libsecp256k1.2.dylib`, needs only `/usr/lib/libSystem.B.dylib`.
- `libblst.dylib`: id `/nix/store/…-blst-0.3.16/lib/libblst.dylib`, needs only `/usr/lib/libSystem.B.dylib`.

Raw `grep -c /nix/store` on the shipped bytes: 1 hit per dylib (the LC_ID itself).
`LC_BUILD_VERSION` minos on all three: **14.0** (nixpkgs toolchain SDK).

## (2) Post-process

`scripts/postprocess-darwin-natives.sh <sodium-lib> <secp-lib> <blst-lib> <out>`:
copies into a new dir, `install_name_tool -id @rpath/<versioned>`, re-signs,
lays out byte-identical versioned copies exactly like the darwin branch of
`scripts/build-portable-natives.sh`, then execs the draft check.
Verified on copies in `/tmp/darwin-out`: zero `/nix/store` bytes afterwards,
`otool -L` shows `@rpath/…` + `/usr/lib/libSystem.B.dylib` only.

## (3) Draft flake output + metadata

`nix/portable/darwin.nix` (DRAFT, not wired into `flake.nix`): derivation
`bean-portable-natives-darwin-aarch64` mirroring
`build-portable-natives.sh --platform darwin-aarch64` — same TSV pins, same
configure flags (`--enable-static`; `--enable-benchmark=no
--enable-module-recovery`; `build.sh -shared -D__BLST_PORTABLE__`), explicit
`-O2`, `-mmacosx-version-min=11.0`, `@rpath` install names — emitting the same
`natives.properties` keys the stager copies into provenance/SBOM.
Wiring left for the owner: `packages.aarch64-darwin.portable-natives =
pkgs.callPackage ./nix/portable/darwin.nix { };` (`nix-instantiate --parse`
and `nixfmt --check` pass).

## (4) Draft check

`scripts/check-darwin-natives.sh <libdir>`: runs
`check-distribution-portable.sh --max-macos 11.0` (no `/nix/store` strings,
Mach-O loads restricted to `@rpath/`/`@loader_path/`/system, `LC_RPATH`
restricted, minos gate) and asserts every `LC_ID_DYLIB` is `@rpath/…`.
The `-O` guard stays at build time (`build_autotools` refuses a Makefile
without an `-O` level); a dylib on disk no longer carries its Makefile.
`bash -n` and `shellcheck` (nixpkgs) pass on both new scripts.

## Key finding

Post-processed Nix dylibs pass everything **except** minos: 14.0 > 11.0
baseline, and `install_name_tool` cannot lower minos. So Nix-built dylibs are
local-verification only — the script fails closed on them — and the shippable
darwin-aarch64 libraries must come from `build-portable-natives.sh`
(`-mmacosx-version-min=11.0`).

## Files touched (new, this slice)

- `scripts/postprocess-darwin-natives.sh`
- `scripts/check-darwin-natives.sh`
- `nix/portable/darwin.nix`
- `nix-portable-macos.md` (this file)

## Unresolved / not mine

- `RULES.md` does not exist in the worktree (nor in the parent checkout);
  followed `AGENTS.md` boundary instead (new files only, no push, license
  headers, no Linux/Windows/CI files touched).
- `packages.aarch64-darwin.portable-natives` flake wiring intentionally not
  applied (would edit shared `flake.nix`); one-liner noted above.
- `nix/portable/darwin.nix` is parse- and format-checked but never built
  (full derivation build left for the owner; pins/flags mirror the script).
- Sibling slices are concurrently adding nearby files
  (`scripts/check-natives-portable.sh`, `docs/*-natives.md`); left untouched.
