---
type: Runbook
title: "Owner-gated publication actions"
date: 2026-08-18
status: open
audience: repository owner
---

# Owner-gated publication actions

Three items from `lode/reports/2026-08-17-pre-publication-defect-and-residue-catalogue.md` cannot be
closed from inside this repository. This runbook states each precisely, so the remaining work is
specified rather than remembered, and records exactly what *was* done so nobody redoes it.

Everything else in that catalogue is fixed and verified; these are the residue.

---

## 1. Rotate the exposed PoolTool API key (catalogue S-2)

**Status: CLOSED — WON'T ROTATE.** Owner decision, 2026-08-18: "We do not want to rotate the pooltool
key!" The steps below are retained for the record and in case that changes.

The decision is supportable, because the key was measurably never published (see the correction
below): there is no third party holding it, so there is nothing to revoke it *from*. What it does mean
is that the risk changes shape — from *exposure* to *accidental publication* — and the residual
control is now a pre-push gate, not a rotation:

- `scripts/check-push-secrets.sh`, installed by `make install-hooks`, scans the **commit range** being
  pushed rather than the tree, and refuses a push that carries the credential shape. This is the gap
  that mattered: `make secret-scan` only reads the tracked tree at HEAD, where the value is gone, so it
  is green — while 7 key-bearing commits sit inside the range a plain `git push` would send.
- It fails closed when gitleaks/jq or `.gitleaks.toml` is missing, and is overridable only through an
  explicit `BEAN_ALLOW_SECRET_PUSH=1`, which warns that it publishes the key.
- **Standing constraint:** the key must never reach a published artifact. The Phase-4 fresh-root export
  is the route that satisfies that; until then the gate enforces it.
- One more copy exists, on this same disk: `cardano-bean-history-backup-20260818.bundle`, taken while
  truncation was under discussion. It carries the key-bearing commits. It adds no exposure that `.git`
  on the same machine does not already carry, but it should be treated as credential-bearing and not
  copied off the host.

### What is exposed, measured rather than assumed

| Question | Answer |
|---|---|
| Full key in any tracked file at HEAD? | **No** — but only since `2026-08-18`; see the correction below. Verify with `git grep -c "$KEY"` after reading the value out of `39665d1d1`; do not paste it into a tracked file to run the check. |
| Commits whose trees contain it | **6** (`git log --all -S"$KEY"`) |
| First introduced | `39665d1d1` |
| Survived the boundary split | yes, `ee45c36b1` |
| Replaced with a synthetic UUID | `c74b7131d` (the branch point of this work) |

Tracked files mention a **truncated** `e28ba300-…` — this runbook and its sibling reports. That is an
identifier prefix, deliberately kept so the key can be recognised against history; it is not the
secret. One of them originally quoted the value in full and was redacted in `7357d926f`, because
quoting a live credential to report that it is exposed reproduces the exposure.

> **Correction — this runbook made the same mistake it warns about.** The table cell above quoted the
> key IN FULL, inside the very row asserting that no tracked file contained it. So the row was
> self-refuting from the moment it was written (`4861d6be4`), and this file was the one tracked file
> at HEAD holding the complete value. Redacted `2026-08-18`.
>
> `make secret-scan` passed the whole time, which is the more important half. The key is a bare UUID
> and gitleaks' default ruleset has no rule that matches one, so the gate certifying "tracked tree
> clean" was structurally blind to the exact secret this repository is on record as having leaked —
> and it was not blind in theory but on this very file. Closed by `.gitleaks.toml`, which extends the
> defaults with a rule for a UUID in credential context, matching the SHAPE rather than the value:
> pinning the value would reproduce the exposure inside the scanner config and would protect nothing
> once the key is rotated. It now also catches the successor key, which is the part that outlives
> step 1 below.

### Why nothing here can close it

The value is in history. Removing it from history means rewriting it, which is Phase 4 fresh-root work
in the migration plan, not a fix — and the plan is explicit that the old repository is retained as the
restricted provenance archive, so the key will remain recoverable *there* by design. The only action
that actually revokes it is rotation at PoolTool.

### Do this

1. Rotate the key in the PoolTool account. Treat the old value as compromised from `39665d1d1`
   onward, not from the day it was noticed.
2. Supply the new value only through the environment. The surface is now vendor-neutral
   (`BEAN_TIP_SINK_API_KEY`; see [[tip-sink-rename-is-a-cross-repo-contract]] for the full old→new
   mapping) and env-first precedence is deliberate — passing it as `--tip-sink-api-key` exposes it in
   `ps`.
3. Do not add the new value to any tracked file, including a test. `NodeConfigTest` uses an obviously
   synthetic UUID for exactly this reason.

---

## 2. Delete `ops/darwin-2/` (catalogue P-1)

**Status: DONE, 2026-08-18.** `ops/darwin-2/` and `scripts/test/leios-supervisor-guard-test.sh` are
deleted here; the tooling is maintained in the operations repository (commit `9b6dffc`). The four-step
order below was followed in order. What follows the "Done" subsection is the pre-deletion analysis,
kept because two of its claims were wrong and the corrections are worth carrying.

### Done

1. **Pin (R8/F1) — resolved by making the divergence moot.** The operations repository now carries the
   accurate 642-line supervisor pinned to `549411804`, the bundle the box actually runs. The hazard was
   that deleting here would leave its *older* `b10d18f08` as the surviving tracked source; it no longer
   is. The pin was deliberately **not** moved to the newly built post-merge bundle — see below.
