#!/usr/bin/env python3
# Build a roll-call table of Leios committee votes: one row per certified block, one column per
# committee seat, a mark where that seat's pool signed the certificate.
#
# Three sources are joined:
#   * the node's own log  -- the `committee seats:` line emitted at each epoch boundary maps
#                            seat index -> pool-id prefix -> active stake.  This is the ONLY
#                            place the seat ordering exists; the explorer does not publish it.
#   * kleioscan blocks    -- `leios_cert_bitfield` on blocks that carry a certificate.
#   * kleioscan pools     -- pool-id -> ticker, so columns are readable.
#
# The epoch schedule is derived from the chain tip (systemStart = tip.time - tip.slot_no), not
# hardcoded, so a testnet reset does not silently produce a table for the wrong epoch.
#
# `leios_cert_bitfield` as the explorer serves it is the CBOR-encoded `signers` field, so its FIRST
# BYTE IS A CBOR BYTE-STRING HEADER, not seat data: 0x4f = 0x40|15, "byte string of length 15".
# A 116-seat committee needs ceil(116/8) = 15 bytes, and the served value is 16.  Strip byte 0, then
# read MSB-first -- LeiosCert.java:35-43 specifies "MSB-first: voter i <-> bit 7-(i mod 8)".
#
# Two invariants below catch a mis-decode, because a plausible-looking seat set is NOT evidence:
# reading the header as seats makes 0x4f's bit pattern look like "seats 0,1,2,3,6 always sign,
# seats 4,5,7 never sign" in every certificate ever issued, which is exactly the false signal that
# sent an earlier investigation chasing a nonexistent per-pool vote failure.
#   * every certificate must carry >= tau (75%) of committee STAKE -- a decode that yields less is
#     wrong, because such a certificate could not have been produced;
#   * bits past the committee size are padding and must be clear.
#
# Usage:  scripts/leios-vote-table.py [--epoch N] [--out FILE] [--host HOST] [--bit-order msb|lsb]

import argparse, concurrent.futures as cf, json, os, subprocess, time, sys, urllib.request, datetime, html

API = "https://kleioscan.com/api/musashi"
EPOCH_LENGTH = 21600  # slots; magic-164 runs 1-second slots, so 6h epochs


UA = "cardano-bean-leios-vote-table/1.0"


class ExplorerError(RuntimeError):
    """The explorer refused or failed a request.  Individual blocks are allowed to fail."""


def get(path, tries=3):
    """GET one explorer endpoint.  A default urllib user-agent is rejected with 403."""
    last = None
    for attempt in range(tries):
        try:
            req = urllib.request.Request(f"{API}/{path}", headers={"User-Agent": UA,
                                                                   "Accept": "application/json"})
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.load(r)
        except Exception as e:  # transient explorer hiccups are common; back off and retry
            last = e
            time.sleep(1.5 * (attempt + 1))
    raise ExplorerError(f"GET {path} failed after {tries} tries: {last}")


def ssh(host, cmd):
    """Run a command on the node host.  Retries without the agent: it is unreliable here."""
    base = ["ssh", host, cmd]
    p = subprocess.run(base, capture_output=True, text=True)
    if p.returncode != 0 and "agent refused operation" in (p.stderr or ""):
        p = subprocess.run(
            ["ssh", "-o", "IdentityAgent=none", "-o", "IdentitiesOnly=yes",
             "-i", os.path.expanduser("~/.ssh/id_rsa"), host, cmd],
            capture_output=True, text=True)
    if p.returncode == 1 and not (p.stderr or "").strip():
        # grep(1) exits 1 for "no lines matched". That is a DATA condition, not a transport
        # failure: report it as empty output and let the caller say what is actually missing.
        return p.stdout
    if p.returncode != 0:
        sys.exit(f"ssh {host} failed (rc={p.returncode}): {p.stderr.strip()[:400]}")
    return p.stdout


def epoch_of(ts, system_start):
    """Epoch containing an ISO-8601 instant, using the chain's own slot arithmetic."""
    t = datetime.datetime.fromisoformat(ts.replace("Z", "+00:00"))
    return int((t - system_start).total_seconds()) // EPOCH_LENGTH


