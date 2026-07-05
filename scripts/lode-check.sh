#!/usr/bin/env bash
# Verify living-documentation integrity (rule 2): relative markdown links
# resolve, local markdown anchors resolve, ADR files are numbered without gaps,
# and every non-reserved doc is OKF v0.1 conformant (ADR-0019).
set -euo pipefail

repo_root="$(git rev-parse --show-toplevel)"
anchor_cache="$(mktemp -d)"
trap 'rm -rf "$anchor_cache"' EXIT

slugify_heading() {
  # shellcheck disable=SC2016  # backticks are literal sed content (strip md `code` spans), not command substitution
  sed -E \
    -e 's/[[:space:]]+#+[[:space:]]*$//' \
    -e 's/<[^>]*>//g' \
    -e 's/`([^`]*)`/\1/g' \
    -e 's/&[A-Za-z0-9#]+;//g' \
    -e 's/[^[:alnum:] _-]//g' \
    -e 's/[[:space:]]+/-/g' \
    -e 's/-+/-/g' \
    -e 's/^-//' \
    -e 's/-$//' |
    tr '[:upper:]' '[:lower:]'
}

anchors_for_file() {
  local file="$1" seen anchor base n
  seen="$(mktemp)"
  while IFS= read -r heading; do
    base="$(printf '%s' "$heading" | slugify_heading)"
    [ -n "$base" ] || continue
    n="$(grep -Fxc "$base" "$seen" || true)"
    if [ "$n" -eq 0 ]; then
      anchor="$base"
    else
      anchor="${base}-${n}"
    fi
    printf '%s\n' "$base" >>"$seen"
    printf '%s\n' "$anchor"
  done < <(sed -n -E 's/^#{1,6}[[:space:]]+(.+)$/\1/p' "$file")
  sed -n -E 's/.*<a[[:space:]][^>]*id="([^"]+)".*/\1/p' "$file"
  rm -f "$seen"
}

anchor_exists() {
  local file="$1" anchor="$2" cache
  cache="$anchor_cache/${file//\//__}.anchors"
  if [ ! -f "$cache" ]; then
    anchors_for_file "$file" >"$cache"
  fi
  if grep -Fx "$anchor" "$cache" >/dev/null; then
    return 0
  fi
  return 1
}

repo_path_for_existing_file() {
  local path="$1" abs
  [ -e "$path" ] || return 1
  abs="$(cd "$(dirname "$path")" && pwd -P)/$(basename "$path")"
  case "$abs" in
    "$repo_root"/*) printf '%s\n' "${abs#"$repo_root"/}" ;;
    *) return 1 ;;
  esac
}

link_fail=0
while IFS= read -r md; do
  dir="$(dirname "$md")"
  while IFS= read -r tgt; do
    case "$tgt" in http*|mailto:*|"") continue ;; esac # http* also covers https*
    t="${tgt%%#*}"
    fragment=""
    case "$tgt" in *"#"*) fragment="${tgt#*#}" ;; esac
    resolved=""
    if [ -z "$t" ]; then
      resolved="$md"
    elif [ -e "$dir/$t" ]; then
      resolved="$dir/$t"
    elif [ -e "$t" ]; then
      resolved="$t"
    fi
    if [ -z "$resolved" ]; then
      echo "✗ broken link in $md -> $tgt"
      link_fail=$((link_fail + 1))
      continue
    fi
    if [ -n "$fragment" ]; then
      resolved_repo="$(repo_path_for_existing_file "$resolved" || true)"
    fi
    if [ -n "$fragment" ] && [ "${resolved_repo##*.}" = "md" ]; then
      if ! git ls-files --error-unmatch -- "$resolved_repo" >/dev/null 2>&1; then
        echo "✗ untracked markdown link target in $md -> $tgt"
        link_fail=$((link_fail + 1))
        continue
      fi
      if ! anchor_exists "$resolved_repo" "$fragment"; then
        echo "✗ broken anchor in $md -> $tgt"
        link_fail=$((link_fail + 1))
      fi
    fi
  done < <(grep -oE '\]\([^)]+\)' "$md" | sed -E 's/^\]\((.+)\)$/\1/')
done < <(git ls-files 'lode/**/*.md' 'lode/*.md')

# ADR numbering: 0000,0001,... contiguous.
n=0
while IFS= read -r adr; do
  num="$(basename "$adr" | grep -oE '^[0-9]+' || echo)"
  expected="$(printf '%04d' "$n")"
  if [ "$num" != "$expected" ]; then
    echo "⚠ ADR numbering gap: expected $expected, found $(basename "$adr")"
  fi
  n=$((n + 1))
done < <(git ls-files 'lode/decisions/*.md' | grep -vE '/(index|log)\.md$' | sort)

# OKF v0.1 conformance (ADR-0019): every non-reserved lode/ doc carries YAML
# frontmatter with a non-empty `type`. Reserved filenames (index.md, log.md)
# are exempt from the type requirement.
okf_fail=0
while IFS= read -r md; do
  case "$(basename "$md")" in index.md|log.md) continue ;; esac
  if [ "$(head -1 "$md")" != "---" ]; then
    echo "✗ OKF: missing frontmatter in $md"; okf_fail=$((okf_fail + 1)); continue
  fi
  # non-empty top-level `type` before the closing --- ?
  if ! awk '
        NR==1 { next }
        /^---[[:space:]]*$/ { exit 1 }
        /^type:[[:space:]]*[^[:space:]]/ { exit 0 }
      ' "$md"; then
    echo "✗ OKF: missing/empty type in $md"; okf_fail=$((okf_fail + 1))
  fi
done < <(git ls-files 'lode/**/*.md' 'lode/*.md')

if [ "$link_fail" -gt 0 ]; then
  echo "✗ lode links: $link_fail broken link/anchor(s)"
  exit 1
fi

if [ "$okf_fail" -gt 0 ]; then
  echo "✗ OKF conformance: $okf_fail document(s) without a 'type' (run 'make docs')"
  exit 1
fi

echo "✓ lode docs: links and anchors resolve, ADRs numbered, OKF-conformant"
