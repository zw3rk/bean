---
type: Report
title: "Publication residue review — owner material remaining in the tracked tree"
date: 2026-08-17
status: findings
audience: publication-migration coordinator and implementation subagents
publication: private-transition-only
base: review/adversarial-post-e39230ff2 @ 7a3d38258
---

# Publication residue review

> **Transition-only document.** It names private owner repositories, hosts, addresses, and
> credential-shaped values. Keep it in the restricted source repository. Do not carry it into the
> public Cardano Bean tree or history.

Scope: every **tracked** file at `7a3d38258`, measured against the zero-residue gates in
[cardano-bean-publication-doc-migration.md](../plan/cardano-bean-publication-doc-migration.md).
The migration has not run. Every gate in that plan that can fail today does fail.

## Headline

The one finding that is not merely residue: **the live pool signing keys under `keys/` are ignored
only by `.git/info/exclude`, which is local-only and does not survive into the fresh-root
repository.** See [S-1](#s-1-keys-are-ignored-only-by-a-local-only-exclude-file).

Everything else is bounded, enumerable removal work. Counts below are exact, not estimates.

| Gate (plan §Validation gates) | Expected | Measured |
|---|---|---|
| Path residue (`ops`, `bean-*`, `relay-*`, `sentry-*`, `kalxas-*`, …) | no result | **5 files** (`ops/darwin-2/`) |
| Content residue, non-`lode` | no unapproved result | **1877 lines / 232 files** |
| Content residue, `lode` | node-only | **1740 lines / 186 of 427 files (44%)** |
| References to moved material | no result | **45 lines**, incl. 3 in a live test |
| Dangling relative Markdown links | none | **99 links / 54 distinct targets** |
| Retained `FIXME` / `CLAUDE:` markers | none unresolved | **11** |
| `CLAUDE.md` citations from code | none | **70** |

---

## S — Security and secret-boundary findings

### S-1. `keys/` are ignored only by a local-only exclude file

`.git/info/exclude` (uncommitted, per-clone) carries the rules that hide the operationally
sensitive trees. The committed `.gitignore` carries none of them:

| Path | In committed `.gitignore`? | Actually ignored by |
|---|---|---|
| `keys/` (live pool signing keys) | **no** | `.git/info/exclude:18` |
| `wallet/` | no | `.git/info/exclude:27` |
| `devnet/` | no | `.git/info/exclude:28` |
| `snapshots` | no | `.git/info/exclude:26` |
| `reports/` | no | `.git/info/exclude:33` |
| `.cache/` | no | `.git/info/exclude` |
| `node-app/db` | no | `.git/info/exclude` |
| `config/mainnet/`, `config/preprod/` | no | **nothing** (they are simply empty of tracked files) |

Plan Phase 4 creates a new empty repository and imports the approved tree. `.git/info/exclude` is
not part of a tree. Unless the export explicitly excludes these paths **and** the public
`.gitignore` is extended before the root commit, a `git add -A` in the new repository commits live
signing keys.

Fix before Phase 4: move every still-relevant rule from `.git/info/exclude` into the committed
`.gitignore`, and make the export path-explicit rather than ignore-driven.

### S-2. Credential-shaped value committed and gitleaks-suppressed

`node-app/src/test/java/com/zw3rk/bean/node/NodeConfigTest.java:524,528`

```java
"--pooltool-api-key", "e28ba300-…-6c0f2b575428",   // REDACTED — see below
```

The value is redacted here deliberately. Quoting a live credential in full to report that it is
exposed reproduces the exposure into another tracked file — and this report is itself tracked, so the
secret scanner flagged it, correctly. The first and last groups are enough to identify it against the
history; the full value is recoverable from the commits named below by anyone who needs it, and from
nowhere else in the tree.

`.gitleaksignore:12` suppresses the finding at exactly that line. Gitleaks classified it as a real
`generic-api-key`; the allowlist entry is the only reason it does not fail a scan. Needs an owner
disposition (`S3` per the plan): confirm whether it was ever live, rotate if so, and replace the
literal with an obviously synthetic value.

### S-3. Stale gitleaks allowlist

7 of 12 `.gitleaksignore` records point into `lode/` material that the plan routes to Kalxas or the
private archive (`source-authority-recheck-*/vyfi-lp-summary.json` ×6,
`lode/research/ledger/sigma-undercount-158-rca.md`). Plan §Gitleaks exceptions requires removing
stale `lode/` records and re-scanning; none has been removed.

### S-4. Raw third-party API captures committed under `lode/reports`

**114 files, 4.4 MB**, all generated evidence:

- `source-authority-recheck-2026*` — 7 timestamped dirs, 92 files. Includes 7 byte-identical copies
  of `splash-core-commit.json` (313 KB each) and `protocol-sdk-commit.json` (283 KB each).
- `public-mempool-recheck-2026*` — 6 dirs, 19 files.
- `local-verification-only-20260630T044434Z` — 3 files.
- 7 × `spectrum-settings.headers` — **raw HTTP response headers**, including Cloudflare `cf-ray`
  values and signed `report-to` NEL endpoint URLs.

Content is Splash / Spectrum / VyFi DEX pool data — Kalxas subject matter, and exactly what plan
§"Private archive or generated drop" designates `private-archive` / `drop-generated`. Raw bodies
and headers must not be copied into any destination repository.

### S-5. Live owner infrastructure identity in retained node source

| Value | What it is | Tracked non-`lode` sites |
|---|---|---|
| `149.248.207.219` | owner's live relay | **5 files** — `MultiPeerFollower.java:2247`, `NodeConfigTest.java:102,106,479,484`, `Regression_170_diffusion_pull_identity_rtt.java`, `Regression_177_force_reconnect_preserves_egress.java`, `Regression_leios_abandon_own_fork_at_equal_height.java` |
| `x.zw3rkpool.com:3001` | owner pool relay DNS | `StakeDelegationCertsTest.java:348,350,373`, `Regression_38_poolrelays_from_followed_cert.java:74,90`, `NodeConfig.java:333` |
| `node:/home/zw3rk/bean-db/…` | producer host paths in rsync commands | `Regression_156_mainnet_wedge_header_leadership.java:72`, `Regression_156_sigma7_seed_vs_snapshot_incremental_stake.java:72`, `Regression_156_sigma7_selffrozen_vs_certified_distribution.java:80,82` |

These are not RFC-5737 documentation addresses; the surrounding tests use `1.2.3.4` / `2.3.4.5`
where a placeholder was intended, which makes the real ones stand out as deliberate provenance.

Additional owner identity confined to `lode/`: `65.108.201.157`, `137.66.56.242`,
`x86_64-linux-1.zw3rk.com`, `y.zw3rkpool.com`, `coordinator.kalxas.com`, `aarch64-darwin-1/2/3`.

### S-6. Machine-local absolute paths in 10 tracked integration tests

```
/Users/angerman/Projects/iohk/cardano-bean/.claude/worktrees/golden-spinning-simon/
/Users/angerman/Projects/iohk/cardano-bean/snapshots/preview/
```

`BeanStakeDriftDiagnosticIT`, `BlockCountSeedDriftIT`, `LedgerStateCrossCheckIT`,
`Regression158GovDepositReturnRealSnapshotIT`, `SnapshotLoaderIT`, `SnapshotUtxoIT` (ledger-conway);
`BeanSigmaDriftReplayIT:81`, `PreviewForwardValidationIT:74` (node-app). The
`.claude/worktrees/golden-spinning-simon/` paths additionally leak an agent worktree name.

### S-7. Personal SCM coordinate in published POM metadata

`buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts:63`

```kotlin
developerConnection.set("scm:git:ssh://git@github.com/angerman/cardano-bean.git")
```

This is baked into every published POM. Plan §Phase 3.5 `public-release-metadata` calls this out;
unfixed.

---

## P — Whole artifacts that must leave the tree

### P-1. `ops/darwin-2/` — 5 tracked files

`Blake2b256.java`, `README.md`, `leios-pool-metadata.tsv`, `leios-supervisor.sh`,
`rereg-leios-metadata.sh`.

Directly contradicts `CLAUDE.md` ("Do not introduce … owner-infrastructure projects"), `AGENTS.md`,
and the plan's completion criterion "`ops/` is absent from Cardano Bean". `ops/darwin-2/README.md:95`
even acknowledges it: *"the split commit removed `ops/darwin-2/` for that reason. This file is back
because…"*. Two commits on the current branch add to it (`7a3d38258`, `0edb1e68c`).

`rereg-leios-metadata.sh:57` also invokes `io.iohk.cardano.bean.wallet.App` from a
`bean-wallet/lib` classpath — a removed product.

### P-2. `config/architecture/bean-supported-api.tsv` — 1474 rows

This file publishes the internal structure of both private repositories. Per-column evidence:

- consumer-owner tags: **867 `bitgongjakso` + 1777 `kalxas`**
- **410 `kr.co.bitgongjakso.*` / `com.kalxas.*` source paths**, e.g.
  `bean-index/src/main/java/com/kalxas/cardano/index/CntDexExportMain.java`
- exact consumer file paths per removed project: `bean-index` 1337, `relay-runtime` 303,
  `node-ops-tools` 265, `bean-wallet` 204, `sentry-protocol` 157, `sentry-validator` 155,
  `node-ops-forge` 53, `tx-fuzzer` 43, `relay-app` 42, `sentry-enricher` 37, `sentry-ingest` 36,
  `sentry-event` 29, `node-ops-perf` 29, `kalxas-chain-adapter` 19, `sentry-agent` 16,
  `dex-pending` 15, `sentry-forktracker` 13, `sentry-coordinator` 13, `sentry-spool` 12,
  `sentry-domain` 12, `kalxas-chain-model` 12, `bean-commons` 12

Plan §Architecture inventories: split into owner-side manifests, derive a neutral provider-only
public manifest, keep the combined file in the restricted archive.

### P-3. `config/architecture/network-provider-migration.tsv` — 19 rows

Same shape; 4 `kr.co.bitgongjakso` paths.

### P-4. `config/architecture/zw3rk-node-runtime-forbidden-projects.txt` — 22 lines

A denylist that *names every removed private project*. Plan §Architecture inventories: replace with
a positive path/module/artifact allowlist. Plan §Root documentation: "Do not list removed products
as forbidden examples."

### P-5. Build breakage risk when P-2/P-3 are deleted

`network-protocols/src/test/java/…/api/NetworkProviderMigrationLedgerTest.java` **reads both TSVs at
runtime** (`:120`, `:122`, `:331`) and asserts on the owner counts
(`Map.of("bitgongjakso", 4L, "kalxas", 14L)` at `:138`,
`Map.of("bitgongjakso", 15L, "kalxas", 69L)` at `:187`,
`Set.of("bitgongjakso", "kalxas")` at `:229`). Deleting the TSVs without rewriting this test breaks
`check`. Sequence the two changes together.

---

## C — Owner product names in retained source

Line counts are tracked, non-`lode`, non-`config/architecture`.

| Term | Lines | Where it matters |
|---|---|---|
| `Musashi` | **182 / 105 files** | owner-named Leios network; plan requires the deployment identity removed and the protocol behavior kept under neutral names |
| `sentry` | 88 | mixed — see C-1 |
| `BEAN1`–`BEAN10` | 47 | private pool labels; see C-2 |
| `pooltool` | 47 | see C-3 |
| `zw3rk` | 34 | provenance in ~20 javadocs plus S-5/S-6 sites |
| `bean-index` | 28 | 22 javadocs in ledger-conway / consensus / network-protocols |
| `darwin-2` | 24 | host identity in javadocs and test names |
| `KleioScan` | 14 | owner explorer |
| `kalxas` | 13 | see C-4 |
| `6PN` | 12 | Fly private-network topology; see C-5 |
| `bean-wallet` | 10 | javadocs + publication-script denylists |
| `bitgongjakso` | 7 | see C-4 |
| `crimsonpool` | 4 | `crimsonpool.com` + pool hash `6f33bff1…` in `Regression_114` and `LeaderElectionTest:131` |
| `relay swarm` | 4 | `ForgeLoop.java:312`, `MiniProtocolId.java:55` cite `lode/plan/relay-swarm-bidirectional-rework.md` |
| `analytics`, `ClickHouse` | 2 | only in `README.md:7` / `AGENTS.md:7` (see D-4) |
| `fly.io` | 1 | `ProxyProtocolHeader.java:28` |
| `relay-fly` | 1 | see C-6 |
| `Koios` | 1 | `Regression_157_resume_sigma_desync.java:27` |
| `cardanoscan` | 1 | `ConwayTx.java:147` |

### C-1. `sentry` needs section-level review, not blind deletion

Three distinct classes:

1. **Legitimate generic architecture language** (~30 lines) — "a passive sentry observer",
   `AdmissionMode.LENIENT`, `TxObserver`. `sentry` is ordinary Cardano operator vocabulary. Keep,
   possibly reworded to "passive observer".
2. **Internal audit IDs and test names** — `SENTRY-4` / `SENTRY-9` in
   `PeerSelectionDriver.java:47,51,181` and `BlockHeader.java:199`, plus the test classes
   `Regression_sentry4_known_peer_set_bounded` and
   `Regression_sentry9_malformed_header_tolerant_decode`, both citing
   `lode/reports/2026-07-13-node-relay-sentry-deep-review.md`. Rename to neutral IDs; keep the
   regression property.
3. **Removed module names enumerated verbatim** — `scripts/check-local-artifact-publication.sh:35-36`
   lists all ten `sentry-*` modules; `scripts/test/local-artifact-publication-test.sh:157` and
   `scripts/test/node-boundary-check-test.sh:48-49` and
   `scripts/test/local-node-distribution-test.sh:338-341` use `sentry-domain-1.0.jar` as the
   forbidden-JAR fixture. Replace with the positive allowlist (P-4) and a neutral fixture name.

`FullNodeMain.java:224,229,446,448` emits a user-visible `[sentry]` prefix and the log line
`mempool admission mode = LENIENT (sentry)`. Plan §Phase 3 explicitly covers diagnostics and error
messages.

### C-2. `BEAN1`–`BEAN10` pool labels with real pool-id prefixes

`node-app/src/integrationTest/java/…/BeanSigmaDriftReplayIT.java:74-78` maps all ten labels to their
real 6-byte pool-id prefixes (`49ce724ccef4` → BEAN1, … `63284bbf1e56` → BEAN10), sourced "from the
producer log". Further sites: `LeadershipScheduleEmitterTest.java:50-51,58-59` (labels + full 8-byte
ids), `ForgeSyncGate.java:49,82`, `MultiPeerFollower.java:443,1789`, `FollowStallWatchdog.java:23`,
`ProducerWiring.java:856`, `UtxoBlockDiff.java:85`, `LeiosOperatorBlsKeyTest.java:166-167`,
`Regression_129_from_genesis_leios_eb_spend_not_applied.java`, and ~10 more.

