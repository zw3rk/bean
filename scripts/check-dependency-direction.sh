#!/usr/bin/env bash
# ADR-0008 / ADR-0009 / ADR-0040 — verify declared direct Gradle project edges.
#
# Project discovery comes from settings.gradle.kts. Classification, numeric layers, and temporary
# exceptional edges come only from config/architecture/module-layers.tsv. Direct production and
# declared test/integration project edges come from each discovered project's build.gradle.kts.
set -euo pipefail

EMIT_DECLARATION_KIND=0
ROOT=
while (($#)); do
  case "$1" in
    --emit-declaration-kind)
      EMIT_DECLARATION_KIND=1
      ;;
    -*)
      printf '✗ unknown option: %s\n' "$1" >&2
      exit 1
      ;;
    *)
      [[ -z "$ROOT" ]] || {
        printf '✗ only one repository argument is allowed\n' >&2
        exit 1
      }
      ROOT=$1
      ;;
  esac
  shift
done
ROOT=${ROOT:-"$(cd "$(dirname "$0")/.." && pwd)"}
cd "$ROOT"

SETTINGS=settings.gradle.kts
TABLE=config/architecture/module-layers.tsv

die() {
  echo "✗ $*" >&2
  exit 1
}

[[ -f "$SETTINGS" ]] || die "missing authoritative settings file: $SETTINGS"
[[ -f "$TABLE" ]] || die "missing D-10 classification table: $TABLE"

# Generated type-safe project accessors introduce a second project-dependency grammar. Canonicalize
# backticked identifiers, then reject every code-visible enableFeaturePreview(...) call; feature-call
# and accessor-shaped text in comments or strings is not executable.
typesafe_project_accessor_feature=$(
  perl -0777 -ne '
    my $source = $_;
    my @kind;
    my @value;
    my $length = length($source);
    my $cursor = 0;
    while ($cursor < $length) {
      my $character = substr($source, $cursor, 1);
      if ($character =~ /\s/) {
        ++$cursor;
        next;
      }
      if (substr($source, $cursor, 2) eq "//") {
        $cursor += 2;
        ++$cursor while $cursor < $length
          && substr($source, $cursor, 1) ne "\n";
        next;
      }
      if (substr($source, $cursor, 2) eq "/*") {
        my $depth = 1;
        $cursor += 2;
        while ($cursor < $length && $depth > 0) {
          if (substr($source, $cursor, 2) eq "/*") {
            ++$depth;
            $cursor += 2;
          } elsif (substr($source, $cursor, 2) eq "*/") {
            --$depth;
            $cursor += 2;
          } else {
            ++$cursor;
          }
        }
        next;
      }
      if (substr($source, $cursor, 3) eq "\"\"\"") {
        my $text = "";
        $cursor += 3;
        while ($cursor < $length
          && substr($source, $cursor, 3) ne "\"\"\"") {
          $text .= substr($source, $cursor, 1);
          ++$cursor;
        }
        $cursor += 3 if $cursor < $length;
        push @kind, "STRING";
        push @value, $text;
        next;
      }
      if ($character eq "\"") {
        my $text = "";
        ++$cursor;
        while ($cursor < $length) {
          my $part = substr($source, $cursor, 1);
          if ($part eq "\\") {
            last if $cursor + 1 >= $length;
            $text .= substr($source, $cursor + 1, 1);
            $cursor += 2;
          } elsif ($part eq "\"") {
            ++$cursor;
            last;
          } else {
            $text .= $part;
            ++$cursor;
          }
        }
        push @kind, "STRING";
        push @value, $text;
        next;
      }
      if ($character eq chr(39)) {
        ++$cursor;
        while ($cursor < $length) {
          my $part = substr($source, $cursor, 1);
          if ($part eq "\\") {
            $cursor += 2;
          } elsif ($part eq chr(39)) {
            ++$cursor;
            last;
          } else {
            ++$cursor;
          }
        }
        push @kind, "CHAR";
        push @value, "";
        next;
      }
      if ($character eq "`") {
        my $text = "";
        ++$cursor;
        while ($cursor < $length
          && substr($source, $cursor, 1) ne "`") {
          $text .= substr($source, $cursor, 1);
          ++$cursor;
        }
        ++$cursor if $cursor < $length;
        push @kind, "IDENT";
        push @value, $text;
        next;
      }
      if ($character =~ /[A-Za-z_]/) {
        my $start = $cursor;
        ++$cursor while $cursor < $length
          && substr($source, $cursor, 1) =~ /[A-Za-z0-9_]/;
        push @kind, "IDENT";
        push @value, substr($source, $start, $cursor - $start);
        next;
      }
      push @kind, "SYMBOL";
      push @value, $character;
      ++$cursor;
    }
    for (my $index = 0; $index + 1 <= $#kind; ++$index) {
      if (
        $kind[$index] eq "IDENT"
        && $value[$index] eq "enableFeaturePreview"
        && $kind[$index + 1] eq "SYMBOL"
        && $value[$index + 1] eq "("
      ) {
        print "enabled\n";
        last;
      }
    }
  ' "$SETTINGS"
)
[[ -z "$typesafe_project_accessor_feature" ]] \
  || die "unsupported Gradle type-safe project accessors feature in $SETTINGS"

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

