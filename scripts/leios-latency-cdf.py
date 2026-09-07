#!/usr/bin/env python3
"""Leios propagation timing: every stage we can observe, as CDFs.

Reads a bounded tail of the producer's node.log and joins the four record shapes that carry a
timestamp, then renders one page of empirical CDFs. Stages, in pipeline order:

  announce -> closure    the EB's transaction closure is in hand      (seen2closure)
  announce -> cast       our vote is signed                           (seen2cast)
  closure  -> cast       signing cost alone                           (derived)
  cast     -> serve      the vote reaches a peer's socket             (VTRACE join)
  serve    -> recv       the vote comes back to us                    (VTRACE join)

The chart draws the four DISJOINT stages plus exactly one total, `announce -> foreign vote seen`,
the true end-to-end. `announce -> cast` is by construction the sum of the two stages either side of
it, so as a curve it only restates them; it stays in the percentile table, as does the `closure
wait` diagnostic. Every row is still reported on stdout and in the table -- only the plot is
trimmed.

`serve -> recv` is measured on our notify long-poll, so it is an upper bound on true propagation:
our own polling cadence is inside it. Per-peer *ranking* is unaffected.

With -Dcardano.bean.leios.vote.trace.seats=all the VTRACE stream widens from our seats to the whole
committee, and the foreign-vote arrival CDF below stops being empty.
"""
import argparse
import collections
import datetime
import html
import json
import re
import statistics
import glob
import os
import subprocess
import sys

CAST = re.compile(
    r"^(?P<ts>\S+) .*vote cast pool=(?P<pool>[0-9a-f]+) seat=(?P<seat>\d+) rb=(?P<rb>[0-9a-f]+) "
    r"pos=(?P<pos>\d+)/(?P<n>\d+) t=(?P<t>\d+) seen2closure=(?P<s2c>\d+) seen2cast=(?P<s2v>\d+)")
HELD = re.compile(
    r"closure held rb=(?P<rb>[0-9a-f]+) eb=(?P<eb>[0-9a-f]+) announce=(?P<slot>\d+) "
    r"txs=(?P<txs>\d+) bytes=(?P<bytes>\d+) waitMs=(?P<wait>\d+)")
ANNOUNCE_SLOT = re.compile(r"announce slot (?P<slot>\d+)")
VTRACE = re.compile(
    r"VTRACE hop=(?P<hop>\w+) rb=(?P<rb>[0-9a-f]+) seat=(?P<seat>\d+) t=(?P<t>\d+) "
    r"node=(?P<node>\S+) link=(?P<link>\S+)(?: n=(?P<n>\d+))?(?: pos=(?P<pos>\d+))?")
# A foreign pool's vote carries no cast time we can see, so its arrival is timed against the
# announcing block's slot. That needs slot->wall-clock, which is DERIVED from the log rather than
# hardcoded: every cast line carries both an absolute t= and the slot it was cast in, so genesis
# falls straight out of t - slot*SLOT_MS. A hardcoded constant is exactly the kind of thing that is
# silently wrong for a whole epoch after a network respin.
SLOT_MS = 1000
NOW_SLOT = re.compile(r"announce slot (?P<a>\d+), now (?P<now>\d+)")

FETCH = re.compile(
    r"closure fetch attempt #(?P<n>\d+): EB (?P<eb>[0-9a-f]+) \(announce slot (?P<slot>\d+)\) "
    r"source (?P<src>\S+) . (?P<outcome>[A-Z_]+)")


