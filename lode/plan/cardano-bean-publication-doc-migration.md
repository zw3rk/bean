---
type: Plan
title: "Cardano Bean publication and owner-document migration"
date: 2026-08-13
status: implementation-ready
audience: Opus 5 coordinator and implementation subagents
publication: private-transition-only
---

# Cardano Bean publication and owner-document migration

> **Transition-only document.** This plan names private owner repositories, moved products,
> operational material, and historical contamination. Keep it in the restricted source repository
> while the migration runs. Do not include it in the future public Cardano Bean tree or history.

## Objective

Prepare `cardano-bean` for public release without losing useful documentation.

The implementation must:

1. Move Bean operator material into `bean-ops`.
2. Move Kalxas material into `kalxas`.
3. Split mixed documents into owner-specific derivatives.
4. **Retain Cardano Bean's own `lode/` in place**, sanitized so the repository reads as though it
   never knew Kalxas or Bean Ops existed. Do not collapse it into a new `docs/` tree.
5. Keep raw or sensitive evidence in a restricted archive when it is unsuitable for either
   repository.
6. Remove all migrated/private material and references from the public Cardano Bean tree.
7. Create the public Cardano Bean repository from a fresh Git root.
8. Rebind both downstream repositories to the final sanitized Bean artifact tuple.
9. Prove the result from fresh clones.

Migration does not authorize publication of any repository.

## Authoritative repositories

Identify repositories by Git identity. The local directory names were renamed to match their
remotes on 2026-08-18 (`bitgongjakso/cardano-bean` → `bean-ops`, `kalxas/cardano-bean` →
`bitgongjakso/kalxas`); earlier notes may still quote the old, misleading paths.

| Role | Local checkout | Git identity |
|---|---|---|
| Source Cardano Bean | `/Users/angerman/Projects/iohk/cardano-bean` | Current private source repository |
| Bean Ops | `/Users/angerman/Projects/bitgongjakso/bean-ops` | `git@github.com:bitgongjakso/bean-ops.git` |
| Kalxas | `/Users/angerman/Projects/bitgongjakso/kalxas` | `git@github.com:bitgongjakso/kalxas.git` |
| Bean Pool Ops donor | `/Users/angerman/Projects/iohk/bean-pool-ops` | Frozen, read-only source; no remote configured |

`bean-pool-ops` is not `bean-ops`. It is a frozen source donor only. Do not modify it and do not
migrate general Bean operations material into it.

Bean Ops owns wallet, relay/swarm, control plane, integration, forge, fork analysis, fuzzing, and
node operations according to its `AGENTS.md` and `CLAUDE.md`.

Kalxas owns indexer, analytics, sentry, ClickHouse, chain adapter/model, and Kalxas operations
according to its `AGENTS.md` and `CLAUDE.md`.

The owner decision is now explicit: migrate useful `bean-pool-ops` behavior into Bean Ops. Preserve
the donor commit and bundle as restricted provenance. Do not add a ninth Bean Ops module. Adapt each
accepted capability into one of the existing eight modules, and give every donor source/test row a
final imported, merged, superseded, or excluded disposition with evidence. Zero `PENDING` rows is an
acceptance condition.

## Current evidence to remeasure after the freeze

At the reviewed source snapshot:

- `lode/` had 425 tracked files and about 9.1 MB.
- Its main categories were 175 reports, 133 research items, 47 plans, 28 decisions, and 23
  handoffs.
- No source `lode/` file already existed at the same path in either owner repository.
- 429 files outside `lode/` contained 589 `lode/` references.
- Fourteen gitleaks allowlist records referred to `lode/`.
- `ops/darwin-2/README.md` and `leios-supervisor.sh` already existed in Bean Ops, but their content
  differed materially from the Cardano Bean versions.
- Both owner repositories already use the same
  `lode/{decisions,handoff,plan,reports,research,runbooks}` structure.
- Both owner repositories still pin the old Bean producer tuple beginning with source
  `05568ff73ea693944357deba23d846ad419b6919`.

The source repository moved during the audits. The most recently observed source state before this
plan was clean on `master`, but it is not an implementation pin. Freeze and record new exact SHAs
before making migration changes.

## Mandatory constraints

Give these constraints to every implementation subagent:

- Read the applicable `AGENTS.md` and `CLAUDE.md` before work.
- Do not fetch, push, create remotes, use credentials, publish, deploy, or access live systems.
- Do not force-push.
- Use `master` for any new repository.
- Do not change the original source repository until the freeze and archive are complete.
- Use a separate worktree for each writing subagent.
- Give each writing subagent disjoint path ownership.
- Do not use repository-wide formatters.
- Do not migrate keys, databases, captures, logs, build products, bearer headers, credentials, or
  live state into another Git repository.
- Do not copy a mixed document wholesale into both owner repositories.
- Do not graft or merge the old Cardano Bean history into either owner repository.
- Do not delete a source document until its destination or archive disposition is verified.
- Make semantic commits in each repository.
- Keep publication and deployment targets fail-closed.
- Put wall-clock limits on full builds and cold-cache checks.

Stop and escalate if:

- Any participating worktree is unexpectedly dirty.
- A source or destination branch moves after the freeze.
- A probable real credential or private key is found.
- Document ownership cannot be resolved from content.
- An action requires remote or publication authority.
- A destination repository's policy conflicts with the proposed import.

## Required migration manifest

Before moving anything, build one private migration manifest outside the future public Cardano
Bean repository.

Use TSV or another easy-to-audit text format. One row can represent a source file or, for a split
document, one source section.

Required columns:

```text
source_commit
source_path
source_blob_oid
source_sha256
content_kind
primary_owner
disposition
destination_repository
destination_path
migration_mode
sensitivity
backlink_count
destination_commit
destination_blob_oid
destination_sha256
security_review
legal_review
status
notes
```

Allowed `disposition` values:

- `public-bean`
- `bean-ops`
- `kalxas`
- `split`
- `private-archive`
- `drop-generated`

Allowed `migration_mode` values:

- `exact`
- `sanitized`
- `rewritten`
- `split-derivative`
- `already-present`
- `archive-only`
- `omit`

Use these sensitivity levels:

