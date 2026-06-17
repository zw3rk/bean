#!/usr/bin/env bash
# Build a self-contained, relocatable cardano-bean node bundle: unzip on a matching host (same
# OS+arch) and run — NO nix, gradle, or JDK install needed there. Bundles the application jars, the
# native crypto libraries (libsodium-vrf, blst, secp256k1), a Temurin JDK runtime, and a launcher.
#
# Must run inside the nix dev shell (it supplies the JDK + the crypto dylibs):
#   make dist           (== nix develop -c scripts/make-dist.sh)
#
# Output: dist/cardano-bean-<version>-<os>-<arch>.zip  (and the unzipped staging dir beside it).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

OS="$(uname -s | tr '[:upper:]' '[:lower:]')"      # darwin | linux
ARCH="$(uname -m)"                                  # arm64 | x86_64
LIBEXT="$([ "$OS" = darwin ] && echo dylib || echo so)"
VERSION="$(git describe --tags --always --dirty 2>/dev/null || echo dev)"
NAME="cardano-bean-$VERSION-$OS-$ARCH"
OUT="dist/$NAME"

command -v gradle >/dev/null || { echo "run inside the nix dev shell (make dist)" >&2; exit 2; }
[ -n "${JAVA_HOME:-}" ] || { echo "JAVA_HOME unset — run inside the nix dev shell" >&2; exit 2; }

echo "▶ [1/5] building the application distribution (installDist)…"
gradle :node-app:installDist -q
DISTLIB="node-app/build/install/node-app/lib"
[ -d "$DISTLIB" ] || { echo "installDist produced no lib/ at $DISTLIB" >&2; exit 1; }

rm -rf "$OUT"; mkdir -p "$OUT/lib" "$OUT/lib-native" "$OUT/bin"
cp "$DISTLIB"/*.jar "$OUT/lib/"
echo "    $(find "$OUT/lib" -maxdepth 1 -type f | wc -l | tr -d ' ') jars"

echo "▶ [2/5] bundling native crypto libs…"
# Each crypto dylib resolves from the dev-shell library path; copy the REAL file (deref symlinks).
copy_native() { # leaf
  local leaf="$1" d
  for d in $(printf '%s:%s:%s' "${DYLD_FALLBACK_LIBRARY_PATH:-}" "${DYLD_LIBRARY_PATH:-}" "${LD_LIBRARY_PATH:-}" | tr ':' ' '); do
    if [ -f "$d/$leaf" ]; then cp -L "$d/$leaf" "$OUT/lib-native/$leaf"; echo "    $leaf"; return 0; fi
  done
  echo "    ⚠ $leaf NOT FOUND on the library path (skipped)"
}
copy_native "libsodium.23.$LIBEXT"   # libsodium-vrf — REQUIRED (VRF + CRY-1 Ed25519 at boot)
copy_native "libblst.$LIBEXT"        # BLS12-381 — lazy (Plutus phase-2)
copy_native "libsecp256k1.$LIBEXT"   # Schnorr — lazy/optional (BC-Schnorr is the active path)

echo "▶ [3/5] bundling the JDK runtime ($(basename "$JAVA_HOME"))…"
# Canonical JDK home (…/Contents/Home on macOS); java uses @rpath + libSystem ⇒ relocatable.
JDK_HOME="$(cd "$(dirname "$(readlink -f "$JAVA_HOME/bin/java")")/.." && pwd)"
cp -RL "$JDK_HOME" "$OUT/jdk"

echo "▶ [4/5] writing launcher + README…"
cat >"$OUT/bin/cardano-bean" <<'LAUNCH'
#!/usr/bin/env bash
# cardano-bean — unzip-and-run launcher for the full node (FullNodeMain). Uses the bundled JDK +
# native crypto libs; all args pass through. Example:
#   ./bin/cardano-bean --network preview --snapshot <snapshot-dir> --producer --pool-keys <d1,d2,...>
# Override the main class with BEAN_MAIN=<fqcn> (e.g. the forge-serve devnet driver).
# Pass JVM options (heap etc.) with BEAN_JAVA_OPTS — needed on memory-constrained boards, where the
# JVM's default heap (¼ of RAM) is too small for the on-heap UTxO; e.g. BEAN_JAVA_OPTS="-Xmx3g".
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
EXT="$([ "$(uname -s)" = Darwin ] && echo dylib || echo so)"
MAIN="${BEAN_MAIN:-com.zw3rk.bean.node.FullNodeMain}"
exec "$HERE/jdk/bin/java" --enable-native-access=ALL-UNNAMED \
  --add-exports=java.base/sun.net.dns=ALL-UNNAMED \
  ${BEAN_JAVA_OPTS:-} \
  -Dcardano.bean.libsodium.path="$HERE/lib-native/libsodium.23.$EXT" \
  -Dcardano.bean.libblst.path="$HERE/lib-native/libblst.$EXT" \
  -Dcardano.bean.libsecp256k1.path="$HERE/lib-native/libsecp256k1.$EXT" \
  -cp "$HERE/lib/*" "$MAIN" "$@"
LAUNCH
chmod +x "$OUT/bin/cardano-bean"

cat >"$OUT/README.md" <<EOF
# cardano-bean $VERSION — $OS/$ARCH bundle

Self-contained node: no nix, gradle, or JDK install needed on a matching $OS/$ARCH host.

\`\`\`
bin/cardano-bean    launcher (full node)
lib/                application jars
lib-native/         crypto libs (libsodium-vrf, blst, secp256k1)
jdk/                Temurin JDK 25 runtime
\`\`\`

## Run a producing full node
\`\`\`
./bin/cardano-bean --network preview --snapshot <snapshot-dir> \\
                   --producer --pool-keys <pool-dir-1>,<pool-dir-2>,...
\`\`\`
Provide at runtime (not bundled): a Conway snapshot dir (\`--snapshot\`) and the pool key dirs
(\`--pool-keys\`). On boot, CRY-1 must NOT print a libsodium error (consensus needs libsodium Ed25519).

## Memory-constrained hosts (single-board computers)
The UTxO is on-heap today; the JVM default heap (¼ of RAM) is tight on a 4–8 GB board. Cap it:
\`\`\`
BEAN_JAVA_OPTS="-Xmx3g" ./bin/cardano-bean --network preview --snapshot <snapshot-dir>
\`\`\`
Mainnet validating is not yet supported on small boards (on-heap UTxO ≈ 24 GB until ADR-0010 lands).
See lode/runbooks/sbc-deployment.md.
EOF

echo "▶ [5/5] packaging…"
# Prefer zip; fall back to tar.gz where zip isn't on PATH (e.g. the NixOS dev shell). Either way the
# staging dir beside the archive is itself a complete, runnable bundle.
if command -v zip >/dev/null 2>&1; then
  ( cd dist && rm -f "$NAME.zip" && zip -qr "$NAME.zip" "$NAME" )
  ARCHIVE="$NAME.zip"
else
  ( cd dist && rm -f "$NAME.tar.gz" && tar czf "$NAME.tar.gz" "$NAME" )
  ARCHIVE="$NAME.tar.gz"
fi
echo "✓ dist/$ARCHIVE  ($(du -sh "dist/$ARCHIVE" | cut -f1)) — unpack on a $OS/$ARCH host and run bin/cardano-bean"
