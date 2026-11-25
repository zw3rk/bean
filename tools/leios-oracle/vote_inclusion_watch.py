#!/usr/bin/env python3
"""Off-box Leios vote-delivery watcher (runs on darwin-1, read-only SSH).

Checks, from bounded log tails (never whole files):
  1. producer liveness: marginal votes-cast rate + skip deltas + pulse-age
  2. freeze: d5 tip-slot progression and producer pulse-age
  3. inclusion proxy: our-seat VoteAcquired share per hour on darwin-5
  4. relay amplification: marginal admitted/s vs producer served/s per relay
     (ALERT ratio > 3 sustained 10 min), lagged/s > 0 sustained
  5. on-chain ground truth: our-seat share of cert voter sets per hour
     (feeds the Part A decode; TSV rows `hour rb n_voters n_ours`)

Exit codes: 0 ok, 1 WARN, 2 ALERT. Thresholds from MEASURE 2026-11-25
(block-2 arm: cast ~48/min steady, ours share 11-15%/h, pulse-age ~0ms)
and the 2026-11-25 vote-echo storm (storm: admitted ~6k/s vs served ~1/s;
healthy post-fix: drop 0, lagged 0).

Usage:
  vote_inclusion_watch.py [--self-test] [--producer CMD_TMPL] [--d5 CMD_TMPL]
Commands print log tails to stdout; '{slot}' is unused (kept for tip query).
"""

import re
import subprocess
import sys

WARN = 1
ALERT = 2


def ts_epoch(s):
    """ISO-8601 with any fractional precision (and trailing Z) -> epoch seconds."""
    import datetime as _dt
    s = s.replace("Z", "+00:00")
    m = re.match(r"(.*\.)(\d+)(.*)", s)
    if m:
        s = m.group(1) + m.group(2)[:6].ljust(6, "0") + m.group(3)
    return _dt.datetime.fromisoformat(s).timestamp()

# Seats of our 20 pools for the current epoch (from our own cast lines;
# seat 12 belongs to another pool this epoch and is excluded).
OUR_SEATS = set(list(range(13, 32)) + [147])

STATUS_RE = re.compile(r"votes cast=(\d+)")
SKIPS_RE = re.compile(
    r"vote-skips: tip-not-announcer=(\d+) no-closure=(\d+) window-missed=(\d+)"
)
PULSE_RE = re.compile(r"pulse-age=(\d+)ms")
VOTEACQ_RE = re.compile(r'"at":"([^"]+)".*?"voterId":(\d+)')
TIP_RE = re.compile(r'"slot":\s*(\d+)')
# Relay heartbeat: `... [relay leios] ... leios votes in= admitted= out= drop=
# lagged= subs=` (cumulative counters; always use marginals between samples).
HEARTBEAT_RE = re.compile(
    r"leios votes in=(\d+) admitted=(\d+) out=(\d+) drop=(\d+) lagged=(\d+) subs=(\d+)"
)
# Relay vote-buffer status (post 7a8cb7772): `vote-buffer: received= admitted=
# dropped= laggedOut= reclaimed= served= ...`.
VOTEBUF_RE = re.compile(
    r"vote-buffer: received=(\d+) admitted=(\d+) dropped=(\d+) laggedOut=(\d+) reclaimed=(\d+)"
)

# Amplification alarm: marginal admitted/s divided by the producer's served
# votes/s over the same window. The 2026-11-25 storm ran admitted ~6k/s
# against ~1/s served (ratio ~10^3); the healthy post-fix landing relay
# reads drop 0 / lagged 0. Calibrate RATIO_ALERT against the first 48 h of
# post-fix baseline (re-offers inflate `in`); the shipped default is 3.
RATIO_ALERT = 3.0
RATIO_WINDOW_MIN = 10.0
# Floor rates: post-fix relays show a benign trickle (lagged advancing ~1 per
# 10 min as occasional slow subscribers snap forward). Firing on any epsilon
# would page forever, so lagged ALERTs need > 0.5/s sustained (storm: 60/s)
# and drop WARNs need > 0.5/s (storm: ~6k/s). Smaller deltas are reported as
# info only.
LAGGED_ALERT_PER_S = 0.5
DROP_WARN_PER_S = 0.5


