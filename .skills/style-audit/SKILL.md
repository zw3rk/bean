---
name: style-audit
description: >
  Coordinator-driven massively parallel language-craft audit for the bean node
  — the style leg of the audit family (adversarial: defects; conformance:
  behaviour; quality: code quality; perf: cost; architecture: component
  design; style: how the code speaks). A senior-systems-engineer review of
  general coding style across bean's Java 25 main sources: idiomatic Java (no
  C-transliterated Java), readability (reader flow, least surprise, precise
  names at the point of use), reliability discipline (resource ownership,
  error propagation, fail-fast, results callers cannot silently ignore), and
  misuse-prone API surfaces (boolean traps, two-phase init, unowned
  resources). Flash scouts apply the encoded heuristics with a
  consequence-or-drop bar — every finding names the concrete harm to reader,
  maintainer, or operator, with call-site evidence where the harm lands at a
  call site — senior-reviewer validators at max effort rule as the senior
  persona and refute via idiom-established/taste/false-consequence/re-file
  classes, and confirmed findings land in STYLE.md as DEFECTS.md-shaped table
  rows. google-java-format owns all formatting; bean's established idiom is
  law. Use whenever the user asks for a style audit, a readability or
  reliability review, an idiom check, "is this idiomatic Java", a general
  coding-style pass over the bean node sources, or says things like "how
  would a senior systems engineer write this".
---

# Style Audit

Run the three-wave adversarial structure — scouts (cheap, wide) →
validators (expensive, deep) → coordinator double-verification — as a
**senior systems engineer's style review**: decades of composable,
readable, robust, and secure software, applied to general coding style.
The family question set: does it work? (defects) — does it match upstream?
(conformance) — simplest code that says what it means? (quality) — honest
cost? (perf) — do the components keep their promises? (architecture) — and
here: **does the code speak Java 25 the way bean speaks it, and can a
reader trust it?**

The persona is split deliberately: flash scouts cannot *be* decades of
experience, so they apply the heuristics below as checklists; the
senior-reviewer validator at max effort *is* the senior voice and holds
final judgment.

The hazard specific to this audit: **taste dressed as craft**. Style is
where "I prefer" impersonates "this misleads". Two gates do the work:

1. **Closed taxonomy** — a finding must be one of the five categories
   below; anything outside them is not a finding.
2. **Consequence-or-drop** — every finding names the concrete consequence
   for a *reader* (holds callee internals in mind, draws the wrong
   conclusion from a misleading shape), a *maintainer* (change ripples
   beyond the obvious, second idiom to keep straight), or an *operator*
   (leak on an exception path, silent ignore of a failed result) — plus
   the AFTER sketch (the idiomatic replacement). Where the harm lands at a
   call site (ignored results, boolean traps, forced pre-validation),
   cite the call site. "I would write it differently" is not a
   consequence.

## Constitution — what binds this audit in cardano-bean

- **Bean's established idiom is law.** There is no style section in this
  repo's AGENTS.md to lean on; the law is the code itself. Calibrate per
  package in Step 0, and check candidates *against that calibration*, not
  against a textbook. Textbook idiom yields to demonstrated bean
  precedent in the same package, and a "modernization" that introduces a
  style bean does not use is itself the violation — committed by the
  auditor.
- **google-java-format owns formatting — absolutely.** Formatting,
  import order, line length, and line breaks are NEVER findings, in any
  category, at any severity. If the fix is "reformat", it is not a
  finding.
- **Tests and conformance fixtures are data.** Fix waves never edit them
  without explicit user authorization. Read them for call-site evidence;
  never file findings against them.
- **BUILD policy** (AGENTS.md): fixes land as coherent behaviour slices
  with the affected module's checks green. Semantic checks are never
  loosened to make anything pass.
- **Re-read before every patch — strongly.** Concurrent writers share
  master; between your read and your write another process may have
  appended to any tracker or source file. Immediately before patching,
  re-read what you are about to touch and never clobber.

The senior engineer's heuristics, encoded:

- **Make the right thing easy and the wrong thing hard or impossible.**
- **Least surprise**: the common idiom must do the common thing.
- **Errors are values** — propagate with context, nothing swallowed,
  nothing ignorable without the compiler noticing.
- **Resources have owners**, and ownership is visible in the type.
- **Parse, don't validate**: once, at the boundary, into a type.
- **Precise beats true** (names); **symmetric APIs behave symmetrically**.
- **The call site is the design review.**
- **Trust is verified at boundaries**, not presumed between friends.

