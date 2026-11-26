#!/usr/bin/env python3
"""Off-box Leios vote-delivery watcher (runs on darwin-1, read-only SSH).

Checks, from bounded log tails (never whole files):
  1. producer liveness: marginal votes-cast rate + skip deltas + pulse-age
     + status-line staleness (dead/silent node) + our-seat set derivation
  2. freeze: d5 tip-slot progression and producer pulse-age
  3. inclusion proxy: our-seat VoteAcquired share per clock hour on darwin-5
     (accepts raw VoteAcquired tails AND the dashboard 48 h data/d5.tsv
     `V` rows); ALERT only on CONSECUTIVE bad hours
  4. relay amplification: marginal admitted/s vs NETWORK vote rate
     (d5 VoteAcquired/s, never our own cast rate) per relay
     (ALERT admitted/network > 3 sustained 10 min, baseline-gated),
     lagged/s > 0 sustained
  5. on-chain ground truth: our-seat share of cert voter sets per hour
     (feeds the Part A decode; TSV rows `hour rb n_voters n_ours`)
  6. vote-buffer wipes: producer `vote-buffer:` reclaimed/laggedOut marginals
     (any advance = whole-batch death)
  7. EB certification rate: d5 `LeiosCertified` flow vs chain motion
  8. relay presence: expected machine set present and fresh

Exit codes: 0 ok, 1 WARN, 2 ALERT. Thresholds from MEASURE 2026-11-25
(block-2 arm: cast ~48/min steady, ours share 11-15%/h, pulse-age ~0ms)
and the 2026-11-25 vote-echo storm (storm: admitted ~6k/s vs network ~5/s,
ratio ~10^3; landing relay post-fix: admitted ~= network, drop 0, lagged 0).

Spans are DERIVED from first/last log timestamps, never hardcoded: callers
may pass a fallback span used only when a window carries no timestamps.

Usage:
  vote_inclusion_watch.py [--self-test]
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


# Log timestamp, usually at line start (fly relay logs prefix an ANSI
# color code, so this is deliberately unanchored).
TS_RE = re.compile(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z)")


def line_times(text):
    """Epoch seconds of every timestamped line (in order)."""
    out = []
    for line in text.splitlines():
        m = TS_RE.search(line)
        if not m:
            continue
        try:
            out.append(ts_epoch(m.group(1)))
        except ValueError:
            pass
    return out


def derive_span_min(text, fallback_min):
    """Window span from first/last timestamps; fallback when timestamp-less."""
    t = line_times(text)
    if len(t) >= 2 and t[-1] > t[0]:
        return (t[-1] - t[0]) / 60.0
    return fallback_min


# Default seat set for our 20 pools (epoch of MEASURE; seat 12 belongs to
# another pool and is excluded). Per-tick derivation (our_seats_for_tick)
# overrides this whenever the status tail carries an own-vote-in-cert line.
OUR_SEATS = set(list(range(13, 32)) + [147])

STATUS_RE = re.compile(r"votes cast=(\d+)")
SKIPS_RE = re.compile(
    r"vote-skips: tip-not-announcer=(\d+) no-closure=(\d+) window-missed=(\d+)"
)
PULSE_RE = re.compile(r"pulse-age=(\d+)ms")
OWNVOTE_RE = re.compile(r"own-vote-in-cert\(seat:before/total\)=(.*)")
OWNVOTE_SEAT_RE = re.compile(r"(\d+):\d+/\d+")
VOTEACQ_RE = re.compile(r'"at":"([^"]+)".*?"voterId":(\d+)')
TIP_RE = re.compile(r'"slot":\s*(\d+)')
CERT_RE = re.compile(r"LeiosCertified")
# Relay heartbeat: `... [relay leios] ... leios votes in= admitted= out= drop=
# lagged= subs=` (cumulative counters; always use marginals between samples).
HEARTBEAT_RE = re.compile(
    r"leios votes in=(\d+) admitted=(\d+) out=(\d+) drop=(\d+) lagged=(\d+) subs=(\d+)"
)
# Producer vote-buffer status: `vote-buffer: received= admitted= dropped=
# laggedOut= reclaimed= served= ...` (cumulative; marginals only).
VOTEBUF_RE = re.compile(
    r"vote-buffer: received=(\d+) admitted=(\d+) dropped=(\d+) laggedOut=(\d+) reclaimed=(\d+)"
)

# Amplification alarm: marginal admitted/s divided by the NETWORK vote rate
# (d5 VoteAcquired/s over the same window). The 2026-11-25 storm ran admitted
# ~6k/s against a network ~5/s (ratio ~10^3); a healthy landing relay admits
# roughly the whole committee, so our own cast rate must NEVER be the
# denominator (it false-ALERTs at 5-8x forever, fra 00:12-01:09Z 11-26).
# RATIO_ALERT fires only with baseline_ready (48 h post-fix calibration
# recorded); before that a would-fire ratio is INFO, while lagged/drop
# floors fire immediately. RATIO_ALERT = 3.0 sustained over RATIO_WINDOW_MIN.
RATIO_ALERT = 3.0
RATIO_WINDOW_MIN = 10.0
# Floor rates: post-fix relays show a benign trickle (lagged advancing ~1 per
# 10 min as occasional slow subscribers snap forward). Firing on any epsilon
# would page forever, so lagged ALERTs need > 0.5/s sustained (storm: 60/s)
# and drop WARNs need > 0.5/s (storm: ~6k/s). Smaller deltas are reported as
# info only. A zero/near-zero network rate SKIPS the ratio (never divides).
LAGGED_ALERT_PER_S = 0.5
DROP_WARN_PER_S = 0.5
MIN_NETWORK_PER_S = 0.2

# Producer status is stale (dead/silent node, fail-closed) when the newest
# status line is older than this.
PRODUCER_STALE_S = 180.0
# Relay presence: a machine missing from the tail, or with no heartbeat for
# longer than this, is WARN (silent disappearance, never `continue`).
RELAY_STALE_S = 300.0
EXPECTED_RELAYS = ("fra", "iad", "gru", "sjc", "sin", "nrt")

# Inclusion tiers (consecutive clock hours with >=100 votes):
# WARN one bad hour (<8%) or one critical hour (<5%); ALERT two CONSECUTIVE
# critical hours. Non-consecutive critical hours stay WARN.
INCLUSION_MIN_VOTES = 100
INCLUSION_WARN_SHARE = 0.08
INCLUSION_ALERT_SHARE = 0.05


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


def parse_our_seats(status_text):
    """Our committee seats from the latest `own-vote-in-cert(seat:..)` trailer."""
    seats = set()
    for line in status_text.splitlines():
        m = OWNVOTE_RE.search(line)
        if m:
            for s in OWNVOTE_SEAT_RE.findall(m.group(1)):
                try:
                    seats.add(int(s))
                except ValueError:
                    pass
    return seats


def our_seats_for_tick(status_text):
    """(seats, warn|None): derived set, WARN string when <19 seats found.

    A missing trailer (older builds) keeps the default set with a note, so a
    format change alone never pages.
    """
    seats = parse_our_seats(status_text)
    if seats:
        if len(seats) >= 19:
            return seats, None
        return seats, f"only {len(seats)} of our seats in status line (<19)"
    return set(OUR_SEATS), None


def marginal_cast_per_min(status_rows, span_min):
    if len(status_rows) < 2 or span_min <= 0:
        return 0.0
    return (status_rows[-1][0] - status_rows[0][0]) / span_min


def check_producer(status_text, span_min=None, now=None):
    """Returns (level, messages). Level 0 ok.

    span_min is a fallback: the real span is derived from first/last log
    timestamps. Pass now=epoch seconds to fail CLOSED on a dead/silent node
    (ALERT when the newest status line is older than PRODUCER_STALE_S);
    now=None skips the staleness check (fixture use).
    """
    rows = parse_status_lines(status_text)
    msgs = []
    level = 0
    if len(rows) < 2:
        return WARN, ["fewer than 2 status lines in window (restarting?)"]
    span = derive_span_min(status_text, span_min if span_min else 7.0)
    rate = marginal_cast_per_min(rows, span)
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
    seats, seat_warn = our_seats_for_tick(status_text)
    if seat_warn is not None:
        level = max(level, WARN)
        msgs.append(seat_warn)
    elif len(seats) >= 19:
        msgs.append(f"note: {len(seats)} of our seats in status line")
    if now is not None:
        times = line_times(status_text)
        if times:
            age = now - times[-1]
            if age > PRODUCER_STALE_S:
                level = max(level, ALERT)
                msgs.append(
                    f"producer status stale {age:.0f}s "
                    f"(>{PRODUCER_STALE_S:.0f}s; node silent?)"
                )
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


def _hour_epoch(hour_key):
    """`YYYY-MM-DDTHH` -> epoch seconds of the hour start."""
    import datetime as _dt
    return _dt.datetime.strptime(hour_key, "%Y-%m-%dT%H").replace(
        tzinfo=_dt.timezone.utc).timestamp()


def ours_share_by_hour(voteacq_text, our_seats=None):
    """Hour -> (total, ours). Hour key is the 'YYYY-MM-DDTHH' prefix.

    Accepts raw `LeiosVoteAcquired` JSON tails AND dashboard 48 h
    `data/d5.tsv` `V` rows (`V\\tat\\trb\\tseat...`).
    """
    seats = our_seats if our_seats is not None else OUR_SEATS
    per_hour = {}
    for line in voteacq_text.splitlines():
        if line.startswith("V\t"):
            parts = line.split("\t")
            if len(parts) < 4:
                continue
            hour, seat_s = parts[1][:13], parts[3]
            try:
                seat = int(seat_s)
            except ValueError:
                continue
        else:
            m = VOTEACQ_RE.search(line)
            if not m:
                continue
            hour, seat = m.group(1)[:13], int(m.group(2))
        total, ours = per_hour.get(hour, (0, 0))
        total += 1
        if seat in seats:
            ours += 1
        per_hour[hour] = (total, ours)
    return per_hour


def check_inclusion(voteacq_text, our_seats=None):
    """Our-seat share per hour; ALERT only on CONSECUTIVE critical hours."""
    per_hour = ours_share_by_hour(voteacq_text, our_seats)
    if not per_hour:
        return WARN, ["no VoteAcquired lines in window"]
    msgs = []
    level = 0
    hours = sorted(per_hour)
    crit_streak = 0
    prev_epoch = None
    for hour in hours:
        total, ours = per_hour[hour]
        share = ours / total if total else 0.0
        msgs.append(f"{hour}: ours {ours}/{total} ({share:.1%})")
        try:
            epoch = _hour_epoch(hour)
        except ValueError:
            epoch = None
        consecutive = (
            prev_epoch is not None and epoch is not None
            and epoch - prev_epoch == 3600
        ) if epoch is not None else True
        if not consecutive:
            crit_streak = 0
        prev_epoch = epoch
        if total >= INCLUSION_MIN_VOTES and share < INCLUSION_ALERT_SHARE:
            crit_streak += 1
            if crit_streak >= 2:
                level = ALERT
            else:
                level = max(level, WARN)
        elif total >= INCLUSION_MIN_VOTES and share < INCLUSION_WARN_SHARE:
            crit_streak = 0
            level = max(level, WARN)
        else:
            crit_streak = 0
    return level, msgs


def parse_heartbeat_lines(text):
    """One relay's heartbeat tail -> [(in, admitted, out, drop, lagged, subs)]."""
    out = []
    for line in text.splitlines():
        m = HEARTBEAT_RE.search(line)
        if m:
            out.append(tuple(int(g) for g in m.groups()))
    return out


