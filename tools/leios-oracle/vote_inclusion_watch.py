#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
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
     lagged/s > 0 sustained, PLUS the baseline-independent storm
     signature (guard unrec/sib_refused/early_rot, vote-rate ratio >= 20,
     admitted~=drop > 50/s) which ALERTs on 2 consecutive stormy ticks
     with no baseline gating (update_storm_streak holds the memory).
  5. on-chain ground truth: our-seat share of cert voter sets per hour
     (feeds the Part A decode; TSV rows `hour rb n_voters n_ours`)
  6. vote-buffer wipes: producer `vote-buffer:` reclaimed/laggedOut marginals
     (any advance = whole-batch death)
  7. EB certification rate: d5 `LeiosCertified` flow vs chain motion
  8. relay presence: expected machine set present and fresh
  9. EB tx store: survivor size (daily-minimum eb-txs.dat) growth and
     free space on the producer volume (check_ebtx_store)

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
# Relay `leios-guard` suffix (guard images only, hence gossip-capable):
# `leios-guard sib_admitted= new= seen_hit= stale_drop= seen_size= unrec=`
# (all cumulative; marginals only). Round-5 images may append `sib_refused=`
# (sibling-seam fail-closed refusals) and `early_rot=` (generation
# rotations); both are optional and parsed when present. Lines without the
# suffix are pre-guard images: no unrec signal, rule (a) stays off.
GUARD_RE = re.compile(
    r"leios-guard sib_admitted=(\d+) new=(\d+) seen_hit=(\d+) "
    r"stale_drop=(\d+) seen_size=(\d+) unrec=(\d+)"
)
SIB_REFUSED_RE = re.compile(r"sib_refused=(\d+)")
EARLY_ROT_RE = re.compile(r"early_rot=(\d+)")
# Round-7 guard suffix fields (producer-seam exact tier + keyed Bloom tiers):
# `prod_bloom_admit=` is present only on round-7+ images, where `unrec` is
# producer-seam exact-full overflow (linear re-carry), NOT fail-open
# re-admission. `exact_hit`/`bloom_hit`/`bloom_fill`/`bloom_fp_est` ride the
# same suffix (`seen_size` is the tier-1 exact size only).
PROD_BLOOM_RE = re.compile(r"prod_bloom_admit=(\d+)")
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

# Unambiguous storm signature (2026-11-26 canary re-ignition: admitted ~ drop
# ~ 433-4500/s, unrec -> ~630k, lagged 0, ratio ~10^2-10^3). Fires with NO
# baseline gating; the gentle 3x tier above stays baseline-gated. All three
# rules need the signature on STORM_STREAK consecutive driver ticks
# (update_storm_streak holds the memory); each tick evaluates its last
# marginal heartbeat interval (~30-60 s inside the 5-min tick window).
# (b) additionally requires admitted/s >= STORM_ADMIT_PER_S so a network-rate
# estimate sitting at the floor can never page a quiet relay on ratio alone.
# (c) needs no landing exclusion: no healthy relay (landing or not) shows
# admitted ~= drop above 50/s (healthy landing: drop ~0).
STORM_RATIO = 20.0
STORM_ADMIT_PER_S = 20.0
STORM_EQUIV_PER_S = 50.0
STORM_EQUIV_TOL = 0.25
STORM_STREAK = 2
# Re-admission ratio: marginal admitted/s over marginal new/s (both from the
# guard suffix). Healthy and capacity-bound relays admit ~= new (ratio ~1,
# e.g. adm==new at the 05:49:44Z kill-switch trip); an echo re-admits every
# evicted vote, so admitted runs well ahead of first-seen new.
STORM_ADMIT_NEW_RATIO = 2.0
MIN_NEW_PER_S = 1.0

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


def parse_guard_lines(text):
    """Per heartbeat line: guard tuple or None (suffix absent = pre-guard).

    Tuple: (sib_admitted, new, seen_hit, stale_drop, seen_size, unrec,
    sib_refused|None, early_rot|None). Only lines carrying a relay
    heartbeat are considered; alignment with parse_heartbeat_lines holds.
    """
    out = []
    for line in text.splitlines():
        if not HEARTBEAT_RE.search(line):
            continue
        m = GUARD_RE.search(line)
        if not m:
            out.append(None)
            continue
        r = SIB_REFUSED_RE.search(line)
        e = EARLY_ROT_RE.search(line)
        out.append(tuple(int(g) for g in m.groups()) + (
            int(r.group(1)) if r else None,
            int(e.group(1)) if e else None,
        ))
    return out


