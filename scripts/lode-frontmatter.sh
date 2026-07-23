#!/usr/bin/env bash
# OKF (Open Knowledge Format v0.1) frontmatter migration/guard for lode/ — ADR-0019.
#
# Idempotently injects the required `type` + recommended `title` into every
# tracked lode/ concept document that lacks OKF frontmatter:
#   - no frontmatter            -> prepend a fresh `--- type/title ---` block;
#   - jupytext frontmatter      -> insert type/title into the existing YAML block
#                                  (both tools tolerate extra top-level keys);
#   - already has top-level type -> left untouched, so author edits to
#                                   title/description/tags survive re-runs.
# Reserved OKF filenames (index.md, log.md) are owned elsewhere (the index
# generator / git history) and are skipped.
set -euo pipefail

# Map a lode/ path to its OKF `type` (taxonomy from the directory layout; ADR-0019).
okf_type() {
  case "$1" in
    lode/glossary.md)   echo "Glossary" ;;
    lode/roadmap.md)    echo "Roadmap" ;;
    lode/audit-*.md)    echo "Audit" ;;
    lode/ards/README.md) echo "Overview" ;;
    lode/ards/*)        echo "PRD" ;;
    lode/decisions/*)   echo "ADR" ;;
    lode/handoff/*)     echo "Report" ;;
    lode/plan/*)        echo "Plan" ;;
    lode/postmortem/*)  echo "Postmortem" ;;
    lode/reports/*)     echo "Report" ;;
    lode/review/*)      echo "Review" ;;
    lode/runbooks/*)    echo "Runbook" ;;
    */REVIEW.md)        echo "Review" ;;
    */README.md)        echo "Overview" ;;
    lode/research/*)    echo "Research" ;;
    *)                  echo "Document" ;;
  esac
}

# YAML double-quoted scalar: escape backslash first, then the quote.
yaml_escape() { printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'; }

# Does the frontmatter block (between the opening --- and the next ---) already
# carry a non-empty top-level `type`? (exit 0 = yes)
has_type() {
  awk '
    NR==1 { next }                              # skip opening ---
    /^---[[:space:]]*$/ { exit 1 }              # closing --- reached, no type
    /^type:[[:space:]]*[^[:space:]]/ { exit 0 } # non-empty top-level type
  ' "$1"
}

migrated=0
while IFS= read -r md; do
  case "$(basename "$md")" in index.md|log.md) continue ;; esac

  type="$(okf_type "$md")"
  title="$(grep -m1 '^# ' "$md" | sed 's/^# //' || true)"
  title="${title:-$(basename "$md")}"
  qtitle="$(yaml_escape "$title")"
  tmp="$(mktemp)"

  if [ "$(head -1 "$md")" = "---" ]; then
    has_type "$md" && { rm -f "$tmp"; continue; }   # already conformant
    # Insert OKF keys right after the opening --- (top-level, before jupyter:).
    { printf -- '---\ntype: %s\ntitle: "%s"\n' "$type" "$qtitle"
      tail -n +2 "$md"
    } > "$tmp"
  else
    # No frontmatter: prepend a fresh block.
    { printf -- '---\ntype: %s\ntitle: "%s"\n---\n\n' "$type" "$qtitle"
      cat "$md"
    } > "$tmp"
  fi
  mv "$tmp" "$md"
  migrated=$((migrated + 1))
  echo "  + $md ($type)"
done < <(git ls-files 'lode/**/*.md' 'lode/*.md' | sort)

echo "✓ OKF frontmatter: ${migrated} file(s) migrated/updated"
