---
name: adversarial-audit
description: Coordinator-driven massively parallel adversarial code audit for cardano-bean — the ZCode-native successor to .grok/workflows/ultra-hardening.rhai. Headless muse-spark scouts (muse-scouts engine — GLM tokens reserved for the senior layers) sweep the main Java sources in balanced batches, GLM-5.3-max validator agents independently confirm or refute each candidate against the code and the upstream Haskell node, and the coordinator double-verifies every anchor before rows land in DEFECTS.md. Use whenever the user asks for an adversarial audit or deep review of the codebase or a module, wants defects found and recorded in DEFECTS.md, mentions tech-debt sweeps or ultra-hardening, or says things like "audit the code", "hunt defects", or "chisel the codebase".
---

# Adversarial Audit (cardano-bean)

Run a three-wave parallel audit: **scouts** (cheap, wide) → **validators** (expensive, deep) → **coordinator double-verification** → DEFECTS.md. Never let a scout finding reach the tracker directly: in the redeye nova run of 2026-11-17, 13 of 165 scout candidates (8%) were refuted by validators — including scary-sounding CRITICALs that were misreadings of correct code. That refutation layer is the point of this skill. It is the ZCode-native successor of bean's Grok workflow `.grok/workflows/ultra-hardening.rhai` (hunt → verify → recheck → report, fail-closed, max 4 findings per shard) — same discipline, agent waves instead of a rhai script.

Provenance: ported from redeye `.skills/adversarial-audit` (proven: nova run 2026-11-17 — 13/165 scout candidates refuted, 8%). First bean run (CB-audit-2026-11-21, cbor module, 13 files / 5,856 lines, 3 scouts → 1 validator): 3 candidates → 2 confirmed (both LOW, latent — CborReader >2GiB UTF-8 slice escaping the CborException contract; CborDiagnostic uint64 rendering) + 1 refuted on pinned-upstream evidence (aux_data_set key narrowing is not reject-valid: cardano-ledger a8202cd7f3 range-checks keys against bodiesLength before acceptance). Run lessons: the validator suggested ZD-series ids that collided with exhausted ids — coordinator id assignment in Step 5 is load-bearing, not ceremony; and the scout's upstream citation stopped one decoder call short of the truth, exactly the "scouts invert spec claims" lesson.

## Ground rules (bean-specific)

- **Read-only audit.** Scouts and validators create, modify and delete nothing, and run no builds or tests — static code reading only. The single write of this skill is the DEFECTS.md landing commit, a docs change under the BUILD policy of AGENTS.md.
- **Never run make targets that need the Nix dev shell** (`nix develop -c ...`): the dev shell currently hangs.
- **Sweep main sources only**: `git ls-files '*/src/main/java/*.java'`, minus the standalone `architecture-tests/` fixture project. Vendored upstream `*.hs` references and the residue dirs (`tx-fuzzer/`, `sentry-*/`, `kalxas-*/`, `node-ops-*/`, `dex-pending/`) are untracked, and `lode/` is documentation — all outside the sweep by construction.
- **Tests and conformance fixtures are read for blast radius, never filed against.** Fix waves never edit tests or conformance fixtures without explicit user authorization; conformance fixtures are data.
- **No fixed audit cadence exists.** Runs happen on demand, or ride a tech-debt sweep: `make tech-debt-check` compares the commit count against `.tech-debt-baseline` (threshold 50; `scripts/tech-debt-check.sh`), and `lode/runbooks/tech-debt-ritual.md` is the runbook. The eleven ultra-hardening passes recorded in DEFECTS.md are the precedent.

Roles (verify these agent definitions still map before launching; adjust if the models change — there are no project-level agents, they live in `~/.zcode/agents/`):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

If an agent stops on a quota error, probe with a single-file re-run before believing it or switching providers — quota stops have been spurious. When a run really exhausts the plan, fall back for that round only (the ZD deep pass ran its round 8 on a different provider), never silently for good.

Inputs (ask only if not inferable):

- **Scope**: whole repo main sources (default) or a module/subtree path (e.g. `network-mux`, or one area of `node-app`).
- **Audit tag and id prefix**: every DEFECTS.md id is a letter prefix + number, one series per pass. ALL single letters are exhausted (open: C, N, P, Q, S, A, E, J, L, T, V, M; historical: D, F, R, U, X, Y, Z, W, B, G, I, K, O). Two-letter series already taken include ZD, PF, DC, FR, AC, HC, RV. Allocate a fresh TWO-letter prefix for each new pass and machine-check uniqueness (Step 5) before landing. Default tag `<PREFIX>-audit-YYYY-MM-DD`.

