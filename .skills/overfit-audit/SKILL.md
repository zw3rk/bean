---
name: overfit-audit
description: >
  Coordinator-driven massively parallel overfitting audit for cardano-bean —
  hunts specificity without provenance, the dual of quality-audit's YAGNI
  (generality without demand). Bean is a from-scratch Java reimplementation
  of Cardano trained on a conformance corpus and an observed Haskell oracle,
  which makes this arguably the most existential audit of the family: it
  finds fitted constants and thresholds no CIP / formal spec / cddl file
  cites, special-case branches keyed on era numbers, chain ids and network
  magic (one devnet's quirk — the magic-164 Leios shape — baked into the
  rules), types that hardcode one chain's instance instead of the protocol
  domain, constraints whose tightness forces disproportionate complexity,
  tests and vectors that assert instances rather than rules (circularity),
  and behaviour copied from observed cardano-node output with no spec
  citation — oracle-quirk parity that is mainnet fork risk the day the real
  network, or a different node implementation (Amaru, Dingo, Yano), does
  something the pinned node never did. Scout agents apply a
  provenance-or-drop gate — every finding names the fitted thing, where its
  tightness came from (citation, or nowhere, which is itself the finding),
  and the generality cost — validator agents refute via
  protocol-mandated / cited-constraint / conformance-pin /
  false-generality / cold-fit / cost-of-generality / test-lock classes,
  and confirmed findings land in OVERFIT.md (cap HIGH). Constraint-
  distortion findings produce ADR-review proposals into lode/decisions/,
  never unilateral relaxation. Use whenever the user asks whether bean is
  overfitted or too specific, worries a constraint is too tight or poor,
  notices the code would be much simpler without one constraint, or
  mentions overfitting, golden-vector lock-in, magic constants, oracle
  quirks, or instance-vs-rule distinctions.
---

# Overfit Audit (cardano-bean)

Run the three-wave adversarial structure — scouts (cheap, wide) →
validators (expensive, deep) → coordinator double-verification — aimed at
**specificity without provenance**. The audit family's question set gains
this lens: does it work? — does it match the Haskell node? — simplest
code? — honest cost? — components keep their promises? — every case in a
stated scope? — what does randomization find? — and here: **does the code
encode the rule, or the instances we happened to observe?**

**The statistics analogy, made exact for bean.** The training set is
bean's conformance corpus plus the observed cardano-node: the vectors in
`conformance/vectors/` (13 domains), the pinned `conformance/cbor-dataset/`
(commit id in `conformance/cbor-dataset/pin`), the NDC observations in
`conformance/ndc/`, the HC-series (Haskell-comparison) rows in DEFECTS.md,
and `conformance/testing.goal`'s equivalence objective. All-green tests
are low training error. Overfitting is low training error plus poor
generalization: the code fits exactly what was observed and is wrong — or
contorted — everywhere else. This audit is the regularizer: **every degree
of specificity must be paid for with evidence.** A threshold nobody can
cite is a fitted polynomial term; a branch that exists to make one fixture
pass is memorization of a training point; a constraint that costs
disproportionate complexity is a parameter chosen on one observation.

**Bean's existential version of this audit: oracle-quirk parity is
mainnet fork risk.** If bean copied an observed cardano-node quirk that no
CIP, formal spec, or cddl file mandates, bean forks the day the real
network (or a different node implementation) does something the pinned
node never did. `conformance/testing.goal` decrees implementation over
specification ("where they disagree the implementation is what the network
runs") — that decree is itself the load-bearing citation for most parity
behaviour, and the conformance catalogue's deviation classes (MUST-INHERIT,
MAY-HARDEN, …) arbitrate which is which. The dangerous findings are the
observed behaviours with *no* catalogue row behind them.

