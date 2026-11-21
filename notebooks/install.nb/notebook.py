#!/usr/bin/env python3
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
"""Generator for install.ipynb, "Install and verify Bean" (`make notebook` runs it)."""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import nbcells  # noqa: E402

INTRO = r"""
# Install and verify Bean

This walkthrough installs a Bean release package on a plain Linux or macOS host and proves that it
works, step by step, the way a user does it:

1. install Java 25 with the system package manager;
2. get the release package, check its SHA-256 sums and unpack it;
3. run the portability check;
4. run `cardano-bean --help`, `native-smoke` and a local N2C round trip;
5. see the clear refusal when no Java is installed.

CI runs this notebook on Ubuntu 24.04 (x86_64 and arm64) and macOS 15 and checks the marker lines
it prints (`BEAN_…`). Windows has its own scripted install test (`scripts/smoke-distribution.ps1`).

Run it with `nix develop -c jupyter-lab` in this directory, or headless:
`BEAN_PACKAGE=<dir> make notebook-run NB=install`.
"""

HELP_MD = r"""
## 5. The launcher

`cardano-bean --help` lists the modes and prints the exact version; `--version` prints only that.
"""

HELP = r"""
( set -euo pipefail
  cardano-bean --help
  [ "$(cardano-bean --version)" = "cardano-bean $VERSION" ]
  echo "BEAN_HELP_OK version=$VERSION"
)
"""

NATIVE_MD = r"""
## 6. The native libraries

`native-smoke` loads the three bundled libraries (libsodium with VRF, blst, libsecp256k1) through
the same bindings the node uses.
"""

NATIVE = r"""
cardano-bean native-smoke
"""

N2C_MD = r"""
## 7. A local N2C round trip

`local-n2c` serves the node-to-client protocol on a Unix socket, with no chain and no network
connection. `query-tip`, a second process, connects to that socket, runs the N2C handshake and
asks for the tip with LocalStateQuery. A node with no chain answers the origin. The server runs in
the background and is stopped by its pid.
"""

N2C = r"""
( set -euo pipefail
  sock=$BEAN_WORK/n2c.sock
  log=$BEAN_WORK/local-n2c.log
  rm -f "$sock"
  cardano-bean local-n2c --socket "$sock" --magic 2 >"$log" 2>&1 &
  pid=$!
  trap 'kill "$pid" 2>/dev/null || true' EXIT
  for _ in $(seq 1 120); do
    grep -q 'serving N2C' "$log" && break
    kill -0 "$pid" 2>/dev/null || { cat "$log"; echo "✗ local-n2c exited" >&2; exit 1; }
    sleep 0.5
  done
  cat "$log"
  tip=$(cardano-bean query-tip --socket "$sock" --magic 2)
  echo "$tip"
  [ "$tip" = "N2C_TIP origin" ]
  echo "BEAN_LOCAL_N2C_OK pid=$pid"
)
"""

NOJAVA_MD = r"""
## 8. Without Java

With no Java reachable (`BEAN_JAVA` and `JAVA_HOME` unset, no `java` on `PATH`) the launcher
stops with exit code 3 and prints the install commands for each OS.
"""

NOJAVA = r"""
( set -uo pipefail
  bin=$(mktemp -d)
  for tool in bash env cat dirname uname sed head tr; do ln -s "$(command -v "$tool")" "$bin/$tool"; done
  out=$(env -u JAVA_HOME -u BEAN_JAVA PATH="$bin" "$BEAN_HOME/bin/cardano-bean" native-smoke 2>&1)
  status=$?
  rm -rf "$bin"
  echo "$out"
  echo "exit status: $status"
  [ "$status" -eq 3 ] && case "$out" in *"needs Java 25 or newer"*"apt install openjdk-25-jre-headless"*) true ;; *) false ;; esac \
    && echo "BEAN_NO_JAVA_REFUSED exit=$status"
)
"""

DONE_MD = r"""
## Done

The package installed on this host's own Java 25, passed the portability check, loaded its native
libraries and answered over N2C. Next: [`mithril-sync.nb`](../mithril-sync.nb/) boots a node from
a Mithril snapshot and follows a public network.
"""


def cells():
    return (
        [("markdown", "intro", INTRO)]
        + nbcells.common_cells()
        + [
            ("markdown", "help-md", HELP_MD),
            ("code", "help", HELP),
            ("markdown", "native-md", NATIVE_MD),
            ("code", "native", NATIVE),
            ("markdown", "n2c-md", N2C_MD),
            ("code", "n2c", N2C),
            ("markdown", "nojava-md", NOJAVA_MD),
            ("code", "nojava", NOJAVA),
            ("markdown", "done", DONE_MD),
        ]
    )


if __name__ == "__main__":
    nbcells.main(cells)(os.path.join(os.path.dirname(os.path.abspath(__file__)), "install.ipynb"))