- `S0`: suitable for public documentation.
- `S1`: internal design or product information.
- `S2`: operationally sensitive, such as hosts, addresses, deployment identifiers, internal paths,
  service topology, or incident details.
- `S3`: secret, key, authentication material, raw authorization header, private capture, database,
  or live state.

`S3` material must never enter a destination Git repository. Preserve it only in the restricted
source archive if retention is necessary. Trigger credential or key review where applicable.

The manifest is complete only when its source-path set exactly matches:

- Every tracked file under `lode/`.
- Every tracked file under `ops/`.
- Every non-`lode` architecture or root document that describes the old three-owner split.
- Every gitleaks exception tied to material being removed.
- Every generated report, binary documentation object, archive, or evidence file found by the
  inventory.

Do not use keyword matching as the final classifier. Use it only to seed review.

## Routing rules

### Bean Ops

Route material to Bean Ops when its primary subject is:

- Wallet behavior or wallet CLI.
- Pool registration and transaction building migrated from the frozen `bean-pool-ops` donor.
- Relay application/runtime.
- Relay swarm, relay authentication, Fly deployment, or relay backhaul.
- Block-producer operations.
- Forge operations and production adoption.
- Owner control plane.
- Mainnet, preview, preprod, or Musashi deployment.
- Fleet health and owner monitoring.
- Operator-gated feature flips.
- Owner infrastructure, host configuration, and operational incident response.
- Fuzzing and owner integration.

High-confidence examples include:

- `ops/darwin-2/README.md`
- `ops/darwin-2/leios-supervisor.sh`
- `lode/handoff/2026-07-19-zw3rk-mainnet-bean-cutover.md`
- `lode/plan/forge-veto-ahead-on-private-fork.md`
- `lode/plan/leadership-enforcement-flip.md`
- `lode/handoff/2026-07-22-leios-producer-fork-lock-operator.md`
- `lode/runbooks/musashi-w32-refund-and-delegate.md`, with any reusable pool-operation procedure
  routed to Bean Ops and sensitive live detail kept in the restricted archive.

Keep the original relative `lode/` category when a document is owner-specific and the filename
remains accurate.

#### Reconcile `ops/darwin-2` — **DONE 2026-08-18**

Completed at `bitgongjakso/bean-ops@9b6dffc`; `ops/darwin-2/` is deleted from this repository
(`9b859c765`). The procedure below was followed and is retained because step 2 is what made the
difference.

The direction was **not** uniform. `leios-supervisor.sh` here was the accurate side (642 lines vs 285;
the operational history, RCA notes and rollback pins), so it became the base — but Bean Ops was ahead
in `resolve_main_class`, and its own `darwin-main-class-resolution-test.sh` proved it by failing the
source version on the `near-match` fixture. So the port ran both ways: the Bean Ops resolver was kept,
the source body was kept, and the source's guard test moved across and was wired into
`relay-topology-check`. The README kept Bean Ops' whole-box structure and gained the source's
leios-specific rules; time-bound claims were restated rather than copied, because the source text had
gone stale on which bundle the box runs.

Do not overwrite the Bean Ops versions. Both files have diverged.

For each file:

1. Compare the source and Bean Ops histories.
2. Identify source-only fixes and Bean-Ops-only fixes. **Run the destination's tests against the
   source version — that is what revealed the one place Bean Ops was ahead.**
3. Port valid source-only behavior into the Bean Ops version.
4. Preserve Bean Ops' newer owner-specific structure.
5. Add or update tests for launcher behavior where a test seam exists.
6. Record both input blob hashes and the resulting destination blob hash in the manifest.

Treat this as a semantic merge, not a file copy.

#### Migrate the frozen Bean Pool Ops donor

This work is approved and belongs in Bean Ops. Keep
`/Users/angerman/Projects/iohk/bean-pool-ops` byte-for-byte unchanged. Read its accepted source only
from the pinned commit or the verified restricted bundle. Record the donor commit, tree, path, blob
OID, SHA-256, size, destination commit, destination path, and final disposition for every row.

The migration must preserve capabilities, not package names. Use the existing eight Bean Ops
modules. Prefer owner-facing CLI seams in `bean-wallet`, shared bounded/value code in the existing
shared module, and operator entry points in the existing operations modules. Never create a ninth
module to mirror the donor layout.

Break the remaining work into these concurrent lanes after the Bean Wallet security baseline is
committed and independently reviewed:

| Subagent lane | Donor capability group | Required destination evidence |
|---|---|---|
| `poolops-cli-build` | strict argument dispatch, socket-free payment build, registration build-only flow, native-library property bridge, query verbs, unified inspection/build CLI | focused CLI tests for unknown/conflicting flags, explicit-input paths, no-submit behavior, property precedence, and deterministic output |
| `poolops-registration-domain` | certificate inspection, metadata value semantics, aggregate registration specification, relay variants, registered-pool readback, signed-size fee fixpoint, script credentials | value/CBOR round trips, defensive copies, exact bounds, malformed/indefinite rejection, dust and balance failures, and query reconstruction tests |
| `poolops-oracles-and-gates` | complete JUnit execution-evidence gate, BIP-173 oracle, distinct Leios seeds, mismatched/malformed Leios keys and slots, missing aggregate negative cases | focused negative and positive tests plus a bounded fail-closed Make/policy target that covers every Test task executed by `check`, including property tests |
| `poolops-review` | independent review of all adapted rows against the verified donor bundle | zero behavior gaps without a written exclusion; zero weakened assertions; exact provenance for every accepted or excluded row |

For each donor row, choose exactly one final disposition:

- `IMPORTED_ADAPTED`: the destination implements the donor behavior at an owner-appropriate seam.
- `IMPORTED_SANITIZED`: the destination retains the behavior after removing private naming or
  environment assumptions.
- `MERGED`: the behavior is combined with an existing stronger destination implementation.
- `SUPERSEDED`: committed destination code and tests prove a strictly stronger equivalent.
- `EXCLUDED`: a written owner-boundary or safety reason proves the behavior must not migrate.

Do not mark a row `SUPERSEDED` from an API-name resemblance. Cite the exact destination source and
tests that prove every source behavior. Do not use `EXCLUDED` to avoid implementation work.

