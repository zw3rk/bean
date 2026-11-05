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
# Fake cardano-cli for cardano-node.sh self-tests (committed fixture, used
# via PATH as `cardano-cli`). Answers `query tip` from the environment;
# every other argv fails, so the tip-poller path is exercised, never a
# socket-exists fallback.
#
#   FAKE_TIP_SLOT / FAKE_TIP_BLOCK  tip numbers to report (default 0).
#   FAKE_TIP_FAIL=1                 every tip query fails silently (exit 1),
#                                   modelling the Dijkstra silent-fail shape
#                                   (a real `query tip` failure under
#                                   2>/dev/null looks exactly like this).
set -euo pipefail

if [[ "${1-}" == "query" && "${2-}" == "tip" ]]; then
  if [[ "${FAKE_TIP_FAIL-}" == "1" ]]; then
    exit 1
  fi
  printf '{"slot":%s,"block":%s,"hash":null}\n' "${FAKE_TIP_SLOT-0}" "${FAKE_TIP_BLOCK-0}"
  exit 0
fi
printf 'fake cardano-cli: unsupported argv: %s\n' "$*" >&2
exit 1
