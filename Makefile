.DEFAULT_GOAL := help

GRADLE ?= nix develop -c gradle
OWNER_PROJECTS := \
	bean-platform benchmark cbor consensus crypto crypto-ffi-sodium ledger-byron ledger-conway \
	ledger-dijkstra network-mux network-protocols node-app node-diagnostics node-diffusion \
	node-observability-api plutus-uplc storage testkit
COLD_PROOF_INPUTS := $(addsuffix /gradle.lockfile,$(OWNER_PROJECTS)) \
	buildSrc/gradle.lockfile \
	gradle/verification-metadata.xml

# BEAN-AR2-30: the projects that own an `integrationTest` source set. This list is the ONLY place it
# is written down, and scripts/check-integration-suite-wiring.sh (run by boundary-check) fails if it
# and the tree disagree in either direction — so a new module's integration suites cannot quietly
# fall outside the closure again, and a stale entry cannot make the evidence look broader than it is.
INTEGRATION_PROJECTS := ledger-conway network-protocols node-app
INTEGRATION_TASKS := $(addprefix :,$(addsuffix :integrationTest,$(INTEGRATION_PROJECTS)))
INTEGRATION_RESULT_DIRS := \
	$(addsuffix /build/test-results/integrationTest,$(INTEGRATION_PROJECTS))

.PHONY: help boundary-check policy-check cut-cold-preflight cut-cold-check \
  build check integration-check integration-check-live test-report test-report-selftest test-pairing-check \
  tech-debt-check secret-scan push-gate-check conformance-check conformance-index \
  conformance-upstream cbor-dataset-fetch cbor-dataset-check cbor-dataset-baseline \
  ndc-fetch ndc-reports ndc-cbor ndc-uplc ndc-ledger ndc-ledger-baseline ndc-turbo ndc-validate ndc-preview \
  file-size-trend println-trend-check config-key-docs-check \
  leios-key-cert monitored-soak sigma-oracle-soak catch-up-parity catch-up-parity-variants catch-up-parity-settled \
  forge-bench soak-regression mithril-boot-regression forge-slo forge-slo-test ratify-shadow-check ratify-shadow-check-test \
  producer-profile-check install-hooks man man-check publish release deploy materialize \
  notebook notebook-strip notebook-check notebook-run

help:
	@printf '%s\n' \
	  'boundary-check  Validate distribution closure and the diagnostics API boundary' \
	  'policy-check  Validate the retained zw3rk node boundary' \
	  'producer-profile-check  Diff the checked-in producer profile against the live supervisor (SUPERVISOR=<path to leios-supervisor.sh>)' \
	  'build/check  Build or test the retained node with exact artifact inputs' \
	  'check  Forces re-execution and fails unless the JUnit XML proves tests ran (unit+property)' \
	  'integration-check  The integrationTest suites, with the same JUnit evidence gate (hermetic: live-network ITs are skipped)' \
  'integration-check-live  integration-check with BEAN_IT_LIVE=1: also dials live Preview / Leios testnet / devnet; never a merge gate' \
	  'test-report  Count what the JUnit XML says actually EXECUTED (not the console)' \
	  'test-report-selftest  Prove that gate REJECTS unreadable/empty/failing evidence' \
	  'cut-cold-preflight/cut-cold-check  Strict empty-cache dependency and test proof' \
	  'forge-bench  Budgeted forge-body benchmark (10k-tx mempool, fresh and pre-build hit); fails on work-count bounds, ms budget advisory unless BEAN_FORGE_BENCH_STRICT_MS=1; report in build/forge-bench/report.txt; never in check' \
	  'soak-regression  Real-data monitored-soak regression over preview e646..e736 (~40 min): V3CM_SNAPSHOT=<snap646 dir> V3CM_CHUNKS=<chunk dir>; never in check' \
	  'mithril-boot-regression  LIVE fresh Mithril boot with the relay flags must adopt and reach the tip (~2-20 min): SNAPSHOT=<ledger/slot dir> GENESIS=<shelley-genesis.json>; never in check' \
	  'forge-slo  Check a live forge-stage-detail CSV against the forge SLOs: CSV=... [LOG=...] [SINCE=...]; forge-slo-test runs its tests' \
	  'test-pairing-check  Advisory: report production classes without a matching test (never fails)' \
	  'tech-debt-check  Fails when a tech-debt sweep is due; advisory only via the pre-push hook' \
	  'conformance-index  Regenerate conformance/CATALOGUE.md and conformance/MANIFEST.json' \
	  'conformance-check  Fail if the conformance index is stale or a vector is malformed' \
	  'conformance-upstream  Drift-check the vendored UPLC corpus against live upstream (NETWORK)' \
	  'cbor-dataset-fetch  Fetch the pinned CBOR conformance dataset into the gitignored cache (NETWORK)' \
	  'cbor-dataset-check  Run bean'"'"'s decoders against the fetched dataset; fails on any change to the acknowledged divergences' \
	  'cbor-dataset-baseline  Rewrite conformance/cbor-dataset/acknowledged/ from the current run (triage commit only)' \
	  'ndc-fetch  Fetch every pinned node-diversity-conformance input into .cache/ (NETWORK; the only ndc-* target that is)' \
	  'ndc-reports  Offline: write the CBOR, UPLC and ledger-rules pragma reports to build/reports/ndc/ and validate all present' \
	  'ndc-cbor/ndc-uplc/ndc-ledger  Offline: write one pragma scenario report to build/reports/ndc/' \
	  'ndc-ledger-baseline  Rewrite the ledger-rules exact-equality ratchet from the current run (triage commit only)' \
	  'ndc-turbo  Opt-in, wall-clock bounded: measure the 10,000 uplc-turbo benchmarks (NDC_TURBO_TIMEOUT, default 14400 s)' \
	  'ndc-validate  Validate every report in build/reports/ndc/ against its pinned scenario schema' \
	  'ndc-preview  Build a local pragma site preview with bean included (NDC_PREVIEW_DIR, default .cache/ndc/preview)' \
	  'file-size-trend  Advisory: report main sources that grew past the size baseline (never fails)' \
	  'println-trend-check  Ratchet: fails if main-source System.out/err sites exceed the baseline' \
	  'config-key-docs-check  Ratchet: fails if undocumented cardano.bean.* keys exceed the baseline' \
	  'secret-scan  Run gitleaks over the tracked tree and verify the .gitleaksignore digest' \
	  'push-secret gate  Installed by install-hooks; refuses to push a range carrying the unrotated key (S-2)' \
	  'push-gate-check  Prove that gate is actually armed in THIS clone (AR2-29)' \
	  'leios-key-cert  Emit a pool tag-19 Leios voting-key registration certificate (POOL_KEYS=DIR [PUBKEY=hex96] [DIJKSTRA_GENESIS=FILE | PROTOTYPE=w35|w36])' \
	  'monitored-soak  Replay Mithril chunks through BlockValidator in count mode (SNAPSHOT= CHUNKS= OUT= [NETWORK=preview] [WORK=])' \
	  'sigma-oracle-soak  monitored-soak plus a per-boundary sigma dump (also SIGMA=sigma.json, CSD_VECTOR=/CSD_ROOT= for the H1 check)' \
	  'catch-up-parity  Conventional catch-up vs the settled catch-up stage on the production composition, digests compared (SNAPSHOT= CHUNKS= GENESIS= [NETWORK=] [WORK=] [TAIL=] [ROLLBACK=] [LIMIT=])' \
	  'catch-up-parity-settled  catch-up-parity with the follower checks off and a tail deeper than k, so the settled ledger checkpoint and pulser sidecar are written and compared' \
	  'catch-up-parity-variants  Fault and restart variants of catch-up-parity (same variables; body and KES faults, kill-and-resume)' \
	  'man  Regenerate docs/man/*.1 from the CLI flag registry and system-properties.md (javac only, no Gradle)' \
  'man-check  Fail when the committed docs/man pages differ from a fresh generation' \
  'install-hooks  Symlink the committed governance hooks into .git/hooks; set the nbstrip notebook clean filter' \
	  'notebook  Regenerate notebooks/*.nb/*.ipynb from their notebook.py (output-free)' \
	  'notebook-strip  Strip outputs and run metadata from notebooks/*.nb/*.ipynb in place' \
	  'notebook-check  Fail if a committed notebook has outputs or its notebook.py no longer reproduces it' \
	  'notebook-run  Execute and verify one walkthrough: NB=install|mithril-sync [BEAN_PACKAGE=dir | BEAN_RELEASE_TAG=vX] [BEAN_NETWORK=preprod]' \
	  'publish/release/deploy/materialize  Intentionally blocked'