**The duality with YAGNI (quality-audit) — read this twice.** YAGNI kills
generality without demand; overfit kills specificity without provenance.
This audit does **not** advocate speculative generality — that is YAGNI's
prey and stays dead. Generality is claimed only where the rule (the CIP,
the formal spec, the cddl file, the protocol domain) is more general than
the code. An entry in QUALITY.md's YAGNI category and an entry here can
never describe the same line: one says "built for no one", the other says
"built for exactly one, unjustified". Bean's QUALITY.md does not exist
yet — the disjointness check applies from the run that creates it; until
then check against the YAGNI-shaped entries wherever they live.

The hazard specific to this audit: **relabelling taste as overfitting**,
and its twin, **genericizing away real invariants** (the "simpler general
version" that quietly accepts an invalid block or transaction — in bean
that is not a style issue, it is a chain fork; INVALID-STATE's and the
catalogue's MUST-INHERIT territory). Two gates do the work:

1. **Closed taxonomy** — a finding must be one of the six categories
   below.
2. **Provenance-or-drop** — every finding names (a) the *fitted thing*
   (constant, branch, type, constraint, test, behaviour); (b) its
   *provenance* — the citation that fixes its tightness (CIP number,
   formal-spec section, `cddl/specs/*.cddl` line, conformance catalogue
   finding id, ADR clause, pin file), or the admission that there is
   none — **nowhere is itself the finding**; (c) the *generality cost* —
   the class of inputs or futures it misfits, or the complexity the
   constraint forces; (d) the AFTER: a derivation, a cited-and-justified
   value, or the relaxed-constraint simpler shape. A specificity with
   provenance is a spec. A specificity without one is a suspect.

Invocation forms:

- `/overfit-audit` — whole repo main sources.
- `/overfit-audit <scope>` — one module/subtree (the 18 Gradle modules:
  bean-platform, benchmark, cbor, consensus, crypto, crypto-ffi-sodium,
  ledger-byron, ledger-conway, ledger-dijkstra, network-mux,
  network-protocols, node-app, node-diagnostics, node-diffusion,
  node-observability-api, plutus-uplc, storage, testkit).
- `/overfit-audit <scope> category=<ID>[,<ID>]` — restrict to categories.
- `/overfit-audit constraints` — audit the constraints themselves (the
  corpus below): evidence class per constraint, distortion yield if
  relaxed, ADR-review proposals out.

Roles (verify these agent definitions still map before launching; probe
with one cheap scout before any provider switch):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` (~1,200
  files; package prefix `com.zw3rk.bean`). Exclude vendored Haskell
  (`.cache/**/*.hs`, e.g. the cbor-dataset checkers — untracked cache
  data, not bean source) and residue directories. `lode/` is excluded
  except in `constraints` mode, where it is the primary source. Tests and
  conformance fixtures are DATA — the training set: read as evidence,
  never file fixes against them without explicit authorization; findings
  whose only fixable instance lives in a test or vector land with Status
  `tests-pinned` and wait.
- **Audit tag**: default `overfit-audit-YYYY-MM-DD`.

## Categories — the closed taxonomy

| ID | Finding is | Never a finding |
|---|---|---|
| `FITTED-CONSTANT` | A constant/threshold/cap/limit/SLO with no CIP, formal-spec, or cddl citation: odd values, magic caps, timing budgets whose only justification is that tests assert them (circularity — the test pins the fitted value). Name where the value should come from (which CIP, which cddl rule, which genesis file, which config). | Constants whose citation exists (cddl bound, cryptographic parameter, protocol clock, KES rounds, digest lengths); cold-path constants where the yield is ~0. |
| `SPECIAL-CASE` | A branch that makes specific fixtures/vectors pass instead of implementing the rule: keyed on exact inputs, era numbers, chain ids, network magic — e.g. the magic-164 Leios devnet's shape (docs/networks.md: mainnet 764824073, preprod 1, preview 2, leios 164) or one devnet's topology baked into general rules. Test: would a slightly different valid input take the wrong path? | Guards on protocol-defined cases (era and Conway major-version boundaries are the protocol's own special cases — the hard-fork combinator owns them); validation of genuinely distinct formats (Byron vs Shelley encodings). |
| `HARD-CODED-INSTANCE` | Types/shapes that bake the observed instance into the domain: per-chain params as constants (magics, epoch lengths, genesis values that belong in shelley-genesis.json / conway-genesis.json), era structures as fixed arrays, one network's topology as the type in what is per-deployment configuration. | Instance shapes that *are* the protocol (fixed digest lengths, VRF proof sizes, fixed-depth header structure the cddl mandates). |
| `CONSTRAINT-DISTORTION` | The centrepiece: a constraint — ADR clause in `lode/decisions/`, an architecture/perf baseline in `config/architecture/` or `config/perf/`, a requirement in `conformance/testing.goal|.plan|.prd` — whose tightness forces disproportionate complexity: relaxing, correcting, or deleting it would make bean significantly simpler, more generic, easier to understand. Cite the constraint, show the contortion, sketch the simpler shape, state the constraint's provenance and its evidence class (protocol decree / one observation of the Haskell node / an engineer's guess that ossified). | Constraints that are load-bearing with real evidence — only a falsified premise reopens them (architecture-audit's rule). |
| `TEST-LOCKED-RULE` | Tests/vectors that assert instances not rules: self-generated golden values where the ground-truth ladder (`conformance/VECTORS.md`: haskell-golden > haskell-run > computed-locally > derived-from-source) says the expectation was never confirmed; assertions on fitted constants; regressions pinning bug-shaped behaviour (the HC lesson: HC2 found `Regression_cbor6_2` pinning a divergent duplicate-key refusal). Every vector must name its origin — reference-extracted or self-generated. Evidence, `tests-pinned`. | Vectors with confirmed ground truth asserting spec behaviour (GROUND_TRUTH_PENDING is already marked by the vector's own status); tests that parameterize the class. |
| `OBSERVED-NOT-IMPLIED` | Behaviour matching observed cardano-node output with no CIP/cddl/formal-spec citation *and no catalogue deviation row*: parity with an oracle quirk, not a protocol rule. Bit-exact parity goals force encoding upstream's incidental choices; the risk lands when upstream changes or the real network does something the pinned node never did. Feed every confirmation to conformance's fork-risk triage the same day (the conformance-audit skill when ported; otherwise the deviation triage in `conformance/README.md` + `CATALOGUE.md`). | Behaviours the catalogue mandates as MUST-INHERIT (that row is the citation — this is CONFORMANCE-PIN, not a finding). |

## Severity (OVERFIT.md entries — structural, capped at HIGH)

- **HIGH** — constraint-distortion with large simplification yield (the
  "one overly specific constraint" case); observed-not-implied on a
  consensus surface (quirk-parity with fork potential); fitted constant
  on a trust boundary where the tight value threatens to reject valid
  input *if it has not already* — if it already does, that is a
  conformance defect (reject-valid): file it in DEFECTS.md, defect wins.
- **MEDIUM** — clear single-category violation with bounded fix.
- **LOW** — local de-fitting: cite-or-derive a constant, generalize a
  name.

Boundary rules: an existing DEFECTS.md / DEFECTS.done.md / GLM-DEFECTS.md
entry wins on the same lines; QUALITY's YAGNI and this audit are disjoint
by definition (generality without demand vs specificity without
provenance — a line is one or the other, never both);
architecture-audit owns *who owns what*, this audit owns *how tight the
fence is*.

## Step 0 — Recon

- Per-module line counts:

  ```
  git ls-files '*/src/main/java/*.java' | xargs wc -l \
    | awk '/ src\//{split($2,p,"/"); lines[p[1]]+=$1; files[p[1]]++}
           END{for(m in lines) printf "%7d %4d %s\n", lines[m], files[m], m}' | sort -rn
  ```

- In `constraints` mode, enumerate the constraint corpus first (verify
  each exists before citing): `lode/decisions/*.md` (the retained ADRs,
  0000–0042 with deliberate gaps — 0040/0041 are unretained and must
  never be cited or renumbered), `conformance/testing.goal`,
  `conformance/testing.plan`, `conformance/testing.prd`,
  `config/architecture/` (module-layers.tsv,
  zw3rk-artifact-family.tsv, zw3rk-node-runtime-allowed-modules.tsv,
  file-size-baseline.tsv, junit-permitted-skips.txt, …),
  `config/perf/baseline-local-darwin-arm64-hotspot.json`,
  `docs/networks.md`, and the network config sets `config/mainnet/`,
  `config/preview/`, `config/e2e/`; pins: `conformance/cbor-dataset/pin`,
  `conformance/ndc/pins.env`, and the vendored-at commits named in
  `cddl/specs/*.cddl` headers.
- Engine gate: `command -v muse` (scout wave runs headless); validator agent `senior-reviewer` still maps to GLM-5.3 @ max.
- Read the baselines: **OVERFIT.md** (does not exist yet — the first run
  creates it; dedupe against it from then on), **DEFECTS.md** via a
  scoped grep digest (956KB — never read whole: the Index table plus
  `grep -n '<module-path>' DEFECTS.md DEFECTS.done.md GLM-DEFECTS.md`;
  defect wins), the HC pass rows for the audited modules (line ~3430:
  "Haskell-comparison deep pass"), **QUALITY.md** YAGNI entries if it
  exists (disjoint), **PERF.md** (the cost-of-generality arbiter), and
  `conformance/MANIFEST.json` + `catalogue/` when touching conformance
  surfaces.

## Step 1 — Batching

Target ~800–2,700 lines per scout batch, one package per batch. HINTS
must name the package's constraint anchors — which ADRs and
architecture/perf baselines govern it, which cddl spec frames it, which
vectors/fixtures train it and what ground-truth class those vectors
carry — so provenance is checkable, not vibed. Launch **all scouts in
one message**.

## Step 2 — Scout wave (muse headless scouts)

```
READ-ONLY overfit audit scout. Repo: cardano-bean (<repo>). You must NOT
create/modify/delete any file and must NOT run builds or tests — static
code reading plus grep/ripgrep (and, in constraints mode, lode/ documents)
only.

Step 1: Read <repo>/OVERFIT.md (never re-report its entries; absent on the
first run). Skim the DEFECTS.md digest for your modules (defect wins) and
QUALITY.md's YAGNI entries if it exists (disjoint: generality-without-demand
is theirs, specificity-without-provenance is yours).
Step 2: Read EVERY file in your scope fully, treating the test suite,
conformance vectors (conformance/vectors/), and fixtures as the training
set: constants tests assert, fixtures that exist, vectors the code matches.
Hunt ONLY:
  FITTED-CONSTANT    — constants/thresholds/caps/SLOs no CIP / formal spec /
                       cddl file cites; tests asserting the value are
                       circularity, not provenance.
  SPECIAL-CASE       — branches keyed on specific inputs/era numbers/chain
                       ids/network magic that make fixtures pass instead of
                       implementing the rule (watch for the magic-164 Leios
                       devnet's shape baked into general rules).
  HARD-CODED-INSTANCE— types/shapes baking the observed instance (per-chain
                       params, era structures, one network's topology) into
                       the domain instead of reading configuration/genesis.
  CONSTRAINT-DISTORTION — an lode/decisions/ ADR clause, config/architecture/
                       or config/perf baseline, or conformance/testing.*
                       requirement whose tightness forces disproportionate
                       complexity; relaxing it would simplify significantly.
                       Cite the constraint and show the contortion.
  TEST-LOCKED-RULE   — tests/vectors asserting instances not rules
                       (self-generated goldens against VECTORS.md's
                       ground-truth ladder, fitted-constant assertions,
                       bug-shaped regressions). Mark tests-pinned.
  OBSERVED-NOT-IMPLIED — behaviour matching observed cardano-node output
                       with no CIP/cddl/formal-spec citation AND no
                       conformance catalogue deviation row: oracle-quirk
                       parity — mainnet fork risk.
Step 3: For each candidate verify provenance-or-drop: (a) name the fitted
thing; (b) PROVENANCE — the citation fixing its tightness (CIP number,
formal-spec section, cddl/specs file:line, catalogue finding id, ADR
clause, pin), or "none found" (itself the finding); (c) COST — the misfit
class or the complexity the constraint forces; (d) AFTER — derivation,
cited value, or the relaxed-constraint simpler shape; (e) re-read cited
lines, confirm current line numbers. If the citation exists and holds, it
is a spec, not a finding — drop it. A catalogue MUST-INHERIT row is a
citation: that is CONFORMANCE-PIN, not overfitting.

SCOUT <id>. SCOPE (read all): <files>.
HINTS: <constraint anchors: governing ADRs/baselines, framing cddl spec,
training fixtures and their ground-truth class, protocol-bounded small-n's,
reference-extracted vs self-generated vectors.>

REPORT FORMAT — final message contains ONLY candidates (max 8, strongest
first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: FITTED-CONSTANT|SPECIAL-CASE|HARD-CODED-INSTANCE|CONSTRAINT-DISTORTION|TEST-LOCKED-RULE|OBSERVED-NOT-IMPLIED
SEVERITY: HIGH|MEDIUM|LOW
CLAIM: <one sentence>
FITTED: <the constant/branch/type/constraint/test/behaviour>
PROVENANCE: <citation or "none found">
COST: <misfit class or forced complexity>
AFTER: <derivation / cited value / simpler relaxed shape>
EVIDENCE: <2-4 sentences with short exact quotes>
If nothing survives the gate output exactly: NO CANDIDATES. Spec-cited
specificity, protocol-owned special cases, catalogue-mandated parity, and
YAGNI territory are not findings.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- Merge cross-scout duplicates, keeping the stronger provenance evidence.
- **Cross-scope distortion**: a constraint's contortion usually spans
  modules — when a scout's evidence stops at a batch border, follow the
  constraint yourself (grep the ADR clause in `lode/decisions/`, the
  baseline row in `config/architecture/`, the constant's other uses) and
  complete the yield picture.
- Drop restatements of OVERFIT.md entries, DEFECTS-winning lines, and
  YAGNI collisions. Group survivors into validator batches of ≤8 by
  constraint anchor.

## Step 4 — Validator wave (senior-reviewer agents)

```
You are the final-gate VALIDATOR for an overfitting audit of cardano-bean
(<repo>). READ-ONLY: no file edits, no builds/tests; static reading plus
grep (and lode/ documents) only.

Below are N candidates. For EACH, independently: (1) open the cited code
and tests, confirm quotes and line numbers; (2) re-derive the provenance
yourself — open the claimed citation (CIP, ledger formal spec, cddl/specs
file — the specs are in-repo, vendored at pinned upstream commits named in
each file's header; conformance catalogue finding; lode/decisions/ ADR;
config baseline; pin file) and check it actually fixes this tightness —
inverted citations are this family's #1 failure mode; (3) judge the AFTER
sketch: does the generalized/derived version stay sound? (4) try hard to
REFUTE it with these classes:
- PROTOCOL-MANDATED: a CIP, the formal spec, or cddl/specs mandates the
  tightness — cite it; the specificity is correct.
- CITED-CONSTRAINT: an lode/decisions/ ADR or config/architecture|perf
  baseline pins it deliberately; only a falsified premise reopens (say
  which premise).
- FALSE-GENERALITY: the "simpler general" version quietly accepts invalid
  blocks/transactions or breaks a real invariant — in bean the tightness
  may be exactly what keeps the node off its own chain (cross-ref the
  catalogue's MUST-INHERIT deviations).
- CONFORMANCE-PIN: parity with the observed Haskell node INCLUDING quirks
  is mandated (conformance/testing.goal decrees implementation over spec;
  a catalogue MUST-INHERIT row is the citation); the quirk is load-bearing
  by decree — but confirm the fork-risk note for conformance's triage.
- COLD-FIT: the fitted thing sits where the yield is ~0; severity floor
  LOW.
- COST-OF-GENERALITY: generalizing costs a hot path — PERF.md and
  config/perf/baseline-*.json arbitrate.
- TEST-LOCK: the instance-encoding lives in tests or vectors (they are
  data, the training set) — keep verdict, mark tests-pinned.
(5) For CONSTRAINT-DISTORTION, estimate the simplification yield
honestly: how many lines/branches/types disappear if the constraint is
relaxed or corrected?

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED
FILE: <final path>:<line>
CATEGORY: <final>
SEVERITY: <final HIGH|MEDIUM|LOW>
STATUS: confirmed | tests-pinned
YIELD: <for distortion: the simplification the relaxation buys; else the
de-fit scope>
TRACKER-ROW: | <ID> | <STATUS> | <severity> | <category> | <one-sentence
finding> | `<path>:<line>` | (omit for REFUTED; the coordinator assigns
final ids)
REASON: 2-4 sentences quoting decisive code or the decisive citation.

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration to restate if a validator drifts: distortion yield
and consensus-surface quirks are the HIGHs; anything whose harm requires
a hypothetical future caps at MEDIUM.

## Step 5 — Coordinator double-verification

1. **Personally read** every HIGH's fitted region *and* its claimed
   provenance citation — verify one citation per batch by opening the
   cited document (the CIP/cddl/catalogue row/ADR); an inverted citation
   fails the batch, not the entry.
2. **Machine-verify every anchor** (scratch file outside the repo — never
   commit evidence or state):
   ```
   sed -n 's/^| [^|]* | [^|]* | [^|]* | [^|]* | [^|]* | `\([^`]*\):\([0-9]*\)`.*/\1 \2/p' /tmp/<tag>_block.md \
     | while read f ln; do awk -v ln="$ln" 'NR==ln' "$f" | grep -q . || echo "MISSING $f:$ln"; done
   ```
3. Spot-check one YAGNI-disjointness call per module against QUALITY.md
   (when it exists): the confirmed entry must not overlap an open YAGNI
   line.
4. Re-run dedupe within the block, and against the DEFECTS digest once
   more.

## Step 6 — Land in OVERFIT.md

`OVERFIT.md` does not exist yet — the first run creates it at the repo
root with a one-line header (format + categories), then the table:

`| Id | Status | Severity | Category | Finding | Location |`

Status is `confirmed`, or `tests-pinned` when the finding's fixable
instance lives in tests/vectors (wait for authorization; never edit the
training set unilaterally). Location is a backticked `path:line` (the
anchor machine-check parses it). Ids: a fresh prefix per pass — the
single letters are long exhausted in DEFECTS.md, so take a fresh
TWO-LETTER prefix not already used in DEFECTS.md, DEFECTS.done.md,
GLM-DEFECTS.md, or OVERFIT.md (e.g. `OF` for the first run) and number
`OF1, OF2, …`. Append rows under existing entries; never renumber.

Bean has concurrent writers — re-read every tracker immediately before
patching (AGENTS.md), and re-read after writing to confirm no interleaved
change was clobbered.

Commit: author and committer `Moritz Angermann <moritz@zw3rk.com>`,
signed, no attribution trailers (`scripts/check-commit-trailers.sh`
refuses them), message `docs(overfit): record <tag> <scope> overfit audit
findings`, body with counts per category, refutation stats (expect
PROTOCOL-MANDATED and CONFORMANCE-PIN to dominate — a run that confirms
everything it sees is a run that never opened a cddl file or the
catalogue), tests-pinned count, and any OBSERVED-NOT-IMPLIED findings
forwarded to conformance's fork-risk triage the same day.

## Step 7 — Constraint review + fix wave (offer, never assume)

Two tracks, both gated on user confirmation:

- **Constraint-review track** (for CONSTRAINT-DISTORTION): an ADR-review
  proposal into `lode/decisions/` at the next free number (0043+;
  0040/0041 are deliberately unretained — never reuse their numbers) —
  the cited constraint, its evidence class, the yield, the relaxed
  wording, and what re-validation the relaxation demands. This audit
  **never relaxes a constraint unilaterally**: constraints are decisions,
  and relaxing one is a new decision with its own blast radius
  (conformance parity may *depend* on the tightness).
- **De-fit track** (for the rest): work orders grouped by category ×
  module — cite-or-derive constants, collapse special cases into the
  rule, lift instance shapes to configuration/genesis — as
  `refactor(<module>):` commits, tests green and untouched;
  tests-pinned entries wait for authorization. Behaviour is the family
  boundary: a de-fit that changes observable behaviour is either a
  conformance question (if the behaviour was mandated) or a defect fix —
  route it accordingly, and remember vectors may need re-extraction from
  the reference, never re-assertion of the fitted value. Never weaken a
  protocol, consensus, ledger, rollback, or chain-sync semantic check to
  make a candidate fit (AGENTS.md).

## Lessons that keep this honest

- **The citation is the audit.** Provenance-or-drop is the whole game;
  a run that confirms everything has not opened the cddl specs or the
  catalogue. Bean keeps the citations in-repo (`cddl/specs/`,
  `conformance/catalogue/`, `lode/decisions/`) — a missing provenance
  claim is laziness, not impossibility. Expect most candidates to die as
  PROTOCOL-MANDATED or CONFORMANCE-PIN — that is the regularizer working.
- **The duality is a fence, not a fight.** YAGNI and overfit bound the
  fit from both ends: no generality without demand, no specificity
  without provenance. An entry that qualifies for both trackers is
  mis-filed; check disjointness at merge and at verification (from the
  run that creates QUALITY.md).
- **False generality is the expensive refutation.** The seductive
  "simpler general version" that accepts invalid states is how overfit
  audits fork a chain; validators must try to break every AFTER sketch
  the way adversarial-audit tries to break code, and MUST-INHERIT
  catalogue rows are the first place to look.
- **Oracle quirks are parity's shadow.** Bit-exact conformance can
  ossify cardano-node's incidental choices into bean's invariants; the
  NDC field has Amaru, Dingo and Yano on it, and every
  OBSERVED-NOT-IMPLIED confirmation belongs in conformance's fork-risk
  triage the same day — a quirk only the pinned Haskell node has is a
  divergence the day another implementation is right and the network
  follows.
- **Distortion findings are decisions, not chores.** The yield sketch
  quantifies the temptation; the lode/decisions/ ADR review owns the
  choice — because the tightness may be exactly what a pinned reference
  demands.
- **Tests are the training set — read them, never edit them.** The
  strongest overfit evidence is a test asserting the very constant whose
  provenance is missing, or pinning a divergence the reference rejects
  (HC2's `Regression_cbor6_2`); that circularity is the finding, and the
  fix is an authorized one — vectors come out of the reference, never
  out of the fitted value.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.

Provenance: ported from redeye's `overfit-audit` skill (Redeye audit
family, nova → suite runs 2026-11-17 → 2026-11-20) for cardano-bean —
training-set/regularizer framing, the YAGNI-duality fence, the
6-category taxonomy, the provenance-or-drop gate, and the
constraint-review-not-unilateral-relaxation rule carry over; the anchors
are bean's (cddl specs, conformance catalogue and ground-truth ladder,
HC-series, lode/decisions/ ADRs, magic-164 Leios devnet, OVERFIT.md table
format). No bean runs yet — the first run's refutation statistics
(expected PROTOCOL-MANDATED/CONFORMANCE-PIN-heavy) fold back into this
section.