def collect(lines, own_seats, join_ms):
    """One pass over the log. Returns per-stage sample lists plus the per-peer round-trip split."""
    stages = collections.defaultdict(list)
    announce_slot, genesis_votes = {}, []
    serve, recv = {}, {}
    peer_rt = collections.defaultdict(list)
    fetch_attempts, fetch_outcome = {}, collections.Counter()
    ebs = []
    foreign_first = {}          # (rb, seat) -> first arrival of a seat that is not ours
    cast_t = {}

    for ln in lines:
        m = CAST.search(ln)
        if m:
            s2c, s2v = int(m["s2c"]), int(m["s2v"])
            stages["announce_closure"].append(s2c)
            stages["announce_cast"].append(s2v)
            stages["closure_cast"].append(max(0, s2v - s2c))
            cast_t[(m["rb"], int(m["seat"]))] = int(m["t"])
            own_seats.add(int(m["seat"]))
            ns = NOW_SLOT.search(ln)
            if ns:
                announce_slot[m["rb"]] = int(ns["a"])
                genesis_votes.append(int(m["t"]) - int(ns["now"]) * SLOT_MS)
            continue
        m = HELD.search(ln)
        if m:
            announce_slot[m["rb"]] = int(m["slot"])
            stages["closure_wait"].append(int(m["wait"]))
            ebs.append((int(m["txs"]), int(m["bytes"]), int(m["wait"])))
            continue
        m = VTRACE.search(ln)
        if m:
            key, t, hop = (m["rb"], int(m["seat"])), int(m["t"]), m["hop"]
            if hop == "serve":
                if key not in serve or t < serve[key][0]:
                    serve[key] = (t, m["link"])
            elif hop == "recv":
                if key not in recv or t < recv[key][0]:
                    recv[key] = (t, m["link"])
            continue
        m = FETCH.search(ln)
        if m:
            eb, n = m["eb"], int(m["n"])
            fetch_attempts[eb] = max(fetch_attempts.get(eb, 0), n)
            fetch_outcome[m["outcome"]] += 1

    # Every vote we serve is fanned out to many inbound links, but it only ever comes BACK over
    # the single outbound link we dial (hop=recv carries link=out for all of them). So a per-peer
    # round trip does not exist in this data. What does exist, and is keyed on the serve link, is
    # the egress delay to each peer and how long after that serve the vote returned -- i.e. the
    # cost of a peer's position in our fan-out, not that peer's own latency.
    # Genesis from the log's own (t, slot) pairs; the median absorbs the sub-slot jitter in when a
    # cast lands inside its slot. Without a single pair we cannot time foreign arrivals at all.
    genesis_ms = statistics.median(genesis_votes) if genesis_votes else None

    # A vote stays in the egress buffer and is re-broadcast to peers that subscribe later, so a
    # naive join yields deltas of hours. Those are re-broadcasts, not latency: a vote is only
    # useful inside its window (announce+3..+7). Anything past join_ms is dropped and COUNTED --
    # a silent cap here would read as "egress is fast" when it is really "we ignored the slow half".
    dropped = collections.Counter()
    for key, (t, link) in serve.items():
        if key in cast_t:
            dt = t - cast_t[key]
            if 0 <= dt <= join_ms:
                stages["cast_serve"].append(dt)
                peer_rt[link].append(dt)
            else:
                dropped["cast_serve"] += 1
    # Classify by whose SEAT it is, not by whether a serve record exists. Under all-seat tracing we
    # also relay other pools' votes, so a foreign vote has a serve record too -- joining on that
    # would file it as a round trip with a ~0ms delta and quietly empty the diffusion curve.
    for key, (t, _) in recv.items():
        if key[1] in own_seats:
            if key in serve:
                dt = t - serve[key][0]
                if 0 <= dt <= join_ms:
                    stages["serve_recv"].append(dt)
                else:
                    dropped["serve_recv"] += 1
            continue
        foreign_first[key] = t
        slot = announce_slot.get(key[0])
        if slot is not None and genesis_ms is not None:
            dt = t - (genesis_ms + slot * SLOT_MS)
            if 0 <= dt <= join_ms:
                stages["announce_foreign"].append(dt)
            else:
                dropped["announce_foreign"] += 1

    stages["fetch_attempts"] = sorted(fetch_attempts.values())
    return stages, peer_rt, fetch_outcome, ebs, foreign_first, dropped


# The instant the current closure/vote configuration went live: bundle 44b7104ef, which removed
# blind dial-all (closure.offerOnly), on top of vote.validate=enforce armed minutes earlier.
#
# Everything BEFORE this measures a different system and must not be mixed in. The pre-offerOnly
# producer dialled the whole ring for every EB -- 9.1 dials per EB, EB_ABSENT 1023 against SERVED
# 135 -- and pre-enforce it cast votes on closures it had not validated. Both distort exactly the
# curves this page draws. The producer log is rotated often enough that this mostly bites the relay
# CSVs, which are append-only and otherwise drag in days of the old behaviour.
CONFIG_EPOCH = "2026-09-04T23:56"


