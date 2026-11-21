#!/bin/sh
# report.sh <log> — print a muse scout's final message (last run.terminal.completed text)
set -eu
log=${1:?usage: report.sh <muse-jsonl-log>}
[ -f "$log" ] || { echo "no such log: $log" >&2; exit 2; }
exec python3 - "$log" <<'EOF'
import json, sys
last = None
with open(sys.argv[1], errors="replace") as fh:
    for line in fh:
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            e = json.loads(line)
        except ValueError:
            continue
        if e.get("payload_type") == "run.terminal.completed":
            p = e.get("payload") or {}
            if p.get("text"):
                last = p["text"]
print(last if last is not None else "")
sys.exit(0 if last else 3)
EOF
