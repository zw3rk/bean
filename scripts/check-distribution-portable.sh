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
# Portability gate for an UNPACKED node distribution (tarball or Windows zip), run locally and by
# every install-test job: no /nix/store byte string anywhere (jars unzipped included), and native
# libraries that depend only on the OS base libraries. The checks live in
# check-distribution-portable.py (standard-library Python, so every install image can run it).
#
# usage: scripts/check-distribution-portable.sh <unpacked-dir> [--max-glibc 2.35] [--max-macos 11.0]
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
for python in python3 python; do
  # Windows runners can carry a `python3` App Execution Alias stub that only opens the Store.
  if command -v "$python" >/dev/null 2>&1 && "$python" -c 'import sys; sys.exit(sys.version_info < (3, 8))' 2>/dev/null; then
    exec "$python" -I "$HERE/check-distribution-portable.py" "$@"
  fi
done
printf '✗ check-distribution-portable needs Python 3.8+ (python3 or python on PATH)\n' >&2
exit 2