def storm_tick_flags(heartbeat_text, network_per_s=None):
    """(storm, reasons, notes) for the last marginal interval of one tick.

    storm is True when ANY unambiguous rule fires:
      (a) guard suffix present at both ends (gossip-capable image) with
          unrec marginal > 0 (pre-round-7: fail-open re-admission), or
          sib_refused marginal > 0, or early_rot advancing inside a
          <= 10 min window;
      (b) admitted/s >= STORM_ADMIT_PER_S with admitted/network >=
          STORM_RATIO (unknown/tiny network skips the rule, never divides);
      (c) admitted/s and drop/s both > STORM_EQUIV_PER_S within
          STORM_EQUIV_TOL (echo: every admission drops);
      (d) guard suffix present at both ends with marginal admitted/new >
          STORM_ADMIT_NEW_RATIO (re-admission runs ahead of first-seen
          votes; healthy relays admit ~= new).
    On round-7+ images (prod_bloom_admit present) `unrec` is producer-seam
    exact-full overflow with linear re-carry, NOT fail-open re-admission:
    a lone unrec advance is WARN-only (see storm_warn_only), while (b),
    (c), (d) and sib_refused/early_rot still page.
    A counter reset returns (False, [], [reset note]); zero/unknown network
    disables (b) only. Never divides cumulative counters.
    """
    rows = parse_heartbeat_lines(heartbeat_text)
    if len(rows) < 2:
        return False, [], ["fewer than 2 heartbeat lines in window"]
    guards = parse_guard_lines(heartbeat_text)
    times = []
    for line in heartbeat_text.splitlines():
        if HEARTBEAT_RE.search(line):
            m = TS_RE.search(line)
            if m:
                try:
                    times.append(ts_epoch(m.group(1)))
                except ValueError:
                    pass
    if len(times) >= 2 and times[-1] > times[-2]:
        secs = times[-1] - times[-2]
    else:
        secs = derive_span_min(heartbeat_text, 5.0) * 60.0
    if secs <= 0:
        return False, [], ["non-positive span, marginals skipped"]
    if any(rows[-1][i] < rows[-2][i] for i in range(6)):
        return False, [], ["note: heartbeat counter reset (restart?) — marginals skipped"]
    admitted_s = (rows[-1][1] - rows[-2][1]) / secs
    drop_s = (rows[-1][3] - rows[-2][3]) / secs
    reasons, notes = [], []
    have_guard = (
        len(guards) >= 2 and guards[-1] is not None and guards[-2] is not None
    )
    if have_guard:
        if any(guards[-1][i] < guards[-2][i] for i in (0, 1, 2, 3, 4, 5)):
            return False, [], ["note: guard counter reset (restart?) — marginals skipped"]
        unrec_d = guards[-1][5] - guards[-2][5]
        if unrec_d > 0:
            reasons.append(f"unrec +{unrec_d} (fail-open re-admit?)")
        cur_ref, prev_ref = guards[-1][6], guards[-2][6]
        if cur_ref is not None and prev_ref is not None and cur_ref - prev_ref > 0:
            reasons.append(f"sib_refused +{cur_ref - prev_ref} (sibling seam refusing)")
        cur_rot, prev_rot = guards[-1][7], guards[-2][7]
        if (cur_rot is not None and prev_rot is not None
                and cur_rot - prev_rot > 0 and secs <= 600):
            reasons.append(f"early_rot +{cur_rot - prev_rot} (generation churn)")
        new_d = guards[-1][1] - guards[-2][1]
        new_s = new_d / secs
        admitted_new = (admitted_s / new_s) if new_s > MIN_NEW_PER_S else None
        if admitted_new is not None and admitted_new > STORM_ADMIT_NEW_RATIO:
            reasons.append(
                f"admitted/new {admitted_new:.1f} at {admitted_s:.0f}/s "
                f"(re-admit ahead of first-seen?)")
        notes.append(f"guard: unrec marginal +{unrec_d} over {secs:.0f}s")
        if admitted_new is not None:
            notes.append(f"guard: admitted/new {admitted_new:.2f} "
                         f"(page > {STORM_ADMIT_NEW_RATIO:.0f})")
        hb_lines = [ln for ln in heartbeat_text.splitlines()
                    if HEARTBEAT_RE.search(ln)]
        if (len(hb_lines) >= 2
                and PROD_BLOOM_RE.search(hb_lines[-1]) is not None
                and PROD_BLOOM_RE.search(hb_lines[-2]) is not None):
            notes.append("note: prod_bloom_admit present (round-7+ image, "
                         "unrec is producer-seam exact-full overflow)")
    else:
        notes.append("note: no guard suffix (pre-guard image, rule (a) off)")
    if network_per_s is not None and network_per_s > MIN_NETWORK_PER_S:
        ratio = admitted_s / network_per_s
        notes.append(f"storm ratio admitted/network {ratio:.1f} (page >= {STORM_RATIO:.0f})")
        if admitted_s >= STORM_ADMIT_PER_S and ratio >= STORM_RATIO:
            reasons.append(
                f"admitted/network {ratio:.0f} at {admitted_s:.0f}/s (storm rate)")
    else:
        notes.append("note: storm ratio skipped (no network baseline this tick)")
    if admitted_s > STORM_EQUIV_PER_S and drop_s > STORM_EQUIV_PER_S:
        big = max(admitted_s, drop_s)
        if big > 0 and abs(admitted_s - drop_s) / big <= STORM_EQUIV_TOL:
            reasons.append(f"admitted~=drop {admitted_s:.0f}/s (echo)")
    return bool(reasons), reasons, notes


