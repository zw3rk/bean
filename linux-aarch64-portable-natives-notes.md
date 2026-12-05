# linux-aarch64 portable natives — build notes

Scope: linux-aarch64 only. New files (disjoint; no other platform, flake, CI,
or shared file touched):

- `scripts/postprocess-linux-aarch64.sh` — GLIBC-floor + RPATH gate.
- `nix/linux-aarch64-portable-natives.nix` — self-contained derivation.
- `nix/linux-aarch64-packages.nix` — flake fragment drafting
  `packages.aarch64-linux.portable-natives` (not wired into `flake.nix`; see below).
- This file.

Worktree: `release/nix-natives` at `0e7bf8259` (matches `origin/master`;
the `RULES.md` base note `783a528aa` from the setup handoff is stale).

## Builder

The Nix aarch64-Linux builder is configured (`external-builders` lists
`aarch64-linux`; probe derivation reports `Linux aarch64`), so no ssh builder
was needed. Host: `aarch64-darwin`.

## Toolchain decision (older-glibc, not flake gcc, not zig)

- The flake's nixpkgs carries glibc 2.42; the portable baseline is glibc 2.35
  (ubuntu-22.04). A native flake-toolchain build would ship unloadable
  libraries, so a fallback was required.
- zig fallback investigated first (`zig cc -target aarch64-linux-gnu.2.35`,
  zig 0.16.0 from the pinned nixpkgs, fetched from cache): it floors GLIBC
  symbols correctly, but emits `INTERP /lib/ld-linux-aarch64.so.1`, which does
  not exist in the Nix build sandbox, so configure's run-a-program check fails
  (`configure: error: cannot run C compiled programs`). Repointing the loader
  is impossible: zig rejects `--dynamic-linker` (and `-Wl,--dynamic-linker`)
  for any link that also builds shared objects
  (`LldCannotSpecifyDynamicLinkerForSharedLibraries`), and our one `CC`
  drives both. Rejected with evidence from `/tmp/zig-probe.nix` runs.
- Older-glibc fallback adopted instead: native gcc 9.5.0 of the pinned
  nixpkgs-22.11 tarball (rev `ea4c80b39be4c09702b0cb3b42eab59e2ba4f24b`,
  nar `sha256-lHrKvEkCPTUO+7tPfjIcb7Trk6k31rz18vkyqmkeJfY=`, glibc 2.35) —
  the same glibc generation the x86_64 portable build gets from ubuntu-22.04.
  EOL-pin cost is contained: it builds only three C libraries, and the TSV
  drift check fails closed on any source change.

## RPATH finding (Nix-specific, x86_64 flow never sees it)

The Nix gcc wrapper bakes `-rpath` entries (its `-L` dirs plus the
derivation's own `$out/lib`) into every link. `patchelf --remove-rpath`
removes the DT entry but leaves the dead `.dynstr` bytes, so the byte scan
still fails. The derivation therefore suppresses rpaths at link time
(`NIX_DONT_SET_RPATH=1` + filtering the self `-rpath $out/lib` out of
`NIX_LDFLAGS`; verified byte-free with a probe derivation). libtool's own
build-tree rpath, if any, is still removed post-hoc by the postprocess
script, which now also covers the versioned alias copies (`*.so.*` — an early
`*.so`-only glob let `libsodium.so.23` / `libsecp256k1.so.2*` keep a RUNPATH)
and fails closed on any remaining `/nix/store` byte string.

## Verified result

`nix build --impure --accept-flake-config -L --expr
'(import ./nix/linux-aarch64-packages.nix { }).packages.aarch64-linux.portable-natives'`
→ `/nix/store/1klv1ai09r8x8b43v1cdly26zici1v8q-bean-portable-natives-linux-aarch64`
(buildPhase 6m44s; includes the build script's `make check` for libsodium and
libsecp256k1, which fail closed):

- `PASS: built portable natives for linux-aarch64` (`cc=gcc (GCC) 9.5.0`,
  `build_host=Linux aarch64`; pins byte-identical to
  `config/natives/native-sources.tsv`: blst 0.3.16, libsecp256k1 0.3.2,
  libsodium 1.0.18).
- `PASS: linux-aarch64 postprocess (7 libraries, GLIBC <= 2.35, no RPATH/RUNPATH)` —
  blst/secp256k1 need GLIBC ≥ 2.17, libsodium ≥ 2.33; DT_NEEDED ⊆
  libc/libpthread/loader; no INTERP issues (shared objects carry none).
- `PASS: portable distribution (8 files, 7 native binaries, no /nix/store reference,
  system-only dependencies)` via `scripts/check-distribution-portable.py --max-glibc 2.35`.

Checks on this side: `bash -n` + `shellcheck -S warning` pass on the new
script; fragment evaluates (`attrNames` → `["portable-natives"]`).

## Flake wiring (left for the merge)

`flake.nix` is untouched (sibling platform drafts merge there together).
Splice sketch (also in `nix/linux-aarch64-packages.nix`):

```nix
linuxAarch64 = import ./nix/linux-aarch64-packages.nix;
# packages.aarch64-linux = linuxAarch64.packages.aarch64-linux // <siblings>;
```

## Unresolved / out of scope

- `scripts/make-dist-cross.sh` wants a `.#bean-runtime-linux-aarch64` flake
  package (JDK + launcher around these natives); drafting that runtime is a
  separate task — this slice delivers the native libraries only.
- No on-device run (Raspberry Pi / RockPi) was performed; execution evidence
  is the builder-side `make check` suites plus the static gates above.
- One self-inflicted scare, resolved: hand-transcribed pins briefly mismatched
  the TSV (a dropped `00`), failing only the fetch; the TSV itself was
  re-read and verified correct, and the in-derivation TSV re-verification
  plus SRI conversion round-trip now guard the mirror.