def load_seats(host, logpath, system_start, epoch):
    """seat index -> (pool-id prefix, active stake) for the requested epoch."""
    # The live log is rotated (disk guard, 512MB) but a `committee seats:` line is emitted
    # only ONCE per epoch, so a rotation can easily discard the only copy for the current
    # epoch -- it did on 2026-09-15. The guard now mirrors these lines into a sidecar that
    # rotation never touches; read both, newest wins.
    sidecar = os.path.join(os.path.dirname(logpath), "committee-seats.log")
    raw = ssh(host, f"grep -ah 'committee seats:' {sidecar} {logpath} 2>/dev/null || true")
    best = None
    for line in raw.splitlines():
        ts, _, rest = line.partition(" ")
        if "committee seats:" not in rest:
            continue
        try:
            if epoch_of(ts, system_start) != epoch:
                continue
        except ValueError:
            continue
        best = rest.split("committee seats:", 1)[1].strip()
    if best is None and not raw.strip():
        sys.exit(
            f"no 'committee seats:' line for epoch {epoch} in {logpath} or its sidecar. "
            "The node emits one per epoch boundary; if the log was just rotated or the node "
            "just restarted, it reappears at the next boundary.")
    if best is None:
        sys.exit(f"no 'committee seats:' line found for epoch {epoch} in {logpath}")
    seats = {}
    for tok in best.split():
        idx, _, body = tok.partition(":")
        prefix, _, stake = body.partition("/")
        if not idx.isdigit() or not prefix:
            continue
        seats[int(idx)] = (prefix, int(stake) if stake.isdigit() else 0)
    return seats


def load_pools():
    """pool-id hex -> ticker, walking the explorer's pagination."""
    out, offset = {}, 0
    while True:
        page = get(f"pools?limit=100&offset={offset}")
        items = page.get("items", [])
        for p in items:
            if p.get("pool_id_hex"):
                out[p["pool_id_hex"]] = p.get("ticker") or p["pool_id_hex"][:8]
        nxt = page.get("next_offset")
        if not items or nxt in (None, offset):
            return out
        offset = nxt


CACHE = os.path.expanduser("~/.cache/leios-vote-table")


