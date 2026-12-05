#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
"""Live driver for vote_inclusion_watch: 5-min liveness + hourly inclusion.

Runs on darwin-1 as the dashboard user. Read-only everywhere:
  darwin-2 producer  : bounded status-line + vote-buffer tails
  darwin-5 observer  : bounded newtip/EB/Certified tails + VoteAcquired tail
  local dashboard    : data/d5.tsv (48 h vote history) when present
  local relay log    : heartbeat tails per machine (marginal in/admitted/drop/lagged)
Writes app/data/vote-watch.json (snapshot for /api/votewatch), appends
TRANSITIONS ONLY to app/data/vote-watch-alerts.log, persists per-check
levels in app/data/vote-watch-state.json, and POSTs ntfy.sh ONLY on level
transitions (per-check 30 min cooldown, 6/hour cap). Never writes remotely.
Error strings are static: no hostnames, LAN IPs, paths, or the ntfy topic
ever reach the JSON, the logs, or the panel.
An `alert-route` health check rides the snapshot: a failed ntfy send holds
the transition pending (retry next tick) and raises panel WARN until a send
succeeds. `VOTE_WATCH_CONFIG` overrides config.json (self-test only);
`python3 vote_watch_driver.py --self-test` runs the fixture send-path tests.
"""
import json
import os
import re
import shlex
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import vote_inclusion_watch as w  # noqa: E402

def load_cfg():
    """Config for live ticks; {} in a bare checkout so `--self-test`
    imports and runs without config.json (darwin-1 only)."""
    path = os.environ.get("VOTE_WATCH_CONFIG",
                           os.path.join(HERE, "config.json"))
    try:
        with open(path) as _cfg_f:
            cfg = json.load(_cfg_f)
        return cfg if isinstance(cfg, dict) else {}
    except (OSError, ValueError):
        return {}


CFG = load_cfg()
SSH = CFG.get("ssh_base", ["ssh", "-o", "BatchMode=yes"])
SSH_USER = CFG.get("ssh_user", "angerman")
_hosts = CFG.get("hosts", {})
if not isinstance(_hosts, dict):
    _hosts = {}
D2 = _hosts.get("darwin-2", "darwin-2")
D5 = _hosts.get("darwin-5", "darwin-5")
RELAY_LOG = CFG.get("relay_log")
DATA = os.path.join(HERE, "data")
SNAP = os.path.join(DATA, "vote-watch.json")
ALERTS = os.path.join(DATA, "vote-watch-alerts.log")
STATE = os.path.join(DATA, "vote-watch-state.json")
BASELINE = os.path.join(DATA, "relay-baseline.json")
D5TSV = os.path.join(DATA, "d5.tsv")
EBTX_TSV = os.path.join(DATA, "ebtx-store.tsv")
# eb-txs.dat on darwin-2 (relative to the ssh user's home); config key `ebtx_path`.
EBTX_PATH = CFG.get("ebtx_path", "bean/leios/db/leios/eb-txs/eb-txs.dat")
EBTX_KEEP_S = 14 * 86400
NTFY_TOPIC_FILE = os.path.expanduser("~/.config/leios-alert/ntfy-topic")

MACH = re.compile(r"app\[[0-9a-f]+\] \x1b\[32m([a-z]+)")
AT_RE = re.compile(r'"at":"([^"]+)"')

NOTIFY_COOLDOWN_S = 1800
NOTIFY_MAX_PER_HOUR = 6
ALERTS_MAX_BYTES = 1 << 20


def sh_argv(argv, timeout=90):
    try:
        p = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
        return p.returncode, p.stdout
    except Exception:
        return -1, ""


def remote(host, inner, timeout=120):
    return sh_argv(SSH + [SSH_USER + "@" + host, inner], timeout=timeout)


def block_times(tip_text):
    out = []
    for m in AT_RE.finditer(tip_text):
        try:
            out.append(w.ts_epoch(m.group(1)))
        except ValueError:
            pass
    return sorted(out)


def eb_times(eb_text):
    out = []
    for m in re.finditer(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z)", eb_text):
        try:
            out.append(w.ts_epoch(m.group(1)))
        except ValueError:
            pass
    return sorted(out)


