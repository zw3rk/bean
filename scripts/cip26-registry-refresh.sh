#!/usr/bin/env bash
# Refresh a local Cardano Token Registry (CIP-26) mirror for CNT exports.
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
usage: scripts/cip26-registry-refresh.sh <mirror-root> [--repo=<url-or-path>] [--ref=<git-ref>]

Creates:
  <mirror-root>/mappings/*.json
  <mirror-root>/source.properties

Pass <mirror-root>/mappings to :bean-index:cntDexExport as --cip26-dir.
EOF
}

ROOT="${1:-}"
if [ -z "$ROOT" ] || [ "$ROOT" = "-h" ] || [ "$ROOT" = "--help" ]; then
  usage
  if [ -z "$ROOT" ]; then
    exit 2
  fi
  exit 0
fi
shift

REPO="https://github.com/cardano-foundation/cardano-token-registry.git"
REF="master"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --repo=*) REPO="${1#--repo=}" ;;
    --ref=*) REF="${1#--ref=}" ;;
    *)
      echo "unknown argument: $1" >&2
      usage
      exit 2
      ;;
  esac
  shift
done

command -v git >/dev/null 2>&1 || { echo "git is required" >&2; exit 1; }
command -v node >/dev/null 2>&1 || { echo "node is required" >&2; exit 1; }

parent="$(dirname "$ROOT")"
base="$(basename "$ROOT")"
mkdir -p "$parent"
tmp="$(mktemp -d "$parent/.${base}.tmp.XXXXXX")"
clone="$tmp/repo"
next="$tmp/next"
cleanup() {
  rm -rf "$tmp"
}
trap cleanup EXIT

if ! git clone --quiet --no-tags --depth=1 --branch "$REF" "$REPO" "$clone" 2>/dev/null; then
  rm -rf "$clone"
  git clone --quiet --no-tags --depth=1 "$REPO" "$clone"
  git -C "$clone" checkout --quiet "$REF"
fi
if [ ! -d "$clone/mappings" ]; then
  echo "registry repo has no mappings directory: $REPO@$REF" >&2
  exit 1
fi
json_count="$(find "$clone/mappings" -type f -name '*.json' | wc -l | tr -d ' ')"
if [ "$json_count" = "0" ]; then
  echo "registry mappings directory is empty: $REPO@$REF" >&2
  exit 1
fi

mappings_sha256="$(
node - "$clone/mappings" <<'NODE'
const fs = require("node:fs");
const crypto = require("node:crypto");
const path = require("node:path");

const root = process.argv[2];

function fail(message) {
  console.error(message);
  process.exit(1);
}

function relativeName(file) {
  return path.relative(root, file).split(path.sep).join("/");
}

function mappingFiles(dir) {
  const entries = fs.readdirSync(dir, { withFileTypes: true })
    .sort((a, b) => a.name.localeCompare(b.name));
  const files = [];
  for (const entry of entries) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      files.push(...mappingFiles(fullPath));
    } else if (entry.isFile() && entry.name.endsWith(".json")) {
      files.push(fullPath);
    }
  }
  return files;
}

const files = mappingFiles(root);
if (files.length === 0) {
  fail(`registry mappings directory is empty: ${root}`);
}

const digest = crypto.createHash("sha256");
for (const file of files) {
  const rel = relativeName(file);
  const bytes = fs.readFileSync(file);
  let parsed;
  try {
    parsed = JSON.parse(bytes.toString("utf8"));
  } catch (error) {
    fail(`invalid CIP-26 mapping JSON in ${rel}: ${error.message}`);
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    fail(`CIP-26 mapping is not a JSON object: ${rel}`);
  }
  if (typeof parsed.subject !== "string" || parsed.subject.trim() === "") {
    fail(`CIP-26 mapping lacks non-empty subject: ${rel}`);
  }
  digest.update(rel, "utf8");
  digest.update("\0");
  digest.update(bytes);
  digest.update("\0");
}
console.log(digest.digest("hex"));
NODE
)"

mkdir -p "$next"
cp -R "$clone/mappings" "$next/mappings"
commit="$(git -C "$clone" rev-parse HEAD)"
timestamp="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
{
  printf 'repo=%s\n' "$REPO"
  printf 'ref=%s\n' "$REF"
  printf 'commit=%s\n' "$commit"
  printf 'refreshed_at=%s\n' "$timestamp"
  printf 'mapping_count=%s\n' "$json_count"
  printf 'mappings_sha256=%s\n' "$mappings_sha256"
  printf 'cip26_dir=%s\n' "$ROOT/mappings"
} >"$next/source.properties"

backup="$parent/.${base}.previous"
rm -rf "$backup"
if [ -e "$ROOT" ]; then
  mv "$ROOT" "$backup"
fi
mv "$next" "$ROOT"
rm -rf "$backup"

echo "✓ CIP-26 registry mirror refreshed"
echo "  root: $ROOT"
echo "  cip26-dir: $ROOT/mappings"
echo "  commit: $commit"
echo "  mappings: $json_count"
echo "  mappings-sha256: $mappings_sha256"
