# Skills

Persistent agent skills for this repository. Every skill is a directory under
[`.skills/`](.skills/) containing a `SKILL.md` with YAML frontmatter; a single
canonical copy is exposed to each agent runtime through symlinks:

| Tool path | Resolves to |
|---|---|
| `.zcode/skills` | `../.skills` (ZCode) |
| `.grok/skills/<name>` | `../../.skills/<name>` (per-skill links, Grok) |

Never duplicate a skill into a tool directory — add or edit it under `.skills/`
and every runtime sees the change.

Tracker law for the audit family: `DEFECTS.md`, `DEFECTS.done.md` and
`GLM-DEFECTS.md` are git-excluded machine-local tables
(`| Id | Status | Severity | Finding | Location |`, move-to-done resolution);
`PERF.md` and `TODO.md` are tracked; the six family trackers
(`QUALITY/STYLE/ARCHITECTURE/FORMAL/FUZZ/OVERFIT.md`) are created by their
first audit run with fixed id prefixes `QT/ST/AR/FM/FZ/OF` and
`(discovered in <tag>)` in the Finding cell marking the pass. Every commit:
author and committer `Moritz Angermann <moritz@zw3rk.com>`, signed, no
attribution trailers (`scripts/check-commit-trailers.sh`).

## Inventory

