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
# Produce a bean-loadable Conway ledger snapshot for `make node SNAPSHOT=…`. Mithril's V2 backend
# downloads BOTH the certified immutable chain AND — with --include-ancillary — the last *ledger
# state snapshot* directly, so NO cardano-node replay is needed. cardano-node 11.x writes the
# UTxO-HD `utxohd-mem` flavor as `db/ledger/<slot>/{meta, state, tables}` (a single `tables` file,
# not `tables/tvar`); bean's SnapshotLoader reads `state` (pparams/nonces/stake) and `tables` (the
# UTxO: array(1) + a MemPack TxIn→TxOut map) verbatim — verified by MithrilSnapshotLoadTest against
# a real 3M-entry Preview snapshot. See lode/research/ledger/snapshot-format.md.
#
# Env (Preview defaults; override for preprod/mainnet):
#   NET                 preview
#   MITHRIL_VERSION     2617.0   (the mithril-client release to use)
#   START               <empty>  set to the latest immutable number (see `… snapshot list`) to fetch
#                                 only the tail immutable + the ledger snapshot (≈1 GB vs the full DB)
#   DIGEST              latest   a specific Mithril snapshot digest to download instead of `latest`
#                                 (e.g. to fetch a PRE-hard-fork snapshot for a cross-fork soak —
#                                 see lode/runbooks/preprod-vanrossem-fork-soak.md). Mithril prunes
#                                 old snapshots, so pin the digest explicitly + preserve the result.
#   DB                  db/<NET>
set -euo pipefail

NET="${NET:-preview}"
DB="${DB:-db/$NET}"
DIGEST="${DIGEST:-latest}"
MITHRIL_VERSION="${MITHRIL_VERSION:-2617.0}"
# Mithril network keyed by Cardano network (pre-release-preview tracks Preview).
case "$NET" in
  preview)  MNET="pre-release-preview"; AGG="https://aggregator.pre-release-preview.api.mithril.network/aggregator" ;;
  preprod)  MNET="release-preprod";     AGG="https://aggregator.release-preprod.api.mithril.network/aggregator" ;;
  mainnet)  MNET="release-mainnet";     AGG="https://aggregator.release-mainnet.api.mithril.network/aggregator" ;;
  *) echo "unknown NET=$NET" >&2; exit 2 ;;
esac
VKEY_BASE="https://raw.githubusercontent.com/input-output-hk/mithril/main/mithril-infra/configuration/$MNET"

say() { printf '\033[1m%s\033[0m\n' "$*"; }

# --- locate (or fetch) a mithril-client binary for this platform --------------------------------
# The flake's mithril-client-cli is a musl (Linux) static build; on macOS we use the signed release
# binary. Cache it under .cache/ so repeat runs are instant.
say "① obtain mithril-client $MITHRIL_VERSION"
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64)  ASSET="macos-arm64" ;;
  Linux-x86_64)  ASSET="linux-x64" ;;
  Linux-aarch64) ASSET="linux-arm64" ;;
  *) echo "unsupported platform $(uname -s)-$(uname -m)" >&2; exit 2 ;;
esac
CACHE=".cache/mithril-$MITHRIL_VERSION-$ASSET"
MC="$CACHE/mithril-client"
if [ ! -x "$MC" ]; then
  mkdir -p "$CACHE"
  URL="https://github.com/input-output-hk/mithril/releases/download/$MITHRIL_VERSION/mithril-$MITHRIL_VERSION-$ASSET.tar.gz"
  say "  downloading $URL"
  curl -sSL "$URL" | tar xz -C "$CACHE"
fi
"$MC" --version

# --- the verification keys (published in the Mithril repo) --------------------------------------
GENESIS="$(curl -sSL "$VKEY_BASE/genesis.vkey")"
ANCILLARY="$(curl -sSL "$VKEY_BASE/ancillary.vkey")"
[ -n "$GENESIS" ] && [ -n "$ANCILLARY" ] || { echo "could not fetch Mithril vkeys" >&2; exit 1; }

