#!/usr/bin/env bash
# Build a self-contained, relocatable bean-index bundle: unzip on a matching host (same OS+arch) and
# run — NO nix, gradle, or JDK install needed there. Bundles the bean-index application jars, the
# native libs, a Temurin JDK runtime, and a launcher. The indexer counterpart to make-dist.sh
# (which packages the node, FullNodeMain); this packages BeanIndexMain.
#
# Must run inside the nix dev shell (it supplies the JDK + the native dylibs):
#   make dist-index     (== nix develop -c scripts/make-dist-index.sh)
#
# Output: dist/cardano-bean-index-<version>-<os>-<arch>.zip (and the unzipped staging dir beside it).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

OS="${BEAN_DIST_OS_OVERRIDE:-$(uname -s | tr '[:upper:]' '[:lower:]')}" # darwin | linux
ARCH="${BEAN_DIST_ARCH_OVERRIDE:-$(uname -m)}"      # arm64 | x86_64
LIBEXT="$([ "$OS" = darwin ] && echo dylib || echo so)"
VERSION="$(git describe --tags --always --dirty 2>/dev/null || echo dev)"
NAME="cardano-bean-index-$VERSION-$OS-$ARCH"
OUT="dist/$NAME"

command -v gradle >/dev/null || { echo "run inside the nix dev shell (make dist-index)" >&2; exit 2; }
[ -n "${JAVA_HOME:-}" ] || { echo "JAVA_HOME unset — run inside the nix dev shell" >&2; exit 2; }

echo "▶ [1/5] building the bean-index distribution (installDist)…"
gradle :bean-index:installDist -q
DISTLIB="bean-index/build/install/bean-index/lib"
[ -d "$DISTLIB" ] || { echo "installDist produced no lib/ at $DISTLIB" >&2; exit 1; }