Invocation forms:

- `/style-audit` — whole repo main sources.
- `/style-audit <scope>` — one module/subtree.
- `/style-audit <scope> category=<ID>[,<ID>]` — restrict to categories.

Roles (verify these agent definitions still map before launching; if a
model or agent type is unavailable, probe it before switching providers —
never switch silently):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` — nothing
  else. Exclude vendored `*.hs`, residue directories, and `lode/` even if
  a future glob loosens (lode/ holds runbooks, decisions, research — not
  node artifact family source). Tests and conformance fixtures are
  read-only (read for call-site evidence, never file findings against
  them).
- **Audit tag**: default `style-audit-YYYY-MM-DD`.

## Categories — the closed taxonomy

| ID | Finding is | Never a finding |
|---|---|---|
| `IDIOM` | Unidiomatic Java 25: raw types; `instanceof`+cast chains; tag-int+`switch` where the sealed types + record patterns bean already uses elsewhere fit; two-phase init where a factory or record fits; `Optional.get()` without an adjacent guard (bean's established form is guard-then-get); mutable statics without the documented rationale bean's surviving ones carry; anonymous classes where lambdas fit. | Anything google-java-format owns; idiom bean deliberately established (imperative loops over streams, telescoping constructors, chosen exception style); upgrading to a *different* style bean does not use. |
| `READABILITY` | Reader-flow failures: control coupling via flags/out-params that forces the reader to hold the callee in mind; dead code paths; expressions doing three things at once; same-shaped methods behaving differently (misleading symmetry); names true but imprecise at the point of use (`process`, `handle`, `data`); wall-of-code methods whose steps deserve names. | Formatting, line length, import order; density that dissolves under one honest re-read; anything quality's SHAPE will name (see boundaries below). |
| `RELIABILITY` | Robustness discipline: resources without owners (no try-with-resources / Arena scoping); exceptions swallowed or rethrown context-free; failure signaled by a return value that real call sites demonstrably ignore; fail-slow (continuing in a known-bad state) where fail-fast is available; boxing/sign traps in comparisons. | Actual mishandling that already misbehaves — that is a DEFECTS.md defect (defect wins); style records the discipline gap that let it in. |
| `API-SURFACE` | Misuse-prone surfaces between producer and consumer *inside* a module: boolean traps where an enum reads at the call site; parameters that always travel together; ordering-sensitive call sequences a type could make linear; dangerous overload pairs (`int`/`Integer`, `(byte[])` vs offset+len); visibility wider than the module's need. | Cross-component boundaries (architecture's leg); conformance-pinned surfaces that mirror the upstream node's API. |
| `SECURE-DEFAULT` | Secure-by-default constructions at bean's trust boundaries — peer wire bytes (network-mux, network-protocols), disk/state deserialization (storage), the local node-to-client socket and wallet CLI input, tx submit (mempool/forge): parse-don't-validate at those boundaries (validation smeared along the pipeline instead of once into a typed value); exposed mutability on security-relevant types; secret/log hygiene posture; constant-time or canonicity discipline left to caller vigilance where the API could own it. | An actual vulnerability — the adversarial/defect leg's; the exploitable instance is a defect. Style records the posture that invites the class. |

## Severity

Style findings cap at **HIGH** — craft, not behaviour; if it already
misbehaves, it belongs to DEFECTS.md (defect wins on the same lines).

- **HIGH** — reliability discipline gap on a realistic exception/error path
  (leaks or corrupts quietly when it fails); an ignorable failure signal on
  a consensus-adjacent result with call sites that do ignore it; a
  secure-default gap on a trust-boundary type (wire bytes, disk/state
  deserialization, node-to-client/wallet CLI input, tx submit).
- **MEDIUM** — clear single-category violation with a bounded, mechanical
  fix.
- **LOW** — local polish: name sharpening, dead-path removal, idiom swap.

## Boundaries with the other trackers

- **DEFECTS.md (and GLM-DEFECTS.md, the second defect baseline) always
  win** on the same lines: an open defect row, or a GLM-DEFECTS entry,
  means the line is theirs — do not re-report it as style.
- **QUALITY.md does not exist yet** — state the boundary anyway, because
  the taxonomy exists: quality owns duplication, dead weight, the
  functional-vs-imperative *choice*, immutability, type-level invalid
  states, comment discipline, intra-method shape (guard-clause nesting,
  two-job methods). When both apply, quality wins the line and style
  stays silent. Until QUALITY.md exists, scouts still skip pure
  quality-shape candidates — they are not style findings.
- **PERF.md (and DEFECTS.md's PF section)** arbitrates any candidate whose
  fix has a measurable cost on a hot path.
- **TODO.md / TODO.PERF.md** — scheduled rewrites get no findings.

## Step 0 — Recon

- Per-package line counts:
  ```
  git ls-files '*/src/main/java/*.java' | xargs wc -l | awk '$2!="total" {n=split($2,a,"/"); pkg=(n>=8? a[1]"/"a[8] : a[1]); s[pkg]+=$1; c[pkg]++} END {for (k in s) printf "%6d %3d %s\n", s[k], c[k], k}' | sort -rn
  ```
- Verify the agent definitions still map to flash scouts and the
  senior-reviewer validator; probe before any provider switch.
- Read the baselines: **STYLE.md** (dedupe; it may not exist yet — first
  run creates it), **DEFECTS.md** and **GLM-DEFECTS.md** (defect wins),
  **PERF.md**, **TODO.md**/**TODO.PERF.md** (scheduled rewrites get no
  findings). QUALITY.md/ARCHITECTURE.md do not exist in this repo; the
  boundary rules above still apply.
- Skim two or three large files in each major module to calibrate
  **bean's idiom** before writing scout HINTS. The calibration observed
  when this skill was ported (2026-11-21; re-derive, code drifts):
  - Records are the value type (≈1,650 declarations), often nested in a
    service class; compact constructors defensively clone borrowed arrays
    by default — a documented borrow deviation is established, an
    undocumented one is a finding. A single mutable latch field is the
    stated reason to fall back to a `private static final class` with
    accessors.
  - Sealed interfaces + record patterns are the dispatch idiom
    (`case Error e -> throw e`); tag-int+switch is the deviation, not the
    norm.
  - Loops dominate streams ~13:1; codecs are imperative cursor loops
    (`pos`/`limit`). Rewriting a loop as a stream chain is usually an
    anti-modernization finding against the auditor.
  - Errors: `IllegalArgumentException`/`IllegalStateException` with rich
    string-concat context, plus module exception types (`CborException`,
    `ProtocolException`, `StorageException`, `DecodeException`,
    `ValidationException`) and `UncheckedIOException`. Context-free
    rethrow or swallow is the violation.
  - `Optional`/`OptionalLong` returned at API boundaries; hot paths get
    unboxed sentinel variants with a javadoc rationale
    (`tipNumberOrElse`); guard-then-`.get()` is accepted where adjacent.
  - `System.Logger` via `System.getLogger` everywhere (255 files); no
    other logging API.
  - Concurrency: virtual threads per mini-protocol; coarse `synchronized`
    store methods; volatile fields annotated with inline `// volatile
    read — …` comments; `while (true)` CAS/retry loops; shared static
    daemon watchdog executors are deliberate and documented — mutable
    statics *with* a documented node-wide rationale are established.
  - Telescoping constructors delegating via `this(...)`, including a
    package-private injection overload for tests; functional-interface
    callbacks (`Consumer`, `BiFunction`, `LongFunction`).
  - Javadoc is heavy and rationale-bearing: upstream cites, ADRs
    (`lode/decisions/`), defect ids, `lode/research/` docs, `cardano.bean.*`
    system properties read once at load, `AtomicLong` counters exported as
    `prometheus()` text.
  - FFM: `MemorySegment`/`Arena` zero-copy in cbor and crypto-ffi-sodium,
    with a single owning-copy entry point — imperative shapes there are
    contract, not style.

## Step 1 — Batching

Target ~800–2,700 lines per scout batch, one package per batch. HINTS must
state the package's established idiom (from Step 0 calibration) so scouts
check *against* it, not against their textbook. Launch **all scouts in one
message**.

## Step 2 — Scout wave (muse headless scouts)

Each scout gets this template (fill SCOUT-ID, SCOPE, HINTS):

```
READ-ONLY style audit scout. Repo: cardano-bean. You must NOT create/modify/delete any file
and must NOT run builds or tests — static code reading plus grep only.