def run(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=120)
    return p.stdout


def parse_status_lines(text):
    """One row per status line: (cast, tip, noclosure, window, pulse|None).

    Newer builds omit the vote-skips/pulse-age trailer; those fields are
    None then and the skip/pulse sub-checks are skipped (said so in output).
    """
    out = []
    for line in text.splitlines():
        m = STATUS_RE.search(line)
        if not m:
            continue
        cast = int(m.group(1))
        sk = SKIPS_RE.search(line)
        pu = PULSE_RE.search(line)
        out.append((
            cast,
            int(sk.group(1)) if sk else None,
            int(sk.group(2)) if sk else None,
            int(sk.group(3)) if sk else None,
            int(pu.group(1)) if pu else None,
        ))
    return out


def marginal_cast_per_min(status_rows, span_min):
    if len(status_rows) < 2 or span_min <= 0:
        return 0.0
    return (status_rows[-1][0] - status_rows[0][0]) / span_min


def check_producer(status_text, span_min=7.0):
    """Returns (level, messages). Level 0 ok."""
    rows = parse_status_lines(status_text)
    msgs = []
    level = 0
    if len(rows) < 2:
        return WARN, ["fewer than 2 status lines in window (restarting?)"]
    rate = marginal_cast_per_min(rows, span_min)
    if rate < 5.0:
        level = max(level, ALERT)
        msgs.append(f"cast rate {rate:.1f}/min < 5 (freeze, restart, or no-vote?)")
    if rows[-1][1] is not None and rows[0][1] is not None:
        for name, idx, thresh in (
            ("tip-not-announcer", 1, 20),
            ("no-closure", 2, 0),
            ("window-missed", 3, 0),
        ):
            d = rows[-1][idx] - rows[0][idx]
            if d > thresh:
                level = max(level, WARN)
                msgs.append(f"vote-skips {name} +{d} in window")
    else:
        msgs.append("note: no vote-skips trailer in this build (skip check off)")
    if rows[-1][4] is not None:
        if rows[-1][4] > 120_000:
            level = max(level, ALERT)
            msgs.append(f"pulse-age {rows[-1][4]}ms > 120s (stalled pulse)")
    else:
        msgs.append("note: no pulse-age in this build (pulse check off)")
    if not msgs or all(m.startswith("note:") for m in msgs):
        notes = [m for m in msgs]
        msgs = [f"ok: cast {rate:.1f}/min"] + notes
    return level, msgs


def check_freeze_d5_tip(tip_text, prev_slot=None):
    m = TIP_RE.search(tip_text)
    if not m:
        return WARN, ["no tip slot parsed"]
    slot = int(m.group(1))
    if prev_slot is not None and slot <= prev_slot:
        return ALERT, [f"d5 tip slot stalled at {slot}"]
    return 0, [f"d5 tip slot {slot} advancing"]


def ours_share_by_hour(voteacq_text):
    """Hour -> (total, ours). Hour key is the 'YYYY-MM-DDTHH' prefix."""
    per_hour = {}
    for line in voteacq_text.splitlines():
        m = VOTEACQ_RE.search(line)
        if not m:
            continue
        hour = m.group(1)[:13]
        seat = int(m.group(2))
        total, ours = per_hour.get(hour, (0, 0))
        total += 1
        if seat in OUR_SEATS:
            ours += 1
        per_hour[hour] = (total, ours)
    return per_hour


def check_inclusion(voteacq_text):
    per_hour = ours_share_by_hour(voteacq_text)
    if not per_hour:
        return WARN, ["no VoteAcquired lines in window"]
    msgs = []
    level = 0
    bad_hours = 0
    for hour in sorted(per_hour):
        total, ours = per_hour[hour]
        share = ours / total if total else 0.0
        msgs.append(f"{hour}: ours {ours}/{total} ({share:.1%})")
        if total >= 100 and share < 0.05:
            bad_hours += 1
        elif total >= 100 and share < 0.08:
            level = max(level, WARN)
    if bad_hours >= 2:
        level = ALERT
    elif bad_hours == 1:
        level = max(level, WARN)
    return level, msgs


