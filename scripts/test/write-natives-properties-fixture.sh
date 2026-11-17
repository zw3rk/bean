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
# Test fixture: write a natives.properties in the shape scripts/build-portable-natives.sh records,
# pinned to the real source archives in config/natives/native-sources.tsv (so the notices check
# finds their sha256), without building anything.
#
# usage: scripts/test/write-natives-properties-fixture.sh PLATFORM OUTPUT_FILE
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)
platform=$1
out=$2
{
  printf 'platform=%s\n' "$platform"
  printf 'build_host=fixture\n'
  printf 'cc=fixture cc 1.0\n'
  while IFS=$'\t' read -r component version url sha; do
    [[ -z "$component" || "$component" == \#* || "$component" == component ]] && continue
    printf 'native.%s.version=%s\n' "$component" "$version"
    printf 'native.%s.source=%s\n' "$component" "$url"
    printf 'native.%s.source_sha256=%s\n' "$component" "$sha"
    printf 'native.%s.build=fixture\n' "$component"
  done <"$ROOT/config/natives/native-sources.tsv"
} >"$out"