The `#67`/`#68` watchdog regressions are genuine node defects worth keeping — rename the fixture
labels, drop the pool-id map.

### C-3. `--pooltool-*` is a third-party product surface

`NodeConfig.java` carries `pooltoolApiKey` / `pooltoolNodeId` / `pooltoolPlatform` record
components, `BEAN_POOLTOOL_*` env vars, and three CLI flags (`:113-123,466-472,543-545,596-598`).
`FullNodeMain.java:2458-2490` wires them and prints `📡 pooltool: reporting tip health…`.

`FullNodeMain.java:2459` already states the seam is neutral — *"The retained node knows only the
zw3rk-owned versioned seam; no PoolTool/Bitgong class"* — so the **mechanism** is publishable. Only
the naming is not. Rename the flags/env/components to a vendor-neutral tip-event-sink surface, and
keep `TipEventSinkV1` as the SPI. (Also fixes S-2's fixture.)

### C-4. `kalxas` / `bitgongjakso` in build logic and distribution proofs

- `buildSrc/…/OwnerDependencies.kt:9-10,55` — `BITGONGJAKSO_ROOT = "bitgongjakso-cardano-operations"`,
  `KALXAS_ROOT = "kalxas-cardano-data"`.
- `scripts/check-local-node-distribution-closure.sh:95` and
  `scripts/generate-local-node-distribution-evidence.sh:240` emit the literal
  `ZW3RK_ONLY_EXCLUDES_ALL_BITGONGJAKSO_KALXAS_PROJECT_JARS_AND_SHADED_UTILITIES` — a
  **proof string the evidence file records**, so the owner names end up in generated artifacts too.
- `scripts/test/local-node-distribution-test.sh:138,165,338-341` asserts on those exact strings.

Restate the closure claim positively ("runtime closure contains only the accepted artifact family")
so the proof does not enumerate what was removed.

### C-5. Fly.io edge-proxy topology in retained protocol code

`network-protocols/…/relay/ProxyProtocolHeader.java:28,31,46,47,74` and
`relay/RelayServer.java:145,662-663,675` describe the `fly.io` edge proxy, `fdaa::/16` 6PN
addressing, and "6PN swarm siblings". `node-diffusion/…/relay/RelayAuth.java:57` references the
"6PN/anycast link". PROXY-protocol support is legitimate node functionality; the Fly-specific
deployment narrative is owner infrastructure. Rewrite the javadocs generically ("a load balancer
that prepends a PROXY v2 header"; "an un-proxied direct connection from a private-network sibling").

### C-6. Owner Make target in a user-facing error string

`node-diffusion/…/relay/N2nPeerHealth.java:273`

```java
return "no relay machines responded — is the fleet up? (make relay-fly-status)\n";
```

`relay-fly-status` is a Bean Ops target that will not exist in the public repository. Same file
`:57,214` mentions "fly ssh banners".

---

## D — Documentation-integrity gates

### D-1. 45 references to material that moves

`ops/darwin-2` (39), `bean-supported-api.tsv` (5), `network-provider-migration.tsv` (1). Sources:
9 `lode/` documents, plus the live test in P-5, plus `ops/darwin-2` self-references. Plan expects
zero.

### D-2. 99 dangling relative Markdown links across 54 targets

Pre-existing, not introduced by this review. Notably, **the link targets themselves leak removed
product names** even though the files are already gone:

`0011-bean-index-component.md` (5 inbound), `../runbooks/sentry-mempool-feed.md` (3),
`2026-07-02-cnt-dex.md` (3), `../reports/2026-07-03-kleioscan-kalxas-comparison.md` (2),
`../reports/2026-07-03-kalxas-platform-state-of-the-union.md` (2), `../pooltool/tip-notification.md`
(2), `../indexer/bean-index.md` (2), `../decisions/0033-cardanoscan-compat-surface.md` (2),
`../bean-sentry/connection-reset-rca.md` (2), `0021-indexer-memory-rca.md` (2).

Top non-owner dangling targets: `../runbooks/enforcement-flips.md` (9),
`../plan/2026-07-18-repository-boundaries-and-lean-execution.md` (7),
`../runbooks/m6-soak-crosscheck.md` (4), `../devnet/conway-devnet-and-crosscheck.md` (4).

### D-3. Two live script defects the plan already flagged, still unfixed

`scripts/make-dist-cross.sh:52` cites `lode/research/deployment/single-board-computer.md` and `:91`
cites `lode/runbooks/sbc-deployment.md`. **Both are untracked/absent**, and `:91` prints the broken
path into user-facing output.

(For contrast, `scripts/tech-debt-check.sh:17` → `lode/runbooks/tech-debt-ritual.md` and
`scripts/bench-compare.sh:3` → `lode/plan/sync-measurement-harness.md` both resolve. No change
needed there.)

### D-4. Root docs describe the repository by what it excludes

`README.md:7`, `AGENTS.md:7`, `CLAUDE.md:8` each enumerate the removed products
("Wallet, relay/swarm, control-plane, sentry, ClickHouse, indexer, analytics, and
owner-operations source is intentionally absent"). Plan §Root documentation: rewrite as positive
descriptions; do not list removed products as forbidden examples. `README.md` also still carries the
stale self-referential artifact tuple that plan §Phase 3.5 requires removing.

### D-5. 70 `CLAUDE.md` citations to sections that no longer exist

Code and tests cite CLAUDE.md sections — "Synthesize soaks", "Synthetic ground truth", the
`byte[]`-in-record rule, "CBOR-in-CBOR", "assert Conway, fail loudly", "§M5", the mutable-confined
allowance. The retained `CLAUDE.md` is a 22-line boundary document containing none of them. Plan
execution-time gate 5 requires removing every citation and stating the invariant directly. Highest
concentrations: `ledger-conway` (23), `node-app` (17), `network-protocols` (9).

### D-6. 11 unresolved prototype markers

| Marker | Sites |
|---|---|
| `FIXME: REMOVE THIS` (demo hack) | `crypto-ffi-sodium/…/BlsVote.java:225,239` |
| `CLAUDE: adapt on CDDL freeze` | `DijkstraLedgerValidator.java:124,727,751`, `DijkstraWitnessSet.java:50`, `DijkstraDeferredSetTest.java:55`, `DijkstraRefScriptFeeTierTest.java:58` |
| `CLAUDE: adapt on freeze` (Musashi prototype value) | `FullNodeMain.java:155` |
| `CLAUDE: tune` | `LeiosClosurePuller.java:102`, `LeiosParkFallbackTracker.java:93` |

Each must be resolved by a verified fix or converted to a public, source-grounded limitation with an
acceptance test.

### D-7. `LeiosTestnetIT` dials a real external host by default

`network-protocols/src/integrationTest/…/leios/LeiosTestnetIT.java:53-62` defaults to
`leios-node.play.dev.cardano.org:3001`, magic 164, and calls `Mux.connectTcp(HOST, PORT, 10_000)`
**before** any opt-in check. `Assumptions.abort` only fires *after* the dial fails.

Severity is bounded: `buildSrc/…/java-conventions.gradle.kts:45-47` wires only `propertyTest` into
`check`, so `make check` does not run it. But plan execution-time gate 3 requires the explicit
`cardano.bean.leios.testnet.enabled=true` property and no network connection by default; that is
unimplemented.

---

## W — Working tree (not tracked, but publication-adjacent)

21 pre-cut module directories still sit on disk containing **~6,400 files of stale build output**:
`kalxas-chain-adapter`, `kalxas-chain-model`, `relay-app`, `relay-runtime`, the ten `sentry-*`
modules, `bean-wallet` (331), `bean-index` (2481), `node-ops-{forge,perf,tools}`, `dex-pending`, and
`dist/` (3012).

All content is under `build/`, so `**/build/` in the committed `.gitignore` keeps it out of Git —
verified, not assumed. It is **not** a Git risk. It *is* a risk for any tarball, `rsync`, or
tree-export step, and several JARs carry owner cut versions in their filenames
(`kalxas-chain-adapter-0.1.0-cut.8dc2f51ad58c.jar`). Delete the directories before the Phase 4
export rather than relying on the export honouring ignore rules.

---

## Suggested sequencing

1. **S-1 first**, before any export or fresh-root work. It is the only finding with irreversible
   consequences.
2. S-2/S-3 (credential disposition + allowlist) — gates the secret scan.
3. P-2/P-3/P-4 with P-5 in the same change — the TSV replacement and the test rewrite are coupled.
4. P-1, S-4 — deletions, once the owner-import barrier in plan Phase 2 has passed.
5. C-1…C-6, S-5…S-7 — source sanitization; each is mechanical once the naming decision is made.
6. D-1…D-7 — documentation and marker lanes; D-2's 99 dangling links should be resolved against the
   approved manifest, not on sight.
7. W — working-tree cleanup immediately before the Phase 4 export.

## Reproducing these numbers

```sh
# path residue
git ls-files | grep -iE '(^|/)(ops|bean-wallet|bean-index|bean-commons|relay-app|relay-runtime|sentry[a-z-]*|kalxas[a-z-]*|dex-pending|node-ops[a-z-]*|tx-fuzzer)(/|$)'

# content residue, split by tree
git grep -nIiE 'kalxas|bean[- ]?wallet|bean[- ]?index|sentry|clickhouse|analytics|relay[- ]?swarm|relay-fly|darwin-?2|zw3rk|bitgongjakso|pool[- ]?tool|musashi|kleioscan|crimsonpool|BEAN[0-9]+|fly\.io' -- ':!lode' ':!ops'

# moved-material references
git grep -nIE 'ops/darwin-2|bean-supported-api\.tsv|network-provider-migration\.tsv'

# dangling relative links
git ls-files '*.md' | while read -r f; do d=$(dirname "$f"); \
  grep -ohE '\]\([^)#][^)]*\)' "$f" | sed 's/^](//;s/)$//;s/#.*//' | \
  while read -r l; do case "$l" in http*|mailto:*|'') continue;; esac; \
  [ -e "$d/$l" ] || echo "$f -> $l"; done; done

# committed-vs-local ignore gap (S-1)
for p in keys wallet devnet reports snapshots .cache node-app/db; do \
  printf '%-14s ' "$p"; git check-ignore -v "$p"; done
```
