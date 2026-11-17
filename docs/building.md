# Building and testing Bean

## The dev shell

Everything builds inside the Nix dev shell. It provides Temurin JDK 25, Gradle 9, the native
crypto libraries (libsodium with VRF, blst, libsecp256k1), gitleaks, google-java-format, jq and
Python. You need Nix with flakes enabled.

```sh
nix develop                         # interactive shell
nix develop -c <command>            # one command inside the shell
```

The shell sets `JAVA_HOME` and the library search path, and exports `CARDANO_BEAN_LIBSODIUM`,
`CARDANO_BEAN_LIBBLST` and `CARDANO_BEAN_LIBSECP256K1` (the library directories the distribution
script copies). Outside the shell the node cannot load its native libraries.

## Build

```sh
nix develop -c gradle :node-app:installDist
```

The jars land in `node-app/build/install/node-app/lib/`. To stamp them with the commit they were
built from (otherwise they say `0.0.0-unpublished`), pass the exact HEAD commit:

```sh
nix develop -c gradle :node-app:installDist -PbeanCutSha=$(git rev-parse HEAD)
```

Run the node from a checkout without packaging it:

```sh
nix develop -c gradle :node-app:fullNode -PnodeArgs="--network preview --socket $PWD/db/preview/node.socket"
```

`-PnodeArgs` is split on spaces, and the task runs in `node-app/`, so use absolute paths.

## Modules

| Module | Holds |
|---|---|
| `cbor` | CBOR codec |
| `crypto`, `crypto-ffi-sodium` | Ed25519, VRF, KES, BLS, hashing; the libsodium binding |
| `ledger-byron`, `ledger-conway`, `ledger-dijkstra` | the ledger rules per era |
| `plutus-uplc` | the UPLC evaluator and cost models |
| `consensus` | Ouroboros Praos: leader checks, header validation, nonces |
| `network-mux`, `network-protocols` | the multiplexer and the N2N/N2C mini-protocols |
| `storage` | the chain database and the UTxO store |
| `node-diffusion`, `node-app` | peer handling, diffusion and the node application |
| `node-diagnostics`, `node-observability-api` | diagnostics and the observability interface |
| `bean-platform`, `testkit`, `benchmark` | the dependency platform, test support and benchmarks |

## Tests

Gradle has three test suites:

| Suite | Gradle task | Make target |
|---|---|---|
| unit | `test` | `make check` |
| property (jqwik) | `propertyTest` | `make check` |
| integration | `integrationTest` (in `ledger-conway`, `network-protocols`, `node-app`) | `make integration-check` |

```sh
nix develop -c make check               # unit + property tests, every module, forced rerun
nix develop -c make integration-check   # the integration suites
nix develop -c gradle :ledger-conway:test --tests '*Utxo*'   # one module, a filter
```

`make check` and `make integration-check` rerun every test and then read the JUnit XML. They fail
unless the XML shows that tests actually ran, and they fail on a skipped test that is not listed
with its reason in `config/architecture/junit-permitted-skips.txt`. `make test-report` prints what
the XML says ran.

The integration tests that dial a live public network (Preview, the Leios testnet, a local devnet,
public DNS) are opt-in, because they assert on a third party's current state. `make integration-check`
skips them; `make integration-check-live` (or `BEAN_IT_LIVE=1`, or
`-Dcardano.bean.it.live=true`) runs them, and they still skip if the endpoint is unreachable.

Many integration suites need inputs this repository does not contain (recorded chain data, local
snapshots). Those suites skip with a declared reason when the input is missing.

## Make targets

`make help` lists them all. The main ones:

| Target | What it does |
|---|---|
| `build` | Gradle `build` with strict dependency verification |
| `check` | unit and property tests, with the JUnit evidence check |
| `integration-check` | the integration suites, with the same check; hermetic, live-network tests are skipped |
| `integration-check-live` | `integration-check` with `BEAN_IT_LIVE=1`: also runs the live-network tests (Preview, Leios testnet, devnet) |
| `policy-check` | the repository boundary checks: closure, notices, licence headers, native access, secret scan, conformance index |
| `secret-scan` | gitleaks over the tracked tree |
| `install-hooks` | link the committed git hooks into `.git/hooks` |
| `conformance-check` | the conformance index is fresh and its vectors parse |
| `cbor-dataset-fetch`, `cbor-dataset-check` | fetch the pinned CBOR corpus, run the decoders against it |
| `ndc-fetch`, `ndc-reports` | fetch the node-diversity-conformance inputs, write the reports to `build/reports/ndc/` |
| `ndc-turbo` | the UPLC turbo benchmark (opt-in, long) |
| `forge-bench` | the budgeted forge benchmark (10,000-transaction mempool) |
| `catch-up-parity` | settled catch-up vs the normal follower on a real span (see [turbo-sync.md](turbo-sync.md)) |
| `leios-key-cert` | print a pool's Leios voting-key registration certificate |
| `cut-cold-check` | the strict empty-cache dependency and test proof (see [CONTRIBUTING.md](../CONTRIBUTING.md)) |

