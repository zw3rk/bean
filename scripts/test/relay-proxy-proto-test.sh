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
# Self-test for check-relay-proxy-proto.sh (RELAY-9): the current fly.toml is consistent (exit 0),
# and each desync direction the lint guards against fails (exit 1) on a mutated scratch copy. Never
# mutates the tracked config — only temp copies.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="$HERE/../check-relay-proxy-proto.sh"
TOML="$HERE/../../cloud/relay-fly/fly.toml"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fails=0

# expect <want-exit> <name> <toml-path>
expect() {
  local want="$1" name="$2" path="$3" got
  set +e
  "$CHECK" "$path" >/dev/null 2>&1
  got=$?
  set -e
  if [ "$got" -eq "$want" ]; then
    printf '  ✓ %s (exit %d)\n' "$name" "$got"
  else
    printf '  ✗ %s: expected exit %d, got %d\n' "$name" "$want" "$got"
    fails=$((fails + 1))
  fi
}

# The tracked config is correct.
expect 0 "current fly.toml is consistent" "$TOML"

# Desync A: drop LEIOS_PROXY_PROTO="1" while :3003 keeps its proxy_proto handler → env-missing.
sed '/^LEIOS_PROXY_PROTO[[:space:]]*=/d' "$TOML" >"$TMP/no-env.toml"
expect 1 "handler without env fails" "$TMP/no-env.toml"

# Desync B: give a dial-in port (:4001) a proxy_proto handler → forbidden on upstream-listen.
awk '
  { print }
  /^port = 4001$/ { print "handlers = [\"proxy_proto\"]" }
' "$TOML" >"$TMP/dialin-proxy.toml"
expect 1 "proxy_proto on a dial-in port fails" "$TMP/dialin-proxy.toml"

# Desync C: env set but the :3001 fan-out handler removed → header-expected-but-not-sent.
awk '
  /^internal_port = 3001$/ { inblk = 1 }
  /^\[\[services\]\]/       { inblk = 0 }
  inblk && /handlers = \["proxy_proto"\]/ { next }
  { print }
' "$TOML" >"$TMP/no-handler.toml"
expect 1 "env without handler fails" "$TMP/no-handler.toml"

if [ "$fails" -ne 0 ]; then
  printf '\033[31m✗ relay-proxy-proto self-test: %d failure(s)\033[0m\n' "$fails"
  exit 1
fi
printf '\033[32m✓ relay-proxy-proto self-test passed\033[0m\n'