rm -rf "$OUT"; mkdir -p "$OUT/lib" "$OUT/lib-native" "$OUT/bin"
cp "$DISTLIB"/*.jar "$OUT/lib/"
echo "    $(find "$OUT/lib" -type f | wc -l | tr -d ' ') jars"

echo "▶ [2/5] bundling native libs…"
# bean-index transitively carries crypto-ffi-sodium (via plutus-uplc); bundle the native libs so the
# classpath is satisfied even though the indexer does no VRF/KES (it only decodes + serves). Each
# dylib resolves from the dev-shell library path; copy the REAL file (deref symlinks).
copy_native() { # destination-leaf candidate-leaf...
  local dest="$1" leaf d
  shift
  for d in $(printf '%s:%s:%s' "${DYLD_FALLBACK_LIBRARY_PATH:-}" "${DYLD_LIBRARY_PATH:-}" "${LD_LIBRARY_PATH:-}" | tr ':' ' '); do
    for leaf in "$@"; do
      if [ -f "$d/$leaf" ]; then
        cp -L "$d/$leaf" "$OUT/lib-native/$dest"
        if [ "$dest" = "$leaf" ]; then
          echo "    $dest"
        else
          echo "    $dest ($leaf)"
        fi
        return 0
      fi
    done
  done
  echo "    ⚠ $dest NOT FOUND on the library path (skipped)"
}
if [ "$OS" = linux ]; then
  copy_native "libsodium.23.so" "libsodium.23.so" "libsodium.so.23" "libsodium.so"
else
  copy_native "libsodium.23.dylib" "libsodium.23.dylib" "libsodium.dylib"
fi
copy_native "libblst.$LIBEXT" "libblst.$LIBEXT"        # BLS12-381 — lazy (Plutus phase-2 decode paths)
copy_native "libsecp256k1.$LIBEXT" "libsecp256k1.$LIBEXT"   # secp256k1 — lazy/optional
if [ "$OS" = linux ]; then
  copy_native "libstdc++.so.6" "libstdc++.so.6"       # rocksdbjni native dependency
fi

echo "▶ [3/5] bundling the JDK runtime ($(basename "$JAVA_HOME"))…"
# Canonical JDK home (…/Contents/Home on macOS); java uses @rpath + libSystem ⇒ relocatable.
JDK_HOME="$(cd "$(dirname "$(readlink -f "$JAVA_HOME/bin/java")")/.." && pwd)"
cp -RL "$JDK_HOME" "$OUT/jdk"

echo "▶ [4/5] writing launcher + README…"
cat >"$OUT/bin/bean-index" <<'LAUNCH'
#!/usr/bin/env bash
# bean-index — unzip-and-run launcher for the chain indexer (BeanIndexMain). Uses the bundled JDK +
# native libs; all args pass through. Example:
#   ./bin/bean-index --backend=snapshot --snapshot <snapshot-dir> --network mainnet --kupo-port 1442
# Override the main class with BEAN_MAIN=<fqcn>. Pass JVM options (heap etc.) with BEAN_JAVA_OPTS;
# a snapshot bootstrap holds the UTxO + index in memory, so a real host needs e.g. BEAN_JAVA_OPTS="-Xmx24g".
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
EXT="$([ "$(uname -s)" = Darwin ] && echo dylib || echo so)"
MAIN="${BEAN_MAIN:-com.zw3rk.bean.index.BeanIndexMain}"
if [ "$(uname -s)" = Darwin ]; then
  export DYLD_FALLBACK_LIBRARY_PATH="$HERE/lib-native${DYLD_FALLBACK_LIBRARY_PATH:+:$DYLD_FALLBACK_LIBRARY_PATH}"
else
  export LD_LIBRARY_PATH="$HERE/lib-native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
exec "$HERE/jdk/bin/java" --enable-native-access=ALL-UNNAMED \
  ${BEAN_JAVA_OPTS:-} \
  -Dcardano.bean.libsodium.path="$HERE/lib-native/libsodium.23.$EXT" \
  -Dcardano.bean.libblst.path="$HERE/lib-native/libblst.$EXT" \
  -Dcardano.bean.libsecp256k1.path="$HERE/lib-native/libsecp256k1.$EXT" \
  -cp "$HERE/lib/*" "$MAIN" "$@"
LAUNCH
chmod +x "$OUT/bin/bean-index"

cat >"$OUT/README.md" <<EOF
# cardano-bean-index $VERSION — $OS/$ARCH bundle

Self-contained chain indexer: no nix, gradle, or JDK install needed on a matching $OS/$ARCH host.

\`\`\`
bin/bean-index      launcher (BeanIndexMain)
lib/                application jars
lib-native/         native libs (libsodium, blst, secp256k1)
jdk/                Temurin JDK 25 runtime
\`\`\`

## Run with the snapshot backend
\`\`\`
BEAN_JAVA_OPTS="-Xmx24g" ./bin/bean-index \\
  --backend=snapshot --snapshot <snapshot-dir> --network mainnet \\
  --relay-host <relay> --relay-port 3001 --relay-magic 764824073 \\
  --kupo-port 1442 --ogmios-port 1337 --utxorpc-port 50051
\`\`\`
Provide at runtime (not bundled): a Conway snapshot dir (\`--snapshot\`) and a relay to follow. The
snapshot gives the complete current UTxO instantly; the index then serves Kupo / Ogmios / UtxoRPC /
Rich and keeps current from the followed chain. See bean-index/README.md for the bootstrap
trade-offs and the full flag set.

## Build and run with the LSM backend
\`\`\`
./bin/bean-index \\
  --backend=lsm --build --lsm-dir <lsm-dir> --immutabledb <immutabledb> --network mainnet

BEAN_JAVA_OPTS="-Xmx24g" ./bin/bean-index \\
  --backend=lsm --lsm-dir <lsm-dir> --immutabledb <immutabledb> --network mainnet \\
  --relay-host <relay> --relay-port 3001 --relay-magic 764824073 \\
  --kupo-port 1442 --ogmios-port 1337 --utxorpc-port 50051
\`\`\`
The LSM backend is the production path. Runtime fails closed if the LSM manifest/projection bundle
is missing or tip-mismatched; \`--allow-missing-projections\` exists for local development only.

## Memory
Snapshot mode keeps the UTxO/index in memory. LSM mode serves the settled base from mmap'd sorted
stores with a bounded live overlay; keep the first rollout heap unchanged until RSS/latency data is
available.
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
echo "✓ dist/$ARCHIVE  ($(du -sh "dist/$ARCHIVE" | cut -f1)) — unpack on a $OS/$ARCH host and run bin/bean-index"
