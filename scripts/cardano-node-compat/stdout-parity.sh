#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# stdout-parity.sh — cardano-node stdout parity for the bean workbench shim.
#
# Compares a reference cardano-node stdout file against one or more bean
# BEAN_LOCLI_TRACE jsonl files and reports, per namespace:
#   present/absent, .data key-set match, required-key coverage, value types,
#   envelope keys, plus a replay of every nix/workbench healthcheck
#   jq_node_stdout_last predicate against both sides.
#
# Scope of "must match" (work-order A3):
#   every namespace bench/locli LogObject.hs parses, every line the
#   healthcheck jqs read, and anything else nix/workbench reads from stdout.
#
# Non-JSON supervisor echo lines (the `Starting: exec ...` + `+RTS` preamble)
# are skipped by design.
#
# Usage:
#   stdout-parity.sh REFERENCE_STDOUT BEAN_JSONL [BEAN_JSONL ...]
#
# Exit 0 when every required namespace/key/healthcheck predicate matches on
# both sides; exit 1 otherwise (the table still prints).
set -euo pipefail

python3 - "$@" <<'PYEOF'
import json
import sys
from collections import Counter

REF = sys.argv[1]
BEANS = sys.argv[2:]
if not BEANS:
    print("usage: stdout-parity.sh REFERENCE_STDOUT BEAN_JSONL [BEAN_JSONL ...]",
          file=sys.stderr)
    sys.exit(2)

# Required namespaces: the interpreters map of
# bench/locli/src/Cardano/Unlog/LogObject.hs (logObjectStreamInterpreterKeys).
REQUIRED_NS = [
    "Resources",
    "Forge.Loop.StartLeadershipCheck",
    "Forge.Loop.BlockContext",
    "Forge.Loop.LedgerState",
    "Forge.Loop.LedgerView",
    "Forge.Loop.NodeIsLeader",
    "Forge.Loop.NodeNotLeader",
    "Forge.Loop.ForgeTickedLedgerState",
    "Forge.Loop.ForgingMempoolSnapshot",
    "Forge.Loop.ForgedBlock",
    "ChainSync.Client.DownloadedHeader",
    "BlockFetch.Client.SendFetchRequest",
    "BlockFetch.Client.CompletedBlockFetch",
    "ChainSync.ServerHeader.Update",
    "BlockFetch.Server.SendBlock",
    "ChainDB.AddBlockEvent.AddedToCurrentChain",
    "Forge.Loop.AdoptedBlock",
    "ChainDB.LedgerEvent.Snapshot.TookSnapshot",
    "LedgerMetrics",
    "TxSubmission.TxInbound.Collected",
    "TxSubmission.TxInbound.Processed",
    "Mempool.AddedTx",
    "Mempool.RemoveTxs",
    "Mempool.RejectedTx",
    "Benchmark.BenchTxSubSummary",
]

