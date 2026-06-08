#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# M4.5 cross-check (the inverse of the M3.5 block-adoption gate): a *stock* cardano-cli submits a
# Conway transaction through cardano-bean's Node-to-Client socket and gets SubmitSuccess, and our
# node computes the byte-identical transaction id. Proves the N2C handshake + LocalTxSubmission +
# GenTx unwrap + mempool admission against the real client.
#
# cardano-cli (the `cardano-tools` bundle, native aarch64-darwin) is pulled on demand from the
# haskell-nix-example flake (cached on cache.zw3rk.com) — so this is reproducible without making it
# a permanent dev-shell dependency. Run inside the dev shell: `nix develop -c make verify-n2c-cli`.
#
# The transaction spends a fabricated input: `build-raw` performs no node query (verified from
# cardano-api `submitTxToNodeLocal`), and the node runs a relaxed mempool (witness-validity only, no
# ledger), so a self-contained signed tx is admitted, forged and diffused.
set -euo pipefail

# Pinned to PR #2 (with-kupo) head of input-output-hk/haskell-nix-example; cardano-node 11.0.1.
CARDANO_TOOLS_REF="github:input-output-hk/haskell-nix-example/7a5a76bc28bfa43c402e82e0c18f6089a3f13324#cardano-tools"
MAGIC="${MAGIC:-2}" # Preview
# A short socket path: macOS caps sun_path at ~104 bytes, so do not put it under $TMPDIR/mktemp.
SOCK="/tmp/cb-n2c-crosscheck-$$.sock"
WORK="$(mktemp -d)"
SERVER_LOG="$WORK/server.log"
SERVER_PID=""

cleanup() {
  [ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null || true
  rm -f "$SOCK"
  rm -rf "$WORK"
}
trap cleanup EXIT

say() { printf '\033[1m%s\033[0m\n' "$*"; }
fail() {
  printf '\033[31m✗ %s\033[0m\n' "$*" >&2
  [ -f "$SERVER_LOG" ] && tail -20 "$SERVER_LOG" >&2
  exit 1
}

say "① fetch cardano-cli (cardano-tools, native) from CI cache"
# The output store path is itself a directory whose *name* ends in .zip; the real archive is the
# .zip file inside it (alongside nix-support/), so match files only (-type f), not the dir at depth 0.
TOOLS_OUT="$(nix build "$CARDANO_TOOLS_REF" --no-link --print-out-paths)"
TOOLS_ZIP="$(find "$TOOLS_OUT" -maxdepth 1 -type f -name '*.zip' | head -n1)"
[ -n "$TOOLS_ZIP" ] || fail "no cardano-tools zip in $TOOLS_OUT"
nix run nixpkgs#unzip -- -o -q "$TOOLS_ZIP" -d "$WORK/tools" # unzip is not in the dev shell
CLI="$WORK/tools/cardano-cli"
chmod +x "$CLI" "$WORK/tools/cardano-node" 2>/dev/null || true
"$CLI" --version | head -1

say "② start cardano-bean serving the N2C socket"
rm -f "$SOCK"
gradle --no-daemon --console=plain :node-app:localNode \
  -PlocalNodeArgs="--socket $SOCK --magic $MAGIC" >"$SERVER_LOG" 2>&1 &
SERVER_PID=$!
for _ in $(seq 1 90); do
  { [ -S "$SOCK" ] && grep -q "serving N2C" "$SERVER_LOG"; } && break
  kill -0 "$SERVER_PID" 2>/dev/null || fail "the node exited before binding the socket"
  sleep 1
done
[ -S "$SOCK" ] || fail "the node did not bind $SOCK in time"

say "③ build + sign a Conway tx with cardano-cli (fabricated input, no node query)"
"$CLI" address key-gen \
  --verification-key-file "$WORK/pay.vkey" --signing-key-file "$WORK/pay.skey"
"$CLI" address build \
  --payment-verification-key-file "$WORK/pay.vkey" --testnet-magic "$MAGIC" --out-file "$WORK/pay.addr"
"$CLI" conway transaction build-raw \
  --tx-in 0000000000000000000000000000000000000000000000000000000000000000#0 \
  --tx-out "$(cat "$WORK/pay.addr")+1000000" \
  --fee 170000 \
  --out-file "$WORK/tx.raw"
"$CLI" conway transaction sign \
  --tx-body-file "$WORK/tx.raw" --signing-key-file "$WORK/pay.skey" \
  --testnet-magic "$MAGIC" --out-file "$WORK/tx.signed"

say "④ submit through cardano-bean"
SUBMIT_OUT="$("$CLI" conway transaction submit \
  --tx-file "$WORK/tx.signed" --socket-path "$SOCK" --testnet-magic "$MAGIC" 2>&1)" \
  || fail "cardano-cli submit failed: $SUBMIT_OUT"
echo "$SUBMIT_OUT" | grep -q "successfully submitted" \
  || fail "expected 'successfully submitted', got: $SUBMIT_OUT"

# The txhash cardano-cli reports must equal the id our node logged admitting — a byte-exact check
# of our transaction-id hashing (Blake2b-256 of the body) against the reference client. The node
# prints from a poll loop, so wait briefly for the line (the submit already returned AcceptTx).
TXHASH="$(echo "$SUBMIT_OUT" | grep -o '[0-9a-f]\{64\}' | head -1)"
for _ in $(seq 1 20); do
  grep -q "admitted tx $TXHASH" "$SERVER_LOG" && break
  sleep 1
done
grep -q "admitted tx $TXHASH" "$SERVER_LOG" \
  || fail "node did not log admitting $TXHASH (see server log above)"

printf '\033[32m✓ M4.5: cardano-cli submitted %s through cardano-bean; ids match\033[0m\n' "$TXHASH"
