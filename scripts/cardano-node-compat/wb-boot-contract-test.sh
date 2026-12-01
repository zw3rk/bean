#!/usr/bin/env bash
# CLI-contract suite for the workbench-substitution boot wrapper
# (`WbBootDryRunMain`: workbench-style launch inputs -> resolved FullNodeMain
# argv, never booting unless --boot is passed argv-plausible inputs).
#
# argv-plausible is HEURISTIC, not bootable: the dry run never binds a port
# or verifies reachability. Peerless inputs (no --peers) emit an explicit
# `--target peerless:<genesis-magic>` — a magic-only target with no upstream —
# so those argv resolve and boot (correct magic, no self-dial); peered devnet
# argv still need an explicit target (the launcher's --seed) for a real boot.
# Section F models the resolve semantics against the real classes:
# `BootConfigStage.resolve` (`targetSpec != null ? NetworkTarget.fromSpec(targetSpec) :
# NetworkTarget.resolveOrPeerless(network, genesisMagic)`), while
# `NetworkTarget.resolve` itself still knows only preview/preprod/mainnet/leios
# (F1 pins that refusal). F3/F4/F5 pin the peerless bootability.
#
# Covers the BUILDER b-contract: every wrapper flag accepted, unknown flags
# rejected with exit 2, golden argv translations for the producer / relay /
# follower shapes, error codes for missing genesis / keys / socket inputs, and
# the fresh---db-dir-per-run rule. Jurisdiction: bean side only — every
# workbench-side expectation stays an assumption (no workbench source exists
# in this repo). Run: `scripts/cardano-node-compat/wb-boot-contract-test.sh`
# (needs the prebuilt `*/build/classes/java/main` outputs plus a JVM; under
# plain PATH it uses `java`, otherwise it resolves one via `nix develop` once
# and reuses the binary for every case).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"

# macOS ships a java stub that exits nonzero ("Unable to locate a Java
# Runtime"), so a PATH hit must prove itself before it is trusted.
if command -v java >/dev/null 2>&1 && java -version >/dev/null 2>&1; then
  JAVA="$(command -v java)"
else
  JAVA="$(nix develop -c bash -c 'command -v java' 2>/dev/null | tail -1)"
fi
if [ -z "${JAVA:-}" ]; then
  echo "wb-boot-contract-test: NOT-RUN (no JVM on PATH and nix develop provided none)" >&2
  exit 1
fi
if [ ! -d "$root/node-app/build/classes/java/main" ]; then
  echo "wb-boot-contract-test: NOT-RUN (prebuilt classes missing: run a build first)" >&2
  exit 1
fi
CP="$(ls -d "$root"/*/build/classes/java/main | tr '\n' ':')"
MAIN="com.zw3rk.bean.node.bench.WbBootDryRunMain"
JAVAC="$(dirname "$JAVA")/javac"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Test CURRENT source, not stale prebuilt bytes: overlay freshly compiled
# bench classes ahead of the prebuilt outputs. On compile failure warn and
# fall back to the prebuilt classes (the goldens below still hold: the
# rename changed only strings and the report field name, not argv/exits).
OV="$tmp/overlay"
mkdir -p "$OV"
if [ -x "$JAVAC" ] \
  && "$JAVAC" -nowarn -cp "$CP" -d "$OV" \
    "$root/node-app/src/main/java/com/zw3rk/bean/node/bench/WbBootDryRun.java" \
    "$root/node-app/src/main/java/com/zw3rk/bean/node/bench/WbBootDryRunMain.java" \
    >"$tmp/overlay-build.log" 2>&1; then
  CP="$OV:$CP"
  echo "(overlay: testing freshly compiled WbBootDryRun*)"
else
  echo "(overlay build failed — testing prebuilt classes:)" >&2
  head -5 "$tmp/overlay-build.log" >&2 || true
fi

