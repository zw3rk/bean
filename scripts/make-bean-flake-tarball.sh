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
# Build the deterministic flake tarball served at
#   https://bean.zw3rk.com/flake/bean-<version>.tar.gz
# containing exactly: flake.nix, flake.lock, nix/bean-release.json (with every
# `local` override stripped as a safety net — the tracked file carries none; local
# overrides live in the untracked nix/bean-release.local.json, never staged),
# nix/bean-packages.nix, nix/cardano-node-wrapper.sh, plus the vendored
# cardano-node compatibility shim (nix/compat/) so the published flake's
# cardano-node package builds without the full worktree.
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
VERSION=
OUTPUT_DIR=
VERSION_PATTERN='^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'

usage() {
  printf '%s\n' \
    'usage: scripts/make-bean-flake-tarball.sh --version X.Y.Z[-suffix] --output-dir DIR'
}

while (($#)); do
  case "$1" in
    --version) shift; VERSION=${1-} ;;
    --output-dir) shift; OUTPUT_DIR=${1-} ;;
    -h|--help) usage; exit 0 ;;
    *) printf '✗ unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

fail() { printf '✗ %s\n' "$*" >&2; exit 1; }

[[ "$VERSION" =~ $VERSION_PATTERN ]] || fail "--version must match $VERSION_PATTERN"
[[ -n "$OUTPUT_DIR" ]] || fail "--output-dir is required"
mkdir -p "$OUTPUT_DIR"
OUTPUT_DIR=$(cd "$OUTPUT_DIR" && pwd -P)

for f in flake.nix flake.lock nix/bean-release.json nix/bean-packages.nix \
         nix/cardano-node-wrapper.sh \
         scripts/cardano-node-compat/cardano-node.sh \
         scripts/cardano-node-compat/wb-translate-lib.sh; do
  [[ -f "$ROOT/$f" ]] || fail "missing $f"
done
python3 -c 'import json; d=json.load(open("nix/bean-release.json")); assert d["version"] == "'"$VERSION"'", "bean-release.json version mismatch"' \
  || fail "nix/bean-release.json names a different version than --version $VERSION"

EPOCH=$(git -C "$ROOT" show -s --format=%ct HEAD)
WORK=$(mktemp -d "${OUTPUT_DIR}/.bean-flake-work.XXXXXX")
cleanup() { chmod -R u+w "$WORK" 2>/dev/null || true; rm -rf "$WORK"; }
trap cleanup EXIT
STAGE="$WORK/stage"
mkdir -p "$STAGE/nix/compat"
cp "$ROOT/flake.nix" "$ROOT/flake.lock" "$STAGE/"
cp "$ROOT/nix/bean-release.json" "$ROOT/nix/bean-packages.nix" \
  "$ROOT/nix/cardano-node-wrapper.sh" "$STAGE/nix/"
chmod 0444 "$STAGE/nix/bean-packages.nix" "$STAGE/nix/cardano-node-wrapper.sh"
# The published flake must never ship laptop `local` overrides: they point at
# file paths that do not exist on any other machine, and the flake prefers
# `local` over `url`. Strip every `local` key from the staged copy only as a safety
# net — the tracked worktree copy carries none (local overrides live in the untracked,
# gitignored nix/bean-release.local.json, which is never staged).
python3 - "$STAGE/nix/bean-release.json" <<'EOF'
import json, sys
path = sys.argv[1]
with open(path) as f:
    release = json.load(f)
for spec in release.get("systems", {}).values():
    spec.pop("local", None)
with open(path, "w") as f:
    json.dump(release, f, indent=2, sort_keys=True)
    f.write("\n")
EOF
cp "$ROOT/scripts/cardano-node-compat/cardano-node.sh" \
   "$ROOT/scripts/cardano-node-compat/wb-translate-lib.sh" "$STAGE/nix/compat/"
chmod 0444 "$STAGE/flake.nix" "$STAGE/flake.lock" "$STAGE/nix/bean-release.json" \
  "$STAGE/nix/bean-packages.nix" \
  "$STAGE/nix/compat/cardano-node.sh" "$STAGE/nix/compat/wb-translate-lib.sh"
# Packaging-bug checks (x86_64-linux smoke, round 5): the flake imports
# ./nix/bean-packages.nix unconditionally, and the published release manifest
# must carry no `local` key.
[[ -f "$STAGE/nix/bean-packages.nix" ]] || fail "staged flake lacks nix/bean-packages.nix"
python3 - "$STAGE/nix/bean-release.json" <<'EOF'
import json, sys
release = json.load(open(sys.argv[1]))
leaked = [s for s, spec in release.get("systems", {}).items() if "local" in spec]
if leaked:
    sys.exit("staged bean-release.json still has `local` for: " + ", ".join(sorted(leaked)))
EOF

TARBALL="$OUTPUT_DIR/bean-$VERSION.tar.gz"
python3 - "$STAGE" "$TARBALL" "$EPOCH" <<'EOF'
import gzip, os, sys, tarfile
src, out, epoch = sys.argv[1], sys.argv[2], int(sys.argv[3])
names = []
for root, dirs, files in os.walk(src):
    dirs.sort()
    for f in sorted(files):
        names.append(os.path.join(root, f))
with open(out, 'wb') as raw:
    with gzip.GzipFile(filename='', mode='wb', compresslevel=9, mtime=0, fileobj=raw) as gz:
        with tarfile.open(fileobj=gz, mode='w', format=tarfile.PAX_FORMAT) as tar:
            for path in names:
                arc = os.path.relpath(path, src)
                ti = tar.gettarinfo(path, arcname=arc)
                ti.uid = ti.gid = 0
                ti.uname = ti.gname = ''
                ti.mtime = epoch
                ti.pax_headers = {}
                with open(path, 'rb') as f:
                    tar.addfile(ti, f)
EOF

SHA=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$TARBALL")
SIZE=$(wc -c <"$TARBALL" | tr -d ' ')
printf 'PASS: %s (%s bytes, sha256 %s)\n' "$TARBALL" "$SIZE" "$SHA"