# Tokenize Kotlin lexical states before extracting configuration/project pairs from each settings
# project build file. Supported dependency invocations are recognized file-wide, independent of
# apply/run/with scope wrappers. Quoted custom configurations and typed/untyped one-level Project
# aliases for literal project(...) calls are accepted. The exact literal
# zw3rkDependency(":artifact") helper is also an edge: it resolves to that project only in the full
# monorepo and to the same immutable artifact in an extracted owner root. Every direct project call,
# helper call, or expanded alias use must be accounted as an edge or as a literal .file(...) task
# reference to a target already carried by a MAIN edge in the same file. Dynamic syntax, malformed
# lexical structure, and accounting mismatches fail rather than becoming silent graph holes. Gradle
# resolution remains separate closure evidence for dependencies injected by plugins or other
# dynamic build logic.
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

  while IFS=$'\t' read -r configuration dependency declaration_kind; do
    [[ -n "$configuration" && -n "$dependency" ]] || continue
    if [[ "$configuration" == "__ACCOUNT__" ]]; then
      if [[ "$dependency" != "$declaration_kind" ]]; then
        printf 'dependency project reference accounting mismatch in %s: %s occurrences, %s accounted references\n' \
          "$build_file" "$dependency" "$declaration_kind" >>"$ERRORS"
      fi
      continue
    fi
    if [[ "$configuration" == "__UNSUPPORTED__" ]]; then
      printf 'unsupported project dependency declaration in %s\n' "$build_file" >>"$ERRORS"
      continue
    fi
    case "$declaration_kind" in
      project|project-alias|zw3rkDependency)
        ;;
      *)
        printf 'unsupported project dependency declaration kind in %s: %s\n' \
          "$build_file" "$declaration_kind" >>"$ERRORS"
        continue
        ;;
    esac
    if [[ -z "${SETTINGS_PROJECT[$dependency]+x}" ]]; then
      printf '%s depends on unknown settings project: %s (%s)\n' \
        "$project" "$dependency" "$configuration" >>"$ERRORS"
      continue
    fi

    case "$configuration" in
      api|implementation|compileOnly|runtimeOnly)
        printf '%s\t%s\t%s\t%s\n' \
          "$project" "$configuration" "$dependency" "$declaration_kind" >>"$MAIN_EDGES"
        ;;
      *)
        if is_test_or_integration_configuration "$configuration"; then
          printf '%s\t%s\t%s\t%s\n' \
            "$project" "$configuration" "$dependency" "$declaration_kind" >>"$TEST_EDGES"
        else
          printf 'unsupported project dependency configuration: %s -> %s (%s)\n' \
            "$project" "$dependency" "$configuration" >>"$ERRORS"
        fi
        ;;
    esac
  done < <(
    perl -0777 -ne '
      my $source = $_;
      my @token;
      my $length = length($source);
      my $cursor = 0;
      my $lexical_error = 0;
      my $emit = sub {
        my ($kind, $value, $start, $end, $dynamic) = @_;
        push @token, {
          kind => $kind,
          value => $value,
          start => $start,
          end => $end,
          dynamic => $dynamic || 0,
        };
      };

      while ($cursor < $length) {
        my $character = substr($source, $cursor, 1);
        if ($character =~ /\s/) {
          ++$cursor;
          next;
        }
        if (substr($source, $cursor, 2) eq "//") {
          $cursor += 2;
          ++$cursor while $cursor < $length
            && substr($source, $cursor, 1) ne "\n";
          next;
        }
        if (substr($source, $cursor, 2) eq "/*") {
          my $depth = 1;
          $cursor += 2;
          while ($cursor < $length && $depth > 0) {
            if (substr($source, $cursor, 2) eq "/*") {
              ++$depth;
              $cursor += 2;
            } elsif (substr($source, $cursor, 2) eq "*/") {
              --$depth;
              $cursor += 2;
            } else {
              ++$cursor;
            }
          }
          $lexical_error = 1 if $depth != 0;
          last if $lexical_error;
          next;
        }
        if (substr($source, $cursor, 3) eq "\"\"\"") {
          my $start = $cursor;
          my $value = "";
          my $dynamic = 0;
          my $closed = 0;
          $cursor += 3;
          while ($cursor < $length) {
            if (substr($source, $cursor, 3) eq "\"\"\"") {
              $cursor += 3;
              $closed = 1;
              last;
            }
            my $part = substr($source, $cursor, 1);
            $dynamic = 1 if $part eq "\$";
            $value .= $part;
            ++$cursor;
          }
          if (!$closed) {
            $lexical_error = 1;
            last;
          }
          $emit->("STRING", $value, $start, $cursor, $dynamic);
          next;
        }
        if ($character eq "\"") {
          my $start = $cursor;
          my $value = "";
          my $dynamic = 0;
          my $closed = 0;
          ++$cursor;
          while ($cursor < $length) {
            my $part = substr($source, $cursor, 1);
            if ($part eq "\\") {
              if ($cursor + 1 >= $length) {
                $lexical_error = 1;
                last;
              }
              $value .= substr($source, $cursor + 1, 1);
              $cursor += 2;
              next;
            }
            if ($part eq "\"") {
              ++$cursor;
              $closed = 1;
              last;
            }
            $dynamic = 1 if $part eq "\$";
            $value .= $part;
            ++$cursor;
          }
          if ($lexical_error || !$closed) {
            $lexical_error = 1;
            last;
          }
          $emit->("STRING", $value, $start, $cursor, $dynamic);
          next;
        }
        if ($character eq chr(39)) {
          my $start = $cursor;
          my $closed = 0;
          ++$cursor;
          while ($cursor < $length) {
            my $part = substr($source, $cursor, 1);
            if ($part eq "\\") {
              if ($cursor + 1 >= $length) {
                $lexical_error = 1;
                last;
              }
              $cursor += 2;
              next;
            }
            if ($part eq chr(39)) {
              ++$cursor;
              $closed = 1;
              last;
            }
            ++$cursor;
          }
          if ($lexical_error || !$closed) {
            $lexical_error = 1;
            last;
          }
          $emit->("CHAR", "", $start, $cursor, 0);
          next;
        }
        if ($character eq "`") {
          my $start = $cursor;
          my $value = "";
          my $closed = 0;
          ++$cursor;
          while ($cursor < $length) {
            my $part = substr($source, $cursor, 1);
            if ($part eq "`") {
              ++$cursor;
              $closed = 1;
              last;
            }
            $value .= $part;
            ++$cursor;
          }
          if (!$closed) {
            $lexical_error = 1;
            last;
          }
          $emit->("IDENT", $value, $start, $cursor, 0);
          next;
        }
        if ($character =~ /[A-Za-z_]/) {
          my $start = $cursor;
          ++$cursor while $cursor < $length
            && substr($source, $cursor, 1) =~ /[A-Za-z0-9_]/;
          $emit->(
            "IDENT",
            substr($source, $start, $cursor - $start),
            $start,
            $cursor,
            0
          );
          next;
        }
        $emit->("SYMBOL", $character, $cursor, $cursor + 1, 0);
        ++$cursor;
      }

      if ($lexical_error) {
        print "__UNSUPPORTED__\tlexical-state\n";
        print "__ACCOUNT__\t0\t0\n";
        next;
      }

      my %matching;
      my @delimiter_stack;
      my %opener_for = (")" => "(", "}" => "{", "]" => "[");
      my %is_opener = ("(" => 1, "{" => 1, "[" => 1);
      my $structure_error = 0;
      for my $index (0 .. $#token) {
        next unless $token[$index]{kind} eq "SYMBOL";
        my $symbol = $token[$index]{value};
        if ($is_opener{$symbol}) {
          push @delimiter_stack, [$symbol, $index];
        } elsif (exists $opener_for{$symbol}) {
          if (!@delimiter_stack
            || $delimiter_stack[-1][0] ne $opener_for{$symbol}) {
            $structure_error = 1;
            last;
          }
          my $open = pop @delimiter_stack;
          $matching{$open->[1]} = $index;
          $matching{$index} = $open->[1];
        }
      }
      $structure_error = 1 if @delimiter_stack;
      if ($structure_error) {
        print "__UNSUPPORTED__\tstructural-state\n";
        print "__ACCOUNT__\t0\t0\n";
        next;
      }

      for my $index (0 .. $#token) {
        if (
          $token[$index]{kind} eq "IDENT"
          && $token[$index]{value} eq "projects"
        ) {
          print "__UNSUPPORTED__\tproject-accessor\n";
          last;
        }
      }
      for my $index (0 .. $#token) {
        if (
          $token[$index]{kind} eq "IDENT"
          && $token[$index]{value} eq "findProject"
        ) {
          print "__UNSUPPORTED__\tdynamic-project-lookup\n";
          last;
        }
      }
      for (my $index = 0; $index + 2 <= $#token; ++$index) {
        if (
          $token[$index]{kind} eq "SYMBOL"
          && $token[$index]{value} eq ":"
          && $token[$index + 1]{kind} eq "SYMBOL"
          && $token[$index + 1]{value} eq ":"
          && $token[$index + 2]{kind} eq "IDENT"
          && $token[$index + 2]{value} eq "project"
        ) {
          print "__UNSUPPORTED__\tproject-callable-reference\n";
          last;
        }
      }

      my $is_ident = sub {
        my ($index, $value) = @_;
        return 0 if $index < 0 || $index > $#token;
        return $token[$index]{kind} eq "IDENT"
          && (!defined($value) || $token[$index]{value} eq $value);
      };
      my $is_symbol = sub {
        my ($index, $value) = @_;
        return 0 if $index < 0 || $index > $#token;
        return $token[$index]{kind} eq "SYMBOL"
          && $token[$index]{value} eq $value;
      };
      my $literal_project_call = sub {
        my ($index) = @_;
        return if !$is_ident->($index, "project")
          || $is_symbol->($index - 1, ".")
          || !$is_symbol->($index + 1, "(");
        my $close = $matching{$index + 1};
        return if !defined($close);
        my $argument = $index + 2;
        if ($is_ident->($argument, "path")
          && $is_symbol->($argument + 1, "=")) {
          $argument += 2;
        }
        return if $argument >= $close
          || $token[$argument]{kind} ne "STRING"
          || $token[$argument]{dynamic}
          || $argument + 1 != $close;
        my $path = $token[$argument]{value};
        return if $path !~ /^:?([a-z0-9][a-z0-9-]*)$/;
        return [$1, $close];
      };
      my $literal_zw3rk_dependency_call = sub {
        my ($index) = @_;
        return if !$is_ident->($index, "zw3rkDependency")
          || $is_symbol->($index - 1, ".")
          || !$is_symbol->($index + 1, "(");
        my $close = $matching{$index + 1};
        return if !defined($close);
        my $argument = $index + 2;
        return if $argument >= $close
          || $token[$argument]{kind} ne "STRING"
          || $token[$argument]{dynamic}
          || $argument + 1 != $close;
        my $path = $token[$argument]{value};
        return if $path !~ /^:([a-z0-9][a-z0-9-]*)$/;
        return [$1, $close];
      };
      my $is_unquoted_dependency_configuration = sub {
        my ($value) = @_;
        return 1 if $value
          =~ /^(?:api|implementation|compileOnly|runtimeOnly)$/;
        return 1 if $value
          =~ /(?:^|[-_.])(?:test|integration)(?:[-_.]|$)/;
        return 1 if $value =~ /^(?:test|integration)(?:$|[A-Z])/;
        return 1 if $value =~ /(?:Test|Integration)(?:$|[A-Z])/;
        return 0;
      };

      my %alias_candidate;
      my %alias_project;
      my %alias_definition_name;
      my %literal_alias_definition_project;
      for my $index (0 .. $#token) {
        next unless $is_ident->($index, "val")
          && $is_ident->($index + 1, undef);
        my $name_index = $index + 1;
        my $name = $token[$name_index]{value};
        my $next = $index + 2;
        if ($is_symbol->($next, ":")) {
          ++$next;
          if ($is_ident->($next, "Project")) {
            ++$next;
          } elsif (
            $is_ident->($next, "org")
            && $is_symbol->($next + 1, ".")
            && $is_ident->($next + 2, "gradle")
            && $is_symbol->($next + 3, ".")
            && $is_ident->($next + 4, "api")
            && $is_symbol->($next + 5, ".")
            && $is_ident->($next + 6, "Project")
          ) {
            $next += 7;
          } else {
            next;
          }
        }
        next unless $is_symbol->($next, "=")
          && $is_ident->($next + 1, "project")
          && $is_symbol->($next + 2, "(");
        my $project_index = $next + 1;
        my $project_close = $matching{$project_index + 1};
        next if defined($project_close)
          && $is_symbol->($project_close + 1, ".");
        $alias_candidate{$name} = 1;
        $alias_definition_name{$name_index} = 1;
        my $literal = $literal_project_call->($project_index);
        if ($literal) {
          $literal_alias_definition_project{$project_index} = 1;
          if (exists $alias_project{$name}
            && $alias_project{$name} ne $literal->[0]) {
            delete $alias_project{$name};
            $alias_candidate{$name} = 2;
          } elsif ($alias_candidate{$name} == 1) {
            $alias_project{$name} = $literal->[0];
          }
        } else {
          delete $alias_project{$name};
          $alias_candidate{$name} = 2;
        }
      }

      my %direct_occurrence;
      my %zw3rk_dependency_occurrence;
      my %alias_occurrence;
      for my $index (0 .. $#token) {
        if (
          $is_ident->($index, "project")
          && $is_symbol->($index + 1, "(")
          && !$literal_alias_definition_project{$index}
        ) {
          $direct_occurrence{$index} = 1;
        }
        if (
          $is_ident->($index, "zw3rkDependency")
          && $is_symbol->($index + 1, "(")
        ) {
          $zw3rk_dependency_occurrence{$index} = 1;
        }
        if (
          $is_ident->($index, undef)
          && $alias_candidate{$token[$index]{value}}
          && !$alias_definition_name{$index}
        ) {
          $alias_occurrence{$index} = 1;
        }
      }

      my %parsed_direct;
      my %parsed_zw3rk_dependency;
      my %parsed_alias;
      my @emitted_edge;
      my $emit_edge = sub {
        my ($configuration, $operand_index) = @_;
        my $dependency;
        my $declaration_kind;
        my $literal = $literal_project_call->($operand_index);
        if ($literal) {
          $dependency = $literal->[0];
          $declaration_kind = "project";
          $parsed_direct{$operand_index} = 1;
        } elsif (my $zw3rk = $literal_zw3rk_dependency_call->($operand_index)) {
          $dependency = $zw3rk->[0];
          $declaration_kind = "zw3rkDependency";
          $parsed_zw3rk_dependency{$operand_index} = 1;
        } elsif (
          $is_ident->($operand_index, undef)
          && $alias_candidate{$token[$operand_index]{value}}
          && exists $alias_project{$token[$operand_index]{value}}
        ) {
          $dependency = $alias_project{$token[$operand_index]{value}};
          $declaration_kind = "project-alias";
          $parsed_alias{$operand_index} = 1;
        } else {
          return;
        }
        push @emitted_edge, {
          configuration => $configuration,
          dependency => $dependency,
          declaration_kind => $declaration_kind,
        };
      };

      for my $index (0 .. $#token) {
        my $configuration;
        my $operand;
        if (
          $is_ident->($index, "add")
          && $is_symbol->($index + 1, "(")
        ) {
          my $close = $matching{$index + 1};
          next if !defined($close);
          my $config_index = $index + 2;
          next if $token[$config_index]{kind} ne "STRING"
            || $token[$config_index]{dynamic}
            || $token[$config_index]{value}
              !~ /^[A-Za-z][A-Za-z0-9_.-]*$/
            || !$is_symbol->($config_index + 1, ",");
          $configuration = $token[$config_index]{value};
          $operand = $config_index + 2;
          my $literal = $literal_project_call->($operand);
          my $zw3rk = $literal_zw3rk_dependency_call->($operand);
          my $operand_end =
            $literal ? $literal->[1] : $zw3rk ? $zw3rk->[1] : $operand;
          next if !$is_symbol->($operand_end + 1, ")")
            || $operand_end + 1 != $close;
        } elsif (
          (
            (
              $is_ident->($index, undef)
              && $is_unquoted_dependency_configuration->(
                $token[$index]{value}
              )
            )
            || (
              $token[$index]{kind} eq "STRING"
              && !$token[$index]{dynamic}
              && $token[$index]{value} =~ /^[A-Za-z][A-Za-z0-9_.-]*$/
            )
          )
          && $is_symbol->($index + 1, "(")
        ) {
          my $close = $matching{$index + 1};
          next if !defined($close);
          $configuration = $token[$index]{value};
          $operand = $index + 2;
          my $literal = $literal_project_call->($operand);
          my $zw3rk = $literal_zw3rk_dependency_call->($operand);
          my $operand_end =
            $literal ? $literal->[1] : $zw3rk ? $zw3rk->[1] : $operand;
          next if !$is_symbol->($operand_end + 1, ")")
            || $operand_end + 1 != $close;
        } else {
          next;
        }
        $emit_edge->($configuration, $operand);
      }

      my %main_target;
      for my $edge (@emitted_edge) {
        if ($edge->{configuration}
          =~ /^(?:api|implementation|compileOnly|runtimeOnly)$/) {
          $main_target{$edge->{dependency}} = 1;
        }
        print "$edge->{configuration}\t$edge->{dependency}\t"
          . "$edge->{declaration_kind}\n";
      }

      my $task_wiring_target = sub {
        my ($position, $kind) = @_;
        my ($target, $after);
        if ($kind eq "direct") {
          my $literal = $literal_project_call->($position);
          return if !$literal;
          $target = $literal->[0];
          $after = $literal->[1] + 1;
        } else {
          my $name = $token[$position]{value};
          return if !exists $alias_project{$name};
          $target = $alias_project{$name};
          $after = $position + 1;
        }
        return if !$main_target{$target};
        return if !$is_symbol->($after, ".")
          || !$is_ident->($after + 1, "file")
          || !$is_symbol->($after + 2, "(");
        return $target;
      };

      my $task_references = 0;
      for my $position (keys %direct_occurrence) {
        next if $parsed_direct{$position};
        if ($task_wiring_target->($position, "direct")) {
          ++$task_references;
        } else {
          print "__UNSUPPORTED__\tproject-wrapper\n";
        }
      }
      for my $position (keys %zw3rk_dependency_occurrence) {
        print "__UNSUPPORTED__\tzw3rk-dependency-wrapper\n"
          if !$parsed_zw3rk_dependency{$position};
      }
      for my $position (keys %alias_occurrence) {
        next if $parsed_alias{$position};
        if ($task_wiring_target->($position, "alias")) {
          ++$task_references;
        } else {
          print "__UNSUPPORTED__\tproject-alias\n";
        }
      }
      my $occurrences =
        scalar(keys %direct_occurrence)
        + scalar(keys %zw3rk_dependency_occurrence)
        + scalar(keys %alias_occurrence);
      my $accounted_references = scalar(@emitted_edge) + $task_references;
      print "__ACCOUNT__\t$occurrences\t$accounted_references\n";
    ' "$build_file"
  )