conformance-index:
	@python3 conformance/tools/build_manifest.py
	@python3 conformance/tools/plan_vectors.py
	@python3 conformance/tools/inventory_assets.py

# The catalogue prose under conformance/catalogue/ is authoritative; CATALOGUE.md and
# MANIFEST.json are derived from it. This target fails if they have drifted, so an edited
# finding cannot silently leave the index describing the previous state.
conformance-check:
	@python3 conformance/tools/build_manifest.py --check
	@python3 conformance/tools/check_vectors.py
	@python3 conformance/tools/check_hashes.py
	@python3 conformance/generators/ref_script_fee.py >/dev/null
	@if test -d ../cardano-node/configuration/cardano; then \
	  python3 conformance/generators/genesis_hashes.py ../cardano-node/configuration/cardano >/dev/null; \
	else \
	  printf 'conformance: genesis-hash generator skipped (no ../cardano-node checkout)\n'; \
	fi
	@printf 'conformance: index fresh, vectors parse, generators reproduce their goldens\n'

boundary-check:
	@scripts/test/node-boundary-check-test.sh
	@scripts/test/node-distribution-notices-test.sh
	@scripts/test/node-diagnostics-internal-consumers-test.sh
	@scripts/check-node-diagnostics-internal-consumers.sh
	@scripts/test/node-diagnostics-type-visibility-test.sh
	@scripts/check-node-diagnostics-type-visibility.sh
	@scripts/test/policy-check-forbidden-pattern-test.sh
	@scripts/test/native-access-check-test.sh
	@scripts/test/license-headers-check-test.sh
	@scripts/test/artifact-version-provenance-test.sh
	@scripts/test/secret-scan-test.sh
	@scripts/test/push-secrets-check-test.sh
	@scripts/test/commit-secrets-check-test.sh
	@scripts/test/push-gate-installed-test.sh
	@scripts/test/ci-preflight-test.sh
	@scripts/test/ci-runner-contract-test.sh
	@scripts/check-ci-runner-contract.sh
	@scripts/test/integration-suite-wiring-test.sh
	@scripts/test/integration-suite-wiring-nested-worktree-test.sh
	@scripts/check-integration-suite-wiring.sh $(INTEGRATION_PROJECTS)
	@scripts/test/stale-junit-prune-test.sh
	@scripts/test/required-fix-ancestry-test.sh
	@scripts/test/conformance-upstream-test.sh
	@scripts/test/check-dependency-direction-test.sh
	@scripts/check-dependency-direction.sh
	@scripts/test/live-ledger-consumers-check-test.sh
	@scripts/check-live-ledger-consumers.sh
	@scripts/test/println-trend-test.sh
	@scripts/check-println-trend.sh
	@scripts/test/config-key-docs-test.sh
	@scripts/check-config-key-docs.sh

# The darwin-2 producer launchers and their supervisor guards moved to the operations repository
# (ops/darwin-2/ and scripts/test/leios-supervisor-guard-test.sh, deleted here 2026-08-18) — they are
# operator tooling, not part of the retained node boundary, and that repository is where they are
# deployed from. Run them there with `make relay-topology-check`.
# The producer profile (node-app/src/test/resources/producer-profiles) mirrors the supervisor's
# -Dcardano.bean.* launch flags; the deploy procedure runs this against the supervisor being deployed.
producer-profile-check:
	@test -n "$(SUPERVISOR)" || { echo 'usage: make producer-profile-check SUPERVISOR=<leios-supervisor.sh>' >&2; exit 2; }
	@python3 -I scripts/test/check_producer_profile_test.py
	@python3 -I scripts/check-producer-profile.py node-app/src/test/resources/producer-profiles/darwin2-leios.properties "$(SUPERVISOR)"

