# Contributing to cardano-bean

Thank you for helping. This file covers what belongs in this repository, how to commit, which
checks to run, and how the build resolves dependencies. To build and test, see
[docs/building.md](docs/building.md).

## What belongs here

This repository holds one thing: the Bean node and the libraries it is built from. That means the
CBOR codecs, cryptography, the Byron, Conway and Dijkstra ledgers, Plutus, consensus, the network
protocols and multiplexer, chain storage, diagnostics, the observability interface, the node
application, and the benchmarks and test fixtures that verify them.

The Gradle projects are exactly: `bean-platform`, `benchmark`, `cbor`, `consensus`, `crypto`,
`crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`, `ledger-dijkstra`, `network-mux`,
`network-protocols`, `node-app`, `node-diagnostics`, `node-diffusion`, `node-observability-api`,
`plutus-uplc`, `storage` and `testkit`. Add a project only when it is part of this node. Other tools
(operator scripts, relay fleets, dashboards, wallets) belong in their own repositories.

Never commit keys, wallets, chain databases, network captures, raw evidence, node state, build
output or secrets. `/keys/`, `/wallet/`, `*.skey`, `/db/`, `*.log` and similar paths are in
`.gitignore`; gitleaks scans the staged diff at commit time and the tree in `make policy-check`.

## Rules for changes

- **Do not weaken a semantic check to make a test pass.** Protocol, consensus, ledger, rollback
  and chain-sync checks define what a valid chain is. Fix the code, or fix a broken fixture, mock
  or path, but do not loosen an assertion. If you think the rule itself is wrong, open an issue.
- **Every bug fix comes with a regression test** that fails before the fix and passes after it.
- **Keep the docs current.** A new or changed flag goes into [USAGE.md](USAGE.md). A new
  `cardano.bean.*` system property goes into `lode/research/multi-network/system-properties.md`;
  `make config-key-docs-check` fails when the number of undocumented keys grows.
- **New default-off behaviour stays off** until real data shows it agrees with the existing path
  (count first, then flip).
- **Format only the files you change.** Do not run a formatter over the whole tree. The dev shell
  has `google-java-format`. Check that no unrelated file changed before you commit.
- Every Java and Kotlin file starts with the Apache-2.0 header in `config/license-header.txt`.

## Branches and commits

- Work on a feature branch, preferably in its own worktree (`git worktree add`). `master` is the
  integration branch: it only moves by fast-forward from a reviewed branch. The pre-commit hook
  refuses a commit on `master`.
- Sign every commit (`git commit -S`, with a GPG or SSH signing key). Commit from the dev shell so
  the hooks find gitleaks:

  ```sh
  nix develop -c git commit -S
  ```

- Do not add attribution trailers. The commit-msg hook refuses `Co-authored-by:`,
  `Signed-off-by:` and "Generated with/by" lines, and `scripts/check-commit-trailers.sh` checks the
  history.
- Install the hooks once per clone, and check that the push gate is armed:

  ```sh
  make install-hooks
  make push-gate-check
  ```

## Checks to run

| When you change | Run |
|---|---|
| any code | the affected module's tests, for example `nix develop -c gradle :ledger-conway:test` |
| code shared by many modules, or before a merge | `nix develop -c make check`, and `make integration-check` when the integration suites are affected |
| scripts, build files, notices, the module list, dependencies, `.github/` | `nix develop -c make policy-check` |
| the conformance catalogue | `make conformance-check` (and `make conformance-index` to regenerate) |

`make policy-check` runs the boundary checks: the distribution closure, the diagnostics API
boundary, licence headers, native access, the secret scan and the conformance index. On success
it prints two lines, `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY` and `READY_ZW3RK_NODE_ONLY`. Those
lines mean the checks passed, nothing more.

CI builds and tests. It never publishes. Publishing a release, deploying, and the `publish`,
`release`, `deploy` and `materialize` make targets (blocked on purpose) are manual maintainer
steps.

## How the build resolves dependencies

### Ordinary builds

All Bean modules are projects in this tree, so a normal build resolves no `com.zw3rk.bean`
artifact from outside and needs no extra environment:

```sh
env -u ZW3RK_ARTIFACT_REPOSITORY_URI \
  -u ZW3RK_ARTIFACT_VERSION \
  -u ZW3RK_ARTIFACT_LEDGER_SHA256 \
  nix develop -c gradle :cbor:compileJava
```

Third-party dependencies are pinned. Gradle checks each one against
`gradle/verification-metadata.xml`, and each module has a `gradle.lockfile`. When you add or
upgrade a dependency, update the lockfile, the verification metadata and
[legal/THIRD-PARTY-NOTICES.md](legal/THIRD-PARTY-NOTICES.md) in the same commit. Distribution
staging fails when a shipped component has no notice entry.

### Builds that consume a published Bean artifact

If a build does resolve an external `com.zw3rk.bean` artifact, the repository settings
(`gradle/zw3rk-cut-repository.settings.gradle.kts`) require three environment variables, and check
them when the artifact is resolved:

| Variable | Value |
|---|---|
| `ZW3RK_ARTIFACT_REPOSITORY_URI` | a local `file:` URI of an existing directory holding the staged artifacts |
| `ZW3RK_ARTIFACT_VERSION` | the exact version, `0.1.0-cut.<first 12 hex of the commit>` |
| `ZW3RK_ARTIFACT_LEDGER_SHA256` | the SHA-256 of the producer's checksum ledger (64 hex) |

The version names the exact commit the artifacts were built from (`exactZw3rkArtifactVersion` in
`build.gradle.kts`). That is why no accepted version, repository and ledger digest is written in
this repository: a commit cannot name its own hash, and any value written here would be stale by
the next commit. The record of an accepted build is kept outside this tree, and each downstream
consumer pins the exact version and ledger digest it was accepted against in its own build. To
reproduce an accepted build locally, set the three variables from that record.

### The external-consumer fixture

`architecture-tests/external-consumer-node-diagnostics` is a standalone Gradle project, not part
of the root build. It compiles against the staged `node-diagnostics` artifact alone and checks that
the artifact leaks no compile dependency. Run it with `--project-dir` and both
`-Pzw3rkCutRepository` and `-Pzw3rkCutVersion`; it fails when either is missing.
`scripts/run-external-consumer-node-diagnostics.sh` wraps this.

### The cold-cache proof

`make cut-cold-check` proves that the build and every test pass from an empty Gradle cache with
strict dependency verification. It needs the three variables above, plus a `GRADLE_USER_HOME` that
is an absolute path to a directory that does not exist yet:

```sh
GRADLE_USER_HOME=/tmp/bean-cold-$(date +%s) \
ZW3RK_ARTIFACT_REPOSITORY_URI=file:///abs/path/to/staged-repository \
ZW3RK_ARTIFACT_VERSION=0.1.0-cut.<12 hex> \
ZW3RK_ARTIFACT_LEDGER_SHA256=<64 hex> \
  nix develop -c make cut-cold-check
```

It runs `make policy-check` first, then a clean `gradle check` with `--refresh-dependencies`,
`--no-build-cache` and `--dependency-verification strict`.

## Licence

By contributing you agree that your contribution is licensed under the
[Apache License, Version 2.0](LICENSE), the licence of this repository. See [NOTICE](NOTICE).