def check_relay_amplification(heartbeat_text, span_min=None,
                              network_per_s=None, baseline_ready=False):
    """Marginal admitted/s vs NETWORK vote rate for one relay.

    network_per_s is the committee-wide d5 VoteAcquired/s over the same
    window (our own cast rate must NEVER be used: the landing relay admits
    the whole committee, ~8x our seats even when healthy). ALERT when
    admitted/network > RATIO_ALERT sustained over RATIO_WINDOW_MIN, and only
    once baseline_ready (48 h post-fix calibration recorded); before that a
    would-fire ratio is INFO. lagged/s > 0.5 ALERTs and drop/s > 0.5 WARNs
    fire immediately (floors, never on epsilon). A zero/unknown network rate
    SKIPS the ratio (never divides); a counter reset (restart) skips all
    marginals with a note. Never divides cumulative counters.
    """
    rows = parse_heartbeat_lines(heartbeat_text)
    msgs = []
    level = 0
    if len(rows) < 2 or derive_span_min(
            heartbeat_text, span_min if span_min else 15.0) <= 0:
        return WARN, ["fewer than 2 heartbeat lines in window"]
    span = derive_span_min(heartbeat_text, span_min if span_min else 15.0)
    if any(rows[-1][i] < rows[0][i] for i in range(6)):
        return 0, ["note: heartbeat counter reset (restart?) — marginals skipped"]
    secs = span * 60.0
    in_s = (rows[-1][0] - rows[0][0]) / secs
    admitted_s = (rows[-1][1] - rows[0][1]) / secs
    drop_s = (rows[-1][3] - rows[0][3]) / secs
    lagged_s = (rows[-1][4] - rows[0][4]) / secs
    msgs.append(
        f"admitted {admitted_s:.1f}/s, drop {drop_s:.1f}/s, lagged {lagged_s:.2f}/s, "
        f"in {in_s:.1f}/s"
    )
    if network_per_s is None or network_per_s <= MIN_NETWORK_PER_S:
        msgs.append("note: ratio skipped (no network baseline this tick)")
    else:
        ratio = admitted_s / network_per_s
        msgs.append(f"admitted/network {ratio:.1f} (alert > {RATIO_ALERT})")
        if ratio > RATIO_ALERT and span >= RATIO_WINDOW_MIN:
            if baseline_ready:
                level = ALERT
                msgs.append(f"echo storm? admitted/network {ratio:.1f} > {RATIO_ALERT}")
            else:
                msgs.append(
                    f"info: ratio {ratio:.1f} would ALERT "
                    "(baseline pending, 48h calibration)"
                )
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