def parse_heartbeat_lines(text):
    """One relay's heartbeat tail -> [(in, admitted, out, drop, lagged, subs)]."""
    out = []
    for line in text.splitlines():
        m = HEARTBEAT_RE.search(line)
        if m:
            out.append(tuple(int(g) for g in m.groups()))
    return out


def check_relay_amplification(heartbeat_text, span_min, served_per_min):
    """Marginal admitted/s vs the producer's served votes/s for one relay.

    served_per_min is the producer egress `votes-served` marginal over the
    same window. ALERT when admitted/served > RATIO_ALERT sustained over
    RATIO_WINDOW_MIN, or when lagged/s > 0 sustained (slow subscribers
    skipping whole batches — the storm's delivery-killer shape).
    Never divides cumulative counters; both sides are marginals.
    """
    rows = parse_heartbeat_lines(heartbeat_text)
    msgs = []
    level = 0
    if len(rows) < 2 or span_min <= 0:
        return WARN, ["fewer than 2 heartbeat lines in window"]
    secs = span_min * 60.0
    admitted_s = (rows[-1][1] - rows[0][1]) / secs
    drop_s = (rows[-1][3] - rows[0][3]) / secs
    lagged_s = (rows[-1][4] - rows[0][4]) / secs
    served_s = served_per_min / 60.0
    msgs.append(
        f"admitted {admitted_s:.1f}/s, drop {drop_s:.1f}/s, lagged {lagged_s:.2f}/s, "
        f"served {served_s:.2f}/s"
    )
    if served_s > 0 and span_min >= RATIO_WINDOW_MIN:
        ratio = admitted_s / served_s
        msgs.append(f"amplification ratio {ratio:.1f} (alert > {RATIO_ALERT})")
        if ratio > RATIO_ALERT:
            level = ALERT
            msgs.append(f"echo storm? admitted/served {ratio:.1f} > {RATIO_ALERT}")
    if lagged_s > LAGGED_ALERT_PER_S:
        level = max(level, ALERT)
        msgs.append(f"lagged {lagged_s:.2f}/s sustained (subscribers skipping batches)")
    elif lagged_s > 0:
        msgs.append(f"note: lagged trickle {lagged_s:.3f}/s (below {LAGGED_ALERT_PER_S}/s alert floor)")
    if drop_s > DROP_WARN_PER_S:
        level = max(level, WARN)
        msgs.append(f"drop {drop_s:.1f}/s sustained (ring pressure)")
    elif drop_s > 0:
        msgs.append(f"note: drop trickle {drop_s:.3f}/s (below {DROP_WARN_PER_S}/s warn floor)")
    if level == 0:
        msgs.append("ok: no amplification, no lag, no drop")
    return level, msgs


def check_freeze_window(tip_samples, cast_per_min):
    """Tip-slot stall with overlay-stall-signature awareness.

    tip_samples: [(epoch_seconds, slot)] oldest first. ALERT when the slot
    is unchanged for > 180 s. Downgraded to WARN when the producer cast
    rate is also ~0 (the known network-wide overlay-stall signature of
    11-25 10:30-11:30 and 19:2x, which self-resolves in 44-90 min):
    nothing is being produced anywhere, so the freeze is not ours.
    """
    if len(tip_samples) < 2:
        return WARN, ["fewer than 2 tip samples in window"]
    stalled_s = tip_samples[-1][0] - tip_samples[0][0]
    slot0 = tip_samples[0][1]
    if any(s != slot0 for _, s in tip_samples):
        return 0, [f"d5 tip slot advancing ({slot0} -> {tip_samples[-1][1]})"]
    if stalled_s <= 180:
        return 0, [f"d5 tip slot {slot0} unchanged {stalled_s:.0f}s (within 180s)"]
    if cast_per_min < 5.0:
        return WARN, [
            f"d5 tip slot stalled {stalled_s:.0f}s but cast {cast_per_min:.1f}/min "
            "(overlay-stall signature: network-wide, self-resolving)"
        ]
    return ALERT, [f"d5 tip slot stalled {stalled_s:.0f}s while casting — freeze?"]


