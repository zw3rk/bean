#!/usr/bin/env bash
set -euo pipefail

cut_fixture_commit() {
  local repository=$1
  local message=$2
  git -C "$repository" add -A
  GIT_AUTHOR_DATE=2026-01-01T00:00:00Z \
    GIT_COMMITTER_DATE=2026-01-01T00:00:00Z \
    git -C "$repository" -c commit.gpgsign=false commit -qm "$message"
}

cut_fixture_write_manifests() {
  local repository=$1
  local conditional=${2:-0}
  local architecture="$repository/config/architecture"
  mkdir -p "$architecture"

  {
    printf '%s\n' \
      $'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline'
    printf '%s\n' \
      $'classify\tkalxas-moved\ttree\towned\tkalxas-product\tkalxas\t-\t-\t-' \
      $'classify\tbitgongjakso-moved\ttree\tbitgong\t-\tbitgongjakso\t-\t-\t-' \
      $'classify\tzw3rk-retained\ttree\tzw3rk\t-\tzw3rk\t-\t-\t-' \
      $'classify\tgenerated/shared-contract\ttree\tconfig/architecture\t-\tsplit-coordinator\t-\t-\t-' \
      $'classify\tgenerated/shared-contract\ttree\tscripts\t-\tsplit-coordinator\t-\t-\t-'
    if [[ "$conditional" == 1 ]]; then
      printf '%s\n' \
        $'classify\tconditional\tliteral\tunresolved.txt\t-\tsplit-coordinator\tLEAN-99\tfixture-resolved\tbefore-cut'
    else
      printf '%s\n' \
        $'classify\texcluded\tliteral\tunresolved.txt\t-\tsplit-coordinator\t-\t-\t-'
    fi
  } >"$architecture/kalxas-extraction.paths"

  {
    printf '%s\n' \
      $'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline' \
      $'classify\tbitgongjakso-moved\ttree\tbitgong\tbitgong-product\tbitgongjakso\t-\t-\t-'
  } >"$architecture/bitgongjakso-extraction.paths"

  {
    printf '%s\n' \
      $'record\tdisposition\tmatch\tsource\tdestination\tauthority\tresolver\tpredicate\tdeadline' \
      $'classify\tzw3rk-retained\ttree\tzw3rk\tzw3rk-product\tzw3rk\t-\t-\t-'
  } >"$architecture/zw3rk-bean-retained.paths"
}

cut_fixture_new_repository() {
  local destination=$1
  mkdir -p \
    "$destination/old" \
    "$destination/scripts" \
    "$destination/config/architecture/kalxas-root-template" \
    "$destination/config/architecture/bitgongjakso-root-template" \
    "$destination/config/architecture/zw3rk-root-template"
  local owner
  for owner in kalxas bitgongjakso zw3rk; do
    mkdir -p \
      "$destination/config/architecture/${owner}-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build" \
      "$destination/config/architecture/${owner}-root-template/presentation_expose/raw"
    printf 'package com.zw3rk.bean.build\n' \
      >"$destination/config/architecture/${owner}-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt"
    printf 'literal overlay path\n' \
      >"$destination/config/architecture/${owner}-root-template/literal%[overlay].txt"
    printf '%s\n' '**/build/' \
      >"$destination/config/architecture/${owner}-root-template/.gitignore"
    printf 'committed presentation source\n' \
      >"$destination/config/architecture/${owner}-root-template/presentation_expose/raw/summary.txt"
    printf '%s\n' \
      'fixture-identifiers.properties:generic-api-key:1' \
      >"$destination/config/architecture/${owner}-root-template/.gitleaksignore"
    printf '%s\n' \
      $'fingerprint\tsha256' \
      $'fixture-identifiers.properties:generic-api-key:1\t01b427e57c78224871d910739929f92ccc2ad86e99eaf8ac590fb904564d2add' \
      >"$destination/config/architecture/${owner}-root-template/.gitleaksignore.sha256"
    printf '%s\n' $'fingerprint\tblob\tsha256' \
      >"$destination/config/architecture/${owner}-root-template/.gitleaks-history.sha256"
    printf '%s\n' \
      'payment_credential=0123456789abcdef0123456789abcdef0123456789abcdef01234567' \
      >"$destination/config/architecture/${owner}-root-template/fixture-identifiers.properties"
  done

  git -C "$destination" init -q
  git -C "$destination" config user.name "Cut materializer fixture"
  git -C "$destination" config user.email "cut-materializer@example.invalid"

  printf 'first revision\n' >"$destination/old/name.txt"
  printf 'unresolved fixture\n' >"$destination/unresolved.txt"
  cat >"$destination/scripts/check-three-owner-extraction-manifests.sh" <<'CHECKER'
#!/usr/bin/env bash
set -euo pipefail
repository=${*: -1}
if awk -F '	' '$2 == "conditional" { found = 1 } END { exit !found }' \
  "$repository/config/architecture/kalxas-extraction.paths"; then
  printf 'fixture checker rejects unresolved conditional paths\n' >&2
  exit 1
fi
printf 'PASS fixture committed manifest checker\n'
CHECKER
  chmod +x "$destination/scripts/check-three-owner-extraction-manifests.sh"
  cut_fixture_write_manifests "$destination"
  git -C "$destination" add -f -- \
    config/architecture/kalxas-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
    config/architecture/bitgongjakso-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
    config/architecture/zw3rk-root-template/buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
  cut_fixture_commit "$destination" "fixture: add historical source"
  git -C "$destination" -c tag.gpgsign=false tag -a -m "fixture old tag" fixture-old

  mkdir -p "$destination/owned/bin" "$destination/bitgong" "$destination/zw3rk"
  git -C "$destination" mv old/name.txt owned/current.txt
  rmdir "$destination/old"
  printf '#!/usr/bin/env bash\nprintf fixture\\n\n' >"$destination/owned/bin/run.sh"
  chmod +x "$destination/owned/bin/run.sh"
  ln -s current.txt "$destination/owned/current-link"
  printf 'bitgong source\n' >"$destination/bitgong/app.txt"
  printf 'zw3rk source\n' >"$destination/zw3rk/node.txt"
  printf 'kalxas root\n' \
    >"$destination/config/architecture/kalxas-root-template/README.md"
  printf 'bitgong root\n' \
    >"$destination/config/architecture/bitgongjakso-root-template/README.md"
  printf 'zw3rk root\n' \
    >"$destination/config/architecture/zw3rk-root-template/README.md"
  cut_fixture_commit "$destination" "fixture: rename source and add owner trees"
  git -C "$destination" -c tag.gpgsign=false tag -a -m "fixture current tag" fixture-current
}

cut_fixture_make_conditional_commit() {
  local repository=$1
  cut_fixture_write_manifests "$repository" 1
  cut_fixture_commit "$repository" "fixture: add unresolved conditional"
}
