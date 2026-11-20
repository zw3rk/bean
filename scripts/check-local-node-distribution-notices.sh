#!/usr/bin/env bash
# Fail closed unless a node distribution carries the licenses and notices its contents require.
#
# Apache-2.0 section 4(a)/(d) and the bundled components' own terms:
#   1. LICENSE, NOTICE and THIRD-PARTY-NOTICES.md exist (non-empty regular files) at the root;
#   2. every jar of ours in lib/ carries META-INF/LICENSE and META-INF/NOTICE identical to the root
#      LICENSE and NOTICE;
#   3. every other jar in lib/ and every lib-native/ library has a "## Component: <name>" entry in
#      THIRD-PARTY-NOTICES.md (jar file stem; native library base name such as libsodium), and the
#      notices name the exact source archive (its sha256, from lib-native/natives.properties) each
#      native library was built from. No JDK ships (the launcher uses the host's Java 25+);
#   4. with --sbom, every CycloneDX component (and the application) declares a license.
set -euo pipefail

BUNDLE=
SBOM=

usage() {
  printf '%s\n' \
    'usage: scripts/check-local-node-distribution-notices.sh --bundle DISTRIBUTION_ROOT [--sbom FILE]' \
    '       [--version X.Y.Z[-suffix]]'
}

OWN_VERSION=
while (($#)); do
  case "$1" in
    --bundle)
      shift
      BUNDLE=${1-}
      ;;
    --version)
      shift
      OWN_VERSION=${1-}
      ;;
    --sbom)
      shift
      SBOM=${1-}
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      printf '✗ unknown argument: %s\n' "$1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

fail() {
  printf '✗ %s\n' "$*" >&2
  exit 1
}

[[ -n "$BUNDLE" && -d "$BUNDLE/lib" ]] || fail "--bundle must contain an existing lib directory"
BUNDLE=$(cd "$BUNDLE" && pwd -P)

for required in LICENSE NOTICE THIRD-PARTY-NOTICES.md; do
  [[ -f "$BUNDLE/$required" && ! -L "$BUNDLE/$required" && -s "$BUNDLE/$required" ]] \
    || fail "distribution root lacks a non-empty $required"
done
NOTICES="$BUNDLE/THIRD-PARTY-NOTICES.md"

has_entry() {
  grep -Fxq "## Component: $1" "$NOTICES"
}

jar_count=0
while IFS= read -r jar; do
  jar_name=${jar##*/}
  stem=${jar_name%.jar}
  ((jar_count += 1))
  # An own jar is named <module>-<exact distribution version>. With --version that is the one
  # release version; otherwise the cut form. Third-party jars never match either, so they still
  # need their THIRD-PARTY-NOTICES.md entry.
  own=0
  if [[ -n "$OWN_VERSION" ]]; then
    # Strip the exact version suffix; what is left must be a plain module name.
    module=${stem%"-$OWN_VERSION"}
    [[ "$module" != "$stem" && "$module" =~ ^[a-z][a-z0-9-]*$ ]] && own=1
  elif [[ "$stem" =~ ^[a-z][a-z0-9-]*-0\.1\.0-cut\.[0-9a-f]{12}$ ]]; then
    own=1
  fi
  if ((own)); then
    # List into a variable: `grep -q` closing the pipe early would SIGPIPE unzip under pipefail.
    entries=$(unzip -Z1 "$jar")
    for pair in LICENSE NOTICE; do
      grep -Fxq "META-INF/$pair" <<<"$entries" || fail "$jar_name lacks META-INF/$pair"
      unzip -p "$jar" "META-INF/$pair" | cmp -s - "$BUNDLE/$pair" \
        || fail "$jar_name META-INF/$pair differs from the distribution $pair"
    done
  else
    has_entry "$stem" || fail "THIRD-PARTY-NOTICES.md has no entry for shipped jar: $stem"
  fi
done < <(find "$BUNDLE/lib" -maxdepth 1 -type f -name '*.jar' | sort)
((jar_count > 0)) || fail "distribution ships no jars"

if [[ -d "$BUNDLE/lib-native" ]]; then
  while IFS= read -r native; do
    base=${native##*/}
    [[ "$base" != natives.properties ]] || continue
    base=${base%%.*}
    has_entry "$base" || fail "THIRD-PARTY-NOTICES.md has no entry for shipped native library: $base"
  done < <(find "$BUNDLE/lib-native" -mindepth 1 -maxdepth 1 | sort)
  if [[ -f "$BUNDLE/lib-native/natives.properties" ]]; then
    while IFS='=' read -r key value; do
      [[ "$key" =~ ^native\.([a-z0-9]+)\.source_sha256$ ]] || continue
      grep -Fq "$value" "$NOTICES" \
        || fail "THIRD-PARTY-NOTICES.md does not name the ${BASH_REMATCH[1]} source archive sha256 $value"
    done <"$BUNDLE/lib-native/natives.properties"
  fi
fi

[[ ! -e "$BUNDLE/jdk" ]] || fail "the distribution bundles a JDK; it must run on the host's Java 25+"

if [[ -n "$SBOM" ]]; then
  [[ -f "$SBOM" ]] || fail "SBOM does not exist: $SBOM"
  perl -MJSON::PP -e '
    local $/;
    open my $fh, "<:raw", $ARGV[0] or die "cannot read SBOM\n";
    my $bom = JSON::PP->new->decode(<$fh>);
    my @bad;
    my @items = ($bom->{metadata}{component} // (), @{ $bom->{components} // [] });
    for my $c (@items) {
      my $l = $c->{licenses};
      my $ok = ref $l eq "ARRAY" && @$l && !grep {
        my $e = $_;
        !(ref $e eq "HASH" && (
            (ref $e->{license} eq "HASH" && (length($e->{license}{id} // "") || length($e->{license}{name} // "")))
            || length($e->{expression} // "")));
      } @$l;
      push @bad, $c->{name} // "?" unless $ok;
    }
    die "SBOM components without a license: @bad\n" if @bad;
    die "SBOM has no components\n" unless @{ $bom->{components} // [] };
  ' "$SBOM" || fail "SBOM license coverage is incomplete"
fi

printf 'PASS: node distribution license notices are complete\n'
