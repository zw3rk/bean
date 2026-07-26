# CLAUDE.md — cardano-bean

A high-performance **Cardano node in Java 25 LTS**, with a small memory and
on-disk footprint. We **prefer to sync from genesis** — trustlessly validating
the full multi-era history (the M8 direction); a **Conway Mithril snapshot is a
fast-bootstrap _fallback_, not the default**
([ADR-0018](lode/decisions/0018-genesis-sync-full-historical-validation.md)). Large state
lives **off-heap / on-disk**: the settled block store (`ImmutableDb`) keeps only
an offset index on the heap and reads block bytes from disk; the **live UTxO is
off-heap** in a log-structured merge store — a memtable over bloom-filtered,
mmap'd runs via the Foreign Function & Memory API
([ADR-0022](lode/decisions/0022-layered-utxo-storage-engine.md)) — so the heap
stays bounded as the UTxO grows across eras. It is the only live-UTxO path: the
proven on-heap overlay was retired after a ≥1-epoch byte-exact soak vs a stock
cardano-node oracle (Preview epoch 1337→1338, zero divergence) + a broad
equivalence gate. The many concurrent network mini-protocols run on **virtual
threads**.

> **First thing, every session:** run `make` for the menu. All work goes through
> the nix dev shell: `nix develop -c make <target>`. Never invoke `gradle`,
> `java`, or `javac` directly outside `nix develop`.

## Current sentry/CNT/DEX memory - collector/R2 is production

Before planning any CNT/DEX mempool or pending-order work, read
[lode/runbooks/sentry-mempool-feed.md](lode/runbooks/sentry-mempool-feed.md) and the active package
list in
[lode/reports/2026-07-01-cnt-dex-remaining-work-packages.md](lode/reports/2026-07-01-cnt-dex-remaining-work-packages.md).
The production mempool body path already exists: distributed sentries accept inbound TxSubmission2,
emit `tx_id_seen` / `tx_body_seen`, claim/upload bodies through the Cloudflare coordinator, store them
in R2 under `raw/<network>/<kind>/<idhex>`, and public `/v1/mempool` reads ClickHouse rows with
`have_body`.

Source anchors: `SentryInbound`, `CapturingTxConsumer`, `BodyCaptureCoordinator`,
`HttpCoordinatorClient`, `cloud/coordinator-cf/src/worker.ts`, `BodyKeys`, and
`cloud/sentry-api-cf/src/panels.ts`. A controlled `cardano-node` is only a deterministic single-peer
harness when fleet evidence is missing; it is not a production dependency. For production proof, ask
for or produce `SENTRY_COLLECTOR_R2_EVIDENCE`, not a local node socket.

---

## The 17 Rules → enforceable working agreements

These are mechanical gates, not aspirations. `make verify-rules` runs the lot —
including `shellcheck-check` (every `scripts/*.sh` must be shellcheck-clean).

| # | Rule | Enforced by |
|---|------|-------------|
| 0 | TDD, test-first | §TDD loop; `make test-watch` |
| 1 | Detailed CLAUDE.md | this file |
| 2 | Research/docs in `lode/` | `lode/`; `make docs-check` |
| 3 | Analyze existing nodes | local reference repos (§References); `lode/research/` |
| 4 / 8 | Comprehensive +/- tests before impl | `test`/`propertyTest`/`integrationTest` source sets; `scripts/check-test-pairing.sh` |
| 5 | Talk to network nodes | M1 (handshake + chain-sync + block-fetch) vs Preview |
| 6 | Implement ledger | M2 (Conway phase-1 from snapshot) |
| 7 | 50-commit tech-debt sweep | `scripts/tech-debt-check.sh` + `.tech-debt-baseline` |
| 9 | Regression test per bug | `…/regression/Regression_<issue>_<slug>` |
| 10 | Crypto only from libs; never roll our own | §Crypto policy |
| 11 | Multi-agent research, reviewed | `lode/research/<topic>/REVIEW.md` |
| 12 | Frequent meaningful commits | §Commits |
| 13 | No attribution trailers | `scripts/hooks/commit-msg` |
| 14 | Apache-2.0 | spotless header + `make license-check` |
| 15 | Private remote `angerman/cardano-bean` | `scripts/repo-init.sh` |
| 16 | flake.nix + Makefile | `flake.nix`; `Makefile` is the sole entrypoint |
| 17 | Worktree/branch hygiene (no sprawl) | `make prune-worktrees`; §Worktree & branch hygiene |

---

## TDD loop (rule 0) — non-negotiable

1. **Red** — write a failing test that demands the behaviour.
2. **Green** — minimal code to pass.
3. **Refactor** — clean up under green.

No production line is written before a failing test exists that requires it.
Rhythm: `make test-watch MODULE=<m>`.

## Test-before-implementation gate (rules 4, 8)

Before any new component, write **both**:
- **Positive** tests — happy path, spec/CDDL-conformant vectors.
- **Negative** tests — malformed CBOR, truncated frames, wrong handshake
  version, out-of-range slots, adversarial input.

Only then implement. Tests live in dedicated source sets:
`src/test` (JUnit 5 unit), `src/propertyTest` (jqwik), `src/integrationTest`
(live Preview). `make lint` runs `check-test-pairing.sh` to surface gaps.

## Regression policy (rule 9)

Every bug ⇒ a failing test in `…/test/.../regression/Regression_<issue>_<slug>.java`
**before** the fix, with the issue linked. The failing-test commit precedes the
fix commit (visible in `git log`).

## Synthesize soaks — don't default to wall-clock