def storm_warn_only(heartbeat_text, reasons):
    """True when the storm case is a lone unrec advance on a round-7+ image.

    On those images (prod_bloom_admit present at both ends) `unrec` is
    producer-seam exact-full overflow with linear re-carry, not fail-open
    re-admission, so it pages WARN, never ALERT. Any accompanying rule
    (sib_refused/early_rot churn, ratio, echo, admitted/new) still pages.
    """
    if len(reasons) != 1 or not reasons[0].startswith("unrec +"):
        return False
    lines = [ln for ln in heartbeat_text.splitlines()
             if HEARTBEAT_RE.search(ln)]
    if len(lines) < 2:
        return False
    return (PROD_BLOOM_RE.search(lines[-1]) is not None
            and PROD_BLOOM_RE.search(lines[-2]) is not None)


def update_storm_streak(prev_streak, heartbeat_text, network_per_s=None):
    """Two-tick persistence for the storm signature.

    Returns (new_streak, level, msgs): new_streak counts consecutive stormy
    ticks; ALERT only at >= STORM_STREAK (2) regardless of the 48 h
    baseline, except a lone unrec advance on a round-7+ image
    (storm_warn_only), which holds at WARN. A clean tick (or a counter
    reset) resets to 0. The driver persists new_streak per relay in
    vote-watch-state.json.
    """
    try:
        prev = int(prev_streak)
    except (TypeError, ValueError):
        prev = 0
    storm, reasons, notes = storm_tick_flags(heartbeat_text, network_per_s)
    if storm:
        warn_only = storm_warn_only(heartbeat_text, reasons)
        new = prev + 1
        if new >= STORM_STREAK:
            if warn_only:
                return new, WARN, [
                    f"storm-watch WARN {new}/{STORM_STREAK} ticks "
                    "(lone unrec on round-7+ image, producer-seam overflow): "
                    + "; ".join(reasons)]
            return new, ALERT, [
                f"storm signature {new}/{STORM_STREAK} ticks: " + "; ".join(reasons)]
        return new, 0, [
            f"info: storm signature {new}/{STORM_STREAK} ticks "
            "(confirming next tick): " + "; ".join(reasons)]
    return 0, 0, ["ok: no storm signature this tick"] + notes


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


EBTX_GROWTH_WARN_B = 1_000_000_000      # survivor growth per day
EBTX_FREE_WARN_KB = 12 * 1024 * 1024    # 12 GiB (compactor keeps ~10 GiB)
EBTX_FREE_ALERT_KB = 8 * 1024 * 1024    # < 8 GiB (see runbook: stuck at ~10)
EBTX_WINDOW_DAYS = 3                    # window must exceed the compaction cycle
EBTX_MIN_DAY_SPAN_S = 20 * 3600         # a "full" day needs >= 20 h of samples
EBTX_DAY_S = 86400


def parse_ebtx_history(text):
    """TSV `epoch<TAB>size_bytes<TAB>drain(0|1)<TAB>free_kb` -> sorted tuples.
    size_bytes is the whole store (data + drain file). Bad rows are skipped."""
    rows = []
    for ln in text.splitlines():
        f = ln.split("\t")
        if len(f) < 4:
            continue
        try:
            rows.append((float(f[0]), int(f[1]), int(f[2]), int(f[3])))
        except ValueError:
            continue
    return sorted(rows)


