#!/usr/bin/env python3
"""Leios propagation timing: every stage we can observe, as CDFs.

Reads a bounded tail of the producer's node.log and joins the four record shapes that carry a
timestamp, then renders one page of empirical CDFs. Stages, in pipeline order:

  announce -> closure    the EB's transaction closure is in hand      (seen2closure)
  announce -> cast       our vote is signed                           (seen2cast)
  closure  -> cast       signing cost alone                           (derived)
  cast     -> serve      the vote reaches a peer's socket             (VTRACE join)
  serve    -> recv       the vote comes back to us                    (VTRACE join)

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
import subprocess
import sys

CAST = re.compile(
    r"^(?P<ts>\S+) .*vote cast pool=(?P<pool>[0-9a-f]+) seat=(?P<seat>\d+) rb=(?P<rb>[0-9a-f]+) "
    r"pos=(?P<pos>\d+)/(?P<n>\d+) t=(?P<t>\d+) seen2closure=(?P<s2c>\d+) seen2cast=(?P<s2v>\d+)")
HELD = re.compile(
    r"closure held rb=(?P<rb>[0-9a-f]+) eb=(?P<eb>[0-9a-f]+) announce=(?P<slot>\d+) "
    r"txs=(?P<txs>\d+) bytes=(?P<bytes>\d+) waitMs=(?P<wait>\d+)")
VTRACE = re.compile(
    r"VTRACE hop=(?P<hop>\w+) rb=(?P<rb>[0-9a-f]+) seat=(?P<seat>\d+) t=(?P<t>\d+) "
    r"node=(?P<node>\S+) link=(?P<link>\S+)(?: n=(?P<n>\d+))?(?: pos=(?P<pos>\d+))?")
FETCH = re.compile(
    r"closure fetch attempt #(?P<n>\d+): EB (?P<eb>[0-9a-f]+) \(announce slot (?P<slot>\d+)\) "
    r"source (?P<src>\S+) . (?P<outcome>[A-Z_]+)")


def collect(lines, own_seats, join_ms):
    """One pass over the log. Returns per-stage sample lists plus the per-peer round-trip split."""
    stages = collections.defaultdict(list)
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
            continue
        m = HELD.search(ln)
        if m:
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
    for key, (t, _) in recv.items():
        if key in serve:
            dt = t - serve[key][0]
            if 0 <= dt <= join_ms:
                stages["serve_recv"].append(dt)
            else:
                dropped["serve_recv"] += 1
        elif key[1] not in own_seats:
            foreign_first[key] = t

    stages["fetch_attempts"] = sorted(fetch_attempts.values())
    return stages, peer_rt, fetch_outcome, ebs, foreign_first, dropped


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


STAGES = [
    ("announce_closure", "announce &rarr; closure", "#0E8C7C",
     "The EB's whole transaction closure is in hand. This is EB acquisition, and it dominates."),
    ("announce_cast", "announce &rarr; cast", "#2E6FB7",
     "Our vote is signed. Tracks closure almost exactly &mdash; signing itself is nearly free."),
    ("closure_cast", "closure &rarr; cast", "#7A5AA8",
     "Signing cost alone, once the closure is held."),
    ("cast_serve", "cast &rarr; serve", "#B26436",
     "Signed vote reaches a peer's socket. Our egress delay."),
    ("serve_recv", "serve &rarr; recv", "#B8403C",
     "The vote comes back to us. Upper bound: our notify poll cadence is inside it."),
    ("closure_wait", "closure wait", "#5B6A6E",
     "waitMs as the closure assembler reports it, independent of the announce join."),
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
  <p>Every stage between seeing a block announced and our vote coming back to us, drawn as an
     empirical CDF over {n_total} observations. Read a curve left to right: the height at any
     x&nbsp;ms is the fraction of samples that finished by then. A curve that climbs early and
     steeply is fast and consistent; a long flat tail on the right is the part that loses
     certificates, because a certificate freezes the instant verified weight crosses &tau;.</p>
</header>

<dl class="stats">{stats}</dl>

<section class="card">
  <h2>All stages</h2>
  <p class="note">Log-scaled x-axis &mdash; the stages differ by three orders of magnitude.
     Click a stage to toggle it. Hover for the value at a percentile.</p>
  <canvas id="main" width="1120" height="470"></canvas>
  <div class="legend" id="legend"></div>
  {drop_note}
</section>

<section>
  <h2>Percentiles</h2>
  <p class="note">The same data as a table. p99 minus p50 is the width of the tail that decides
     whether a vote lands inside the certificate or after it.</p>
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


def render(stages, peer_rt, fetch_outcome, ebs, foreign, out, mb, window,
           dropped, join_ms, link_cap=40):
    series, rows = [], []
    for key, label, color, blurb in STAGES:
        xs = stages.get(key, [])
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

    if foreign:
        fh = ('<p class="note" style="margin:0">'
              f"{len(foreign)} foreign vote arrivals observed. "
              "All-seat tracing is on.</p>")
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

    stamps = [ln[:20] for ln in lines if ln[:4] == "2026"]
    if stamps:
        window = f"{stamps[0][:16]}Z &rarr; {stamps[-1][:16]}Z"

    stages, peer_rt, fetch_outcome, ebs, foreign, dropped = collect(
        lines, set(), a.join_window_ms)
    n = render(stages, peer_rt, fetch_outcome, ebs, foreign, a.out, a.mb, window,
               dropped, a.join_window_ms)
    for key, label, *_ in STAGES:
        xs = stages.get(key, [])
        print(f"  {label.replace('&rarr;','->'):24} n={len(xs):<6} "
              f"p50={fmt(pct(xs,50)).replace('&ndash;','-')}", file=sys.stderr)
    for k, v in dropped.items():
        print(f"  dropped {v} {k} pairs > {a.join_window_ms}ms apart", file=sys.stderr)
    print(f"wrote {a.out}: {n} observations, {len(peer_rt)} links", file=sys.stderr)


if __name__ == "__main__":
    main()