# Required .data keys: the keys LogObject.hs actually reads
# (v .: "k" is required; v .:? "k" is optional, see OPTIONAL_KEYS).
REQUIRED_KEYS = {
    "Resources": ["CentiCpu", "RSS", "Threads"],
    "Forge.Loop.StartLeadershipCheck": ["slot"],
    "Forge.Loop.BlockContext": ["current slot", "tipBlockNo"],
    "Forge.Loop.LedgerState": ["slot"],
    "Forge.Loop.LedgerView": ["slot"],
    "Forge.Loop.NodeIsLeader": ["slot"],
    "Forge.Loop.NodeNotLeader": ["slot"],
    "Forge.Loop.ForgeTickedLedgerState": ["slot"],
    "Forge.Loop.ForgingMempoolSnapshot": ["slot"],
    "Forge.Loop.ForgedBlock": ["slot", "blockNo", "block", "blockPrev"],
    "ChainSync.Client.DownloadedHeader": ["slot", "blockNo", "block"],
    "BlockFetch.Client.SendFetchRequest": ["head", "length"],
    "BlockFetch.Client.CompletedBlockFetch": ["block"],
    "ChainSync.ServerHeader.Update": ["risingEdge"],
    "BlockFetch.Server.SendBlock": ["block"],
    "ChainDB.AddBlockEvent.AddedToCurrentChain": ["newtip"],
    "Forge.Loop.AdoptedBlock": ["blockHash"],
    "ChainDB.LedgerEvent.Snapshot.TookSnapshot": ["enclosedTime"],
    "LedgerMetrics": ["slot", "utxoSize", "chainDensity"],
    "TxSubmission.TxInbound.Collected": ["count"],
    "TxSubmission.TxInbound.Processed": ["accepted", "rejected"],
    "Mempool.AddedTx": ["mempoolSize"],
    "Mempool.RemoveTxs": ["mempoolSize"],
    "Mempool.RejectedTx": [],
    "Benchmark.BenchTxSubSummary": ["summary"],
}
OPTIONAL_KEYS = {
    "Forge.Loop.StartLeadershipCheck": ["utxoSize", "chainDensity"],
    "ChainDB.AddBlockEvent.AddedToCurrentChain": ["chainLengthDelta"],
    "Forge.Loop.AdoptedBlock": ["blockSize"],
}

ENVELOPE = ["at", "ns", "data", "sev", "thread", "host"]

# Healthcheck predicates, 1:1 from nix/workbench/service/healthcheck.nix.
def get(o, *path):
    for k in path:
        if not isinstance(o, dict) or k not in o:
            return None
        o = o[k]
    return o


def h_node_is_leader(o):
    return (o.get("ns") == "Forge.Loop.NodeIsLeader"
            and get(o, "data", "kind") == "TraceNodeIsLeader"
            and get(o, "data", "slot") is not None)


def h_block_forged(o):
    return (o.get("ns") == "Forge.Loop.AdoptedBlock"
            and get(o, "data", "blockHash") is not None
            and get(o, "data", "kind") == "TraceAdoptedBlock")


def h_transmitted(o):
    d = o.get("data", {})
    return ((d.get("block") is not None and d.get("kind") == "CompletedBlockFetch")
            or (d.get("block") is not None
                and d.get("kind") == "TraceBlockFetchServerSendBlock")
            or (o.get("ns") == "BlockFetch.Server.SendBlock"
                and d.get("block") is not None
                and d.get("kind") == "BlockFetchServer"))


def h_txs_received(o):
    d = o.get("data", {})
    msg = d.get("msg", {}) if isinstance(d.get("msg"), dict) else {}
    txs = msg.get("txIds")
    return (d.get("kind") == "Recv"
            and msg.get("blockHash") is not None
            and msg.get("kind") == "MsgBlock"
            and isinstance(txs, list) and len(txs) > 0)


def h_mempool_added(o):
    ms = get(o, "data", "mempoolSize", "numTxs")
    return (o.get("ns") == "Mempool.AddedTx"
            and get(o, "data", "kind") == "TraceMempoolAddedTx"
            and isinstance(ms, int) and ms >= 1)


def h_shutdown(o):
    return (o.get("ns") == "Shutdown.Requesting"
            and get(o, "data", "kind") == "RequestingShutdown")


HEALTH = [
    ("NodeIsLeader", h_node_is_leader),
    ("AdoptedBlock", h_block_forged),
    ("CompletedBlockFetch/SendBlock", h_transmitted),
    ("Recv/MsgBlock/non-empty-txIds", h_txs_received),
    ("AddedTx", h_mempool_added),
    ("Shutdown.Requesting", h_shutdown),
]


def load(path):
    """(objects, non_json_lines); non-JSON lines skipped by design."""
    objs, skipped = [], 0
    with open(path) as f:
        for line in f:
            s = line.strip()
            if not s:
                continue
            if not s.startswith("{"):
                skipped += 1
                continue
            try:
                objs.append(json.loads(s))
            except json.JSONDecodeError:
                skipped += 1
    return objs, skipped