## Step 0 — Recon

- Per-module and per-area file/line counts to plan batches (paths are `module/src/main/java/com/zw3rk/bean/<area>/...`):
  ```
  git ls-files '*/src/main/java/*.java' | grep -v '^architecture-tests/' \
    | xargs wc -l | awk '$2!="total" {n=split($2,a,"/"); pkg=a[1]"/"a[8]; s[pkg]+=$1; c[pkg]++} END {for (k in s) printf "%6d %3d %s\n", s[k], c[k], k}' | sort -rn
  ```
  `a[1]` is the module, `a[8]` the first package segment under `com/zw3rk/bean`. There are ~1,200 main-source files today; `node-app` (460+ files) and `ledger-conway` (170+) are too big as single batches — split them by area (`a[8]`, or `a[9]` one level deeper, or explicit file lists).
- Engine gate: `command -v muse` (scout wave runs headless); validator agent `senior-reviewer` still maps to GLM-5.3 @ max.
- **Never read DEFECTS.md fully — it is 956KB.** Build the dedupe baseline per scope instead; every scout prompt embeds its digest (Step 1).

## Step 1 — Batching and digests

- Target ~800–2,700 lines per scout batch, keeping each batch inside one module/area (so the per-batch digest stays trivial and domain hints stay coherent). A whole-repo audit lands around 40–60 batches.
- Per-batch known-defects digest (module-level here; append the area segment for finer batches). Rows older than 2026-11-12 cite the pre-rename `io/iog/cardano/bean` package paths for today's `com/zw3rk/bean` files — matching on the module prefix catches both:
  ```
  sed -n '1,/^## Index/p' DEFECTS.md    # preamble + counts
  awk -F'|' '/^\|/ && $6 ~ /ledger-conway\/src\/main\/java/ {print}' DEFECTS.md DEFECTS.done.md GLM-DEFECTS.md
  ```
  DEFECTS.md and DEFECTS.done.md share the format `| Id | Status | Severity | Finding | Location |` (statuses: confirmed | disputed | refuted | not verified); GLM-DEFECTS.md is `| Id | Severity | Already tracked | Finding | Location |`. Location is the 6th `|`-separated field in all three.

## Step 2 — Scout wave (muse headless scouts)

Each scout gets this template (fill SCOUT-ID, DIGEST, SCOPE, HINTS). Every clause earned its place — keep them:

```
READ-ONLY adversarial audit scout. Repo: cardano-bean. You must NOT create/modify/delete any
file and must NOT run builds or tests — static code reading only.

Step 1: Dedupe. The digest below lists every tracked defect row whose Location cites your
scope (DEFECTS.md open rows, DEFECTS.done.md resolved rows, GLM-DEFECTS.md rows). Never
re-report those. Exception: if the current code proves a RESOLVED row's fix is wrong or
incomplete (correct code exists but is unwired or bypassed), report it as a NEW candidate
marked fix-incomplete(DEFECTS.done.md:<line>).
Step 2: Read EVERY file in your scope fully. Hunt concrete defects: logic errors, off-by-one,
signedness/overflow (Java int/long arithmetic on u64 ledger quantities — lovelace, slots,
epoch numbers), mishandled error paths, swallowed exceptions, resource leaks
(Arena/MemorySegment/channel/thread), concurrency hazards (visibility, non-atomic
check-then-act, lock scope) in diffusion and block-import paths, CBOR codec spec violations
(tag numbers, canonical form, endianness of embedded integers, indefinite lengths, duplicate
map keys), era-transition rule misapplication across byron/conway/dijkstra and hard-fork
boundaries, Praos header validation gaps (KES span and certificate, VRF proof, operational
certificate), FFM memory-safety violations (jextract libsodium: unlift before free, arena
lifetime), mux and miniprotocol state machines that convict or deadlock on legal input,
storage/reorg/rollback integrity, unbounded allocation from peer input.
Step 3: For each candidate re-read the cited lines, confirm exact current line numbers and a
reachable failure scenario. Drop anything speculative.

DIGEST:
<the per-batch digest from Step 1>

SCOUT <id>. SCOPE (read all): <glob(s) or explicit files, module/src/main/java/...>.
HINTS: <3-6 domain hints naming the governing upstream source (cardano-ledger,
ouroboros-network, CIP/CDDL) that each claim must be checked against.>

REPORT FORMAT — final message contains ONLY candidates (max 12, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
SEVERITY: CRITICAL|HIGH|MEDIUM|LOW
CLAIM: <one sentence>
EVIDENCE: <2-4 sentences with short exact code quotes + concrete trigger/failure>
If everything in scope is clean output exactly: NO CANDIDATES. No style nits, no doc requests,
no enhancements, no findings that live only in tests or fixtures.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- Merge cross-scout duplicates (adjacent batches that share a boundary file) into one candidate keeping the stronger evidence.
- Drop candidates that restate an existing row in any of the three trackers.
- Group survivors into validator batches of ≤10, batched by module so each validator builds one context.

## Step 4 — Validator wave (senior-reviewer agents)

Launch all validators in one message. Template:

```
You are the final-gate adversarial VALIDATOR for a defect audit of cardano-bean. READ-ONLY:
do not edit files, do not run builds or tests.