The Bean Ops cold-cut gate must verify the pinned donor bundle in an isolated repository before it
trusts any derived row. It must check the streamed bundle SHA-256, donor commit and tree, every
source blob OID/SHA-256/size, and the strict provenance sidecar. The ordinary development policy may
report pinned provenance, but a cold cut must require verified provenance.

Preserve the fixed intermittent SIGPIPE regression. Under `set -o pipefail`, manifest selection must
consume the full input and select one canonical row; do not use an early-closing `grep | head` shape.

The JUnit evidence gate must not trust suite summary attributes alone. Bound the number and size of
reports, parse them without materializing unbounded `system-out`, count actual test cases and their
failure/error/skipped children, and reject every mismatch between element counts and declared
totals. Its fixtures must include an empty suite that falsely declares one test, hidden failure and
error elements, a hidden skipped element, malformed and oversized XML, a missing directory, a late
invalid input, and a positive multi-directory result. Enumerate every Gradle `Test` task that
`check` runs, including `tx-fuzzer:propertyTest`; explicitly classify `integrationTest` and
`distributionTest` if they remain separate release gates.
Keep a regression fixture with a large enough manifest to reproduce the former intermittent failure.

After all lanes merge, regenerate the batch disposition and provenance files from the settled Bean
Ops commit. Require zero `PENDING` rows, rerun the generator in `--check` mode, verify the frozen
donor remains clean at its pinned commit, and run the full bounded Bean Ops test, policy, artifact,
and cold-consumer gates.

### Kalxas

Route material to Kalxas when its primary subject is:

- Bean index.
- Projection or indexing.
- Analytics.
- ClickHouse.
- Sentry components.
- Observatory.
- Kalxas APIs or products.
- DEX analytics.
- Cardanoscan or Koios compatibility implemented by Kalxas.
- Metadata anchor processing.
- Cloudflare, R2, or Kalxas infrastructure.
- Kalxas operational evidence.

High-confidence examples include:

- `lode/decisions/0036-anchor-reresolution-and-unfetchable-reasons.md`
- `lode/reports/2026-07-03-security-audit/findings/05-cloud-infra.md`
- `lode/reports/source-authority-recheck-*`
- `lode/reports/public-mempool-recheck-*`
- Kalxas, index, DEX, sentry, anchor, and ClickHouse sections of aggregate reviews.
- `.gitleaksignore` exceptions for migrated Kalxas evidence, after individual review.

Raw API bodies, headers, live response collections, and large generated evidence must not be copied
automatically. Summarize useful conclusions in Kalxas documentation. Keep raw evidence in restricted
storage if retention is required.

### Public Cardano Bean

**Cardano Bean keeps its `lode/`.** Node-only documents stay at their existing `lode/` paths. Do
not collapse the corpus into a new `docs/` hierarchy and do not relocate documents that are already
correctly placed.

Remove only what belongs to another owner. The end state is a repository that reads as though it
never knew Kalxas or Bean Ops existed: no mentions, links, tool references, product names, or
owner-infrastructure detail — while retaining Cardano Bean's own node documentation and its record
of node work.

For each retained `lode/` document, the work is therefore **sanitization in place**, not migration:

- Strip references to Kalxas, Bean Ops, and their products, hosts, and repositories.
- Strip owner deployment, fleet, and infrastructure detail that is not node behavior.
- Keep the node design, decisions, research, and regression history.
- Keep the original path and filename when the document remains accurate.

A document that is *entirely* owner material moves out and is deleted here. A document that is
*mixed* is split: the owner sections move, and the node sections stay in place, sanitized.

Node material to retain includes:

- CBOR and CDDL design.
- Cryptography and native-access design.
- Consensus and chain selection.
- Ledger rules.
- Storage design.
- Node-to-node and node-to-client protocols.
- Plutus behavior.
- Dijkstra and Leios wire behavior.
- Mithril integration.
- Test-fixture provenance.
- Publicly useful performance methodology.

A retained or derived public document must:

- Remove owner infrastructure, deployments, private endpoints, hosts, and internal acceptance codes.
- Avoid mentioning the removed owner repositories or products by any name.
- Use public terminology.

It may keep node-internal task history, agent handoffs, branch names, and commit references, since
`lode/` remains this repository's own working record. Sanitize those only where they name another
owner or leak owner infrastructure.

Examples of likely node material are the earlier decisions under `lode/decisions/0002-*` through the
node architecture decisions, plus research under `cbor`, `consensus`, `crypto`, `ledger`, `mithril`,
`ouroboros-network`, `plutus`, `specs`, `storage`, and `test-fixtures`. Every file still requires
content review.

Do not copy `lode/decisions/0019-adopt-okf-for-lode.md` verbatim. It claims tooling and generated
indexes that the owner repositories do not have. Either:

- Implement equivalent documentation checks in a destination and write a new owner-specific
  decision; or
- Archive the old decision as obsolete.

### Mixed documents

Classify a document as `split` when it combines node, Bean Ops, and Kalxas concerns.

Known mixed families include:

- Repository-boundary plans and handoffs.
- Three-owner architecture reports.
- Aggregate code and security reviews.
- Relay/sentry investigations.
- Tech-debt sweeps.
- Release and artifact-readiness reports.
- Live node incident reports that also contain durable node defects.

For example, `lode/reports/2026-08-12-mainnet-204-deploy-and-watchdog-refutations.md` contains both:

- Owner deployment, leadership, host, and watchdog evidence for Bean Ops.
- Durable node correctness findings about withdrawal validation, build verification, and version
  propagation.

Create separate derivatives:

- A Bean Ops incident/deployment report.
- A sanitized Cardano Bean document for the durable node defect, **kept at its existing `lode/`
  path** where the filename remains accurate.
- No copy of live paths, schedules, or owner details in Cardano Bean.

The private manifest must record source section headings or line spans for every derivative.

### Private archive or generated drop

Use `private-archive` for:

- Live host state.
- Raw response bodies or headers.
- Captures.
- Databases.
- Authentication evidence.
- Secret paths.
- Private keys.
- Full agent transcripts.
- Internal branch/worktree inventories.
- Operational details that are unnecessary for maintaining an owner product.
- Historical evidence needed only for legal, security, or provenance reasons.

