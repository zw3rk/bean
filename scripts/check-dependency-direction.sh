#!/usr/bin/env bash
# ADR-0008 / ADR-0009 / ADR-0040 — verify declared direct Gradle project edges.
#
# Project discovery comes from settings.gradle.kts. Classification, numeric layers, and temporary
# exceptional edges come only from config/architecture/module-layers.tsv. Direct production and
# declared test/integration project edges come from each discovered project's build.gradle.kts.
set -euo pipefail

ROOT=${1:-"$(cd "$(dirname "$0")/.." && pwd)"}
cd "$ROOT"

SETTINGS=settings.gradle.kts
TABLE=config/architecture/module-layers.tsv

die() {
  echo "✗ $*" >&2
  exit 1
}

[[ -f "$SETTINGS" ]] || die "missing authoritative settings file: $SETTINGS"
[[ -f "$TABLE" ]] || die "missing D-10 classification table: $TABLE"

TMP=$(mktemp -d "${TMPDIR:-/tmp}/bean-dependency-direction.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

PROJECTS_RAW="$TMP/projects.raw"
PROJECTS="$TMP/projects"
TABLE_PROJECTS="$TMP/table-projects"
MAIN_EDGES="$TMP/main-edges"
TEST_EDGES="$TMP/test-edges"
EXCEPTION_ROWS="$TMP/exception-rows"
USED_EXCEPTIONS="$TMP/used-exceptions"
ERRORS="$TMP/errors"
: >"$MAIN_EDGES"
: >"$TEST_EDGES"
: >"$EXCEPTION_ROWS"
: >"$USED_EXCEPTIONS"
: >"$ERRORS"

# Read every string literal in every include(...) call. Comments are removed first so explanatory
# text cannot accidentally become a project. This deliberately derives the set from settings rather
# than maintaining a second shell list.
perl -0777 -ne '
  s{/\*.*?\*/}{}sg;
  s{//[^\n]*}{}g;
  while (/\binclude\s*\((.*?)\)/sg) {
    my $body = $1;
    while ($body =~ /"([^"]+)"/g) {
      my $project = $1;
      $project =~ s/^://;
      print "$project\n";
    }
  }
' "$SETTINGS" >"$PROJECTS_RAW"

[[ -s "$PROJECTS_RAW" ]] || die "no projects discovered from $SETTINGS"
duplicate_setting=$(sort "$PROJECTS_RAW" | uniq -d | head -n 1)
[[ -z "$duplicate_setting" ]] || die "duplicate settings project: $duplicate_setting"
sort "$PROJECTS_RAW" >"$PROJECTS"

expected_header=$'project\tlayer\ttarget_owner\trole\tdisposition\texceptional_outgoing_edges\texception_owner\tremoval_package\tremoval_predicate'
IFS= read -r actual_header <"$TABLE" || die "empty D-10 classification table: $TABLE"
[[ "$actual_header" == "$expected_header" ]] \
  || die "malformed D-10 header in $TABLE"

bad_field_line=$(awk -F '\t' 'NR > 1 && NF != 9 { print NR ":" NF; exit }' "$TABLE")
if [[ -n "$bad_field_line" ]]; then
  die "$TABLE:${bad_field_line%%:*}: expected 9 TSV fields, found ${bad_field_line#*:}"
