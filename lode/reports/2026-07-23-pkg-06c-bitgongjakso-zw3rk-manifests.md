---
type: Report
title: "PKG-06C — explicit Bitgongjakso and zw3rk source views"
date: 2026-07-23
status: provisional
---

# PKG-06C — explicit Bitgongjakso and zw3rk source views

## Decision

PKG-06C adds two independent, explicit views over the universal three-owner classifier:

- `config/architecture/bitgongjakso-extraction.paths` contains only definite
  `bitgongjakso-moved` sources and their destinations.
- `config/architecture/zw3rk-bean-retained.paths` contains only definite `zw3rk-retained`
  sources and their destinations.
- `config/architecture/kalxas-extraction.paths` remains the universal source classifier,
  including Kalxas, shared/generated, replacement, excluded, and unresolved paths.

All three files use the same nine-field grammar. The universal classifier is not used as an
implicit complement to construct either new view. The checker independently expands both views
and requires exact equality with the corresponding definite set in the universal classifier.

This result is deliberately provisional:

`NOT_D01B_NOT_CUT_AUTHORITY`

Neither the manifests, the checker, the root template, nor a successful final-mode check grants
D-01B source-cut authority. They do not copy, delete, publish, deploy, or change repository
remotes.

## Pinned input

The package was prepared from the literal leased base
`3039ecfce7ddad5468e5a39068316e8cb2010c1f`. The merged lease authority at assignment time was
`e87eac06f`; this worktree was intentionally not rebased or merged.

The universal manifest now classifies every `node-app/` and `benchmark/` tracked path literally.
The former broad mixed-root conditionals were removed. The literal rows resolve as follows:

| Root | Bitgongjakso | zw3rk | Conditional | Shared | Excluded |
|---|---:|---:|---:|---:|---:|
| `node-app/` | 46 | 790 | 142 | 4 | 4 |
| `benchmark/` | 13 | 9 | 2 | 0 | 0 |

The assignments are constrained by the LEAN-01A relay/follow dispositions and the LEAN-05A
entry-point inventory. In particular, full-node execution, active following, adoption, consensus,
mempool, and chain DB remain zw3rk. Wallet, transaction fuzzer, relay cloud/operations,
fork-oracle/passive analysis, and `NetworkForkMain` may not enter the zw3rk set. Remaining
conditionals name their authority, resolver/producing package, predicate, and deadline.

## Checker contract

`scripts/check-three-owner-extraction-manifests.sh` enforces:

- one committed Git tree as the source inventory, exact-once universal classification, and
  mutually exclusive definite Kalxas, Bitgongjakso, and zw3rk sets;
- no broad `node-app`, `scripts`, `lode`, or `cloud` classify tree rules;
- explicit-view equality, required paths, denied paths, and the disposition/authority matrix;
- source and destination paths, Git modes and object types in deterministic hashes;
- byte-safe diagnostics and destination uniqueness, including case-fold collisions across all
  three views and the root template;
- fail-closed rejection of nested build output, state, captures, wallets, keys, and secret-like
  names;
- deterministic, sorted unresolved-condition output; and
- `--require-final`, which additionally requires committed manifests/template inputs and zero
  unresolved conditionals.

Every success prints `STATUS provisional` and `AUTHORITY NOT_D01B_NOT_CUT_AUTHORITY`.
`--require-final` is a completeness gate, not cut authority.

## Provisional Bitgongjakso root

`config/architecture/bitgongjakso-root-template/` contains exactly 14 regular, non-executable
files:

1. `.gitignore`
2. `.github/workflows/ci.yml`
3. `AGENTS.md`
4. `CLAUDE.md`
5. `Makefile`
6. `README.md`
7. `build.gradle.kts`
8. `settings.gradle.kts`
9. `gradle.properties`
10. `buildSrc/build.gradle.kts`
11. `buildSrc/settings.gradle.kts`
12. `buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts`
13. `flake.nix`
14. `flake.lock`

This is a copy-materializable policy scaffold, not a buildable or publishable repository. Its
Makefile fails closed for build, check, publish, release, deploy, and materialize targets. Its
manual-only CI performs static policy checking with read-only contents permission, a pinned
checkout action, disabled credential persistence, and no product build, secrets, OIDC, package
permission, publish, release, or deploy behavior. Repository dependencies remain explicitly
unresolved rather than guessed.

## Verification

The package fixture suite covers the positive/provisional and clean-final cases plus unclassified
paths, overlaps, stale views, missing requirements, wrong authorities, forbidden broad roots,
incomplete conditional metadata, critical ownership inversions, exact and case-fold destination
collisions, root-template collisions, nested forbidden artifacts, control-byte diagnostics, Git
mode hash changes, and missing/extra/executable/symlink template files.

The final package validation must include:

- the pre-existing PKG-06F1 fixture and real-repository checker;
- the PKG-06C fixture and real-repository checker;
- an expected fail-closed `--require-final` result while conditionals remain;
- Bash syntax and ShellCheck;
- root-template YAML/static policy checks;
- the OKF/lode documentation gate;
- `git diff --check`; and
- exact allowlist and clean-worktree checks.

No product build is part of PKG-06C. The root template forbids one, and the package changes only
classification/control-plane artifacts.