Use `drop-generated` for reproducible outputs that have no independent archival value.

Do not commit the combined migration manifest or restricted archive to the public Bean, Bean Ops, or
Kalxas repository.

## Non-`lode` routing

### Architecture inventories

Do not copy these wholesale:

- `config/architecture/bean-supported-api.tsv`
- `config/architecture/network-provider-migration.tsv`
- `config/architecture/zw3rk-node-runtime-forbidden-projects.txt`

Instead:

- Split Bean Ops consumer rows into a Bean Ops internal API/compatibility manifest.
- Split Kalxas consumer rows into a Kalxas internal API/compatibility manifest.
- Derive a neutral provider-only public API manifest for Cardano Bean.
- Replace the public Bean denylist with an exact positive path, module, and artifact allowlist.
- Keep the original combined inventories only in the restricted migration archive.

### Root documentation

Rewrite Cardano Bean's `AGENTS.md`, `CLAUDE.md`, and `README.md` as positive descriptions of what the
public repository contains.

Do not list removed products as forbidden examples.

### Gitleaks exceptions

After moving or deleting documents:

1. Remove stale `lode/` records from `.gitleaksignore` and `.gitleaksignore.sha256`.
2. Rescan all destination candidates.
3. Add no blanket path exception.
4. Allow a heuristic finding only after individual review and a content-bound digest.
5. Require zero unexplained findings.

## Work plan and concurrency

### Phase 0 — coordinator only: freeze and archive

This phase is serial.

1. Confirm all three principal worktrees are clean.
2. Record exact source and destination HEADs.
3. Record every source ref, worktree, tag, and pseudoref.
4. Create a restricted, immutable source archive or `--all` bundle.
5. Hash the archive.
6. Record the full object and ref inventory.
7. Create explicit local branches and separate worktrees for all writing agents.
8. Do not push any branch.

Record at least:

```sh
git rev-parse HEAD refs/heads/master
git for-each-ref \
  --format='%(refname) %(objecttype) %(objectname) %(*objectname)' |
  sort
git worktree list --porcelain
git reflog show --all --format='%H' | sort -u
git rev-list --max-parents=0 --all
git rev-list --all --count
git fsck --full --no-dangling --no-progress
git fsck --full --unreachable --no-reflogs --no-progress
git count-objects -vH
```

Barrier: no other write work starts until the frozen SHAs and archive digest are recorded.

### Phase 1 — parallel read-only inventory

Run these subagents concurrently:

| Agent | Task | Output |
|---|---|---|
| `inventory-lode` | Enumerate and hash every `lode/` file | Initial manifest rows |
| `inventory-other` | Inspect `ops/`, root docs, architecture files, allowlists, archives | Non-`lode` rows |
| `backlink-graph` | Find every tracked reference to `lode/`, `ops/`, and split inventories | Source-to-reference map |
| `route-bean-ops` | Classify Bean Ops candidates and target paths | Bean Ops proposal |
| `route-kalxas` | Classify Kalxas candidates and target paths | Kalxas proposal |
| `route-public-bean` | Confirm which `lode/` documents are node-only and stay in place; flag the sanitization each needs | Retain-and-sanitize proposal |
| `mixed-docs` | Identify section-level multi-owner documents | Split proposal |
| `security-review` | Scan documents and binary evidence for sensitive material | S0-S3 classification |
| `history-audit` | Record path lineage, old refs, tags, and blob exposure | History evidence |
| `destination-collisions` | Compare target paths and existing related documents | Merge/deduplication report |

These agents must not edit files.

Coordinator responsibilities after the parallel pass:

- Resolve disagreements.
- Require one disposition for every manifest row.
- Require section-level routing for mixed documents.
- Approve the manifest before imports begin.

### Phase 2 — parallel owner-repository implementation

Bean Ops and Kalxas can be changed concurrently because they are separate repositories.

#### Bean Ops subagents

Use separate Bean Ops worktrees:

- `beanops-doc-import`: import exact or lightly sanitized owner-only `lode/` documents.
- `beanops-ops-reconcile`: semantically merge `ops/darwin-2`.
- `beanops-mixed-derivatives`: write Bean Ops sections derived from mixed documents.
- `beanops-doc-policy`: add documentation/frontmatter/link checks and update indexes.
- `beanops-security-review`: read-only review of the combined Bean Ops candidate.
- `poolops-cli-build`: adapt the remaining donor CLI and build-only capabilities.
- `poolops-registration-domain`: adapt the remaining registration domain and query capabilities.
- `poolops-oracles-and-gates`: add the remaining donor oracles, negative cases, and fail-closed
  execution evidence.
- `poolops-review`: compare the settled result against the verified donor bundle and close every
  disposition row.

Do not let more than one agent write the same `lode` category.

#### Kalxas subagents

Use separate Kalxas worktrees:

- `kalxas-doc-import`: import owner-only decisions, plans, research, and handoffs.
- `kalxas-evidence-curation`: summarize raw reports; route raw evidence to restricted storage.
- `kalxas-mixed-derivatives`: write Kalxas sections derived from mixed documents.
- `kalxas-doc-policy`: add documentation/frontmatter/link checks and update indexes.
- `kalxas-security-review`: read-only review of the combined Kalxas candidate.

#### Destination rules

For every import:

1. Check for an existing target file or related document.
2. If content is identical, record `already-present`.
3. If content differs, merge the facts. Never overwrite blindly.
4. Preserve the original relative path for exclusive owner documents where practical.
5. Use a new descriptive name for a split derivative.
6. Keep source SHA/path provenance in the private manifest.
7. Include public provenance in the destination document only when it discloses nothing sensitive.
8. Record destination commit and blob hashes after integration.

Suggested owner-side handoffs:

- `bean-ops/lode/handoff/2026-08-13-cardano-bean-publication-boundary.md`
- `kalxas/lode/handoff/2026-08-13-cardano-bean-publication-boundary.md`

Each handoff must contain only that owner's disposition and remaining tasks. Do not copy the
combined forbidden-term or history inventory into either one.

Barrier: no source deletion until both owner imports pass review and every migrated row has a
destination commit/hash.