# --- Fixtures (derived from committed fixtures; nothing committed here). ---
# Producer: dev2bean shelley genesis re-based at protocol major 10 (Conway at
# epoch 0) + the live conway-genesis.json sibling + two complete pool dirs.
# Relay/follower: the committed live-d68984be fixture (major 12, full sibling
# set) with --leios — the shape boot-smoke.md observed DRY-RUN OK
# (argv-plausible, heuristic: section F).
mkdir -p "$tmp/prod/genesis" "$tmp/prod/keys/pool1" "$tmp/prod/keys/pool2"
python3 - "$root" "$tmp" <<'EOF'
import json, sys
root, tmp = sys.argv[1], sys.argv[2]
g = json.load(open(root + '/node-app/src/integrationTest/resources/devnet/dev2bean/shelley-genesis.json'))
g['protocolParams']['protocolVersion']['major'] = 10
json.dump(g, open(tmp + '/prod/genesis/shelley-genesis.json', 'w'), indent=2)
EOF
cp "$root/node-app/src/test/resources/genesis/live-d68984be/conway-genesis.json" \
  "$tmp/prod/genesis/conway-genesis.json"
for p in pool1 pool2; do
  for f in kes.skey vrf.skey opcert.cert; do
    echo "dummy-$p-$f" >"$tmp/prod/keys/$p/$f"
  done
done
LIVE="$root/node-app/src/test/resources/genesis/live-d68984be"
# Incomplete pool (kes.skey missing) and a genesis dir without the conway sibling.
mkdir -p "$tmp/badkeys/p1" "$tmp/noconway"
echo dummy >"$tmp/badkeys/p1/opcert.cert"
echo dummy >"$tmp/badkeys/p1/vrf.skey"
cp "$tmp/prod/genesis/shelley-genesis.json" "$tmp/noconway/shelley-genesis.json"

fail=0
expect_exit() { # expect_exit <label> <want-exit> <args...>
  local label="$1" want="$2"
  shift 2
  WB_EXIT=0
  WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" "$@" 2>&1)" || WB_EXIT=$?
  if [ "$WB_EXIT" -eq "$want" ]; then
    echo "  ✓ $label (exit $WB_EXIT)"
  else
    echo "  ✗ $label: expected exit $want, got $WB_EXIT" >&2
    printf '%s\n' "$WB_OUT" | head -5 >&2
    fail=1
  fi
}

expect_argv() { # expect_argv <label> <expected-argv> <args...>
  local label="$1" want="$2"
  shift 2
  WB_EXIT=0
  WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" "$@" 2>&1)" || WB_EXIT=$?
  local got
  got="$(printf '%s\n' "$WB_OUT" | sed -n '2p' | sed 's/^ *//')"
  if [ "$WB_EXIT" -eq 0 ] && [ "$got" = "$want" ]; then
    echo "  ✓ $label"
  else
    echo "  ✗ $label: exit $WB_EXIT" >&2
    echo "    want: $want" >&2
    echo "    got:  $got" >&2
    fail=1
  fi
}

expect_fail_match() { # expect_fail_match <label> <want-exit> <pattern> <args...>
  local label="$1" want="$2" pattern="$3"
  shift 3
  WB_EXIT=0
  WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" "$@" 2>&1)" || WB_EXIT=$?
  if [ "$WB_EXIT" -eq "$want" ] && printf '%s\n' "$WB_OUT" | grep -qF "$pattern"; then
    echo "  ✓ $label (exit $WB_EXIT, matched)"
  else
    echo "  ✗ $label: expected exit $want + '$pattern', got exit $WB_EXIT" >&2
    printf '%s\n' "$WB_OUT" | head -6 >&2
    fail=1
  fi
}

echo "A. every documented flag is accepted (exit 0 = argv-plausible heuristic, NOT bootable: F)"
expect_exit "A1 producer with all non-leios flags [heuristic argv-plausible — F3]" 0 \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/prod/keys" \
  --peers 127.0.0.1:3001,127.0.0.1:3002 --listen 3001 \
  --socket "$tmp/prod/node.socket" --network devnet --db-dir "$tmp/prod/db0"
