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

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

fail() {
  printf 'FAIL CUT-K8 protocol observation residuals: %s\n' "$*" >&2
  exit 1
}

forbid() {
  local path="$1"
  local pattern="$2"
  local rows="$3"
  if rg -n --quiet "$pattern" "$ROOT/$path"; then
    fail "$rows still reach provider implementation types from $path"
  fi
}

require() {
  local path="$1"
  local pattern="$2"
  local replacement="$3"
  if ! rg -n --quiet "$pattern" "$ROOT/$path"; then
    fail "$path does not consume $replacement"
  fi
}

require_migrated() {
  local id="$1"
  if ! awk -F '\t' -v id="$id" '$1 == id && $5 == "MIGRATED" { found=1 } END { exit found ? 0 : 1 }' \
    "$ROOT/config/architecture/network-provider-migration.tsv"; then
    fail "$id is not recorded as MIGRATED"
  fi
}

SCAN="bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanBlockApi.java"
FOLLOWER="bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosEbFollower.java"
ADAPTER="bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosWireAdapter.java"
ROLLBACK_VIEW="bean-index/src/main/java/com/zw3rk/bean/index/rollback/ScriptedRollbackChainSyncServer.java"
ROLLBACK_PEER="bean-index/src/main/java/com/zw3rk/bean/index/rollback/ScriptedRollbackPeer.java"

# Exact five R12 consumers leased to K8. Each old provider reach must be absent and its reviewed
# owner-neutral replacement must be present; token deletion alone is not closure.
forbid "$SCAN" '\bHeaderFacts\b' 'API-R12-1100/1101'
require "$SCAN" '\bConsensusHeaderProjection\b' 'the JDK-only consensus header projection'

forbid "$FOLLOWER" \
  'network\.(mux|protocols\.(handshake|leios))|\b(Mux|HandshakeClient|LeiosFetchClient|LeiosVotesClient|LeiosBlockNotifyClient)\b' \
  'API-R12-1233..1244'
require "$FOLLOWER" '\bLeiosObservationSession\b' 'the owner-neutral Leios observation session'

forbid "$ADAPTER" 'network\.protocols\.leios\.' 'API-R12-1245..1254'
require "$ADAPTER" 'LeiosObservationSession\.Observation' \
  'the owner-neutral Leios observation value'

forbid "$ROLLBACK_VIEW" \
  'network\.mux|network\.protocols\.(Responders|chainsync)|\b(MuxChannel|ChainSyncRequest)\b' \
  'API-R12-1287'
require "$ROLLBACK_VIEW" 'InboundN2nListener\.ChainView' 'the accepted read-only chain view'

forbid "$ROLLBACK_PEER" \
  'network\.mux|network\.protocols\.(blockfetch|handshake|keepalive)|\bServerSocket\b' \
  'API-R12-1301/1305'
require "$ROLLBACK_PEER" '\bInboundN2nListener\b' 'the accepted inbound listener facade'
require "$ROLLBACK_PEER" '\bN2nResponderSession\b' 'the accepted responder session handle'

for id in \
  API-R12-{1233..1254} \
  API-R12-1287 \
  API-R12-1301 \
  API-R12-1305; do
  require_migrated "$id"
done

printf 'PASS CUT-K8 protocol observation residuals (27 historical rows, exact 5 consumers)\n'
