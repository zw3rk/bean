#!/usr/bin/env bash
# Cross-build a Raspberry-Pi / RockPi (linux/aarch64) node bundle FROM ANY HOST whose
# nix-daemon can build aarch64-linux (e.g. an Apple-Silicon Mac with the nix-darwin
# linux-builder). The application jars are architecture-neutral and built here by
# gradle; the JDK + native crypto libs come from nix for aarch64-linux (the flake's
# `bean-runtime-linux-aarch64` package). Unzip on a 64-bit ARM Linux board and run —
# no nix/gradle/JDK needed there.
#
# Must run inside the nix dev shell (supplies gradle + zip):
#   make dist-linux-aarch64
#
# Output: dist/cardano-bean-<version>-linux-aarch64.zip (+ the unzipped staging dir).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

command -v gradle >/dev/null || { echo "run inside the nix dev shell (make dist-linux-aarch64)" >&2; exit 2; }

# The jars must carry the commit the bundle name claims. build.gradle.kts accepts -PbeanCutSha only
# when it equals HEAD and falls back to 0.0.0-unpublished when it is absent, so without the flag this
# script shipped 0.0.0-unpublished jars inside a $(git describe)-named zip. A dirty tree cannot be
# labelled honestly at all, so it is refused rather than shipped under a commit it does not match.
[ -z "$(git status --porcelain)" ] \
  || { echo "refusing to cross-build a dirty tree: the bundle would claim a commit it does not contain" >&2; exit 1; }
SOURCE_SHA="$(git rev-parse HEAD)"
VERSION="$(git describe --tags --always 2>/dev/null || echo dev)"
NAME="cardano-bean-$VERSION-linux-aarch64"
OUT="dist/$NAME"

echo "▶ [1/4] building the application jars (installDist; architecture-neutral)…"
gradle -PbeanCutSha="$SOURCE_SHA" :node-app:installDist -q
DISTLIB="node-app/build/install/node-app/lib"
[ -d "$DISTLIB" ] || { echo "installDist produced no lib/ at $DISTLIB" >&2; exit 1; }
echo "    $(find "$DISTLIB" -name '*.jar' | wc -l | tr -d ' ') jars"

echo "▶ [2/4] building the aarch64-linux runtime layer (JDK + native crypto libs) via nix…"
echo "    (needs an aarch64-linux builder; first run downloads/builds the JDK + libs)"
RT="$(nix build --no-link --print-out-paths --accept-flake-config ".#bean-runtime-linux-aarch64")"
[ -d "$RT/jdk" ] && [ -d "$RT/lib-native" ] && [ -x "$RT/bin/cardano-bean" ] \
  || { echo "runtime layer incomplete at $RT" >&2; exit 1; }

echo "▶ [3/4] assembling $OUT …"
rm -rf "$OUT"; mkdir -p "$OUT/lib"
cp "$DISTLIB"/*.jar "$OUT/lib/"
# The runtime layer is read-only nix-store content; copy + restore write perms.
cp -RL "$RT/jdk" "$OUT/jdk"
cp -RL "$RT/lib-native" "$OUT/lib-native"
cp -RL "$RT/bin" "$OUT/bin"
chmod -R u+w "$OUT"
chmod +x "$OUT/bin/cardano-bean"

# Relocate the ELFs off /nix/store so the bundle runs on a stock (non-nix) board.
# nixpkgs ships each JDK tool as a bash WRAPPER (with a /nix/store shebang) plus the
# real binary at bin/.<tool>-wrapped; and patchelf'd the loader/rpath into /nix/store.
# The binaries only need GLIBC<=2.33 (JDK 2.17, libsodium 2.33) which every current
# Pi OS (>=2.36) satisfies, so we just repoint the ELF loader to the system ld-linux
# and let LD_LIBRARY_PATH (set by the launcher) resolve the JDK's own libs; the stale
# /nix/store rpaths are harmless (the loader skips missing dirs). The compiled code is
# untouched. Root-caused in lode/research/deployment/single-board-computer.md.
LOADER_PATH="/lib/ld-linux-aarch64.so.1"
echo "▶ [3b/4] relocating ELFs off /nix/store (system loader: $LOADER_PATH)…"
command -v patchelf >/dev/null || { echo "patchelf missing — run inside the nix dev shell" >&2; exit 2; }
# Replace each nix bash-wrapper launcher with its real (patched) ELF.
for w in "$OUT"/jdk/bin/.*-wrapped; do
  [ -f "$w" ] || continue
  real="$OUT/jdk/bin/$(basename "$w" | sed -e 's/^\.//' -e 's/-wrapped$//')"
  patchelf --set-interpreter "$LOADER_PATH" "$w"
  cp -f "$w" "$real"
done
# Drop the /nix/store glibc rpath from the native crypto libs (libc resolves from the
# system; loaded by absolute -D path so no rpath needed).
for so in "$OUT"/lib-native/*.so; do patchelf --remove-rpath "$so" 2>/dev/null || true; done
# Drop the last /nix/store references — both non-runtime: nix build metadata, and the
# `jexec` binfmt helper (runs .jar files via binfmt_misc; never used when we launch via
# `java -cp`). Leaves the bundle /nix/store-free.
rm -rf "$OUT/jdk/nix-support" "$OUT/jdk/lib/jexec"

cat >"$OUT/README.md" <<EOF
# cardano-bean $VERSION — linux/aarch64 bundle

Self-contained node for a 64-bit ARM Linux single-board computer (Raspberry Pi 5,
RockPi, …). No nix, gradle, or JDK install needed on the board.

\`\`\`
bin/cardano-bean    launcher (full node)
lib/                application jars (architecture-neutral)
lib-native/         aarch64-linux crypto libs (libsodium-vrf, blst, secp256k1)
jdk/                Temurin JDK 25 runtime (aarch64-linux)
\`\`\`

## Run
\`\`\`
BEAN_JAVA_OPTS="-Xmx3g" ./bin/cardano-bean --network preview --snapshot <snapshot-dir>
\`\`\`
Provide at runtime (not bundled): a Conway snapshot dir (\`--snapshot\`); to produce,
the pool key dirs (\`--pool-keys\`). On boot, CRY-1 must NOT print a libsodium error.
On a memory-constrained board set the heap (the on-heap UTxO needs it): see
lode/runbooks/sbc-deployment.md. Mainnet validating is not yet supported on small
boards (on-heap UTxO ≈ 24 GB until ADR-0010 lands).
EOF

echo "▶ [4/4] zipping…"
( cd dist && rm -f "$NAME.zip" && zip -qr "$NAME.zip" "$NAME" )
echo "✓ dist/$NAME.zip  ($(du -sh "dist/$NAME.zip" | cut -f1)) — copy to a 64-bit ARM Linux board and run bin/cardano-bean"