When a gate is framed as a multi-day or operational **live run** ("follow ≥N epoch
boundaries in enforce mode, 0 false-rejects"), **synthesize its acceptance predicate
offline first**. Settled history is canonical, so replaying it through the
**production** code path reproduces the gate at disk speed over far more boundaries —
and yields a reusable, CI-able artifact instead of a one-off operational result.
**Inject the adversarial conditions the live path would produce** (for header enforce:
duplicate / out-of-order re-delivery — the G1 nonce double-fold class — and rollbacks),
assert the same predicate, and reserve a live run only for the genuinely
non-synthesizable residue (real-time network plumbing). Example:
`SyntheticEnforceSoakIT` (the production `HeaderMonitor` in enforce mode over the
settled ImmutableDB + injected duplicates) covers HE-A4's accept-side gate offline;
the enforce-flip runbook makes the synthetic soak the first-class gate
([lode/runbooks/enforcement-flips.md](lode/runbooks/enforcement-flips.md) §0.1).

## Synthetic ground truth — don't default to an external oracle

The same instinct applies to **correctness tests**, not just soaks: before standing up an
external oracle (a stock **cardano-node**, a Koios query, a live cross-check) to validate
a computation, ask whether a **synthetic scenario where we already know the answer** is
good enough. Construct controlled inputs whose expected output is **hand-computable** (or
trivially derivable), drive them through the **production** code path, and assert equality.
It is deterministic, CI-able, has no network/infra dependency, isolates the unit under test,
and lets you **inject the exact edge cases** a real-chain divergence would come from — so a
bug surfaces as a local assertion failure, not a 0.01% delta against an oracle you then have
to bisect. Reserve the external oracle for the genuinely non-synthesizable residue (real
byte formats, real consensus history, a whole-system equivalence gate). Example:
`SyntheticSigmaExactnessTest` (ledger-conway) defines each credential's UTxO stake, reward
and delegation, so the per-pool σ is known by construction, drives bean's real σ pipeline
(`applyTransaction`/`applyStakeCerts`/`seedRewards`/`tickEpoch` → `poolDistributionForEpoch`),
and pinned a live σ residual to the reward half **without** a cardano-node — where the live
Koios/oracle comparison only gave an ambiguous aggregate delta. Prefer this; cite the oracle
only when the synthetic ground truth genuinely cannot capture the behaviour.

## "No upstream source" is usually a search-depth artifact — exhaust history first

When you conclude a value can't be sourced authoritatively — and you're tempted to keep
hand-rolled or third-party data (a koios dump, a captured fixture) — that conclusion is
almost always **premature**. Before settling, exhaust three avenues: (1) **git HISTORY**
of the source repos — the deployed value lived in the config/data files at a *past*
commit/tag even after master moved on (plutus re-measures coefficients in-repo; the
testnets keep the *deployed* ones); (2) **alternative authoritative repos**, not just the
obvious one — cardano-playground config + its `docs/resources/` **update-proposal**
fixtures, cardano-ledger/plutus **per-variant** cost-model data, cardano-node's in-repo
**db-sync dumps** (`bench/cardano-profile/data/db-sync/`); (3) the **primary-vs-downstream
chain** — "X-only" often means "I didn't check what X is derived from" (koios re-serves
db-sync, which serves the node; "koios-only" meant db-sync/the node went unchecked).
Example: the 7 "irreducible koios" pre-vanRossem V1/V2 cost-model vectors a first pass
(#128) declared unavailable were **all** byte-exact in cardano-playground's SECP
update-proposals + plutus `builtinCostModelB` history + cardano-node's db-sync dump (#129) —
the residue went **7→0**. The "no current upstream source" claim was a search-depth artifact
(only plutus *master* was checked, with a wrong-param-order flatten). Prefer authoritative
IOG sources over koios; do not declare data unavailable until history + alternative repos +
the provenance chain are exhausted. See `lode/research/plutus/historical-costmodel-sources.md`.

## Crypto policy (rule 10) — LOCKED

We **never** implement a cryptographic primitive. Allowed sources only:

| Primitive | Source |
|---|---|
| Blake2b-256 / Blake2b-224 | BouncyCastle `Blake2bDigest` |
| Ed25519 sign/verify | BouncyCastle `Ed25519Signer`; live verify via libsodium (cofactorless, node-correct — CRY-1) |
| Ed25519 **batch** verify (settled-history replay only) | **ed25519-dalek `verify_batch` via FFM** (`Ed25519BatchNative`, in-repo crate `crypto-ffi-sodium/native/ed25519-batch`, built by `make ed25519-batch-lib`). Cofactored batch ≡ strict on torsion-free *settled* history (the ImmutableDB), so it re-validates from-genesis ~2–3× faster with the identical accept set (`witness=0` preserved). **Never** on the live volatile window (< k from tip) — that stays on libsodium per-verify; injected per-replay-instance, never a global backend. See lode/research/performance/ed25519-batch.md. |
| secp256k1 ECDSA (Plutus `verifyEcdsaSecp256k1Signature`) | BouncyCastle EC composition; enforces canonical **low-S** (s ≤ N/2), matching libsecp256k1 / Cardano. Conformance-green. |
| **VRF** ECVRF-ED25519-SHA512-Elligator2 | **libsodium-vrf via FFM** — `crypto_vrf_ietfdraft03_*` (proof **80B**, output 64B). What StandardCrypto's `PraosVRF` uses on the wire (cardano-base `Cardano.Crypto.VRF.Praos`; verified vs a live Conway node). The 128B `*_batchcompat` (draft-13) variant is a separate type, *not* on the wire. Query the size, never hard-code. Unavoidable native dep. |
| **KES** `Sum6KES Ed25519 Blake2b_256` | **our composition** over BouncyCastle Ed25519 (documented MMM scheme — *not* a primitive; sig 448B) |
| secp256k1 Schnorr (BIP340) | BouncyCastle EC composition (SchnorrBip340); native libsecp256k1 binding (`SchnorrBip340Native`) available in `crypto-ffi-sodium` for future migration when pre-hashing is integrated. BC-Schnorr is a composition over a vetted library, same pattern as KES-over-BC. |
| **BLS12-381** G1/G2 + pairing + hash-to-curve (Plutus `bls12_381_*`) | **blst via FFM** — supranational/blst (`pkgs.blst`, ships `libblst.dylib`/`.so`), the same library cardano-base (`Cardano.Crypto.EllipticCurve.BLS12_381`) and the PluC reference use, so byte-identical by construction. `Bls12381` in `crypto-ffi-sodium` (`libblst.dylib` resolved via `System.mapLibraryName` + the `CARDANO_BEAN_LIBBLST` loader path; overridable with `-Dcardano.bean.libblst.path`). `uncompress` does the explicit subgroup check (`blst_p1_in_g1`/`p2_in_g2`) blst's encoding check omits; G1 element literals are validated at parse time. Replaced an earlier hand-rolled pure-Java tower-field implementation — a rule-10 violation that could not match IETF hash-to-curve or the optimal-ate pairing. Unavoidable native dep. |

We **do** build our own: CBOR codec, networking/mux, storage. Runtime deps are
crypto (BouncyCastle in `crypto`) **plus** the Mithril snapshot codec in `node-app`
(`commons-compress` + `zstd-jni` for the `.tar.zst` download — non-crypto, sanctioned
by [ADR-0014](lode/decisions/0014-in-node-mithril-download.md); the download is
re-verified fail-closed so the codec is untrusted plumbing); the `benchmark` module
additionally uses JMH. JUnit 5 + jqwik are **test-only**. Any PR touching crypto must
cite the spec + reference impl in `lode/research/crypto/`.

## Commits (rules 12, 13)

- **Commit proactively, *along the way* — do not wait to be asked.** When a unit of
  work is complete and verified (a doc, a fix, a green refactor), commit it before
  moving on. Local commits on a feature worktree are pre-authorized; leaving
  finished work uncommitted is the anti-pattern. Only **pushing** and **merging to
  `master`** stay gated on an explicit request.
- Frequent, single-purpose, meaningful — **and concise**. Multiple small commits
  beat one sprawling one; split by concern (e.g. feature docs vs a workflow/policy
  change go in separate commits).
- Subject: imperative, ≤72 chars, scoped — e.g. `cbor: decode indefinite arrays`.
- Body: the *why* + spec reference. Keep it tight; no filler.
- **Banned:** `Co-authored-by`, `Signed-off-by`, "Generated by/with", any AI/tool
  trailer (enforced by the `commit-msg` hook). Never `--force` push.

## Formatting landmine — NEVER run `make format` from a feature worktree

`make format` runs `google-java-format --replace` over **every tracked `*.java`**
(`git ls-files "*.java"` — repo-wide *by design*), and the formatter version in the
nix shell has **drifted** from the repo's last baseline, so it rewrites **~730 files**
you never touched. This has bitten us: an agent on a stale-base worktree ran `make
format`, swept ~740 reformatted files into one "feature" commit, and made the branch
unrebaseable (700+ bogus conflicts). Rules:

- **Format ONLY the files you edited** — `google-java-format --replace <your files>`,
  never `make format`. After building, `git status` must show **no** reformatted file
  you didn't edit; if it does, **revert those** before staging (`git checkout -- <f>`).
- Any lone commit touching hundreds of files among small ones is swept format
  pollution — do not integrate it; rebuild the genuine change on fresh master (copy
  new files + 3-way-apply the real edits), never hand-resolve the pollution.
- **The one-time repo-wide re-baseline is DEFERRED until every open worktree is
  merged.** Running `make format` on `master` now would blow up every in-flight
  rebase. Once the tree is quiescent (no active feature worktrees), do a single
  `make format` commit on `master` so future `make format` is a no-op — and record
  the exact `google-java-format` version used, so the drift doesn't silently return.

## Handoff documents

Create or update a handoff document whenever a workstream is high-context, spans sessions, lands with
known blockers, depends on operator evidence, or leaves a clear next phase for another agent. Put
handoffs under `lode/handoff/YYYY-MM-DD-<topic>.md`; link to the handoff from the final report,
active plan, or runbook that future agents are likely to open first.

A handoff is a navigation and pickup note, not a new capability claim. Keep it short and artifact-led:

- Front matter: `type: Report`, a concrete `title`, and the exact `date`.
- Landing state: branch, run id, commit hash, merge/push status, and master/branch parity if relevant.
- Read-first links: the reports, runbooks, artifacts, dashboards, and reconciliations that rehydrate
  the context.
- Accepted state: only artifact-backed facts that are safe to rely on.
- Blockers and pickup points: exact missing evidence, failing predicates, commands to resume, and what
  not to claim.
- Verification already run: commands and outcomes, including partial or substituted gates.
- Next safe move: the smallest non-speculative continuation step.

Use concrete dates, commit hashes, artifact paths, tx ids, and command lines. Mark WARN/best-effort,
blocked, inferred, diagnostic, and historical states explicitly so a later agent cannot accidentally
promote them into accepted public evidence. After adding or moving a handoff, stage the new file and
run `bash scripts/lode-index.sh`, then verify with `bash scripts/lode-index.sh --check`.

## Integrating to master (worktree checkpoints)

**All work happens in a feature worktree — never directly on `master`.** The `master`
worktree (`/Users/angerman/Projects/iohk/cardano-bean`) is an *integration target only*:
it holds the fast-forwarded master, not work-in-progress. Editing or committing there is
a mistake — a `pre-commit` hook **rejects commits on `master`** (escape hatch
`BEAN_ALLOW_MASTER_COMMIT=1` for a deliberate exception only). Start any task with its own
worktree + branch: `git worktree add ../bean-<topic> -b <topic> master`.

Keep `master` continuously current: at every milestone/checkpoint, integrate a
feature worktree into `master` by **rebase + fast-forward** — never a merge commit,
so master's history stays linear.

`master` is checked out in its own worktree (`/Users/angerman/Projects/iohk/cardano-bean`);
the feature trees (`-plutus`, `-m5`, `-work`, …) are *linked* worktrees, so you
**cannot** `git checkout master` from one of them. Procedure:

1. Commit your work; the worktree must be clean.
2. Back up the tip: `git branch backup/<slug>` (a recovery point if the rebase goes wrong).
3. `git rebase master`. On conflicts that are not trivially mechanical, **stop and ask** —
   never guess a resolution.
4. **Re-verify after the rebase** — it replays onto master's newer code, so a clean
   *textual* rebase can still break *semantically*: `nix develop -c gradle <touched>:check`.
5. Fast-forward master *in its own worktree*:
   `git -C /Users/angerman/Projects/iohk/cardano-bean merge --ff-only <branch>`. That worktree need
   **not** be fully clean — a teammate may be editing in it. `--ff-only` rewrites only the files your
   commits change, so unrelated uncommitted work there is left untouched; it blocks only on a real
   overlap with the files you're integrating (`make sync-master` fails fast on that).
6. Do **not** push unless asked (origin is outward-facing); never `--force`.

## The 50-commit tech-debt ritual (rule 7)

When `make tech-debt-check` reports DUE: branch `tech-debt/<n>`, run the
checklist in `lode/runbooks/tech-debt-ritual.md` (dead code, TODO triage, dep
audit, coverage gaps, file-size >1000 lines, ADR review), then record the new
commit count in `.tech-debt-baseline`.

## Worktree & branch hygiene (rule 17) — delete-on-integrate

We hit 238 branches / 65 worktrees because finished branches were never deleted.
Prevented by ONE discipline + a periodic sweep:

1. **Delete-on-integrate (the primary lever).** The moment a branch's work lands —
   ff-merged to `master` or absorbed into `leios-m8` — delete the branch AND remove
   its worktree in the *same step*. A finished feature branch left alive is the
   anti-pattern, like leaving finished work uncommitted (§Commits). **Backup/safety
   branches (`backup/*`, `*-prerebase*`, `*-backup`) are TRANSIENT:** delete each as
   soon as the rebase/ff it guards is confirmed green — never let them accumulate.
2. **A branch is "done/orphaned" ⇒ delete, iff any holds:** 0 commits ahead of
   `master`; OR its TIP commit's **subject** appears in `git log master` /
   `git log leios-m8` (rebase/cherry-pick re-hashes commits, so match by SUBJECT,
   never hash — raw ahead-counts and `git cherry` OVER-report uniqueness after a
   rebase); OR it is a `backup/*` / `*-prerebase*` snapshot whose content is absorbed.
   A branch whose tip is in NEITHER line has genuine unmerged work — **investigate
   before deleting** (integrate what's unique, as we did salvaging the enacted-deposit
   return off `work/gov-deposit-enacted-timing`; or confirm it's dead) — never
   blind-delete unique work.
3. **Sweep + safety — `make prune-worktrees`.** Classifies every branch by the test
   above (dry-run by default; `PRUNE_ARGS=--apply` to prune); run it alongside the
   tech-debt sweep (rule 7). It SHA-backs every branch before deleting (recover via
   `git branch <name> <sha>` within the gc window), uses `git branch -d` where merged /
   `-D` only when tip-in-`master`/`leios-m8`, and `git worktree remove --force` + an
   `rm -rf` fallback (a build artifact often trips a transient "permission denied", but
   git de-registers anyway). **It NEVER touches** the primary (`master`) worktree, the
   active `leios-m8` line, a worktree running a live node/soak/deploy, the detached
   build trees, or a scratch/temp (concurrent-session) worktree — so review the dry-run
   before `--apply`.

## Living documentation (rule 2) & multi-agent research (rule 11)

All research/spec digests/decisions live in `lode/`. Non-trivial research (a
mini-protocol, an era's rules) gets ≥2 independent passes reconciled in
`lode/research/<topic>/REVIEW.md` before coding. Code comments link to `lode/`;
`lode/` links to source + upstream spec.

## Future Work

- **bean-index guarded Datalog interface**: see
  [lode/plan/bean-index-datalog-interface-prd.md](lode/plan/bean-index-datalog-interface-prd.md).
  This is a constrained, typed, costed rule/query layer for power users, saved
  recipes, alerts, protocol teams, and adapter discovery; it is not a general
  Prolog/K/q-style public end-user language.
- **`kalxr` R interface**: see
  [lode/plan/bean-index-r-interface-prd.md](lode/plan/bean-index-r-interface-prd.md).
  This is a read-only R analytics client for the indexer/sentry surfaces:
  REST-first, with optional ClickHouse/DBI and Arrow/Parquet/bulk data support.
- **Kalxas Telegram intelligence bot**: see
  [lode/plan/kalxas-telegram-intelligence-bot-prd.md](lode/plan/kalxas-telegram-intelligence-bot-prd.md).
  This is the Telegram-native distribution, Stars payment, alerting, report
  delivery, and entitlement gate for the read-only chain intelligence platform.
- **Kalxas tokenized access passes**: see
  [lode/plan/kalxas-tokenized-access-passes-prd.md](lode/plan/kalxas-tokenized-access-passes-prd.md).
  This is an optional Cardano-native credential layer for bounded API credits,
  reports, monitoring, beta access, and sponsored builder access; all benefits
  stay server-side, credit-limited, expiring, and non-speculative.

---

## Idiomatic modern Java — functional style, study, don't transliterate

cardano-bean is a *ground-up, idiomatic Java 25* node — **not** a line-by-line
port of any reference implementation. We mirror the reference nodes' **byte
formats and protocol semantics** exactly (rule 3), but their **code structure is
not our template**: never transliterate Haskell/Rust/Go file-for-file or
function-for-function, and don't drag another language's idioms (typeclass
dictionaries, monad stacks, Result-return error plumbing, manual tagged unions)
into Java. Reach for what the platform gives us — records & sealed interfaces for
sum/product types, exhaustive `switch` **pattern matching**, **virtual threads**
for the mini-protocols, the **Foreign Function & Memory** API for native/off-heap,
and small immutable value types. Prefer clear, performant, JVM-idiomatic Java over
a faithful imitation of another language's shape. Studying the references closely
is encouraged (rule 3); copying their *structure* is not. If a change starts to
look like a 1:1 translation, stop and redesign it the Java way.

### Functional style with immutable data — the default

Prefer **immutable data** everywhere it is practical. This means:

- **Records** are the default data carrier — compact constructors validate, and
  `withX`/`copy`-style methods produce new instances rather than mutating fields.
- **Sealed interfaces** model sum types (tagged unions). Use exhaustive
  pattern-matching `switch` over sealed hierarchies — never `instanceof` chains.
- **`byte[]` fields in records must be defensively copied** in the compact
  constructor (`this.field = field.clone()`). Callers of record accessors must
  be warned (via Javadoc) that the returned array is a reference, not a copy.
- **Avoid mutable static state.** There is no legitimate reason for a `static`
  mutable field in this codebase — use `static final` constants or instance state.
- **Avoid `null`.** Return `Optional<T>` for values that may be absent. Accept
  `null` only at external boundaries (CBOR decoding, I/O) and convert to
  `Optional` immediately.
- **Thread safety through immutability.** Prefer immutable data shared freely
  across virtual threads over `synchronized` blocks or concurrent collections.
  When mutable state is unavoidable (KES key evolution, mempool), confine it
  behind a well-documented synchronization contract.
- **Side-effect-free methods where possible.** A method that computes and returns
  a value is preferred over one that mutates a parameter or internal field. The
  `LedgerValidator` pattern (accept UTxO map, return new UTxO map) is the
  aspiration; the current mutable-shared-state compromise is documented where
  used.

When mutable state is genuinely required (mempool, KES key evolution, chain-db
volatile fragment), document the reason clearly and keep the mutable surface as
small as possible.

## References (rule 3) — available locally

Read these directly and cite paths in commits/docs — **to study, never to
transliterate** (see above).

- `/Users/angerman/Projects/iohk/cardano-node` — canonical node (Haskell).
- `/Users/angerman/Projects/iohk/cardano-base` — crypto reference (VRF/KES/DSIGN).
- `/Users/angerman/Projects/iohk/cardano-ledger` — eras + **CDDL** (`eras/conway/.../cddl-files/`).
- `/Users/angerman/Projects/iohk/ouroboros-consensus` — consensus, storage, Praos.
- `/Users/angerman/Projects/iohk/iohk-nix` — the `crypto` overlay (`libsodium-vrf`).
- `/Users/angerman/Projects/iohk/foliage` — cabal cache incl. `network-mux` source.

Not local (use web): `ouroboros-network`, Amaru (Rust), Dingo/gouroboros (Go),
Mithril, and the **Cardano Blueprint** — `cardano-scaling/cardano-blueprint`
(Apache-2.0), the vendor-neutral implementation-independent spec. Our cross-check
oracle (descriptive overall; its network CDDL + handshake vectors are
oracle-grade). Digest: `lode/research/specs/cardano-blueprint.md`.

**Test fixtures (rules 4, 8):** *port* upstream golden/conformance vectors (the
node repos are all Apache-2.0) rather than reinventing; later assemble an
adversarial Plutus corpus for watertight phase-2 validation. Catalog, licenses,
and provenance: `lode/research/test-fixtures/`.

## Key technical facts (verified from the Haskell sources)

Mirror these byte-for-byte; confirm against the cited files when implementing.

- **StandardCrypto** (`cardano-ledger/.../Cardano/Ledger/Crypto.hs`):
  `DSIGN=Ed25519`, `KES=Sum6KES Ed25519 Blake2b_256`, `VRF=PraosVRF (ietf draft-03, 80B proof)`,
  `HASH=Blake2b_256`, `ADDRHASH=Blake2b_224`.
- **Mux SDU header** (8 bytes, big-endian): `u32 transmission_time(µs)` ‖
  `u16 (M-bit<<15 | mini_protocol_id)` ‖ `u16 length`. M=1 ⇒ responder.
  N2N IDs: Handshake=0, ChainSync=2, BlockFetch=3, TxSubmission2=4, KeepAlive=8.
- **Handshake (N2N):** `propose=[0,{vn=>data}]`, `accept=[1,vn,data]`,
  `refuse=[2,reason]`; `data=[networkMagic, diffusionMode]`. Live version
  numbers ~13/14 (HardForkCombinator) — confirm on the wire. Magic: Preview=2,
  Preprod=1, Mainnet=764824073.
- **ChainSync** msgs 0–7; `wrappedHeader = #6.24(bstr .cbor header)`;
  `point = [] / [slot, hash]`; `tip = [point, blockNo]`.
- **BlockFetch** msgs 0–5; `block = [4, #6.24(bstr .cbor block)]`.
- **Era wrappers:** block union arm `[7, conway]`; header `ns8` arm index 6
  (`ns8`/`telescope8` = 8 eras incl. Dijkstra; the Blueprint's `ns7` lags by one
  trailing era but agrees on Conway at index 6). Decode the tag, assert Conway,
  fail loudly otherwise.
- **Conway header:** `[header_body, kes_signature(448B)]`; `header_body` is a
  10-field array. **KES signs `serialize'(pvMajor, header_body)`** — the CBOR
  bytes of the header_body array (`Praos/Header.hs`).
- **VRF** (Conway/Praos uses ONE VRF; `Praos/VRF.hs`): `input =
  Blake2b256(word64BE(slot) ‖ epochNonce)` (epochNonce bytes omitted, not
  zero-filled, when neutral); `leaderValue = bytesToNatural(Blake2b256("L" ‖
  vrfOutput))`; **nonce contrib = `Blake2b256(Blake2b256("N" ‖ vrfOutput))`**
  (a *double* hash). The VRF is **ietf draft-03**: **output 64B, proof 80B**
  (the leader/nonce values hash the output, never the proof). Confirmed against a
  live Conway node (the 128B draft-13 batch-compat variant is *not* on the wire).
  Nonce ops (cardano-base `BaseTypes`): `a ⭒ b = Blake2b256(a ‖ b)`,
  neutral is identity; epoch nonce at the boundary = `candidate ⭒
  lastEpochBlockNonce` (no extra-entropy term in consensus-Praos). The Praos
  chain nonces live in the snapshot's **headerState** (HardFork telescope →
  `PraosState`), not the ledgerState. See lode/research/crypto/praos-nonce.md.
- **CBOR-in-CBOR (tag 24): preserve the original bytes for hashing** — block /
  header hashes are over the original wrapped bytes, never a re-encoding.

## Module architecture (Gradle, Kotlin DSL)

Dependencies flow downward only; keep files <~1000 lines. The authoritative
current project, module, and application inventory is generated from the same
Gradle graph checked by the dependency-direction gate; see the
[authoritative project inventory](lode/reports/2026-07-26-authoritative-project-inventory.md).
Never hand-maintain a second module list: run
`scripts/generate-project-inventory.sh --check` to verify it.
(See `lode/research/` for responsibilities. `bean-index` is the optional history/
analytics indexer — [ADR-0011](lode/decisions/0011-bean-index-component.md).)

> **The two module-boundary refactors are DONE** ([ADR-0008](lode/decisions/0008-confine-native-access.md),
> [ADR-0009](lode/decisions/0009-extract-consensus-module.md); execution record in
> [lode/plan/module-boundaries-refactor.md](lode/plan/module-boundaries-refactor.md)):
> - **Native access is confined** to `crypto-ffi-sodium` (the sole native-downcall
>   leaf — `SodiumVrf`, `Bls12381`, `SchnorrBip340Native`), with `--enable-native-access`
>   granted per-module (`crypto-ffi-sodium`, `storage`, `node-app`, `plutus-uplc`,
>   `bean-wallet`, `benchmark`) rather than blanket in buildSrc. `crypto` is pure-JVM.
> - **`consensus` is its own module** (`HeaderValidator`, `LeaderElection`, `BlockForge`,
>   `FixedPoint`, `NonIntegral`, `ForgeLoop`, `SlotClock`), depending downward on
>   `ledger-conway` — which no longer depends on `crypto-ffi-sodium` (the confinement payoff).
>
> Mechanically gated by `make verify-rules`: `native-access-check`
> (`scripts/check-native-access.sh`, ADR-0008) + `dep-direction-check`
> (`scripts/check-dependency-direction.sh`, ADR-0009) fail the build on native-access
> creep or an upward / ledger→native dependency edge.

## Deployment tags — ALWAYS tag what you ship

**Every production deploy gets an annotated git tag**, so "what commit is running where" is never a
guess. No untagged deploys — this is a hard discipline, like frequent commits (rule 12).

- **Scheme:** `deploy/<surface>/<UTC>` — an **annotated** tag on the **exact deployed commit**.
  - `<surface>` ∈ `sentry-api-cf` · `coordinator-cf` · `sentry-fly` · `relay-fly` · `bean-index` ·
    `darwin2-<net>` (one per deployable).
  - `<UTC>` = `date -u +%Y%m%dT%H%M%SZ` (colon-free — a valid ref; matches the `darwin2-ops-<UTC>` style).
  - The **tag message records the platform artifact** — the wrangler **Version ID** (CF Workers), the
    **fly image** `registry.fly.io/<app>:deployment-…` (fly), or the **bundle sha** (JVM/darwin-2) — plus
    a one-line scope. That is the provenance link from the immutable platform artifact back to git.
- **When:** create the tag right after the deploy is verified live (same step as the smoke check).
- **Push:** tags are local until `git push --tags`; push them with the commit (an unpushed deploy is fine
  locally, but the tag must travel with the code that shipped).
- Example: `git tag -a deploy/sentry-fly/20260705T085838Z <sha> -m "sentry-fly → fly · image
  registry.fly.io/bean-sentry-preview:deployment-… · 12/12 machines · FAD-13 capture fix"`.

## Deployment topology & fly port map (relay + sentry) — memorize this

> **The relay-swarm is NOT a one-way outbound megaphone — it is the producer's _bidirectional_ window
> into the wider network.** Blocks + mempool flow **both ways**: (out) the producer's forged blocks →
> ingress → swarm → public peers; (in) the network's blocks + mempool → swarm → **available for the
> producer to _pull_** whenever the swarm sees something more current than the producer holds. The
> relay-swarm is basically an extension of the producer into the network. **The producer talks to ONE
> opaque relay endpoint (the fly anycast) and MUST NEVER learn the fleet exists** — no per-machine
> addressing, no fly/WireGuard coupling; reaching all machines + staying current is the **swarm's** job.
> The anycast single-feed (one machine fed directly) is **by design**. Trust: the relay is crypto-free
> (validates nothing), so the **producer** validates whatever it pulls — the swarm must never serve an
> unvalidated network chain as canonical (#52). See `cloud/relay-fly/README.md` + the backhaul-stall RCA
> in `lode/` (fixes R = relay self-recovery, S = swarm re-anchor-to-leading-tip).

Two fly.io apps carry bean to the public network: the **`bean-relays`** fan-out relay
(`cloud/relay-fly`, crypto-free `--relay-mode`, one JVM serving N networks) and the **`bean-sentry`**
edge capture agent (`cloud/sentry-fly`). **The network→port mapping is identical across both apps** —
this is the canonical reference:

| network | magic | sentry inbound | relay fan-out (peers fetch) | relay upstream-listen (producer dials in) |
|---|---|---|---|---|
| mainnet | 764824073 | **3000** | — (no mainnet relay yet) | — |
| preview | 2 | **3001** | 3001 | 4001 |
| preprod | 1 | **3002** | 3002 | 4002 |
| leios | 164 | **3003** | 3003 | 4003 |

- **#101 — one relay JVM, one process group:** `bean-relays` now serves preview+preprod+**leios** in the
  ONE `relays` process group's JVM (6 machines, 1/region). The old separate `leios` process group +
  `entrypoint-leios-relay.sh` (a 2nd machine/region, 12 total) are retired. **Ports are unchanged** (leios
  fan-out 3003, dial-in 4003), so the darwin-2 producers + external peers need no change. Per-net fault
  isolation (A1–A6) keeps one net's failure from taking the others down; `[env] JVM_XMX=48m` is the
  effective heap. See [lode/plan/relay-unified-single-jvm.md](lode/plan/relay-unified-single-jvm.md).
- **Scheme:** fan-out / sentry-inbound = **300x**, relay upstream-listen = **400x**, last digit matched
  (preview 1, preprod 2, leios 3). **mainnet is pinned to 3000** because the sentry IPs join the ZW3RK
  pool's registered relay `relays.zw3rkpool.com:3000` (avoids a mainnet re-registration / ADA spend).
- **`3003` is NOT a conflict** with `scripts/oracle.sh` (a *local* stock-node oracle also uses 3003) —
  that runs on a different machine and fly `internal_port`s are per-microVM.
- **256 MB is the tier** for both apps (bodies off-heap via `body-store=disk`); bump to 512 MB only on a
  *proven* OOM, never by default.
- **leios-m8 is now fully merged into master** (2026-07-03: `master` is 10+ commits ahead of `leios-m8`,
  0 behind; the running leios bundle `47979af07` is a direct **ancestor** of master). So master now carries
  the leios producer + the current Dijkstra byte codecs — the old "master can't decode Dijkstra / build from
  `leios-m8` only" **branch** caveat is **outdated** (that code is in master). **But leios stays BEST-EFFORT:**
  the Dijkstra **CDDL is NOT yet fully frozen** — bean participates best-effort in the live **Musashi testnet**
  ([musashi.network](https://www.musashi.network/), magic-164), whose byte formats can still shift, so the
  codecs chase a moving spec, not a completed freeze. A leios producer/relay/sentry can build from master
  (`d38a8ed33`); `leios-m8` is retained as the historical line. **All three darwin-2 producers were unified
  onto master 2026-07-04**; leios then **flipped to `--protocol-major 12`** (`eb2fbe0bd`; live bundle
  `cardano-bean-00e17ec4b`) so it **forges era-correct pv-12 Dijkstra RBs** — the correct era for Musashi
  (KleioScan confirms the net is Dijkstra / pv-12; a Conway/pv-11 forge is orphaned by construction).
  leios validated live on Musashi (resumes its db, follows the wire, decodes Dijkstra with 0 CborException,
  σ/schedule build); the prior leios bundle `47979af07` is kept on the box for instant rollback. leios reuses
  the shared cold+VRF keys but needs its **own** hot keys (relay-auth cert + KES/opcert, own counter).
- **Musashi is a REAL multi-SPO Leios testnet** — other SPOs register pools on-chain and forge blocks; it is
  **not** a single-node net. bean's block-adoption path is therefore a **bean code** path, not a "topology
  frontier that needs a 2nd node to exist": (1) pv-12 era-correct forge (landed, above), (2) the **#124
  single-peer follow watchdog** (landed — force-reconnect a keepalive-masked stall), and (3) moving from the
  fragile single `--target` follow of one relay to **multi-peer follow of the real Musashi SPOs**
  (`--ledger-peers`/`--peers`, **#110** — discover magic-164 SPO relays on-chain), so bean forges on and
  extends the network's current tip. EB production (`--leios-produce`, **#115**) is the later end-state. Full
  roadmap: [lode/plan/leios-full-node-roadmap.md](lode/plan/leios-full-node-roadmap.md).
- Full plan + adoption blocker stack: [lode/plan/relay-sentry-leios-extension.md](lode/plan/relay-sentry-leios-extension.md).

## darwin-2 producer ops — git-tracked, deploy-from-git, tag-per-deploy

darwin-2 runs the **three block producers** (preview :3001, preprod :3002, leios :3003) as separate
JVMs. Their launch + supervision scripts are the **single git-tracked source of truth** in
[ops/darwin-2/](ops/darwin-2/) — see [ops/darwin-2/README.md](ops/darwin-2/README.md). **Rules
(non-negotiable):**

1. **Never hand-edit scripts on darwin-2.** Edit in `ops/darwin-2/`, commit, then
   `bash ops/darwin-2/deploy.sh darwin-2` (rsync-from-git). The box holds deployment artifacts, not
   editable files — the old `~/bean/restart-*.sh` sprawl (~40 files) is what this replaces.
2. **Every deploy makes a git tag** (`deploy.sh` → `darwin2-ops-<UTC>`), so the box maps to a commit.
3. **Deploy ships scripts; it never restarts a node.** Restarts are deliberate + owner-gated (they cost
   forges + can wedge). `bean-node.sh` **resumes** from the db (never clears — that Hazard-1 cold-refold
   is a manual-only choice).
4. **Crash supervisor is a `nohup` while-loop, not launchd** — macOS LaunchAgents need an Aqua/GUI
   session to load, which SSH lacks (`load` rc134 / `bootstrap` err125). Singleton via pidfile; matches
   leios-supervisor.sh. Start: `ssh darwin-2 'nohup bash ~/bean/bean-supervise.sh >/dev/null 2>&1 & disown'`.
5. **Process markers are UNIQUE per net** — never `pkill -f FullNodeMain` (matches all three): preview
   `--network preview`, preprod `--network preprod`, leios `--target …:164`.

## Toolchain (verified)

nix dev shell provides: `temurin-bin-25` (JDK 25.0.3), `gradle_9` (9.4.1, runs
on JDK 25), `jextract`, `libsodium-vrf` (sodium fork `dbb48cce…`), formatters.
Gradle uses the JDK-25 toolchain discovered via `JDK25` env
(`org.gradle.java.installations.fromEnv=JDK25`).

## Milestones

- **M1 — Talk & follow** *(done)*: mux + Handshake + ChainSync + BlockFetch vs
  Preview; follow tip, persist raw blocks; no validation.
- **M2 — Validating relay** *(done)*: load a Conway snapshot, validate phase-1
  forward (UTXO/UTXOW, rewards + epoch boundary, LedgerDB). Plutus phase-2 is
  deferred — scripts are treated as deferred-authorized (collateral-on-failure
  handled; native scripts evaluated).
- **M3 — Block-producing SPO** *(done)*: KES/VRF signing, mempool, leader
  election. **M3.5 gate passed** — a stock cardano-node adopts our forged blocks
  byte-for-byte on a private Conway devnet (see
  `lode/research/devnet/conway-devnet-and-crosscheck.md`).
- **M3.x — diffuse & produce** *(done / owner-gated)*: non-empty blocks a stock
  node adopts ✓; **TxSubmission2** (mux id 4) tx diffusion over the mempool ✓;
  block production on **Preview** is owner-gated on stake activation (see
  `lode/runbooks/preview-spo-production.md`).
- **M4 — Local client interface (N2C)** *(done — M4.5 gate passed 2026-06-09)*: be the node
  `cardano-cli` talks to over a Unix socket, so cardano-bean can submit txs — and
  ultimately self-register its own pool. A new protocol suite on top of the
  existing mux + CBOR + mempool. See
  [ADR-0007](lode/decisions/0007-node-to-client-interface.md) +
  `lode/research/ouroboros-network/node-to-client.md`. Staged smallest-useful-first:
  - **M4.1** N2C transport (Unix-domain socket) + N2C handshake. *(done)*
  - **M4.2** **LocalTxSubmission** (mux id 6) — `cardano-cli transaction submit` → our mempool.
    *(done — proven live: a stock `cardano-cli 10.15.1` submits a Conway tx through our socket
    and we compute the byte-identical txid; `make verify-n2c-cli`.)*
  - **M4.3** **LocalStateQuery** (mux id 7) *(`query tip` + `query utxo` + `query
    protocol-parameters` live, **cross-checked byte-for-byte against a stock cardano-node**)*: era,
    system-start, era-history, chain-point/block-no, the full 31-field deployed-Conway protocol
    parameters, and the **real UTxO** — loaded from a Mithril Conway snapshot (`make snapshot`) and
    **kept current by the blocks the node follows** (`SnapshotUtxo` + `BlockSink`; post-snapshot
    funds appear with no re-snapshot). Verified live: a stock `cardano-node` on the same Mithril db
    is the oracle — bean caught up from the snapshot to the Preview tip and its
    `tip`/`protocol-parameters`/`utxo` (by-txin **and** by-address) match the node
    (`lode/research/ledger/snapshot-format.md`).
  - **M4.4** **LocalChainSync (5) + LocalTxMonitor (9)** *(both done)*: LocalTxMonitor live
    (`cardano-cli query tx-mempool` reads our mempool); LocalChainSync streams whole followed blocks
    (served by `NodeToClientServer` when the node follows a chain). **Full node** — `make node`
    (`FullNodeMain`) follows the chain, **diffuses the mempool over N2N TxSubmission2** (so a tx
    submitted over N2C reaches the network), and serves all of N2C.
  - **M4.5 gate — PASSED ✓** *(2026-06-09)*: a stock `cardano-cli 10.15.1` registered the **BEAN
    stake pool** on Preview by submitting a Conway pool-registration tx **through cardano-bean's
    socket** (the inverse of M3.5). Bean admitted it (witness-only mempool), diffused it over N2N
    TxSubmission2, it landed on-chain (~90s), and the pool is registered — verified vs a cardano-node
    oracle (`query stake-pools` + `pool-state`); bean's own `query utxo` reflects the change. Built
    with **`build-raw`**: `transaction build` of a registration tx needs block-query tag 10
    (GetFilteredDelegationsAndRewardAccounts) to size the stake deposit, which bean doesn't serve (it
    tracks the UTxO, not the deleg/reward state) — bean rejected that one query but kept serving. See
    `lode/runbooks/preview-spo-production.md`.
- **M5 — Plutus phase-2** *(current goal; substantially complete)*: secp256k1 +
  UPLC/CEK + cost models. UPLC conformance is **999/999**, BLS12-381 via blst, real
  cost model, differential oracles (`make pluc-diff`/`onchain-diff`). Live phase-2
  *enforcement* is gated on the flat-decode desync on real on-chain scripts
  (`unknown term tag` cascade; [lode/roadmap.md](lode/roadmap.md) §9.2) — currently
  monitor-mode-only.
- **M6 — Preprod → Mainnet** *(in progress)*: in-node Mithril bootstrap verify +
  download done (ADR-0013/0014); off-heap UTxO laddering (ADR-0006/0010); Preprod /
  van-Rossem soaks running. Header-validation *enforcement* (the G3 flip) is gated on
  the G1 cross-boundary nonce soak ([lode/roadmap.md](lode/roadmap.md) §9.1).
- **M7 — Dijkstra hard fork** *(M7.0 done)*: era-agnostic foundation landed
  ([ADR-0012](lode/decisions/0012-era-agnostic-architecture.md)); byte codecs gated on
  the ledger CDDL freeze.

## UPLC Conformance (upstream plutus-conformance)

The conformance corpus is **vendored from current upstream `IntersectMBO/plutus`**
at `plutus-uplc/conformance/uplc/evaluation/` (999 cases; see that dir's README
for the pinned commit + provenance). `ConformanceTest` defaults to it. Run with:

```
nix develop -c gradle :plutus-uplc:test \
  --tests "com.zw3rk.bean.plutus.uplc.ConformanceTest" \
  -Dpluc.conformance.subset=<subset> --offline --console=plain --no-build-cache --rerun-tasks
```

Subsets: `term`, `builtin/constant`, `builtin/semantics`, `builtin/interleaving`,
`example` (sub-dirs work too, e.g. `builtin/semantics/addInteger`). To re-check
against a fresh upstream, `make conformance-upstream` (re-fetches + runs); the
legacy PluC snapshot is **superseded** (it lagged current Plutus on string
escaping, shift/rotate Int64 bounds, and case-on-constants).

**Current status (2026-06-12) — 100% (999/999), value + execution budget:**

| Subset | Tests | Pass | Fail | Rate |
|--------|-------|------|------|------|
| term | 70 | 70 | 0 | 100% |
| example | 17 | 17 | 0 | 100% |
| builtin/interleaving | 18 | 18 | 0 | 100% |
| builtin/constant | 97 | 97 | 0 | 100% |
| builtin/semantics | 797 | 797 | 0 | 100% |
| **Total** | **999** | **999** | **0** | **100%** |

`ConformanceTest` asserts the **execution budget** (CPU + memory) against the
`*.uplc.budget.expected` goldens on every succeeding case, not just the result —
a real Plutus cost model (variant E, vendored from upstream;
`CostModel`/`BuiltinCostModel`/`CostingFun`/`ExMemory`,
[lode/research/plutus/cost-model.md](lode/research/plutus/cost-model.md)).

**Cross-checks against external oracles** (gated, opt-in via `-Dpluc.differential=true`):
- `make pluc-diff` — differential vs the **PluC** C reference: every corpus case
  (result + budget where variant-C≡E) and **jqwik random terms** (result + budget,
  the `propertyTest` suite).
- `make onchain-diff` — vs PluC on **real on-chain scripts** (Plutus
  contract-validation benchmark corpus). bean **decodes** (real flat wire format)
  and evaluates ~90 real validators in agreement with PluC. The flat codec
  (`UplcFlatDecoder`/`UplcFlatEncoder`) was rewritten to the real format — 4-bit
  type-tag list (`apply` = 7), chunked byte strings, filler alignment — so bean
  decodes real scripts (`decodeFail=0`; regression `Regression_flat_real_wire_format`).
  The **`Data`-CBOR builtin** bugs the corpus surfaced are fixed (indefinite/chunked
  CBOR, tagged bignums, `classifyData`, definite-array decode, structural
  `equalsData`; `bothOk` 92→102, 999/999 preserved). The earlier "residual deep
  eval-path divergences" turned out to be **two** root causes, both now **fixed**:
  (1) builtin **flat tags** diverged from the canonical `DefaultFun` `Flat` map
  from tag 16 on (an invented scheme → real scripts decoded the wrong builtin;
  conformance missed it because the textual corpus uses names, not tags), and
  (2) `mkNilData`/`mkNilPairData` returned a `Data` value instead of a typed empty
  list. **All 12 formerly-divergent on-chain scripts are now byte-exact (result +
  CPU + memory) vs the canonical `uplc@252301c`** — built locally from the corpus
  commit; the older `uplc 1.47` CPU deltas were a version artifact. Root cause,
  fix, and verification: [lode/research/plutus/builtin-flat-tags.md](lode/research/plutus/builtin-flat-tags.md)
  (+ [oracle-divergences.md](lode/research/plutus/oracle-divergences.md),
  [onchain-differential.md](lode/research/plutus/onchain-differential.md)).
- `CipReferenceVectorsTest` — 96 worked vectors transcribed verbatim from the CIPs
  (found a CIP-0122 `readBit` doc bug).

Reaching 100% on the current corpus required: **blst via FFM** for all BLS12-381
(incl. CIP-133 multi-scalar-mul); the VanRossum builtins/types (CIP-138 Array,
CIP-153 Value); **case-on-constants** (UPLC 1.1.0); signed-Int64 shift/rotate
bounds; Haskell-faithful string escaping (printable Unicode literal); and Word64
constructor-tag validation.

> **Key fixes:** polymorphic builtin force handling (`requiredForceCount`),
> `ifThenElse` force-validation, `chooseUnit`/`chooseList`/`chooseData` eval special-casing,
> `MAP_DATA` arity (2→1), String decimal/octal/Unicode escapes, data Map/List/Constr parsing,
> `decodeCborMap`/`List` pos-update, comma/bracket spacing normalization, BLS12-381 via blst FFM,
> G1/G2 element literals validated at parse time.
>
> **de Bruijn convention:** indices are **1-based** end-to-end (innermost binder = 1,
> index 0 = free var) — matching the Cardano flat wire format and the PluC reference
> (`cek_env_lookup` rejects index 0). `toDeBruijn`, `CekEnvironment.lookup`, and the flat
> codec all agree; a prior 0-based CEK lookup mis-resolved flat-decoded scripts (off-by-one),
> invisible to the named-variable textual corpus. Regression:
> `Regression_flat_debruijn_one_based_eval`.

## Definition of Done (per change)

red→green→refactor · positive + negative tests · regression test if a bugfix ·
Apache-2.0 header · no banned trailers · `lode/` updated if behaviour/spec
changed · `nix develop -c make verify-rules` green.
