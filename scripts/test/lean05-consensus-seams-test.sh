#!/usr/bin/env bash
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
cd "$ROOT"

new_sources=(
  consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVotingKey.java
  consensus/src/main/java/com/zw3rk/bean/consensus/praos/PraosNonceCheckpoint.java
  consensus/src/main/java/com/zw3rk/bean/consensus/LeadershipScheduleProbe.java
  ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamsScalars.java
)
old_sources=(
  node-app/src/main/java/com/zw3rk/bean/node/forge/LeiosVotingKey.java
  node-app/src/main/java/com/zw3rk/bean/node/PraosNonceCheckpoint.java
  node-app/src/test/java/com/zw3rk/bean/node/forge/LeiosVotingKeyTest.java
)

for source in "${new_sources[@]}"; do
  test -f "$source" || {
    echo "missing consensus/ledger seam: $source" >&2
    exit 1
  }
done
for source in "${old_sources[@]}"; do
  test ! -e "$source" || {
    echo "stale node implementation seam remains: $source" >&2
    exit 1
  }
done

if rg -n \
  'com\\.zw3rk\\.bean\\.node\\.(forge\\.LeiosVotingKey|PraosNonceCheckpoint)' \
  node-app/src/main node-app/src/test; then
  echo "node sources still import an old implementation seam" >&2
  exit 1
fi

if rg -n \
  'import com\\.zw3rk\\.bean\\.consensus\\.BlockForge' \
  node-ops-tools/src/main/java/com/zw3rk/bean/node/replay/EtaScheduleProbeMain.java; then
  echo "EtaScheduleProbeMain still reaches through the narrow probe seam" >&2
  exit 1
fi

if rg -n \
  'record Fields|import com\\.zw3rk\\.bean\\.cbor\\.CborReader' \
  node-ops-tools/src/main/java/com/zw3rk/bean/node/replay/PParamsCompare.java; then
  echo "PParamsCompare still owns the ledger decoder" >&2
  exit 1
fi

grep -Fq 'api(project(":ledger-conway"))' consensus/build.gradle.kts || {
  echo "consensus publication does not expose ledger types used by its public signatures" >&2
  exit 1
}

echo "lean05 consensus seams: PASS"