def check_leios_stall(eb_times, block_times, now):
    """Leios-layer stall vs overlay stall vs healthy, from event times.

    eb_times: sorted epoch-seconds of EB announcements (d5
    LeiosBlockAnnouncement tail). block_times: sorted epoch-seconds of new
    chain tips (d5 AddedToCurrentChain tail). now: epoch seconds.
    Normal chain: a block every ~22 s, EB announcements ~94/min.
    ALERT when blocks advance but no EB was announced for > 600 s (a
    Leios-only stall — the 11-24 23.7 h freeze class, which a tip-slot
    check cannot see because slots advance on wall clock). WARN when
    neither blocks nor EBs move (network-wide overlay-stall signature,
    self-resolving). Otherwise ok.
    """
    last_eb = eb_times[-1] if eb_times else None
    last_blk = block_times[-1] if block_times else None
    if last_blk is None:
        return WARN, ["no block samples in window"]
    blk_age = max(0.0, now - last_blk)
    eb_age = max(0.0, now - last_eb) if last_eb is not None else float("inf")
    eb_age_s = "none in sampled tail" if eb_age == float("inf") else f"{eb_age:.0f}s ago"
    if blk_age <= 300:
        if eb_age > 600:
            return ALERT, [
                f"Leios stall: chain moving (last block {blk_age:.0f}s ago) "
                f"but no EB announced for {eb_age_s}"
            ]
        return 0, [f"chain + EBs flowing (last EB {eb_age_s})"]
    if eb_age > 600:
        return WARN, [
            f"overlay-stall signature: no block for {blk_age:.0f}s, "
            f"no EB for {eb_age_s} (network-wide, self-resolving?)"
        ]
    return ALERT, [f"chain stalled: no block for {blk_age:.0f}s (EBs {eb_age_s})"]


def check_onchain_inclusion(tsv_text):
    """Ground-truth check over Part A decode rows: `hour rb n_voters n_ours`.

    `hour` is a `YYYY-MM-DDTHH` prefix, `rb` the endorsed-RB hash, n_voters
    the cert voter-set size, n_ours our seats in it. Healthy: our seats in
    ~every certified EB at ~10% weight. ALERT when 2+ consecutive hours show
    our-cert share < 5% (volume >= 10 certs/h); WARN on one bad hour.
    The TSV producer (KleioScan/on-chain cert decode cron) is an action item
    in the postmortem; this function is the continuous consumer.
    """
    per_hour = {}
    for line in tsv_text.splitlines():
        parts = line.split()
        if len(parts) != 4:
            continue
        hour, n_ours = parts[0], int(parts[3])
        certs, ours = per_hour.get(hour, (0, 0))
        per_hour[hour] = (certs + 1, ours + n_ours)
    if not per_hour:
        return WARN, ["no on-chain cert rows in window"]
    msgs = []
    level = 0
    bad_hours = 0
    for hour in sorted(per_hour):
        certs, ours = per_hour[hour]
        share = ours / certs / 20.0 if certs else 0.0  # ours per cert vs 20 seats
        msgs.append(f"{hour}: ours in {ours}/{certs} certs ({share:.1%} of seats)")
        if certs >= 10 and share < 0.05:
            bad_hours += 1
        elif certs >= 10 and share < 0.08:
            level = max(level, WARN)
    if bad_hours >= 2:
        level = ALERT
    elif bad_hours == 1:
        level = max(level, WARN)
    return level, msgs


SELF_TEST_STATUS = """\
2026-11-25T13:44:27Z leios: EBs forged=21 received=550 | votes cast=10000 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=0ms
2026-11-25T13:51:28Z leios: EBs forged=22 received=566 | votes cast=10340 received=66439 | vote-skips: tip-not-announcer=43 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=0ms
"""

SELF_TEST_FROZEN = """\
2026-11-25T13:44:27Z leios: EBs forged=21 received=550 | votes cast=10000 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=200000ms
2026-11-25T13:51:28Z leios: EBs forged=21 received=550 | votes cast=10001 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=200000ms
"""