def relay_rows(dirpath, since=None):
    """Per-region diffusion CSVs the relays already write, one row per announced point.

    Columns are relative to that relay's first sighting, so ext_announce_ms / int_announce_ms say
    how much LATER each source announced a point the relay had already seen. The interesting
    quantity is which source leads: if the internal mesh is consistently first, the six-machine
    anycast fleet is earning its keep; if external leads, we are learning from the network and the
    mesh is only fanning out.
    """
    out = {}
    for f in sorted(glob.glob(os.path.join(dirpath, "*.csv"))):
        region = os.path.splitext(os.path.basename(f))[0]
        rows = []
        with open(f, errors="replace") as fh:
            head = fh.readline().strip().split(",")
            if "slot" not in head:      # a tail without its header line
                fh.seek(0)
                head = ("first_seen_iso,slot,hash,announce_ms,ext_announces,int_announces,n_pulls,"
                        "ext_pulls,int_pulls,first_pull_ms,first_pull_class,first_pull_peer,"
                        "ext_first_pull_ms,int_first_pull_ms,ext_announce_ms,int_announce_ms"
                        ).split(",")
            idx = {k: i for i, k in enumerate(head)}
            for ln in fh:
                c = ln.rstrip("\n").split(",")
                if len(c) < len(head):
                    continue

                def num(k):
                    try:
                        return float(c[idx[k]])
                    except (ValueError, KeyError, IndexError):
                        return None

                if since and c[0][: len(since)] < since:
                    continue
                rows.append({"ext_ann": num("ext_announce_ms"), "int_ann": num("int_announce_ms"),
                             "first_pull": num("first_pull_ms"),
                             "cls": c[idx["first_pull_class"]] if "first_pull_class" in idx else ""})
        if rows:
            out[region] = rows
    return out


def pct(xs, q):
    if not xs:
        return None
    s = sorted(xs)
    i = min(len(s) - 1, max(0, int(round(q / 100 * (len(s) - 1)))))
    return s[i]