2. **Semantic merge performed** against the real destination tree. Not a copy: the destination was
   ahead in `resolve_main_class` (exact `grep -Fxq` on a materialized listing), and its own
   `darwin-main-class-resolution-test.sh` failed this repository's version on the `near-match` fixture,
   so that implementation was kept and this repository's body taken for everything else.
3. **Deploy path confirmed** to read from the destination: its `ops/darwin-2/deploy.sh` rsyncs
   `leios-supervisor.sh` to `darwin-2:bean/leios/`, refuses a dirty `ops/darwin-2` tree, and cuts the
   `darwin2-ops-<UTC>` tag.
4. **Deleted here.** Verified at the destination before deleting: `darwin-main-class-resolution-test.sh`
   PASS, `leios-supervisor-guard-test.sh` PASS (10 guards, wired into its test target), license check
   PASS.

**Still open, and deliberately so:** a post-merge bundle *was* built and verified
(`0.1.0-cut.b6e24ac6e09e`, jars correctly versioned), but the tracked pin was **not** moved to it. A
pin naming a bundle that is not on the box would break the next supervisor start, so moving it is part
of a deploy, not of this cleanup. **Before deploying a supervisor built from the imported copy, read
[[leios-supervisor-lock-path-changed]]** — the single-instance lock moved to a directory, so an
old-script and a new-script supervisor cannot see each other and the changeover is stop-then-start.

### Two corrections established while doing it

- **"The semantic merge cannot be performed here."** False. It was performed on this machine. The check
  behind that claim read the local `bean-pool-ops` checkout, which is a frozen Dijkstra
  pool-registration donor and has never held a supervisor, and generalised from it to the operations
  repository. Those are different repositories with confusingly similar names; verify a destination by
  its configured remote, never by a similar directory name.
- **The destination pinned `b10d18f08`, not `efdb9be7b`.** `efdb9be7b` appears only as the ROLLBACK
  target inside that pin's comment. A later briefing inverted the two.

### Why it was blocked, and what was wrong about that

Kept short, because the item is closed and the reasoning was repeatedly wrong in ways worth naming.

- **"Deleting destroys the only copy" — false.** The files are in git history and this repository is
  the restricted provenance archive, so deletion from HEAD loses nothing recoverable.
- **The real blocker was the pin.** The two tracked supervisors named different bundles, and the
  coordinator ruling deliberately recorded that divergence rather than resolving it, leaving the
  decision to the owner. Deleting first would have left the *older* pin as the surviving tracked source
  of live producer tooling. That is what made the ordering load-bearing, not the import: the import was
  already recorded as approved with a destination commit and content digest.
- **It was a three-way split, not two-way**, because the archive froze this repository before the pin
  moved again. The resolution was none of the three: build from post-merge `master` and pin that.
- **The standing rule that made it urgent:** these scripts are never hand-edited on the box (see
  [[darwin2-ops-git-tracked]]). Deleting the tracked source before a tracked home exists elsewhere means
  the next change is made on the producer by hand — the exact failure the rule prevents.

Also removed along the way: three files that arrived as unreviewed scope creep on the tx-ingest branch
(`Blake2b256.java`, `rereg-leios-metadata.sh`, `leios-pool-metadata.tsv`), in `28fd08ffc` — recoverable
from an unmerged branch, and they invoked a removed product.

---

## 3. Enforce the diagnostics boundary against external consumers

**Status: CLOSED (`768e26cd6`). No owner action remains; this section is kept for the record.**

What was fixed first: the gate audited one checked-in sample consumer and never the consumer this
repository actually builds, so it could not fail for the reason it existed. It now diffs `node-app`'s
real coupling against a declared manifest in both directions (`ad542ec4d`), and auditing that coupling
turned up a 21st coupled type an import-only diff could not see — `node-app`'s own `MithrilMerkle`
reaches this module's by fully-qualified name to dodge the simple-name clash — so qualified uses are
audited too.

The remainder was **the package split**, taken in preference to JPMS: this repository is
pre-publication, so there is no compatibility burden yet and no external consumer to bind. The 7
mislabelled types moved to `json`, `phase2` and `snapshot`, siblings of the `checkpoint` and `mithril`
packages that already held node-facing types. **No visibility changed in the move** — every type kept
its exact access modifier, and the snapshot cluster's package-private seams stayed package-private by
keeping their only callers in the same package. That is why the soak cluster moved with them: leaving
`RealDbSoakRunner` behind would have forced `SnapshotUtxoStores`' package-local build seam public,
widening the very surface the split exists to narrow.

`scripts/check-node-diagnostics-type-visibility.sh` now asserts the structural property the manifest
diff cannot — every `public` type accounts for itself, and nothing outside the module names an
`internal` package — with 12 fixtures including a newly `public` internal class with no caller.

**Residual, enumerated rather than latent:** three types are `public` only because Java has no
module-internal tier without JPMS; each has a cross-package caller inside the module and none outside,
listed with per-type reasons in `config/architecture/node-diagnostics-module-private-types.txt`. A
`module-info` would have to export all three, so it would bind external consumers without reducing
that count — which is why JPMS was not the better option here.