def acq_rate_per_s(acq_text):
    """Network vote rate from VoteAcquired `at` timestamps (count/span)."""
    times = []
    for m in AT_RE.finditer(acq_text):
        try:
            times.append(w.ts_epoch(m.group(1)))
        except ValueError:
            pass
    if len(times) < 10:
        return None
    span = times[-1] - times[0]
    if span < 60:
        return None
    return len(times) / span


def parse_ebtx_probe(rc, out):
    """Parse the darwin-2 probe output: dat bytes, drain bytes (0 if absent),
    drain-present flag, free kB of the store volume. Returns
    (store_bytes, drain_flag, free_kb) or None on any irregularity."""
    vals = out.split()
    if rc != 0 or len(vals) != 4:
        return None
    try:
        dat, drain_b, drain_flag, free_kb = (int(v) for v in vals)
    except ValueError:
        return None
    if min(dat, drain_b, free_kb) < 0 or drain_flag not in (0, 1):
        return None
    # A drain moves bytes between the two files, so only the sum is stable.
    # An empty store is a probe race, never a data point.
    if dat + drain_b == 0:
        return None
    return dat + drain_b, drain_flag, free_kb


def ebtx_sample(now):
    """One bounded ssh round trip to darwin-2: size of eb-txs.dat plus
    eb-txs.dat.drain, drain presence, free kB of the store's own volume.
    Appends a TSV row to EBTX_TSV (epoch, store_b, drain, free_kb) and prunes
    rows older than 14 days. Returns True when a sample was recorded."""
    p = '"$HOME"/' + shlex.quote(EBTX_PATH)
    # .drain is stat'ed BEFORE .dat: a finishDrain rename landing between the
    # two calls then double-counts (a minimum ignores that) instead of
    # reading a truncated .dat with no .drain (an undercount).
    rc, out = remote(
        D2, f"p={p}; d=0; f=0; "
            "if [ -e \"$p.drain\" ]; then "
            "d=$(stat -f %z \"$p.drain\") && f=1 || d=0; fi; "
            "stat -f %z \"$p\" || exit 1; echo $d; echo $f; "
            "df -k \"$(dirname \"$p\")\" | awk 'NR==2{print $4}'", timeout=30)
    parsed = parse_ebtx_probe(rc, out)
    if parsed is None:
        return False
    size, drain, free_kb = parsed
    try:
        with open(EBTX_TSV) as f:
            keep = [ln for ln in f.read().splitlines() if _ebtx_recent(ln, now)]
    except OSError:
        keep = []
    keep.append(f"{int(now)}\t{size}\t{drain}\t{free_kb}")
    tmp = EBTX_TSV + ".tmp"
    with open(tmp, "w") as f:
        f.write("\n".join(keep) + "\n")
    os.replace(tmp, EBTX_TSV)
    return True


def _ebtx_recent(line, now):
    try:
        return now - float(line.split("\t")[0]) <= EBTX_KEEP_S
    except ValueError:
        return False


def ebtx_store_check(now):
    """Sample darwin-2, then judge the TSV history. One transient ssh
    failure must not page twice (WARN then OK): the signal moves slowly, so
    a failed fetch WARNs only once the last good sample is > 30 min old."""
    got = ebtx_sample(now)
    try:
        with open(EBTX_TSV) as f:
            hist = f.read()
    except OSError:
        hist = ""
    lvl, msgs = w.check_ebtx_store(hist, now)
    if not got:
        rows = w.parse_ebtx_history(hist)
        if not rows or now - rows[-1][0] > 1800:
            lvl = max(lvl, w.WARN)
            msgs = ["eb-txs fetch failed (retry next tick)"] + msgs
    return lvl, msgs


def load_state():
    try:
        with open(STATE) as f:
            st = json.load(f)
        if isinstance(st, dict):
            st.setdefault("levels", {})
            st.setdefault("notify_at", {})
            st.setdefault("notify_hours", [])
            st.setdefault("storm_streak", {})
            return st
    except (OSError, ValueError):
        pass
    return {"levels": {}, "notify_at": {}, "notify_hours": [],
            "storm_streak": {}}


def save_state(st):
    tmp = STATE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(st, f)
    os.replace(tmp, STATE)