def block(n):
    """One block, with its certificate bitfield.  Settled blocks are immutable, so cache them:
    the explorer's list endpoint ignores `offset` and only ever returns the newest 50, so a whole
    epoch has to be walked block by block and a re-run should not re-fetch what it already has."""
    path = os.path.join(CACHE, f"{n}.json")
    if os.path.exists(path):
        try:
            with open(path) as f:
                return json.load(f)
        except (OSError, ValueError):
            pass
    try:
        d = get(f"blocks/{n}")
    except ExplorerError as e:
        # The explorer 500s on the occasional block.  Record it as unreadable rather than losing
        # the whole epoch: the table shows it as a gap, which is honest, and a later run retries it.
        print(f"  ! block {n}: {e}", file=sys.stderr)
        return {"block_no": n, "epoch_no": None, "_unreadable": True}
    os.makedirs(CACHE, exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(d, f)
    os.replace(tmp, path)  # never leave a half-written cache entry behind
    return d


def first_block_of(epoch, lo, hi):
    """Lowest block number whose epoch is >= `epoch`.  Block numbers are contiguous and epoch is
    monotonic in them, so this is a plain binary search over the detail endpoint."""
    while lo < hi:
        mid = (lo + hi) // 2
        e = probe_epoch(mid, hi)
        if e is None:
            return lo  # cannot resolve this boundary; caller falls back to what it has
        if e >= epoch:
            hi = mid
        else:
            lo = mid + 1
    return lo


def probe_epoch(n, hi, span=4):
    """Epoch of block `n`, stepping forward past unreadable blocks."""
    for k in range(span):
        if n + k > hi:
            break
        d = block(n + k)
        if d.get("epoch_no") is not None:
            return d["epoch_no"]
    return None


def load_blocks(epoch, tip_no, jobs):
    """Every block of one epoch, newest first, fetched concurrently."""
    lo = first_block_of(epoch, 1, tip_no)
    hi = first_block_of(epoch + 1, lo, tip_no) - 1
    hi = min(hi, tip_no)
    nums = list(range(lo, hi + 1))
    print(f"epoch {epoch} spans blocks {lo}..{hi} ({len(nums)})")
    out = {}
    with cf.ThreadPoolExecutor(max_workers=jobs) as pool:
        for n, d in zip(nums, pool.map(block, nums)):
            out[n] = d
    bad = [n for n, d in out.items() if d.get("_unreadable")]
    if bad:
        print(f"  {len(bad)} block(s) unreadable and omitted: {bad[:8]}{'...' if len(bad) > 8 else ''}")
    return [out[n] for n in sorted(out, reverse=True) if not out[n].get("_unreadable")]


def signed_stake(signers, seats):
    """Share of committee stake held by a set of seats.  This -- not the signer count -- is what
    tau = 3/4 tests, because seats are stake-weighted."""
    tot = sum(v for _, v in seats.values())
    return 100.0 * sum(seats[i][1] for i in signers if i in seats) / tot if tot else 0.0


TAU = 75.0  # certificate quorum, as a percentage of committee stake


def decode(bitfield, n_seats, order):
    """Bitfield hex -> set of seat indices that signed.  Drops the leading CBOR byte-string header."""
    raw = bytes.fromhex(bitfield)
    need = (n_seats + 7) // 8
    # Strip the CBOR byte-string header by READING it, not by assuming the length. The served value
    # is `signers` as CBOR, so byte 0 is 0x40|len for any len < 24 -- and the encoder is free to pad
    # the string WIDER than ceil(n_seats/8): the respun magic-164 chain's first certificate (block
    # 17532) carried 0x4b + 11 bytes = 88 bits against a 79-seat committee, whose minimum is 10.
    # That certificate is perfectly well-formed -- its highest set bit is 72, inside the committee,
    # and the padding invariant below still proves the decode. Requiring exactly `need` or `need+1`
    # rejected it and, because the check was a SystemExit, took the WHOLE roll call down with it:
    # precisely the failure the padding guard below was softened to avoid ("one bad input must not
    # take the instrument down"), which was never applied to the length check.
    if len(raw) > 1 and (raw[0] & 0xe0) == 0x40 and (raw[0] & 0x1f) == len(raw) - 1:
        raw = raw[1:]          # a well-formed CBOR bstr header; see the note at the top of this file
    if len(raw) * 8 < n_seats:
        raise BitfieldTooShort(len(raw), need, n_seats)
    signed = set()
    for i in range(n_seats):
        byte, bit = raw[i // 8], i % 8
        mask = (0x80 >> bit) if order == "msb" else (1 << bit)
        if byte & mask:
            signed.add(i)
    # Padding past the committee should be clear.  A set padding bit means this ONE certificate
    # disagrees with our seat count, which is worth surfacing -- but it is not grounds to abandon
    # the report.  Measured on epoch 112: of 117 certificates, 116 had their highest set bit at or
    # below seat 112 (exactly the 113-seat committee the node derived) and ONE reached bit 118.
    # The guard used to be a SystemExit, so that single outlier killed the whole roll call -- and,
    # because the hourly monitor reruns this script and reads its HTML, silently froze the monitor
    # on a stale file for three hours.  One bad input must not take the instrument down with it.
    for i in range(n_seats, len(raw) * 8):
        if raw[i // 8] & ((0x80 >> (i % 8)) if order == "msb" else (1 << (i % 8))):
            raise PaddingBitSet(i)
    return signed


class PaddingBitSet(Exception):
    """A certificate set a bit past the committee -- skip that block, keep the report."""

    def __init__(self, bit):
        super().__init__(f"padding bit {bit} set past the committee")
        self.bit = bit


class BitfieldTooShort(Exception):
    """A certificate cannot even address every seat -- skip that block, keep the report.

    Only a bitfield NARROWER than the committee is undecodable; a wider one is padding, which the
    invariant in `decode` already checks. Non-fatal for the same reason PaddingBitSet is.
    """

    def __init__(self, got, need, n_seats):
        super().__init__(f"bitfield is {got} bytes, under the {need} a {n_seats}-seat "
                         f"committee needs")
        self.got, self.need, self.n_seats = got, need, n_seats


PAGE = """<title>Leios Roll Call</title>
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Bricolage+Grotesque:opsz,wght@12..96,500;12..96,700&family=IBM+Plex+Mono:wght@400;600&family=Instrument+Sans:wght@400;500;600&display=swap">
<style>
:root {{
  --ground:#F6F9FA; --surface:#FFFFFF; --sunk:#EDF2F2; --line:#D7E0E1;
  --ink:#101719; --muted:#5B6A6E; --faint:#93A2A5;
  --accent:#0E8C7C; --accent-soft:#DCEFEC;
  --yes:#12876F; --yes-soft:#CDE8E2; --no:#E6ECEC;
  --warn:#B26436; --bad:#B8403C;
}}
@media (prefers-color-scheme: dark) {{
  :root:not([data-theme="light"]) {{
    --ground:#0C1214; --surface:#131B1D; --sunk:#0F1719; --line:#253134;
    --ink:#E3EAEB; --muted:#8B9B9F; --faint:#5E6E72;
    --accent:#3FD0B4; --accent-soft:#12302C;
    --yes:#33BFA4; --yes-soft:#123430; --no:#1A2426;
    --warn:#D08A55; --bad:#D9615C;
  }}
}}
:root[data-theme="dark"] {{
  --ground:#0C1214; --surface:#131B1D; --sunk:#0F1719; --line:#253134;
  --ink:#E3EAEB; --muted:#8B9B9F; --faint:#5E6E72;
  --accent:#3FD0B4; --accent-soft:#12302C;
  --yes:#33BFA4; --yes-soft:#123430; --no:#1A2426;
  --warn:#D08A55; --bad:#D9615C;
}}
* {{ box-sizing:border-box; }}
body {{ margin:0; background:var(--ground); color:var(--ink);
  font-family:"Instrument Sans",system-ui,-apple-system,sans-serif; font-size:15px; line-height:1.55; }}
.wrap {{ max-width:1500px; margin:0 auto; padding:40px 28px 72px; display:flex; flex-direction:column; gap:32px; }}
header h1 {{ font-family:"Bricolage Grotesque","Instrument Sans",sans-serif; font-weight:700;
  font-size:clamp(30px,4vw,46px); letter-spacing:-.02em; margin:0 0 6px; text-wrap:balance; }}
header p {{ margin:0; color:var(--muted); max-width:66ch; }}
.eyebrow {{ font-family:"IBM Plex Mono",monospace; font-size:11.5px; letter-spacing:.14em;
  text-transform:uppercase; color:var(--accent); margin:0 0 10px; }}
.stats {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(160px,1fr)); gap:1px;
  background:var(--line); border:1px solid var(--line); border-radius:10px; overflow:hidden; }}
.stat {{ background:var(--surface); padding:16px 18px; }}
.stat dt {{ font-size:11.5px; letter-spacing:.09em; text-transform:uppercase; color:var(--muted); margin:0 0 6px; }}
.stat dd {{ margin:0; font-family:"IBM Plex Mono",monospace; font-weight:600; font-size:25px;
  font-variant-numeric:tabular-nums; letter-spacing:-.02em; }}
.stat dd small {{ font-size:13px; font-weight:400; color:var(--muted); margin-left:3px; }}
section h2 {{ font-family:"Bricolage Grotesque",sans-serif; font-size:19px; font-weight:600;
  margin:0 0 4px; letter-spacing:-.01em; }}
section > p.note {{ margin:0 0 16px; color:var(--muted); font-size:13.5px; max-width:72ch; }}
.controls {{ display:flex; flex-wrap:wrap; align-items:center; gap:14px 20px; margin:0 0 14px;
  padding:13px 16px; background:var(--surface); border:1px solid var(--line); border-radius:9px; }}
.controls label {{ display:inline-flex; align-items:center; gap:8px; font-size:13.5px; color:var(--ink); }}
.controls input[type=text] {{ font-family:"IBM Plex Mono",monospace; font-size:12.5px; padding:6px 9px;
  border:1px solid var(--line); border-radius:6px; background:var(--ground); color:var(--ink); min-width:230px; }}
.controls input[type=text]:focus-visible {{ outline:2px solid var(--accent); outline-offset:1px; }}
.controls input[type=checkbox] {{ accent-color:var(--accent); width:15px; height:15px; }}
.controls .hint {{ font-family:"IBM Plex Mono",monospace; font-size:11.5px; color:var(--faint); }}
.controls .count {{ margin-left:auto; font-family:"IBM Plex Mono",monospace; font-size:12px;
  color:var(--muted); font-variant-numeric:tabular-nums; }}
.controls button {{ font:inherit; font-size:12.5px; padding:5px 11px; border-radius:6px; cursor:pointer;
  border:1px solid var(--line); background:var(--ground); color:var(--muted); }}
.controls button:hover {{ color:var(--accent); border-color:var(--accent); }}
.legend {{ display:flex; flex-wrap:wrap; gap:18px; font-size:12.5px; color:var(--muted); margin:0 0 14px; }}
.legend span {{ display:inline-flex; align-items:center; gap:7px; }}
.key {{ width:13px; height:13px; border-radius:3px; border:1px solid var(--line); display:inline-block; }}
.key.y {{ background:var(--yes); border-color:var(--yes); }}
.key.n {{ background:var(--no); }}
.key.x {{ background:repeating-linear-gradient(135deg,var(--sunk),var(--sunk) 3px,var(--line) 3px,var(--line) 5px); }}
.scroll {{ overflow:auto; max-height:78vh; border:1px solid var(--line); border-radius:10px; background:var(--surface); }}
table {{ border-collapse:separate; border-spacing:0; font-family:"IBM Plex Mono",monospace;
  font-size:11.5px; font-variant-numeric:tabular-nums; }}
th, td {{ padding:0; border-right:1px solid var(--line); border-bottom:1px solid var(--line); }}
thead th {{ position:sticky; top:0; z-index:3; background:var(--sunk); vertical-align:bottom; }}
th.tick {{ height:104px; width:19px; min-width:19px; padding:6px 0 7px; }}
th.tick i {{ writing-mode:vertical-rl; transform:rotate(180deg); font-style:normal; display:block;
  white-space:nowrap; font-size:10.5px; letter-spacing:.03em; color:var(--muted); }}
th.tick.ours i {{ color:var(--accent); font-weight:600; }}
th.tick .seat {{ display:block; font-size:9px; color:var(--faint); margin-top:4px; }}
th.corner {{ position:sticky; left:0; top:0; z-index:5; background:var(--sunk); min-width:150px;
  text-align:left; padding:0 12px 9px; font-size:11px; letter-spacing:.08em; text-transform:uppercase;
  color:var(--muted); font-family:"Instrument Sans",sans-serif; }}
td.blk, th.blk {{ position:sticky; left:0; z-index:2; background:var(--surface); min-width:150px;
  text-align:left; padding:4px 12px; white-space:nowrap; }}
td.blk a {{ color:var(--ink); text-decoration:none; border-bottom:1px solid var(--line); }}
td.blk a:hover, td.blk a:focus-visible {{ color:var(--accent); border-bottom-color:var(--accent); }}
td.blk .meta {{ color:var(--faint); font-size:10px; margin-left:7px; }}
td.c {{ width:19px; height:19px; text-align:center; background:var(--no); }}
td.c.y {{ background:var(--yes); color:var(--surface); font-weight:600; }}
td.c.y::after {{ content:"\\2713"; font-size:10px; }}
tr.nocert td.c {{ background:repeating-linear-gradient(135deg,var(--sunk),var(--sunk) 3px,var(--line) 3px,var(--line) 5px); }}
tr.nocert td.blk {{ color:var(--faint); }}
tfoot td, tfoot th {{ position:sticky; bottom:0; z-index:3; background:var(--sunk); }}
tfoot th.blk {{ z-index:5; font-size:11px; letter-spacing:.08em; text-transform:uppercase;
  color:var(--muted); font-family:"Instrument Sans",sans-serif; font-weight:500; }}
tfoot td.r {{ text-align:center; font-size:9.5px; color:var(--muted); padding:5px 0; }}
tfoot td.r.ours {{ color:var(--accent); font-weight:600; }}
tfoot td.r.zero {{ color:var(--bad); }}
.hist {{ display:grid; grid-template-columns:auto 1fr auto; gap:3px 14px; align-items:center;
  background:var(--surface); border:1px solid var(--line); border-radius:10px; padding:18px 20px; }}
.hist .hl {{ font-family:"IBM Plex Mono",monospace; font-size:11.5px; color:var(--muted);
  font-variant-numeric:tabular-nums; text-align:right; white-space:nowrap; }}
.hist .hb {{ position:relative; height:18px; background:var(--sunk); border-radius:4px; }}
.hist .hb i, .hist .hb u {{ position:absolute; top:0; bottom:0; left:0; display:block; border-radius:4px; }}
.hist .hb i {{ background:var(--yes-soft); }}
.hist .hb u {{ background:var(--accent); }}
.hist .hn {{ font-family:"IBM Plex Mono",monospace; font-size:12px; font-variant-numeric:tabular-nums;
  color:var(--ink); min-width:3ch; text-align:right; white-space:nowrap; }}
.hist .hn small {{ color:var(--accent); font-weight:600; margin-left:6px; font-size:11px; }}
.hist .r0 .hl {{ color:var(--bad); font-weight:600; }}
.hist .r0 .hb i {{ background:var(--bad); opacity:.30; }}
.hist .empty .hl, .hist .empty .hn {{ color:var(--faint); }}
footer {{ color:var(--faint); font-size:12.5px; border-top:1px solid var(--line); padding-top:18px; }}
footer code {{ font-family:"IBM Plex Mono",monospace; color:var(--muted); font-size:12px; }}
@media (prefers-reduced-motion:no-preference) {{ a {{ transition:color .12s ease; }} }}
</style>

<div class="wrap">
<header>
  <p class="eyebrow">musashi &middot; magic 164 &middot; epoch {epoch}</p>
  <h1>Leios Roll Call</h1>
  <p>Which committee seat signed which block. Rows are every block in the epoch, newest first;
     columns are the {n_seats} committee seats in stake order, seat&nbsp;0 holding the most stake.
     A block only records signers when it carries a certificate &mdash; blocks without one have no
     signer information at all, which is why they are hatched rather than empty. One table covers
     one epoch: the committee is redrawn at every boundary, so seat&nbsp;{sample_seat} here is a
     different pool than it is next epoch.</p>
</header>

<dl class="stats">
  <div class="stat"><dt>Blocks</dt><dd>{n_blocks}</dd></div>
  <div class="stat"><dt>Certified</dt><dd>{n_certs}<small>/ {n_blocks}</small></dd></div>
  <div class="stat"><dt>Cert rate</dt><dd>{cert_rate}<small>%</small></dd></div>
  <div class="stat"><dt>Mean signers</dt><dd>{mean_sig}<small>/ {n_seats}</small></dd></div>
  <div class="stat"><dt>Mean stake signed</dt><dd>{mean_stake}<small>% &middot; &tau;=75</small></dd></div>
  <div class="stat"><dt>Our seats</dt><dd>{n_ours}</dd></div>
  <div class="stat"><dt>Our turnout</dt><dd>{ours_rate}<small>% of certs</small></dd></div>
</dl>

<section>
  <h2>How often each pool signs</h2>
  <p class="note">{hist_note}</p>
  <div class="hist">{hist}</div>
</section>

<section>
  <h2>Attendance</h2>
  <p class="note">{note}</p>
  <div class="legend">
    <span><i class="key y"></i> seat signed the certificate</span>
    <span><i class="key n"></i> seat did not sign</span>
    <span><i class="key x"></i> block carries no certificate &mdash; no signer data exists</span>
  </div>
  <div class="controls">
    <label><input type="checkbox" id="hideNC"> Hide blocks without a certificate</label>
    <label>Pools <input type="text" id="filt" placeholder="BEAN|JAVA" spellcheck="false"
      aria-label="Filter pool columns by ticker, regular expression"></label>
    <span class="hint">regex, matched anywhere in the ticker</span>
    <button type="button" id="clear">Reset</button>
    <span class="count" id="count"></span>
  </div>
  <div class="scroll">
    <table id="m">
      <thead><tr><th class="corner">Block</th>{head}</tr></thead>
      <tbody>{rows}</tbody>
      <tfoot><tr><th class="blk">Turnout</th>{foot}</tr></tfoot>
    </table>
  </div>
</section>

<script>
const TICKERS = {tickers_json};
const style = document.createElement("style");
document.head.appendChild(style);
const hideNC = document.getElementById("hideNC");
const filt   = document.getElementById("filt");
const count  = document.getElementById("count");
const ROWS   = {n_blocks}, CERTS = {n_certs};

// Columns are hidden with generated nth-child rules rather than by touching each cell: the table can
// carry ~80k cells, and restyling them one by one in script is far slower than letting CSS do it.
function apply() {{
  let hidden = [], re = null;
  const src = filt.value.trim();
  if (src) {{
    try {{ re = new RegExp(src, "i"); filt.style.borderColor = ""; }}
    catch (e) {{ filt.style.borderColor = "var(--bad)"; return; }}  // keep the last good view
  }}
  if (re) TICKERS.forEach((t, i) => {{ if (!re.test(t)) hidden.push(i); }});
  const rules = hidden.map(i => `#m tr > *:nth-child(${{i + 2}})`).join(",");
  style.textContent = (rules ? rules + "{{display:none}}" : "")
    + (hideNC.checked ? "#m tbody tr.nocert{{display:none}}" : "");
  count.textContent = `${{TICKERS.length - hidden.length}}/${{TICKERS.length}} pools · `
    + `${{hideNC.checked ? CERTS : ROWS}}/${{ROWS}} blocks`;
  try {{ localStorage.setItem("rollcall", JSON.stringify({{f: filt.value, h: hideNC.checked}})); }} catch (e) {{}}
}}
try {{
  const v = JSON.parse(localStorage.getItem("rollcall") || "{{}}");
  if (typeof v.f === "string") filt.value = v.f;
  hideNC.checked = !!v.h;
}} catch (e) {{}}
document.getElementById("clear").addEventListener("click", () => {{
  filt.value = ""; hideNC.checked = false; apply();
}});
filt.addEventListener("input", apply);
hideNC.addEventListener("change", apply);
apply();
</script>

<footer>
  Generated {now} from kleioscan and this node's own committee-seat log.
  Bit order <code>{order}</code>-first. Regenerate with
  <code>scripts/leios-vote-table.py --epoch {epoch}</code>.
</footer>
</div>
"""


def ticker_for(prefix, tickers):
    """Seat lines carry only a pool-id prefix; resolve it against the explorer's full ids."""
    if prefix in tickers:
        return tickers[prefix]
    return next((t for h, t in tickers.items() if h.startswith(prefix)), None)


HIST_LABELS = (["100"] + [f"[{d},{d + 10})" for d in range(90, 0, -10)] + ["(0,10)", "0"])


def hist_bucket(pct):
    """Index into HIST_LABELS. 100% and 0% get their own buckets, the rest fall by decade."""
    if pct >= 100.0:
        return 0
    if pct <= 0.0:
        return len(HIST_LABELS) - 1
    return 10 - int(pct // 10)


def histogram(tally, n_seats, n_certs, ours, names):
    """Distribution of per-seat signing rates: how many pools sign what share of certificates."""
    buckets = [[] for _ in HIST_LABELS]
    for i in range(n_seats):
        pct = 100 * tally.get(i, 0) / n_certs if n_certs else 0.0
        buckets[hist_bucket(pct)].append(i)

    widest = max((len(b) for b in buckets), default=0) or 1
    out = []
    for label, seat_ids in zip(HIST_LABELS, buckets):
        mine = [i for i in seat_ids if i in ours]
        cls = ["r0"] if label == "0" else []
        if not seat_ids:
            cls.append("empty")
        tip = ", ".join(names[i] for i in seat_ids[:24]) + ("..." if len(seat_ids) > 24 else "")
        out.append(
            f'<div class="hl {" ".join(cls)}">{html.escape(label)}</div>'
            f'<div class="hb {" ".join(cls)}" title="{html.escape(tip)}">'
            f'<i style="width:{100 * len(seat_ids) / widest:.1f}%"></i>'
            + (f'<u style="width:{100 * len(mine) / widest:.1f}%"></u>' if mine else "")
            + f'</div><div class="hn {" ".join(cls)}">{len(seat_ids)}'
            + (f"<small>{len(mine)} ours</small>" if mine else "")
            + "</div>")
    return "".join(out), buckets


def render(epoch, seats, tickers, blocks, marks, ours, order, out, only_certs=False):
    n_seats = max(seats) + 1 if seats else 0
    certs = [b for b in blocks if b["block_no"] in marks]
    tally = {i: 0 for i in range(n_seats)}
    for s in marks.values():
        for i in s:
            tally[i] = tally.get(i, 0) + 1

    head, names = [], []
    for i in range(n_seats):
        pfx = seats.get(i, ("", 0))[0]
        tick = ticker_for(pfx, tickers) or pfx[:6]
        names.append(tick)
        cls = "tick ours" if i in ours else "tick"
        head.append(f'<th class="{cls}" title="seat {i} &middot; {html.escape(tick)}">'
                    f'<i>{html.escape(tick)}</i><span class="seat">{i}</span></th>')

    shown = certs if only_certs else blocks
    rows = []
    for b in shown:
        n = b["block_no"]
        got = marks.get(n)
        cls = "" if got is not None else ' class="nocert"'
        cells = "".join(
            f'<td class="c y"></td>' if got is not None and i in got else '<td class="c"></td>'
            for i in range(n_seats))
        badge = (f'{len(got)} sig &middot; {signed_stake(got, seats):.1f}%'
                 if got is not None else 'no cert')
        rows.append(
            f'<tr{cls}><td class="blk"><a href="https://kleioscan.com/#/musashi/block/{n}">{n}</a>'
            f'<span class="meta">{badge}</span></td>{cells}</tr>')

    foot = []
    for i in range(n_seats):
        pct = round(100 * tally.get(i, 0) / len(certs)) if certs else 0
        cls = "r ours" if i in ours else ("r zero" if pct == 0 else "r")
        foot.append(f'<td class="{cls}">{pct}</td>')

    mean = round(sum(len(s) for s in marks.values()) / len(certs), 1) if certs else 0
    stakes = [signed_stake(s, seats) for s in marks.values()]
    mean_stake = round(sum(stakes) / len(stakes), 1) if stakes else 0
    our_share = round(signed_stake(ours, seats), 2)
    ours_hits = sum(1 for s in marks.values() for i in s if i in ours)
    ours_rate = round(100 * ours_hits / (len(certs) * len(ours))) if certs and ours else 0
    note = (f"{len(certs)} of {len(blocks)} blocks in this epoch carry a certificate"
            + (" — only those are listed below. " if only_certs else ". ") +
            f"Turnout along the bottom is the share of those certificates each seat signed. "
            f"Our {len(ours)} seats hold {our_share}% of committee stake; a certificate needs 75%.")

    hist, hbuckets = histogram(tally, n_seats, len(certs), ours, names)
    n_dead = len(hbuckets[-1])
    n_perfect = len(hbuckets[0])
    hist_note = (
        f"Each of the {n_seats} committee seats signed some share of the {len(certs)} certificates "
        f"in this epoch; this is how those shares distribute. The pale bar is every pool in the "
        f"bucket, the solid overlay is ours, and hovering a bar names the pools. "
        f"{n_perfect} pool(s) signed every certificate and {n_dead} signed none.")

    page = PAGE.format(
        hist=hist, hist_note=hist_note,
        epoch=epoch, n_seats=n_seats, n_blocks=len(blocks), n_certs=len(certs),
        cert_rate=round(100 * len(certs) / len(blocks)) if blocks else 0,
        mean_sig=mean, n_ours=len(ours), ours_rate=ours_rate, note=note,
        mean_stake=mean_stake, tickers_json=json.dumps(names),
        head="".join(head), rows="".join(rows), foot="".join(foot), order=order,
        sample_seat=sorted(ours)[0] if ours else 0,
        now=datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%MZ"))
    with open(out, "w") as f:
        f.write(page)
    return len(certs), mean, ours_rate


def append_tsv(path, epoch, seats, tickers, blocks, marks, ours, prefix):
    """Append one row per run so the signing rate can be tracked over time.  Keyed by ticker, not
    seat index: a pool's seat moves every epoch, its ticker does not, so only the ticker makes rows
    from different epochs comparable."""
    certs = len(marks)
    rates = {}
    for i in sorted(ours):
        t = ticker_for(seats[i][0], tickers) or str(i)
        rates[t] = sum(1 for s in marks.values() if i in s)
    stakes = [signed_stake(s, seats) for s in marks.values()]
    mean_stake = sum(stakes) / len(stakes) if stakes else 0.0
    new = not os.path.exists(path)
    with open(path, "a") as f:
        if new:
            f.write("# utc\tepoch\tblocks\tcerts\tmean_stake_pct\tpool\tsigned\tof_certs\tpct\n")
        now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        for t in sorted(rates):
            pct = round(100 * rates[t] / certs, 1) if certs else 0.0
            f.write(f"{now}\t{epoch}\t{len(blocks)}\t{certs}\t{mean_stake:.2f}\t"
                    f"{t}\t{rates[t]}\t{certs}\t{pct}\n")
    print(f"appended {len(rates)} pool rows to {path}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--epoch", type=int, default=None, help="default: the current epoch")
    ap.add_argument("--host", default="aarch64-darwin-2.lan")
    ap.add_argument("--log", default="~/bean/leios/node.log")
    ap.add_argument("--out", default="leios-roll-call.html")
    ap.add_argument("--bit-order", choices=["msb", "lsb"], default="msb")
    ap.add_argument("--jobs", type=int, default=8, help="concurrent explorer fetches")
    ap.add_argument("--ours", default="BEAN", help="ticker prefix marking our pools")
    ap.add_argument("--only-certs", action="store_true", help="omit blocks with no certificate")
    ap.add_argument("--tsv", help="append a per-pool signing-rate row to this file (progress log)")
    a = ap.parse_args()

    tip = get("tip")
    t = datetime.datetime.fromisoformat(tip["time"].replace("Z", "+00:00"))
    system_start = t - datetime.timedelta(seconds=tip["slot_no"])
    epoch = a.epoch if a.epoch is not None else tip["epoch_no"]
    print(f"tip block {tip['block_no']} epoch {tip['epoch_no']}; systemStart {system_start:%Y-%m-%dT%H:%M:%SZ}")

    seats = load_seats(a.host, a.log, system_start, epoch)
    print(f"epoch {epoch}: {len(seats)} committee seats")
    tickers = load_pools()
    print(f"{len(tickers)} pools known to the explorer")

    blocks = load_blocks(epoch, tip["block_no"], a.jobs)

    marks = {}
    anomalies = []
    for b in blocks:
        bf = b.get("leios_cert_bitfield")
        if b.get("has_leios_cert") and bf:
            try:
                sg = decode(bf, len(seats), a.bit_order)
            except PaddingBitSet as odd:
                anomalies.append((b["block_no"], f"bit {odd.bit} past {len(seats)} seats"))
                continue
            except BitfieldTooShort as short:
                anomalies.append((b["block_no"], str(short)))
                continue
            st = signed_stake(sg, seats)
            if st < TAU - 0.5:  # half a point of slack for stake-snapshot rounding
                # Also per-block rather than fatal: a certificate below tau cannot exist, so this
                # block's decode is wrong -- but the other few hundred are still worth reporting.
                anomalies.append((b["block_no"], f"signers hold {st:.2f}% < tau={TAU}%"))
                continue
            marks[b["block_no"]] = sg
    if anomalies:
        print(f"WARNING: skipped {len(anomalies)} of {len(marks) + len(anomalies)} certificate(s) "
              f"whose decode did not check out:", file=sys.stderr)
        for blk, why in anomalies[:5]:
            print(f"    block {blk}: {why}", file=sys.stderr)

    # "Ours" is resolved by ticker prefix rather than by scraping a log line: the seat index of a
    # given pool changes every epoch as stake moves, but its ticker does not.
    ours = set()
    for i, (pfx, _) in seats.items():
        tick = ticker_for(pfx, tickers)
        if tick and tick.upper().startswith(a.ours.upper()):
            ours.add(i)
    print(f"our seats this epoch ({a.ours}*): {sorted(ours)}")

    if a.tsv:
        append_tsv(a.tsv, epoch, seats, tickers, blocks, marks, ours, a.ours)

    n_certs, mean, rate = render(epoch, seats, tickers, blocks, marks, ours, a.bit_order, a.out, a.only_certs)
    print(f"wrote {a.out}: {n_certs} certified blocks, mean {mean} signers, our turnout {rate}%")


if __name__ == "__main__":
    main()