def parse_votebuf_lines(text):
    """Producer `vote-buffer:` tail -> [(received, admitted, dropped, laggedOut, reclaimed)]."""
    out = []
    for line in text.splitlines():
        m = VOTEBUF_RE.search(line)
        if m:
            out.append(tuple(int(g) for g in m.groups()))
    return out


def check_vote_buffer(votebuf_text, span_min=None):
    """Vote-buffer wipes: ANY reclaimed/laggedOut advance is whole-batch death."""
    rows = parse_votebuf_lines(votebuf_text)
    if not rows:
        return 0, ["note: no vote-buffer lines in window (check off)"]
    if len(rows) < 2:
        return WARN, ["fewer than 2 vote-buffer lines in window"]
    span = derive_span_min(votebuf_text, span_min if span_min else 7.0)
    if span <= 0:
        return WARN, ["fewer than 2 vote-buffer lines in window"]
    if any(rows[-1][i] < rows[0][i] for i in range(5)):
        return 0, ["note: vote-buffer counter reset (restart?) — marginals skipped"]
    secs = span * 60.0
    dropped_s = (rows[-1][2] - rows[0][2]) / secs
    lagged_s = (rows[-1][3] - rows[0][3]) / secs
    reclaimed = rows[-1][4] - rows[0][4]
    msgs = [f"reclaimed +{reclaimed}, laggedOut {lagged_s:.2f}/s, dropped {dropped_s:.2f}/s"]
    level = 0
    if reclaimed > 0:
        level = max(level, ALERT)
        msgs.append(f"buffer wipe: reclaimed +{reclaimed} (whole-batch death)")
    if lagged_s > 0:
        level = max(level, ALERT)
        msgs.append(f"buffer snap-forward: laggedOut {lagged_s:.2f}/s (batches skipped)")
    if dropped_s > DROP_WARN_PER_S:
        level = max(level, WARN)
        msgs.append(f"buffer drop {dropped_s:.1f}/s sustained (ring pressure)")
    elif dropped_s > 0:
        msgs.append(f"note: buffer drop trickle {dropped_s:.3f}/s (below warn floor)")
    if level == 0:
        msgs.append("ok: no buffer wipe, no snap-forward")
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