def ntfy_send(check_name, level_name, summary):
    """POST one transition notice. Returns (sent, info): info is HTTP code
    or curl failure, never the topic or URL."""
    try:
        with open(NTFY_TOPIC_FILE) as f:
            topic = f.read().strip().split()[0]
    except (OSError, IndexError):
        return False, "no-topic-file"
    if not topic:
        return False, "no-topic-file"
    prio = {"ALERT": "high", "WARN": "default", "OK": "low"}.get(level_name, "default")
    body = f"Leios watchdog {level_name} {check_name}: {summary}"
    # In-process HTTPS (urllib), not a curl subprocess: /usr/bin/curl spawned from the
    # launchd-run dashboard process aborts (SIGABRT, rc -6); every send failed on 11-26.
    import urllib.request
    import urllib.error
    req = urllib.request.Request(
        f"https://ntfy.sh/{topic}", data=body.encode("utf-8"), method="POST",
        headers={"Title": f"Leios watchdog: {level_name} {check_name}",
                 "Priority": prio})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            code = r.status
    except urllib.error.HTTPError as e:
        return False, f"http-{e.code}"
    except Exception as e:  # never block the tick, never leak the topic
        return False, f"err-{type(e).__name__}"
    if not 200 <= code < 300:
        return False, f"http-{code}"
    return True, f"http-{code}"


def maybe_notify(st, check_name, prev, cur, summary, now, force=False):
    """Transitions-only ntfy with per-check cooldown and hourly hard cap.
    Returns a short log token (never the topic)."""
    names = ["OK", "WARN", "ALERT"]
    transition = force or (
        (prev in (0, 1) and cur == 2)
        or (prev == 0 and cur == 1)
        or (prev in (1, 2) and cur == 0)
    )
    if prev is None and not force:
        if cur == 0:
            return "no-transition"
        transition = True
    if not transition:
        return "no-transition"
    last = st["notify_at"].get(check_name, 0)
    if not force and now - last < NOTIFY_COOLDOWN_S:
        return "cooldown"
    st["notify_hours"] = [t for t in st["notify_hours"] if now - t < 3600]
    if len(st["notify_hours"]) >= NOTIFY_MAX_PER_HOUR:
        return "rate-cap"
    sent, info = ntfy_send(check_name, names[cur], summary)
    if sent:
        st["notify_at"][check_name] = now
        st["notify_hours"].append(now)
        return f"sent-{info}"
    return f"failed-{info}"


def note_notify_result(pending, check_name, prev, tag):
    """Record a notify outcome. A failed send holds the pre-transition level
    pending so the next tick retries; a throttled retry (cooldown/rate-cap)
    is still unsent, so it keeps the pending hold too. Only a confirmed
    send (or a no-transition tag) clears it. Returns True while a retry is
    outstanding. Never touches the topic or URL."""
    if tag.startswith("failed-"):
        if prev in (0, 1, 2):
            pending[check_name] = prev
        return True
    if tag in ("cooldown", "rate-cap"):
        if check_name not in pending and prev in (0, 1, 2):
            pending[check_name] = prev
        return True
    pending.pop(check_name, None)
    return False


def pop_reverted_pending(pending, check_name, cur):
    """Drop a pending hold whose level came back before any send succeeded.

    A failed send holds pending[name]=prev; when the level returns to prev
    before a retry succeeds there is nothing unsent to retry, so the hold
    pops (logged as "resolved before send") instead of pinning the
    alert-route check at WARN forever. Returns True when a hold popped.
    """
    if check_name in pending and cur == pending[check_name]:
        pending.pop(check_name)
        return True
    return False


def alert_route_check(pending, route_notes):
    """Snapshot check for the alert route itself (panel-only, never notified:
    notifying about a dead route would just fail again). WARN while an
    unsent transition is outstanding, OK otherwise."""
    if pending or route_notes:
        detail = "; ".join(route_notes) if route_notes else \
            "unsent transition(s) pending: " + ", ".join(sorted(pending))
        return {"name": "alert-route", "level": w.WARN,
                "msgs": [f"ntfy send failed ({detail}); retry next tick"]}
    return {"name": "alert-route", "level": 0,
            "msgs": ["alert route healthy (no unsent transitions)"]}


def rotate_alerts():
    try:
        if os.path.getsize(ALERTS) > ALERTS_MAX_BYTES:
            try:
                os.replace(ALERTS, ALERTS + ".1")
            except OSError:
                pass
    except OSError:
        pass