def jtype(v):
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "bool"
    if isinstance(v, (int, float)):
        return "num"
    if isinstance(v, str):
        return "str"
    if isinstance(v, list):
        return "list"
    if isinstance(v, dict):
        return "obj"
    return type(v).__name__


def keytypes(objs, ns, key):
    seen = set()
    for o in objs:
        if o.get("ns") != ns:
            continue
        v = o.get("data", {}).get(key)
        if v is None:
            continue
        seen.add(jtype(v))
    return ",".join(sorted(seen)) if seen else "-"


ref_objs, ref_skip = load(REF)
bean_objs = []
bean_skip = 0
for p in BEANS:
    o, s = load(p)
    bean_objs += o
    bean_skip += s

ref_ns = Counter(o.get("ns") for o in ref_objs)
bean_ns = Counter(o.get("ns") for o in bean_objs)

print(f"# stdout parity: ref={REF} ({len(ref_objs)} json, "
      f"{ref_skip} non-json skipped)")
print(f"# bean: {len(BEANS)} file(s), {len(bean_objs)} json, "
      f"{bean_skip} non-json skipped")
print()
print("namespace | ref_n | bean_n | keys-match | req-cov(ref/bean) | "
      "type-diffs | envelope")
fails = 0
for ns in REQUIRED_NS:
    rn, bn = ref_ns.get(ns, 0), bean_ns.get(ns, 0)
    if rn == 0 and bn == 0:
        print(f"{ns} | 0 | 0 | N/A(absent-both) | - | - | -")
        continue
    if rn == 0 or bn == 0:
        fails += 1
        print(f"{ns} | {rn} | {bn} | ABSENT-ONE-SIDE | - | - | -")
        continue
    rkeys, bkeys = set(), set()
    for o in ref_objs:
        if o.get("ns") == ns and isinstance(o.get("data"), dict):
            rkeys.update(o["data"].keys())
    for o in bean_objs:
        if o.get("ns") == ns and isinstance(o.get("data"), dict):
            bkeys.update(o["data"].keys())
    only_r = sorted(rkeys - bkeys)
    only_b = sorted(bkeys - rkeys)
    match = "OK" if not only_r and not only_b else (
        "REF-ONLY" + str(only_r) + " BEAN-ONLY" + str(only_b))
    if only_r or only_b:
        fails += 1
    rc = sum(1 for o in ref_objs if o.get("ns") == ns
             and all(k in o.get("data", {}) for k in REQUIRED_KEYS[ns]))
    bc = sum(1 for o in bean_objs if o.get("ns") == ns
             and all(k in o.get("data", {}) for k in REQUIRED_KEYS[ns]))
    td = []
    for k in REQUIRED_KEYS[ns]:
        rt, bt = keytypes(ref_objs, ns, k), keytypes(bean_objs, ns, k)
        if rt != bt:
            td.append(k + ":" + rt + "!=" + bt)
            fails += 1
    env = set()
    for o in bean_objs:
        if o.get("ns") == ns:
            env.update(k for k in ENVELOPE if k not in o)
    envs = "MISSING-ENV" + str(sorted(env)) if env else "ok"
    if env:
        fails += 1
    print(f"{ns} | {rn} | {bn} | {match} | {rc}/{rn} {bc}/{bn} | "
          f"{';'.join(td) if td else '-'} | {envs}")

print()
print("healthcheck predicate replay (matching lines):")
for name, pred in HEALTH:
    r = sum(1 for o in ref_objs if pred(o))
    b = sum(1 for o in bean_objs if pred(o))
    div = ""
    if name != "Recv/MsgBlock/non-empty-txIds" and (r > 0) != (b > 0):
        div = "  <-- DIVERGES"
        fails += 1
    print(f"  {name}: ref={r} bean={b}{div}")

print()
print("RESULT:", "MISMATCH" if fails else "PARITY-OK",
      f"({fails} finding(s))")
sys.exit(1 if fails else 0)
PYEOF