def check_eb_cert(cert_text, span_min=None, chain_ok=True):
    """d5 `LeiosCertified` flow vs chain motion.

    WARN when the chain moves (chain_ok) but no cert was seen for >= 30 min
    of tail — certification stalled while blocks advance. INFO (level 0)
    when the chain itself is quiet (overlay stall: certs cannot be expected).
    """
    n = sum(1 for line in cert_text.splitlines() if CERT_RE.search(line))
    span = derive_span_min(cert_text, span_min if span_min else 30.0)
    if n == 0 and span >= 30.0:
        if chain_ok:
            return WARN, [f"no LeiosCertified in {span:.0f}min while chain moves (cert stall?)"]
        return 0, [f"note: no LeiosCertified in {span:.0f}min (chain quiet too)"]
    return 0, [f"certs flowing ({n} LeiosCertified in {span:.0f}min)"]


def check_relay_presence(present_last_seen, now, expected=EXPECTED_RELAYS,
                         max_age_s=RELAY_STALE_S):
    """Expected relay set present and fresh; silent disappearance is WARN."""
    missing = [m for m in expected if m not in present_last_seen]
    stale = sorted(
        m for m, t in present_last_seen.items() if now - t > max_age_s)
    msgs = []
    level = 0
    if missing:
        level = WARN
        msgs.append(f"relay(s) missing from tail: {','.join(sorted(missing))}")
    if stale:
        level = WARN
        msgs.append(f"relay(s) stale >{max_age_s:.0f}s: {','.join(stale)}")
    if level == 0:
        msgs.append(f"ok: {len(present_last_seen)} relays fresh")
    return level, msgs


