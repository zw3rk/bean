#!/usr/bin/env bash
# ADR-0008 — native-access-scope gate. `--enable-native-access` (FFM downcalls) must be
# confined to the modules that legitimately make or load native calls — never blanket in
# the buildSrc convention plugin. Fails the build on any unsanctioned grant (native-access
# creep), so the confinement the ADR established is mechanically enforced, not just documented.
set -euo pipefail

cd "$(dirname "$0")/.."

# Sanctioned modules (carry --enable-native-access by design):
#   crypto-ffi-sodium  the sole native-downcall leaf (libsodium VRF, blst BLS12-381, libsecp256k1)
#   plutus-uplc        depends on crypto-ffi-sodium for BLS12-381 (Plutus bls12_381_* builtins)
#   storage            mmap'd UTxO / block index via FFM (ADR-0006/0010)
#   node-app           loads the VRF + zstd-jni (Mithril download) at runtime
#   node-ops-tools     runs BLS key generation and operator diagnostics over native closures
#   node-diagnostics   verifies Mithril BLS certificates via crypto-ffi-sodium
#   benchmark          runs the node JVM
#   bean-wallet        grandfathered — ADR-0008 item 6 flagged it for possible removal (no native dep)
#   bean-index         off-heap mmap plus RocksDB JNI backend (ADR-0011)
#   relay-runtime      exercises storage mmap and crypto native closures in standalone relay tests
#   relay-app          deployable relay JVM loads relay-runtime's storage/native closure
#   architecture-tests/external-consumer-{kalxas,bitgongjakso}
#                      isolated CUT-04 smoke fixtures that invoke the published libsodium closure
ALLOW="crypto-ffi-sodium plutus-uplc storage node-app node-diagnostics node-ops-tools benchmark bean-wallet bean-index relay-runtime relay-app architecture-tests/external-consumer-kalxas architecture-tests/external-consumer-bitgongjakso"

fail=0

# (1) No blanket grant in the shared convention plugin.
if grep -lq "enable-native-access" buildSrc/src/main/kotlin/*.gradle.kts 2>/dev/null; then
  echo "✗ --enable-native-access present in buildSrc convention plugin (blanket grant — ADR-0008"
  echo "  requires it per-module, on the allow-list only):"
  grep -n "enable-native-access" buildSrc/src/main/kotlin/*.gradle.kts | sed 's/^/    /'
  fail=1
fi

# (2) Only allow-list modules carry the flag.
while IFS= read -r f; do
  m="${f%/build.gradle.kts}"
  case "$m" in buildSrc*) continue ;; esac
  case " $ALLOW " in
    *" $m "*) : ;;
    *)
      echo "✗ module '$m' carries --enable-native-access but is not in the ADR-0008 allow-list"
      echo "  ($ALLOW)"
      fail=1
      ;;
  esac
# Scan only TRACKED build files of THIS worktree (git ls-files) — not a filesystem walk, which
# descends into nested linked worktrees under .claude/worktrees/<branch>/ and falsely flags their
# modules (their path prefix is not in the allow-list). Same git-ls-files pattern the lode scripts use.
done < <(git ls-files 'build.gradle.kts' '*/build.gradle.kts' | xargs -r grep -l "enable-native-access" 2>/dev/null)

if [ "$fail" -ne 0 ]; then
  echo "✗ native-access-scope check FAILED (ADR-0008)"
  exit 1
fi
echo "✓ native-access scope: --enable-native-access confined to {$ALLOW}; none in buildSrc"