expect_exit "A2 keyless relay shape [heuristic argv-plausible — F3; REFUSED by the shim (role policy), fails closed at boot]" 0 \
  --genesis-dir "$LIVE" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/relay.socket" --network devnet --leios --db-dir "$tmp/relay-db"
expect_fail_match "A3 --boot is parsed but BLOCKED without booting" 2 \
  "BLOCKED — real boot refused" \
  --genesis-dir "$tmp/does-not-exist" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet --boot

echo "B. unknown flags are rejected with exit 2"
expect_fail_match "B1 --bogus-flag" 2 "error: unknown flag: --bogus-flag" \
  --genesis-dir "$LIVE" --bogus-flag --listen 3001 \
  --socket "$tmp/s.socket" --network devnet --leios
expect_fail_match "B2 cardano-node --topology has no bean equivalent" 2 \
  "error: unknown flag: --topology" \
  --genesis-dir "$LIVE" --topology "$tmp/topo.json" --listen 3001 \
  --socket "$tmp/s.socket" --network devnet --leios

echo "C. golden argv translations (argv SHAPE only — plausibility is heuristic, see F)"
expect_argv "C1 producer shape [heuristic argv-plausible — F3]" \
  "--network devnet --shelley-genesis $tmp/prod/genesis/shelley-genesis.json --socket $tmp/prod/node.socket --listen 3001 --peers 127.0.0.1:3001,127.0.0.1:3002 --pool-keys $tmp/prod/keys/pool1,$tmp/prod/keys/pool2 --producer --db-dir $tmp/prod/db0" \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/prod/keys" \
  --peers 127.0.0.1:3001,127.0.0.1:3002 --listen 3001 \
  --socket "$tmp/prod/node.socket" --network devnet --db-dir "$tmp/prod/db0"
expect_argv "C2 keyless relay shape (no --pool-keys / --producer) [heuristic argv-plausible — F3; REFUSED by the shim, fails closed at boot]" \
  "--network devnet --shelley-genesis $LIVE/shelley-genesis.json --socket $tmp/relay.socket --listen 3001 --peers 127.0.0.1:3001 --leios --db-dir $tmp/relay-db" \
  --genesis-dir "$LIVE" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/relay.socket" --network devnet --leios --db-dir "$tmp/relay-db"
expect_argv "C3 peerless follower shape (no --peers: magic-only target, default db dir)" \
  "--network devnet --shelley-genesis $LIVE/shelley-genesis.json --socket $tmp/follow.socket --listen 3001 --target peerless:164 --leios" \
  --genesis-dir "$LIVE" --listen 3001 \
  --socket "$tmp/follow.socket" --network devnet --leios
expect_argv "C4 single-pool dir shape (peerless: magic-only target, no --peers)" \
  "--network devnet --shelley-genesis $tmp/prod/genesis/shelley-genesis.json --socket $tmp/p1.socket --listen 3001 --target peerless:42 --pool-keys $tmp/prod/keys/pool1 --producer --db-dir $tmp/p1-db" \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/prod/keys/pool1" \
  --listen 3001 --socket "$tmp/p1.socket" --network devnet --db-dir "$tmp/p1-db"

echo "D. error codes for missing inputs (exit 2, except the conway warning D2: exit 1)"
expect_fail_match "D1 genesis dir missing" 2 "shelley genesis absent" \
  --genesis-dir "$tmp/does-not-exist" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet
# D2 is a WARNING (exit 1), not an error: GovernanceBoot.loadConwayGenesis treats an
# absent sibling as Optional.empty() and boots with deposit tracking off, so the dry-run
# mirrors that instead of refusing an argv the real boot accepts (argv still emitted).
expect_fail_match "D2 conway sibling absent warns (argv still emitted)" 1 "conway sibling absent" \
  --genesis-dir "$tmp/noconway" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet
expect_fail_match "D3 --leios needs dijkstra sibling" 2 "dijkstra-genesis.json" \
  --genesis-dir "$tmp/prod/genesis" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet --leios
expect_fail_match "D4 keys dir missing" 2 "keys dir absent" \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/no-keys" \
  --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet
