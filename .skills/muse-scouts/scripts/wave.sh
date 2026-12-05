#!/bin/sh
# wave.sh <repo> <prompt-dir> — run every *.md scout prompt via muse exec, concurrently
set -eu
repo=${1:?usage: wave.sh <repo> <prompt-dir>}
dir=${2:?usage: wave.sh <repo> <prompt-dir>}
[ -d "$dir" ] || { echo "no such prompt dir: $dir" >&2; exit 2; }
logdir=$(dirname "$dir")/logs
mkdir -p "$logdir"
here=$(dirname "$0")

count=$(find "$dir" -maxdepth 1 -name '*.md' | wc -l | tr -d ' ')
[ "$count" -gt 0 ] || { echo "no scout prompts in $dir" >&2; exit 2; }
echo "wave: $count scouts, parallel=${MUSE_PARALLEL:-8}, logs -> $logdir"

rc=0
MUSE_REPO=$repo
MUSE_LOGDIR=$logdir
export MUSE_REPO MUSE_LOGDIR
find "$dir" -maxdepth 1 -name '*.md' | sort | \
  xargs -P "${MUSE_PARALLEL:-8}" -n 1 sh "$here/scout.sh" || rc=$?
echo "wave done (xargs rc=$rc); reports: $logdir"
exit "$rc"