Below are N candidate defects reported by a scout. For EACH, independently verify against the
actual current code: (1) open the cited file at the cited lines, confirm line numbers and
quotes; (2) trace the failure scenario — is it reachable from real inputs (peer messages,
genesis/chainspec, disk state, concurrent callers)? Look for guards elsewhere that refute it;
(3) verify every spec claim against the primary upstream source from your own knowledge — the
Haskell node (cardano-ledger, ouroboros-network, ouroboros-consensus) at its pinned semantics
— and do NOT trust the scout's citation; stale or unpinned upstream trees have produced false
confirmations and false refutations here before; (4) for fix-incomplete claims, read the
referenced DEFECTS.done.md row and verify the resolution is genuinely incomplete (correct code
exists but is unwired / divergent code remains reachable); (5) check the digest below — if a
candidate duplicates an existing row, verdict REFUTED-DUP(<tracker>:<row id>). Be adversarial
in BOTH directions: refute weak candidates ruthlessly; do not weaken a real one.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED | REFUTED-DUP(<tracker>:<row id>)
FILE: <final path>:<line>
SEVERITY: <final CRITICAL|HIGH|MEDIUM|LOW>
TRACKER-LINE: | <ID> | confirmed | <severity lowercase> | <one-sentence finding> | `<path>:<LINE>` | (omit for REFUTED*)
REASON: 2-4 sentences quoting decisive code.

DIGEST:
<the same per-batch digest>

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration, anchored to bean's own tracker precedent (restate in the prompt if a validator drifts): CRITICAL is reserved for silent-corruption / accept-invalid soundness holes (tracker precedent: C2 "Byron inputs spend with no witness", C5 "Default ledger gate adopts a branch it would reject"). Deterministic traps and consensus/protocol divergences that reject valid input or wedge one peer rate HIGH (precedent: C16 per-chunk egress deadline, G16 UTxO fold ordering). Latent defects in unwired code (no production callers) cap at MEDIUM, usually LOW, noted "(latent)". Above all, match the tracker's own precedent for the same file or class.

## Step 5 — Coordinator double-verification

1. **Personally read** the decisive region of every CRITICAL and HIGH finding — 30 seconds each with the Read tool; do not trust the validator's quotes either.
2. **Machine-verify every anchor and id.** Write the accepted rows to a scratch file outside the repo (`/tmp/<tag>_block.md`, exact table format), then:
   ```
   awk -F'|' '$3 ~ /confirmed|disputed|not verified/ {
     id=$2; loc=$6; gsub(/[ `]/,"",id); gsub(/[ `]/,"",loc);
     split(loc,p,":"); f=p[1]; ln=p[2]; sub(/[-,].*$/,"",ln);
     print id > "/tmp/<tag>.ids";
     if (system("test -f \"" f "\"") != 0) { print "NO FILE: " loc; next }
     if (ln !~ /^[0-9]+$/)           { print "NO LINE: " loc; next }
     cmd="sed -n " ln "p \"" f "\""; cmd | getline l; close(cmd);
     if (l=="") print "MISSING: " loc; else print id "  " loc "  =>  " l
   }' /tmp/<tag>_block.md
   ```
   The printed source line must contain the code the row describes — fix or drop mismatches. Zero NO FILE / NO LINE / MISSING is the bar. Then id uniqueness: no duplicates inside the block, and no collision with any existing id in the three trackers:
   ```
   awk -F'|' '/^\|/ {id=$2; gsub(/[ `]/,"",id); if (id ~ /^[A-Z][A-Z]?[0-9]+$/) print id}' \
     DEFECTS.md DEFECTS.done.md GLM-DEFECTS.md | sort -u > /tmp/<tag>.existing
   comm -12 <(sort -u /tmp/<tag>.ids) /tmp/<tag>.existing   # must print NOTHING
   ```
3. New rows must cite current-tree `com/zw3rk/bean` paths (the `io/iog/cardano/bean` prefixes in old rows are historical).
4. Re-run dedupe within the block itself (two rows may share a file, never the same line + claim).

## Step 6 — Land in DEFECTS.md

**Re-read DEFECTS.md immediately before appending** — several concurrent writer pipelines land on master and the file may have grown since the digest was built; if it changed, re-run the Step 5 id check against the new content. Append at the end of DEFECTS.md, following the section precedent of the ZD/HC passes:

```
## YYYY-MM-DD <tag> pass (<XX>1–<XX>n)

