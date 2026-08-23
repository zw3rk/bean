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
# Fixtures for the COMMIT-TIME secret gate (AR4-05): a clean staged change passes; a staged PEM
# private key and a staged Cardano bech32 signing key each fail; the affirmative override proceeds.
set -euo pipefail

ROOT=$(git rev-parse --show-toplevel)
GATE="$ROOT/scripts/check-commit-secrets.sh"

command -v gitleaks >/dev/null 2>&1 || { echo "SKIP: gitleaks not on PATH"; exit 0; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
git init -q
git config user.email t@t.t
git config user.name t
cp "$ROOT/.gitleaks.toml" .
mkdir -p scripts
cp "$ROOT/scripts/check-push-secrets.sh" scripts/
cp "$GATE" scripts/
git add .
git commit -qm base

fail() { echo "FAIL: $1" >&2; exit 1; }

# 1. clean staged change → passes
echo hi > ok.txt
git add ok.txt
bash scripts/check-commit-secrets.sh >/dev/null 2>&1 || fail "a clean staged change was rejected"
git reset -q ok.txt
rm ok.txt

# 2. staged PEM private key → fails. The marker is assembled from fragments so THIS test file
# carries no matchable literal (the WRITTEN leak.pem is byte-identical to a real key block, which is
# what check-commit-secrets.sh scans). Same technique the scanner's own fixtures use.
begin="-----BEGIN OPENSSH PRIVATE ""KEY-----"
end="-----END OPENSSH PRIVATE ""KEY-----"
{
  printf '%s\n' "$begin"
  printf '%s\n' "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZWQyNTUx"
  printf '%s\n' "OQAAACDActualLookingKeyMaterialXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX"
  printf '%s\n' "$end"
} > leak.pem
git add leak.pem
if bash scripts/check-commit-secrets.sh >/dev/null 2>&1; then fail "a staged PEM private key was not caught"; fi
# 3. affirmative override proceeds
BEAN_ALLOW_SECRET_COMMIT=1 bash scripts/check-commit-secrets.sh >/dev/null 2>&1 \
  || fail "BEAN_ALLOW_SECRET_COMMIT=1 did not proceed"
git reset -q leak.pem
rm leak.pem

# 4. staged Cardano bech32 signing key → fails. Assembled from fragments (HRP + body) so the
# source has no matchable literal; the written file is a real bech32 signing-key shape.
hrp="kes_""sk1"
printf '%s%s\n' "$hrp" "qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq" > s.txt
git add s.txt
if bash scripts/check-commit-secrets.sh >/dev/null 2>&1; then fail "a staged bech32 signing key was not caught"; fi

echo "PASS: commit-secret gate fixtures"
