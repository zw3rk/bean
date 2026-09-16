---
type: ADR
title: "ADR-0019 — Adopt the Open Knowledge Format (OKF) for lode/"
---
# ADR-0019 — Adopt the Open Knowledge Format (OKF) for `lode/`

- **Status:** Accepted (implemented 2026-06-17).
- **Context links:** OKF v0.1 spec —
  [GoogleCloudPlatform/knowledge-catalog `okf/SPEC.md`](https://github.com/GoogleCloudPlatform/knowledge-catalog/blob/main/okf/SPEC.md);
  [Google Cloud blog](https://cloud.google.com/blog/products/data-analytics/how-the-open-knowledge-format-can-improve-data-sharing/).
  This ADR self-demonstrates the format (note the frontmatter above).

## Context

`lode/` is our living-documentation knowledge base (rule 2): everything we
research, decide, or discover. It is consumed **every session by an AI agent**
(Claude Code) and by humans, and it is the "LLM-wiki" this project runs on.

On **2026-06-12** Google Cloud published **OKF v0.1**, a vendor-neutral open
specification for exactly this use: curated knowledge as a *directory of markdown
files with YAML frontmatter*, authored by humans and agents, consumed by both.
The normative surface is tiny:

- Every **non-reserved** `.md` MUST carry parseable YAML frontmatter with a
  **non-empty `type`** (the *only* required field). Recommended-but-optional:
  `title`, `description`, `resource`, `tags`, `timestamp`. Consumers MUST tolerate
  unknown `type`s and unknown keys, and MUST NOT reject on missing optional fields
  or broken links.
- Two **reserved filenames**: `index.md` (a per-directory listing for *progressive
  disclosure*) and `log.md` (a date-grouped changelog).
- Cross-links are ordinary markdown links; a link asserts a *relationship* whose
  kind is conveyed by prose.
- Versioning: `okf_version` is permitted **only** in the root `index.md`.

`lode/` already embodies OKF's *philosophy* (plain markdown, files-in-git,
diffable, cross-linked, human+agent) but was **non-conformant in mechanics**: of
109 tracked docs, **zero** carried OKF frontmatter, there were no `index.md`
files, and the only `---` blocks were **jupytext** metadata on the three
executable runbooks. By the literal v0.1 conformance test, `lode/` failed for
essentially every file.

## Decision

Adopt OKF v0.1 for `lode/`, conforming in letter while keeping our stronger
governance (ADR numbering, `REVIEW.md` reconciliation, link-checking).

1. **Frontmatter on every concept doc:** required `type` + recommended `title`.
   We deliberately stop there for the automated baseline — `title` is exact (the
   `# ` H1) and stable; `description`/`tags`/`resource` are added by authors when
   they add value. **`timestamp` is omitted on purpose**: git is our source of
   truth for history, and a baked-in last-modified field would rot or churn every
   diff. Omission is conformant (the field is optional).

2. **`type` taxonomy** derived from the existing directory layout (making the
   convention machine-queryable rather than implicit):

   | Path | `type` |
   |---|---|
   | `decisions/NNNN-*.md` | `ADR` |
   | `plan/*.md` | `Plan` |
   | `runbooks/*.md` | `Runbook` |
   | `postmortem/*.md` | `Postmortem` |
   | `reports/**` | `Report` |
   | `review/*.md`, `**/REVIEW.md` | `Review` |
   | `audit-*.md` | `Audit` |
   | `roadmap.md` | `Roadmap` |
   | `glossary.md` | `Glossary` |
   | `README.md` (incl. per-dir) | `Overview` |
   | `research/**` (other) | `Research` |
   | generated `index.md` | `Index` |

3. **Per-directory `index.md`** for progressive disclosure — **generated** by
   `make docs`, fully machine-owned. Human prose for a directory lives in that
   directory's `README.md` (the split we already use), so `index.md` can be
   overwritten freely. An agent can survey a subtree without loading the global
   index.

4. **Root `lode/index.md`** carries `okf_version: "0.1"` — the only permitted
   location. `lode/README.md` remains the human entry point (now `type: Overview`)
   and keeps its global `<!-- INDEX -->` listing of concept docs.

5. **jupytext collision — merge, don't fight.** The three executable runbooks
   carry a `jupyter:` YAML block (jupytext-paired notebooks). OKF keys (`type`,
   `title`) are inserted into that *same* block; both tools tolerate unknown
   top-level keys, so the runbooks stay both jupytext-syncable and OKF-conformant.

6. **`log.md` is intentionally NOT adopted.** git history + `roadmap.md` + the
   dated `audit-*` / `postmortem/` files already serve the changelog role. A
   reserved file is optional, so omitting it is conformant — and avoids a second,
   drift-prone source of chronology.

7. **Tooling & enforcement** (a mechanical gate, like the 16 rules — rule 2):
   - `scripts/lode-frontmatter.sh` — idempotently injects/guards frontmatter
     (never clobbers an existing `type`, so author edits to `title`/`description`
     survive re-runs). Run by `make docs`.
   - `scripts/lode-index.sh` — extended to emit per-directory `index.md`
     (progressive disclosure) alongside the README global index.
   - `scripts/lode-check.sh` — extended to **fail** when any non-reserved doc
     lacks a non-empty `type`. Wired into `make docs-check` → `make verify-rules`.
     **(2026-09-16: none of this exists in the retained repository — `scripts/lode-index.sh`,
     `scripts/lode-check.sh`, `make docs`, `make docs-check` and `make verify-rules` were all
     removed by split commit `ee45c36b1`, 2026-08-02. The front-matter convention below is
     followed by hand; nothing checks it. Same defect class as ADR-0009's 2026-09-16 Update.)**

## Consequences

- **+ Portable.** `lode/` is now shippable as an OKF bundle to any OKF consumer
  (Google Knowledge Catalog; a future cross-client Cardano knowledge base) with no
  rework — producer/consumer independence, format-not-platform.
- **+ Better agent navigation.** Progressive disclosure via per-dir `index.md`:
  survey `research/plutus/` or `decisions/` without ingesting the 109-entry global
  index.
- **+ Explicit, machine-queryable typing**, and conformance enforced *mechanically*
  rather than aspirationally.
- **− One-time churn:** frontmatter added to 109 files.
- **− Frontmatter is now maintained content** — mitigated by the idempotent
  injector (it only *adds* missing keys).
- **No new runtime dependency.** OKF is "just our existing markdown + two YAML
  keys"; we depend on no OKF SDK.

## Alternatives considered

- **Status quo (OKF in spirit only).** Rejected — conforming is cheap and buys
  real portability + enforced typing.
- **Populate all recommended fields for all 109 docs.** Rejected as
  low-value/high-rot for a one-shot script; left to human authoring per-doc.
- **Rename per-dir `README.md` → `index.md`.** Rejected — `README.md` is the human
  prose entry; the generated `index.md` is the machine listing. Keep both.