# --- download the chain + ledger-state snapshot -------------------------------------------------
say "② mithril-client: download the certified $NET ledger snapshot ($DIGEST) into $DB"
mkdir -p "$DB"
AGGREGATOR_ENDPOINT="$AGG" \
  "$MC" cardano-db download "$DIGEST" \
    --backend v2 \
    ${START:+--start "$START"} \
    --include-ancillary \
    --genesis-verification-key "$GENESIS" \
    --ancillary-verification-key "$ANCILLARY" \
    --download-dir "$DB" \
    --allow-override

# --- persist the Mithril ancillary verification artifacts (ADR-0013 track 1) --------------------
# So bean can RE-verify the snapshot in-process at boot (fail-closed) — independent of this script.
# The ancillary base is $DB/db (where the manifest's relative paths root). The vkey is cheap. The
# ancillary_manifest.json (which bean re-verifies) is the LAST member of the ancillary archive and
# mithril-client does not retain it, so we capture any leftover, else stream the archive from the
# aggregator and extract just that one ~1 KB file. Best-effort: a failure leaves bean to boot with a
# loud "unverified" warning rather than breaking `make snapshot`.
DBROOT="$DB/db"
if [ -d "$DBROOT" ]; then
  printf '%s' "$ANCILLARY" > "$DBROOT/ancillary.vkey"
  say "✓ persisted ancillary.vkey → $DBROOT/ancillary.vkey"

  if [ ! -f "$DBROOT/ancillary_manifest.json" ]; then
    LEFTOVER="$(find "$DB" -name ancillary_manifest.json -type f 2>/dev/null | head -1 || true)"
    if [ -n "$LEFTOVER" ]; then
      cp "$LEFTOVER" "$DBROOT/ancillary_manifest.json"
    else
      say "  fetching the ancillary manifest from the aggregator (one-time)…"
      HASH="$DIGEST"
      [ "$DIGEST" = "latest" ] && HASH="$(curl -sSL "$AGG/artifact/cardano-database" | jq -r '.[0].hash // empty')"
      URI="$(curl -sSL "$AGG/artifact/cardano-database/$HASH" \
               | jq -r '.ancillary.locations[]?.uri | select(type=="string")' | head -1)"
      if [ -n "$URI" ]; then
        curl -sSL "$URI" | zstd -dc 2>/dev/null | tar -xf - -C "$DBROOT" ancillary_manifest.json 2>/dev/null || true
      fi
    fi
  fi

  # Guard the (rare) 'latest' race: the manifest must reference the ledger snapshot(s) we actually
  # downloaded. If the aggregator advanced between the download and this fetch, discard the mismatched
  # manifest (boot unverified, not a fail-closed abort on a non-attack mismatch).
  if [ -f "$DBROOT/ancillary_manifest.json" ]; then
    for d in "$DBROOT"/ledger/*/; do
      [ -d "$d" ] || continue
      slot="$(basename "$d")"
      if ! grep -q "\"ledger/$slot/state\"" "$DBROOT/ancillary_manifest.json"; then
        say "ⓘ fetched manifest does not match the downloaded snapshot (aggregator advanced); discarding"
        rm -f "$DBROOT/ancillary_manifest.json"
        break
      fi
    done
  fi

  if [ -f "$DBROOT/ancillary_manifest.json" ]; then
    say "✓ ancillary_manifest.json persisted — bean verifies the snapshot at boot (fail-closed)"
  else
    say "ⓘ ancillary_manifest.json not persisted — bean boots with an 'unverified' warning."
    say "  (see ADR-0013 / lode/plan/mithril-in-node-verification.md)"
  fi

  # --- Tier 2: persist the genesis vkey + the certificate chain (tip → genesis) ------------------
  # bean re-verifies the STM chain-of-trust at boot (MithrilCertificateChain). The chain is walked
  # from the snapshot's certificate via `previous_hash` to the genesis (Ed25519-signed) root.
  # Best-effort + bounded; an incomplete fetch leaves boot to note it unverified.
  printf '%s' "$GENESIS" > "$DBROOT/genesis.vkey"
  if [ ! -f "$DBROOT/certificate-chain.json" ]; then
    HASH="$DIGEST"
    [ "$DIGEST" = "latest" ] && HASH="$(curl -sSL "$AGG/artifact/cardano-database" | jq -r '.[0].hash // empty')"
    CERT_HASH="$(curl -sSL "$AGG/artifact/cardano-database/$HASH" | jq -r '.certificate_hash // empty')"
    if [ -n "$CERT_HASH" ]; then
      say "  fetching the certificate chain (tip → genesis)…"
      : > "$DBROOT/.chain.tmp"; h="$CERT_HASH"; reached_genesis=0; i=0
      while [ -n "$h" ] && [ "$i" -lt 20000 ]; do
        c="$(curl -sSL "$AGG/certificate/$h")" || break
        printf '%s\n' "$c" >> "$DBROOT/.chain.tmp"
        if [ "$(printf '%s' "$c" | jq -r 'if .multi_signature=="" then 1 else 0 end')" = "1" ]; then
          reached_genesis=1; break
        fi
        h="$(printf '%s' "$c" | jq -r '.previous_hash // ""')"; i=$((i + 1))
      done
      if [ "$reached_genesis" = "1" ]; then
        jq -s '.' "$DBROOT/.chain.tmp" > "$DBROOT/certificate-chain.json"
        say "✓ certificate-chain.json persisted ($((i + 1)) certs) — bean verifies it to genesis at boot"
      else
        say "ⓘ certificate chain fetch did not reach genesis; boot notes it unverified"
      fi
      rm -f "$DBROOT/.chain.tmp"
    fi
  fi

  # --- Tier 2 (content binding): persist the cardano-database per-immutable digests list ----------
  # bean recomputes the Merkle Mountain Range root from these at boot and binds it to the tip
  # certificate's signed cardano_database_merkle_root (CardanoDatabaseDigests + MithrilMmr + Blake2s).
  # Use the BEACON-SPECIFIC archive (not the 'latest' route) so the digests match the persisted
  # certificate's beacon exactly — no race. Best-effort; absence ⇒ boot notes the binding skipped.
  if [ ! -f "$DBROOT/cardano-database-digests.json" ]; then
    DHASH="$DIGEST"
    [ "$DIGEST" = "latest" ] && DHASH="$(curl -sSL "$AGG/artifact/cardano-database" | jq -r '.[0].hash // empty')"
    DURI="$(curl -sSL "$AGG/artifact/cardano-database/$DHASH" \
              | jq -r '.digests.locations[]? | select(.type=="cloud_storage") | .uri' | head -1)"
    if [ -n "$DURI" ]; then
      say "  fetching the cardano-database digests (content binding, one-time)…"
      curl -sSL "$DURI" | zstd -dc 2>/dev/null | tar -xO 2>/dev/null \
        > "$DBROOT/cardano-database-digests.json" || true
      if [ -s "$DBROOT/cardano-database-digests.json" ]; then
        say "✓ cardano-database-digests.json persisted — bean recomputes + binds the Merkle root at boot"
      else
        rm -f "$DBROOT/cardano-database-digests.json"
        say "ⓘ cardano-database digests fetch failed; boot skips the Merkle-root content binding"
      fi
    fi
  fi
fi

# --- report the snapshot bean should load -------------------------------------------------------
# Snapshot dirs are named by slot number; pick the highest (newest) — numeric, not `ls`-by-mtime.
SNAP_DIR=""; best=-1
for d in "$DB"/db/ledger/*/; do
  [ -d "$d" ] || continue
  s="$(basename "$d")"
  if [ "$s" -gt "$best" ] 2>/dev/null; then best="$s"; SNAP_DIR="${d%/}"; fi
done
if [ -z "$SNAP_DIR" ]; then
  echo "no ledger snapshot found under $DB/db/ledger — did --include-ancillary run?" >&2
  exit 1
fi
say "✓ ledger snapshot ready: $SNAP_DIR  (state + tables; backend $(grep -o 'utxohd-[a-z]*' "$SNAP_DIR/meta" 2>/dev/null || echo '?'))"
cat <<EOF

  Load it as a full node (bean follows from the snapshot point, diffuses, serves N2C):
      make node NETWORK=$NET SNAPSHOT=$SNAP_DIR
EOF