def check_onchain_inclusion(tsv_text):
    """Ground-truth check over Part A decode rows: `hour rb n_voters n_ours`.

    `hour` is a `YYYY-MM-DDTHH` prefix, `rb` the endorsed-RB hash, n_voters
    the cert voter-set size, n_ours our seats in it. Healthy: our seats in
    ~every certified EB at ~10% weight. ALERT on 2 CONSECUTIVE hours with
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
    hours = sorted(per_hour)
    crit_streak = 0
    prev_epoch = None
    for hour in hours:
        certs, ours = per_hour[hour]
        share = ours / certs / 20.0 if certs else 0.0  # ours per cert vs 20 seats
        msgs.append(f"{hour}: ours in {ours}/{certs} certs ({share:.1%} of seats)")
        try:
            epoch = _hour_epoch(hour)
        except ValueError:
            epoch = None
        consecutive = (
            prev_epoch is not None and epoch is not None
            and epoch - prev_epoch == 3600
        ) if epoch is not None else True
        if not consecutive:
            crit_streak = 0
        prev_epoch = epoch
        if certs >= 10 and share < 0.05:
            crit_streak += 1
            if crit_streak >= 2:
                level = ALERT
            else:
                level = max(level, WARN)
        elif certs >= 10 and share < 0.08:
            crit_streak = 0
            level = max(level, WARN)
        else:
            crit_streak = 0
    return level, msgs


SELF_TEST_STATUS = """\
2026-11-25T13:44:27Z leios: EBs forged=21 received=550 | votes cast=10000 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=0ms
2026-11-25T13:51:28Z leios: EBs forged=22 received=566 | votes cast=10340 received=66439 | vote-skips: tip-not-announcer=43 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=0ms
"""

SELF_TEST_FROZEN = """\
2026-11-25T13:44:27Z leios: EBs forged=21 received=550 | votes cast=10000 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=200000ms
2026-11-25T13:51:28Z leios: EBs forged=21 received=550 | votes cast=10001 received=64600 | vote-skips: tip-not-announcer=42 no-closure=2 window-missed=5 no-local-seat=0 expired-backlog=28 | pulse-age=200000ms
"""

# Dead/silent node replay (H2): healthy rate, but the tail is 7 min old.
SELF_TEST_STALE_PROD = """\
2026-11-26T01:00:00Z leios: EBs forged=20 received=215 | votes cast=10000 received=27536 | vote-skips: tip-not-announcer=24 no-closure=0 window-missed=1 | pulse-age=0ms
2026-11-26T01:01:00Z leios: EBs forged=20 received=220 | votes cast=10340 received=28091 | vote-skips: tip-not-announcer=24 no-closure=0 window-missed=1 | pulse-age=0ms
"""

# Span-derivation replay (M5): lines 60 s apart; a hardcoded 7 min span would
# understate the rate 7x (48.6 vs the true 340/min).
SELF_TEST_SPAN60_PROD = SELF_TEST_STALE_PROD

# Seat-derivation replay (M7): only 5 of our seats in the trailer.
SELF_TEST_SEATS_SHORT = """\
2026-11-26T01:00:00Z leios: EBs forged=20 received=215 | votes cast=10000 received=27536 | own-vote-in-cert(seat:before/total)=13:201/201 14:201/201 15:201/201 16:201/201 17:201/201 | pulse-age=0ms
2026-11-26T01:01:00Z leios: EBs forged=20 received=220 | votes cast=10340 received=28091 | own-vote-in-cert(seat:before/total)=13:206/206 14:206/206 15:206/206 16:206/206 17:206/206 | pulse-age=0ms
"""

# Pre-21:07Z storm replay (positive): coordinator-measured admitted ~6k/s
# vs network ~5/s (ratio ~10^3), lagged ~60/s.
SELF_TEST_STORM_HB = """\
2026-11-25T20:50:00Z relay leios votes in=1000000 admitted=900000 out=900000 drop=900000 lagged=10000 subs=12
2026-11-25T21:00:00Z relay leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=12
"""

# Ratio-only storm shape with the baseline still pending (negative for
# ALERT: lagged/drop flat, ratio INFO until the 48 h calibration lands).
SELF_TEST_STORM_NOBASELINE_HB = """\
2026-11-25T20:50:00Z relay leios votes in=1000000 admitted=900000 out=900000 drop=100000 lagged=10000 subs=12
2026-11-25T21:00:00Z relay leios votes in=5200000 admitted=4500000 out=4500000 drop=100000 lagged=10000 subs=12
"""

# Healthy fra 00:12-01:09Z 11-26 replay (negative): admitted ~3.5/s vs
# network ~5.7/s (ratio 0.6). The OLD our-cast denominator read 4.6-8.3
# here and false-ALERTed every tick; the network denominator stays green.
SELF_TEST_FRA_HEALTHY_HB = """\
2026-11-26T00:12:00Z relay leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=6
2026-11-26T01:09:00Z relay leios votes in=5213300 admitted=4511970 out=4511970 drop=4500966 lagged=46020 subs=6
"""

# Relay restart replay (negative): counters reset, marginals skipped.
SELF_TEST_RESTART_HB = """\
2026-11-26T00:12:00Z relay leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=6
2026-11-26T01:09:00Z relay leios votes in=1200 admitted=1100 out=1100 drop=0 lagged=0 subs=6
"""

SELF_TEST_TRICKLE_HB = """\
2026-11-25T22:00:00Z relay leios votes in=5200000 admitted=4500000 out=4500000 drop=4500000 lagged=46000 subs=6
2026-11-25T22:10:00Z relay leios votes in=5200360 admitted=4500360 out=4500360 drop=4500001 lagged=46001 subs=6
"""

SELF_TEST_LAGGED_HB = """\
2026-11-25T20:50:00Z relay leios votes in=1000000 admitted=900000 out=900000 drop=900000 lagged=10000 subs=12
2026-11-25T21:00:00Z relay leios votes in=1000600 admitted=900060 out=900060 drop=900000 lagged=10600 subs=12
"""

SELF_TEST_NEWFMT_STATUS = """\
2026-11-25T22:19:19Z leios status (periodic) — leios: EBs forged=24 received=681 | RBs announced=698 | votes cast=12440 received=84448 (unknown-rb=12) | certs ready=0 | best-tally=none | live-tallies: resolved=0 dropped-unrecoverable=0 invalid=0
2026-11-25T22:20:19Z leios status (periodic) — leios: EBs forged=24 received=681 | RBs announced=698 | votes cast=12780 received=84800 (unknown-rb=12) | certs ready=0 | best-tally=none | live-tallies: resolved=0 dropped-unrecoverable=0 invalid=0
"""

# Vote-buffer wipe replay (positive): reclaimed +5 over 7 min.
SELF_TEST_VOTEBUF_WIPE = """\
2026-11-26T01:00:00Z vote-buffer: received=100000 admitted=99000 dropped=100 laggedOut=0 reclaimed=0 served=98000
2026-11-26T01:07:00Z vote-buffer: received=112000 admitted=110900 dropped=100 laggedOut=0 reclaimed=5 served=110800
"""

SELF_TEST_VOTEBUF_OK = """\
2026-11-26T01:00:00Z vote-buffer: received=100000 admitted=99000 dropped=100 laggedOut=0 reclaimed=0 served=98000
2026-11-26T01:07:00Z vote-buffer: received=112000 admitted=110900 dropped=110 laggedOut=0 reclaimed=0 served=110800
"""

SELF_TEST_CERT_OK = """\
2026-11-26T01:00:00Z LeiosCertified eb=aaaa certs=1
2026-11-26T01:05:00Z LeiosCertified eb=bbbb certs=1
"""

SELF_TEST_CERT_NONE = """\
2026-11-26T01:00:00Z something else in the log
2026-11-26T01:40:00Z something else in the log
"""


def self_test():
    failures = []
    made = [0]

    def expect(cond, msg):
        made[0] += 1
        if not cond:
            failures.append(msg)

    lvl, msgs = check_producer(SELF_TEST_STATUS)
    expect(lvl == 0, f"healthy fixture should be ok: {msgs}")
    lvl, msgs = check_producer(SELF_TEST_FROZEN)
    expect(lvl == ALERT, f"frozen fixture should ALERT: {msgs}")
    expect("cast rate" in " ".join(msgs), f"frozen fixture should name cast rate: {msgs}")
    # Dead/silent node (H2): healthy rate, 7-min-old tail -> ALERT stale.
    stale_now = ts_epoch("2026-11-26T01:08:00Z")
    lvl, msgs = check_producer(SELF_TEST_STALE_PROD, now=stale_now)
    expect(lvl == ALERT and "stale" in " ".join(msgs),
           f"stale tail should ALERT stale: {msgs}")
    fresh_now = ts_epoch("2026-11-26T01:01:30Z")
    lvl, msgs = check_producer(SELF_TEST_STALE_PROD, now=fresh_now)
    expect(lvl == 0, f"fresh tail should be ok: {msgs}")
    # Span derivation (M5): 60 s window must rate 340/min, not 48.6.
    lvl, msgs = check_producer(SELF_TEST_SPAN60_PROD, span_min=7.0)
    expect("340.0/min" in " ".join(msgs),
           f"span must derive from timestamps: {msgs}")
    # Seat derivation (M7): 5 seats -> WARN.
    lvl, msgs = check_producer(SELF_TEST_SEATS_SHORT)
    expect(lvl == WARN and "only 5" in " ".join(msgs),
           f"short seat set should WARN: {msgs}")
    lvl, msgs = check_freeze_d5_tip('{"slot": 3333270}', prev_slot=3333270)
    expect(lvl == ALERT, "stalled tip should ALERT")
    lvl, msgs = check_freeze_d5_tip('{"slot": 3333271}', prev_slot=3333270)
    expect(lvl == 0, "advancing tip should be ok")
    lines = []
    for i in range(200):
        seat = 13 if i < 6 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    expect(lvl == WARN, f"3% ours share for one hour should WARN: {msgs}")
    lines = []
    for i in range(200):
        seat = 13 if i < 6 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i % 60:02d}Z","voterId":{seat}}}')
        lines.append(f'{{"at":"2026-11-25T14:00:{i % 60:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    expect(lvl == ALERT, f"3% ours share for two consecutive hours should ALERT: {msgs}")
    # Non-consecutive bad hours (M6): bad, good, bad -> WARN, never ALERT.
    lines = []
    for i in range(200):
        lines.append(f'{{"at":"2026-11-25T13:00:{i % 60:02d}Z","voterId":{13 if i < 6 else 1}}}')
        lines.append(f'{{"at":"2026-11-25T14:00:{i % 60:02d}Z","voterId":{13 if i < 26 else 1}}}')
        lines.append(f'{{"at":"2026-11-25T15:00:{i % 60:02d}Z","voterId":{13 if i < 6 else 1}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    expect(lvl == WARN, f"non-consecutive bad hours should WARN, not ALERT: {msgs}")
    lines = []
    for i in range(200):
        seat = 13 if i < 26 else 1
        lines.append(f'{{"at":"2026-11-25T13:00:{i % 60:02d}Z","voterId":{seat}}}')
    lvl, msgs = check_inclusion("\n".join(lines))
    expect(lvl == 0, f"13% ours share should be ok: {msgs}")
    # d5.tsv V-row format (M6): 18/120 ours = 15% -> ok.
    vrows = [f"V\t2026-11-26T00:{i % 60:02d}:00Z\trb{i:04x}\t{13 if i < 18 else 1}\t0.1\t0.2"
             for i in range(120)]
    lvl, msgs = check_inclusion("\n".join(vrows))
    expect(lvl == 0, f"d5.tsv healthy hour should be ok: {msgs}")
    # Relay amplification: pre-21:07Z storm window replays positive
    # (coordinator-measured: admitted ~6k/s vs network ~5/s, lagged ~60/s).
    lvl, msgs = check_relay_amplification(
        SELF_TEST_STORM_HB, network_per_s=5.0, baseline_ready=True)
    expect(lvl == ALERT, f"storm heartbeat should ALERT: {msgs}")
    expect("admitted/network" in " ".join(msgs) and "lagged" in " ".join(msgs),
           f"storm heartbeat should name ratio+lag: {msgs}")
    # Same storm shape with the baseline pending: ratio is INFO (negative).
    lvl, msgs = check_relay_amplification(
        SELF_TEST_STORM_NOBASELINE_HB, network_per_s=5.0, baseline_ready=False)
    expect(lvl == 0 and "baseline pending" in " ".join(msgs),
           f"pre-baseline storm ratio should be INFO: {msgs}")
    # Healthy fra 00:12-01:09Z replay (H1 negative): ratio 0.6, green even
    # with the baseline recorded (the old our-cast denominator ALERTed here).
    lvl, msgs = check_relay_amplification(
        SELF_TEST_FRA_HEALTHY_HB, network_per_s=5.7, baseline_ready=True)
    expect(lvl == 0, f"healthy fra window should be ok: {msgs}")
    expect("admitted/network 0.6" in " ".join(msgs),
           f"healthy fra ratio should read 0.6: {msgs}")
    # Relay restart (negative): counters reset -> marginals skipped, green.
    lvl, msgs = check_relay_amplification(
        SELF_TEST_RESTART_HB, network_per_s=5.7, baseline_ready=True)
    expect(lvl == 0 and "reset" in " ".join(msgs),
           f"restart should skip marginals green: {msgs}")
    # No network baseline: ratio skipped, trickle green (negative).
    lvl, msgs = check_relay_amplification(SELF_TEST_FRA_HEALTHY_HB)
    expect(lvl == 0 and "ratio skipped" in " ".join(msgs),
           f"missing network baseline should skip ratio: {msgs}")
    # Lagged-only window: ratio skipped but lagged ALERTs on the floor.
    lvl, msgs = check_relay_amplification(SELF_TEST_LAGGED_HB)
    expect(lvl == ALERT and "lagged" in " ".join(msgs),
           f"lagged heartbeat should ALERT on lag: {msgs}")
    # Benign post-fix trickle (lagged +1, drop +1 over 10 min) stays green.
    lvl, msgs = check_relay_amplification(
        SELF_TEST_TRICKLE_HB, network_per_s=5.7, baseline_ready=True)
    expect(lvl == 0, f"trickle heartbeat should be ok: {msgs}")
    # Current build format (no vote-skips/pulse-age trailer) still rates casts.
    lvl, msgs = check_producer(SELF_TEST_NEWFMT_STATUS)
    expect(lvl == 0, f"new-format status should be ok: {msgs}")
    expect("no vote-skips trailer" in " ".join(msgs),
           f"new-format status should say the trailer is off: {msgs}")
    # Vote-buffer wipes: reclaimed advance ALERTs, flat stays green.
    lvl, msgs = check_vote_buffer(SELF_TEST_VOTEBUF_WIPE)
    expect(lvl == ALERT and "buffer wipe" in " ".join(msgs),
           f"buffer wipe should ALERT: {msgs}")
    lvl, msgs = check_vote_buffer(SELF_TEST_VOTEBUF_OK)
    expect(lvl == 0, f"flat buffer should be ok: {msgs}")
    lvl, msgs = check_vote_buffer("nothing with counters here")
    expect(lvl == 0 and "check off" in " ".join(msgs),
           f"buffer-less window should note the check is off: {msgs}")
    # EB cert rate: flowing ok; silent-while-moving WARNs; silent stall INFO.
    lvl, msgs = check_eb_cert(SELF_TEST_CERT_OK)
    expect(lvl == 0, f"flowing certs should be ok: {msgs}")
    lvl, msgs = check_eb_cert(SELF_TEST_CERT_NONE, chain_ok=True)
    expect(lvl == WARN and "cert stall" in " ".join(msgs),
           f"silent certs while moving should WARN: {msgs}")
    lvl, msgs = check_eb_cert(SELF_TEST_CERT_NONE, chain_ok=False)
    expect(lvl == 0 and "chain quiet" in " ".join(msgs),
           f"silent certs in a stall should be INFO: {msgs}")
    # Relay presence (H4): missing/stale WARN, all fresh ok.
    now = 1000000.0
    fresh = {m: now - 60.0 for m in EXPECTED_RELAYS}
    lvl, msgs = check_relay_presence(dict(fresh), now)
    expect(lvl == 0, f"fresh relays should be ok: {msgs}")
    partial = {m: now - 60.0 for m in EXPECTED_RELAYS if m != "sin"}
    lvl, msgs = check_relay_presence(dict(partial), now)
    expect(lvl == WARN and "missing" in " ".join(msgs) and "sin" in " ".join(msgs),
           f"missing relay should WARN: {msgs}")
    stale = dict(fresh)
    stale["nrt"] = now - 900.0
    lvl, msgs = check_relay_presence(stale, now)
    expect(lvl == WARN and "stale" in " ".join(msgs) and "nrt" in " ".join(msgs),
           f"stale relay should WARN: {msgs}")
    # Freeze: 11-24 replay (tip dead 23.7 h while casting) must ALERT.
    lvl, msgs = check_freeze_window([(0, 3330000), (85320, 3330000)], 48.0)
    expect(lvl == ALERT, f"freeze-while-casting should ALERT: {msgs}")
    # Overlay-stall signature (tip dead, nothing cast anywhere) is WARN.
    lvl, msgs = check_freeze_window([(0, 3331000), (3600, 3331000)], 0.0)
    expect(lvl == WARN, f"overlay-stall signature should WARN: {msgs}")
    lvl, msgs = check_freeze_window([(0, 3331000), (600, 3331270)], 48.0)
    expect(lvl == 0, f"advancing tip window should be ok: {msgs}")
    # Leios-stall fixtures: 11-25 22:05-style stall replays positive.
    now = 1000000.0
    eb = [now - 3000 + i for i in range(600)]          # EBs until 2400s ago
    blk = [now - 60 + i * 22 for i in range(-50, 1)]  # blocks still flowing
    lvl, msgs = check_leios_stall(eb, blk, now)
    expect(lvl == ALERT and "Leios stall" in " ".join(msgs),
           f"Leios stall should ALERT: {msgs}")
    eb2 = [now - 60 + i for i in range(-600, 1)]
    lvl, _msgs = check_leios_stall(eb2, blk, now)
    expect(lvl == 0, f"flowing chain+EBs should be ok: {_msgs}")
    old = [now - 4000 + i * 22 for i in range(-50, 1)]
    lvl, msgs = check_leios_stall(eb, old, now)
    expect(lvl == WARN and "overlay" in " ".join(msgs),
           f"dead chain+EBs should WARN overlay: {msgs}")
    # On-chain ground truth: healthy week ok, one bad hour WARN,
    # two consecutive empty hours ALERT, split bad hours WARN.
    rows = [f"2026-11-20T{h:02d} rb{i:04x} 150 2" for h in range(8, 12) for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    expect(lvl == 0, f"healthy on-chain week should be ok: {_msgs}")
    rows = [f"2026-11-25T13 rb{i:04x} 150 1" for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    expect(lvl == WARN, f"one bad on-chain hour should WARN: {_msgs}")
    rows = [f"2026-11-25T{h:02d} rb{i:04x} 150 0" for h in (13, 14) for i in range(12)]
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    expect(lvl == ALERT, f"two consecutive empty on-chain hours should ALERT: {_msgs}")
    rows = ([f"2026-11-25T13 rb{i:04x} 150 0" for i in range(12)]
            + [f"2026-11-25T14 rb{i:04x} 150 2" for i in range(12)]
            + [f"2026-11-25T15 rb{i:04x} 150 0" for i in range(12)])
    lvl, _msgs = check_onchain_inclusion("\n".join(rows))
    expect(lvl == WARN, f"split bad on-chain hours should WARN, not ALERT: {_msgs}")
    if failures:
        print("SELF-TEST FAIL:")
        for f in failures:
            print(" -", f)
        return 1
    print(f"SELF-TEST ok ({made[0]} fixture checks)")
    return 0


def main(argv):
    if "--self-test" in argv:
        return self_test()
    print("live mode needs --producer/--d5 SSH commands; see runbook "
          "lode/runbooks/leios-vote-delivery-monitor.md")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