def run_tick(test_notify=False):
    # One-shot daemon-context test: `touch data/ntfy-test.flag`; the next tick sends one
    # forced test notice and removes the flag.
    _flag = os.path.join(os.path.dirname(os.path.abspath(__file__)), "data", "ntfy-test.flag")
    if os.path.exists(_flag):
        try:
            os.remove(_flag)
        except OSError:
            pass
        test_notify = True
    now_str = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    now = time.time()
    checks = []
    tick = {}
    state = load_state()
    prev_levels = state.get("levels", {})
    notify_log = []

    # 1. producer liveness (status + vote-buffer marginals, derived span).
    try:
        rc, prod = remote(D2, "tail -c 4000000 ~/bean/leios/node.log "
                              "| grep -a -F -e 'leios status' -e 'vote-buffer:' | tail -14")
        if rc != 0 or not prod:
            checks.append({"name": "producer", "level": w.WARN,
                           "msgs": ["producer fetch failed (retry next tick)"]})
        else:
            lvl, msgs = w.check_producer(prod, now=now)
            rows = w.parse_status_lines(prod)
            span = w.derive_span_min(prod, 7.0)
            cast_rate = w.marginal_cast_per_min(rows, span) if len(rows) >= 2 else 0.0
            seats, _ = w.our_seats_for_tick(prod)
            tick["seats"] = sorted(seats)
            buf_lvl, buf_msgs = w.check_vote_buffer(prod)
            if buf_lvl > 0 or "reclaimed" in " ".join(buf_msgs):
                lvl = max(lvl, buf_lvl)
                msgs = msgs + buf_msgs
            checks.append({"name": "producer", "level": lvl, "msgs": msgs,
                           "cast_per_min": round(cast_rate, 1)})
    except Exception as e:  # noqa: BLE001 - one check never kills the tick
        print(f"check producer failed: {type(e).__name__}", flush=True)
        checks.append({"name": "producer", "level": w.WARN,
                       "msgs": ["check failed (see host logs)"]})

    # Bounded d5 tails (one ssh round trip each).
    rc_tip, tip = remote(D5, "tail -c 4000000 ~/leios-ref/node.log "
                             "| grep -a -F 'AddedToCurrentChain' | tail -60")
    if rc_tip != 0:
        tip = ""
    rc_eb, eb = remote(D5, "tail -c 60000000 ~/leios-ref/node.log "
                           "| grep -a -F 'LeiosBlockAnnouncement' | tail -12000 "
                           "| grep -a -o -E '20[0-9-]*T[0-9:.]+Z'", timeout=150)
    if rc_eb != 0:
        eb = ""
    rc_cert, cert = remote(D5, "tail -c 20000000 ~/leios-ref/node.log "
                               "| grep -a -F 'LeiosCertified' | tail -2000")
    if rc_cert != 0:
        cert = ""
    rc_acq, acq = remote(D5, "tail -c 30000000 ~/leios-ref/node.log "
                             "| grep -a -F 'LeiosVoteAcquired' | tail -30000")
    if rc_acq != 0:
        acq = ""

    blk = block_times(tip)
    ebs = eb_times(eb)
    chain_ok = bool(blk) and (now - blk[-1] <= 300)

    def add(name, fn):
        try:
            lvl, msgs = fn()
        except Exception as e:  # noqa: BLE001
            print(f"check {name} failed: {type(e).__name__}", flush=True)
            lvl, msgs = w.WARN, ["check failed (see host logs)"]
        checks.append({"name": name, "level": lvl, "msgs": msgs})

    # 2. Leios stall: EB announcements vs chain tips (block-based).
    def leios_stall():
        if not tip and not eb:
            return w.WARN, ["observer fetch failed (retry next tick)"]
        return w.check_leios_stall(ebs, blk, now)
    add("leios-stall", leios_stall)

    # 3. EB certification rate vs chain motion.
    def eb_cert():
        if not cert and not tip:
            return 0, ["note: no cert tail this tick (check off)"]
        return w.check_eb_cert(cert if cert else "no cert lines yet",
                               chain_ok=chain_ok)
    add("eb-cert", eb_cert)

    # Network vote rate for the relay denominator (never our own cast).
    network_per_s = acq_rate_per_s(acq) if acq else None
    try:
        with open(BASELINE) as f:
            baseline_ready = bool(json.load(f).get("ready", False))
    except (OSError, ValueError):
        baseline_ready = False

    # 4. relay amplification per machine from the local relay log tail.
    relay_last_seen = {}
    try:
        with open(RELAY_LOG, "rb") as f:
            f.seek(0, os.SEEK_END)
            size = f.tell()
            f.seek(max(0, size - 8000000))
            tail = f.read().decode("utf-8", "replace")
    except OSError:
        tail = ""
        checks.append({"name": "relay", "level": w.WARN,
                       "msgs": ["relay log unreadable (see host logs)"]})
    if tail:
        per_mach = {}
        for line in tail.splitlines():
            if not w.HEARTBEAT_RE.search(line):
                continue
            mc = MACH.search(line)
            if not mc:
                continue
            per_mach.setdefault(mc.group(1), []).append(line)
        for mach, lines in sorted(per_mach.items()):
            for line in reversed(lines):
                m = w.TS_RE.search(line)
                if m:
                    try:
                        relay_last_seen[mach] = w.ts_epoch(m.group(1))
                        break
                    except ValueError:
                        continue
        if not per_mach:
            checks.append({"name": "relay", "level": w.WARN,
                           "msgs": ["no heartbeat lines in relay tail"]})
        for mach, lines in sorted(per_mach.items()):
            if len(lines) < 2:
                continue
            window = "\n".join(lines[-25:])
            lvl, msgs = w.check_relay_amplification(
                window, network_per_s=network_per_s,
                baseline_ready=baseline_ready)
            try:
                prev_streak = state.get("storm_streak", {}).get(mach, 0)
                new_streak, storm_lvl, storm_msgs = w.update_storm_streak(
                    prev_streak, window, network_per_s=network_per_s)
                state.setdefault("storm_streak", {})[mach] = new_streak
                lvl = max(lvl, storm_lvl)
                msgs = msgs + storm_msgs
            except Exception as e:  # noqa: BLE001 - one check never kills the tick
                print(f"storm streak {mach} failed: {type(e).__name__}",
                      flush=True)
            checks.append({"name": f"relay/{mach}", "level": lvl, "msgs": msgs})
    try:
        plvl, pmsgs = w.check_relay_presence(relay_last_seen, now)
    except Exception as e:  # noqa: BLE001
        print(f"check relay-presence failed: {type(e).__name__}", flush=True)
        plvl, pmsgs = w.WARN, ["check failed (see host logs)"]
    checks.append({"name": "relay-presence", "level": plvl, "msgs": pmsgs})

    # 5. inclusion proxy: 48 h dashboard history when usable, else the tail.
    def inclusion():
        hist = ""
        try:
            with open(D5TSV, "rb") as f:
                f.seek(0, os.SEEK_END)
                size = f.tell()
                f.seek(max(0, size - 4000000))
                hist = f.read().decode("utf-8", "replace")
        except OSError:
            hist = ""
        vrows = [ln for ln in hist.splitlines() if ln.startswith("V\t")]
        seats = set(tick["seats"]) if tick.get("seats") else None
        if len(vrows) >= 100:
            lvl, msgs = w.check_inclusion("\n".join(vrows[-20000:]),
                                          our_seats=seats)
            return lvl, msgs[-4:] + [f"({len(msgs)} hourly buckets)"] if msgs else (lvl, msgs)
        if not acq:
            return w.WARN, ["observer fetch failed (retry next tick)"]
        lvl, msgs = w.check_inclusion(acq, our_seats=seats)
        return lvl, msgs[-4:] + [f"({len(msgs)} hourly buckets)"] if msgs else (lvl, msgs)
    add("inclusion", inclusion)

    # 9. EB tx store survivor growth + free space (darwin-2, one ssh trip).
    add("ebtx-store", lambda: ebtx_store_check(now))

    # Transitions-only alerts log + ntfy (never the topic in either).
    # A failed send holds the pre-transition level pending so the next tick
    # retries; the retry suppresses the duplicate alerts-log line. The
    # alert-route check itself is panel-only (never notified).
    cur_levels = {c["name"]: c["level"] for c in checks}
    names = ["OK", "WARN", "ALERT"]
    pending = state.setdefault("notify_pending", {})
    route_notes = []
    for c in checks:
        prev = pending.get(c["name"], prev_levels.get(c["name"]))
        if prev == c["level"] and pop_reverted_pending(
                pending, c["name"], c["level"]):
            notify_log.append(f"{c['name']}=resolved before send")
        if prev != c["level"]:
            first = c["name"] not in pending
            if first:
                rotate_alerts()
                try:
                    with open(ALERTS, "a") as f:
                        f.write(json.dumps({"at": now_str, "check": c["name"],
                                            "prev": names[prev] if prev in (0, 1, 2) else None,
                                            "level": names[c["level"]]}) + "\n")
                except OSError as e:
                    print(f"alerts-log write failed: {type(e).__name__}", flush=True)
            summary = next((m for m in c["msgs"]
                            if not m.startswith(("note:", "info:"))),
                           c["msgs"][0] if c["msgs"] else c["name"])
            tag = maybe_notify(state, c["name"], prev, c["level"],
                               summary, now)
            notify_log.append(f"{c['name']}={tag}")
            if note_notify_result(pending, c["name"], prev, tag):
                route_notes.append(f"{c['name']} ({tag})")
    checks.append(alert_route_check(pending, route_notes))
    if test_notify:
        tag = maybe_notify(state, "watchdog-test", 0, 1,
                           "forced test (aggregates only)", now, force=True)
        notify_log.append(f"watchdog-test={tag}")
        print(f"ntfy test: watchdog-test={tag}", flush=True)
    # Snapshot last, so the alert-route check and its WARN are visible.
    overall = max([c["level"] for c in checks] + [0])
    snap = {"generated_at": now_str, "overall": overall, "checks": checks,
            "network_per_s": round(network_per_s, 2) if network_per_s else None,
            "baseline_ready": baseline_ready}
    try:
        tmp = SNAP + ".tmp"
        with open(tmp, "w") as f:
            json.dump(snap, f)
        os.replace(tmp, SNAP)
    except OSError as e:
        print(f"snapshot write failed: {type(e).__name__}", flush=True)
    state["levels"] = cur_levels
    save_state(state)
    print(json.dumps({"at": now_str, "overall": overall,
                      "checks": [(c["name"], c["level"]) for c in checks],
                      "notify": notify_log}), flush=True)
    return 0