fi
empty_field_line=$(awk -F '\t' '
  NR > 1 {
    for (field = 1; field <= 9; field++) {
      if ($field == "") {
        print NR ":" field
        exit
      }
    }
  }
' "$TABLE")
if [[ -n "$empty_field_line" ]]; then
  die "$TABLE:${empty_field_line%%:*}: empty TSV field ${empty_field_line#*:}"
fi

declare -A LAYER=()
declare -A OWNER=()
declare -A ROLE=()
declare -A DISPOSITION=()
declare -A EXCEPTION_OWNER=()
declare -A REMOVAL_PACKAGE=()
declare -A REMOVAL_PREDICATE=()
declare -A SETTINGS_PROJECT=()
declare -A EXCEPTION=()

is_test_or_integration_configuration() {
  local configuration=$1
  [[ "$configuration" =~ (^|[-_.])(test|integration)([-_.]|$) \
    || "$configuration" =~ ^(test|integration)($|[A-Z]) \
    || "$configuration" =~ (Test|Integration)($|[A-Z]) ]]
}

check_test_fixture_edge_policy() {
  local depender=$1
  local configuration=$2
  local dependency=$3
  if [[ "$dependency" == "testkit" ]]; then
    if [[ "${OWNER[$dependency]}" != "zw3rk" \
      || "${ROLE[$dependency]}" != "test-fixture-library" ]]; then
      printf 'private testkit classification differs from zw3rk test-fixture-library\n' >>"$ERRORS"
    elif [[ "${OWNER[$depender]}" != "zw3rk" ]]; then
      printf 'non-zw3rk project depends on private zw3rk testkit: %s (%s) -> %s (%s)\n' \
        "$depender" "${OWNER[$depender]}" "$dependency" "$configuration" >>"$ERRORS"
    elif ! is_test_or_integration_configuration "$configuration"; then
      printf 'zw3rk private testkit dependency must use test/integration scope: %s -> %s (%s)\n' \
        "$depender" "$dependency" "$configuration" >>"$ERRORS"
    fi
    return
  fi
  if [[ "${OWNER[$depender]}" != "zw3rk" && "${OWNER[$dependency]}" == "zw3rk" \
    && "${ROLE[$dependency]}" == "test-fixture-library" ]]; then
    printf 'cross-owner retained test-fixture dependency: %s (%s) -> %s (%s) (%s)\n' \
      "$depender" "${OWNER[$depender]}" "$dependency" "${OWNER[$dependency]}" \
      "$configuration" >>"$ERRORS"
  fi
}

while IFS= read -r project; do
  [[ -n "$project" ]] || continue
  [[ "$project" =~ ^[a-z0-9][a-z0-9-]*$ ]] \
    || die "invalid settings project name: '$project'"
  SETTINGS_PROJECT["$project"]=1
done <"$PROJECTS"

while IFS=$'\t' read -r project layer owner role disposition exceptional \
  exception_owner removal_package removal_predicate; do
  [[ -n "$project" ]] || die "empty project in D-10 classification table"
  [[ "$project" =~ ^[a-z0-9][a-z0-9-]*$ ]] \
    || die "invalid classified project name: '$project'"
  [[ -z "${LAYER[$project]+x}" ]] \
    || die "duplicate classification for project '$project'"
  [[ "$layer" =~ ^[0-9]+$ ]] \
    || die "invalid layer '$layer' for project '$project'"
  [[ "$owner" =~ ^(zw3rk|bitgongjakso|kalxas)$ ]] \
    || die "invalid target_owner '$owner' for project '$project'"
  [[ "$role" =~ ^[a-z0-9][a-z0-9-]*$ ]] \
    || die "invalid role '$role' for project '$project'"
  [[ "$disposition" =~ ^[a-z0-9][a-z0-9-]*$ ]] \
    || die "invalid disposition '$disposition' for project '$project'"

  LAYER["$project"]=$layer
  OWNER["$project"]=$owner
  ROLE["$project"]=$role
  DISPOSITION["$project"]=$disposition
  EXCEPTION_OWNER["$project"]=$exception_owner
  REMOVAL_PACKAGE["$project"]=$removal_package
  REMOVAL_PREDICATE["$project"]=$removal_predicate
  printf '%s\n' "$project" >>"$TABLE_PROJECTS"

  if [[ "$exceptional" == "-" ]]; then
    if [[ "$exception_owner" != "-" || "$removal_package" != "-" \
      || "$removal_predicate" != "-" ]]; then
      die "exception metadata without exceptional edges for project '$project'"
    fi
    continue
  fi

  if [[ "$exception_owner" == "-" || "$removal_package" == "-" \
    || "$removal_predicate" == "-" ]]; then
    die "exception metadata incomplete for project '$project'"
  fi
  [[ "$exception_owner" =~ ^(zw3rk|bitgongjakso|kalxas)$ ]] \
    || die "invalid exception_owner '$exception_owner' for project '$project'"
  [[ "$removal_package" =~ ^[A-Z][A-Z0-9-]*(,[A-Z][A-Z0-9-]*)*$ ]] \
    || die "invalid removal_package '$removal_package' for project '$project'"

  IFS=',' read -r -a targets <<<"$exceptional"
  for target in "${targets[@]}"; do
    [[ "$target" =~ ^[a-z0-9][a-z0-9-]*$ ]] \
      || die "invalid exceptional target '$target' for project '$project'"
    key="$project|$target"
    [[ -z "${EXCEPTION[$key]+x}" ]] \
      || die "duplicate exceptional edge: $project -> $target"
    EXCEPTION["$key"]=1
    printf '%s\t%s\n' "$project" "$target" >>"$EXCEPTION_ROWS"
  done
done < <(tail -n +2 "$TABLE")

sort -o "$TABLE_PROJECTS" "$TABLE_PROJECTS"

while IFS= read -r project; do
  if [[ -z "${LAYER[$project]+x}" ]]; then
    printf 'unclassified settings project: %s\n' "$project" >>"$ERRORS"
  fi
done <"$PROJECTS"
while IFS= read -r project; do
  if [[ -z "${SETTINGS_PROJECT[$project]+x}" ]]; then
    printf 'classification for non-settings project: %s\n' "$project" >>"$ERRORS"
  fi
done <"$TABLE_PROJECTS"

for retired_project in from-genesis-indexer ledger-api; do
  if [[ -n "${SETTINGS_PROJECT[$retired_project]+x}" ]]; then
    printf 'retired project returned to settings: %s\n' "$retired_project" >>"$ERRORS"
  fi
  if [[ -n "${LAYER[$retired_project]+x}" ]]; then
    printf 'retired project returned to D-10: %s\n' "$retired_project" >>"$ERRORS"
  fi
  if [[ -d "$retired_project" \
    && -n "$(find "$retired_project" -type f -print -quit)" ]]; then
    printf 'retired source path returned: %s\n' "$retired_project" >>"$ERRORS"
  fi
done

while IFS= read -r -d '' production_source; do
  if grep -Eq \
    '\b(class|enum)[[:space:]]+(FromGenesisLiveMain|BootstrapMode)\b' \
    "$production_source"; then
    printf 'retired entrypoint/type returned in production source: %s\n' \
      "${production_source#./}" >>"$ERRORS"
  fi
done < <(find . -type f -path '*/src/main/java/*' -name '*.java' -print0)

MANIFEST=config/architecture/kalxas-extraction.paths
if [[ -f "$MANIFEST" ]]; then
  while IFS=$'\t' read -r record disposition match source _; do
    if [[ "$record" == "classify" && "$disposition" == "conditional" \
      && "$match" == "tree" && "$source" =~ ^(from-genesis-indexer|ledger-api)$ ]]; then
      printf 'retired manifest conditional returned: %s\n' "$source" >>"$ERRORS"
    fi
  done <"$MANIFEST"
fi

if [[ -s "$ERRORS" ]]; then
  sort -u "$ERRORS" | sed 's/^/✗ /' >&2
  exit 1
fi

# Extract configuration/project pairs from balanced Kotlin dependencies blocks and top-level
# dependencies.add(...) calls. Quoted custom configurations and typed/untyped one-level Project
# aliases for literal project(...) calls are accepted. Every direct or expanded-alias dependency
# project occurrence must emit exactly one edge; dynamic syntax and an occurrence/edge mismatch fail
# rather than becoming a silent graph hole. Gradle resolution remains separate closure evidence for
# dependencies injected by plugins or other dynamic build logic.
while IFS= read -r project; do
  build_file="$project/build.gradle.kts"
  [[ -f "$build_file" ]] || {
    if [[ -f "$project/build.gradle" ]]; then
      printf 'unsupported Groovy build file for settings project: %s/build.gradle\n' \
        "$project" >>"$ERRORS"
    else
      printf 'missing build file for settings project: %s\n' "$project" >>"$ERRORS"
    fi
    continue
  }

  while IFS=$'\t' read -r configuration dependency parsed_edges; do
    [[ -n "$configuration" && -n "$dependency" ]] || continue
    if [[ "$configuration" == "__ACCOUNT__" ]]; then
      if [[ "$dependency" != "$parsed_edges" ]]; then
        printf 'dependency project occurrence accounting mismatch in %s: %s occurrences, %s parsed edges\n' \
          "$build_file" "$dependency" "$parsed_edges" >>"$ERRORS"
      fi
      continue
    fi
    if [[ "$configuration" == "__UNSUPPORTED__" ]]; then
      printf 'unsupported project dependency declaration in %s\n' "$build_file" >>"$ERRORS"
      continue
    fi
    if [[ -z "${SETTINGS_PROJECT[$dependency]+x}" ]]; then
      printf '%s depends on unknown settings project: %s (%s)\n' \
        "$project" "$dependency" "$configuration" >>"$ERRORS"
      continue
    fi

    case "$configuration" in
      api|implementation|compileOnly|runtimeOnly)
        printf '%s\t%s\t%s\n' "$project" "$configuration" "$dependency" >>"$MAIN_EDGES"
        ;;
      *)
        if is_test_or_integration_configuration "$configuration"; then
          printf '%s\t%s\t%s\n' "$project" "$configuration" "$dependency" >>"$TEST_EDGES"
        else
          printf 'unsupported project dependency configuration: %s -> %s (%s)\n' \
            "$project" "$dependency" "$configuration" >>"$ERRORS"
        fi
        ;;
    esac
  done < <(
    perl -0777 -ne '
      my $text = $_;
      $text =~ s{/\*.*?\*/}{}sg;
      $text =~ s{//[^\n]*}{}g;

      my %project_alias_candidate;
      my %project_alias;
      while (
        $text =~
          /\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s*
           (?::\s*(?:org[.]gradle[.]api[.])?Project\s*)?=\s*
           project\s*\(/sgx
      ) {
        $project_alias_candidate{$1} = 1;
      }
      while (
        $text =~
          /\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s*
           (?::\s*(?:org[.]gradle[.]api[.])?Project\s*)?=\s*
           project\s*\(\s*(?:path\s*=\s*)?
           ":?([a-z0-9][a-z0-9-]*)"\s*\)/sgx
      ) {
        $project_alias{$1} = $2;
      }

      my @dependency_body;
      my @dependency_body_range;
      my $block_error = 0;
      pos($text) = 0;
      while ($text =~ /\bdependencies\s*\{/sg) {
        my $start = pos($text);
        my $depth = 1;
        my $quote = 0;
        my $escaped = 0;
        my $index = $start;
        for (; $index < length($text); ++$index) {
          my $character = substr($text, $index, 1);
          if ($quote) {
            if ($escaped) {
              $escaped = 0;
            } elsif ($character eq "\\") {
              $escaped = 1;
            } elsif (($quote == 1 && $character eq "\"")
              || ($quote == 2 && $character eq chr(39))) {
              $quote = 0;
            }
            next;
          }
          if ($character eq "\"") {
            $quote = 1;
          } elsif ($character eq chr(39)) {
            $quote = 2;
          } elsif ($character eq "{") {
            ++$depth;
          } elsif ($character eq "}") {
            --$depth;
            last if $depth == 0;
          }
        }
        if ($depth != 0) {
          $block_error = 1;
          last;
        }
        push @dependency_body, substr($text, $start, $index - $start);
        push @dependency_body_range, [$start, $index];
        pos($text) = $index + 1;
      }

      pos($text) = 0;
      while ($text =~ /\bdependencies\s*[.]\s*(add)\s*\(/sg) {
        my $start = $-[1];
        my $arguments_start = pos($text);
        my $inside_block = 0;
        for my $range (@dependency_body_range) {
          if ($start >= $range->[0] && $start < $range->[1]) {
            $inside_block = 1;
            last;
          }
        }

        my $depth = 1;
        my $quote = 0;
        my $escaped = 0;
        my $index = $arguments_start;
        for (; $index < length($text); ++$index) {
          my $character = substr($text, $index, 1);
          if ($quote) {
            if ($escaped) {
              $escaped = 0;
            } elsif ($character eq "\\") {
              $escaped = 1;
            } elsif (($quote == 1 && $character eq "\"")
              || ($quote == 2 && $character eq chr(39))) {
              $quote = 0;
            }
            next;
          }
          if ($character eq "\"") {
            $quote = 1;
          } elsif ($character eq chr(39)) {
            $quote = 2;
          } elsif ($character eq "(") {
            ++$depth;
          } elsif ($character eq ")") {
            --$depth;
            last if $depth == 0;
          }
        }
        if ($depth != 0) {
          $block_error = 1;
          last;
        }
        push @dependency_body, substr($text, $start, $index - $start + 1)
          unless $inside_block;
        pos($text) = $index + 1;
      }

      my $occurrences = 0;
      my $edges = 0;
      for my $body (@dependency_body) {
        my %alias_definition_position;
        my %alias_definition_name_position;
        while (
          $body =~
            /\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s*
             (?::\s*(?:org[.]gradle[.]api[.])?Project\s*)?=\s*
             (project\s*\()/sgx
        ) {
          $alias_definition_name_position{$-[1]} = 1;
          $alias_definition_position{$-[2]} = 1;
        }

        my @direct_project_position;
        while ($body =~ /\bproject\s*\(/sg) {
          push @direct_project_position, $-[0]
            unless $alias_definition_position{$-[0]};
        }
        $occurrences += scalar(@direct_project_position);

        my %parsed_direct_position;
        while (
          $body =~
            /(?:
               \badd\s*\(\s*"([A-Za-z][A-Za-z0-9_.-]*)"\s*,\s*
              |
               (?:(?:"([A-Za-z][A-Za-z0-9_.-]*)")
                 |([A-Za-z][A-Za-z0-9]*))\s*\(\s*
             )
             (project\s*\(\s*(?:path\s*=\s*)?
               ":?([a-z0-9][a-z0-9-]*)"\s*\))
             \s*\)/sgx
        ) {
          my $configuration =
            defined($1) ? $1 : defined($2) ? $2 : $3;
          my $dependency = $5;
          $parsed_direct_position{$-[4]} = 1;
          ++$edges;
          print "$configuration\t$dependency\n";
        }

        while (
          $body =~
            /(?:
               \badd\s*\(\s*"([A-Za-z][A-Za-z0-9_.-]*)"\s*,\s*
              |
               (?:(?:"([A-Za-z][A-Za-z0-9_.-]*)")
                 |([A-Za-z][A-Za-z0-9]*))\s*\(\s*
             )
             ([A-Za-z_][A-Za-z0-9_]*)\s*\)/sgx
        ) {
          my $alias = $4;
          next unless exists $project_alias_candidate{$alias};
          my $configuration =
            defined($1) ? $1 : defined($2) ? $2 : $3;
          if (exists $project_alias{$alias}) {
            ++$edges;
            print "$configuration\t$project_alias{$alias}\n";
          } else {
            print "__UNSUPPORTED__\tproject-alias\n";
          }
        }

        for my $alias (keys %project_alias_candidate) {
          pos($body) = 0;
          while ($body =~ /\b\Q$alias\E\b/sg) {
            ++$occurrences unless $alias_definition_name_position{$-[0]};
          }
        }

        for my $position (@direct_project_position) {
          print "__UNSUPPORTED__\tproject-wrapper\n"
            unless $parsed_direct_position{$position};
        }
      }
      print "__UNSUPPORTED__\tdependencies-block\n" if $block_error;
      print "__ACCOUNT__\t$occurrences\t$edges\n";
    ' "$build_file"
  )
done <"$PROJECTS"

sort -o "$MAIN_EDGES" "$MAIN_EDGES"
sort -o "$TEST_EDGES" "$TEST_EDGES"
sort -o "$EXCEPTION_ROWS" "$EXCEPTION_ROWS"

while IFS=$'\t' read -r depender configuration dependency; do
  [[ -n "$depender" ]] || continue
  key="$depender|$dependency"
  check_test_fixture_edge_policy "$depender" "$configuration" "$dependency"

  if [[ "$depender" == "sentry-domain" ]]; then
    printf 'sentry-domain must not declare project dependencies: %s (%s)\n' \
      "$dependency" "$configuration" >>"$ERRORS"
  fi

  if [[ "$depender" == "node-observability-api" ]]; then
    printf 'node-observability-api must not declare project dependencies: %s (%s)\n' \
      "$dependency" "$configuration" >>"$ERRORS"
  fi

  if [[ "$depender" == "node-ops-perf" && "$dependency" == "node-app" ]]; then
    printf 'forbidden LEAN-05 project dependency: node-ops-perf -> node-app (%s)\n' \
      "$configuration" >>"$ERRORS"
  fi

  if [[ "$depender" == "sentry-validator" \
    && "$dependency" =~ ^sentry-(enricher|forktracker)$ ]]; then
    printf 'forbidden PKG-15 application dependency: %s -> %s\n' \
      "$depender" "$dependency" >>"$ERRORS"
  fi

  if [[ "$depender" == "ledger-conway" && "$dependency" == "crypto-ffi-sodium" ]]; then
    printf 'ledger-conway depends on crypto-ffi-sodium — the ledger must stay native-free (ADR-0009)\n' \
      >>"$ERRORS"
  fi

  if [[ "$depender" == "ledger-conway" && "$dependency" == "network-protocols" ]]; then
    printf 'forbidden PKG-14 production dependency: ledger-conway -> network-protocols\n' \
      >>"$ERRORS"
  fi

  if [[ -n "${EXCEPTION[$key]+x}" ]]; then
    printf '%s\t%s\n' "$depender" "$dependency" >>"$USED_EXCEPTIONS"
  elif (( LAYER["$dependency"] >= LAYER["$depender"] )); then
    printf 'upward/same-layer dependency: %s (layer %s) -> %s (layer %s)\n' \
      "$depender" "${LAYER[$depender]}" "$dependency" "${LAYER[$dependency]}" >>"$ERRORS"
  fi
done <"$MAIN_EDGES"

while IFS=$'\t' read -r depender configuration dependency; do
  [[ -n "$depender" ]] || continue
  check_test_fixture_edge_policy "$depender" "$configuration" "$dependency"
  if [[ "$depender" == "sentry-domain" ]]; then
    printf 'sentry-domain must not declare project dependencies: %s (%s)\n' \
      "$dependency" "$configuration" >>"$ERRORS"
  fi
  if [[ "$depender" == "node-observability-api" ]]; then
    printf 'node-observability-api must not declare project dependencies: %s (%s)\n' \
      "$dependency" "$configuration" >>"$ERRORS"
  fi
  if [[ "$depender" == "node-ops-perf" && "$dependency" == "node-app" ]]; then
    printf 'forbidden LEAN-05 project dependency: node-ops-perf -> node-app (%s)\n' \
      "$configuration" >>"$ERRORS"
  fi
done <"$TEST_EDGES"

validator_sources=sentry-validator/src/main/java
if [[ -d "$validator_sources" ]]; then
  while IFS= read -r application_import; do
    [[ -n "$application_import" ]] || continue
    printf 'forbidden PKG-15 application import in sentry-validator: %s\n' \
      "$application_import" >>"$ERRORS"
  done < <(
    grep -R -nH -E \
      '^import com[.]zw3rk[.]bean[.]sentry[.](enricher|forktracker)[.]' \
      "$validator_sources" || true
  )
fi

if [[ -n "${SETTINGS_PROJECT[sentry-domain]+x}" ]]; then
  expected_domain_sources="$TMP/expected-domain-sources"
  actual_domain_sources="$TMP/actual-domain-sources"
  cat >"$expected_domain_sources" <<'EOF'
sentry-domain/src/main/java/com/zw3rk/bean/sentry/body/BodyFetcher.java
sentry-domain/src/main/java/com/zw3rk/bean/sentry/body/HttpBodyFetcher.java
sentry-domain/src/main/java/com/zw3rk/bean/sentry/fork/BlockDag.java
sentry-domain/src/main/java/com/zw3rk/bean/sentry/fork/ForkEvent.java
EOF
  if [[ -d sentry-domain/src/main/java ]]; then
    find sentry-domain/src/main/java -type f -name '*.java' | sort >"$actual_domain_sources"
  else
    : >"$actual_domain_sources"
  fi
  if ! cmp -s "$expected_domain_sources" "$actual_domain_sources"; then
    printf 'sentry-domain must contain exactly the four PKG-15 production Java sources\n' \
      >>"$ERRORS"
  fi

  while IFS= read -r non_jdk_import; do
    [[ -n "$non_jdk_import" ]] || continue
    printf 'non-JDK import in sentry-domain: %s\n' "$non_jdk_import" >>"$ERRORS"
  done < <(
    grep -R -nH -E '^import ' sentry-domain/src/main/java 2>/dev/null \
      | grep -v -E ':import (static )?java[.]' || true
  )
fi

if [[ -n "${SETTINGS_PROJECT[node-observability-api]+x}" ]]; then
  expected_observability_sources="$TMP/expected-observability-sources"
  actual_observability_sources="$TMP/actual-observability-sources"
  cat >"$expected_observability_sources" <<'EOF'
node-observability-api/src/main/java/com/zw3rk/bean/observability/Cdf.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/jfr/BeanEventNames.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkContextV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkProviderV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventSinkV1.java
node-observability-api/src/main/java/com/zw3rk/bean/observability/tip/TipEventV1.java
EOF
  if [[ -d node-observability-api/src/main/java ]]; then
    find node-observability-api/src/main/java -type f -name '*.java' \
      | sort >"$actual_observability_sources"
  else
    : >"$actual_observability_sources"
  fi
  if ! cmp -s "$expected_observability_sources" "$actual_observability_sources"; then
    printf 'node-observability-api source set differs from the versioned LEAN-05 API\n' \
      >>"$ERRORS"
  fi

  while IFS= read -r non_jdk_import; do
    [[ -n "$non_jdk_import" ]] || continue
    printf 'non-JDK import in node-observability-api: %s\n' "$non_jdk_import" >>"$ERRORS"
  done < <(
    grep -R -nH -E '^import ' node-observability-api/src/main/java 2>/dev/null \
      | grep -v -E ':import (static )?java[.]' || true
  )
fi

sort -u -o "$USED_EXCEPTIONS" "$USED_EXCEPTIONS"
while IFS=$'\t' read -r depender dependency; do
  [[ -n "$depender" ]] || continue
  exception_key=$(printf '%s\t%s' "$depender" "$dependency")
  if ! grep -Fqx "$exception_key" "$USED_EXCEPTIONS"; then
    printf 'unused exceptional edge: %s -> %s\n' "$depender" "$dependency" >>"$ERRORS"
  fi
done <"$EXCEPTION_ROWS"

if [[ -s "$ERRORS" ]]; then
  sort -u "$ERRORS" | sed 's/^/✗ /' >&2
  echo "✗ dependency-direction check FAILED (ADR-0008/0009/0040)" >&2
  exit 1
fi

while IFS= read -r project; do
  printf 'PROJECT\t%s\tlayer=%s\towner=%s\trole=%s\tdisposition=%s\n' \
    "$project" "${LAYER[$project]}" "${OWNER[$project]}" \
    "${ROLE[$project]}" "${DISPOSITION[$project]}"
done <"$PROJECTS"

while IFS=$'\t' read -r depender configuration dependency; do
  [[ -n "$depender" ]] || continue
  printf 'MAIN\t%s\t%s\t%s\n' "$depender" "$configuration" "$dependency"
done <"$MAIN_EDGES"

while IFS=$'\t' read -r depender configuration dependency; do
  [[ -n "$depender" ]] || continue
  printf 'TEST\t%s\t%s\t%s\n' "$depender" "$configuration" "$dependency"
done <"$TEST_EDGES"

while IFS=$'\t' read -r depender dependency; do
  [[ -n "$depender" ]] || continue
  printf 'EXCEPTION\t%s\t%s\towner=%s\tremoval=%s\tpredicate=%s\n' \
    "$depender" "$dependency" "${EXCEPTION_OWNER[$depender]}" \
    "${REMOVAL_PACKAGE[$depender]}" "${REMOVAL_PREDICATE[$depender]}"
done <"$EXCEPTION_ROWS"

project_count=$(wc -l <"$PROJECTS" | tr -d ' ')
main_edge_count=$(wc -l <"$MAIN_EDGES" | tr -d ' ')
test_edge_count=$(wc -l <"$TEST_EDGES" | tr -d ' ')
exception_count=$(wc -l <"$EXCEPTION_ROWS" | tr -d ' ')

printf '✓ dependency direction: %s projects; %s direct main edges; %s declared test/integration edges; %s live declared exceptions; all main edges flow strictly downward or carry D-10 metadata; ledger-conway is native-free and production-network-free\n' \
  "$project_count" "$main_edge_count" "$test_edge_count" "$exception_count"
