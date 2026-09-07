#!/usr/bin/env python3
"""Parse the conformance catalogue markdown into MANIFEST.json.

The catalogue files under conformance/catalogue/ are the authoritative,
human-readable record. This tool derives the machine-readable index from them
so the two can never drift: every finding gets an entry keyed by its ID, with
its severity, evidence locations, and the status of its test vector.

Usage:  python3 conformance/tools/build_manifest.py [--check]
        --check exits non-zero if MANIFEST.json is stale.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CATALOGUE = ROOT / "catalogue"
ADVERSARIAL = ROOT / "adversarial"
VECTORS = ROOT / "vectors"
MANIFEST = ROOT / "MANIFEST.json"
INDEX = ROOT / "CATALOGUE.md"

# A finding heading may carry a parenthetical qualifier between the id and the
# separator — "### BND-56 (UNVERIFIED): …". Two independent writers reached for that
# shape before the regex allowed it, and because an unparseable finding heading is a
# hard error, it failed the whole build rather than dropping one entry silently. The
# qualifier is folded back into the title so the "UNVERIFIED" test below still sees it.
# An explicitly declared hole: "none yet — …", "none — …", "unknown until …", "n/a".
# Anchored, so a field that merely *mentions* the word "none" does not qualify.
DECLARED_HOLE = re.compile(r"^\s*(none|unknown|n/a|not analysed|not yet)\b", re.I)

HEADING = re.compile(
    r"^###\s+(?P<id>[A-Z]{3,4}(?:-[A-Z])?-\d+[A-Za-z]?)"
    r"\s*(?P<qualifier>\([^)]*\))?\s*[:—-]\s*(?P<title>.+?)\s*$"
)
# A field bullet may carry a parenthetical qualifier between the bold key and the
# colon — "- **Test vector** (mainnet parameters): …". Without allowing for it the
# whole field folds into the previous one and vanishes from the manifest.
FIELD = re.compile(
    r"^-\s+\*\*(?P<key>[^*]+)\*\*\s*(?P<qualifier>\([^)]*\))?\s*:\s*(?P<value>.*)$"
)
# `path/to/File.hs`, `…:123`, `…:123-456`, and the comma-separated form
# `…:554-561,663-666` (with or without spaces) that several findings use. Anything after the first line
# number is kept in `lines` rather than discarded, so a multi-range citation is
# not silently reduced to its first range — or, worse, not matched at all.
EVIDENCE = re.compile(
    r"`([^`\s]+\.(?:hs|cddl|json|cbor|md|ksy|txt|cpp|c|h))(?::([\d,\s\-]+))?`"
)

FIELD_KEYS = {
    "severity": "severity",
    "verified": "verified",
    "deviation": "deviation",
    "threat class": "threatClass",
    "direction": "direction",
    "leak kind": "leakKind",
    "mainnet exposure": "mainnetExposure",
    "reachable from": "reachableFrom",
    "already bounded by": "alreadyBoundedBy",
    "compatibility class": "compatibilityClass",
    "applies to": "appliesTo",
    "behaviour": "behaviour",
    "behavior": "behaviour",
    "naive-implementation trap": "naiveTrap",
    "naive implementation trap": "naiveTrap",
    "evidence": "evidence",
    "consequence if wrong": "consequence",
    "test vector": "testVector",
    "existing golden data": "goldenData",
}

DOMAIN_TITLES = {
    "cbor": ("CBOR serialisation and hashing", "01-cbor-serialisation.md"),
    "fees": ("Fees, value arithmetic, deposits", "02-fees-value-arithmetic.md"),
    "rewards": ("Rewards, staking, epoch boundary", "03-rewards-epoch-boundary.md"),
    "governance": ("Conway/Dijkstra governance", "04-conway-governance.md"),
    "scripts": ("Plutus/ledger script integration", "05-plutus-ledger-integration.md"),
    "utxo": ("UTxO, witness and certificate rules", "06-utxo-witness-rules.md"),
    "address": ("Addresses, hashes, key encodings", "07-address-crypto-encodings.md"),
    "hardfork": ("Era translation and hard fork", "08-era-translation-hardfork.md"),
    "praos": ("Praos/TPraos, VRF, nonces, opcerts", "09-praos-vrf-nonces-opcert.md"),
    "chainsel": ("Chain selection, HFC, time", "10-chain-selection-hfc-time.md"),
    "storage": ("Storage: ChainDB and on-disk formats", "11-storage-chaindb.md"),
    "mempool": ("Mempool and block forging", "12-mempool-forging.md"),
    "network": ("Node-to-node/client mini-protocols", "13-network-mini-protocols.md"),
    "config": ("Node config, genesis, topology", "14-node-config-genesis.md"),
    "cddl": ("CDDL specification versus code", "15-cddl-vs-code.md"),
    "haskell": ("Haskell semantics that leak into consensus", "16-haskell-semantics-leaks.md"),
    "historical": ("Historical replay divergence", "17-historical-replay.md"),
    "boundaries": ("Decoder acceptance boundaries", "18-decoder-boundaries.md"),
    "rules": ("Rule accept/reject boundaries", "19-rule-boundaries.md"),
    "headers": ("Header and block acceptance", "20-header-block-boundaries.md"),
}

DOMAIN_BY_PREFIX = {
    "CBOR": "cbor",
    "FEE": "fees",
    "RWD": "rewards",
    "GOV": "governance",
    "SCR": "scripts",
    "UTX": "utxo",
    "ADR": "address",
    "HFK": "hardfork",
    "PRA": "praos",
    "SEL": "chainsel",
    "STO": "storage",
    "MEM": "mempool",
    "NET": "network",
    "CFG": "config",
    "CDL": "cddl",
    "HSK": "haskell",
    "HIS": "historical",
    "BND": "boundaries",
    "RUL": "rules",
    "HDR": "headers",
    "ADV-L": "adversarial-ledger",
    "ADV-N": "adversarial-network",
}


def strip_md(text: str) -> str:
    """Flatten inline markdown emphasis so the manifest stays readable as data."""
    text = re.sub(r"\*\*(.+?)\*\*", r"\1", text)
    text = text.replace("`", "")
    return " ".join(text.split())


def parse_file(path: Path) -> list[dict]:
    findings: list[dict] = []
    current: dict | None = None
    current_key: str | None = None
    raw: dict[str, list[str]] = {}

    def flush() -> None:
        nonlocal current, raw, current_key
        if current is None:
            return
        for key, lines in raw.items():
            current[key] = strip_md(" ".join(lines).strip())
        # extract_evidence keeps only the citations, so stash the prose first: an entry
        # that declares a hole says so there and nowhere else.
        current["_rawEvidence"] = strip_md(" ".join(raw.get("evidence", [])).strip())
        current["evidence"] = extract_evidence(raw.get("evidence", []))
        findings.append(current)
        current, raw, current_key = None, {}, None

    for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        heading = HEADING.match(line)
        if heading:
            flush()
            fid = heading.group("id")
            title = heading.group("title")
            if heading.group("qualifier"):
                title = f"{heading.group('qualifier')[1:-1]} — {title}"
            current = {
                "id": fid,
                "domain": DOMAIN_BY_PREFIX.get("-".join(fid.split("-")[:2]))
                          or DOMAIN_BY_PREFIX.get(fid.split("-")[0], "unknown"),
                "title": strip_md(title),
                "unverified": "UNVERIFIED" in title,
                "catalogue": f"{path.parent.name}/{path.name}#L{lineno}",
            }
            raw = {}
            current_key = None
            continue
        if current is None:
            continue
        field = FIELD.match(line)
        if field:
            key = FIELD_KEYS.get(field.group("key").strip().lower())
            if key is None:
                current_key = None
                continue
            current_key = key
            qualifier = field.group("qualifier")
            value = field.group("value")
            if qualifier:
                value = f"{qualifier} {value}".strip()
            raw.setdefault(key, []).append(value)
            continue
        # Continuation of the previous field (indented text, fenced code, tables).
        if current_key and line.strip() and not line.startswith("#"):
            raw[current_key].append(line.strip())
    flush()
    return findings


# Catalogue entries cite absolute paths; the manifest stores them relative to the
# sibling-repo root so it stays valid on any checkout.
REPO_ROOT = "/Users/angerman/Projects/iohk/"


def normalise_path(path: str) -> str:
    if path.startswith(REPO_ROOT):
        return path[len(REPO_ROOT):]
    return path.lstrip("./")


def extract_evidence(lines: list[str]) -> list[dict]:
    out: list[dict] = []
    seen: set[tuple] = set()
    for match in EVIDENCE.finditer(" ".join(lines)):
        path, spec = normalise_path(match.group(1)), match.group(2)
        key = (path, spec)
        if key in seen:
            continue
        seen.add(key)
        entry: dict = {"file": path}
        if spec:
            entry["lines"] = spec
            first = re.match(r"(\d+)(?:-(\d+))?", spec)
            if first:
                entry["line"] = int(first.group(1))
                if first.group(2):
                    entry["endLine"] = int(first.group(2))
        out.append(entry)
    return out


# REFUTED and FOLDED are not severities but occupy the same field. A finding
# disproved by review keeps its ID and its record so the false belief cannot be
# rediscovered as new; a finding merged into another keeps its ID so nothing is
# renumbered. They are distinct: FOLDED says the claim is true and lives
# elsewhere, REFUTED says it was wrong.
SEVERITIES = ("CONSENSUS-CRITICAL", "VALIDITY", "INTEROP", "COSMETIC", "REFUTED", "FOLDED")


def normalise_severity(finding: dict) -> None:
    """Split a qualified severity into a canonical token plus the original note.

    Catalogue authors sometimes qualify a severity ("VALIDITY (PV boundary is
    CONSENSUS-CRITICAL)"). Keep the full text, but index on the leading token so
    the summary counts stay meaningful.
    """
    raw = finding.get("severity")
    if not raw:
        finding["severity"] = "UNSPECIFIED"
        return
    for severity in SEVERITIES:
        if raw.upper().startswith(severity):
            if raw.upper() != severity:
                finding["severityNote"] = raw
            finding["severity"] = severity
            return
    finding["severityNote"] = raw
    finding["severity"] = "UNSPECIFIED"


def vector_status(fid: str, domain: str) -> tuple[str, str | None]:
    candidate = VECTORS / domain / f"{fid}.json"
    if candidate.exists():
        try:
            data = json.loads(candidate.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            return "MALFORMED", str(candidate.relative_to(ROOT))
        return data.get("status", "VECTOR_DEFINED"), str(candidate.relative_to(ROOT))
    return "SPEC_ONLY", None


def build() -> dict:
    findings: list[dict] = []
    unparsed: list[str] = []
    sources = sorted(CATALOGUE.glob("*.md"))
    if ADVERSARIAL.is_dir():
        sources += sorted(p for p in ADVERSARIAL.glob("*.md") if p.name.startswith("sweep-"))
    for path in sources:
        parsed = parse_file(path)
        findings.extend(parsed)
        # A heading that looks like a finding but does not parse would be dropped
        # from the index in silence, which is the one failure this tool must not have.
        ids = {f["id"] for f in parsed}
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line.startswith("### "):
                continue
            candidate = re.match(r"^###\s+([A-Z]{3,4}(?:-[A-Z])?-\d+)", line)
            if candidate and candidate.group(1) not in ids:
                unparsed.append(f"{path.name}: {line[:100]}")
    if unparsed:
        raise SystemExit(
            "headings that look like findings but did not parse:\n  "
            + "\n  ".join(unparsed)
        )

    seen: dict[str, str] = {}
    incomplete: list[str] = []
    declared_holes: list[str] = []
    for finding in findings:
        normalise_severity(finding)
        fid = finding["id"]
        if fid in seen:
            raise SystemExit(f"duplicate finding id {fid} in {finding['catalogue']} and {seen[fid]}")
        seen[fid] = finding["catalogue"]
        missing = [f for f in ("behaviour", "evidence", "testVector") if not finding.get(f)]
        if missing and finding["severity"] not in ("REFUTED", "FOLDED"):
            # A finding may *declare* a hole rather than forget a field: an entry added
            # from a review's gap analysis says "none yet — this entry records a hole,
            # not a result" and states what would settle it. That is a different thing
            # from an author omitting evidence, and conflating the two either buries the
            # real omissions in noise or pressures someone into inventing a citation.
            texts = {
                "behaviour": finding.get("behaviour") or "",
                "testVector": finding.get("testVector") or "",
                "evidence": finding.get("_rawEvidence") or "",
            }
            if all(DECLARED_HOLE.match(texts[f]) for f in missing):
                declared_holes.append(
                    f"{fid} ({finding['catalogue']}): declares no {', '.join(missing)} — unswept by design"
                )
            else:
                incomplete.append(f"{fid} ({finding['catalogue']}): missing {', '.join(missing)}")
        status, vector = vector_status(fid, finding["domain"])
        finding["status"] = status
        if vector:
            finding["vector"] = vector

    by_review: dict[str, int] = {}
    by_threat: dict[str, int] = {}
    by_deviation: dict[str, int] = {}
    by_severity: dict[str, int] = {}
    by_domain: dict[str, int] = {}
    by_status: dict[str, int] = {}
    for finding in findings:
        by_severity[finding.get("severity", "UNSPECIFIED")] = by_severity.get(finding.get("severity", "UNSPECIFIED"), 0) + 1
        by_domain[finding["domain"]] = by_domain.get(finding["domain"], 0) + 1
        by_status[finding["status"]] = by_status.get(finding["status"], 0) + 1
        # The verdict bullet carries a full sentence; index on its leading keyword only.
        raw_verdict = (finding.get("verified") or "NOT REVIEWED").strip()
        dev = finding.get("deviation")
        if dev:
            key = dev.split()[0].strip(".,;—-")
            by_deviation[key] = by_deviation.get(key, 0) + 1
        else:
            by_deviation["UNCLASSIFIED"] = by_deviation.get("UNCLASSIFIED", 0) + 1
        threat = finding.get("threatClass")
        if threat:
            key = threat.split()[0].strip(".,;")
            by_threat[key] = by_threat.get(key, 0) + 1
        verdict = "NOT REVIEWED"
        for keyword in ("CONFIRMED", "CORRECTED", "REFUTED", "FOLDED", "UNVERIFIABLE", "NEW"):
            if raw_verdict.upper().startswith(keyword):
                verdict = keyword
                break
        # "NEW … from the X pass" is a first-pass claim that no second agent has read
        # back. "NEW … from review gap analysis" was found *by* a review. Only the
        # latter has been checked, and conflating them overstates the evidence.
        if verdict == "NEW" and "pass" in raw_verdict.lower():
            verdict = "FIRST PASS ONLY"
        by_review[verdict] = by_review.get(verdict, 0) + 1

    if incomplete:
        print("findings missing a field a vector author needs:", file=sys.stderr)
        for row in incomplete:
            print(f"  {row}", file=sys.stderr)
        print(file=sys.stderr)

    for finding in findings:
        finding.pop("_rawEvidence", None)  # working field, not part of the manifest schema

    if declared_holes:
        print(f"findings that declare an unswept hole ({len(declared_holes)}, expected):", file=sys.stderr)
        for row in declared_holes:
            print(f"  {row}", file=sys.stderr)
        print(file=sys.stderr)

    return {
        "schema": 1,
        "summary": {
            "findings": len(findings),
            "bySeverity": dict(sorted(by_severity.items())),
            "byDomain": dict(sorted(by_domain.items())),
            "byStatus": dict(sorted(by_status.items())),
            "byReview": dict(sorted(by_review.items())),
            "byThreatClass": dict(sorted(by_threat.items())),
            "byDeviation": dict(sorted(by_deviation.items())),
        },
        "findings": findings,
    }


SEVERITY_ORDER = {
    "CONSENSUS-CRITICAL": 0,
    "VALIDITY": 1,
    "INTEROP": 2,
    "COSMETIC": 3,
    "UNSPECIFIED": 4,
    "REFUTED": 5,
    "FOLDED": 6,
}


def render_index(manifest: dict) -> str:
    """Render CATALOGUE.md: the navigable index over every catalogued finding."""
    findings = manifest["findings"]
    summary = manifest["summary"]
    lines: list[str] = []
    add = lines.append

    add("# Conformance catalogue")
    add("")
    add("Behaviours of the Haskell Cardano node that a from-scratch implementation is")
    add("likely to get wrong, and the test vectors that pin them down.")
    add("")
    add("This file is generated. Edit the catalogue under `catalogue/`, then run")
    add("`python3 conformance/tools/build_manifest.py`.")
    add("")
    add(f"**{summary['findings']} findings** across {len(summary['byDomain'])} domains.")
    add("")

    add("## By severity")
    add("")
    add("| Severity | Count | Meaning |")
    add("|---|---:|---|")
    meanings = {
        "CONSENSUS-CRITICAL": "Getting this wrong forks the chain or rejects valid blocks.",
        "VALIDITY": "A transaction or block is wrongly accepted or rejected.",
        "INTEROP": "Peers, clients or operator tooling break; the chain does not fork.",
        "COSMETIC": "Observable but harmless divergence.",
        "UNSPECIFIED": "Severity not stated in the catalogue entry.",
        "REFUTED": "Claim disproved by review. Kept so it is not rediscovered as new.",
        "FOLDED": "Merged into another finding. Kept so nothing is renumbered.",
    }
    for severity in sorted(summary["bySeverity"], key=lambda s: SEVERITY_ORDER.get(s, 9)):
        add(f"| {severity} | {summary['bySeverity'][severity]} | {meanings.get(severity, '')} |")
    add("")

    add("## By deviation")
    add("")
    add("Whether Bean is *allowed* to behave differently. Orthogonal to severity:")
    add("a cosmetic finding can be MUST-INHERIT, and a consensus-critical one can be")
    add("MAY-HARDEN. See the decision procedure in README.md.")
    add("")
    add("| Deviation | Count | Bean's freedom |")
    add("|---|---:|---|")
    meanings_dev = {
        "MUST-INHERIT": "None. Reproduce exactly, defects included.",
        "CLIENT-CONTRACT": "No chain effect, but fixed by an external contract over node-to-client.",
        "MECHANISM-FREE": "Verdict and client surface fixed; only the internal route differs.",
        "MAY-HARDEN": "Free. Cannot touch the acceptance set.",
        "REPORT-UPSTREAM": "Implement what the chain contains; the fix belongs upstream.",
        "UNCLASSIFIED": "Not yet classified.",
    }
    for dev, count in sorted(summary.get("byDeviation", {}).items()):
        add(f"| {dev} | {count} | {meanings_dev.get(dev, '')} |")
    add("")

    add("## By review verdict")
    add("")
    add("Every finding is read back against the Haskell source by a second agent before")
    add("its vector is trusted. `NOT REVIEWED` means the claim still rests on a single pass.")
    add("")
    add("| Verdict | Count |")
    add("|---|---:|")
    for verdict, count in sorted(summary.get("byReview", {}).items()):
        add(f"| {verdict} | {count} |")
    add("")

    add("## By vector status")
    add("")
    add("| Status | Count |")
    add("|---|---:|")
    for status, count in sorted(summary["byStatus"].items()):
        add(f"| {status} | {count} |")
    add("")
    add("See `VECTORS.md` for what each status means.")
    add("")

    add("## Domains")
    add("")
    add("`Reviewed` is the share of a domain's findings that a second agent has read back")
    add("against the Haskell source. An unreviewed domain still rests on a single pass.")
    add("")
    add("| Domain | Catalogue | Findings | Consensus-critical | Reviewed | Vectors |")
    add("|---|---|---:|---:|---:|---:|")
    for domain in sorted(summary["byDomain"]):
        title, filename = DOMAIN_TITLES.get(domain, (domain, ""))
        rows = [f for f in findings if f["domain"] == domain]
        critical = sum(1 for f in rows if f["severity"] == "CONSENSUS-CRITICAL")
        reviewed = sum(1 for f in rows if f.get("verified"))
        vectors = sum(1 for f in rows if f["status"] != "SPEC_ONLY")
        share = f"{100 * reviewed // len(rows)}%" if rows else "-"
        link = f"[{title}](catalogue/{filename})" if filename else title
        add(
            f"| `{domain}` | {link} | {len(rows)} | {critical} | {share} | {vectors} |"
        )
    add("")

    add("## Consensus-critical findings")
    add("")
    add("Every finding whose failure mode is a chain fork or a wrongly rejected block.")
    add("")
    for domain in sorted(summary["byDomain"]):
        title, filename = DOMAIN_TITLES.get(domain, (domain, ""))
        critical = [
            f for f in findings
            if f["domain"] == domain and f["severity"] == "CONSENSUS-CRITICAL"
        ]
        if not critical:
            continue
        add(f"### {title}")
        add("")
        add("| ID | Finding | Applies to | Vector |")
        add("|---|---|---|---|")
        for f in sorted(critical, key=lambda f: f["id"]):
            applies = f.get("appliesTo", "")
            if len(applies) > 60:
                applies = applies[:57] + "..."
            vector = f"[{f['status']}]({f['vector']})" if "vector" in f else f["status"]
            unverified = " *(unverified)*" if f.get("unverified") else ""
            title_cell = f["title"].replace("|", "\\|")
            add(f"| `{f['id']}` | {title_cell}{unverified} | {applies} | {vector} |")
        add("")

    refuted = [f for f in findings if f["severity"] in ("REFUTED", "FOLDED")]
    if refuted:
        add("## Refuted and folded claims")
        add("")
        add("`REFUTED` was investigated and disproved; `FOLDED` is true but now lives under")
        add("another id. Both keep their ids so nothing is renumbered and no disproved claim")
        add("is rediscovered as new.")
        add("")
        add("| ID | Disposition | Detail |")
        add("|---|---|---|")
        for f in sorted(refuted, key=lambda f: f["id"]):
            why = f.get("behaviour", "")
            if len(why) > 200:
                why = why[:197] + "..."
            add(f"| `{f['id']}` | {f['severity']} | {f['title']} — {why} |")
        add("")

    add("## Full index")
    add("")
    add("| ID | Severity | Finding | Vector |")
    add("|---|---|---|---|")
    for f in sorted(findings, key=lambda f: (SEVERITY_ORDER.get(f["severity"], 9), f["id"])):
        vector = f"[{f['status']}]({f['vector']})" if "vector" in f else f["status"]
        title_cell = f["title"].replace("|", "\\|")
        add(f"| `{f['id']}` | {f['severity']} | {title_cell} | {vector} |")
    add("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="fail if MANIFEST.json is stale")
    args = parser.parse_args()

    manifest = build()
    rendered = json.dumps(manifest, indent=2, ensure_ascii=False) + "\n"

    index = render_index(manifest)

    if args.check:
        stale = (
            not MANIFEST.exists()
            or MANIFEST.read_text(encoding="utf-8") != rendered
            or not INDEX.exists()
            or INDEX.read_text(encoding="utf-8") != index
        )
        if stale:
            print("MANIFEST.json is stale; run conformance/tools/build_manifest.py", file=sys.stderr)
            return 1
        print(f"MANIFEST.json up to date ({manifest['summary']['findings']} findings)")
        return 0

    MANIFEST.write_text(rendered, encoding="utf-8")
    INDEX.write_text(index, encoding="utf-8")
    print(f"wrote {MANIFEST.relative_to(ROOT.parent)} and {INDEX.relative_to(ROOT.parent)} "
          f"({manifest['summary']['findings']} findings)")
    for key, value in manifest["summary"]["byDomain"].items():
        print(f"  {key:<10} {value}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
