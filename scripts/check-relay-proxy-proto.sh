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
# RELAY-9 — keep the relay's fly.toml PROXY-protocol wiring in lock-step. A fan-out port's fly-edge
# `handlers = ["proxy_proto"]` and the relay's `<NET>_PROXY_PROTO="1"` env MUST be flipped together:
# a handler without the env makes the relay reject the header the edge prepends (external peers break),
# and the env without the handler makes the relay wait for a header the edge never sends. And a dial-in
# (upstream-listen) port must NEVER carry proxy_proto — it carries the producer's authenticated
# connection, not PROXY'd public peers. This lint asserts both invariants so :3003 (fixed in cb28bbcf5)
# and its siblings cannot silently desync again.
#
# Parses cloud/relay-fly/fly.toml by default; an optional path arg overrides it (the self-test in
# scripts/test/relay-proxy-proto-test.sh points it at mutated copies to prove it bites).
set -euo pipefail

cd "$(dirname "$0")/.."

TOML="${1:-cloud/relay-fly/fly.toml}"

fail=0
note() {
  printf '  \033[31m✗\033[0m %s\n' "$1"
  fail=1
}

# --- env side: <NET>_LISTEN (fan-out ports), <NET>_UPSTREAM_LISTEN (dial-in ports), <NET>_PROXY_PROTO.
# `[A-Z]+` excludes `_`, so it matches the single-word net (PREVIEW/PREPROD/LEIOS) and PREVIEW_LISTEN
# is never confused with PREVIEW_UPSTREAM_LISTEN. Inline `# …` comments after the value are ignored.
declare -A net_of_fanout # fan-out port -> NET
declare -A net_of_dialin # dial-in port -> NET
declare -A proxy_env     # NET -> 1 when <NET>_PROXY_PROTO="1"

while IFS= read -r line; do
  if [[ "$line" =~ ^([A-Z]+)_UPSTREAM_LISTEN[[:space:]]*=[[:space:]]*\"([0-9]+)\" ]]; then
    net_of_dialin["${BASH_REMATCH[2]}"]="${BASH_REMATCH[1]}"
  elif [[ "$line" =~ ^([A-Z]+)_LISTEN[[:space:]]*=[[:space:]]*\"([0-9]+)\" ]]; then
    net_of_fanout["${BASH_REMATCH[2]}"]="${BASH_REMATCH[1]}"
  elif [[ "$line" =~ ^([A-Z]+)_PROXY_PROTO[[:space:]]*=[[:space:]]*\"1\" ]]; then
    proxy_env["${BASH_REMATCH[1]}"]=1
  fi
done <"$TOML"

# --- service side: each `[[services.ports]]` block's port + whether it carries a proxy_proto handler.
# A block runs until the next TOML table header (`[` line); comments/blanks inside it are skipped.
declare -A svc_proxy # port -> 1 when its handlers include proxy_proto
in_ports=0
cur_port=""
cur_proxy=0
finalize_port() {
  if [[ "$in_ports" -eq 1 && -n "$cur_port" ]]; then
    svc_proxy["$cur_port"]="$cur_proxy"
  fi
  in_ports=0
  cur_port=""
  cur_proxy=0
}

while IFS= read -r line; do
  if [[ "$line" =~ ^\[\[services\.ports\]\] ]]; then
    finalize_port
    in_ports=1
  elif [[ "$line" =~ ^\[ ]]; then
    finalize_port
  elif [[ "$in_ports" -eq 1 && "$line" =~ ^port[[:space:]]*=[[:space:]]*([0-9]+) ]]; then
    cur_port="${BASH_REMATCH[1]}"
  elif [[ "$in_ports" -eq 1 && "$line" =~ handlers[[:space:]]*=.*proxy_proto ]]; then
    cur_proxy=1
  fi
done <"$TOML"
finalize_port

# --- sanity: a parse that produced nothing would pass every assertion vacuously. Guard against it.
if [[ "${#net_of_fanout[@]}" -eq 0 || "${#net_of_dialin[@]}" -eq 0 ]]; then
  note "parsed no fan-out (<NET>_LISTEN) or no dial-in (<NET>_UPSTREAM_LISTEN) port from $TOML — has the config format changed? (the lint would otherwise pass vacuously)"
fi

# (1) No dial-in (upstream-listen) port may carry a proxy_proto handler.
for port in "${!net_of_dialin[@]}"; do
  if [[ "${svc_proxy[$port]:-0}" -eq 1 ]]; then
    note "dial-in port $port (${net_of_dialin[$port]} upstream-listen) has a proxy_proto handler — dial-in carries the AUTH'd producer connection, not PROXY'd public peers; drop the handler"
  fi
done

# (2) Every fan-out port's proxy_proto handler and its <NET>_PROXY_PROTO env must agree (both or neither).
for port in "${!net_of_fanout[@]}"; do
  net="${net_of_fanout[$port]}"
  handler="${svc_proxy[$port]:-0}"
  env_on="${proxy_env[$net]:-0}"
  if [[ "$handler" -eq 1 && "$env_on" -ne 1 ]]; then
    note "fan-out :$port ($net) has handlers=[\"proxy_proto\"] but ${net}_PROXY_PROTO is not \"1\" — the relay will not expect the PROXY header the fly edge prepends (peers rejected). Set ${net}_PROXY_PROTO=\"1\"."
  elif [[ "$handler" -ne 1 && "$env_on" -eq 1 ]]; then
    note "${net}_PROXY_PROTO=\"1\" but fan-out :$port ($net) has no proxy_proto handler — the relay expects a PROXY header the edge will not send (peers wedge). Add handlers=[\"proxy_proto\"] or drop the env."
  fi
done

if [[ "$fail" -ne 0 ]]; then
  printf '\033[31m✗ relay proxy_proto wiring desynced (RELAY-9)\033[0m — see cloud/relay-fly/fly.toml\n'
  exit 1
fi
printf '\033[32m✓\033[0m relay proxy_proto in lock-step: %d fan-out + %d dial-in port(s) consistent in %s\n' \
  "${#net_of_fanout[@]}" "${#net_of_dialin[@]}" "$TOML"
