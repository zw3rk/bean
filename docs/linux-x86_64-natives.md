# Linux x86_64 portable natives

Copyright 2026 zw3rk pte. ltd., Moritz Angermann <moritz@zw3rk.com>, Apache-2.0.

Track notes for `packages.x86_64-linux.portable-natives`: the Nix-built
equivalent of `scripts/build-portable-natives.sh --platform linux-x86_64`.

## What was measured (2026-11-23, `x86_64-linux-1.zw3rk.com`)

Built the exact flake.lock pins (`nixpkgs 331800de5053`,
`iohkNix 9de00113c11b`) natively on x86_64-linux:

- `libsodium-vrf-1.0.18` (`/nix/store/3b0fc8fg2wj425dlp6m6j30izsl48x1v-…`)
- `secp256k1-0.3.2` (`/nix/store/8z89jak7x78ajn818ivb3b1j43wgh77i-…`)
- `blst-0.3.16` (`/nix/store/km1c2fzvy8lp5zn19d3ap4jql1cqqsk6-…`)

| library | RUNPATH (as built) | max GLIBC (`objdump -T` and `readelf -V` agree) |
|---|---|---|
| `libsodium.so.23.3.0` | `/nix/store/57iz36553175g3178pvxjij8z5rcsd4n-glibc-2.42-61/lib` | GLIBC_2.33 |
| `libsecp256k1.so.2.0.2` | same glibc-2.42 store path | GLIBC_2.4 |
| `libblst.so` | same glibc-2.42 store path | GLIBC_2.4 |

After `patchelf --remove-rpath` on writable copies, `patchelf --print-rpath`
reports empty for all three, and the GLIBC maxima are unchanged
(patchelf rewrites only the dynamic section, not the symbol versions).

## Decision

- **Floor 2.35 holds for the current pins**: every library needs only
  GLIBC <= 2.33 symbols despite the glibc-2.42 stdenv, so **no
  older-glibc-stdenv or zig-cc rebuild is needed**. The Nix expression
  builds with the default stdenv and strips the RUNPATH with patchelf.
- **Fallback if the gate ever goes red** (a future nixpkgs bump pulling in
  a GLIBC > 2.35 symbol): rebuild with `zig cc -target
  x86_64-linux-gnu.2.35`. Chosen over an older-glibc stdenv because the
  pinned nixpkgs carries **no** `glibc_2_35` package (`nix eval`:
  `glibc_2_35 = false`, `stdenv.cc.libc.version = "2.42"`), while `zig`
  is available (`zig = true`).
- The fail-closed enforcement is `scripts/check-natives-portable.sh
  --platform linux-x86_64 --max-glibc 2.35`, which rejects any
  `/nix/store` string, any RPATH/RUNPATH, any non-base DT_NEEDED, any
  GLIBC > 2.35, and any `native.<name>.build` without `-O1/-O2/-O3/-Os`.
  `scripts/linux-x86_64-check-natives.sh` pins those arguments and prints
  the per-library GLIBC maxima.

## Files (this track only; `flake.nix` wiring is out of scope)

- `nix/linux-x86_64-portable-natives.nix` — draft
  `packages.x86_64-linux.portable-natives`: same pinned sources and flags
  as the script (`--enable-static`; `--enable-benchmark=no
  --enable-module-recovery`; `build.sh -shared -D__BLST_PORTABLE__`),
  explicit `CFLAGS=-O2` with the `-O` guard, upstream `check` phase (the
  binaries run natively), versioned `.so` aliases as byte-identical
  copies, `patchelf --remove-rpath` with an empty-rpath assertion, and
  `natives.properties` with the script-identical keys.
- `scripts/linux-x86_64-check-natives.sh` — draft checks wrapper.
- This notes file.

## Verification

- Nix builds on `x86_64-linux-1.zw3rk.com`: cache hits, all three
  derivations realised; `readelf -d` / `objdump -T` / `readelf -V` /
  `patchelf --print-rpath` outputs recorded in the table above.
- `nix eval` against the pinned nixpkgs confirmed `glibc_2_35 = false`,
  `zig = true`, `stdenv.cc.libc.version = "2.42"`.
- The `.nix` draft itself is **not** evaluated here: the local host is
  `darwin-arm64` and `flake.nix` wiring is a separate track, so
  `nix build …#portable-natives` and the `check-natives-portable.sh`
  pass stay with the wiring/CI track on an x86_64-linux runner.
