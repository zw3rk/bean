#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
"""Dashboard serve.py watchdog hooks (reference extract, darwin-1 deployed).

Provenance: extracted verbatim from darwin-1 `~/leios-dashboard/app/serve.py`
(450 lines): the
`/api/votewatch` handler (lines 255-279) and `votewatch_loop` (lines
377-409). serve.py itself is NOT tracked here (the dashboard app lives only
on darwin-1); this file pins the hook contract so the driver side
(`vote_watch_driver.py`) and the serving side cannot drift apart unnoticed:
  - GET /api/votewatch serves app/data/vote-watch.json, injecting a
    synthetic `watchdog` check when the snapshot is stale (>900 s).
  - votewatch_loop() ticks vote_watch_driver.main() every 300 s, reloading
    both watch modules only when their mtime changes — so redeploying the
    driver is `scp` + mtime change, no daemon restart.
No topic, IPs, or hostnames in this file (same as the source regions).
"""

# --- /api/votewatch handler: verbatim body of serve.py lines 255-279 ---
# (runs inside the dashboard request handler; needs its names: collect, D,
#  json, os, time, traceback, since_of, H.send. Shown here so panel/snapshot
#  field changes in vote_watch_driver.py stay compatible with this reader.)
#
#     if path == "/api/votewatch":
#         try:
#             with open(os.path.join(collect.DATA, "vote-watch.json"), encoding="utf-8") as _f:
#                 _snap = json.load(_f)
#         except OSError:
#             return {"error": "no watchdog snapshot yet"}
#         try:
#             import datetime as _dt
#             _gen = _dt.datetime.strptime(
#                 _snap.get("generated_at", ""), "%Y-%m-%dT%H:%M:%SZ").replace(
#                 tzinfo=_dt.timezone.utc).timestamp()
#             _age = time.time() - _gen
#         except (ValueError, TypeError):
#             _age = None
#         if _age is not None and _age > 900:
#             _snap = dict(_snap)
#             _snap["overall"] = max(_snap.get("overall", 0), 1)
#             _snap["checks"] = list(_snap.get("checks", [])) + [{
#                 "name": "watchdog",
#                 "level": 1 if _age <= 3600 else 2,
#                 "msgs": ["watchdog stale: snapshot %.0fs old (driver not ticking?)" % _age],
#             }]
#         return _snap


def votewatch_loop():
    """Vote-delivery watchdog tick (best-effort; never breaks the collector).

    Watch modules reload only when their mtime changes (no per-tick churn).
    Restart path: the launchd service owns :8787
    (`launchctl kickstart -k system/org.leios.dashboard` needs root);
    run.sh refuses when the port is owned, stop.sh never kills the daemon.
    """
    import time as _t
    import traceback as _tb
    import importlib as _il
    import os as _os
    _mtimes = {}
    while True:
        try:
            import vote_inclusion_watch as _vw
            import vote_watch_driver as _vd
            for _mod, _file in (
                    (_vw, "vote_inclusion_watch.py"), (_vd, "vote_watch_driver.py")):
                try:
                    _mt = _os.path.getmtime(
                        _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), _file))
                except OSError:
                    continue
                if _mtimes.get(_file) != _mt:
                    _il.reload(_mod)
                    _mtimes[_file] = _mt
            _vd.main()
        except BaseException as e:
            print("votewatch tick failed: %r" % (e,), flush=True)
            _tb.print_exc()
        _t.sleep(300)