policy-check: boundary-check conformance-check notebook-check
	@test -f settings.gradle.kts
	@test -f build.gradle.kts
	@test -f flake.lock
	@test -d .github/workflows
	@test -f .github/workflows/ci.yml
	@test -f buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
	@test -f gradle/zw3rk-cut-repository.settings.gradle.kts
	@test -f gradle/verification-metadata.xml
	@test -f gradle.properties
	@scripts/policy-check-forbidden-pattern.sh \
	  '(^|[[:space:]])(deploy|publish)([[:space:]]|:)' .github/workflows
	@# Write permission: forbidden everywhere EXCEPT the one audited release workflow, which needs
	@# `contents: write` in exactly one job to create a DRAFT GitHub Release. The draft-only
	@# invariants of that file are asserted below; un-drafting stays a manual owner action.
	@scripts/policy-check-forbidden-pattern.sh \
	  'permissions:[[:space:]]*write-all|contents:[[:space:]]*write' \
	  $$(ls .github/workflows/*.yml | grep -v '/release[.]yml$$') .github/actions
	@scripts/policy-check-forbidden-pattern.sh 'permissions:[[:space:]]*write-all' .github/workflows/release.yml
	@test "$$(grep -cE 'contents:[[:space:]]*write' .github/workflows/release.yml)" = 1 \
	  || { echo 'release.yml must grant contents: write exactly once (the draft-release job)' >&2; exit 1; }
	@grep -Eq 'gh release create .*--draft' .github/workflows/release.yml \
	  || { echo 'release.yml must create releases with --draft' >&2; exit 1; }
	@scripts/policy-check-forbidden-pattern.sh \
	  'gh release (edit|upload)|--draft=false|--latest|--prerelease=false|git push' .github/workflows/release.yml
	@scripts/policy-check-forbidden-pattern.sh \
	  'SNAPSHOT|mavenLocal\(\)|includeBuild\(|sourceControl|flatDir|files\(|useTarget|substitute[[:space:]]*\(|\.\./' \
	  settings.gradle.kts build.gradle.kts gradle.properties \
	  buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
	  gradle/zw3rk-cut-repository.settings.gradle.kts
	@grep -Fq 'ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER' \
	  gradle/verification-metadata.xml
	@scripts/check-native-access.sh
	@scripts/check-license-headers.sh
	@scripts/secret-scan.sh
	@printf '%s\n' 'READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY'
	@printf '%s\n' 'READY_ZW3RK_NODE_ONLY'

cut-cold-preflight: policy-check
	@test -n "$$ZW3RK_ARTIFACT_REPOSITORY_URI"
	@test -n "$$ZW3RK_ARTIFACT_VERSION"
	@test -n "$$ZW3RK_ARTIFACT_LEDGER_SHA256"
	@printf '%s\n' "$$ZW3RK_ARTIFACT_REPOSITORY_URI" | grep -Eq '^file:/'
	@printf '%s\n' "$$ZW3RK_ARTIFACT_VERSION" | grep -Eq '^0[.]1[.]0-cut[.][0-9a-f]{12}$$'
	@printf '%s\n' "$$ZW3RK_ARTIFACT_LEDGER_SHA256" | grep -Eq '^[0-9a-f]{64}$$'
	@if grep -Fq 'THIRD_PARTY_COLD_CHECKSUMS_PENDING_REAL_PROOF' \
	  gradle/verification-metadata.xml; then \
	  printf '%s\n' 'COLD_CHECK_WIRING_PENDING_STRICT_METADATA_AND_REAL_PROOF' >&2; \
	  exit 1; \
	fi
	@for input in $(COLD_PROOF_INPUTS); do \
	  if ! test -f "$$input" || test -L "$$input"; then \
	    printf '%s\n' "MISSING_COLD_PROOF_INPUT $$input" >&2; \
	    exit 1; \
	  fi; \
	done
	@test -n "$$GRADLE_USER_HOME" || { \
	  printf '%s\n' 'COLD_PROOF_GRADLE_USER_HOME_REQUIRED' >&2; \
	  exit 1; \
	}
	@case "$$GRADLE_USER_HOME" in /*) ;; *) \
	  printf '%s\n' 'COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSOLUTE' >&2; \
	  exit 1; \
	esac
	@if test -e "$$GRADLE_USER_HOME" || test -L "$$GRADLE_USER_HOME"; then \
	  printf '%s\n' 'COLD_PROOF_GRADLE_USER_HOME_MUST_BE_ABSENT' >&2; \
	  exit 1; \
	fi

cut-cold-check: cut-cold-preflight
	$(GRADLE) --no-daemon --no-build-cache --max-workers=1 --refresh-dependencies \
	  --dependency-verification strict clean check

build:
	$(GRADLE) --no-daemon --max-workers=1 --dependency-verification strict build

check:
	@# Exclude .claude: an agent worktree's build/ results are not this run's evidence,
	@# and deleting them would destroy someone else's proof (BEAN-ADR-20260817-24).
	@#
	@# `! -path` and NOT `-name .claude -prune`. `-delete` implies `-depth`, and `-depth` makes
	@# `-prune` a no-op — so the pruning form deleted the very worktree evidence this comment says
	@# it protects, silently, because `2>/dev/null || true` hides everything. A filter predicate
	@# works under `-depth`; a traversal-control one does not.
	@find . -path '*/build/test-results/*' -name 'TEST-*.xml' ! -path '*/.claude/*' -delete \
	  2>/dev/null || true
	$(GRADLE) --no-daemon --max-workers=1 --dependency-verification strict \
	  check --rerun-tasks --no-build-cache
	@$(MAKE) --no-print-directory test-report
	@# BEAN-AR2-30: say what this closure does NOT contain. Gradle's `check` depends on `test` and
	@# `propertyTest`; the integrationTest suites are a separate target. Printing the boundary is
	@# the difference between "the tests passed" and a claim about which tests.
	@printf '%s\n' \
	  'COVERAGE  suites=test,propertyTest. The integrationTest suites are NOT in this closure —' \
	  '          run `make integration-check` (CI runs it as its own job).'

# BEAN-AR2-30: the integrationTest suites — 68 sources across $(INTEGRATION_PROJECTS), including the
# devnet end-to-end harnesses — were attached to no target at all, because the convention plugin
# wires only `propertyTest` into `check`. They ran when somebody typed the Gradle task name, which
# is to say: never, in any automated pipeline.
#
# A separate target rather than a `check` dependency, deliberately. Most of these suites are gated
# on inputs this repository does not commit (recorded chain evidence, local snapshots, an
# out-of-tree differential oracle), so folding them into `check` would make the default developer
# command fail for a missing fixture. The gating is NOT silent: the same JUnit evidence gate runs
# here, so every suite that skips must be declared with its reason in
# config/architecture/junit-permitted-skips.txt, and an undeclared skip fails the target.
integration-check:
	@# Scoped to the integration result directories: unlike `check` this must not touch another
	@# suite's evidence, and unlike a bare `find .` it must not sweep .claude worktrees.
	@find $(INTEGRATION_RESULT_DIRS) -name 'TEST-*.xml' -delete 2>/dev/null || true
	$(GRADLE) --no-daemon --max-workers=1 --dependency-verification strict \
	  $(INTEGRATION_TASKS) --rerun-tasks --no-build-cache
	@$(MAKE) --no-print-directory test-report-selftest
	@# Only the integration results are counted, so "it ran" cannot be inherited from the unit XML
	@# that happens to be lying around. Missing directories yield zero files, which the gate treats
	@# as NO_TESTS_EXECUTED rather than as clean. The stale-skip note is off because a partial scan
	@# cannot judge staleness — every unit-suite entry would be listed as a prune candidate.
	@JUNIT_REPORT_STALE_SKIPS=0 scripts/test/junit-evidence-check.sh $(INTEGRATION_RESULT_DIRS)

# integration-check with the live-network integration tests switched on. Those tests (Preview*IT,
# Leios*TestnetIT, Devnet*IT, ...) dial public networks and assert on their current state, so the
# plain integration-check skips them (see LiveNetwork in each module's integrationTest sources).
# They still skip individually if their endpoint is unreachable. Run on a schedule and treat a
# failure as a signal about the third-party network, not as a merge blocker.
integration-check-live: export BEAN_IT_LIVE := 1
integration-check-live:
	@$(MAKE) --no-print-directory integration-check

# Budgeted forge benchmark: a 10,000-tx mempool through the production body closure, fresh and as a
# pre-build hit, against node-app/src/test/resources/forge-bench-baseline.properties and the absolute
# caps. NOT part of `check`/`test` (the test task excludes it). Bounded by FORGE_BENCH_TIMEOUT seconds.
# Overrides (environment): BEAN_FORGE_BENCH_FACTOR, _FRESH_CAP_MS, _HIT_CAP_MS, _N, _WARMUP, _TXS,
# _SLACK_MS, _BASELINE, _PREBUILD_EB=1 (item 2), _TX_FACTS=1 (item 1: per-tx facts on; reports cold vs warm); BEAN_FORGE_BENCH_STRICT_MS=1 enforces the ms budget (advisory otherwise); BEAN_FORGE_BENCH_UPDATE_BASELINE=1 rewrites the baseline from this machine.
FORGE_BENCH_TIMEOUT ?= 1800
forge-bench: SHELL := bash
forge-bench:
	@mkdir -p build/forge-bench
	@rm -f build/forge-bench/report.txt
	BEAN_FORGE_BENCH=1 BEAN_FORGE_BENCH_REPORT='$(CURDIR)/build/forge-bench/report.txt' \
	  timeout -k 30 $(FORGE_BENCH_TIMEOUT) $(GRADLE) --no-daemon --max-workers=1 :node-app:forgeBench \
	  2>&1 | tee build/forge-bench/gradle.log; test $${PIPESTATUS[0]} -eq 0
	@cat build/forge-bench/report.txt

# V3CM: the monitored soak must judge each epoch under the parameters its own governance enacted.
# Replays the preview epoch-646 Mithril snapshot over chunks 12939..14726 (across the epoch-736
# PlutusV3 cost-model growth) and requires zero phase-1 divergences. NOT part of `check`/`test`
# (the test task excludes it). Local real chain data, never committed. Bounded by
# SOAK_REGRESSION_TIMEOUT seconds.
SOAK_REGRESSION_TIMEOUT ?= 7200
soak-regression: SHELL := bash
soak-regression:
	@test -n "$(V3CM_SNAPSHOT)" -a -n "$(V3CM_CHUNKS)" || { echo "set V3CM_SNAPSHOT and V3CM_CHUNKS" >&2; exit 2; }
	@mkdir -p build/soak-regression
	timeout -k 30 $(SOAK_REGRESSION_TIMEOUT) $(GRADLE) --no-daemon --max-workers=2 :node-app:soakRegression \
	  -Dbean.v3cm.snapshot='$(V3CM_SNAPSHOT)' -Dbean.v3cm.chunks='$(V3CM_CHUNKS)' \
	  2>&1 | tee build/soak-regression/gradle.log; test $${PIPESTATUS[0]} -eq 0

# mithril-boot-stall: boots a fresh node from a Mithril snapshot with the documented relay flags
# (--peers + --ledger-peers 20) against the live network and requires it to adopt and reach the tip.
# NOT part of `check`/`test`. Bounded by MITHRIL_BOOT_TIMEOUT seconds. Get a snapshot with
# `java -cp 'lib/*' com.zw3rk.bean.node.SnapshotMain --network preview --db <dir>`.
MITHRIL_BOOT_TIMEOUT ?= 1800
mithril-boot-regression: SHELL := bash
mithril-boot-regression:
	@test -n "$(SNAPSHOT)" -a -n "$(GENESIS)" || { echo "set SNAPSHOT and GENESIS" >&2; exit 2; }
	@mkdir -p build/mithril-boot-regression
	timeout -k 30 $(MITHRIL_BOOT_TIMEOUT) $(GRADLE) --no-daemon --max-workers=2 :node-app:mithrilBootRegression \
	  -Dbean.mithrilboot.snapshot='$(SNAPSHOT)' -Dbean.mithrilboot.genesis='$(GENESIS)' \
	  -Dbean.mithrilboot.out='$(CURDIR)/build/mithril-boot-regression' \
	  -Dcardano.bean.libsodium.path="$${CARDANO_BEAN_LIBSODIUM:+$$CARDANO_BEAN_LIBSODIUM/libsodium.$$( [ "$$(uname)" = Darwin ] && echo dylib || echo so )}" \
	  2>&1 | tee build/mithril-boot-regression/gradle.log; test $${PIPESTATUS[0]} -eq 0

# Live forge SLO check over a forge-stage-detail-<net>.csv (and optionally the node log):
#   make forge-slo CSV=forge-stage-detail-preview.csv [LOG=node.log] [SINCE=2026-10-28T00:00:00Z]
# Exits 1 when an SLO is violated. Flags and thresholds: scripts/forge-slo.py --help.
forge-slo:
	@test -n "$(CSV)" || { printf 'set CSV=<forge-stage-detail-<net>.csv>\n' >&2; exit 2; }
	@python3 -I scripts/forge-slo.py --csv '$(CSV)' $(if $(LOG),--log '$(LOG)') $(if $(SINCE),--since '$(SINCE)') $(FORGE_SLO_FLAGS)

forge-slo-test:
	@cd scripts && python3 -I -m unittest discover -s test -p 'forge_slo_test.py' -v

# Offline check of the RATIFY-enact shadow CSV against Koios (USAGE.md "RATIFY-enact shadow"):
#   make ratify-shadow-check CSV=<db>/ratify-enact-shadow.csv NET=mainnet [KOIOS_DIR=<saved responses>] [FROM_EPOCH=<first epoch>]
ratify-shadow-check:
	@test -n "$(CSV)" -a -n "$(NET)" || { printf 'set CSV=<ratify-enact-shadow.csv> NET=<mainnet|preprod|preview>\n' >&2; exit 2; }
	@python3 -I scripts/ratify-shadow-check.py --csv '$(CSV)' --network '$(NET)' $(if $(KOIOS_DIR),--koios-dir '$(KOIOS_DIR)') $(if $(FROM_EPOCH),--from-epoch '$(FROM_EPOCH)')

ratify-shadow-check-test:
	@python3 -I scripts/test/ratify_shadow_check_test.py

test-report-selftest:
	@scripts/test/junit-evidence-check-test.sh

test-report: test-report-selftest
	@scripts/test/junit-evidence-check.sh

# Advisory (rule 8): reports production classes with no matching test. Always exits 0 — the
# script itself never fails the build; it is a heuristic nudge, not a gate. Not part of
# policy-check for the same reason gitleaks/tech-debt aren't: it flags process hygiene, not the
# publication boundary.
test-pairing-check:
	@scripts/check-test-pairing.sh

# Rule 7: fails when a tech-debt sweep is due (see scripts/tech-debt-check.sh). Deliberately NOT
# a policy-check prerequisite — it is a process cadence reminder, not a publication-boundary
# check. Run directly with `make tech-debt-check`, it fails honestly when due; the committed
# pre-push hook (scripts/hooks/pre-push, installed via `make install-hooks`) runs the same
# script with `|| true` so it warns at push time without blocking.
tech-debt-check:
	@scripts/tech-debt-check.sh

# AR4 L-20: the size trigger the finding was deferred without. Advisory like test-pairing-check --
# reports growth in already-oversized main sources against
# config/architecture/file-size-baseline.tsv and never blocks a build. Escalate with
# BEAN_FILE_SIZE_TREND_STRICT=1 once the trend points the right way.
file-size-trend:
	@scripts/test/file-size-trend-test.sh
	@scripts/check-file-size-trend.sh

# Hygiene ratchet: main-source System.out/System.err sites may only go DOWN from the number in
# config/stdio-println-baseline.txt. Not a ban -- bean logs to stdout by design; this freezes the
# drift. Also run inside boundary-check. Ratchet with `scripts/check-println-trend.sh --update`.
println-trend-check:
	@scripts/check-println-trend.sh

# Hygiene ratchet: `cardano.bean.*` keys read in main sources but missing from the system-properties
# audit may only go DOWN from config/config-key-docs-baseline.txt. Every one is a `-D` an operator
# can set, so an undocumented key is an ops interface only its author can use. Also run inside
# boundary-check. Ratchet with `scripts/check-config-key-docs.sh --update`.
config-key-docs-check:
	@scripts/check-config-key-docs.sh

# CBOR dataset conformance (conformance/cbor-dataset/README.md). The corpus has no licence, so it is
# never vendored: `cbor-dataset-fetch` is the ONLY target that touches the network, and it fetches
# the commit in conformance/cbor-dataset/pin into the gitignored .cache/cbor-dataset, verified by
# git's object ids. `cbor-dataset-check` never fetches; it fails, naming the fetch target, when the
# cache is absent or not at the pin, and passes only when the divergence set EQUALS the acknowledged
# one. Neither is a check/policy-check prerequisite.
cbor-dataset-fetch:
	@conformance/cbor-dataset/fetch.sh

# After Gradle: both era tests must have EXECUTED in this run (a renamed or untagged class would
# otherwise let the task pass with zero tests): a fresh TEST-*.xml with tests>=1 per era module.
cbor-dataset-check:
	@conformance/cbor-dataset/fetch.sh --verify
	@stamp=$$(mktemp) && trap 'rm -f "$$stamp"' EXIT && \
	  $(GRADLE) --no-daemon --continue :ledger-conway:cborDatasetTest :ledger-dijkstra:cborDatasetTest && \
	  for m in ledger-conway ledger-dijkstra; do \
	    ok=0; \
	    for x in $$(find $$m/build/test-results/cborDatasetTest -name 'TEST-*.xml' -newer "$$stamp" 2>/dev/null); do \
	      n=$$(sed -n 's/.*<testsuite [^>]*tests="\([0-9]*\)".*/\1/p' "$$x" | head -1); \
	      [ "$${n:-0}" -ge 1 ] && ok=1; \
	    done; \
	    [ $$ok = 1 ] || { echo "cbor-dataset-check: $$m ran no cborDatasetTest in this run (class renamed or untagged?)" >&2; exit 1; }; \
	    echo "cbor-dataset-check: $$m executed its dataset test"; \
	  done

# Triage commits only: rewrites the acknowledged files (keeping each surviving entry's status).
cbor-dataset-baseline:
	@conformance/cbor-dataset/fetch.sh --verify
	$(GRADLE) --no-daemon --continue -Dcbor.dataset.writeBaseline=true \
	  :ledger-conway:cborDatasetTest :ledger-dijkstra:cborDatasetTest

# Node-diversity-conformance reports (conformance/ndc/README.md): bean's results in the report format
# of pragma-org/node-diversity-conformance, written to build/reports/ndc/<scenario>.json. `ndc-fetch`
# is the ONLY target that touches the network; every other one verifies the pinned cache first and
# fails, naming `make ndc-fetch`, when it is absent. None is a check/policy-check prerequisite, and
# nothing is published. `ndc-turbo` is opt-in and bounded by NDC_TURBO_TIMEOUT.
NDC_REPORTS := build/reports/ndc
NDC_TURBO_TIMEOUT ?= 14400
ndc-fetch:
	@conformance/ndc/fetch.sh

ndc-reports: ndc-cbor ndc-uplc ndc-ledger
	@$(MAKE) --no-print-directory ndc-validate

ndc-cbor:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@GRADLE='$(GRADLE)' conformance/ndc/cbor.sh $(NDC_REPORTS)

ndc-uplc:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@GRADLE='$(GRADLE)' conformance/ndc/uplc.sh $(NDC_REPORTS)

ndc-ledger:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@GRADLE='$(GRADLE)' conformance/ndc/ledger.sh $(NDC_REPORTS)

ndc-ledger-baseline:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@GRADLE='$(GRADLE)' NDC_LEDGER_BASELINE=1 conformance/ndc/ledger.sh $(NDC_REPORTS)

ndc-turbo:
	@conformance/ndc/fetch.sh --verify
	@GRADLE='$(GRADLE)' NDC_TURBO_TIMEOUT='$(NDC_TURBO_TIMEOUT)' conformance/ndc/turbo.sh $(NDC_REPORTS)

ndc-validate:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@python3 conformance/ndc/validate.py --schemas .cache/ndc/pragma/scenarios $(NDC_REPORTS)

ndc-preview:
	@NDC_SKIP_TURBO=1 conformance/ndc/fetch.sh --verify
	@conformance/ndc/preview.sh $(NDC_REPORTS) $(or $(NDC_PREVIEW_DIR),.cache/ndc/preview)

# The vendored UPLC corpus under plutus-uplc/conformance/ is what `make check` judges the evaluator
# against, offline. This checks that ORACLE for drift: clone current upstream, report what changed,
# re-run ConformanceTest against it. NETWORK -- deliberately not a check/policy-check prerequisite.
#
#   make conformance-upstream [SUBSET=builtin/semantics] [DEST=<clone dir>]
conformance-upstream:
	@SUBSET='$(SUBSET)' DEST='$(DEST)' scripts/conformance-upstream.sh $(CONFORMANCE_UPSTREAM_ARGS)

# Runs gitleaks over the git-TRACKED tree only (never build output or untracked residue — see
# .gitignore) and verifies every .gitleaksignore row still points at the exact content its
# .gitleaksignore.sha256 digest was recorded against, so a stale allow-list entry can't silently
# keep masking a secret whose value has since changed underneath it. Also runs as a
# policy-check prerequisite (a secret is a boundary/legal problem, unlike test-pairing/tech-debt
# below); this target exists so it can be run standalone too.
secret-scan:
	@scripts/secret-scan.sh

# BEAN-AR2-29: the push-secret gate is the whole compensating control for a live, deliberately
# unrotated credential, and it protects exactly one thing — a clone that installed it. A clone that
# never ran `install-hooks`, a `core.hooksPath` pointing elsewhere, and a hand-edited hook that no
# longer calls the gate are all silent: every other gate stays green and the first symptom is the
# push that publishes the key. This makes that state loud.
#
# Deliberately NOT a policy-check prerequisite, for the same reason tech-debt-check and
# test-pairing-check are not: a CI checkout legitimately has no hooks installed, and wiring an
# unavoidable red into the publication-boundary gate is how gates get switched off.
#
# It proves the hook is ARMED. It cannot prove it will be consulted: `git push --no-verify` bypasses
# every pre-push hook and no repository content can prevent that. The controls that bind regardless
# of the client are server-side; the fix that ends the exposure is rotating the key.
push-gate-check:
	@scripts/test/push-gate-installed-test.sh
	@scripts/check-push-gate-installed.sh
	@# The notebooks' clean filter (.gitattributes): `git add` stores a notebook without outputs.
	@git config filter.nbstrip.clean 'python3 -B scripts/notebook_tool.py strip'
	@git config filter.nbstrip.smudge cat
	@printf 'configured the nbstrip clean filter for notebooks/*.nb/*.ipynb\n'

# The committed governance hooks live at scripts/hooks/ (tracked, reconstructible) because
# .git/hooks/* is never tracked by Git. Re-run this after cloning or after `git init` resets
# .git/hooks. Symlinks (not copies) so edits to scripts/hooks/* take effect without re-running.
install-hooks:
	@mkdir -p .git/hooks
	@for hook in scripts/hooks/*; do \
	  name=$$(basename "$$hook"); \
	  ln -sf "../../scripts/hooks/$$name" ".git/hooks/$$name"; \
	  printf 'installed .git/hooks/%s -> scripts/hooks/%s\n' "$$name" "$$name"; \
	done
	@# Verify rather than assume: `core.hooksPath` set elsewhere makes every symlink above inert,
	@# and the installer would still have printed success for each one (AR2-29).
	@scripts/check-push-gate-installed.sh
	@# The notebooks' clean filter (.gitattributes): `git add` stores a notebook without outputs.
	@git config filter.nbstrip.clean 'python3 -B scripts/notebook_tool.py strip'
	@git config filter.nbstrip.smudge cat
	@printf 'configured the nbstrip clean filter for notebooks/*.nb/*.ipynb\n'

# Emit a pool's Dijkstra Leios voting-key registration certificate (on-chain tag 19,
# cardano-ledger#6048) as CBOR hex, from that pool's key directory. Local, offline, read-only: it
# reads cold.vkey/opcert.cert and leios-bls.skey and prints bytes. It does NOT build, sign, or
# submit a transaction — the cold SIGNING key is not something this repository handles.
#
#   make leios-key-cert POOL_KEYS=~/bean/keys-leios/bean2 [PUBKEY=<hex96>] [OUT=bean2-tag19.hex]
#
# Name the network with DIJKSTRA_GENESIS=<its dijkstra-genesis.json> (preferred) or PROTOTYPE=w35|w36:
# the Leios generation decides the proof-of-possession tag (W35 SIGNING_SUITE, W36 POP_SUITE), and a
# genesis naming no known generation is refused. With neither, the old default applies and the
# output says which tag it used. POP_DST=sig|pop still overrides the tag outright.
#
# PUBKEY selects one key when the pool holds a prototype-2026w38 rotation PAIR. The tool prints
# every key it finds and refuses to choose, because a pool certificate is a full replacement of
# leios_key: registering the superseded half rolls the pool back onto an expiring key and mutes it
# with no error anywhere (L-KEYREG1ST). Run it once without PUBKEY to read the keys, then again
# naming the one to register.
leios-key-cert:
	@test -n "$(POOL_KEYS)" || { printf 'set POOL_KEYS=<pool key directory>\n' >&2; exit 1; }
	@gradle --no-daemon :node-app:leiosKeyCert \
	  $(if $(POP_DST),-Dcardano.bean.leios.pop.dst=$(POP_DST),) \
	  -PleiosKeyCertArgs="--pool-keys $(POOL_KEYS)$(if $(PUBKEY), --pubkey $(PUBKEY),)$(if $(OUT), --out $(OUT),)$(if $(PROTOTYPE), --prototype $(PROTOTYPE),)$(if $(DIJKSTRA_GENESIS), --dijkstra-genesis $(DIJKSTRA_GENESIS),)"

# Offline replay of settled Mithril blocks through BlockValidator, every monitored rule in count
# mode (and the script-purpose plan in count mode). Does not flip an enforcement default.
# Fetch first: scripts/fetch-mithril-epoch.sh --network preview --epoch N --immutable N --chunks 42 --out DIR
#   make monitored-soak SNAPSHOT=DIR/ancillary CHUNKS=DIR/immutable OUT=report.json NETWORK=preview
NETWORK ?= preview
monitored-soak:
	@test -n "$(SNAPSHOT)" || { printf 'set SNAPSHOT=<ledger dir or ancillary dir>\n' >&2; exit 2; }
	@test -n "$(CHUNKS)" || { printf 'set CHUNKS=<immutable chunk dir>\n' >&2; exit 2; }
	@test -n "$(OUT)" || { printf 'set OUT=<report.json>\n' >&2; exit 2; }
	nice -n 10 $(GRADLE) --no-daemon --max-workers=2 :node-app:monitoredSoak \
	  -PsoakArgs="--snapshot $(SNAPSHOT) --chunks $(CHUNKS) --network $(NETWORK) --out $(OUT)$(if $(WORK), --work $(WORK),)"

# Same replay as monitored-soak, and a JSON row at every epoch boundary it crosses:
# mark/set/go per-pool stake, pots, reward update, proposal-deposit total. SIGMA is that file.
#   make sigma-oracle-soak SNAPSHOT=DIR CHUNKS=DIR OUT=report.json SIGMA=sigma.json NETWORK=preview
# Optional H1 check at the boundary into E+1: CSD_VECTOR=<published csd-E.json> [CSD_ROOT=<certified root hex>]
sigma-oracle-soak:
	@test -n "$(SNAPSHOT)" || { printf 'set SNAPSHOT=<ledger dir or ancillary dir>\n' >&2; exit 2; }
	@test -n "$(CHUNKS)" || { printf 'set CHUNKS=<immutable chunk dir>\n' >&2; exit 2; }
	@test -n "$(OUT)" || { printf 'set OUT=<report.json>\n' >&2; exit 2; }
	@test -n "$(SIGMA)" || { printf 'set SIGMA=<sigma.json>\n' >&2; exit 2; }
	nice -n 10 $(GRADLE) --no-daemon --max-workers=2 :node-app:monitoredSoak \
	  -PsoakArgs="--snapshot $(SNAPSHOT) --chunks $(CHUNKS) --network $(NETWORK) --out $(OUT) --sigma-out $(SIGMA)$(if $(WORK), --work $(WORK),)$(if $(CSD_VECTOR), --csd-vector $(CSD_VECTOR)$(if $(CSD_ROOT), --csd-root $(CSD_ROOT),),)"

# The catch-up parity gate (workstream FS-W3 of lode/plan/2026-10-07-fast-sync-node-default.md, review R4).
# Two drivers boot the PRODUCTION composition from the same snapshot and feed it the same real blocks:
# the conventional catch-up (the follower's checks and follow sink) and the settled catch-up stage
# (SettledCatchUpStore over the core sink, then the stage's nonce checkpoint). Both then continue
# through the volatile tail with the follow sink, roll back ROLLBACK blocks and re-apply them. State
# digests (chain, UTxO, stake and governance, Praos nonce checkpoint, settled ledger checkpoint and
# pulser sidecar) are compared at the handoff, after the first adoption, at every epoch boundary and
# freeze slot crossed, at the end of the tail and after the rollback. Offline: no peer is dialed.
#   make catch-up-parity SNAPSHOT=DIR/ancillary CHUNKS=DIR/immutable GENESIS=mainnet-shelley-genesis.json NETWORK=mainnet
# Variables: NETWORK (preview unless set; the mainnet span needs NETWORK=mainnet), WORK (scratch dir; default $${TMPDIR:-/tmp}/catch-up-parity), TAIL (1000
# blocks the follower applies after the handoff), ROLLBACK (1100, deeper than TAIL so it reaches into the
# stage's span; must stay below k), LIMIT (use only the first LIMIT blocks; 0 = all).
PARITY_WORK ?= $(or $(WORK),$${TMPDIR:-/tmp}/catch-up-parity)
PARITY_TAIL ?= 1000
PARITY_ROLLBACK ?= 1100
PARITY_LIMIT ?= 0
PARITY_COMMON = --snapshot $(SNAPSHOT) --chunks $(CHUNKS) --network $(NETWORK) --shelley-genesis $(GENESIS) --tail $(or $(TAIL),$(PARITY_TAIL)) --limit $(or $(LIMIT),$(PARITY_LIMIT))
PARITY_VARIANT_FLAGS = --no-utxo-scan --no-settled
PARITY_GRADLE = nice -n 10 $(GRADLE) --no-daemon --max-workers=2 :node-app:catchUpParity

catch-up-parity-check-vars:
	@test -n "$(SNAPSHOT)" || { printf 'set SNAPSHOT=<ledger dir or ancillary dir>\n' >&2; exit 2; }
	@test -n "$(CHUNKS)" || { printf 'set CHUNKS=<immutable chunk dir>\n' >&2; exit 2; }
	@test -n "$(GENESIS)" || { printf 'set GENESIS=<shelley-genesis.json of the network>\n' >&2; exit 2; }

catch-up-parity: catch-up-parity-check-vars ## conventional vs settled catch-up stage on a real span, digests compared
	@mkdir -p "$(PARITY_WORK)"
	$(PARITY_GRADLE) -PparityArgs="--driver conventional $(PARITY_COMMON) --rollback $(or $(ROLLBACK),$(PARITY_ROLLBACK)) --work $(PARITY_WORK)/conventional --out $(PARITY_WORK)/conventional.digest"
	$(PARITY_GRADLE) -PparityArgs="--driver stage $(PARITY_COMMON) --rollback $(or $(ROLLBACK),$(PARITY_ROLLBACK)) --work $(PARITY_WORK)/stage --out $(PARITY_WORK)/stage.digest"
	$(PARITY_GRADLE) -PparityArgs="--compare $(PARITY_WORK)/conventional.digest $(PARITY_WORK)/stage.digest"

# The fault variants (plan 5.1): a changed body and a bad KES signature at block FAULT_AT, and a
# kill-and-resume after RESTART_AT stored blocks. The stage must stop before the bad block with the
# conventional state of the last whole batch before it (the conventional run is limited to what the
# stage stored), and the resumed stage must equal the uninterrupted conventional run.
FAULT_AT ?= 150
RESTART_AT ?= 300
catch-up-parity-variants: catch-up-parity-check-vars ## fault (body, KES) and kill-and-resume variants of catch-up-parity
	@mkdir -p "$(PARITY_WORK)"
	@set -e; for kind in body kes; do \
	  $(PARITY_GRADLE) -PparityArgs="--driver stage $(PARITY_COMMON) $(PARITY_VARIANT_FLAGS) --limit $$(( $(FAULT_AT) + 50 )) --tail 0 --fault $$kind@$(FAULT_AT) --work $(PARITY_WORK)/fault-$$kind --out $(PARITY_WORK)/fault-$$kind.digest"; \
	  stored=$$(sed -n 's/^run.stored=//p' $(PARITY_WORK)/fault-$$kind.digest); \
	  grep -q '^run.refusal=' $(PARITY_WORK)/fault-$$kind.digest || { echo "the stage did not refuse the $$kind fault"; exit 1; }; \
	  $(PARITY_GRADLE) -PparityArgs="--driver conventional $(PARITY_COMMON) $(PARITY_VARIANT_FLAGS) --limit $$stored --tail 0 --no-handoff --work $(PARITY_WORK)/prefix-$$kind --out $(PARITY_WORK)/prefix-$$kind.digest"; \
	  $(PARITY_GRADLE) -PparityArgs="--compare $(PARITY_WORK)/prefix-$$kind.digest $(PARITY_WORK)/fault-$$kind.digest"; \
	done
	$(PARITY_GRADLE) -PparityArgs="--driver conventional $(PARITY_COMMON) $(PARITY_VARIANT_FLAGS) --limit $$(( $(RESTART_AT) + 200 )) --tail 100 --work $(PARITY_WORK)/restart-conventional --out $(PARITY_WORK)/restart-conventional.digest"
	$(PARITY_GRADLE) -PparityArgs="--driver stage $(PARITY_COMMON) $(PARITY_VARIANT_FLAGS) --limit $$(( $(RESTART_AT) + 200 )) --tail 100 --restart-after $(RESTART_AT) --work $(PARITY_WORK)/restart-stage --out $(PARITY_WORK)/restart-stage.digest"
	$(PARITY_GRADLE) -PparityArgs="--compare $(PARITY_WORK)/restart-conventional.digest $(PARITY_WORK)/restart-stage.digest"

# The settled ledger checkpoint (and its pulser sidecar) is written at the tip minus k, and only once the
# settled tip is past the handoff block H, so the tail must be deeper than k (TAIL > k) for it to exist at
# all; a rollback into the stage's span is then impossible (it must stay below k). This target is the
# complement of catch-up-parity: the follower's checks are off (--no-checks, the applier alone, minutes
# instead of hours on mainnet) because it compares the state the two apply paths leave, including the
# settled checkpoint and the pulser sidecar. SETTLED_TAIL defaults to 2200 (mainnet k = 2160).
SETTLED_TAIL ?= 2200
catch-up-parity-settled: catch-up-parity-check-vars ## settled ledger checkpoint and pulser sidecar parity (tail deeper than k, checks off)
	@mkdir -p "$(PARITY_WORK)"
	$(PARITY_GRADLE) -PparityArgs="--driver conventional --snapshot $(SNAPSHOT) --chunks $(CHUNKS) --network $(NETWORK) --shelley-genesis $(GENESIS) --no-checks --tail $(SETTLED_TAIL) --rollback 2100 --limit $(or $(LIMIT),$(PARITY_LIMIT)) --work $(PARITY_WORK)/settled-conventional --out $(PARITY_WORK)/settled-conventional.digest"
	$(PARITY_GRADLE) -PparityArgs="--driver stage --snapshot $(SNAPSHOT) --chunks $(CHUNKS) --network $(NETWORK) --shelley-genesis $(GENESIS) --no-checks --tail $(SETTLED_TAIL) --rollback 2100 --limit $(or $(LIMIT),$(PARITY_LIMIT)) --work $(PARITY_WORK)/settled-stage --out $(PARITY_WORK)/settled-stage.digest"
	$(PARITY_GRADLE) -PparityArgs="--compare $(PARITY_WORK)/settled-conventional.digest $(PARITY_WORK)/settled-stage.digest"

publish release deploy materialize:
	@printf '%s\n' 'SEPARATE_AUTHORITY_REQUIRED' >&2
	@exit 1

# ---- man pages (flag registry -> docs/man) --------------------------------------------------
# The generator and the registry are dependency-free Java under node-app/.../node/cli, compiled
# with plain javac so this needs no Gradle run (CI calls `make man-check`).
MAN_SRC = node-app/src/main/java/com/zw3rk/bean/node/cli
MAN_SYSPROPS = lode/research/multi-network/system-properties.md
MAN_BUILD = build/man-generator

man: ## regenerate docs/man/*.1 from the CLI flag registry and system-properties.md
	@mkdir -p "$(MAN_BUILD)"
	@javac -d "$(MAN_BUILD)" $(MAN_SRC)/*.java
	@java -cp "$(MAN_BUILD)" com.zw3rk.bean.node.cli.ManPageGenerator docs/man "$(MAN_SYSPROPS)"
	@echo "man: wrote docs/man/*.1"

man-check: ## fail when the committed docs/man pages differ from a fresh generation
	@mkdir -p "$(MAN_BUILD)/fresh"
	@javac -d "$(MAN_BUILD)" $(MAN_SRC)/*.java
	@java -cp "$(MAN_BUILD)" com.zw3rk.bean.node.cli.ManPageGenerator "$(MAN_BUILD)/fresh" "$(MAN_SYSPROPS)"
	@diff -ru docs/man "$(MAN_BUILD)/fresh" >/dev/null || { \
	  diff -ru docs/man "$(MAN_BUILD)/fresh" | head -40; \
	  echo "man-check: docs/man is stale; run 'make man' and commit the result" >&2; exit 1; }
	@echo "man-check: docs/man is current"

# ---- bean distribution tarballs (work-order A1) ------------------------------------------------
# Deterministic, architecture-neutral runtime tarballs plus the flake tarball served at
# https://bean.zw3rk.com/flake/. Natives are NOT bundled: the nix bean-node package links
# them from nixpkgs. Never uploads anything; publishing needs separate authority.
BEAN_SOURCE_SHA ?= $(shell git rev-parse --verify "HEAD^{commit}")
BEAN_DIST_OUT ?= build/dist
BEAN_DIST_SYSTEMS ?= aarch64-darwin x86_64-linux aarch64-linux
BEAN_DIST_VERSION = $(shell python3 -c 'import json;print(json.load(open("nix/bean-release.json"))["version"])' 2>/dev/null || echo "0.1.0-cut.$(shell git rev-parse --short HEAD)")
# The builder refuses a dirty tree unless BEAN_ALLOW_DIRTY=1 (jars must still be
# version-bound to BEAN_SOURCE_SHA; dirt is recorded in the tarball README).
BEAN_ALLOW_DIRTY ?= 0
BEAN_DIRTY_FLAG = $(if $(filter 1,$(BEAN_ALLOW_DIRTY)),--allow-dirty)

.PHONY: bean-dist-tar bean-flake-tar

bean-dist-tar: ## build bean-<version>-<system>.tar.gz for BEAN_DIST_SYSTEMS into BEAN_DIST_OUT
	@for sys in $(BEAN_DIST_SYSTEMS); do \
	  scripts/make-bean-dist-tarball.sh --source-sha "$(BEAN_SOURCE_SHA)" \
	    --system "$$sys" --output-dir "$(BEAN_DIST_OUT)" $(BEAN_DIRTY_FLAG); \
	done

bean-flake-tar: ## build the bean-<version>.tar.gz flake tarball into BEAN_DIST_OUT
	@scripts/make-bean-flake-tarball.sh --version "$(BEAN_DIST_VERSION)" --output-dir "$(BEAN_DIST_OUT)"

# ===== BEGIN agent C: turbo-sync end-to-end and nightly perf (docs/CI wave) ===========================
.PHONY: turbo-sync-e2e bench-nightly bench-compare bench-baseline

## turbo-sync-e2e: certified Mithril chunks -> turbo chunk sync == conventional fold == pinned tip/UTxO digest (bounded, ~10 min cold, offline when TURBO_E2E_CACHE is warm)
# Inputs: the first TURBO_E2E_CHUNKS chunks of TURBO_E2E_NETWORK (preprod) from the Mithril CDN, each
# checked against the aggregator-certified digest list (certificate chain + bundled genesis key), kept in
# TURBO_E2E_CACHE (default build/e2e-cache/turbo-sync; cache that directory in CI, keyed on network and
# chunk count). Pinned expectation: config/e2e/turbo-sync-<network>.expected (rewrite with
# TURBO_E2E_ARGS=--update-expected). Runbook: lode/runbooks/turbo-sync-e2e.md.
TURBO_E2E_NETWORK ?= preprod
TURBO_E2E_CHUNKS ?= 1200
TURBO_E2E_CACHE ?= $(CURDIR)/build/e2e-cache/turbo-sync
TURBO_E2E_TIMEOUT ?= 2700
TURBO_E2E_HEAP ?= 2g
TURBO_E2E_ARGS ?=
turbo-sync-e2e: SHELL := bash
turbo-sync-e2e:
	@mkdir -p build/e2e '$(TURBO_E2E_CACHE)'
	timeout -k 30 $(TURBO_E2E_TIMEOUT) $(GRADLE) --no-daemon --max-workers=2 :node-app:turboSyncE2e \
	  -PturboHeap=$(TURBO_E2E_HEAP) \
	  -Pe2eArgs="--network $(TURBO_E2E_NETWORK) --chunks $(TURBO_E2E_CHUNKS) --cache $(TURBO_E2E_CACHE) --expected config/e2e/turbo-sync-$(TURBO_E2E_NETWORK).expected $(TURBO_E2E_ARGS)" \
	  2>&1 | tee build/e2e/turbo-sync.log; test $${PIPESTATUS[0]} -eq 0

## bench-nightly: short JMH profile of a runner-stable subset -> build/bench/nightly-<flavour>.json (+ .meta); BENCH_JAVA=<java> runs another JDK (GraalVM)
# Subset: Ed25519 verify, block decode, cert-state fold (n=450), block packer (250/1000), UTxO lookup
# (1k/100k), witness verify (256, serial). Single-threaded or CPU-bound and allocation-light; the
# mempool and parallel benches are left to the full `gradle :benchmark:jmh` (they need 6 GB and cores).
# 2 forks x (3 x 1 s warm-up, 5 x 1 s measurement): every fork warms up before it is measured, and
# the error bars span forks. Never compare a nightly run with a different flavour or machine.
BENCH_FLAVOR ?= $(if $(BENCH_JAVA),graal,hotspot)
BENCH_OUT ?= $(CURDIR)/build/bench
BENCH_INCLUDE ?= Ed25519VerifyBench|BlockDecodeBench|CertStateFoldBench|BlockPackerBench|UtxoLookupBench|WitnessVerifyBench
BENCH_PARAMS ?= -p candidates=250,1000 -p n=450 -p entries=1000,100000 -p witnessCount=256 -p mode=serial
BENCH_JMH ?= -f 2 -wi 3 -w 1 -i 5 -r 1
BENCH_TIMEOUT ?= 1500
bench-nightly: SHELL := bash
bench-nightly:
	@mkdir -p '$(BENCH_OUT)'
	timeout -k 30 $(BENCH_TIMEOUT) $(GRADLE) --no-daemon --max-workers=1 :benchmark:jmh \
	  $(if $(BENCH_JAVA),-PjmhJava=$(BENCH_JAVA),) \
	  -PjmhArgs="$(BENCH_JMH) $(BENCH_PARAMS) -jvmArgsAppend --enable-native-access=ALL-UNNAMED -rf json -rff $(BENCH_OUT)/nightly-$(BENCH_FLAVOR).json $(BENCH_INCLUDE)" \
	  2>&1 | tee '$(BENCH_OUT)/nightly-$(BENCH_FLAVOR).log'; test $${PIPESTATUS[0]} -eq 0
	@{ echo "runner=$(BENCH_RUNNER)"; echo "machine=$(BENCH_MACHINE)"; echo "flavour=$(BENCH_FLAVOR)"; \
	   echo "generated=$$(date -u +%Y-%m-%dT%H:%M:%SZ)"; } > '$(BENCH_OUT)/nightly-$(BENCH_FLAVOR).meta'
	@echo "wrote $(BENCH_OUT)/nightly-$(BENCH_FLAVOR).json"

# The runner label names the baseline file: config/perf/baseline-<runner>[-<flavour>].json. Set
# BENCH_RUNNER in CI (e.g. github-ubuntu-24.04-2core); locally it is derived from the OS and CPU.
BENCH_RUNNER ?= local-$(shell uname -s | tr A-Z a-z)-$(shell uname -m)
BENCH_MACHINE ?= $(shell { sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2; } | sed 's/^ *//') $(shell { sysctl -n hw.ncpu 2>/dev/null || nproc; }) cpus $(shell uname -sr)
BENCH_BASELINE ?= $(CURDIR)/config/perf/baseline-$(BENCH_RUNNER)-$(BENCH_FLAVOR).json
BENCH_THRESHOLD ?= 0.25

## bench-compare: compare build/bench/nightly-<flavour>.json with the committed baseline; exit 1 only on a >25% regression beyond the error bars (BENCH_REQUIRE=1: also fail when no baseline)
bench-compare:
	@python3 -I scripts/bench-nightly-compare.py compare '$(BENCH_BASELINE)' '$(BENCH_OUT)/nightly-$(BENCH_FLAVOR).json' \
	  --threshold $(BENCH_THRESHOLD) $(if $(BENCH_REQUIRE),--require-baseline,)

## bench-baseline: wrap the last bench-nightly result as config/perf/baseline-<runner>-<flavour>.json (review the numbers, then commit)
bench-baseline:
	@mkdir -p config/perf
	@python3 -I scripts/bench-nightly-compare.py wrap '$(BENCH_OUT)/nightly-$(BENCH_FLAVOR).json' '$(BENCH_BASELINE)' \
	  --runner '$(BENCH_RUNNER)' --machine '$(BENCH_MACHINE)' --generated "$$(date -u +%Y-%m-%dT%H:%M:%SZ)"
# ===== END agent C ====================================================================================

# --- walkthrough notebooks (notebooks/<name>.nb/: flake.nix = harness only, notebook.py = source) --
NB ?= install
NOTEBOOK_GENERATORS := $(wildcard notebooks/*.nb/notebook.py)

notebook:
	@for gen in $(NOTEBOOK_GENERATORS); do python3 -B "$$gen" && printf 'generated %s\n' "$$gen"; done

notebook-strip:
	@python3 -B scripts/notebook_tool.py strip $(filter-out %/executed.ipynb,$(wildcard notebooks/*.nb/*.ipynb))

# A committed notebook must be output-free AND exactly what its generator writes, so the .ipynb can
# never drift from notebook.py (edit the generator, run `make notebook`, commit both).
notebook-check:
	@python3 -B scripts/notebook_tool.py check-clean $(filter-out %/executed.ipynb,$(wildcard notebooks/*.nb/*.ipynb))
	@set -e; tmp=$$(mktemp -d); trap 'rm -rf "$$tmp"' EXIT; \
	for gen in $(NOTEBOOK_GENERATORS); do \
	  dir=$$(dirname "$$gen"); nb="$$dir/$$(basename "$$dir" .nb).ipynb"; \
	  python3 -B "$$gen" "$$tmp/out.ipynb"; \
	  cmp -s "$$tmp/out.ipynb" "$$nb" || { printf '%s is not what %s writes: run make notebook\n' "$$nb" "$$gen" >&2; exit 1; }; \
	done
	@printf 'notebooks: output-free and reproduced by their generators\n'

# Execute one walkthrough headless inside its harness flake (JupyterLab + Bash kernel only), then
# verify it: every cell ran, no error, every marker of notebooks/<NB>.nb/markers.txt in the outputs.
notebook-run:
	@test -f notebooks/$(NB).nb/$(NB).ipynb || { echo 'usage: make notebook-run NB=install|mithril-sync' >&2; exit 2; }
	@cd notebooks/$(NB).nb && rm -f executed.ipynb executed.md && \
	  nix develop -c jupyter nbconvert --to notebook --execute \
	    --ExecutePreprocessor.timeout=21600 --ExecutePreprocessor.allow_errors=True \
	    --output executed.ipynb $(NB).ipynb; \
	  python3 -B ../../scripts/notebook_tool.py verify executed.ipynb --title '$(NB).nb' \
	    --markers-file markers.txt --markdown executed.md