expect_fail_match "D5 incomplete pool (kes.skey)" 2 "pool keys incomplete" \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/badkeys" \
  --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --network devnet
expect_fail_match "D6 --socket missing" 2 "error: --socket is required" \
  --genesis-dir "$LIVE" --peers 127.0.0.1:3001 --listen 3001 --network devnet --leios
expect_fail_match "D7 --listen missing" 2 "error: --listen is required" \
  --genesis-dir "$LIVE" --peers 127.0.0.1:3001 \
  --socket "$tmp/s.socket" --network devnet --leios
expect_fail_match "D8 --network missing" 2 "error: --network is required" \
  --genesis-dir "$LIVE" --peers 127.0.0.1:3001 --listen 3001 \
  --socket "$tmp/s.socket" --leios

echo "E. fresh --db-dir per run"
WB_EXIT=0
WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" --genesis-dir "$LIVE" --peers 127.0.0.1:3001 \
  --listen 3001 --socket "$tmp/e.socket" --network devnet --leios \
  --db-dir "$tmp/run-A/db" 2>&1)" || WB_EXIT=$?
argvA="$(printf '%s\n' "$WB_OUT" | sed -n '2p' | sed 's/^ *//')"
WB_EXIT=0
WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" --genesis-dir "$LIVE" --peers 127.0.0.1:3001 \
  --listen 3001 --socket "$tmp/e.socket" --network devnet --leios \
  --db-dir "$tmp/run-B/db" 2>&1)" || WB_EXIT=$?
argvB="$(printf '%s\n' "$WB_OUT" | sed -n '2p' | sed 's/^ *//')"
if [ "$argvA" != "$argvB" ] \
  && printf '%s\n' "$argvA" | grep -qF -- "--db-dir $tmp/run-A/db" \
  && printf '%s\n' "$argvB" | grep -qF -- "--db-dir $tmp/run-B/db"; then
  echo "  ✓ E1 distinct --db-dir per run is echoed verbatim [heuristic argv-plausible input — F3]"
else
  echo "  ✗ E1 db-dir runs not distinct" >&2
  echo "    A: $argvA" >&2
  echo "    B: $argvB" >&2
  fail=1
fi
WB_EXIT=0
WB_OUT="$( "$JAVA" -cp "$CP" "$MAIN" --genesis-dir "$LIVE" --peers 127.0.0.1:3001 \
  --listen 3001 --socket "$tmp/e.socket" --network devnet --leios 2>&1)" || WB_EXIT=$?
argvN="$(printf '%s\n' "$WB_OUT" | sed -n '2p' | sed 's/^ *//')"
if [ "$WB_EXIT" -eq 0 ] && ! printf '%s\n' "$argvN" | grep -qF -- "--db-dir"; then
  echo "  ✓ E2 omitted --db-dir stays omitted (default db/<network>; backend must pass explicitly) [heuristic argv-plausible input — F3]"
else
  echo "  ✗ E2 db-dir omission shape wrong (exit $WB_EXIT)" >&2
  echo "    argv: $argvN" >&2
  fail=1
fi