Targets that use the network say so in `make help` (`NETWORK`). `publish`, `release`, `deploy` and
`materialize` are blocked on purpose.

## Build a distribution

A distribution is portable: it runs on a system-installed Java 25 (no JDK inside) and its native
libraries are built without Nix, from the pinned source archives in
`config/natives/native-sources.tsv`, so they need only the OS base libraries.

1. Build the natives for a platform, on a stock toolchain (not inside `nix develop`; autoconf,
   automake and libtool from the OS):

   ```sh
   scripts/build-portable-natives.sh --platform darwin-aarch64 --output ../bean-natives
   ```

   `linux-*` builds natively on Linux (on Ubuntu 22.04 for the glibc 2.35 baseline),
   `darwin-aarch64` on macOS (deployment target 11.0, `@rpath` install names), `windows-x86_64`
   on Linux with the MinGW-w64 cross compiler.
2. Stage the package (jars, those natives, the launcher, `LICENSE`, `NOTICE`,
   `THIRD-PARTY-NOTICES.md`); the platform is the natives' platform:

   ```sh
   nix develop -c scripts/stage-local-node-distribution.sh \
     --source-sha "$(git rev-parse HEAD)" --output ../bean-dist --natives ../bean-natives
   ```

   `--jars <installDist lib dir>` takes prebuilt jars of the same commit and version instead of
   running Gradle (CI builds the jars once and assembles every platform from them).
3. `scripts/check-distribution-portable.sh <unpacked dir>` fails on any `/nix/store` reference and
   on a native dependency outside the OS base libraries; staging runs it too.

`.github/workflows/release-smoke.yml` does all of this per platform and then installs each package
on stock Ubuntu, Debian, macOS and Windows images with the OS's own Java 25.

Rules the script enforces:

- the tree is clean and `--source-sha` is the checked-out HEAD;
- `--output` is outside the repository and does not exist yet;
- the commit contains every fix listed in `scripts/required-fix-commits.txt`
  (`--allow-missing-live-fixes` overrides this for deliberate historical builds only).

The output directory holds:

| File | Content |
|---|---|
| `cardano-bean-node-<version>-<os>-<arch>.tar.gz` (`.zip` on Windows) | the distribution; deterministic (sorted, mtime 0 / 1980-01-01, uid/gid 0) |
| `sha256sums.tsv` | SHA-256 of the files below |
| `contents.sha256.tsv` | SHA-256 of every file inside the tarball |
| `provenance.properties` | source commit, tool versions, archive format |
| `sbom.cdx.json` | CycloneDX SBOM; every component declares a licence |

`<version>` is `0.1.0-cut.<first 12 hex of the commit>`, or the release tag without its leading `v`
(for example `0.1.0-alpha.1`) when the stager gets `--version` (the release workflow passes it on tag
pushes; it also passes `-PbeanVersion` to Gradle, so the jars are named `node-app-<version>.jar` too).
The verifier and extractor need the same `--version` to check such a distribution. Check a staged directory again with
`scripts/verify-local-node-distribution.sh --source-sha <commit> <dir>`, and unpack it with
`scripts/extract-local-node-distribution.sh --source-sha <commit> --repository <dir> --output <new dir>`.

The launcher runs the full node by default. `bin/cardano-bean native-smoke` checks that the native
libraries load; `bin/cardano-bean local-n2c` starts a local-only N2C test server; `query-tip`
reads a node's tip over its N2C socket; `mithril-download` downloads a Mithril snapshot.

## Licence and notices

- Every Java and Kotlin source carries the Apache-2.0 header from `config/license-header.txt`.
  `scripts/check-license-headers.sh` (part of `make policy-check`) fails on a missing header.
- A distribution must carry `LICENSE`, `NOTICE` and `THIRD-PARTY-NOTICES.md` at its root. Every jar
  of ours must carry the same `LICENSE` and `NOTICE` in `META-INF`, and every third-party jar and
  native library must have a `## Component:` entry (naming the native's source archive sha256) in
  [legal/THIRD-PARTY-NOTICES.md](../legal/THIRD-PARTY-NOTICES.md).
  `scripts/check-local-node-distribution-notices.sh --bundle <unpacked dir> [--sbom <file>]` checks
  this; staging runs it and fails without them. When you add or upgrade a dependency, add or update
  its entry.