Step 1: Read STYLE.md at the repo root if it exists (never re-report its entries). Read the
DEFECTS.md and GLM-DEFECTS.md entries in your scope — open defects win on the same lines; do
not re-report them as style. QUALITY.md does not exist yet, but skip pure quality-shape
candidates anyway (duplication, dead weight, functional-vs-imperative choice, immutability,
type-level invalid states, comment discipline, intra-method shape) — they are not style.
TODO.md-scheduled rewrites get no findings.
Step 2: Read EVERY file in your scope fully. Apply the senior engineer's heuristics:
right-thing-easy-wrong-thing-hard; least surprise; errors are values; resources have
owners; parse-don't-validate; precise beats true; symmetric APIs behave symmetrically;
the call site is the design review. Hunt findings ONLY in these categories:
  IDIOM        — unidiomatic Java 25 (raw types, instanceof+cast, tag+switch vs the sealed
                 types and record patterns this repo uses, two-phase init where a
                 factory/record fits, unguarded Optional.get(), undocumented mutable
                 statics, anonymous classes where lambdas fit).
  READABILITY  — control coupling via flags/out-params; dead paths; three-things
                 expressions; misleading symmetry; imprecise-at-use names; wall-of-code
                 methods needing named steps.
  RELIABILITY  — unowned resources; swallowed/context-free exceptions; failure returns
                 that call sites ignore (cite the call site); fail-slow where fail-fast
                 exists; boxing/sign traps.
  API-SURFACE  — boolean traps; always-together params; ordering-sensitive sequences;
                 dangerous overloads; too-wide visibility. Cite a suffering call site.
  SECURE-DEFAULT — at bean's trust boundaries (peer wire bytes in network-mux/
                 network-protocols, disk/state deserialization in storage, node-to-client
                 socket and wallet CLI input, tx submit): validation smeared instead of
                 parse-once-at-boundary; exposed mutability on security-relevant types;
                 discipline left to caller vigilance where the API could own it.