def cdf_points(xs, cap=400):
    """Down-sample to at most `cap` (value, cumulative-fraction) pairs for the canvas."""
    if not xs:
        return []
    s = sorted(xs)
    n = len(s)
    step = max(1, n // cap)
    pts = [[s[i], (i + 1) / n] for i in range(0, n, step)]
    if pts[-1][0] != s[-1]:
        pts.append([s[-1], 1.0])
    return pts


# (key, label, colour, plotted, blurb). `plotted` picks the CDF curves: the four disjoint stages
# plus ONE total. A cumulative row whose curve is just the sum of the stages under it teaches the
# reader nothing the stage curves do not, and three near-parallel curves crowd the ones that carry
# the signal. Unplotted rows are still measured, tabulated and printed.
STAGES = [
    ("announce_closure", "announce &rarr; closure", "#0E8C7C", True,
     "The EB's whole transaction closure is in hand. This is EB acquisition, and it dominates."),
    ("announce_cast", "announce &rarr; cast", "#2E6FB7", False,
     "Our vote is signed. Tracks closure almost exactly &mdash; signing itself is nearly free. "
     "Table only: it is announce &rarr; closure plus closure &rarr; cast, both drawn above."),
    ("closure_cast", "closure &rarr; cast", "#7A5AA8", True,
     "Signing cost alone, once the closure is held."),
    ("cast_serve", "cast &rarr; serve", "#B26436", True,
     "Signed vote reaches a peer's socket. Our egress delay."),
    ("serve_recv", "serve &rarr; recv", "#B8403C", True,
     "The vote comes back to us. Upper bound: our notify poll cadence is inside it."),
    ("announce_foreign", "announce &rarr; foreign vote seen", "#1F8FA8", True,
     "Another pool's vote reaches us, timed from the announcing block's slot. This is network "
     "diffusion as we observe it, and it is the only curve here we do not control."),
    ("closure_wait", "closure wait", "#5B6A6E", False,
     "waitMs as the closure assembler reports it, independent of the announce join. Table only: "
     "an auxiliary diagnostic, not a leg of the ladder."),
]

PAGE = """<title>Leios Timing Ladder</title>
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Bricolage+Grotesque:opsz,wght@12..96,500;12..96,700&family=IBM+Plex+Mono:wght@400;600&family=Instrument+Sans:wght@400;500;600&display=swap">
<style>
:root {{
  --ground:#F6F9FA; --surface:#FFFFFF; --sunk:#EDF2F2; --line:#D7E0E1;
  --ink:#101719; --muted:#5B6A6E; --faint:#93A2A5;
  --accent:#0E8C7C; --grid:#E4EBEC; --bad:#B8403C;
}}
@media (prefers-color-scheme: dark) {{
  :root:not([data-theme="light"]) {{
    --ground:#0C1214; --surface:#131B1D; --sunk:#0F1719; --line:#253134;
    --ink:#E3EAEB; --muted:#8B9B9F; --faint:#5E6E72;
    --accent:#3FD0B4; --grid:#1C2528; --bad:#D9615C;
  }}
}}
:root[data-theme="dark"] {{
  --ground:#0C1214; --surface:#131B1D; --sunk:#0F1719; --line:#253134;
  --ink:#E3EAEB; --muted:#8B9B9F; --faint:#5E6E72;
  --accent:#3FD0B4; --grid:#1C2528; --bad:#D9615C;
}}
* {{ box-sizing:border-box; }}
body {{ margin:0; background:var(--ground); color:var(--ink);
  font-family:"Instrument Sans",system-ui,-apple-system,sans-serif; font-size:15px; line-height:1.55; }}
.wrap {{ max-width:1180px; margin:0 auto; padding:40px 28px 72px; display:flex; flex-direction:column; gap:30px; }}
h1 {{ font-family:"Bricolage Grotesque","Instrument Sans",sans-serif; font-weight:700;
  font-size:clamp(30px,4vw,44px); letter-spacing:-.02em; margin:0 0 6px; text-wrap:balance; }}
header p {{ margin:0; color:var(--muted); max-width:68ch; }}
.eyebrow {{ font-family:"IBM Plex Mono",monospace; font-size:11.5px; letter-spacing:.14em;
  text-transform:uppercase; color:var(--accent); margin:0 0 10px; }}
h2 {{ font-family:"Bricolage Grotesque",sans-serif; font-size:19px; font-weight:600;
  margin:0 0 4px; letter-spacing:-.01em; }}
p.note {{ margin:0 0 16px; color:var(--muted); font-size:13.5px; max-width:74ch; }}
.stats {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(150px,1fr)); gap:1px;
  background:var(--line); border:1px solid var(--line); border-radius:10px; overflow:hidden; }}
.stat {{ background:var(--surface); padding:15px 17px; }}
.stat dt {{ font-size:11.5px; letter-spacing:.09em; text-transform:uppercase; color:var(--muted); margin:0 0 6px; }}
.stat dd {{ margin:0; font-family:"IBM Plex Mono",monospace; font-weight:600; font-size:24px;
  font-variant-numeric:tabular-nums; letter-spacing:-.02em; }}
.stat dd small {{ font-size:12.5px; font-weight:400; color:var(--muted); margin-left:3px; }}
.card {{ background:var(--surface); border:1px solid var(--line); border-radius:11px; padding:20px 22px; }}
canvas {{ width:100%; height:auto; display:block; touch-action:none; }}
.legend {{ display:flex; flex-wrap:wrap; gap:8px 18px; margin:14px 0 0; font-size:12.5px; }}
.legend button {{ font:inherit; font-size:12.5px; display:inline-flex; align-items:center; gap:7px;
  background:none; border:0; padding:2px 0; cursor:pointer; color:var(--ink); }}
.legend button[aria-pressed="false"] {{ color:var(--faint); text-decoration:line-through; }}
.legend i {{ width:15px; height:3px; border-radius:2px; display:inline-block; flex:none; }}
.legend em {{ font-style:normal; font-family:"IBM Plex Mono",monospace; font-size:11px; color:var(--muted); }}
table {{ width:100%; border-collapse:collapse; font-family:"IBM Plex Mono",monospace;
  font-size:12.5px; font-variant-numeric:tabular-nums; }}
th, td {{ text-align:right; padding:7px 10px; border-bottom:1px solid var(--line); white-space:nowrap; }}
th:first-child, td:first-child {{ text-align:left; }}
thead th {{ font-family:"Instrument Sans",sans-serif; font-size:11px; letter-spacing:.07em;
  text-transform:uppercase; color:var(--muted); font-weight:500; }}
tbody tr:last-child td {{ border-bottom:0; }}
td.slow {{ color:var(--bad); font-weight:600; }}
td.dim {{ color:var(--faint); }}
.scroll {{ overflow-x:auto; }}
.grid2 {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(330px,1fr)); gap:18px; }}
.empty {{ color:var(--faint); font-size:13px; font-style:italic; padding:10px 0; }}
footer {{ color:var(--faint); font-size:12.5px; border-top:1px solid var(--line); padding-top:18px; }}
footer code {{ font-family:"IBM Plex Mono",monospace; color:var(--muted); font-size:12px; }}
</style>

<div class="wrap">
<header>
  <p class="eyebrow">musashi &middot; magic 164 &middot; {window}</p>
  <h1>Leios Timing Ladder</h1>
  <p>Every stage between seeing a block announced and our vote coming back to us, measured over
     {n_total} observations and drawn as empirical CDFs. Read a curve left to right: the height at
     any x&nbsp;ms is the fraction of samples that finished by then. A curve that climbs early and
     steeply is fast and consistent; a long flat tail on the right is the part that loses
     certificates, because a certificate freezes the instant verified weight crosses &tau;.</p>
</header>

<dl class="stats">{stats}</dl>

<section class="card">
  <h2>Stages, and one total</h2>
  <p class="note">The four disjoint stages of the ladder, plus one total &mdash;
     <em>announce &rarr; foreign vote seen</em>, the end-to-end. <em>announce &rarr; cast</em> is
     the sum of the two stages either side of it, so it is left to the table below, as is the
     <em>closure wait</em> diagnostic. Log-scaled x-axis: the stages differ by three orders of
     magnitude. Click a stage to toggle it. Hover for the value at a percentile.</p>
  <canvas id="main" width="1120" height="470"></canvas>
  <div class="legend" id="legend"></div>
  {drop_note}
</section>

<section>
  <h2>Percentiles</h2>
  <p class="note">Every stage, including the two the chart leaves out. p99 minus p50 is the width
     of the tail that decides whether a vote lands inside the certificate or after it.</p>
  <div class="card scroll">
    <table>
      <thead><tr><th>Stage</th><th>n</th><th>p10</th><th>p50</th><th>p90</th><th>p99</th><th>max</th></tr></thead>
      <tbody>{rows}</tbody>
    </table>
  </div>
</section>

<section>
  <h2>Egress delay by peer</h2>
  <p class="note">cast &rarr; serve, split by the link the vote went out on: how long after signing
     each peer actually got it. Votes return over one link only, so a per-peer <em>round trip</em>
     does not exist in this data &mdash; this is the cost of a peer's position in our fan-out, which
     is the part we control.</p>
  <div class="card scroll">{peers}</div>
</section>

{relay_block}

<section class="grid2">
  <div class="card">
    <h2>Closure fetch attempts</h2>
    <p class="note">How many peers we had to ask before an EB's closure was complete.</p>
    {fetch}
  </div>
  <div class="card">
    <h2>Foreign vote arrivals</h2>
    <p class="note">Other pools' votes, timed as we see them. Needs
      <code>-Dcardano.bean.leios.vote.trace.seats=all</code>.</p>
    {foreign}
  </div>
</section>

<script>
const SERIES = {series_json};
const cv = document.getElementById("main"), cx = cv.getContext("2d");
const on = new Set(SERIES.filter(s => s.pts.length).map(s => s.key));
const css = k => getComputedStyle(document.body).getPropertyValue(k).trim();
const PAD = {{l: 58, r: 16, t: 14, b: 40}};
let hoverX = null;

function lo() {{ return 1; }}
function hi() {{
  let m = 10;
  SERIES.forEach(s => {{ if (on.has(s.key) && s.pts.length) m = Math.max(m, s.pts[s.pts.length-1][0]); }});
  return m;
}}
const lx = (v, a, b, w) => PAD.l + (Math.log10(Math.max(v,1)) - Math.log10(a)) / (Math.log10(b) - Math.log10(a)) * w;

function draw() {{
  const W = cv.width, H = cv.height, w = W - PAD.l - PAD.r, h = H - PAD.t - PAD.b;
  const a = lo(), b = hi();
  cx.clearRect(0, 0, W, H);
  cx.font = '11px "IBM Plex Mono", monospace';
  cx.strokeStyle = css("--grid"); cx.fillStyle = css("--muted"); cx.lineWidth = 1;
  for (let f = 0; f <= 1.0001; f += 0.25) {{
    const y = PAD.t + h - f * h;
    cx.beginPath(); cx.moveTo(PAD.l, y); cx.lineTo(W - PAD.r, y); cx.stroke();
    cx.textAlign = "right"; cx.fillText((f * 100).toFixed(0) + "%", PAD.l - 9, y + 4);
  }}
  cx.textAlign = "center";
  for (let e = 0; e <= 6; e++) {{
    const v = Math.pow(10, e);
    if (v < a || v > b * 1.5) continue;
    const x = lx(v, a, b, w);
    cx.beginPath(); cx.moveTo(x, PAD.t); cx.lineTo(x, PAD.t + h); cx.stroke();
    cx.fillText(v >= 1000 ? (v / 1000) + "s" : v + "ms", x, PAD.t + h + 18);
  }}
  cx.lineWidth = 2; cx.lineJoin = "round";
  SERIES.forEach(s => {{
    if (!on.has(s.key) || !s.pts.length) return;
    cx.strokeStyle = s.color; cx.beginPath();
    s.pts.forEach((p, i) => {{
      const x = lx(p[0], a, b, w), y = PAD.t + h - p[1] * h;
      i ? cx.lineTo(x, y) : cx.moveTo(x, y);
    }});
    cx.stroke();
  }});
  if (hoverX !== null && hoverX > PAD.l && hoverX < W - PAD.r) {{
    const frac = (hoverX - PAD.l) / w;
    const v = Math.pow(10, Math.log10(a) + frac * (Math.log10(b) - Math.log10(a)));
    cx.strokeStyle = css("--faint"); cx.lineWidth = 1; cx.setLineDash([3, 3]);
    cx.beginPath(); cx.moveTo(hoverX, PAD.t); cx.lineTo(hoverX, PAD.t + h); cx.stroke();
    cx.setLineDash([]);
    cx.fillStyle = css("--ink"); cx.textAlign = hoverX > W / 2 ? "right" : "left";
    const tx = hoverX + (hoverX > W / 2 ? -8 : 8);
    let row = PAD.t + 14;
    cx.fillText(v >= 1000 ? (v / 1000).toFixed(2) + "s" : Math.round(v) + "ms", tx, row);
    SERIES.forEach(s => {{
      if (!on.has(s.key) || !s.pts.length) return;
      let f = 0;
      for (const p of s.pts) {{ if (p[0] <= v) f = p[1]; else break; }}
      row += 15; cx.fillStyle = s.color;
      cx.fillText(s.label.replace(/&rarr;/g, "\\u2192") + "  " + (f * 100).toFixed(0) + "%", tx, row);
    }});
  }}
}}
cv.addEventListener("pointermove", e => {{
  const r = cv.getBoundingClientRect();
  hoverX = (e.clientX - r.left) * (cv.width / r.width); draw();
}});
cv.addEventListener("pointerleave", () => {{ hoverX = null; draw(); }});

const leg = document.getElementById("legend");
SERIES.forEach(s => {{
  const b = document.createElement("button");
  b.type = "button";
  b.setAttribute("aria-pressed", String(on.has(s.key)));
  b.innerHTML = `<i style="background:${{s.color}}"></i>${{s.label}} <em>n=${{s.n}}</em>`;
  b.disabled = !s.pts.length;
  b.addEventListener("click", () => {{
    on.has(s.key) ? on.delete(s.key) : on.add(s.key);
    b.setAttribute("aria-pressed", String(on.has(s.key)));
    draw();
  }});
  leg.appendChild(b);
}});
matchMedia("(prefers-color-scheme: dark)").addEventListener("change", draw);
draw();
</script>

<footer>
  Generated {now} from a {mb} MB tail of the leios producer's node.log.
  Regenerate with <code>scripts/leios-latency-cdf.py</code>.
  <code>serve &rarr; recv</code> includes our notify poll cadence and is an upper bound.
</footer>
</div>
"""


def fmt(v):
    if v is None:
        return "&ndash;"
    return f"{v/1000:.2f}s" if v >= 1000 else f"{v}ms"


def relay_section(relay):
    """A per-region table plus the CDF series for the fleet's own view of diffusion."""
    if not relay:
        return ("", [])
    series, body = [], []
    all_ext, all_int = [], []
    for region, rows in sorted(relay.items()):
        ext = [r["ext_ann"] for r in rows if r["ext_ann"] is not None]
        itn = [r["int_ann"] for r in rows if r["int_ann"] is not None]
        pull = [r["first_pull"] for r in rows if r["first_pull"] is not None]
        n_int = sum(1 for r in rows if r["cls"] == "int")
        all_ext += ext
        all_int += itn
        share = 100 * n_int / len(rows) if rows else 0
        body.append(
            f"<tr><td>{html.escape(region)}</td><td>{len(rows)}</td>"
            f"<td>{fmt(pct(itn,50))}</td><td>{fmt(pct(ext,50))}</td>"
            f"<td>{fmt(pct(pull,50))}</td><td>{share:.0f}%</td></tr>")
    series.append({"key": "relay_int", "label": "relay: mesh announce", "color": "#0E8C7C",
                   "n": len(all_int), "pts": cdf_points([x for x in all_int if x >= 0])})
    series.append({"key": "relay_ext", "label": "relay: external announce", "color": "#B26436",
                   "n": len(all_ext), "pts": cdf_points([x for x in all_ext if x >= 0])})
    tbl = ("<table><thead><tr><th>Region</th><th>points</th><th>mesh announce p50</th>"
           "<th>external announce p50</th><th>first pull p50</th><th>pulled from mesh</th>"
           f"</tr></thead><tbody>{''.join(body)}</tbody></table>")
    return (tbl, series)


def render(stages, peer_rt, fetch_outcome, ebs, foreign, out, mb, window,
           dropped, join_ms, relay=None, link_cap=40):
    series, rows = [], []
    for key, label, color, plotted, blurb in STAGES:
        xs = stages.get(key, [])
        if plotted:
            series.append({"key": key, "label": label, "color": color,
                           "n": len(xs), "pts": cdf_points(xs)})
        cls = ' class="dim"' if not xs else ""
        rows.append(
            f"<tr><td{cls} title=\"{html.escape(blurb, quote=True)}\">{label}</td>"
            f"<td{cls}>{len(xs)}</td>"
            + "".join(f"<td{cls}>{fmt(pct(xs, q))}</td>" for q in (10, 50, 90, 99))
            + f"<td{cls}>{fmt(max(xs) if xs else None)}</td></tr>")

    ranked = sorted(((k, v) for k, v in peer_rt.items() if len(v) >= 3),
                    key=lambda kv: pct(kv[1], 50))
    n_links = len(ranked)
    shown = ranked if n_links <= link_cap else ranked[: link_cap // 2] + ranked[-link_cap // 2 :]
    if ranked:
        best = pct(ranked[0][1], 50) or 1
        cells = []
        for link, v in shown:
            med = pct(v, 50) or 0
            slow = ' class="slow"' if med > 4 * best else ""
            cells.append(
                f"<tr><td>{html.escape(link)}</td><td>{len(v)}</td><td>{fmt(pct(v,50))}</td>"
                f"<td>{fmt(pct(v,90))}</td><td{slow}>{med/best:.1f}&times;</td></tr>")
        body = "".join(cells)
        peers = ("<table><thead><tr><th>Link</th><th>n</th><th>p50</th><th>p90</th>"
                 f"<th>vs first</th></tr></thead><tbody>{body}</tbody></table>")
        if n_links > link_cap:
            peers += (f'<p class="note" style="margin:12px 0 0">Showing the fastest and slowest '
                      f"{link_cap // 2} of {n_links} links that carried at least three votes; "
                      "the middle is elided, not excluded from the curves above.</p>")
    else:
        peers = '<p class="empty">No link carried three or more served votes in this window.</p>'

    att = collections.Counter(stages.get("fetch_attempts", []))
    if att:
        top = max(att.values())
        fetch = "<table><tbody>" + "".join(
            f'<tr><td>{n} attempt{"s" if n != 1 else ""}</td><td>{c}</td>'
            f'<td style="width:60%"><span style="display:block;height:11px;border-radius:3px;'
            f'background:var(--accent);width:{100*c/top:.0f}%"></span></td></tr>'
            for n, c in sorted(att.items())) + "</tbody></table>"
        if fetch_outcome:
            fetch += ('<p class="note" style="margin:12px 0 0">Outcomes: '
                      + ", ".join(f"{html.escape(k)} {v}" for k, v in fetch_outcome.most_common())
                      + "</p>")
    else:
        fetch = '<p class="empty">No closure fetch attempts in this window.</p>'

    fx = stages.get("announce_foreign", [])
    if foreign:
        fh = ('<p class="note" style="margin:0">'
              f"<strong>{len(foreign)}</strong> foreign vote arrivals observed across "
              f"{len({k[1] for k in foreign})} seats; {len(fx)} of them joined to an announcing "
              "slot and are drawn as the <em>announce &rarr; foreign vote seen</em> curve above. "
              + (f"p50 {fmt(pct(fx,50))}, p90 {fmt(pct(fx,90))}. " if fx else "")
              + "All-seat tracing is on.</p>")
    else:
        fh = ('<p class="empty">Empty: VTRACE is filtered to our own seats, so other pools\' '
              "votes are received but never timestamped. Restart the producer with "
              "<code>seats=all</code> to fill this in.</p>")

    drop_note = ""
    if dropped:
        drop_note = ('<p class="note" style="margin:14px 0 0">Excluded from the join: '
                     + ", ".join(f"{v} {k.replace('_', ' &rarr; ')}" for k, v in dropped.items())
                     + f" pairs more than {join_ms // 1000}s apart &mdash; those are re-broadcasts "
                     "of an already-cast vote to a peer that subscribed later, not latency.</p>")

    relay_tbl, relay_series = relay_section(relay)
    series += relay_series
    relay_note = (
        "The six anycast relays keep their own diffusion log, one row per announced point, timed "
        "from that relay&rsquo;s first sighting. Both curves are added to the chart above.")
    relay_block = ""
    if relay_tbl:
        relay_block = ('<section><h2>Relay fleet</h2><p class="note">' + relay_note
                       + '</p><div class="card scroll">' + relay_tbl + "</div></section>")

    n_total = sum(len(stages.get(k, [])) for k, *_ in STAGES)
    s2c, s2v = stages.get("announce_closure", []), stages.get("serve_recv", [])
    stats = "".join([
        f'<div class="stat"><dt>Observations</dt><dd>{n_total}</dd></div>',
        f'<div class="stat"><dt>Announce &rarr; closure</dt><dd>{fmt(pct(s2c,50))}'
        f"<small>p50</small></dd></div>",
        f'<div class="stat"><dt>Announce &rarr; closure</dt><dd>{fmt(pct(s2c,90))}'
        f"<small>p90</small></dd></div>",
        f'<div class="stat"><dt>Serve &rarr; recv</dt><dd>{fmt(pct(s2v,50))}<small>p50</small></dd></div>',
        f'<div class="stat"><dt>Fan-out spread</dt><dd>'
        + (f"{(pct(ranked[-1][1],50) or 0)/max(1,(pct(ranked[0][1],50) or 1)):.0f}&times;"
           if len(ranked) > 1 else "&ndash;") + "<small>last vs first peer</small></dd></div>",
        f'<div class="stat"><dt>EBs closed</dt><dd>{len(ebs)}</dd></div>',
    ])

    page = PAGE.format(
        window=html.escape(window), n_total=n_total, stats=stats, rows="".join(rows),
        peers=peers, fetch=fetch, foreign=fh, mb=mb, drop_note=drop_note,
        relay_block=relay_block,
        series_json=json.dumps(series),
        now=datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%MZ"))
    with open(out, "w") as f:
        f.write(page)
    return n_total


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="aarch64-darwin-2.lan")
    ap.add_argument("--log", default="~/bean/leios/node.log")
    ap.add_argument("--mb", type=int, default=60, help="tail size in MB (bounded read; log is >5GB)")
    ap.add_argument("--local", help="read this local file instead of ssh")
    ap.add_argument("--out", default="/tmp/leios-latency.html")
    ap.add_argument("--relay-dir", help="directory of per-region relay-diffusion CSVs")
    ap.add_argument(
        "--since",
        default=CONFIG_EPOCH,
        help="drop producer log lines and relay rows before this ISO instant. Defaults to"
        f" {CONFIG_EPOCH}, when the CURRENT closure/vote configuration went live; pass an"
        " explicit value to widen or narrow. --since '' disables the cut entirely.")
    ap.add_argument("--join-window-ms", type=int, default=120000,
                    help="max cast->serve / serve->recv gap to treat as latency")
    a = ap.parse_args()

    if a.local:
        lines = open(a.local, errors="replace").read().splitlines()
        window = a.local
    else:
        cmd = f"tail -c {a.mb * 1000000} {a.log}"
        print(f"reading {a.mb} MB from {a.host}:{a.log}", file=sys.stderr)
        out = subprocess.run(["ssh", "-o", "BatchMode=yes", a.host, cmd],
                             capture_output=True, text=True, errors="replace")
        if out.returncode:
            sys.exit(f"ssh failed: {out.stderr[:300]}")
        lines = out.stdout.splitlines()
        window = f"{a.mb} MB tail"

    if a.since:
        keep = [ln for ln in lines if not (ln[:4] == "2026" and ln[: len(a.since)] < a.since)]
        print(f"--since {a.since}: kept {len(keep)} of {len(lines)} log lines", file=sys.stderr)
        lines = keep

    stamps = [ln[:20] for ln in lines if ln[:4] == "2026"]
    if stamps:
        window = f"{stamps[0][:16]}Z \u2192 {stamps[-1][:16]}Z"

    stages, peer_rt, fetch_outcome, ebs, foreign, dropped = collect(
        lines, set(), a.join_window_ms)
    relay = relay_rows(a.relay_dir, a.since) if a.relay_dir else {}
    if relay:
        print(f"  relay: {sum(len(v) for v in relay.values())} rows across "
              f"{len(relay)} regions", file=sys.stderr)
    n = render(stages, peer_rt, fetch_outcome, ebs, foreign, a.out, a.mb, window,
               dropped, a.join_window_ms, relay)
    for key, label, *_ in STAGES:
        xs = stages.get(key, [])
        print(f"  {label.replace('&rarr;','->'):24} n={len(xs):<6} "
              f"p50={fmt(pct(xs,50)).replace('&ndash;','-')}", file=sys.stderr)
    for k, v in dropped.items():
        print(f"  dropped {v} {k} pairs > {a.join_window_ms}ms apart", file=sys.stderr)
    print(f"wrote {a.out}: {n} observations, {len(peer_rt)} links", file=sys.stderr)


if __name__ == "__main__":
    main()