| Skill | Purpose / when to use |
|---|---|
| [`adversarial-audit`](.skills/adversarial-audit/SKILL.md) | Coordinator-driven massively parallel defect audit: headless muse-spark scouts ([`muse-scouts`](.skills/muse-scouts/SKILL.md) engine — GLM tokens reserved for the senior layers) sweep balanced batches of the Java main sources, `senior-reviewer` (GLM-5.3 @ max) validators independently confirm or refute each candidate, the coordinator double-verifies every anchor, and verified defects land as rows in the git-excluded DEFECTS.md under a fresh two-letter id prefix (house rule: hunter + verifier + second reader; failures stay `not verified`). The ZCode-native successor to `.grok/workflows/ultra-hardening.rhai`. Invoke as `/adversarial-audit [scope]`. |
| [`conformance-audit`](.skills/conformance-audit/SKILL.md) | Adversarial differential conformance audit of bean (candidate) against the pinned cardano-node repo family at *shipped* versions (reference) — wire bytes, digests, accept/reject sets, error taxonomies, never code structure. Parameterized (`reference=<repo>[@rev] candidate=<repo>[@rev]`), cross-check mode, per-pair reports under `conformance/`, differential execution via cbor-dataset / NDC / catch-up-parity; fork-mechanism triage (accept-invalid = CRITICAL). Invoke as `/conformance-audit [subsystem]`. |
| [`quality-audit`](.skills/quality-audit/SKILL.md) | Code-quality leg (defects → adversarial, behaviour → conformance, quality → here): DRY / YAGNI / FUNC / MUTABLE / INVALID-STATE / COMMENT / SHAPE under a sketch-or-drop bar, refuted via false-DRY / hot-path / idiom / harness-required classes; findings land in QUALITY.md (`QT` ids). Invoke as `/quality-audit [scope] [category=<ID>]`. |
| [`perf-audit`](.skills/perf-audit/SKILL.md) | Performance leg: COMPLEXITY / ALLOCATION / REDUNDANT-WORK / CONTENTION / BLOCKING / POLLING / GROWTH under a hotness-or-drop bar (frequency anchors: block import, chain-sync, forge mempool, Praos tick) — shapes only, never invented numbers; static findings continue the `PF` series in DEFECTS.md plus PERF.md Part II; contested claims settled by JMH / forge-bench / bench-compare against the committed baselines. Invoke as `/perf-audit [scope] [category=<ID>]`. |
| [`architecture-audit`](.skills/architecture-audit/SKILL.md) | Component-design leg: separation, pure/impure (replay determinism), encapsulation, coupling, modularity, state ownership — judged against the declared contract (Gradle graph + `check-dependency-direction.sh` R1–R9 + `config/architecture/` baselines + `lode/decisions/` ADRs as baseline-not-target) under harm-or-drop; findings land in ARCHITECTURE.md (`AR` ids); design-level findings become ADR drafts. Invoke as `/architecture-audit [scope] [category=<ID>]`. |
| [`style-audit`](.skills/style-audit/SKILL.md) | Language-craft leg, Java-only: idiom (no Java-as-C), readability, reliability discipline, misuse-prone API surfaces, secure defaults — consequence-or-drop, repo idiom is law (records, sealed + pattern matching, loops-over-streams, IAE/ISE with context), google-java-format owns formatting; findings land in STYLE.md (`ST` ids). Invoke as `/style-audit [scope] [category=<ID>]`. |
| [`formal-audit`](.skills/formal-audit/SKILL.md) | What testing cannot reach: warrant-or-drop survey (STATE-MACHINE / PROTOCOL / CONCURRENCY / INVARIANT / BOUNDARY-PARSER / CLOCK-TIME over bean's real components) landing in FORMAL.md (`FM` ids); Phase B — gated on user confirmation + `make policy-check` for the new `formal/` dir — builds executable Lean 4 models: bounded model checking by computation, mutation self-tests, trace conformance against the code; checking-found divergences land in DEFECTS.md at defect severities. Invoke as `/formal-audit [scope]` or `/formal-audit model=<Component>`. |
| [`fuzz-audit`](.skills/fuzz-audit/SKILL.md) | What randomization can reach — bean has zero fuzzing wired today: oracle-or-drop survey (CODEC / PROOF-VERIFY / CONSENSUS-MSG / SURFACE / STORAGE / SCENARIO) landing in FUZZ.md (`FZ` ids); Phase B — gated — builds Jazzer harnesses (behind strict Gradle dependency verification) and jqwik stateful campaigns over the testkit / local-cluster substrate, seeded from the conformance vectors; crashes → DEFECTS.md rows + mandatory regression tests. Invoke as `/fuzz-audit [scope]` or `/fuzz-audit campaign=<Target>`. |
| [`overfit-audit`](.skills/overfit-audit/SKILL.md) | Specificity without provenance — the dual of quality's YAGNI and bean's existential lens: FITTED-CONSTANT / SPECIAL-CASE / HARD-CODED-INSTANCE / CONSTRAINT-DISTORTION / TEST-LOCKED-RULE / OBSERVED-NOT-IMPLIED (oracle-quirk parity with cardano-node is mainnet fork risk); findings land in OVERFIT.md (`OF` ids); constraint distortions produce ADR-review proposals, never unilateral relaxation. Invoke as `/overfit-audit [scope]` or `/overfit-audit constraints`. |
| [`audit-suite`](.skills/audit-suite/SKILL.md) | Orchestrate the entire audit family in one pass (Phase A only, never Phase B unattended) and regenerate `reports/audit.html` + the GitHub twin via `scripts/report.py` (id-based table parsing, DEFECTS↔DEFECTS.done lifecycle reconstruction, delta mode anchored on the previous `docs(reports): audit suite` commit). Invoke as `/audit-suite [mode=delta|full|report-only] [audits=…]`. |
| [`tracker-remediation`](.skills/tracker-remediation/SKILL.md) | Drain the trackers: a curator clusters open entries into `goals/remediation/*.goal` work orders, `muse-spark-1.3` workers (contributor mode, own worktrees) execute them, a read-only astra reviewer (`codex exec -m gpt-6-astra`) verifies every goal, and the coordinator lands via labeled no-ff merges with mechanical identity/trailer/test-boundary gates. DEFECTS resolution is move-to-done in the git-excluded local files. Invoke as `/tracker-remediation [tracker …] [max-goals=N]`. |
| [`project-hygiene`](.skills/project-hygiene/SKILL.md) | Verify the repo's self-describing conventions — every skill documented here with valid frontmatter and resolving symlinks, tracker table formats and the move-to-done invariant, tech-debt/audit cadence — fixing mechanical drift directly and reporting judgment calls. Run before wrapping up a session or after adding a skill. Invoke as `/project-hygiene`. |
| [`muse-scouts`](.skills/muse-scouts/SKILL.md) | Headless scout engine for the audit family — the cheap, wide, read-only scout waves run as concurrent `muse exec` CLI workers (muse-spark-1.3, tracker-remediation-proven flag set, no worktree) instead of in-session GLM-Flash agents, keeping GLM tokens for the senior layers (validators, coordinator). Wave fan-out with a concurrency cap (`MUSE_PARALLEL`), JSONL log capture, final-message extraction (`report.sh`), clean-tree guard, `SCOUT_ENGINE=glm-flash` escape hatch, and an A/B dispatch record. Audits call it from their scout step; use directly for any bulk read-only fan-out. Invoke as `/muse-scouts` (usually indirectly). |
| [`update-how-bean-works`](.skills/update-how-bean-works/SKILL.md) | Refresh `lode/visuals/how-bean-works.html` so every claim matches the current sources (composition root, import pipeline, eras, forge, storage, network, modules). Run after edits to those subsystems or whenever the schematic looks stale. Invoke as `/update-how-bean-works`. |

## Adding a skill

1. `mkdir .skills/<kebab-case-name>` and write `SKILL.md` with frontmatter:
   `name` — must equal the directory name, lowercase kebab-case, ≤ 64 chars;
   `description` — what it does **and** the user phrasings/contexts that
   should fire it. Err on the pushy side; models under-trigger skills.
2. Body: imperative steps, concrete examples over rules, < 500 lines. Move
   deep reference material into `references/`, helper scripts into `scripts/`.
3. Expose it: `ln -s ../../.skills/<name> .grok/skills/<name>` (`.zcode/skills`
   already covers ZCode as a directory symlink).
4. Test the skill end-to-end on a small scope.
5. Add it to the Inventory above — or run `/project-hygiene`, which drafts
   the missing row.

Provenance: the audit family and tooling are bean ports of redeye's
`.skills/` (2026-11-21), re-anchored to this repo's trackers, constitution,
and module layout; each skill's footer records its redeye provenance.
See also [AGENTS.md](AGENTS.md) and [lode/](lode/).