Step 3: For each candidate verify the bar: (a) name its category; (b) CONSEQUENCE — the
concrete harm to a reader, maintainer, or operator (what they must hold in mind, what
rips beyond the obvious, what leaks or gets silently ignored); cite the call site
where that is where the harm lands; (c) AFTER — the idiomatic replacement sketch;
(d) confirm it is not quality's or a defect's line; (e) re-read cited lines, confirm
current line numbers. If you cannot name the consequence, it is taste — drop it.

REPO IDIOM (law for this batch — check against it, not your textbook): <error style,
Optional discipline, loop-vs-stream, record/sealed usage established in this package —
from the coordinator's Step 0 calibration>

SCOUT <id>. SCOPE (read all): <glob(s) or explicit files>.
HINTS: <2-4 batch-specific pointers: established idioms, known trust boundaries,
adjacent DEFECTS/GLM-DEFECTS entries to respect.>

REPORT FORMAT — final message contains ONLY candidates (max 8, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: IDIOM|READABILITY|RELIABILITY|API-SURFACE|SECURE-DEFAULT
SEVERITY: HIGH|MEDIUM|LOW
CLAIM: <one sentence>
CONSEQUENCE: <reader/maintainer/operator harm, concrete>
CALLSITE: <citing call site(s), where applicable>
EVIDENCE: <2-4 sentences with short exact quotes>
AFTER: <the idiomatic replacement sketch>
If nothing clears the bar output exactly: NO CANDIDATES. Formatting, naming taste
without consequence, and modernizations into a style this repo does not use are not
findings.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- Merge cross-scout duplicates (adjacent batches share files), keeping the
  stronger evidence.
- **Follow call-site chains**: an API-SURFACE or RELIABILITY finding whose
  cited call site lives outside the scout's batch — grep the consumers
  yourself and complete the evidence.
- Drop candidates restating a STYLE.md row, winning lines of
  DEFECTS.md/GLM-DEFECTS.md, and `path:line` collisions with open defects.
- Assign each survivor its final STYLE.md id now: the fixed tracker prefix
  `ST` + the next running number (ST1, ST2, …), continuing across passes —
  never a single letter (DEFECTS.md already burned `S` and most others)
  and never a per-tag prefix (`(discovered in <tag>)` in the Finding cell
  identifies the pass). DEFECTS.md ids are a separate namespace.
- Group survivors into validator batches of ≤8 by module.

## Step 4 — Validator wave (senior-reviewer agents)

Launch all validators in one message. Template:

```
You are the final gate of a style audit: a senior systems engineer with decades of
composable, readable, robust, and secure systems code, reviewing cardano-bean's Java 25
sources. READ-ONLY: no file edits, no builds/tests; static reading plus grep only.

Below are N style candidates reported by a scout. For EACH, independently: (1) open
every cited site and call site, confirm lines/quotes; (2) re-derive the consequence
yourself — does the reader really hold that in mind, does that exception path really
leak, do those call sites really ignore the result?; (3) judge the AFTER sketch — is it
idiomatic for THIS repo's established style, clearly clearer, and behaviour-preserving?;
(4) try hard to REFUTE it with these classes:
- TASTE: no consequence survives scrutiny — preference wearing craft's clothes.
- FALSE-CONSEQUENCE: the cited harm dissolves on reading the real path or call site.
- IDIOM-ESTABLISHED: bean's own established idiom sanctions the shape — cite the bean
  package precedent (loops-over-streams, sealed-switch dispatch, telescoping
  constructors, guard-then-get Optional, documented mutable statics); the scout's
  textbook is not law here.
- QUALITY-REFILE / ARCHITECTURE-REFILE: the line belongs to quality's or architecture's
  taxonomy (those trackers do not exist in this repo yet — park it for a future audit,
  verdict <X>-REFILE, do not land it in STYLE.md).
- DEFECT-REFILE: the line is an actual defect — DEFECTS.md (or GLM-DEFECTS.md) owns it,
  defect always wins — re-file, verdict DEFECT-REFILE.
- DELIBERATE-SURFACE: the API mirrors a pinned upstream/reference surface (check the
  conformance/ catalogue); its shape is conformance-mandated.
- HOT-PATH-COST: the "craft" fix costs a hot path (defensive copies, allocation per
  call) — PERF.md / DEFECTS.md's PF section arbitrates that path.
- FFM-CONTRACT: the shape (imperative loop, manual close/Arena discipline, signature
  form) is dictated by the MemorySegment/Arena/FFM boundary (cbor zero-copy readers,
  crypto-ffi-sodium downcalls).
- FRAMEWORK-PATTERN: two-phase or lifecycle shape is the framework's (virtual-thread
  per mini-protocol lifecycle, JDK service loader).
- TEST-LOCK: only fix path edits tests or conformance fixtures (they are data in this
  repo) — keep verdict, mark tests-pinned.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED | QUALITY-REFILE | ARCHITECTURE-REFILE | DEFECT-REFILE
ID: <the candidate's assigned STYLE.md id>
FILE: <final path>:<line>
CATEGORY: <final>
SEVERITY: <final HIGH|MEDIUM|LOW>
TRACKER-ROW: | <Id> | confirmed | <severity> | <CATEGORY> | <one-sentence finding> | `<path>:<line>` |
(omit TRACKER-ROW for REFUTED and REFILEs; severity lowercase in the row)
REASON: 2-4 sentences quoting decisive code or bean-idiom precedent.

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration to restate if a validator drifts: consequences on
realistic failure paths and trust-boundary types are the HIGHs; anything
whose harm requires an unusual reader or a hypothetical feature caps at
MEDIUM, usually LOW.

## Step 5 — Coordinator double-verification

1. **Personally read** the decisive region of every HIGH — the definition
   *and* the cited call site or exception path.
2. **Machine-verify every table anchor** (scratch file outside the repo,
   e.g. `/tmp/<tag>_block.md` holding the pending rows):
   ```
   grep -oE '`[^`]+:[0-9]+`' /tmp/<tag>_block.md | tr -d '`' \
     | while read f ln; do awk -v ln="$ln" 'NR==ln' "$f" | grep -q . || echo "MISSING $f:$ln"; done
   awk -F'|' '/^\|/ && $2 !~ /^ *Id */ {
     id=$2; st=$3; sev=$4; cat=$5;
     if (st !~ /confirmed|disputed|refuted|not verified/) print "BAD STATUS " id;
     if (sev !~ /high|medium|low/) print "BAD SEVERITY " id;
     if (cat !~ /IDIOM|READABILITY|RELIABILITY|API-SURFACE|SECURE-DEFAULT/) print "BAD CATEGORY " id;
     if (seen[id]++) print "DUP ID " id }' /tmp/<tag>_block.md
   ```
   Zero MISSING, zero BAD, zero DUP is the bar.
3. Spot-check one consequence claim per module: open the cited call site /
   exception path and confirm it says what the row claims. A failed spot
   check re-opens the batch.
4. Re-run dedupe within the block, and against DEFECTS.md/GLM-DEFECTS.md
   open entries (the trackers must never carry the same line); once
   QUALITY.md exists, against its open entries too.

## Step 6 — Land in STYLE.md

Maintain a root `STYLE.md` — **create on first run** with a one-line header
naming the table format and the five categories — in bean's DEFECTS.md
table shape:

`| Id | Status | Severity | Category | Finding | Location |`

Statuses as in DEFECTS.md: `confirmed`, `disputed`, `refuted`,
`not verified`; the `Location` cell is a backticked `path:line`. Per the
constitution, immediately before patching re-read TODO.md, DEFECTS.md,
GLM-DEFECTS.md, PERF.md, and STYLE.md itself — concurrent writers on
master may have appended; never clobber. Append the block under existing
rows (after the index table on first run), separated by a blank line.

DEFECT-REFILE survivors are appended to DEFECTS.md's index table in *its*
format under a fresh unused two-letter prefix of its own (single letters
are long exhausted; pick one outside the family prefixes QT/ST/AR/FM/FZ/OF,
e.g. `SL1…`), status `not verified` until the defect leg verifies them;
never silently drop them (DEFECTS.md is a git-excluded machine-local file —
those rows never ride a commit; the STYLE.md landing commit remains this
run's record). QUALITY- and
ARCHITECTURE-REFILEs are recorded in the commit message (their trackers do
not exist yet).

Commit on a feature branch (the pre-commit hook refuses commits on
master), signed, author and committer `Moritz Angermann
<moritz@zw3rk.com>`, and no attribution trailers —
`scripts/check-commit-trailers.sh` refuses `Co-authored-by:`,
`Signed-off-by:`, and Generated-with lines:

`docs(style): record <tag> <scope> style audit findings`

with counts per category, refutation stats, re-files forwarded, and
tests-pinned markers.

## Step 7 — Fix wave (offer, don't assume)

Group confirmed rows into work orders (category × module) and dispatch
`worker` agents concurrently as `refactor(<module>): …` commits that
reference the STYLE ids they close — compiling, tests green and untouched
(tests and conformance fixtures are data; tests-pinned rows wait for
explicit user authorization). API-surface fixes are **viral**: recompile
every consuming module, not just the producer. BUILD discipline for every
fix: the affected module's tests (e.g. `gradle :ledger-conway:test`);
google-java-format applied only to the edited files, never the whole tree,
from a worktree; new files carry the zw3rk/Moritz two-line Apache-2.0
header (`scripts/check-license-headers.sh`); re-read each file
immediately before patching (concurrent writers). Coordinator diffs every
fix commit against its AFTER sketch. Behaviour is the boundary: a fix
that would change observable behaviour — protocol, consensus, ledger,
rollback, chain-sync integrity — is a defect in disguise; re-file to
DEFECTS.md.

## Lessons that keep this honest

- **Taste dressed as craft is the failure mode.** Consequence-or-drop is
  the whole game; the validator's first job on every candidate is to ask
  "says who, and what happens to them".
- **Bean idiom outranks textbook idiom.** The twin failure of a style
  audit: flagging established bean idiom as unidiomatic (the imperative
  loops, the telescoping constructors, guard-then-get), and modernizing
  code into a style bean rejected. Step 0 calibration binds the auditor
  too.
- **The formatter is not a finding.** google-java-format owns formatting,
  import order, and line length, absolutely.
- **The call site is the design review.** Findings about a surface
  without a cited consumer are hypotheses; grep the consumers before
  believing ergonomics claims.
- **Ignored results are measurable.** "Callers might ignore this boolean"
  is weak; "these three call sites do" is a HIGH waiting for its defect.
- **Craft fixes can cost.** Defensive copies, fail-fast rewrites, and
  parse-once boundaries all have price tags; bean's PERF.md and the PF
  section arbitrate the hot ones — several of bean's documented borrow
  deviations exist precisely because a clone was the dominant GC feeder.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.

Provenance: ported from redeye's `style-audit` (proven: 2026-11-20 run —
34 scouts → 226 candidates → 172 STYLE.md entries, 12 refuted, 41
re-filed; see redeye's skill for that run's lessons). Bean-specific
adaptation: tracker tables, constitution, commit rules, trust boundaries,
and Step 0 calibration were rewritten for cardano-bean on 2026-11-21;
bean calibration observed at port time is recorded in Step 0 — re-derive
it each run, and never report bean numbers that this run did not produce.
