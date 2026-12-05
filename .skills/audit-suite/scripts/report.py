#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Regenerate the bean audit-suite report from the trackers and their git history.

  reports/audit.html                  self-contained page (inline SVG, no JS/network)
  reports/audit.md                    GitHub-renderable twin (GFM tables)
  reports/audit-trend-by-type.svg     stacked-area chart files, referenced as
  reports/audit-trend-by-severity.svg images by audit.md — GitHub strips inline
  reports/audit-loc-by-category.svg   <svg> markup but renders repo SVGs via
                                      image syntax (camo-sanitized; ours are
                                      static shapes + text, so they pass)

Stdlib only; charts are build-time SVG.

Bean tracker model (differs fundamentally from the redeye original):

  * DEFECTS.md rows live in an Id-first markdown table
    `| Id | Status | Severity | Finding | Location |` (Status is the verification
    verdict: confirmed / disputed / refuted / not verified — it is NOT the
    open/resolved axis).  Resolved rows move VERBATIM to DEFECTS.done.md, so
    open-interest over time is reconstructed from BOTH files' git history by
    joining on the Id (never on line anchors).  A row deleted from DEFECTS.md
    without a matching DEFECTS.done.md append is surfaced as a red flag.
  * The index table may continue after blank lines (the live file does), so the
    table scanner tolerates blank lines between row groups of one table.
  * Legacy checkbox detail sections (`- [ ] **DC1. [high] ...` / ticked) are
    parsed as a secondary source and deduped by id against the tables.  A
    ticked checkbox means the fix is done ("tick only after the fix and both
    tests are done" is the file's own law) — those ids count as
    "ticked in place" (move to DEFECTS.done.md pending), not open.  Tables that
    are not Id-first (e.g. the FR tier tables, whose Id column cross-references
    other trackers' ids) are NOT finding tables and are skipped.
  * PF rows ARE the perf audit's findings and they live in DEFECTS.md.
    PERF.md is measured-wave prose plus static findings — it is NOT parsed for
    counts, so PF rows are never double counted (its narrative duplicates the
    DEFECTS.md rows).
  * GLM-DEFECTS.md is a separate GLM-run tracker: its G ids are NOT joined
    against DEFECTS.done.md, because the historical DEFECTS G-series (G1-G7,
    refuted, now in DEFECTS.done.md) collides with the GLM G-series.
  * The six family trackers (QUALITY/STYLE/ARCHITECTURE/FORMAL/FUZZ/OVERFIT.md,
    `| Id | Status | Severity | Category | Finding | Location |`) are created
    by their first audit runs; absent files are simply empty series.

History caveat: DEFECTS.md, DEFECTS.done.md and GLM-DEFECTS.md are currently
machine-local (excluded via .git/info/exclude), so their git history is empty
and the trend charts stay hidden until tracker deltas actually ride in landing
commits (git add -f or lifting the exclusion is an owner decision).  The
machinery is identical either way — git stays the only time-series database.
"""
import argparse
import html
import re
import subprocess
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]

# (open file, done twin or None, series label, color).  DEFECTS routes its rows
# to the Perf / Haskell-cmp series by id prefix (PF / HC); every other prefix
# stays in the Defects series.
DEFECTS_OPEN, DEFECTS_DONE = "DEFECTS.md", "DEFECTS.done.md"
TRACKERS = [
    (DEFECTS_OPEN, DEFECTS_DONE, "Defects", "#b03a2e"),
    ("GLM-DEFECTS.md", None, "GLM", "#5d6d7e"),
    ("QUALITY.md", "QUALITY.done.md", "Quality", "#148f77"),
    ("ARCHITECTURE.md", "ARCHITECTURE.done.md", "Architecture", "#2e86c1"),
    ("STYLE.md", "STYLE.done.md", "Style", "#ca6f1e"),
    ("FORMAL.md", "FORMAL.done.md", "Formal", "#707b7c"),
    ("FUZZ.md", "FUZZ.done.md", "Fuzz", "#d4ac0d"),
    ("OVERFIT.md", "OVERFIT.done.md", "Overfit", "#8e44ad"),
]
SERIES_COLORS = {"Defects": "#b03a2e", "Perf": "#7d3c98", "Haskell-cmp": "#935116",
                 "GLM": "#5d6d7e", "Quality": "#148f77", "Architecture": "#2e86c1",
                 "Style": "#ca6f1e", "Formal": "#707b7c", "Fuzz": "#d4ac0d",
                 "Overfit": "#8e44ad"}
SERIES_ORDER = ["Defects", "Perf", "Haskell-cmp", "GLM", "Quality", "Architecture",
                "Style", "Formal", "Fuzz", "Overfit"]
SEV_COLORS = {"CRITICAL": "#641e16", "HIGH": "#b03a2e", "MEDIUM": "#b9770e", "LOW": "#5499c7"}
SEV_ORDER = ["CRITICAL", "HIGH", "MEDIUM", "LOW", "N/S"]

ID_RE = r"[A-Za-z]{1,3}[0-9]+"
TABLE_HEADER = re.compile(r"^\|\s*Id\s*\|")
ROW_SPLIT = re.compile(r"^\|(.+)\|\s*$")
# Bean checkboxes spell severities lower-case ([high]); IGNORECASE keeps the
# alternation readable (scoped (?i:...) flags need Python 3.11, the repo's
# interpreter is 3.9).
CHECKBOX = re.compile(r"^- \[([ xX])\] \*\*(%s)\. ?\[(CRITICAL|HIGH|MEDIUM|LOW)\]"
                      r"(?: \[([A-Za-z0-9-]+)\])? ?([^*]*)\*\*" % ID_RE, re.IGNORECASE)
CHECKBOX_GLM = re.compile(r"^- \[([ xX])\] \*\*(%s)\*\* ?\(\*\*(CRITICAL|HIGH|MEDIUM|LOW)\*\*\) (.*)$"
                          % ID_RE, re.IGNORECASE)
LOC_HEADER = re.compile(r"^[0-9a-f]{7,40} (\d{4}-\d{2}-\d{2})$")
LANDING = re.compile(r"docs\((defects|perf|quality|architecture|style|formal|fuzz|overfit|conformance)\)")
PREFIX_IN_BODY = re.compile(r"(?im)^\s*id prefixes?\s*[:=]\s*([A-Z]{1,3}(?:\s*[,;]\s*[A-Z]{1,3})*)")
FIRST_PATH = re.compile(r"`([^`]+)`")

# LOC categories.  Inclusion rules only: the root tracker *.md files, .skills/
# and lode/ match no rule, so trackers/.skills/lode are excluded by construction
# and the chart shows the product, not the bureaucracy.
LOC_RULES = [
    ("main code", ("/src/main/java/", "/src/main/kotlin/")),
    ("tests", ("/src/test/java/", "/src/test/kotlin/")),
    ("tools+scripts", ("tools/", "scripts/")),
    ("docs", ("docs/",)),
]
LOC_COLORS = {"main code": "#1c2833", "tests": "#2e86c1", "tools+scripts": "#b9770e",
              "docs": "#7b8a8b"}


def sh(*args):
    proc = subprocess.run(["git", *args], cwd=str(ROOT), capture_output=True, text=True)
    if proc.returncode != 0:
        sys.stderr.write(proc.stderr)
    return proc.stdout


def read_file(path):
    try:
        return path.read_text(encoding="utf-8")
    except FileNotFoundError:
        return ""


# ---------------------------------------------------------------- row parsing

def parse_rows(text):
    """All finding rows in a tracker file, in file order.

    Table rows come from Id-first tables (`| Id | Status | Severity | ... |`),
    with blank lines tolerated between row groups of one table (the live
    DEFECTS.md index does exactly that).  Non-Id-first tables (FR tier tables
    that cross-reference other trackers' ids) are skipped.  Checkbox detail
    rows (both the DEFECTS and GLM spellings) follow; the caller dedupes by id.
    """
    rows = []
    lines = text.splitlines()
    i = 0
    while i < len(lines):
        if TABLE_HEADER.match(lines[i]):
            cols = [c.strip().lower() for c in _cells(lines[i])]
            i += 1
            # Consume the table: pipe rows, allowing blank lines between groups.
            while i < len(lines):
                if not lines[i].strip():
                    i += 1
                    continue
                if not lines[i].startswith("|"):
                    break
                cells = [c.strip() for c in _cells(lines[i])]
                if cells and re.fullmatch(ID_RE, cells[0]):
                    rows.append(_table_row(cells, cols))
                i += 1
        else:
            match = CHECKBOX.match(lines[i]) or CHECKBOX_GLM.match(lines[i])
            if match:
                rows.append(_checkbox_row(match))
            i += 1
    return rows


def _cells(line):
    return line.strip().strip("|").split("|")


def _table_row(cells, cols):
    def col(name):
        return cells[cols.index(name)] if name in cols and cols.index(name) < len(cells) else ""
    sev = col("severity").strip("()*").upper()
    return {"id": cells[0], "ticked": False, "table": True,
            "status": col("status").lower(), "sev": sev if sev in SEV_ORDER[:-1] else "",
            "category": col("category"), "finding": col("finding"), "location": col("location")}


def _checkbox_row(match):
    groups = match.groups()
    if len(groups) == 5:  # DEFECTS style: box, id, sev, category?, text
        box, ident, sev, category, _finding = groups
    else:  # GLM style: box, id, sev, text
        box, ident, sev, _finding = groups
        category = ""
    return {"id": ident, "ticked": box.lower() == "x", "table": False, "status": "",
            "sev": sev.upper() if sev.upper() in SEV_COLORS else "", "category": category or "",
            "finding": _finding.strip(), "location": ""}


def series_for(tracker_label, ident):
    """Series routing: inside the DEFECTS pair, PF -> Perf, HC -> Haskell-cmp,
    everything else -> Defects.  Other trackers map to their own label."""
    if tracker_label == "Defects":
        prefix = re.match(r"^[A-Za-z]+", ident).group(0)
        if prefix == "PF":
            return "Perf"
        if prefix == "HC":
            return "Haskell-cmp"
        return "Defects"
    return tracker_label


def classify(open_rows, done_rows):
    """Id-based classification of one tracker pair.

    Precedence per id (the tick law: "tick a confirmed box only after the fix
    and both tests are done"):
      1. id in the done twin                    -> resolved (any presence in the
                                                   open file is flagged stale)
      2. ticked checkbox only                   -> ticked in place (move pending)
      3. table row or unticked checkbox, or a
         table row whose detail checkbox ticks  -> open ... unless the row is
         ticked (case: index row + ticked detail) which is ticked-in-place.
    """
    open_forms, ticked_forms = {}, {}
    for row in open_rows:
        if row["ticked"]:
            ticked_forms.setdefault(row["id"], row)
        else:
            open_forms.setdefault(row["id"], row)
    done_ids = {row["id"]: row for row in done_rows}
    state = {}
    for ident in set(open_forms) | set(ticked_forms) | set(done_ids):
        if ident in done_ids:
            state[ident] = ("resolved", done_ids.get(ident) or ticked_forms.get(ident)
                            or open_forms.get(ident))
        elif ident in ticked_forms:
            state[ident] = ("ticked", ticked_forms[ident])
        else:
            state[ident] = ("open", open_forms[ident])
    flags = {
        # Brief's dedupe guard: an id live in BOTH files is an anomaly.
        "dup": sorted(set(open_forms) & set(done_ids)),
        # Ticked detail checkbox left behind for an id already moved to done.
        "stale_ticked": sorted(set(ticked_forms) & set(done_ids) - set(open_forms)),
    }
    return state, flags


def current_state():
    """Per-series rows and per-tracker flags for the live tree."""
    per_series = defaultdict(list)
    tracker_flags = {}
    ticked_total = 0
    for open_name, done_name, label, _ in TRACKERS:
        open_rows = parse_rows(read_file(ROOT / open_name))
        done_rows = parse_rows(read_file(ROOT / done_name)) if done_name else []
        state, flags = classify(open_rows, done_rows)
        tracker_flags[label] = flags
        for ident, (kind, row) in state.items():
            if kind == "ticked":
                ticked_total += 1
            per_series[series_for(label, ident)].append(
                {"id": ident, "kind": kind, "sev": row.get("sev", ""),
                 "status": row.get("status", ""), "category": row.get("category", ""),
                 "finding": row.get("finding", ""), "location": row.get("location", ""),
                 "tracker": label})
    return per_series, tracker_flags, ticked_total


# ---------------------------------------------------------------- git history

def _commit_days(fname):
    """[(day, commit)] oldest first for every commit touching fname."""
    out = []
    for row in sh("log", "--follow", "--reverse", "--format=%H %ad", "--date=short",
                  "--", fname).splitlines():
        if " " in row:
            commit, day = row.split(" ", 1)
            out.append((day.strip(), commit))
    return out


def _parse_row_line(text):
    """Parse ONE line as a finding row, without table-header context (diff
    lines have no header).  Checkbox lines by pattern; pipe lines whose first
    cell is a bare id by cell scanning — the severity cell is wherever a
    CRITICAL/HIGH/MEDIUM/LOW value sits, which survives column reordering."""
    match = CHECKBOX.match(text) or CHECKBOX_GLM.match(text)
    if match:
        return _checkbox_row(match)
    stripped = text.strip()
    if not (stripped.startswith("|") and stripped.endswith("|")):
        return None
    cells = [c.strip() for c in _cells(stripped)]
    if not cells or not re.fullmatch(ID_RE, cells[0]):
        return None
    sev = next((c.strip("()*").upper() for c in cells[1:]
                if c.strip("()*").upper() in SEV_COLORS), "")
    return {"id": cells[0], "ticked": False, "table": True, "status": "", "sev": sev,
            "category": "", "finding": "", "location": ""}


def _diff_rows(fname):
    """Yield (day, sign, row-dict) for every added/removed finding row of fname
    across its git history.  Git is the database; ids are the join key."""
    for day, commit in _commit_days(fname):
        patch = sh("show", commit, "--format=", "--unified=0", "--", fname)
        for line in patch.splitlines():
            if line.startswith(("+++", "---", "diff", "@@", "\\")):
                continue
            if line[:1] in "+-":
                row = _parse_row_line(line[1:])
                if row:
                    yield day, (1 if line.startswith("+") else -1), row


def history():
    """Per-day open-count deltas per series and severity, plus lifecycle flags.

    Open forms (table rows / unticked checkboxes) entering a tracker's open
    file are +1, leaving (deleted, or ticked) is -1 — a `- [ ]` -> `- [x]`
    edit shows up as remove-open + add-ticked and closes exactly.  The DEFECTS
    pair additionally yields red flags: an id deleted from DEFECTS.md as open
    that never appears in DEFECTS.done.md (observed history only; with the
    trackers currently uncommitted there is nothing to flag yet).
    """
    deltas = defaultdict(lambda: {"series": defaultdict(int), "sev": defaultdict(int)})
    deleted_open, has_events = set(), False
    for open_name, done_name, label, _ in TRACKERS:
        events = defaultdict(list)   # id -> [(sign, is_open)]
        done_appends = set()
        for day, sign, row in _diff_rows(open_name):
            has_events = True
            events[row["id"]].append((sign, not row["ticked"]))
            if not row["ticked"]:
                series = series_for(label, row["id"])
                deltas[day]["series"][series] += sign
                deltas[day]["sev"][row["sev"] or "N/S"] += sign
        if done_name:
            for _day, sign, row in _diff_rows(done_name):
                has_events = True
                if sign > 0:
                    done_appends.add(row["id"])
        if done_name:  # the move discipline (open -> done) is a DEFECTS-pair law
            for ident, evs in events.items():
                if any(is_open for _, is_open in evs) \
                        and sum(s for s, is_open in evs if is_open) < 0 \
                        and ident not in done_appends:
                    deleted_open.add(ident)
    return deltas, sorted(deleted_open), has_events


def loc_history():
    """Per-date line-count deltas per category from `git log --numstat`
    (committed lines only; trackers/.skills/lode excluded by the rules)."""
    deltas = defaultdict(lambda: defaultdict(int))
    day = None
    for line in sh("log", "--reverse", "--format=%H %ad", "--date=short",
                   "--numstat").splitlines():
        header = LOC_HEADER.match(line.strip())
        if header:
            day = header.group(1)
            continue
        bits = line.split("\t")
        if day and len(bits) == 3:
            added, removed, path = bits
            for category, prefixes in LOC_RULES:
                if any(prefix in path for prefix in prefixes):
                    if added.isdigit() and removed.isdigit():
                        deltas[day][category] += int(added) - int(removed)
                    break
    dates = sorted(deltas)
    series = defaultdict(lambda: [0] * len(dates))
    for index, day in enumerate(dates):
        for category, delta in deltas[day].items():
            series[category][index] += delta
        if index:
            for category in list(series):
                series[category][index] += series[category][index - 1]
    return dates, {c: v for c, v in series.items() if any(v)}


def cumulative(deltas, key):
    dates = sorted(deltas)
    series = defaultdict(lambda: [0] * len(dates))
    for index, day in enumerate(dates):
        for name, delta in deltas[day][key].items():
            series[name][index] += delta
        if index:
            for name in list(series):
                series[name][index] += series[name][index - 1]
    return dates, {name: counts for name, counts in series.items() if any(counts)}


def nice_max(value):
    for step in (10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000):
        if value <= step:
            return step
    return ((value // 10000) + 1) * 10000


# ---------------------------------------------------------------- SVG charts

def chart_svg(title, dates, series, colors, order):
    """A standalone stacked-area chart document: explicit width/height (image
    sizing), inline text styling and a white background, no external
    references — the shape GitHub's image pipeline renders unchanged."""
    if len(dates) < 2:
        return None
    width, height, left, right, top, bottom = 1040, 400, 70, 18, 26, 52
    plot_w, plot_h = width - left - right, height - top - bottom
    n = len(dates)
    names = [name for name in order if name in series]
    totals = [sum(series[name][i] for name in names) for i in range(n)]
    ymax = nice_max(max(max(totals), 1))
    x_at = lambda i: left + (plot_w * i / (n - 1))
    y_at = lambda v: top + plot_h * (1 - v / ymax)
    bands, floors = [], [0] * n
    for name in names:
        ceil_ = [floors[i] + series[name][i] for i in range(n)]
        bands.append((name, ceil_, floors[:]))
        floors = ceil_
    parts = ['<svg width="%d" height="%d" viewBox="0 0 %d %d" xmlns="http://www.w3.org/2000/svg" role="img">'
             % (width, height, width, height),
             "<title>%s</title>" % html.escape(title),
             '<rect x="0" y="0" width="%d" height="%d" fill="#ffffff"/>' % (width, height)]
    for tick in range(5):
        value = ymax * tick // 4
        y = y_at(value)
        parts.append('<line x1="%d" y1="%.1f" x2="%d" y2="%.1f" stroke="#e5e5e5"/>'
                     % (left, y, width - right, y))
        parts.append('<text x="%d" y="%.1f" text-anchor="end" font-family="sans-serif" '
                     'font-size="11" fill="#7b8a8b">%d</text>' % (left - 8, y + 4, value))
    thin = max(1, -(-n // 9))
    for i, day in enumerate(dates):
        if i % thin == 0 or i == n - 1:
            parts.append('<text x="%.1f" y="%d" text-anchor="middle" font-family="sans-serif" '
                         'font-size="11" fill="#7b8a8b">%s</text>' % (x_at(i), height - 28, day))
    legend_x = left
    for name in names:
        parts.append('<rect x="%.1f" y="8" width="11" height="11" rx="2" fill="%s"/>'
                     % (legend_x, colors.get(name, "#999999")))
        parts.append('<text x="%.1f" y="18" font-family="sans-serif" font-size="12" '
                     'fill="#1c2833">%s</text>' % (legend_x + 16, html.escape(name)))
        legend_x += 16 + 6.6 * len(name) + 22
    for name, ceil_, floor in reversed(bands):
        points = " ".join("%.1f,%.1f" % (x_at(i), y_at(ceil_[i])) for i in range(n))
        points += " " + " ".join("%.1f,%.1f" % (x_at(i), y_at(floor[i])) for i in range(n - 1, -1, -1))
        parts.append('<polygon points="%s" fill="%s" fill-opacity="0.82"/>'
                     % (points, colors.get(name, "#999999")))
    parts.append("</svg>")
    return "".join(parts)


# ---------------------------------------------------------------- html page

def table(headers, rows):
    head = "".join("<th>%s</th>" % h for h in headers)
    body = "".join("<tr>%s</tr>" % "".join("<td>%s</td>" % c for c in row) for row in rows)
    return "<table><thead><tr>%s</tr></thead><tbody>%s</tbody></table>" % (head, body)


def hot_files(per_series):
    """Open findings per file path.  The Location cell is one or more
    backticked `module/.../File.java:line` references; the first one anchors
    the finding (weight 1 per finding, per id)."""
    hot = Counter()
    for rows in per_series.values():
        for row in rows:
            if row["kind"] != "open":
                continue
            loc = row["location"] or row["finding"]
            match = FIRST_PATH.search(loc)
            if match:
                path = re.sub(r":[0-9]+(-[0-9]+)?$", "", match.group(1))
                hot[path] += 1
    return hot.most_common(12)


def tech_debt_status():
    """Sweep-due arithmetic mirroring scripts/tech-debt-check.sh (threshold 50,
    baseline file .tech-debt-baseline).  Evidence, not status."""
    baseline_text = read_file(ROOT / ".tech-debt-baseline").strip()
    total = sh("rev-list", "--count", "HEAD").strip()
    try:
        baseline, total = int(baseline_text), int(total)
        return {"baseline": baseline, "total": total, "since": total - baseline,
                "due": (total - baseline) >= 50}
    except ValueError:
        return None


def todo_counts():
    """TODO.md uses [queue]/[ask]/[release]/[step N] vs [done] markers (not
    plain checkboxes); (?m) because ^ must match every line."""
    text = read_file(ROOT / "TODO.md")
    open_n = len(re.findall(r"(?m)^- \[(?:queue|ask|release|step [^\]]*)\]", text))
    done_n = len(re.findall(r"(?m)^- \[done\]", text))
    return open_n, done_n


def prefixes_for_tag(tag, since):
    """Resolve the run's id prefixes for the 'newest this run' section.

    Primary: landing commits since the anchor whose body carries the suite's
    tag and an `Id prefix(es): XX[, YY]` line (the launch template in SKILL.md
    fixes this convention).  Fallback: a tag that is itself a prefix
    (--tag PF), so single-series regeneration works without any commit.
    """
    if not tag:
        return set()
    if re.fullmatch(r"[A-Z]{1,3}", tag):
        return {tag}
    found = set()
    log = sh("log", "%s..HEAD" % since if since else "-200", "--format=%B%x01")
    for body in log.split("\x01"):
        if tag in body:
            for line in PREFIX_IN_BODY.findall(body):
                found.update(p for p in re.split(r"[,;\s]+", line) if p)
    return found


def landing_rows_since(since):
    rows = []
    if since:
        for line in sh("log", "--format=%h %ad %s", "--date=short",
                       "%s..HEAD" % since).splitlines():
            parts = line.split(" ", 2)
            if len(parts) == 3 and LANDING.search(parts[2]):
                rows.append(tuple(parts))
    return rows


def render(tag, since, mode, out_dir, prefixes=None):
    per_series, tracker_flags, ticked_total = current_state()
    deltas, deleted_open, has_events = history()
    dates, by_series = cumulative(deltas, "series")
    _, by_sev = cumulative(deltas, "sev")
    open_rows_all = [row for rows in per_series.values() for row in rows]
    open_total = sum(1 for r in open_rows_all if r["kind"] == "open")
    resolved_total = sum(1 for r in open_rows_all if r["kind"] == "resolved")
    todos_open, todos_done = todo_counts()
    tech = tech_debt_status()
    loc_dates, loc_series = loc_history()
    run_prefixes = prefixes if prefixes is not None else prefixes_for_tag(tag, since)
    landings = landing_rows_since(since)

    charts = []
    for key, series, colors, order, dates_, filename in (
            ("by audit type", by_series, SERIES_COLORS, SERIES_ORDER, dates,
             "audit-trend-by-type.svg"),
            ("by severity", by_sev, dict(SEV_COLORS, **{"N/S": "#aab7b8"}), SEV_ORDER, dates,
             "audit-trend-by-severity.svg"),
            ("by category — lines of code", loc_series, LOC_COLORS,
             [c for c, _ in LOC_RULES], loc_dates, "audit-loc-by-category.svg")):
        title = ("Lines of code over time — committed, by category"
                 if "lines of code" in key else "Open findings over time — %s" % key)
        svg = chart_svg(title, dates_, series, colors, order)
        if svg:
            (Path(out_dir) / filename).write_text(svg, encoding="utf-8")
            charts.append((title, svg, filename))
    charts_note = ("The trend charts appear once the trackers have at least two days of "
                   "committed history — DEFECTS.md, DEFECTS.done.md and GLM-DEFECTS.md are "
                   "currently machine-local (see .git/info/exclude), so their history is "
                   "empty; the LOC chart reads the repository's own history and always renders."
                   if not has_events else "")

    matrix_rows = []
    for series in SERIES_ORDER:
        rows = per_series.get(series, [])
        open_rows = [r for r in rows if r["kind"] == "open"]
        sev_cells = [sum(1 for r in open_rows if (r["sev"] or "N/S") == sev) for sev in SEV_ORDER]
        resolved = sum(1 for r in rows if r["kind"] == "resolved")
        ticked = sum(1 for r in rows if r["kind"] == "ticked")
        matrix_rows.append([html.escape(series)] + sev_cells + [len(open_rows), ticked, resolved])

    newest_rows = []
    if run_prefixes:
        for series in SERIES_ORDER:
            for row in per_series.get(series, []):
                if re.match(r"^[A-Za-z]+", row["id"]).group(0) in run_prefixes and row["kind"] != "resolved":
                    newest_rows.append((series, row["sev"] or "n/s", row["id"],
                                        row["kind"], row["finding"] or row["location"]))

    anomaly_rows = []
    for label, flags in tracker_flags.items():
        for ident in flags["dup"]:
            anomaly_rows.append(("id in both open and done files", label, ident))
        for ident in flags["stale_ticked"]:
            anomaly_rows.append(("ticked detail left behind for a done id", label, ident))
    for ident in deleted_open:
        anomaly_rows.append(("deleted from DEFECTS.md without a DEFECTS.done.md append",
                             "Defects", ident))

    branch = (sh("branch", "--show-current") or "n/a").strip()
    rev = (sh("rev-parse", "--short", "HEAD") or "n/a").strip()
    commits = (sh("rev-list", "--count", "HEAD") or "n/a").strip()
    generated = time.strftime("%Y-%m-%d %H:%M %Z")
    series_reporting = sum(1 for s in SERIES_ORDER if per_series.get(s))

    landing_table = (table(["commit", "date", "landing"],
                           [["<code>%s</code>" % h, d, html.escape(s)] for h, d, s in landings])
                     if landings else "<p class=muted>No anchor given or no audit landings "
                     "since it — run with --since-rev for the run summary.</p>")
    matrix_table = table(["series"] + [s.lower() for s in SEV_ORDER] + ["open", "ticked", "resolved"],
                         matrix_rows)
    hot_rows = hot_files(per_series)
    hot_table = (table(["path", "open findings"], [[html.escape(p), c] for p, c in hot_rows])
                 if hot_rows else "<p class=muted>No open findings.</p>")
    chart_sections = "".join('<section class=card><h2>%s</h2>%s</section>'
                             % (html.escape(t), svg) for t, svg, _ in charts)
    anomaly_table = (table(["flag", "tracker", "id"],
                           [[html.escape(a), html.escape(b), "<code>%s</code>" % html.escape(c)]
                            for a, b, c in anomaly_rows]) if anomaly_rows
                     else "<p class=muted>None: no id is duplicated across the open/done pair, "
                          "no ticked copy was left behind, and no open id vanished without a "
                          "done-append.</p>")
    if newest_rows:
        newest_section = ('<section class=card><h2>Newest this run — prefixes %s</h2>'
                          % html.escape(", ".join(sorted(run_prefixes)))
                          + table(["series", "severity", "id", "state", "finding"],
                                  [[html.escape(a), html.escape(b), "<code>%s</code>" % html.escape(c),
                                    html.escape(d), html.escape(e)] for a, b, c, d, e in newest_rows])
                          + "</section>")
    else:
        newest_section = ""
    if tech:
        tech_line = ("tech-debt sweep <b>%s</b> — %d commits since baseline %d "
                     "(threshold 50, scripts/tech-debt-check.sh). Evidence, not status."
                     % ("DUE" if tech["due"] else "not due", tech["since"], tech["baseline"]))
    else:
        tech_line = "tech-debt baseline absent — sweep status unknown."

    template = """<!doctype html><html lang=en><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1">
<title>Bean audit report — {tag}</title><style>
:root{{--ink:#1c2833;--muted:#7b8a8b;--line:#e5e5e5;--bg:#fafafa;--card:#fff}}
*{{box-sizing:border-box}}body{{margin:0;padding:24px;background:var(--bg);color:var(--ink);
font:15px/1.55 -apple-system,BlinkMacSystemFont,Segoe UI,Helvetica,Arial,sans-serif}}
main{{max-width:1100px;margin:0 auto}}h1{{font-size:24px;margin:0 0 4px}}
h2{{font-size:17px;margin:0 0 12px}}.card{{background:var(--card);border:1px solid var(--line);
border-radius:10px;padding:18px 20px;margin:16px 0}}.muted{{color:var(--muted)}}
table{{border-collapse:collapse;width:100%;font-size:14px}}
th,td{{text-align:left;padding:6px 10px;border-bottom:1px solid var(--line)}}
th{{color:var(--muted);font-weight:600}}tbody tr:hover{{background:#f2f6f7}}
td:last-child{{overflow-wrap:anywhere;max-width:560px}}
code{{font:12.5px/1.5 SFMono-Regular,Menlo,Consolas,monospace}}
svg{{width:100%;height:auto}}
.kpi{{display:flex;gap:12px;flex-wrap:wrap}}.kpi div{{flex:1;min-width:130px;background:var(--card);
border:1px solid var(--line);border-radius:10px;padding:12px 16px}}
.kpi b{{display:block;font-size:26px;line-height:1.2}}.kpi span{{font-size:12px;color:var(--muted)}}
footer{{margin:26px 0 8px;font-size:12px;color:var(--muted)}}
@media print{{body{{padding:0;background:#fff}}.card{{border:none}}}}
</style></head><body><main>
<section><h1>Bean audit report</h1>
<div class=meta><span><b>tag</b> {tag}</span><span><b>mode</b> {mode}</span>
<span><b>rev</b> <code>{branch}@{rev}</code> ({commits} commits)</span>
<span><b>generated</b> {generated}</span></div></section>
<section class=kpi><div><b>{open_total}</b><span>open findings</span></div>
<div><b>{ticked_total}</b><span>ticked in place (move to done pending)</span></div>
<div><b>{resolved_total}</b><span>resolved in DEFECTS.done.md</span></div>
<div><b>{series_reporting}</b><span>series reporting</span></div>
<div><b>{landing_count}</b><span>audit landings this run</span></div>
<div><b>{todos_open}</b><span>open todos</span></div></section>
<section class=card><h2>Run summary — audit landings since {since}</h2>{landing_table}
<p class=muted>Every launched audit must appear here (docs(defects) lands twice when both
the adversarial and conformance audits ran); a missing row means the audit did not land its
tracker commit (suite skill Step 3).</p></section>
<section class=card><h2>Anomalies — id lifecycle red flags</h2>{anomaly_table}</section>
<section class=card><h2>Current state — open by severity</h2>{matrix_table}
<p class=muted>"ticked" counts ids whose fix is done but which still live only in the open
tracker (move to DEFECTS.done.md pending). "resolved" counts ids in DEFECTS.done.md.</p></section>
{chart_sections}
<section class=card><h2>Hot files — most open findings per path</h2>{hot_table}</section>
<section class=card><h2>Progress — TODO and tech-debt sweep</h2>
<p>{tech_line}<br>TODO.md: <b>{todos_open} open</b> ([queue]/[ask]/[release]/[step]) ·
<b>{todos_done} done</b>. Evidence, not status.</p></section>
{newest_section}
<footer>Open-interest trends are reconstructed from the trackers' git history, joined by id
across DEFECTS.md and DEFECTS.done.md (added open rows +1, removed −1; a tick −[ ]→−[x]
closes exactly; a deletion without a done-append is a red flag above). {charts_note}
Charts are build-time SVG — no network, no JavaScript. GitHub twin:
<code>reports/audit.md</code>. Regenerate:
<code>python3 .skills/audit-suite/scripts/report.py --tag &lt;tag&gt; --since-rev &lt;anchor&gt;</code>.
Ported from the redeye audit-suite report generator (proven there); orchestrated-run
statistics on bean pending.</footer>
</main></body></html>"""

    page = template.format(tag=html.escape(tag or "—"), mode=html.escape(mode),
                           branch=html.escape(branch), rev=html.escape(rev),
                           commits=html.escape(commits), generated=html.escape(generated),
                           open_total=open_total, ticked_total=ticked_total,
                           resolved_total=resolved_total, series_reporting=series_reporting,
                           landing_count=len(landings), todos_open=todos_open,
                           todos_done=todos_done, since=html.escape(since or "start"),
                           landing_table=landing_table, anomaly_table=anomaly_table,
                           matrix_table=matrix_table, chart_sections=chart_sections,
                           hot_table=hot_table, tech_line=tech_line,
                           newest_section=newest_section, charts_note=html.escape(charts_note))
    return {"page": page, "tag": tag, "since": since, "mode": mode, "branch": branch,
            "rev": rev, "commits": commits, "generated": generated,
            "open_total": open_total, "ticked_total": ticked_total,
            "resolved_total": resolved_total, "series_reporting": series_reporting,
            "landing_rows": landings, "landing_count": len(landings),
            "matrix_rows": matrix_rows, "charts": charts, "hot_rows": hot_rows,
            "newest_rows": newest_rows, "anomaly_rows": anomaly_rows,
            "run_prefixes": run_prefixes, "todos_open": todos_open, "todos_done": todos_done,
            "dates": dates, "by_series": by_series, "tech": tech,
            "per_series": per_series, "tracker_flags": tracker_flags,
            "has_events": has_events}


# ---------------------------------------------------------------- markdown twin

def md_table(headers, rows):
    head = "| " + " | ".join(headers) + " |"
    rule = "|" + "|".join("---" for _ in headers) + "|"
    body = "\n".join("| " + " | ".join(str(cell) for cell in row) + " |" for row in rows)
    return "\n".join([head, rule, body]) if rows else "_none_"


def render_md(data):
    esc = lambda s: str(s).replace("|", "\\|")
    tag, since = data["tag"], data["since"]
    lines = ["<!-- generated by .skills/audit-suite/scripts/report.py — regenerate: "
             "python3 .skills/audit-suite/scripts/report.py --tag <tag> --since-rev <anchor> -->",
             "# Bean audit report — %s" % (tag or "(no tag)"), "",
             "| tag | mode | rev | generated |", "|---|---|---|---|",
             "| %s | %s | %s@%s (%s commits) | %s |" % (tag or "—", data["mode"], data["branch"],
                                                         data["rev"], data["commits"],
                                                         data["generated"]), "",
             "**%d open · %d ticked in place · %d resolved · %d series reporting · "
             "%d audit landings this run · %d open todos**"
             % (data["open_total"], data["ticked_total"], data["resolved_total"],
                data["series_reporting"], data["landing_count"], data["todos_open"]), ""]

    lines += ["## Run summary — audit landings since `%s`" % (since or "start"), ""]
    if data["landing_rows"]:
        lines += [md_table(["commit", "date", "landing"],
                           [["`%s`" % h, d, esc(s)] for h, d, s in data["landing_rows"]])]
    else:
        lines += ["_No anchor given or no audit landings since it._"]
    lines += ["", "> [!NOTE]",
              "> `docs(defects)` lands twice when both the adversarial and conformance audits "
              "ran. A missing audit here means it did not land its tracker commit — see the "
              "suite skill's Step 3.", ""]

    lines += ["## Anomalies — id lifecycle red flags", ""]
    if data["anomaly_rows"]:
        lines += [md_table(["flag", "tracker", "id"],
                           [[esc(a), esc(b), "`%s`" % c] for a, b, c in data["anomaly_rows"]]), ""]
    else:
        lines += ["_None: no id is duplicated across the open/done pair, no ticked copy was "
                  "left behind, and no open id vanished without a done-append._", ""]

    lines += ["## Current state — open by severity", "",
              md_table(["series", "critical", "high", "medium", "low", "n/s", "open", "ticked",
                        "resolved"], data["matrix_rows"]), "",
              "> [!NOTE]",
              "> \"ticked\" counts ids whose fix is done but which still live only in the open "
              "tracker (move to `DEFECTS.done.md` pending). \"resolved\" counts ids in "
              "`DEFECTS.done.md`. PF rows are counted here, in `DEFECTS.md` — `PERF.md` prose "
              "is never parsed, so perf findings are not double counted.", ""]
    for title, _, filename in data["charts"]:
        lines += ["## %s" % title, "", "![%s](%s)" % (title, filename), ""]
    if not data["has_events"]:
        lines += ["> [!NOTE]",
                  "> The trend charts appear once the trackers have at least two days of "
                  "committed history — `DEFECTS.md`, `DEFECTS.done.md` and `GLM-DEFECTS.md` "
                  "are currently machine-local (`.git/info/exclude`), so their history is "
                  "empty. The LOC chart reads the repository's own history and always renders.",
                  ""]

    lines += ["## Hot files — most open findings per path", "",
              md_table(["path", "open"], [[esc(p), c] for p, c in data["hot_rows"]]), ""]

    tech = data["tech"]
    if tech:
        tech_line = ("tech-debt sweep **%s** — %d commits since baseline %d (threshold 50, "
                     "`scripts/tech-debt-check.sh`). Evidence, not status."
                     % ("DUE" if tech["due"] else "not due", tech["since"], tech["baseline"]))
    else:
        tech_line = "tech-debt baseline absent — sweep status unknown."
    lines += ["## Progress — TODO and tech-debt sweep", "", tech_line, "",
              "TODO.md: **%d open** ([queue]/[ask]/[release]/[step]) · **%d done**."
              % (data["todos_open"], data["todos_done"]), ""]

    if data["newest_rows"]:
        rows = [[a, b, "`%s`" % c, d, esc(e)] for a, b, c, d, e in data["newest_rows"]]
        lines += ["## Newest this run — prefixes `%s`" % ", ".join(sorted(data["run_prefixes"])), ""]
        if len(rows) > 15:
            lines += ["<details><summary>%d entries — click to expand</summary>" % len(rows), "",
                      md_table(["series", "severity", "id", "state", "finding"], rows), "",
                      "</details>", ""]
        else:
            lines += [md_table(["series", "severity", "id", "state", "finding"], rows), ""]
    lines += ["---",
              "Trends are reconstructed from the trackers' git history, joined by id across "
              "`DEFECTS.md` and `DEFECTS.done.md` (added open rows +1, removed −1; a tick "
              "`-[ ]`→`-[x]` closes exactly; a deletion without a done-append is a red flag). "
              "Charts are standalone SVG files referenced as images — GitHub strips inline "
              "`<svg>` markup but renders repo SVGs through its image pipeline. The "
              "self-contained twin [`reports/audit.html`](audit.html) is for local viewing. "
              "Regenerate: `python3 .skills/audit-suite/scripts/report.py --tag <tag> "
              "--since-rev <anchor>`.", ""]
    return "\n".join(lines)


# ---------------------------------------------------------------- entry point

def sanity_checks(data):
    """Matrix-vs-tree recounts and the landing/newest/tag cross-checks. The
    report never pretends: a mismatch is printed loudly, never hidden."""
    ok = True
    open_text = read_file(ROOT / DEFECTS_OPEN)
    done_text = read_file(ROOT / DEFECTS_DONE)
    # Independent recount of the DEFECTS pair: every id in the open file must be
    # open or ticked in the report, except ids that also live in the done file
    # (dup/stale flags — the done row wins), and every done id must be resolved.
    ids_open_file = {r["id"] for r in parse_rows(open_text)}
    ids_done_file = {r["id"] for r in parse_rows(done_text)}
    flags = data["tracker_flags"]["Defects"]
    overlap = len(flags["dup"]) + len(flags["stale_ticked"])
    matrix_open = sum(row[6] for row in data["matrix_rows"])
    matrix_resolved = sum(row[8] for row in data["matrix_rows"])
    # The Defects/Perf/Haskell-cmp series are all fed by the DEFECTS pair; GLM
    # and the (still unborn) family trackers are not.
    pair_counted = sum(1 for series, rows in data["per_series"].items() if series != "GLM"
                       for row in rows if row["kind"] in ("open", "ticked"))
    pair_ok = (pair_counted == len(ids_open_file) - overlap
               and matrix_open == data["open_total"]
               and matrix_resolved == len(ids_done_file))
    sys.stderr.write("DEFECTS pair     ids(open file)=%d ids(done)=%d report open+ticked=%d "
                     "resolved=%d %s\n"
                     % (len(ids_open_file), len(ids_done_file), pair_counted, matrix_resolved,
                        "ok" if pair_ok else "MISMATCH"))
    ok &= pair_ok
    glm_ids = {r["id"] for r in parse_rows(read_file(ROOT / "GLM-DEFECTS.md"))}
    glm_ok = len(glm_ids) == len(data["per_series"].get("GLM", []))
    sys.stderr.write("GLM-DEFECTS.md   ids=%d report=%d %s\n"
                     % (len(glm_ids), len(data["per_series"].get("GLM", [])),
                        "ok" if glm_ok else "MISMATCH"))
    ok &= glm_ok
    if data["landing_count"] and not data["newest_rows"]:
        sys.stderr.write("CROSS-CHECK      %d audit landings since anchor but no rows carry the "
                         "run prefixes %s — re-check the tag and every session's allocated "
                         "prefix (landing bodies must carry 'Id prefix: <XX>').\n"
                         % (data["landing_count"], sorted(data["run_prefixes"] or []) or ["(none)"]))
        ok = False
    if data["newest_rows"] and not data["landing_count"] and not data["run_prefixes"] <= {"PF", "HC"}:
        sys.stderr.write("CROSS-CHECK      newest rows present without landings — prefix "
                         "fallback used; fine for single-series regeneration only.\n")
    sys.stderr.write("anomalies        %d red flags\n" % len(data["anomaly_rows"]))
    return ok


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", default="", help="run tag for the 'newest this run' section")
    parser.add_argument("--since-rev", default="", help="revision anchoring the run summary")
    parser.add_argument("--mode", default="delta", help="suite mode recorded in the header")
    parser.add_argument("--prefixes", default="",
                        help="explicit id prefixes for 'newest this run' (overrides tag lookup)")
    parser.add_argument("--out", default=str(ROOT / "reports"),
                        help="output directory (default: reports/)")
    args = parser.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    prefixes = set(p for p in re.split(r"[,\s]+", args.prefixes) if p) or None
    data = render(args.tag, args.since_rev, args.mode, out, prefixes)
    (out / "audit.html").write_text(data["page"], encoding="utf-8")
    (out / "audit.md").write_text(render_md(data), encoding="utf-8")
    ok = sanity_checks(data)
    sys.stderr.write("self-check        %s\n" % ("ok" if ok else "FAILED"))
    print(out / "audit.html")
    print(out / "audit.md")


if __name__ == "__main__":
    main()