done <"$PROJECTS"

sort -o "$MAIN_EDGES" "$MAIN_EDGES"
sort -o "$TEST_EDGES" "$TEST_EDGES"
sort -o "$EXCEPTION_ROWS" "$EXCEPTION_ROWS"

while IFS=$'\t' read -r depender configuration dependency _declaration_kind; do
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

while IFS=$'\t' read -r depender configuration dependency _declaration_kind; do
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

while IFS=$'\t' read -r depender configuration dependency declaration_kind; do
  [[ -n "$depender" ]] || continue
  if ((EMIT_DECLARATION_KIND)); then
    printf 'MAIN\t%s\t%s\t%s\tdeclaration=%s\n' \
      "$depender" "$configuration" "$dependency" "$declaration_kind"
  else
    printf 'MAIN\t%s\t%s\t%s\n' "$depender" "$configuration" "$dependency"
  fi
done <"$MAIN_EDGES"

while IFS=$'\t' read -r depender configuration dependency declaration_kind; do
  [[ -n "$depender" ]] || continue
  if ((EMIT_DECLARATION_KIND)); then
    printf 'TEST\t%s\t%s\t%s\tdeclaration=%s\n' \
      "$depender" "$configuration" "$dependency" "$declaration_kind"
  else
    printf 'TEST\t%s\t%s\t%s\n' "$depender" "$configuration" "$dependency"
  fi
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