### Phase 3 — parallel Cardano Bean tree cleanup

After the owner-import barrier, use separate Cardano Bean worktrees:

| Subagent | Exclusive write scope |
|---|---|
| `bean-lode-sanitize` | Sanitize retained `lode/**` in place — strip owner names, hosts, products |
| `bean-link-rewrite` | Source and test comments referencing `lode/` paths that MOVED |
| `bean-policy` | Positive tree/module/artifact manifests and policy scripts |
| `bean-root-docs` | README, AGENTS, CLAUDE, USAGE, security/governance documents |
| `bean-architecture-cleanup` | Downstream architecture TSV replacement |
| `bean-ignore-secret-policy` | Committed ignore policy and secret/path checks |
| `bean-delete-owner-docs` | Delete only owner-owned `lode/**` and `ops/**`, after import proof |
| `bean-doc-review` | Read-only review of the combined candidate |

429 tracked files contained `lode/` references at the audit snapshot. **Most of those links remain
valid**, because the documents they point at stay. Only links to material that actually moved need
rewriting — resolve each against the approved manifest rather than rewriting on sight.

For a link whose target moved:

- Make the comment self-contained, or point it at a retained Cardano Bean document.
- Never link Cardano Bean code to a Bean Ops or Kalxas file.

Separately, and across all retained text: remove owner-product references from comments,
diagnostics, and error messages, even where the surrounding link is still valid.

Pay special attention to:

- Source Javadocs.
- Regression test descriptions.
- Error messages that tell users to read a `lode` runbook.
- `scripts/tech-debt-check.sh`.
- `scripts/bench-compare.sh`.
- `scripts/make-dist-cross.sh`.
- CDDL source comments.
- `.gitleaksignore*`.

Barrier: the candidate must contain no Kalxas or Bean Ops material, no references to either owner or
their products, no `ops/`, and no obsolete split inventories. `lode/` itself remains, holding
node-only content.

### Phase 3.5 — parallel public security and release hardening

Run these lanes after the naming/document branches merge, because they touch retained public source.
They may run concurrently with each other when their write scopes do not overlap. Complete them
before constructing the final fresh root.

| Subagent | Exclusive scope | Required result |
|---|---|---|
| `public-key-io-hardening` | `node-app` producer key loading, `consensus` Leios operator-key loading, and retained node-diffusion authentication secret handling | bounded strict byte parsing, exact envelope roles/types, no immutable secret strings, owned/wiped buffers, defensive array access, explicit lifetime cleanup, positive/negative/limit tests |
| `public-storage-durability` | snapshot signer-key persistence | implementation and tests that match the durability claim: file data forced before rename, atomic replacement required or an explicit fail-closed result, and containing-directory metadata forced where supported |
| `public-prototype-marker-review` | all retained `FIXME`, `CLAUDE`, freeze-adaptation, demo-hack, and tuning markers | each marker is removed by a verified fix or converted to a public, source-grounded limitation with an acceptance test; no agent-addressed marker remains |
| `public-release-metadata` | root docs, POM/SCM metadata, CI policy, readiness labels, and transition codes | no stale/self-referential artifact tuple, no personal or private repository URL, no unexplained private transition code, self-contained public terminology, fail-closed publication targets, and local verification commands CI can run without secrets |

The key-I/O lane must address three verified release blockers if their source remains in the public
boundary:

1. `node-app/.../forge/PoolKeys.java` must not read signing-key envelopes into immutable strings.
   Use one bounded owned byte buffer, strict duplicate/unknown/trailing rejection, exact KES/VRF
   envelope types, correct CBOR arity/length checks, complete wiping on success and every failure,
   and defensive/lifetime-safe key arrays.
2. `node-diffusion/.../RelayEgressAuth.java` must not read an authentication secret with
   `Files.readString(...).trim()` or keep secret clones without a reliable wipe point. If the
   retained node protocol needs this seam, use bounded bytes and an explicit close/with-secret
   lifetime. If the seam belongs wholly to the removed application, migrate it and delete it rather
   than cosmetically renaming it.
3. `consensus/.../LeiosOperatorBlsKey.java` must not read a secret envelope into an immutable
   `String`, retain unwiped encoded/CBOR/scalar copies, accept unbounded input, or follow a symlink at
   an operator-key boundary. The Bean Ops pool-registration helpers now call this public loader, so
   the downstream rebind must not accept the final tuple until this loader has bounded strict UTF-8
   and envelope parsing, exact role/type checks, regular non-symlink file handling, one clear owner
   for each secret buffer, and wiping on success and every failure. Add positive, malformed,
   oversized, wrong-role, symlink, and lifetime tests before changing the implementation.

The durability lane must verify `MithrilSignerKeyStore` against its stated atomic-write and `fsync`
contract. A plain `Files.write` followed by `Files.move`, or a silent non-atomic fallback, does not
prove that contract. Add fault-oriented tests at the smallest available filesystem seam before the
fix.

The marker lane must include the known `FIXME: REMOVE THIS`, `CLAUDE: adapt on freeze`, `CLAUDE:
tune`, and Dijkstra CDDL-freeze markers. Do not delete a marker without resolving the condition it
describes or recording a precise supported limitation in public language.

The metadata lane must remove the stale artifact tuple from `README.md`: a commit cannot contain
its own final source SHA. Store the accepted tuple only in the restricted evidence repository and
the downstream consumer pins after the source commit exists. Do not guess the future public remote
or legal notice assembly. Remove incorrect personal SCM/POM coordinates and keep publication
fail-closed until the owner supplies the final public repository and notice data. Preserve
`READY_ZW3RK_NODE_ONLY` and `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY` as the two distinct readiness
claims.

Every bug fix in this phase is TDD: add the failing and correct cases before or with the fix. Do not
change an existing assertion to accept broken behavior. Run focused suites first, then bounded full
checks at one Gradle worker after all lanes merge.

#### Verified execution-time gates added 2026-08-14

The implementation review found six additional release gates. Treat them as mandatory, even if an
older task list or review does not mention them.