echo "F. resolve-semantics bootability (NetworkTarget)"
# A real boot resolves the target in BootConfigStage.resolve (`targetSpec != null ?
# NetworkTarget.fromSpec(targetSpec) : NetworkTarget.resolveOrPeerless(network, genesisMagic)`):
# an explicit `--target` fixes the magic (the peerless form with no upstream), and a custom
# label with no target falls back to the genesis magic instead of throwing. NetworkTarget.resolve
# itself still knows ONLY preview/preprod/mainnet/leios. The probe below models all three calls
# on the same classes the boot calls.
cat >"$tmp/ResolveProbe.java" <<'EOF'
import com.zw3rk.bean.node.NetworkTarget;
public final class ResolveProbe {
  public static void main(String[] args) {
    try {
      NetworkTarget t;
      switch (args[0]) {
        case "resolve" -> t = NetworkTarget.resolve(args[1]);
        case "spec" -> t = NetworkTarget.fromSpec(args[1]);
        case "custom" -> t = NetworkTarget.resolveOrPeerless(
            args[1], java.util.OptionalLong.of(Long.parseLong(args[2])));
        case "custom-empty" -> t = NetworkTarget.resolveOrPeerless(
            args[1], java.util.OptionalLong.empty());
        default -> throw new IllegalArgumentException("bad probe mode: " + args[0]);
      }
      System.out.println("RESOLVED magic=" + t.magic() + " peerless=" + t.isPeerless());
    } catch (IllegalArgumentException e) {
      System.out.println("REJECTED " + e.getMessage());
      System.exit(2);
    }
  }
}
EOF
if ! "$JAVAC" -nowarn -cp "$CP" -d "$OV" "$tmp/ResolveProbe.java" >"$tmp/probe-build.log" 2>&1; then
  echo "  ✗ F0 probe build failed" >&2
  head -5 "$tmp/probe-build.log" >&2 || true
  fail=1
else
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe resolve devnet 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 2 ] && [ "$RP_OUT" = "REJECTED unknown network: devnet" ]; then
    echo "  ✓ F1 devnet does NOT resolve (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F1 devnet resolve semantics wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
  for spec in "mainnet:764824073" "leios:164" "preview:2" "preprod:1"; do
    net="${spec%%:*}"
    magic="${spec##*:}"
    RP_EXIT=0
    RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe resolve "$net" 2>&1)" || RP_EXIT=$?
    if [ "$RP_EXIT" -eq 0 ] && [ "$RP_OUT" = "RESOLVED magic=$magic peerless=false" ]; then
      echo "  ✓ F2 $net resolves to magic $magic (not peerless)"
    else
      echo "  ✗ F2 $net resolve semantics wrong (exit $RP_EXIT: $RP_OUT)" >&2
      fail=1
    fi
  done
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe spec peerless:42 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 0 ] && [ "$RP_OUT" = "RESOLVED magic=42 peerless=true" ]; then
    echo "  ✓ F4 peerless:42 spec resolves to a magic-only target (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F4 peerless spec semantics wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe spec peerless:abc 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 2 ]; then
    echo "  ✓ F4b malformed peerless spec is rejected (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F4b malformed peerless spec semantics wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe custom devnet 42 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 0 ] && [ "$RP_OUT" = "RESOLVED magic=42 peerless=true" ]; then
    echo "  ✓ F5 custom label falls back to the genesis magic, peerless (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F5 custom-label fallback wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe custom mainnet 42 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 0 ] && [ "$RP_OUT" = "RESOLVED magic=764824073 peerless=false" ]; then
    echo "  ✓ F5b named network ignores the genesis magic (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F5b named-network precedence wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
  RP_EXIT=0
  RP_OUT="$("$JAVA" -cp "$CP" ResolveProbe custom-empty devnet 2>&1)" || RP_EXIT=$?
  if [ "$RP_EXIT" -eq 2 ] && [ "$RP_OUT" = "REJECTED unknown network: devnet" ]; then
    echo "  ✓ F6 custom label without a genesis magic still refuses (exit $RP_EXIT: $RP_OUT)"
  else
    echo "  ✗ F6 fail-closed refusal wrong (exit $RP_EXIT: $RP_OUT)" >&2
    fail=1
  fi
fi
# F3: the peerless devnet input (no --peers) is accepted AND emits the magic-only target form,
# so the argv resolves instead of throwing unknown-network in the real boot.
expect_argv "F3 peerless devnet emits --target peerless:<genesis-magic>" \
  "--network devnet --shelley-genesis $tmp/prod/genesis/shelley-genesis.json --socket $tmp/f3.socket --listen 3001 --target peerless:42 --pool-keys $tmp/prod/keys/pool1,$tmp/prod/keys/pool2 --producer --db-dir $tmp/f3-db" \
  --genesis-dir "$tmp/prod/genesis" --keys-dir "$tmp/prod/keys" \
  --listen 3001 --socket "$tmp/f3.socket" --network devnet --db-dir "$tmp/f3-db"

