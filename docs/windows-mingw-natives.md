# Windows x86_64 natives (MinGW-w64)

Track notes for the Windows leg of the portable natives: how the three
bundled DLLs (libsodium-vrf, blst, libsecp256k1) are built, what they may
import, and how that is verified on windows-2022.

## Sources

Pinned archives: [native-sources.tsv](../config/natives/native-sources.tsv)
(same tree the Nix dev shell compiles). The portable build and the Nix
build compile the same sources; the stager records url + sha256 in the
distribution provenance and SBOM.

## Build

Canonical path (release-smoke `natives` job, ubuntu-22.04 runner):

```sh
sudo apt-get install -y gcc-mingw-w64-x86-64 binutils-mingw-w64-x86-64
scripts/build-portable-natives.sh --platform windows-x86_64 \
  --output "$RUNNER_TEMP/natives-windows-x86_64"
cat "$RUNNER_TEMP/natives-windows-x86_64/natives.properties"
```

MinGW specifics (see `build-portable-natives.sh`): `--host=x86_64-w64-mingw32`,
`-fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0` (Ubuntu
fortifies `-O2` builds by default; the `__memcpy_chk` reference would pull
in libssp, which is not linked), `-static-libgcc` (no
`libgcc_s_seh-1.dll` import ships), blst `flavour=mingw64
-D__BLST_PORTABLE__` (no build-host ADX baked in). The `-O2` level is
guarded: a configured Makefile without `-O[12s]` is refused.

Nix equivalent (draft, for review — not yet wired into `flake.nix`):

- [nix/windows-mingw-natives.nix](../nix/windows-mingw-natives.nix),
  intended as `packages.x86_64-mingwW64.portable-natives` via
  `pkgs.pkgsCross.mingwW64.callPackage`. Same pins, flags, output layout
  (`lib-native/*.dll` + `natives.properties` with the same keys, so
  `scripts/stage-local-node-distribution.sh` accepts it unchanged).

## DLL import contract

Each DLL imports **only** Windows system DLLs:

| DLL | Expected imports |
| --- | --- |
| `libsodium.dll` | `KERNEL32.dll`, `msvcrt.dll`/`ucrtbase.dll` |
| `libsecp256k1.dll` | `KERNEL32.dll`, `msvcrt.dll`/`ucrtbase.dll` |
| `libblst.dll` | `KERNEL32.dll`, `msvcrt.dll`/`ucrtbase.dll` |

The enforced allow-list is `PE_ALLOWED` in
[scripts/check-distribution-portable.py](../scripts/check-distribution-portable.py):
`kernel32`, `ntdll`, `msvcrt`, `ucrtbase`, `advapi32`, `bcrypt`, `ws2_32`,
`user32`, `api-ms-win-(crt|core)-*`. Anything else — notably
`libgcc_s_seh-1.dll`, `libwinpthread-1.dll`, or any `/nix/store` path —
fails the gate. `advapi32`/`bcrypt` appear because libsodium reads Windows
CNG randomness; they are system DLLs, not third-party dependencies.

## Checks

1. `scripts/windows-postprocess-natives.sh <natives-dir>` — strips debug
   info, dumps `objdump -p` imports to `<natives-dir>/dll-imports.txt`,
   refuses non-system imports, `/nix/store` byte strings, missing `-O`
   levels, and symlinks. Runs on the Linux cross-build host.
2. `scripts/check-distribution-portable.sh <unpacked-dist>` — the release
   gate; runs on **windows-2022** in release-smoke (`install-test-windows`,
   `shell: bash`, step "3. Portability gate"), then
   `scripts\smoke-distribution.ps1` proves `--help`, `native-smoke`
   (`NODE_DISTRIBUTION_NATIVE_OK`), `local-n2c` + `query-tip`, and the
   no-Java refusal on a stock Windows image.

## windows-2022 evidence (to fill on the next release-smoke run)

- [ ] `natives (windows-x86_64)` job green; `dll-imports.txt` artifact shows
      only the imports in the table above.
- [ ] `install-test (windows-2022)` job green: portability gate PASS,
      `BEAN_SMOKE_LOCAL_N2C_OK`, no-Java refusal prints install instructions.

## Gaps

- The `nix/windows-mingw-natives.nix` draft has not been evaluated
  (`nix build .#portable-natives` needs the `flake.nix` wiring, which is
  outside this track's disjoint file set); `nix-instantiate --parse`
  syntax-checked only.
- No `pkgsCross.mingwW64` build has been run in this track (this host is
  macOS; MinGW cross packages install on the ubuntu-22.04 runner).
- `objdump -p` import dumps still need a windows-2022 run to close the
  evidence loop; the existing `install-test-windows` portability step is
  the vehicle.
