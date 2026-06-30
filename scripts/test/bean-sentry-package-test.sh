#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
NIX_BIN="${NIX_BIN:-nix}"
TMP="$(mktemp -d "$ROOT/.bean-sentry-package-test.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

fail() {
  printf '%s\n' "$*" >&2
  exit 1
}

apps=(
  sentry-ingest
  sentry-enricher
  sentry-forktracker
  sentry-agent
  sentry-validator
)

grep -E '^[[:space:]]*@\$\(NIX\)[[:space:]]+tar[[:space:]]+--numeric-owner' "$ROOT/Makefile" >/dev/null \
  || fail "sentry-release must package with nix-provided GNU tar"
if grep -E '^[[:space:]]*@tar[[:space:]]+--numeric-owner' "$ROOT/Makefile" >/dev/null; then
  fail "sentry-release must not use host tar directly"
fi

src="$TMP/src"
mkdir -p "$src"
for app in "${apps[@]}"; do
  mkdir -p "$src/$app/bin" "$src/$app/lib"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'printf "%%s\\n" "%s"\n' "$app"
  } >"$src/$app/bin/$app"
  chmod +x "$src/$app/bin/$app"
  printf '%s\n' "$app" >"$src/$app/lib/placeholder.jar"
done

bundle="$TMP/bean-sentry-dist-test.tar.gz"
tar -C "$src" -czf "$bundle" .

legacy_src="$TMP/legacy-src"
mkdir -p "$legacy_src"
for app in sentry-ingest sentry-enricher sentry-forktracker sentry-agent; do
  mkdir -p "$legacy_src/$app/bin" "$legacy_src/$app/lib"
  {
    printf '#!/usr/bin/env bash\n'
    printf 'printf "%%s\\n" "%s"\n' "$app"
  } >"$legacy_src/$app/bin/$app"
  chmod +x "$legacy_src/$app/bin/$app"
  printf '%s\n' "$app" >"$legacy_src/$app/lib/placeholder.jar"
done
legacy_bundle="$TMP/bean-sentry-dist-legacy-missing-validator.tar.gz"
tar -C "$legacy_src" -czf "$legacy_bundle" .

expr="$TMP/bean-sentry-package.nix"
cat >"$expr" <<'EOF'
let
  root = builtins.getEnv "ROOT";
  bundle = builtins.getEnv "BUNDLE";
  flake = builtins.getFlake ("path:" + root);
  system = builtins.currentSystem;
  pkgs = import flake.inputs.nixpkgs { inherit system; };
in
pkgs.callPackage (root + "/nix/bean-sentry.nix") {
  jdk = pkgs.temurin-bin-25;
  bundle = builtins.path { path = bundle; name = "bean-sentry-dist-test.tar.gz"; };
}
EOF

ROOT="$ROOT" BUNDLE="$bundle" \
  "$NIX_BIN" build --accept-flake-config --impure --file "$expr" --out-link "$TMP/result" >/dev/null

out="$(readlink "$TMP/result")"
for app in "${apps[@]}"; do
  launcher="$out/$app/bin/$app"
  if [ ! -x "$launcher" ]; then
    printf 'missing executable launcher: %s\n' "$launcher" >&2
    exit 1
  fi
done

if ROOT="$ROOT" BUNDLE="$legacy_bundle" \
  "$NIX_BIN" build --accept-flake-config --impure --file "$expr" --out-link "$TMP/legacy-result" \
    >"$TMP/legacy-build.out" 2>&1; then
  printf 'expected package build to fail when sentry-validator is missing from bundle\n' >&2
  exit 1
fi
grep -F "sentry-validator" "$TMP/legacy-build.out" >/dev/null || {
  printf 'expected missing-validator build log to mention sentry-validator\n' >&2
  cat "$TMP/legacy-build.out" >&2
  exit 1
}

echo "bean-sentry-package-test: ok"
