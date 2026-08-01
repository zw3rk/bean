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
  printf 'FAIL cut03b relay source boundary: %s\n' "$*" >&2
  exit 1
}

forbid() {
  local path="$1"
  local pattern="$2"
  local row="$3"
  if rg -n --quiet "$pattern" "$ROOT/$path"; then
    fail "$row still reaches $pattern from $path"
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

ETA="node-ops-tools/src/main/java/com/zw3rk/bean/node/replay/EtaRefoldMain.java"
MAIN="relay-app/src/main/java/com/zw3rk/bean/node/relay/RelayMain.java"
FOLLOW="relay-runtime/src/main/java/com/zw3rk/bean/node/follow/FollowSession.java"
PUSH="relay-runtime/src/main/java/com/zw3rk/bean/node/relay/RelayBlockPushServer.java"
BOOTSTRAP="relay-runtime/src/main/java/com/zw3rk/bean/node/relay/RelayBootstrapDialer.java"
SERVICE="relay-runtime/src/main/java/com/zw3rk/bean/node/relay/RelayService.java"
TX="relay-runtime/src/main/java/com/zw3rk/bean/node/relay/RelayTxForwarder.java"
UPSTREAM="relay-runtime/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamListener.java"

# The exact 14 historical R12 rows: removing a token from the old path is necessary but not
# sufficient, so each group below also requires its reviewed facade/owner-local replacement.
forbid "$ETA" 'network\.mux\.(Mux|MuxChannel)|\bMux\b' "API-R12-0192/0193"
forbid "$MAIN" 'RelayService::relayServer|\.relayServer\(\)' "API-R12-0257"
forbid "$FOLLOW" 'network\.mux\.(Mux|MuxChannel)|\bMux\b' "API-R12-0265/0266"
forbid "$PUSH" '\bProtocolViolationLog\b|\bResponders\b' "API-R12-0309/0310"
forbid "$BOOTSTRAP" '\bPeerSharingServer\b' "API-R12-0328"
forbid "$SERVICE" '\bLeiosRelayStore\b|\bRelayServer\b' "API-R12-0345/0347"
forbid "$TX" 'txsubmission2\.TxSubmission2[.;]|\bTxSubmission2\.' \
  "raw TxSubmission2 implementation surface"
forbid "$UPSTREAM" '\bProtocolViolationLog\b|\bKeepAliveServer\b|\bRelayServer\b' \
  "API-R12-0367/0376/0377"

require "$ETA" '\bN2nFollowSessions\b' "the accepted initiator follow facade"
require "$MAIN" 'RelayService::loadSheddable' "the owner-local load-shedding capability"
require "$FOLLOW" '\bN2nFollowSessions\b' "the accepted configured follow facade"
require "$PUSH" 'N2nResponders\.endOnViolation' "the accepted responder violation facade"
require "$BOOTSTRAP" 'N2nResponders\.start' "the accepted responder/PeerSharing facade"
require "$SERVICE" '\bInboundN2nListener\b' "the accepted inbound listener facade"
require "$SERVICE" '\bN2nResponderSession\b' "the accepted responder session handle"
require "$TX" '\bTxSubmission2WireSizes\.txWireSize' \
  "the reviewed TxSubmission2WireSizes wire-size API"
require "$UPSTREAM" 'N2nResponders\.startKeepAlive' "the accepted keepalive responder facade"

printf 'PASS cut03b relay source boundary (14 historical rows, 8 consumers)\n'
