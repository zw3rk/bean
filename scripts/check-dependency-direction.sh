#!/usr/bin/env bash
# ADR-0008 / ADR-0009 — dependency-direction gate. "Dependencies flow downward only"
# (CLAUDE.md §Module architecture), and the ledger stays native-free: `ledger-conway`
# must NOT depend on the `crypto-ffi-sodium` leaf (the confinement payoff ADR-0009
# delivered). Parses each module's RUNTIME project() deps (implementation/api — NOT
# testImplementation) and fails on an upward edge or the forbidden ledger→native edge.
set -euo pipefail

cd "$(dirname "$0")/.."

# Module ranks: a runtime dependency must have a STRICTLY LOWER rank than its depender
# (so the graph is a DAG that flows downward). testkit is test-only infrastructure and is
# excluded by the implementation/api-only parse below.
declare -A RANK=(
  [cbor]=0 [crypto]=0 [bean-commons]=0
  [testkit]=1 [crypto-ffi-sodium]=1 [network-mux]=1 [ledger-api]=1
  [network-protocols]=2 [plutus-uplc]=2
  [ledger-byron]=3 [ledger-conway]=3
  [storage]=4 [bean-wallet]=4 [ledger-dijkstra]=4
  [consensus]=5
  [node-app]=6
  [bean-index]=6
  [benchmark]=7
  [tx-fuzzer]=8
)

fail=0
for m in "${!RANK[@]}"; do
  bf="$m/build.gradle.kts"
  [ -f "$bf" ] || continue
  # Runtime deps only: lines beginning (after whitespace) with implementation(/api( —
  # the leading anchor excludes testImplementation(project(":testkit")).
  while IFS= read -r dep; do
    [ -n "$dep" ] || continue
    if [ -z "${RANK[$dep]+x}" ]; then
      echo "✗ $m depends on unknown module ':$dep' (add it to the rank table or it's a typo)"
      fail=1
      continue
    fi
    if [ "${RANK[$dep]}" -ge "${RANK[$m]}" ]; then
      echo "✗ upward/cyclic dependency: $m (rank ${RANK[$m]}) → $dep (rank ${RANK[$dep]}) — deps must flow downward"
      fail=1
    fi
  done < <(grep -oE "(^|[^a-zA-Z.])(implementation|api)\(project\(\":[a-z-]+\"\)\)" "$bf" \
             | grep -oE ":[a-z-]+" | tr -d ':' | sort -u)
done

# The native-confinement invariant (ADR-0009): the ledger must stay native-free.
if grep -qE "project\(\":crypto-ffi-sodium\"\)" ledger-conway/build.gradle.kts 2>/dev/null; then
  echo "✗ ledger-conway depends on crypto-ffi-sodium — the ledger must stay native-free (ADR-0009)"
  fail=1
fi

if [ "$fail" -ne 0 ]; then
  echo "✗ dependency-direction check FAILED (ADR-0008/0009)"
  exit 1
fi
echo "✓ dependency direction: all runtime edges flow downward; ledger-conway is native-free"
