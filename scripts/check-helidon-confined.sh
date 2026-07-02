#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License").
#
# check-helidon-confined.sh — keep the Helidon web dependency confined to bean-index.
#
# bean-index serves its query surfaces over Helidon (Step 3, lode/plan/bean-index-100k-scaling.md).
# No other module should compile against Helidon, and the modules that depend on bean-index for its
# index/ingest/dex classes (not its HTTP servers) must exclude the io.helidon.* runtime subtree so
# they don't carry ~35 unused jars. This is a fast, static gate (no Gradle resolution).

set -euo pipefail
cd "$(dirname "$0")/.."

fail=0
note() { printf '  \033[31m✗\033[0m %s\n' "$1"; fail=1; }

# We scan TRACKED files via `git grep` (not `grep -r .`), so nested `.claude/worktrees/`
# checkouts and untracked build output are never matched — only this worktree's committed source.
#
# 1. Java imports of io.helidon are confined to bean-index.
stray_java=$(git grep -lI 'io\.helidon' -- '*.java' | grep -v '^bean-index/' || true)
if [ -n "$stray_java" ]; then
  note "io.helidon imported outside bean-index:"
  # shellcheck disable=SC2086  # intentional word-split: one file path per line
  printf '      %s\n' $stray_java
fi

# 2. A Helidon *dependency declaration* (implementation/api/runtimeOnly/compileOnly of an
#    io.helidon coordinate) may appear only in bean-index. An `exclude(group = "io.helidon...")`
#    line is the confinement itself, not a dependency, so it is allowed anywhere.
helidon_deps=$(git grep -lIE '(implementation|api|runtimeOnly|compileOnly)\([^)]*io\.helidon' -- '*.gradle.kts' || true)
for b in $helidon_deps; do
  case "$b" in
    bean-index/build.gradle.kts) ;;
    *) note "Helidon dependency declared in a non-bean-index build file: $b" ;;
  esac
done
if grep -nE '^\s*api\([^)]*io\.helidon' bean-index/build.gradle.kts >/dev/null 2>&1; then
  note "bean-index exposes Helidon via api(...) — must be implementation(...) to stay compile-confined"
fi

# 3. Every OTHER module that depends on :bean-index must exclude the Helidon webserver subtree
#    (its root group; excluding it cascades the whole io.helidon.* tree off the runtime classpath).
consumers=$(git grep -lIF 'project(":bean-index")' -- '*.gradle.kts' | grep -v '^bean-index/' || true)
for c in $consumers; do
  if ! grep -q 'exclude(group = "io.helidon.webserver")' "$c"; then
    note "module depends on :bean-index but does not exclude io.helidon.webserver: $c"
  fi
done

if [ "$fail" -eq 0 ]; then
  printf '\033[32m✓\033[0m Helidon is confined to bean-index (no stray imports; downstream excludes in place)\n'
else
  printf '\033[31mHelidon confinement violated — see ADR-0008 / lode/plan/bean-index-100k-scaling.md\033[0m\n'
  exit 1
fi