def _ebtx_day_minima(rows, today):
    """{utc_day: min store size} for past days with >= 20 h of sample span."""
    span = {}
    mins = {}
    for t, sz, _d, _f in rows:
        day = int(t // EBTX_DAY_S)
        if day >= today:          # the partial current day never counts
            continue
        lo, hi = span.get(day, (t, t))
        span[day] = (min(lo, t), max(hi, t))
        mins[day] = min(sz, mins.get(day, sz))
    return {d: m for d, m in mins.items()
            if span[d][1] - span[d][0] >= EBTX_MIN_DAY_SPAN_S}


def _ebtx_growth_per_day(mins, today):
    """Survivor growth/day: min over the last 3 full days vs min over the 3
    days before. A window longer than the compaction cycle always contains
    a post-compaction low, whatever the cycle phase. None if a window has
    no qualifying day."""
    w = EBTX_WINDOW_DAYS
    recent = [mins[d] for d in range(today - w, today) if d in mins]
    prior = [mins[d] for d in range(today - 2 * w, today - w) if d in mins]
    if not recent or not prior:
        return None
    return (min(recent) - min(prior)) / float(w)


def check_ebtx_store(history, now):
    """EB tx store watch (owner decision 2026-11-30).

    `history` is TSV text or a list of (epoch, store_size_b, drain, free_kb)
    where store_size_b = eb-txs.dat + eb-txs.dat.drain (a drain moves bytes
    between the two files, so only the sum is stable).
    Survivor size = minimum store size over a 3-day window (compaction runs
    at 25% garbage, not daily). WARN if the window minimum grew > 1 GB/day
    against the preceding window, on TWO consecutive evaluations (now and
    one day earlier) so a single compaction-phase artefact cannot flap.
    Free space from the latest row: WARN < 12 GiB, ALERT < 8 GiB.
    Missing data is never an alarm: it reports `note: collecting`.
    Non-alert lines carry `info:`/`note:` so the router pages on the
    triggering line.
    """
    rows = parse_ebtx_history(history) if isinstance(history, str) \
        else sorted(history)
    if not rows:
        return 0, ["note: collecting: no eb-txs samples yet"]
    level = 0
    msgs = []
    gib = 1024.0 * 1024.0
    _, size, drain, free_kb = rows[-1]
    today = int(now // EBTX_DAY_S)
    g_now = _ebtx_growth_per_day(_ebtx_day_minima(rows, today), today)
    g_prev = _ebtx_growth_per_day(
        _ebtx_day_minima([r for r in rows if r[0] < (today) * EBTX_DAY_S],
                         today - 1), today - 1)
    if g_now is None or g_prev is None:
        msgs.append("note: collecting: eb-txs growth needs ~6 days of history "
                    "(two 3-day windows, evaluated twice)")
    elif g_now > EBTX_GROWTH_WARN_B and g_prev > EBTX_GROWTH_WARN_B:
        level = WARN
        msgs.append(f"eb-txs survivor grew {g_now / 1e9:.2f} GB/day "
                    f"(3-day window minima; previous day {g_prev / 1e9:.2f}; "
                    f"limit {EBTX_GROWTH_WARN_B / 1e9:.1f})")
    else:
        msgs.append(f"info: eb-txs survivor growth {g_now / 1e6:+.0f} MB/day "
                    f"(3-day window minima)")
    note = " (drain in progress)" if drain else ""
    if free_kb < EBTX_FREE_ALERT_KB:
        level = max(level, ALERT)
        msgs.insert(0, f"eb-txs volume free {free_kb / gib:.1f} GiB < 8 GiB: "
                       f"compaction failing{note}")
    elif free_kb < EBTX_FREE_WARN_KB:
        level = max(level, WARN)
        msgs.insert(0, f"eb-txs volume free {free_kb / gib:.1f} GiB < 12 GiB"
                       f"{note}")
    else:
        msgs.append(f"info: volume free {free_kb / gib:.1f} GiB; store "
                    f"{size / 1e9:.1f} GB{note}")
    return level, msgs


def check_onchain_inclusion(tsv_text):
    """Ground-truth check over Part A decode rows: `hour rb n_voters n_ours`.

    `hour` is a `YYYY-MM-DDTHH` prefix, `rb` the endorsed-RB hash, n_voters
    the cert voter-set size, n_ours our seats in it (healthy: all 20 every
    cert). Share is the fraction of OUR seats present (avg n_ours per cert
    / 20): WARN below 0.85, ALERT on 2 CONSECUTIVE hours below 0.70
    (volume >= 10 certs/h); a single bad hour stays WARN. The 2026-11-25
    shape (12-13 of 20 present) fires. The TSV producer (KleioScan/on-chain
    cert decode cron) is an action item in the postmortem; this function is
    the continuous consumer.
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
        if certs >= 10 and share < 0.70:
            crit_streak += 1
            if crit_streak >= 2:
                level = ALERT
            else:
                level = max(level, WARN)
        elif certs >= 10 and share < 0.85:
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

# Healthy stage-1 canary (negative): gru 01:03:02Z + 01:03:32Z 11-26 replay
# (guard image, gossip on, admitted ~3.9/s vs network ~4.4/s, unrec 0) -> ok.
SELF_TEST_CANARY_HEALTHY_HB = """\
2026-11-26T01:03:02Z relay leios votes in=1260 admitted=1260 out=2002 drop=441 lagged=0 subs=19 | leios-guard sib_admitted=1260 new=1260 seen_hit=1576 stale_drop=0 seen_size=1260 unrec=0
2026-11-26T01:03:32Z relay leios votes in=1377 admitted=1377 out=2119 drop=558 lagged=0 subs=19 | leios-guard sib_admitted=1377 new=1377 seen_hit=1693 stale_drop=0 seen_size=1377 unrec=0
"""

# Canary re-ignition onset (positive): gru 01:21:02Z -> 01:21:32Z ->
# 01:22:02Z 11-26 replay. Interval 1: admitted~=drop ~504/s, unrec
# +15116; interval 2: admitted~=drop ~4488/s, unrec +134851. Tick A is the
# first two lines, tick B the last two (consecutive driver ticks sharing a
# boundary heartbeat). Either tick alone is stormy; two in a row ALERTs.
SELF_TEST_STORM_ONSET_A_HB = """\
2026-11-26T01:21:02Z relay leios votes in=8187 admitted=5962 out=15576 drop=5143 lagged=0 subs=19 | leios-guard sib_admitted=5962 new=8187 seen_hit=15758 stale_drop=0 seen_size=5000 unrec=3187
2026-11-26T01:21:32Z relay leios votes in=23303 admitted=21069 out=30683 drop=20250 lagged=0 subs=19 | leios-guard sib_admitted=21069 new=23303 seen_hit=15758 stale_drop=0 seen_size=5000 unrec=18303
"""
SELF_TEST_STORM_ONSET_B_HB = """\
2026-11-26T01:21:32Z relay leios votes in=23303 admitted=21069 out=30683 drop=20250 lagged=0 subs=19 | leios-guard sib_admitted=21069 new=23303 seen_hit=15758 stale_drop=0 seen_size=5000 unrec=18303
2026-11-26T01:22:02Z relay leios votes in=158154 admitted=155719 out=165333 drop=154900 lagged=0 subs=19 | leios-guard sib_admitted=155719 new=158154 seen_hit=15758 stale_drop=0 seen_size=5000 unrec=153154
"""

# Saturated storm tail (positive for rule (a) only): gru 01:41:02Z ->
# 01:42:32Z 11-26 replay (unrec ~630k, marginal +497; admitted/drop only
# ~7/s as the capped ring stops admitting). Ratio and echo rules stay
# quiet; the unrec rule still fires.
SELF_TEST_STORM_PEAK_HB = """\
2026-11-26T01:41:02Z relay leios votes in=639212 admitted=631792 out=647959 drop=630973 lagged=0 subs=19 | leios-guard sib_admitted=631792 new=639212 seen_hit=27723 stale_drop=0 seen_size=9590 unrec=629622
2026-11-26T01:42:32Z relay leios votes in=640119 admitted=632450 out=649436 drop=631631 lagged=0 subs=19 | leios-guard sib_admitted=632450 new=640119 seen_hit=29392 stale_drop=0 seen_size=10000 unrec=630119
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

# On-chain ground truth, 11-25 shape (W3): 12-13 of our 20 seats present in
# each cert (share 0.60-0.65, must fire); healthy is 20/20 (share 1.0).
SELF_TEST_ONCHAIN_HEALTHY = "\n".join(
    [f"2026-11-20T{h:02d} rb{i:04x} 150 20" for h in range(8, 12) for i in range(12)])
SELF_TEST_ONCHAIN_ONE_BAD = "\n".join(
    [f"2026-11-25T13 rb{i:04x} 150 12" for i in range(12)])
SELF_TEST_ONCHAIN_TWO_BAD = "\n".join(
    [f"2026-11-25T{h:02d} rb{i:04x} 150 {12 if h == 13 else 13}"
     for h in (13, 14) for i in range(12)])
SELF_TEST_ONCHAIN_SPLIT = "\n".join(
    [f"2026-11-25T13 rb{i:04x} 150 12" for i in range(12)]
    + [f"2026-11-25T14 rb{i:04x} 150 20" for i in range(12)]
    + [f"2026-11-25T15 rb{i:04x} 150 12" for i in range(12)])

# Round-7 kill-switch window replay, 05:49Z 11-26 shape (W4): adm==new ~16/s
# (no amplification), drop/lag 0, but unrec still advances (producer-seam
# exact-full overflow with linear re-carry) on an image reporting
# prod_bloom_admit. Lone unrec here is WARN-only, never ALERT.
SELF_TEST_R7_KILLSWITCH_HB = """\
2026-11-26T05:49:14Z relay leios votes in=200000 admitted=180000 out=180000 drop=200 lagged=0 subs=19 | leios-guard sib_admitted=95000 new=180000 seen_hit=12000 stale_drop=0 seen_size=8000 unrec=5200 prod_bloom_admit=179000 exact_hit=5000 bloom_hit=174000 bloom_fill=68 bloom_fp_est=3
2026-11-26T05:49:44Z relay leios votes in=200500 admitted=180480 out=180480 drop=200 lagged=0 subs=19 | leios-guard sib_admitted=95480 new=180480 seen_hit=12480 stale_drop=0 seen_size=8000 unrec=5320 prod_bloom_admit=179480 exact_hit=5120 bloom_hit=174360 bloom_fill=68 bloom_fp_est=3
"""

# Re-admission replay (W4 rule (d)): admitted runs 3x first-seen new
# (48/s vs 16/s) with unrec flat and no echo/ratio signal — fires only via
# the admitted/new rule.
SELF_TEST_READMIT_HB = """\
2026-11-26T06:10:00Z relay leios votes in=300000 admitted=270000 out=270000 drop=500 lagged=0 subs=19 | leios-guard sib_admitted=140000 new=270000 seen_hit=20000 stale_drop=0 seen_size=8000 unrec=8000 prod_bloom_admit=269000 exact_hit=8000 bloom_hit=261000 bloom_fill=70 bloom_fp_est=3
2026-11-26T06:10:30Z relay leios votes in=302000 admitted=271440 out=271440 drop=500 lagged=0 subs=19 | leios-guard sib_admitted=141440 new=270480 seen_hit=21440 stale_drop=0 seen_size=8000 unrec=8000 prod_bloom_admit=269480 exact_hit=8480 bloom_hit=261480 bloom_fill=70 bloom_fp_est=3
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
    # Guard suffix: healthy canary parses unrec=0; pre-guard images -> None.
    g = parse_guard_lines(SELF_TEST_CANARY_HEALTHY_HB)
    expect(len(g) == 2 and g[0] is not None and g[0][5] == 0
           and g[1] is not None and g[1][5] == 0,
           f"healthy canary guard should parse unrec=0: {g}")
    g = parse_guard_lines(SELF_TEST_FRA_HEALTHY_HB)
    expect(all(x is None for x in g),
           f"pre-guard image should parse no guard: {g}")
    # Healthy canary window (01:03-01:17Z shape): no rule fires, streak 0.
    storm, reasons, _notes = storm_tick_flags(
        SELF_TEST_CANARY_HEALTHY_HB, network_per_s=4.4)
    expect(not storm and not reasons,
           f"healthy canary should not be stormy: {reasons}")
    streak, lvl, msgs = update_storm_streak(0, SELF_TEST_CANARY_HEALTHY_HB,
                                            network_per_s=4.4)
    expect(streak == 0 and lvl == 0,
           f"healthy canary streak should stay 0: {msgs}")
    streak, lvl, msgs = update_storm_streak(0, SELF_TEST_CANARY_HEALTHY_HB)
    expect(streak == 0 and lvl == 0,
           f"healthy canary without network should stay 0: {msgs}")
    # Storm onset tick B alone: all three rules fire (unrec, ratio, echo).
    storm, reasons, _notes = storm_tick_flags(
        SELF_TEST_STORM_ONSET_B_HB, network_per_s=4.5)
    joined = " ".join(reasons)
    expect(storm and "unrec +134851" in joined
           and "admitted/network" in joined and "admitted~=drop" in joined,
           f"onset tick should trip all three rules: {reasons}")
    # ... and it fires with NO baseline and NO network (rules (a)+(c)).
    storm, reasons, _notes = storm_tick_flags(SELF_TEST_STORM_ONSET_B_HB)
    joined = " ".join(reasons)
    expect(storm and "unrec" in joined and "admitted~=drop" in joined,
           f"onset tick should fire without network/baseline: {reasons}")
    # Two consecutive stormy ticks ALERT (2-tick persistence); one does not.
    streak, lvl, msgs = update_storm_streak(0, SELF_TEST_STORM_ONSET_A_HB,
                                           network_per_s=4.5)
    expect(streak == 1 and lvl == 0,
           f"first stormy tick should confirm, not page: {msgs}")
    streak, lvl, msgs = update_storm_streak(1, SELF_TEST_STORM_ONSET_B_HB,
                                           network_per_s=4.5)
    expect(streak == 2 and lvl == ALERT and "storm signature 2/2" in " ".join(msgs),
           f"second stormy tick should ALERT: {msgs}")
    # A clean tick resets the streak (no flap paging).
    streak, lvl, msgs = update_storm_streak(1, SELF_TEST_CANARY_HEALTHY_HB,
                                           network_per_s=4.4)
    expect(streak == 0 and lvl == 0,
           f"clean tick should reset the streak: {msgs}")
    # Saturated tail: only the unrec rule fires, but twice still ALERTs.
    storm, reasons, _notes = storm_tick_flags(
        SELF_TEST_STORM_PEAK_HB, network_per_s=4.5)
    joined = " ".join(reasons)
    expect(storm and "unrec +497" in joined
           and "admitted/network" not in joined and "admitted~=drop" not in joined,
           f"saturated tail should fire unrec only: {reasons}")
    streak, lvl, _msgs = update_storm_streak(0, SELF_TEST_STORM_PEAK_HB,
                                            network_per_s=4.5)
    expect(streak == 1 and lvl == 0, "saturated tail first tick confirms")
    streak, lvl, msgs = update_storm_streak(streak, SELF_TEST_STORM_PEAK_HB,
                                           network_per_s=4.5)
    expect(streak == 2 and lvl == ALERT,
           f"saturated tail second tick should ALERT: {msgs}")
    # Pre-guard storm shape (no suffix): rule (a) off, no crash.
    storm, _reasons, notes = storm_tick_flags(
        SELF_TEST_FRA_HEALTHY_HB, network_per_s=5.7)
    expect(not storm and "rule (a) off" in " ".join(notes),
           f"pre-guard image should skip rule (a): {notes}")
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
    # On-chain ground truth (W3): share is the fraction of OUR seats present
    # (healthy: 20/20). One 11-25-shaped hour (12/20) WARNs, two consecutive
    # 12-13/20 hours ALERT, split bad hours WARN.
    lvl, _msgs = check_onchain_inclusion(SELF_TEST_ONCHAIN_HEALTHY)
    expect(lvl == 0, f"healthy on-chain week should be ok: {_msgs}")
    lvl, _msgs = check_onchain_inclusion(SELF_TEST_ONCHAIN_ONE_BAD)
    expect(lvl == WARN and "60.0% of seats" in " ".join(_msgs),
           f"one 12/20 on-chain hour should WARN: {_msgs}")
    lvl, _msgs = check_onchain_inclusion(SELF_TEST_ONCHAIN_TWO_BAD)
    expect(lvl == ALERT, f"two consecutive 12-13/20 on-chain hours should ALERT: {_msgs}")
    lvl, _msgs = check_onchain_inclusion(SELF_TEST_ONCHAIN_SPLIT)
    expect(lvl == WARN, f"split bad on-chain hours should WARN, not ALERT: {_msgs}")
    # Round-7 kill-switch window (W4): adm==new ~16/s, no echo, lone unrec
    # advance on a prod_bloom_admit image -> stormy but WARN-only.
    storm, reasons, _notes = storm_tick_flags(
        SELF_TEST_R7_KILLSWITCH_HB, network_per_s=16.0)
    joined = " ".join(reasons)
    expect(storm and "unrec +120" in joined and "admitted/new" not in joined,
           f"kill-switch window should fire unrec only: {reasons}")
    expect(storm_warn_only(SELF_TEST_R7_KILLSWITCH_HB, reasons),
           "kill-switch lone unrec should be WARN-only")
    streak, lvl, msgs = update_storm_streak(0, SELF_TEST_R7_KILLSWITCH_HB,
                                            network_per_s=16.0)
    expect(streak == 1 and lvl == 0,
           f"kill-switch first tick confirms: {msgs}")
    streak, lvl, msgs = update_storm_streak(streak, SELF_TEST_R7_KILLSWITCH_HB,
                                           network_per_s=16.0)
    expect(streak == 2 and lvl == WARN and "WARN" in " ".join(msgs),
           f"kill-switch second tick should WARN, never ALERT: {msgs}")
    # Same lone unrec WITHOUT prod_bloom_admit still ALERTs (pre-round-7).
    streak, lvl, msgs = update_storm_streak(1, SELF_TEST_STORM_PEAK_HB,
                                           network_per_s=4.5)
    expect(streak == 2 and lvl == ALERT,
           f"pre-round-7 lone unrec second tick should ALERT: {msgs}")
    # Re-admission (W4 rule (d)): admitted 3x first-seen new fires, and two
    # consecutive ticks ALERT.
    storm, reasons, _notes = storm_tick_flags(
        SELF_TEST_READMIT_HB, network_per_s=16.0)
    joined = " ".join(reasons)
    expect(storm and "admitted/new 3.0" in joined,
           f"re-admit shape should fire admitted/new: {reasons}")
    streak, lvl, msgs = update_storm_streak(0, SELF_TEST_READMIT_HB,
                                            network_per_s=16.0)
    expect(streak == 1 and lvl == 0,
           f"re-admit first tick confirms: {msgs}")
    streak, lvl, msgs = update_storm_streak(streak, SELF_TEST_READMIT_HB,
                                           network_per_s=16.0)
    expect(streak == 2 and lvl == ALERT and "admitted/new" in " ".join(msgs),
           f"re-admit second tick should ALERT: {msgs}")
    # EB tx store: day D0 = 20000. Rows every 4 h across each day.
    _gb, _gib, _D = 10 ** 9, 1024 * 1024, 86400

    def ebtx_hist(days, surv, cycle=1, free_gib=17, peak=13 * _gb, drain_day=None):
        """days: list of day numbers; surv(day)->survivor bytes. Store grows
        by `peak` between compactions (every `cycle` days, at 18:00)."""
        out = []
        for d in days:
            for h in range(0, 24, 4):
                since = (d % cycle) + h / 24.0
                sz = surv(d) + int(peak * since / cycle)
                if h == 20 and d % cycle == cycle - 1:
                    sz = surv(d)
                out.append(((20000 + d) * _D + h * 3600, sz, 0, free_gib * _gib))
        return out

    def ev(rows, today=10, frac=3600):
        return check_ebtx_store(rows, (20000 + today) * _D + frac)

    flat = lambda d: 84 * _gb + 40_000_000 * d
    lvl, msgs = ev(ebtx_hist(range(0, 10), flat))
    expect(lvl == 0 and "MB/day" in " ".join(msgs),
           f"ebtx steady 40 MB/day should be ok: {msgs}")
    grow = lambda d: 84 * _gb + int(1.5e9 * d)
    lvl, msgs = ev(ebtx_hist(range(0, 10), grow))
    expect(lvl == WARN and msgs[0].startswith("eb-txs survivor grew 1.50"),
           f"ebtx 1.5 GB/day should WARN on the growth line: {msgs}")
    lvl, msgs = ev(ebtx_hist(range(0, 10), flat, free_gib=7))
    expect(lvl == ALERT and msgs[0].startswith("eb-txs volume free 7.0"),
           f"ebtx 7 GiB should ALERT, trigger line first: {msgs}")
    lvl, msgs = ev(ebtx_hist(range(0, 10), flat, free_gib=11))
    expect(lvl == WARN and msgs[0].startswith("eb-txs volume free 11.0"),
           f"ebtx 11 GiB should WARN, trigger line first: {msgs}")
    # F3: the router's summary (first line without note:/info:) is the trigger.
    for rows in (ebtx_hist(range(0, 10), flat, free_gib=7),
                 ebtx_hist(range(0, 2), flat, free_gib=7)):
        _l, m = ev(rows, today=10 if len(rows) > 20 else 2)
        summ = next(x for x in m if not x.startswith(("note:", "info:")))
        expect("< 8 GiB" in summ, f"ebtx ALERT summary must be the free line: {m}")
    # Regression: gross growth + compaction every day, and every 1.5/2 days
    # (a 2-day cycle makes alternating UTC days carry the garbage peak).
    for cyc in (1, 2, 3):
        for today in (10, 11, 12, 13):
            lvl, msgs = ev(ebtx_hist(range(0, today), flat, cycle=cyc), today)
            expect(lvl == 0, f"ebtx cycle {cyc} day {today} must not warn: {msgs}")
    # Discriminating: peak varies per day (daily-max variant would warn/mis-grow).
    peaks = [13, 5, 13, 9, 13, 5, 13, 9, 13, 5, 13, 9]
    rows = []
    for d in range(0, 10):
        rows += [((20000 + d) * _D + h * 3600,
                  flat(d) + (peaks[d] * _gb if h < 20 else 0), 0, 17 * _gib)
                 for h in range(0, 24, 4)]
    lvl, msgs = ev(rows)
    expect(lvl == 0, f"ebtx varying daily peak must not warn: {msgs}")
    # Today's partial-day samples (lower than any past day) must be ignored,
    # and so must a high last sample: only past days' minima count.
    rows = ebtx_hist(range(0, 10), grow)
    low_today = rows + [((20000 + 10) * _D + 60, 1 * _gb, 0, 17 * _gib)]
    l1, _m = ev(rows)
    l2, m2 = ev(low_today)
    expect(l1 == l2 == WARN, f"ebtx today's low sample must be ignored: {m2}")
    # UTC midnight edge: 23:59:59 and 00:00:00 land on different days.
    mid = [((20000 + 3) * _D - 1, 100, 0, 0), ((20000 + 3) * _D, 200, 0, 0)]
    mins = _ebtx_day_minima(mid + [((20000 + 2) * _D, 100, 0, 0)], 20010)
    expect(mins == {20002: 100}, f"ebtx sub-20h days must not count: {mins}")
    two = [((20000 + 3) * _D, 200, 0, 0), ((20000 + 3) * _D + 23 * 3600, 150, 0, 0),
           ((20000 + 4) * _D - 1, 160, 0, 0), ((20000 + 4) * _D, 500, 0, 0),
           ((20000 + 4) * _D + 23 * 3600, 400, 0, 0)]
    mins = _ebtx_day_minima(two, 20010)
    expect(mins == {20003: 150, 20004: 400}, f"ebtx midnight split: {mins}")
    # Mid-drain: dat truncated but the store size (dat+drain) is steady.
    rows = ebtx_hist(range(0, 10), flat)
    rows = [(t, sz, 1, f) if i % 7 == 3 else (t, sz, 0, f)
            for i, (t, sz, _d, f) in enumerate(rows)]
    lvl, msgs = ev(rows)
    expect(lvl == 0 and "drain" not in " ".join(msgs[:1]),
           f"ebtx drain-flag rows with steady size must be ok: {msgs}")
    lvl, msgs = ev(ebtx_hist(range(0, 10), flat, free_gib=7)[:-1]
                   + [((20000 + 9) * _D + 80000, 84 * _gb, 1, 7 * _gib)])
    expect(lvl == ALERT and "drain in progress" in msgs[0],
           f"ebtx drain flag should be named on the alert: {msgs}")
    # One bad evaluation does not WARN (needs two consecutive).
    spike = ebtx_hist(range(0, 10), flat)
    spike = [(t, sz + (3 * _gb if (20000 + 7) * _D <= t < (20000 + 10) * _D else 0), d, f)
             for (t, sz, d, f) in spike]
    lvl, msgs = ev(spike, today=10)
    expect(lvl == 0, f"ebtx single-evaluation growth must not WARN: {msgs}")
    # Empty / short / partial history: collecting, never a false alarm.
    for rows, td in (([], 10), ("", 10), (ebtx_hist(range(0, 2), grow), 2),
                     (ebtx_hist(range(0, 4), grow), 4)):
        lvl, msgs = ev(rows, today=td)
        expect(lvl == 0 and "collecting" in " ".join(msgs),
               f"ebtx short history should be ok/collecting: {msgs}")
    tsv = "\n".join("\t".join(str(x) for x in r)
                    for r in ebtx_hist(range(0, 10), grow)) + "\ngarbage\n"
    lvl, _m = ev(tsv)
    expect(lvl == WARN, "ebtx TSV text input should parse and WARN")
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