1. Run fixture-provenance Git reads with replacement objects disabled. Add two independent
   regressions with a real `refs/replace` attack and with `GIT_NO_REPLACE_OBJECTS` genuinely unset:
   one must prove that a replacement cannot substitute Apache license evidence for a non-Apache
   victim, and one must prove that replacement FILE and TREE bytes cannot satisfy the downstream
   fixture manifest. Setting `GIT_NO_REPLACE_OBJECTS=0` is not a valid attack on current Git because
   any set value disables replacements.
2. Validate every retained explicit `lode/*.md` path and every non-generic bare Markdown basename
   found in tracked source. A bare basename must resolve to exactly one tracked regular non-symlink
   file. A Lode target must also have the exact `public-node:tracked-source` manifest class and
   provenance. Reject malformed paths, invalid UTF-8, symlinked sources and targets, invalid manifest
   hashes, missing or malformed manifest rows, ambiguous basenames, and stale extensionless evidence
   stems. `make lode-reference-check` must also run `lode/check-public-node-manifest.sh`.
3. Keep every external compatibility probe disabled by default. In particular,
   `LeiosTestnetIT` must require the exact explicit property
   `cardano.bean.leios.testnet.enabled=true`; the default test run must record a skip and must not
   open a network connection. Never opt in during local release verification.
4. `git verify-commit --raw` currently reports `GOODSIG` and `VALIDSIG` for local work, but the
   configured key expired on 2023-06-01 while the commits are dated 2026. Do not access, change, or
   infer credentials. Record this as a release-provenance blocker until the owner configures a
   currently valid zw3rk signing key or explicitly accepts a documented alternative. Do not describe
   an expired-key commit as release-ready merely because `%G?` reports `G`.
5. Make public code and tests self-contained. The retained `CLAUDE.md` is a 40-line repository
   boundary document; it does not contain the historical “Synthesize soaks,” “Synthetic ground
   truth,” byte-array, CBOR, era, mutable-state, or M5 sections still cited by old comments. Remove
   every `CLAUDE.md` citation from code and tests, including citations whose invariant remains valid,
   and state the actual invariant directly. Permit the root `AGENTS.md` instruction and exact
   checker/harness fixtures only. Add a fail-closed scanner regression. Remove unsupported
   `~30-slot` and `402/402` claims unless a retained public source grounds them.
6. Treat JUnit XML as bounded hostile input. Open without following symlinks, bind all checks and
   reads to that descriptor, enforce the 16 MiB per-file, 32 MiB aggregate, and 4,096-report budgets,
   require strict UTF-8, and reject DTD and entity declarations before XML parsing. Add tests for a
   small internal-entity expansion, a benign DTD, alternate encodings, source inode replacement,
   exact size/count boundaries, and late invalid inputs. A file-size budget is not sufficient when a
   small entity definition can expand to much larger parsed memory.

### Phase 4 — serial public-history construction

Do not rewrite the old repository in place.

1. Export the approved sanitized tree.
2. Create a new empty repository with `master`.
3. Import the approved tree as one signed root commit using the zw3rk author identity. Verify
   `%G? = G` before accepting it.
4. Do not graft the old history.
5. Do not copy old branches.
6. Do not copy old tags.
7. Do not copy notes, replace refs, stashes, reflogs, worktrees, or `.git`.
8. Replay later fixes only when individually reviewed for public content and commit-message safety.
9. Keep the old repository as the restricted provenance archive.
10. Use a new remote when publication is authorized.

Build the final repository once from the settled tree. Do not create drafts or temporary commits in
the final repository: deleted draft blobs would remain as unreachable objects and fail the history
gate. If any post-root change is required, discard that local candidate and construct a new final
repository from the newly settled transition tree.

The split commit `ee45c36b15502404a5ef161d9139045319667c2d` is not a safe root. It retains
5,367 earlier commits as ancestors.

All old signed tags must remain private. Rewriting them would invalidate their signatures, and their
messages contain operational content. Create new signed release tags only after final verification.

### Phase 5 — parallel downstream rebind

This phase must wait for the final sanitized Bean commit and its complete artifact tuple.

The tuple must include:

- Sanitized source SHA.
- Public version.
- Maven repository URI or repository identity.
- Artifact ledger SHA-256.
- Repository-tree SHA-256.

#### Bean Ops rebind

Update:

- Bean Ops `README.md`.
- Bean Ops `Makefile`.
- Direct-consumer Gradle lockfiles.
- `config/architecture/phase2-bitgong-owner-artifacts.sha256`.

Add enforcement for the producer source SHA and repository-tree SHA. The current Makefile enforces
the version and ledger hash but not the complete tuple.

Add self-documenting Make targets for lock and owner-output manifest regeneration. Do not leave
these as undocumented ad hoc Gradle commands.

#### Kalxas rebind

Update:

- Kalxas `README.md`.
- Kalxas `Makefile`.
- Direct-consumer Gradle lockfiles.
- `config/kalxas-owner-artifacts.sha256`.

Resolve stale readiness statements in Kalxas `.github/workflows/ci.yml` and
`settings.gradle.kts`.

Add supported Make targets for lock and owner-output manifest regeneration.

Bean Ops and Kalxas rebinding can run concurrently once the producer tuple is immutable.

### Phase 6 — read-only monitoring handoff

Do this only after the public candidate, final artifact tuple, both downstream cold rebinds, archive
dispositions, independent reviews, and signing-provenance decision are complete.

- Preserve exactly one existing read-only mainnet watcher. Do not restart the node or change the
  service.
- Start exactly one read-only Leios watcher only if none exists. It may read the existing remote log
  with bounded `ssh`, `tail`, and `grep`; it must not submit, deploy, restart, modify files, or use
  credentials beyond the already configured read-only connection.
- Audit the process table before and after the handoff. Duplicate watchers are a failure.
- A watcher is post-completion observation. Its existence is not evidence that release gates passed.

## Validation gates

### Manifest gate

Require:

- Every source file has one final disposition.
- Every exact migration has matching SHA-256.
- Every rewritten migration has an attached reviewed diff.
- Every split document identifies source sections and all derivatives.
- Every destination row records its destination commit and blob.
- Every `S2` item has an operational review.
- Every possible `S3` item has a security disposition.
- No migrated source is deleted before this gate passes.

### Owner documentation gate

In each owner repository:

- No broken relative links.
- Required frontmatter is valid.
- No references point to the old Cardano Bean `lode/`.
- No absolute local source paths are introduced.
- No raw keys, credentials, databases, captures, or live state are committed.
- No duplicate conflicting document exists.
- `git diff --check` passes.
- `git status --short` is clean after commit.
- `make policy-check` passes.

Add a self-documenting `docs-check` Make target if no equivalent exists.

### Public tree zero-residue gate

From the sanitized Cardano Bean candidate:

```sh
git ls-files | rg -i \
  '(^|/)(ops|bean-wallet|bean-index|bean-commons|relay-app|relay-runtime|sentry[a-z-]*|kalxas[a-z-]*|dex-pending|node-ops[a-z-]*|tx-fuzzer|presentation_expose)(/|$)'
```

**The bare stems are not sufficient — verified 2026-08-13.** `node-ops` alone matches ZERO paths because
the real projects are `node-ops-forge`, `node-ops-tools`, and `node-ops-perf` (101 files in history).
The same applies to `sentry-protocol`, `sentry-ingest`, and `kalxas-chain-model`. A gate written with
bare stems passes while residue remains, which is the worst possible failure for a publication check.
Re-derive this pattern from the actual historical path set (`git log --all --format= --name-only |
sort -u`) rather than trusting this list.

Expected: no result, except any separately reviewed legitimate Cardano protocol term that is not a
path to a moved project.

**`lode/` is deliberately absent from that pattern — it stays.** Instead assert that every retained
`lode/` file is node-only and carries a manifest row with disposition `public-bean`:

```sh
git ls-files 'lode/**' | sort > /tmp/retained.txt
# every retained path must appear in the manifest as public-bean
```

Expected: no retained path missing from the manifest, and no retained path dispositioned to an owner.

Check content, not only paths:

```sh
git grep -n -I -i -E \
  'kalxas|bean[- ]?wallet|bean[- ]?index|sentry|clickhouse|analytics|relay[- ]?swarm|relay-fly|darwin-?2|zw3rk|bitgongjakso|pool[- ]?tool|musashi|kleioscan|crimsonpool|BEAN[0-9]+|fly\.io|(^|[^[:alnum:]])6pn([^[:alnum:]]|$)'
```

Expected: no unapproved result.

The operational-identity terms in that gate are required by evidence found during implementation,
not by a generic brand ban. The public candidate contained private pool labels (`BEAN1` through
`BEAN10`), a named owner Leios network, owner explorer/pool identities, and an owner tip-event
integration in source comments, test names, configuration keys, diagnostics, and fixtures. Retain
the protocol bytes and regression property under neutral names. Remove the deployment identity and
live provenance. Legitimate Cardano relay protocol types and independently sourced public-chain
oracles remain subject to section-level review rather than a blind term deletion.

Check references to material that MOVED (not to `lode/` as such, which stays):

```sh
git grep -n -I -E 'ops/darwin-2|bean-supported-api.tsv|network-provider-migration.tsv'
```

Expected: no result.

```sh
# every ABSOLUTE lode/ link must resolve to a file that still exists
git grep -ohE 'lode/[A-Za-z0-9._/-]+' | sort -u | while read -r p; do
  [ -e "$p" ] || echo "DANGLING(abs): $p"
done
```

**That check alone is insufficient — measured 2026-08-13.** No Markdown link in this repository uses
an absolute `lode/…` target; they are ALL relative. There are **741 relative links, of which 100 are
already dangling today**. The grep above cannot see any of them. A path-relative second pass is
mandatory:

```sh
# resolve every relative markdown link against its own file's directory
git ls-files '*.md' | while read -r f; do
  d=$(dirname "$f")
  grep -ohE '\]\([^)#][^)]*\)' "$f" 2>/dev/null |
    sed 's/^](//;s/)$//;s/#.*//' |
    while read -r l; do
      case "$l" in http*|mailto:*|'') continue;; esac
      [ -e "$d/$l" ] || echo "DANGLING(rel): $f -> $l"
    done
done
```

**206 references are already dangling before this migration starts**, across 80 distinct targets —
every traced one deleted by `ee45c36b1`, which removed documents and left every inbound link behind.
`lode/research/fuzzing/` has zero tracked files but 25 inbound references. Fix these as part of the
work; do not treat a pre-existing dangling link as out of scope, because the gate cannot distinguish
one you created from one you inherited.

Two live defects of this class to fix regardless of routing: `scripts/make-dist-cross.sh:52` and
`:91` both point at deleted runbooks, and **`:91` prints the broken path into user-facing output**.
**Both fixed 2026-08-18.** `:91` was inside the heredoc written into the shipped bundle README, so it
printed a nonexistent path to whoever unzipped the bundle; the guidance (`set -Xmx explicitly`) is now
stated inline instead of delegated to a missing document.

**Measured state, 2026-08-18.** Distinguish the two classes, because only one is a defect:

| class | count | status |
|---|---|---|
| broken **relative markdown links** (`[x](../y.md)`) | **0** across 304 tracked `.md` files | clean — keep it there |
| bare `lode/…` path mentions that no longer resolve | 63 distinct targets | backlog, see below |

Of the bare mentions, **1** could reach output (an integration-test skip message, fixed) and **97 are
javadoc/comment provenance** across 84 source files. Those are **not** dead information: the targets
survive in the migration archive (checked: `live-performance-framework.md`, `adoption-latency.md`,
`uplc-attack-surface.md`, `enforcement-flips.md` all resolve under
`bean-migration-archive/worktrees/`). They are stale *pointers* to relocated documents.

So the remaining backlog is a routing decision, not a repair: either repoint the citations at wherever
each document finally lands, or drop the paths and keep the prose. Doing it before the destinations are
final would mean editing 84 source files twice. Deferred deliberately; the relative-link gate above
stays green in the meantime and is the one that must not regress.

Do not treat legitimate Cardano relay data types as owner-product residue.

Run:

```sh
nix develop -c make policy-check
git diff --check
```

Run full tests through bounded Nix/Make commands after the document and policy changes settle.

### Public history gate

Run from a fresh clone of the new-root repository:

```sh
git show-ref
git rev-list --max-parents=0 --all
git fsck --full --no-dangling --no-progress
git fsck --full --unreachable --no-reflogs --no-progress
```

Expected:

- One intentional root.
- Only approved branches and new public tags.
- No unreachable objects.

Check refs and messages:

```sh
git for-each-ref --format='%(refname) %(contents)' |
  rg -i 'kalxas|wallet|bean[-_/]?index|sentry|clickhouse|swarm|darwin|zw3rk|pool[- ]?tool|musashi|kleioscan|crimsonpool|BEAN[0-9]+|deploy|backup'

git log --all --format='%H%x00%B%x00' |
  rg -a -i 'kalxas|wallet|bean[- ]?index|sentry|clickhouse|analytics|swarm|darwin-?2|zw3rk|pool[- ]?tool|musashi|kleioscan|crimsonpool|BEAN[0-9]+|deploy'
```

Expected: no result.

Check all historical paths and sensitive file types:

```sh
git log --all --format= --name-only |
  sed '/^$/d' |
  sort -u |
  rg -i '(^|/)(bean-wallet|bean-index|bean-commons|cloud|relay-runtime|relay-app|sentry[a-z-]*|kalxas[a-z-]*|dex-pending|node-ops[a-z-]*|tx-fuzzer|presentation_expose)(/|$)|\.skey$|\.(jar|zip|pcap|hprof|jfr)$'
```

Expected: no unexplained result. Use the widened stems for the reason given above.

**Why a history rewrite cannot substitute for a fresh root — measured 2026-08-13, not asserted:**

- 19,733 history-only blobs. 4,961 sit at 1,474 owner paths and share **zero** blobs with HEAD.
- Of the 14,772 history-only blobs at **non-owner** paths, **6,020 (41%) contain owner terms**, spread
  across 1,071 retained paths — 587 under `lode/`, but also 89 in `node-app/`, 41 in `ledger-conway/`,
  and more in `consensus/`, `storage/`, `network-protocols/`. **A path-based `filter-repo` leaves every
  one of them.**
- **1,132 of 5,932 commit messages** contain owner terms. Rewriting them invalidates all 229 signatures.
- All **229 tags are annotated, PGP-signed, and operational**; 102 tag *names alone* leak host identity
  (`darwin2-ops-*`). Four paths exist on no branch at all, reachable only from one tag.

Each of those independently forces the fresh root. Do not attempt a filter-based rewrite.

Check that every object is reachable:

```sh
comm -23 \
  <(git cat-file --batch-all-objects --batch-check='%(objectname)' | sort -u) \
  <(git rev-list --objects --all | awk '{print $1}' | sort -u)
```

Expected: no output.

Run a pinned full-history secret scan and require zero unexplained findings.

### Downstream consumer gates

Use a verified local Maven repository and a fresh, previously nonexistent Gradle home for each
strict check.

Bean Ops:

```sh
make policy-check
make cut-cold-check
make build
make check
make verify-owner-artifacts
git diff --check
git status --short
```

Kalxas:

```sh
make policy-check
make nixos-module-check
make cut-cold-check
make build
make check
make verify-owner-artifacts
git diff --check
git status --short
```

Use a new `GRADLE_USER_HOME` for each cold proof. Keep Gradle at `--max-workers=1`. Put a
wall-clock timeout around each full build.

## Required commits and deliverables

Use small semantic commits rather than one repository-wide migration commit.

Suggested Bean Ops grouping:

- `docs(migration): import Bean operations knowledge`
- `docs(migration): split mixed Cardano Bean handoffs`
- `ops(darwin-2): reconcile migrated supervisor guidance`
- `build(docs): validate owner documentation`

Suggested Kalxas grouping:

- `docs(migration): import Kalxas knowledge`
- `docs(migration): preserve sanitized operational findings`
- `docs(migration): split mixed Cardano Bean reviews`
- `build(docs): validate owner documentation`

Suggested private Cardano Bean cleanup grouping:

- `docs(public): add sanitized node design documentation`
- `docs(boundary): rewrite public repository guidance`
- `refactor(boundary): remove owner documentation and operations`
- `refactor(docs): replace internal lode references`
- `build(policy): enforce positive public source boundary`
- `security(policy): remove stale evidence allowlists`

The final new-root repository should have:

- One reviewed initial public-tree commit.
- Subsequent public-only fixes if necessary.
- No release tag until legal and release verification pass.

Deliver:

1. Frozen source and destination SHA record.
2. Restricted source archive and digest.
3. Complete private migration manifest.
4. Backlink and split-document map.
5. Bean Ops migration branch and verification record.
6. Kalxas migration branch and verification record.
7. Sanitized Cardano Bean export.
8. Fresh-root public repository candidate.
9. Zero-residue and history-scan report.
10. Final Bean artifact tuple.
11. Bean Ops cold-consumer proof.
12. Kalxas cold-consumer proof.
13. List of archive-only or dropped material.
14. Bean Pool Ops donor decision, frozen-bundle provenance, zero-pending disposition report, and
    Bean Ops capability-migration proof.

## Completion criteria

The work is complete when:

- All relevant Bean Ops and Kalxas knowledge is preserved in the correct owner repository.
- Mixed documents have owner-specific derivatives.
- Raw and sensitive evidence is kept out of destination Git repositories.
- Every source document has a recorded disposition.
- `ops/` is absent from Cardano Bean, and no Kalxas or Bean Ops material remains anywhere in it.
- `lode/` is retained, contains only node material, and every retained file has a `public-bean`
  manifest row.
- No `lode/` link dangles; links to moved material are rewritten or made self-contained.
- Cardano Bean contains no removed owner or product names, in documents, source comments,
  diagnostics, or error messages.
- Owner repositories contain no sibling-source or absolute-path dependency.
- The public repository has a fresh root and no inherited tags or private objects.
- Both owner repositories consume only the final immutable public Bean artifact tuple.
- All repository policy, documentation, build, test, history, and secret gates pass.
- The signing-provenance decision is explicit; an expired-key warning is not silently accepted.
- Exactly one read-only mainnet watcher and exactly one read-only Leios watcher remain after the
  post-completion monitoring handoff.
- Nothing has been pushed or published without separate authority.