<Preamble: method — A scouts, B validators, coordinator double-read; counts — confirmed x
(critical a, high b, medium c, low d), refuted y, already-tracked z, fix-incomplete
reopenings w. Refuted candidates are counted here in prose, never landed as rows.>

| Id | Status | Severity | Finding | Location |
|---|---|---|---|---|
| XX1 | confirmed | high | <one-sentence finding> | `module/src/main/java/com/zw3rk/bean/<area>/File.java:LINE` |
```

The table row format is law: `| Id | Status | Severity | Finding | Location |` — lowercase status (confirmed | disputed | refuted | not verified) and severity, Location in backticks as `path:line` (a range `:12-34` is allowed; the machine check anchors on the first number). House verification rule: a row lands as `confirmed` only after hunter (scout) + independent verifier (validator) + second reader (coordinator); every critical and high row gets two readers. Rows whose verification could not complete (validator lost, quota died) STAY labeled `not verified` (precedent: F5, U1). Refuted candidates never land as rows — they are counted in the commit body stats.

Commit from a branch in a dedicated worktree (the pre-commit hook refuses commits on master, and concurrent writers get separate worktrees): message `docs(defects): record <tag> <scope> adversarial audit findings`, body with counts, refutation stats, and any fix-incomplete reopenings. Author AND committer `Moritz Angermann <moritz@zw3rk.com>`, signed (`git commit -S`). Never add Co-authored-by / Signed-off-by / Generated-with / 🤖 trailers — the commit-msg hook and `scripts/check-commit-trailers.sh` refuse them. Fix commits that later resolve audit rows reference the DEFECTS ids they resolve (house convention, as in the RV pass records); live-critical fixes are additionally pinned as SHAs in `scripts/required-fix-commits.txt`, enforced fail-closed at deploy time by `scripts/check-required-fix-ancestry.sh` — the guard born of the 2026-08-30 incident where fixes sat on an unmerged branch while staged bundles claimed a fixed node. DEFECTS.md, DEFECTS.done.md and GLM-DEFECTS.md are git-excluded machine-local files (`.git/info/exclude`): row appends never ride a commit — the landing commit is the pass's record of truth (`--allow-empty` when no tracked artifact changed), its body carrying counts and the run's `Id prefix: XX` mapping, which `audit-suite` parses as its delta anchor.

## Lessons that keep this honest

- **Scouts invert spec claims.** Bean's own record: the HC-pass re-open of AC1 died because the reader had used a stale, unpinned plutus tree (plutus #5912 had changed the cost-model padding months earlier); the RV pass refuted a "reject-valid divergence" claim because the scout had compared against upstream's trusted-replay path (`tickThenReapply`) instead of full validation. Validators MUST pin and check the primary upstream source, not the scout's citation.
- **Tests can lock in the bug.** RV4: the existing test `aDuplicateBodyIsTxNotRequested` asserted the conviction behavior itself and only changed expectation when the fix landed (`aDuplicateBodyIsDeduplicated`). A regression test asserting current behavior is not evidence of correctness. (Audits still never file against tests — see Ground rules.)
- **"Resolved" ≠ fixed.** The 2026-08-30 incident above is the bean proof: correct code merged but unreachable while the divergent path stayed live. Always grep for production callers of corrective code; a DEFECTS.done.md row is re-openable as fix-incomplete(DEFECTS.done.md:<line>).
- **Reachability gates severity, not existence.** A real defect with no production callers is still recorded, at LOW/MEDIUM with "(latent)" noted (precedent: rows the RV pass left recorded as designed/dormant rather than disputed).
- **Cap scout output at ~12 candidates** — beyond that, flash-model scouts pad with style nits and speculation. (The Grok predecessor capped hunters at 4 per shard, the ZD pass at 5, and both still found real bugs at those caps.)
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.