echo "G. birth-era schedule (WB-11): a major-8 genesis with an all-zero"
echo "   Shelley..Conway schedule is Conway-born and argv-plausible; a gapped"
echo "   schedule refuses with exit 2."
# Fixtures: the committed WB-11 workbench artifacts, renamed to the dry-run's
# fixed sibling names (shelley/conway/alonzo-genesis.json).
mkdir -p "$tmp/birth/genesis"
WB11="$root/node-app/src/test/resources/genesis/wb11-major8"
cp "$WB11/genesis.shelley.json" "$tmp/birth/genesis/shelley-genesis.json"
cp "$WB11/genesis.conway.json" "$tmp/birth/genesis/conway-genesis.json"
cp "$WB11/genesis.alonzo.json" "$tmp/birth/genesis/alonzo-genesis.json"
python3 - "$tmp" <<'EOF'
import json, sys
t = sys.argv[1]
sched = {"TestShelleyHardForkAtEpoch": 0, "TestAllegraHardForkAtEpoch": 0,
         "TestMaryHardForkAtEpoch": 0, "TestAlonzoHardForkAtEpoch": 0,
         "TestBabbageHardForkAtEpoch": 0, "TestConwayHardForkAtEpoch": 0}
json.dump(sched, open(t + "/birth/schedule.json", "w"))
gap = dict(sched); del gap["TestMaryHardForkAtEpoch"]
json.dump(gap, open(t + "/birth/schedule-gap.json", "w"))
# WB-11: a Dijkstra-born schedule with a Conway-ledger major refuses.
import os
dij = dict(sched); dij["TestDijkstraHardForkAtEpoch"] = 0
json.dump(dij, open(t + "/birth/schedule-dijkstra.json", "w"))
os.makedirs(t + "/birth10/genesis", exist_ok=True)
g10 = json.load(open(t + "/birth/genesis/shelley-genesis.json"))
g10["protocolParams"]["protocolVersion"] = {"major": 10, "minor": 0}
json.dump(g10, open(t + "/birth10/genesis/shelley-genesis.json", "w"))
for f in ("conway-genesis.json", "alonzo-genesis.json"):
    open(t + "/birth10/genesis/" + f, "w").write(
        open(t + "/birth/genesis/" + f).read())
EOF
expect_argv "G1 major-8 Conway-born schedule is argv-plausible" \
  "--network devnet --shelley-genesis $tmp/birth/genesis/shelley-genesis.json --socket $tmp/g1.socket --listen 3001 --target peerless:42 --pool-keys $tmp/prod/keys/pool1,$tmp/prod/keys/pool2 --producer --db-dir $tmp/g1-db" \
  --genesis-dir "$tmp/birth/genesis" --keys-dir "$tmp/prod/keys" \
  --listen 3001 --socket "$tmp/g1.socket" --network devnet --db-dir "$tmp/g1-db" \
  --node-config "$tmp/birth/schedule.json"
expect_fail_match "G2 gapped schedule refuses (exit 2)" 2 "birth era:" \
  --genesis-dir "$tmp/birth/genesis" --keys-dir "$tmp/prod/keys" \
  --listen 3001 --socket "$tmp/g2.socket" --network devnet --db-dir "$tmp/g2-db" \
  --node-config "$tmp/birth/schedule-gap.json"
expect_fail_match "G3 Dijkstra-born schedule with Conway-ledger major refuses (exit 2)" 2 "only on a Dijkstra ledger" \
  --genesis-dir "$tmp/birth10/genesis" --keys-dir "$tmp/prod/keys" \
  --listen 3001 --socket "$tmp/g3.socket" --network devnet --db-dir "$tmp/g3-db" \
  --node-config "$tmp/birth/schedule-dijkstra.json"

if [ "$fail" -ne 0 ]; then
  echo "wb-boot-contract-test: FAILED" >&2
  exit 1
fi
echo "wb-boot-contract-test: PASSED"