SELF_TEST_STORM_HB = """\
2026-11-25T20:50:00Z 💓 [relay leios] leios votes in=1000000 admitted=900000 out=900000 drop=900000 lagged=10000 subs=12
2026-11-25T21:00:00Z 💓 [relay leios] leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=12
"""

SELF_TEST_HEALTHY_HB = """\
2026-11-25T22:00:00Z 💓 [relay leios] leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=6
2026-11-25T22:10:00Z 💓 [relay leios] leios votes in=5200360 admitted=4500360 out=4500360 drop=4500000 lagged=46000 subs=6
"""

SELF_TEST_LAGGED_HB = """\
2026-11-25T20:50:00Z 💓 [relay leios] leios votes in=1000000 admitted=900000 out=900000 drop=900000 lagged=10000 subs=12
2026-11-25T21:00:00Z 💓 [relay leios] leios votes in=1000600 admitted=900060 out=900060 drop=900000 lagged=10600 subs=12
"""

SELF_TEST_TRICKLE_HB = """\
2026-11-25T22:00:00Z 💓 [relay leios] leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=6
2026-11-25T22:10:00Z 💓 [relay leios] leios votes in=5200360 admitted=4500360 out=4500360 drop=4500001 lagged=46001 subs=6
"""

SELF_TEST_NEWFMT_STATUS = """\
2026-11-25T22:19:19Z leios status (periodic) — leios: EBs forged=24 received=681 | RBs announced=698 | votes cast=12440 received=84448 (unknown-rb=12) | certs ready=0 | best-tally=none | live-tallies: resolved=0 dropped-unrecoverable=0 invalid=0
2026-11-25T22:20:19Z leios status (periodic) — leios: EBs forged=24 received=681 | RBs announced=698 | votes cast=12780 received=84800 (unknown-rb=12) | certs ready=0 | best-tally=none | live-tallies: resolved=0 dropped-unrecoverable=0 invalid=0
"""