def self_test():
    """Fixture self-test of the alert send path (no network, no remotes).

    Patches `urllib.request.urlopen` with scripted fixtures and drives
    `ntfy_send` / `maybe_notify` / `note_notify_result` / `alert_route_check`
    through success, HTTP-error, connection-error, and missing-topic cases,
    including the next-tick retry contract. Returns 0 on green.
    """
    import tempfile
    import urllib.error
    from unittest import mock
    global NTFY_TOPIC_FILE
    passed, total = 0, 0

    def check(name, cond):
        nonlocal passed, total
        total += 1
        print(("ok" if cond else "FAIL") + f" self-test {name}", flush=True)
        if cond:
            passed += 1

    real_topic_file = NTFY_TOPIC_FILE
    tmpd = tempfile.mkdtemp(prefix="vote-watch-selftest-")
    NTFY_TOPIC_FILE = os.path.join(tmpd, "ntfy-topic")
    with open(NTFY_TOPIC_FILE, "w") as f:
        f.write("fixture-topic-123\n")

    class Resp200:
        status = 200

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    def fresh_state():
        return {"levels": {}, "notify_at": {}, "notify_hours": [],
                "storm_streak": {}, "notify_pending": {}}

    try:
        # 1. success path, in-process (no subprocess).
        with mock.patch("urllib.request.urlopen", return_value=Resp200()):
            check("send-success", ntfy_send("c", "ALERT", "s") == (True, "http-200"))
        # 2. HTTP error is a failed send with a static (topic-free) token.
        err500 = urllib.error.HTTPError("https://ntfy.sh/x", 500, "boom", {}, None)
        with mock.patch("urllib.request.urlopen", side_effect=err500):
            check("send-http-error", ntfy_send("c", "WARN", "s") == (False, "http-500"))
        # 3. connection error likewise, exception class only.
        with mock.patch("urllib.request.urlopen",
                        side_effect=urllib.error.URLError("refused")):
            check("send-conn-error",
                  ntfy_send("c", "ALERT", "s") == (False, "err-URLError"))
        # 4. missing topic file.
        NTFY_TOPIC_FILE = os.path.join(tmpd, "no-such-file")
        check("send-no-topic", ntfy_send("c", "ALERT", "s") == (False, "no-topic-file"))
        NTFY_TOPIC_FILE = os.path.join(tmpd, "ntfy-topic")
        # 5. transition OK->ALERT sends, records cooldown + hour tokens.
        st = fresh_state()
        with mock.patch("urllib.request.urlopen", return_value=Resp200()):
            tag = maybe_notify(st, "producer", 0, 2, "storm", 2000.0)
        check("notify-transition-sends", tag == "sent-http-200"
              and st["notify_at"].get("producer") == 2000.0
              and st["notify_hours"] == [2000.0])
        # 6. failed send: pending holds the pre-transition level, check is WARN.
        st = fresh_state()
        with mock.patch("urllib.request.urlopen",
                        side_effect=urllib.error.URLError("down")):
            tag = maybe_notify(st, "producer", 0, 2, "storm", 2000.0)
        pend = {}
        check("notify-failure-tag", tag == "failed-err-URLError")
        check("failure-holds-pending",
              note_notify_result(pend, "producer", 0, tag) is True
              and pend == {"producer": 0})
        chk = alert_route_check(pend, ["producer (failed-err-URLError)"])
        check("failure-panel-warn",
              chk["name"] == "alert-route" and chk["level"] == w.WARN
              and "retry next tick" in chk["msgs"][0]
              and "ntfy.sh" not in chk["msgs"][0]
              and "fixture-topic" not in chk["msgs"][0])
        # 7. retry next tick: pending level still differs, transition re-fires,
        #    success clears it and the check drops to OK.
        st = fresh_state()
        eff_prev = pend.get("producer", st["levels"].get("producer"))
        check("retry-transition-still-open", eff_prev == 0)
        with mock.patch("urllib.request.urlopen", return_value=Resp200()):
            tag2 = maybe_notify(st, "producer", eff_prev, 2, "storm", 2300.0)
        check("retry-send-clears",
              tag2 == "sent-http-200"
              and note_notify_result(pend, "producer", eff_prev, tag2) is False
              and pend == {})
        chk2 = alert_route_check(pend, [])
        check("recovery-panel-ok",
              chk2["name"] == "alert-route" and chk2["level"] == 0)
        # 8. cooldown/rate-cap on a transition is still unsent (W1): the
        #    pending hold stays, it is not cleared; the retry re-fires
        #    once the throttle passes. Non-transition stays quiet.
        st = fresh_state()
        st["notify_at"]["producer"] = 3000.0
        with mock.patch("urllib.request.urlopen", return_value=Resp200()):
            tag3 = maybe_notify(st, "producer", 2, 0, "back", 3100.0)
        pend3 = {}
        check("cooldown-keeps-pending",
              tag3 == "cooldown"
              and note_notify_result(pend3, "producer", 2, tag3) is True
              and pend3 == {"producer": 2})
        with mock.patch("urllib.request.urlopen", return_value=Resp200()):
            tag4 = maybe_notify(st, "producer", pend3["producer"], 0,
                                "back", 4900.0)
        check("cooldown-retry-sends",
              tag4 == "sent-http-200"
              and note_notify_result(pend3, "producer", 2, tag4) is False
              and pend3 == {})
        st = fresh_state()
        st["notify_hours"] = [5000.0] * NOTIFY_MAX_PER_HOUR
        tag5 = maybe_notify(st, "relay", 0, 2, "storm", 5100.0)
        pend5 = {}
        check("rate-cap-keeps-pending",
              tag5 == "rate-cap"
              and note_notify_result(pend5, "relay", 0, tag5) is True
              and pend5 == {"relay": 0})
        check("no-transition-quiet",
              maybe_notify(fresh_state(), "relay", 0, 0, "same", 4000.0)
              == "no-transition")
        # 9. revert before send (W1): fail -> pending -> level back to the
        #    pre-transition value -> hold pops ("resolved before send") and
        #    the alert-route check is OK again; a still-diverged level
        #    keeps the hold.
        pend4 = {"producer": 0}
        check("revert-pops-pending",
              pop_reverted_pending(pend4, "producer", 0) is True
              and pend4 == {})
        chk4 = alert_route_check(pend4, [])
        check("revert-panel-ok",
              chk4["name"] == "alert-route" and chk4["level"] == 0)
        pend6 = {"producer": 0}
        check("diverged-keeps-pending",
              pop_reverted_pending(pend6, "producer", 2) is False
              and pend6 == {"producer": 0})
        # 10. ebtx_sample: probe parsing, TSV append + 14-day prune, failures.
        global EBTX_TSV, remote
        real_tsv, real_remote = EBTX_TSV, remote
        EBTX_TSV = os.path.join(tmpd, "ebtx.tsv")
        try:
            check("ebtx-parse-ok", parse_ebtx_probe(0, "100\n50\n1\n999\n")
                  == (150, 1, 999))
            check("ebtx-parse-nodrain", parse_ebtx_probe(0, "100\n0\n0\n999\n")
                  == (100, 0, 999))
            check("ebtx-parse-rc", parse_ebtx_probe(1, "1 0 0 9") is None)
            check("ebtx-parse-missing-file", parse_ebtx_probe(0, "0 0 9") is None)
            check("ebtx-parse-nonint", parse_ebtx_probe(0, "x 0 0 9") is None)
            check("ebtx-parse-zero-store", parse_ebtx_probe(0, "0 0 0 9") is None)
            check("ebtx-parse-negative", parse_ebtx_probe(0, "1 0 0 -9") is None)
            now_t = 2_000_000_000.0
            with open(EBTX_TSV, "w") as f:
                f.write(f"{int(now_t - 15 * 86400)}\t1\t0\t1\n"
                        f"{int(now_t - 86400)}\t2\t0\t2\nbad\n")
            remote = lambda host, inner, timeout=120: (0, "100\n50\n1\n999\n")
            check("ebtx-sample-records", ebtx_sample(now_t) is True)
            with open(EBTX_TSV) as f:
                rows = f.read().splitlines()
            check("ebtx-sample-prune-append",
                  rows == [f"{int(now_t - 86400)}\t2\t0\t2",
                           f"{int(now_t)}\t150\t1\t999"])
            remote = lambda host, inner, timeout=120: (255, "")
            check("ebtx-sample-ssh-fail", ebtx_sample(now_t + 1) is False)
            with open(EBTX_TSV) as f:
                check("ebtx-fail-writes-nothing", len(f.read().splitlines()) == 2)
            seen = []
            remote = lambda host, inner, timeout=120: (seen.append(inner)
                                                       or (0, "1\n0\n0\n9\n"))
            ebtx_sample(now_t + 2)
            check("ebtx-cmd-bounded-and-quoted",
                  'stat -f %z "$p"' in seen[0] and "df -k" in seen[0]
                  and '"$HOME"/' in seen[0])
            # 30-min ssh-failure silence rule.
            with open(EBTX_TSV, "w") as f:
                f.write(f"{int(now_t - 600)}\t150\t0\t999\n")
            remote = lambda host, inner, timeout=120: (255, "")
            lvl, msgs = ebtx_store_check(now_t)
            check("ebtx-fail-within-30min-silent",
                  "fetch failed" not in " ".join(msgs))
            lvl, msgs = ebtx_store_check(now_t + 1300)
            check("ebtx-fail-after-30min-warns",
                  lvl >= w.WARN and msgs[0].startswith("eb-txs fetch failed"))
            os.remove(EBTX_TSV)
            lvl, msgs = ebtx_store_check(now_t)
            check("ebtx-fail-no-history-warns",
                  lvl >= w.WARN and msgs[0].startswith("eb-txs fetch failed"))
            # Probe order: .drain is stat'ed before .dat.
            remote = lambda host, inner, timeout=120: (seen.append(inner)
                                                       or (0, "1\n0\n0\n9\n"))
            seen.clear()
            ebtx_sample(now_t)
            check("ebtx-drain-stat-before-dat",
                  seen[0].index('stat -f %z "$p.drain"')
                  < seen[0].index('stat -f %z "$p" '))
        finally:
            EBTX_TSV, remote = real_tsv, real_remote
    finally:
        NTFY_TOPIC_FILE = real_topic_file
    print(f"self-test: {passed}/{total} ok", flush=True)
    return 0 if passed == total else 1


def main(argv=None):
    # argv=None keeps the in-serve daemon thread working: it calls
    # main() bare (pre-r2 serve.py loop) and picks up --test-notify only
    # from an explicit CLI invocation.
    args = argv if argv is not None else sys.argv
    if "--self-test" in args:
        return self_test()
    return run_tick(test_notify="--test-notify" in args)


if __name__ == "__main__":
    sys.exit(main(sys.argv))