def self_test():
    failures = []
    lvl, msgs = check_producer(SELF_TEST_STATUS)
    if lvl != 0:
        failures.append(f"healthy fixture should be ok: {msgs}")
    lvl, msgs = check_producer(SELF_TEST_FROZEN)
    if lvl != ALERT:
        failures.append(f"frozen fixture should ALERT: {msgs}")
    if "cast rate" not in " ".join(msgs):
        failures.append(f"frozen fixture should name cast rate: {msgs}")
    lvl, msgs = check_freeze_d5_tip('{"slot": 3333270}', prev_slot=3333270)
    if lvl != ALERT:
        failures.append("stalled tip should ALERT")
    lvl, msgs = check_freeze_d5_tip('{"slot": 3333271}', prev_slot=3333270)
    if lvl != 0:
        failures.append("advancing tip should be ok")
    lines = []
    for i in range(200):
        seat = 13 if i < 6 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    if lvl != WARN:
        failures.append(f"3% ours share for one hour should WARN: {msgs}")
    lines = []
    for i in range(200):
        seat = 13 if i < 6 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i:02d}Z","voterId":{seat}}}')
        lines.append(f'{{"at":"2026-11-25T14:00:{i:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    if lvl != ALERT:
        failures.append(f"3% ours share for two hours should ALERT: {msgs}")
    lines = []
    for i in range(200):
        seat = 13 if i < 26 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    if lvl != 0:
        failures.append(f"13% ours share should be ok: {msgs}")
    # Relay amplification: pre-21:07Z storm window replays positive
    # (coordinator-measured: admitted ~6k/s vs served ~1/s, lagged ~60/s).
    lvl, msgs = check_relay_amplification(SELF_TEST_STORM_HB, 10.0, 60.0)
    if lvl != ALERT:
        failures.append(f"storm heartbeat should ALERT: {msgs}")
    if "amplification" not in " ".join(msgs) or "lagged" not in " ".join(msgs):
        failures.append(f"storm heartbeat should name ratio+lag: {msgs}")
    # Healthy post-fix shape: admitted tracks served, drop/lagged flat.
    lvl, msgs = check_relay_amplification(SELF_TEST_HEALTHY_HB, 10.0, 36.0)
    if lvl != 0:
        failures.append(f"healthy heartbeat should be ok: {msgs}")
    # Lagged-only window: ratio fine but subscribers skipping batches.
    lvl, msgs = check_relay_amplification(SELF_TEST_LAGGED_HB, 10.0, 60.0)
    if lvl != ALERT or "lagged" not in " ".join(msgs):
        failures.append(f"lagged heartbeat should ALERT on lag: {msgs}")
    # Benign post-fix trickle (lagged +1, drop +1 over 10 min) stays green.
    lvl, msgs = check_relay_amplification(SELF_TEST_TRICKLE_HB, 10.0, 36.0)
    if lvl != 0:
        failures.append(f"trickle heartbeat should be ok: {msgs}")
    # Current build format (no vote-skips/pulse-age trailer) still rates casts.
    lvl, msgs = check_producer(SELF_TEST_NEWFMT_STATUS, span_min=1.0)
    if lvl != 0:
        failures.append(f"new-format status should be ok: {msgs}")
    if "no vote-skips trailer" not in " ".join(msgs):
        failures.append(f"new-format status should say the trailer is off: {msgs}")
    # Freeze: 11-24 replay (tip dead 23.7 h while casting) must ALERT.
    lvl, msgs = check_freeze_window([(0, 3330000), (85320, 3330000)], 48.0)
    if lvl != ALERT:
        failures.append(f"freeze-while-casting should ALERT: {msgs}")
    # Overlay-stall signature (tip dead, nothing cast anywhere) is WARN.
    lvl, msgs = check_freeze_window([(0, 3331000), (3600, 3331000)], 0.0)
    if lvl != WARN:
        failures.append(f"overlay-stall signature should WARN: {msgs}")
    lvl, msgs = check_freeze_window([(0, 3331000), (600, 3331270)], 48.0)
    if lvl != 0:
        failures.append(f"advancing tip window should be ok: {msgs}")
    # Leios-stall fixtures: 11-25 22:05-style stall replays positive.
    now = 1000000.0
    eb = [now - 3000 + i for i in range(600)]          # EBs until 2400s ago
    blk = [now - 60 + i * 22 for i in range(-50, 1)]  # blocks still flowing
    lvl, msgs = check_leios_stall(eb, blk, now)
    if lvl != ALERT or "Leios stall" not in " ".join(msgs):
        failures.append(f"Leios stall should ALERT: {msgs}")
    eb2 = [now - 60 + i for i in range(-600, 1)]
    lvl, _msgs = check_leios_stall(eb2, blk, now)
    if lvl != 0:
        failures.append(f"flowing chain+EBs should be ok: {_msgs}")
    old = [now - 4000 + i * 22 for i in range(-50, 1)]
    lvl, msgs = check_leios_stall(eb, old, now)
    if lvl != WARN or "overlay" not in " ".join(msgs):
        failures.append(f"dead chain+EBs should WARN overlay: {msgs}")
    # On-chain ground truth: healthy week ok, one bad hour WARN, two ALERT.
    rows = [f"2026-11-20T{h:02d} rb{i:04x} 150 2" for h in range(8, 12) for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    if lvl != 0:
        failures.append(f"healthy on-chain week should be ok: {_msgs}")
    rows = [f"2026-11-25T13 rb{i:04x} 150 1" for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    if lvl != WARN:
        failures.append(f"one bad on-chain hour should WARN: {_msgs}")
    rows = [f"2026-11-25T{h:02d} rb{i:04x} 150 0" for h in (13, 14) for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    if lvl != ALERT:
        failures.append(f"two empty on-chain hours should ALERT: {_msgs}")
    if failures:
        print("SELF-TEST FAIL:")
        for f in failures:
            print(" -", f)
        return 1
    print("SELF-TEST ok (20 fixture checks)")
    return 0


def main(argv):
    if "--self-test" in argv:
        return self_test()
    print("live mode needs --producer/--d5 SSH commands; see runbook "
          "lode/runbooks/leios-vote-delivery-monitor.md")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
