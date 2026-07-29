# cardano-bean — primary entrypoint. Run `make` (or `make help`) for the menu.
#
# Every real action is delegated to the nix dev shell (`nix develop -c …`), so a
# bare checkout + nix is all that is ever required. See flake.nix / CLAUDE.md.

.DEFAULT_GOAL := help
SHELL := bash

#=== Configuration (override on the CLI, e.g. `make test MODULE=cbor`) =========
MAIN_BRANCH   ?= master              # IOG convention; see lode/decisions/0001.
REPO          ?= angerman/cardano-bean
NETWORK       ?= preview             # preview | preprod | mainnet
MODULE        ?=                     # restrict a task to one Gradle module
COMMIT_RITUAL ?= 50                  # rule 7: tech-debt sweep cadence (commits)
POOL_DIR      ?= devnet/data/pools-keys/pool1  # pool keys for `forge-serve`
EPOCH_NONCE   ?=                     # genesis epoch nonce (hex) — required by `forge-serve`
FORGE_PORT    ?= 4001                # N2N listen port for `forge-serve`
FORGE_MAGIC   ?= 42                  # testnet magic for `forge-serve`
FORGE_FDEN    ?= 10                  # activeSlotsCoeff denominator (f = 1/FORGE_FDEN)
TX_FILE       ?=                     # optional: tx CBOR hex (one/line) to forge into the first block
N2C_SOCKET    ?= db/node.socket      # Unix socket for `n2c-serve` (cardano-cli --socket-path)
N2C_MAGIC     ?= 2                    # network magic for `n2c-serve` (Preview)
STK_SOCKET    ?= /tmp/oracle.socket  # `staking-crosscheck-capture` node socket (oracle or bean)
STK_OUT       ?= /tmp/staking-goldens # `staking-crosscheck-capture` goldens output dir
STK_CREDS     ?=                     # `staking-crosscheck-capture` creds (K:hex,S:hex,…); empty ⇒ empty set
SNAPSHOT      ?=                     # snapshot dir for `make node` (auto-discovered if unset)
DB_DIR        ?= node-app/db/$(NETWORK)  # node state dir for `make utxo-health` (where `make node` writes)
START         ?=                     # `make snapshot START=<immutable#>` ⇒ minimal (bean-only) fetch; empty ⇒ full (oracle)
EPOCHS        ?= 1                   # `make soak` gate: epoch boundaries with zero divergence
INTERVAL      ?= 60                  # `make soak` seconds between tip/pparams cross-checks
WALLET_ARGS   ?=                     # Additional args for `make wallet-cli` (e.g. "mnemonic-gen")
WALLET_SOCKET ?= db/node.socket      # N2C socket path for `make wallet` — match with `make n2c-serve`
RELAY_UPSTREAM ?=                    # `make relay` upstream bean host:port (e.g. 10.2.0.4:3001) — required
RELAY_LISTEN  ?= 3001                # `make relay` public fan-out listen port
NET_ARGS      ?=                     # `make net-fork-scan`/`am-i-forked` args after the subcommand (see NetworkForkMain)
SENTRY_CONF   ?= config/sentry.properties  # bean-sentry config file (see config/sentry.properties.example)
SENTRY_PEERS  ?=                     # `make sentry` peers override (host:port,host:port); else from SENTRY_CONF
COLLECTOR_URL ?=                     # `make sentry` central-ingest URL; else local events.jsonl (or SENTRY_CONF)
INGEST_CONF   ?= config/sentry-ingest.properties  # bean-sentry-ingest config (see *.example)
INGEST_PORT   ?=                     # `make sentry-ingest` port override; else from INGEST_CONF (default 8666)
INGEST_DATA   ?=                     # `make sentry-ingest` data-dir override (raw/ + events.jsonl)
ENRICHER_CONF ?= config/sentry-enricher.properties  # bean-sentry-enricher config (see *.example)
ENRICHER_DATA ?=                     # `make sentry-enricher` data dir (the ingest's data dir)
ENRICHER_OUT  ?=                     # `make sentry-enricher` output dir for enriched JSONL
ENRICHER_INTERVAL ?=                 # `make sentry-enricher` poll ms; 0 = one-shot backfill then exit
FORK_CONF     ?= config/sentry-forktracker.properties  # bean-sentry-forktracker config (see *.example)
FORK_DATA     ?=                     # `make sentry-forktracker` data dir (the ingest's data dir)
FORK_OUT      ?=                     # `make sentry-forktracker` output dir for fork_events.jsonl
FORK_INTERVAL ?=                     # `make sentry-forktracker` poll ms; 0 = one-shot then exit
# Benchmark / measurement harness — lode/plan/sync-measurement-harness.md
IMMUTABLE     ?=                     # `corpus-export` ImmutableDb file (e.g. node-app/db/preview/immutable)
FROM_BLOCK    ?=                     # `corpus-export` first block number (its predecessor = the snapshot point)
FROM_SNAPSHOT ?=                     # `corpus-export` snapshot dir to follow (derives FROM_BLOCK; alt to FROM_BLOCK)
COUNT         ?= 4096                # `corpus-export` number of blocks to capture
OUT           ?=                     # output path (corpus dir for export; metrics.json for bench-replay)
CORPUS        ?=                     # corpus dir for `bench-replay`
SNAPSHOT_DIR  ?=                     # snapshot dir the corpus follows (state + tables) for `bench-replay`
BENCH_VALIDATE ?= none               # `bench-replay` validation level: none | monitor | enforce
BENCH_RUNS    ?= 5                   # `bench-replay` passes (run 0 is warm-up, excluded from the summary)
# From-genesis phase-2 soak — ADR-0027 / lode/plan/from-genesis-phase2-soak.md
BYRON_GENESIS  ?=                    # `genesis-phase2` byron-genesis.json (seeds the from-genesis UTxO)
CONWAY_SNAPSHOT ?=                   # `genesis-phase2` Conway snapshot dir (its state seeds the V3 cost model)
VERIFY        ?=                     # `sync-master` post-rebase gate (default "gradle assemble"; "gradle build" full; "true" skips)
NODE_DIST_OUT ?=                     # new external directory for `make dist`
NODE_DIST_REPOSITORY ?=              # verified distribution repository for `make dist-verify`/`dist-extract`
NODE_DIST_EXTRACT_OUT ?=             # new external directory for `make dist-extract`
NODE_DIST_EXTRACTED ?=               # verified extracted distribution for `make dist-consumer-test`
REJECT_SOCKET ?=                     # `reject-diff` stock cardano-node N2C socket (HE-D6)
REJECT_MAGIC  ?= 2                    # `reject-diff` network magic (Preview=2, Preprod=1, Mainnet=764824073)
SCAN_BEAN_BASE ?= http://127.0.0.1:1444  # `scan-diff` bean CardanoscanHttpServer base (also $1 to the script)
# `scan-diff` live oracle: SCAN_ORACLE_KEY (cardanoscan apiKey; unset ⇒ self-check only) + SCAN_ORACLE_BASE;
# entity selectors SCAN_BLOCK_HASH/SCAN_TX_HASH/SCAN_POOL_ID/SCAN_ASSET_ID flow through the env — see USAGE.md.
# `scan-sweep` sampling knobs (all env, all optional): SWEEP_BLOCKS/SWEEP_STRIDE/SWEEP_SEED/SWEEP_TX_PER_BLOCK/
# SWEEP_POOLS/SWEEP_ASSETS/SWEEP_ACCOUNTS/SWEEP_MAX_DIVERGENCES/SWEEP_EMIT_GOLDEN/OUT_DIR — see USAGE.md.

NIX           := nix develop --accept-flake-config -c
GRADLE        := $(NIX) gradle
# node + wrangler devShell for cloud/coordinator-cf (the '\#' is a literal '#'; a bare # is a make comment)
NIX_CF        := nix develop --accept-flake-config .\#coordinator-cf -c
NIX_FLY       := nix develop --accept-flake-config .\#sentry-fly -c   # flyctl for cloud/sentry-fly
# `:module:task` when MODULE is set, else the aggregate `task`.
MOD            = $(if $(MODULE),:$(MODULE):,)

#=== Cosmetics =================================================================
C_RST := \033[0m
C_B   := \033[1m
C_DIM := \033[2m
C_CY  := \033[36m

.PHONY: help env build test test-unit test-property test-integration test-watch \
        conformance-upstream conformance-ogmios \
        cut-materializer-check distribution-proof-shellcheck \
        lint format jextract run relay forge-serve dist dist-index dist-linux-aarch64 clean docs docs-check notebook \
        dist-verify dist-extract dist-test dist-consumer-test \
        repo-init ci-local tech-debt-check license-check commit-check verify-rules verify-rejects \
        native-access-check dep-direction-check reject-diff scan-diff scan-sweep scan-capture \
        wallet wallet-cli wallet-test soak \
        corpus-export bench-replay bench bench-compare sync-master prune-branches offload-db \
        genesis-replay genesis-ratify genesis-ratify-compare genesis-phase2 ed25519-batch-lib forge-graph forge-graph-aggregate forge-graph-watch forge-winrate forge-attribution-test forge-hardening-test forge-authoritative-test \
        bean-index-query-profile-graph relay-wavefront-pdf relay-wavefront-plot-test \
        sentry sentry-ingest sentry-enricher sentry-forktracker sentry-coordinator sentry-dist sentry-release \
        coordinator-cf-test coordinator-cf-dev coordinator-cf-smoke coordinator-cf-secret coordinator-cf-deploy \
        sentry-api-cf-test sentry-api-cf-dev observatory-dev observatory-dev-test sentry-api-cf-deploy sentry-api-cf-smoke sentry-api-cf-live-smoke \
        koios-parity koios-parity-live koios-parity-bean-index-live \
        sentry-fly-deploy sentry-fly-logs sentry-fly-mem sentry-fly-events sentry-fly-scale sentry-fly-status \
        dist-relay relay-fly-deploy relay-fly-logs relay-fly-mem relay-fly-scale relay-fly-status relay-fly-health relay-fork-check relay-fly-telemetry relay-tip-wavefront \
        net-fork-scan am-i-forked diverge

help: ## ✦ Show this help (default target)
	@printf "$(C_B)🫘 cardano-bean$(C_RST) — a Cardano node in Java 25\n\n"
	@printf "$(C_DIM)usage: make <target> [NETWORK=preview] [MODULE=cbor]$(C_RST)\n\n"
	@grep -hE '^[a-zA-Z0-9_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
	  | sort \
	  | awk 'BEGIN{FS=":.*?## "}{printf "  $(C_CY)%-20s$(C_RST) %s\n",$$1,$$2}'
	@printf "\n$(C_DIM)NETWORK=$(NETWORK)  MODULE=$(if $(MODULE),$(MODULE),<all>)  MAIN_BRANCH=$(MAIN_BRANCH)$(C_RST)\n"

#=== Environment ===============================================================
env: ## ⛺ Enter the nix dev shell (JDK 25, Gradle 9, jextract, libsodium-vrf)
	nix develop --accept-flake-config

#=== Build & codegen ===========================================================
jextract: ## ⚙  Regenerate FFM bindings for libsodium-vrf (needed from M3)
	$(NIX) ./scripts/jextract-libsodium.sh

build: ## 🔨 Compile all modules (assemble, no tests)
	$(GRADLE) $(MOD)assemble

dist: ## 📦 Atomically stage a pinned node bundle repository outside this checkout (NODE_DIST_OUT=...)
	@test -n "$(NODE_DIST_OUT)" || { printf 'NODE_DIST_OUT is required and must name a new external directory\n' >&2; exit 2; }
	$(NIX) bash scripts/make-dist.sh \
		--source-sha "$$(git rev-parse HEAD)" --output "$(NODE_DIST_OUT)"

dist-verify: ## 🔐 Verify a pinned node bundle repository (NODE_DIST_REPOSITORY=...)
	@test -n "$(NODE_DIST_REPOSITORY)" || { printf 'NODE_DIST_REPOSITORY is required\n' >&2; exit 2; }
	$(NIX) bash scripts/verify-local-node-distribution.sh \
		--source-sha "$$(git rev-parse HEAD)" "$(NODE_DIST_REPOSITORY)"

dist-extract: ## 📤 Verify and atomically extract a node bundle outside this checkout
	@test -n "$(NODE_DIST_REPOSITORY)" || { printf 'NODE_DIST_REPOSITORY is required\n' >&2; exit 2; }
	@test -n "$(NODE_DIST_EXTRACT_OUT)" || { printf 'NODE_DIST_EXTRACT_OUT is required and must name a new external directory\n' >&2; exit 2; }
	$(NIX) bash scripts/extract-local-node-distribution.sh \
		--source-sha "$$(git rev-parse HEAD)" \
		--repository "$(NODE_DIST_REPOSITORY)" --output "$(NODE_DIST_EXTRACT_OUT)"

dist-test: ## 🧪 Produce, verify, extract, and native-smoke the pinned zw3rk node distribution
	$(NIX) bash scripts/run-local-node-distribution-test.sh

dist-consumer-test: ## 🔌 Exercise an extracted node from the Bitgong wire-level consumer
	@test -n "$(NODE_DIST_EXTRACTED)" || { printf 'NODE_DIST_EXTRACTED is required\n' >&2; exit 2; }
	$(NIX) bash scripts/run-local-node-distribution-consumer-test.sh \
		--distribution "$(NODE_DIST_EXTRACTED)"

dist-index: ## 📇 Build a self-contained, unzip-and-run bean-index bundle (jars + native libs + JDK) → dist/
	$(NIX) bash scripts/make-dist-index.sh

dist-linux-aarch64: ## 🥧 Cross-build a Raspberry-Pi/RockPi (linux/aarch64) bundle from this host (needs an aarch64-linux nix builder)
	$(NIX) bash scripts/make-dist-cross.sh

dist-relay: ## 🛰  Build the crypto-free relay bundle (installDist) → cloud/relay-fly/relay-app
	$(GRADLE) :relay-app:installDist :node-app:installDist
	@rm -rf cloud/relay-fly/relay-app
	@cp -r relay-app/build/install/relay-app cloud/relay-fly/relay-app
	@rm -rf cloud/relay-fly/node-app
	@cp -r node-app/build/install/node-app cloud/relay-fly/node-app
	@printf "$(C_B)✓ relay bundle in cloud/relay-fly/relay-app$(C_RST) — bin/relay-app + lib/ (pure JDK)\n"

#=== Tests (rules 0 / 4 / 8) ===================================================
test: ## ✅ Run the full suite (unit + property) for all / one MODULE
	$(GRADLE) $(MOD)check

test-unit: ## ✅ Run JUnit 5 unit tests only
	$(GRADLE) $(MOD)test

test-property: ## 🎲 Run jqwik property-based tests only
	$(GRADLE) $(MOD)propertyTest

test-integration: ## 🌐 Run integration tests against a live $(NETWORK) relay
	$(GRADLE) integrationTest -PtargetNetwork=$(NETWORK)

test-watch: ## 👀 Continuously re-run tests on change (TDD loop)
	$(GRADLE) -t $(MOD)test

cut-materializer-check: ## ✂️  Verify deterministic snapshot/history split materializers and maps
	$(NIX) perl -c scripts/architecture/cut-materializer.pl
	$(NIX) bash -n \
		scripts/architecture/check-cut-history-maps.sh \
		scripts/architecture/resolve-three-owner-cut.sh \
		scripts/architecture/materialize-three-owner-rehearsal.sh \
		scripts/architecture/materialize-kalxas-rehearsal.sh \
		scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
		scripts/architecture/materialize-zw3rk-rehearsal.sh \
		scripts/architecture/generate-cut-history-map.sh \
		scripts/architecture/filter-three-owner-history.sh \
		scripts/architecture/filter-kalxas-history.sh \
		scripts/architecture/filter-bitgongjakso-history.sh \
		scripts/architecture/run-local-three-owner-split.sh \
		scripts/test/local-three-owner-split-runner-test.sh
	$(NIX) shellcheck \
		scripts/architecture/check-cut-history-maps.sh \
		scripts/architecture/resolve-three-owner-cut.sh \
		scripts/architecture/materialize-three-owner-rehearsal.sh \
		scripts/architecture/materialize-kalxas-rehearsal.sh \
		scripts/architecture/materialize-bitgongjakso-rehearsal.sh \
		scripts/architecture/materialize-zw3rk-rehearsal.sh \
		scripts/architecture/generate-cut-history-map.sh \
		scripts/architecture/filter-three-owner-history.sh \
		scripts/architecture/filter-kalxas-history.sh \
		scripts/architecture/filter-bitgongjakso-history.sh \
		scripts/test/cut-materializer-fixture.sh \
		scripts/test/cut-materializer-test.sh \
		scripts/test/cut-history-filter-test.sh \
		scripts/architecture/run-local-three-owner-split.sh \
		scripts/test/local-three-owner-split-runner-test.sh
	$(NIX) bash scripts/architecture/check-cut-history-maps.sh
	$(NIX) bash scripts/test/cut-materializer-test.sh
	$(NIX) bash scripts/test/cut-history-filter-test.sh
	$(NIX) bash scripts/test/local-three-owner-split-runner-test.sh

conformance-upstream: ## 🔬 Run UPLC conformance vs the upstream plutus-conformance corpus (SUBSET=builtin/semantics/<b> to scope)
	$(NIX) ./scripts/fetch-plutus-conformance.sh
	$(GRADLE) :plutus-uplc:test --tests "com.zw3rk.bean.plutus.uplc.ConformanceTest" \
		-Dpluc.conformance.dir="$(HOME)/Projects/iohk/plutus-conformance/plutus-conformance/test-cases/uplc/evaluation" \
		$(if $(SUBSET),-Dpluc.conformance.subset=$(SUBSET),) --rerun-tasks --no-build-cache

conformance-ogmios: ## 🔌 Validate the bean-index Ogmios endpoint vs the vendored ogmios.dev v7.0 schema
	$(GRADLE) :bean-index:test --tests "com.zw3rk.bean.index.http.Ogmios*Conformance*"

pluc-diff: ## 🆚 Differential the CEK evaluator vs the PluC C reference (result + budget; needs PLUC_BIN or a checkout)
	$(GRADLE) -Dpluc.differential=true :plutus-uplc:test \
		--tests "com.zw3rk.bean.plutus.uplc.PluCDifferentialTest" \
		:plutus-uplc:propertyTest --rerun-tasks --no-build-cache

onchain-diff: ## 🔗 Differential the evaluator vs PluC on real on-chain Plutus scripts (SAMPLE=N to widen)
	$(GRADLE) -Dpluc.differential=true :plutus-uplc:test \
		--tests "com.zw3rk.bean.plutus.uplc.OnChainScriptDifferentialTest" \
		$(if $(SAMPLE),-Donchain.sample=$(SAMPLE),) --rerun-tasks --no-build-cache

scan-diff: ## 🆚 Differential bean's cardanoscan-compat surface vs cardanoscan.io (needs a running `make index-serve`; SCAN_ORACLE_KEY= enables the live oracle, else self-checks bean's shape + /_meta/stubs)
	$(NIX) bash ./scripts/scan-diff.sh "$(strip $(SCAN_BEAN_BASE))"

scan-sweep: ## 🧹 Probabilistic broad-sample cardanoscan differential over N random (or every-Kth) live entities across eras/features (needs `make index-serve`; SCAN_ORACLE_KEY= enables the live oracle, else self-checks the sampled shapes). Tune SWEEP_BLOCKS=/SWEEP_STRIDE=/SWEEP_SEED=
	$(NIX) bash ./scripts/scan-sweep.sh "$(strip $(SCAN_BEAN_BASE))"

scan-capture: ## 📸 Record a real cardanoscan/bean response into a golden fixture (ENTITY= SELECTOR= [NAME=]; SCAN_ORACLE_KEY= captures cardanoscan, else bean-live). Deterministic goldens: `gradle :bean-index:test` runs ScanGoldenVectorsTest
	BEAN_BASE="$(strip $(SCAN_BEAN_BASE))" $(NIX) bash ./scripts/scan-capture.sh "$(strip $(ENTITY))" "$(strip $(SELECTOR))" "$(strip $(NAME))"

uplc-fuzz: ## 🧨 Fuzz the UPLC engine for robustness/DoS invariants (no-crash, decode-safety, determinism, charge-before-allocate)
	$(GRADLE) :plutus-uplc:propertyTest \
		--tests "com.zw3rk.bean.plutus.uplc.UplcFuzzProperties" --rerun-tasks --no-build-cache

fork-choice-diff: ## ⑂ Fork-choice differential: the Praos chain-order on competing chains (F2; live-oracle leg owner-gated — see lode/runbooks/fork-choice-differential.md)
	$(GRADLE) --no-daemon \
		:consensus:test --tests "com.zw3rk.bean.consensus.ChainOrderTest" \
		--tests "com.zw3rk.bean.consensus.ChainOrderProperties" \
		--tests "com.zw3rk.bean.consensus.MultiPeerSelectionTest" \
		:node-app:test --tests "com.zw3rk.bean.node.AdversarialFollowTest" \
		--rerun-tasks

fuzz: ## 🎯 Blast a running node's N2C tx-submission with adversarial txs (SOCKET=<path> [COUNT=<n>] [MAGIC=<n>]; no SOCKET = dry-run corpus listing — see lode/research/fuzzing/)
	$(GRADLE) :tx-fuzzer:fuzz $(if $(SOCKET),-PfuzzArgs="--socket $(SOCKET) --count $(or $(COUNT),100000) --magic $(or $(MAGIC),2)",)

#=== Quality ===================================================================
distribution-proof-shellcheck: ## 🧷 Fail-closed warning gate for the local split proof scripts
	$(NIX) env BEAN_LOCAL_SPLIT_PROOF_TEST_GROUP=shellcheck \
		bash scripts/test/local-split-distribution-proof-test.sh

shellcheck-check: distribution-proof-shellcheck ## 🐚 shellcheck every shell script (enforced by verify-rules)
	$(NIX) bash -c 'shopt -s nullglob; shellcheck scripts/*.sh scripts/test/*.sh scripts/hooks/*'

lint: shellcheck-check ## 🔎 shellcheck + nix fmt --check + test-pairing (rule 8)
	$(NIX) nixpkgs-fmt --check flake.nix
	$(NIX) ./scripts/check-test-pairing.sh
	$(NIX) bash scripts/test/json-match-test.sh
	$(NIX) bash scripts/test/bench-compare-test.sh
	$(NIX) bash scripts/test/perf-diff-test.sh
	$(NIX) bash scripts/test/dex-pool-differential-test.sh
	$(NIX) bash scripts/test/cip26-registry-refresh-test.sh
	$(NIX) bash scripts/test/cip26-public-evidence-test.sh
	$(NIX) bash scripts/test/public-dex-cnt-recheck-test.sh
	$(NIX) bash scripts/test/public-mempool-recheck-test.sh
	$(NIX) bash scripts/test/source-authority-recheck-test.sh
	$(NIX) bash scripts/test/no-nul-bytes-test.sh
	$(NIX) bash scripts/test/relay-proxy-proto-test.sh
	$(NIX) bash scripts/test/cnt-dex-gate-preflight-test.sh
	$(NIX) bash scripts/test/cnt-label-audit-test.sh
	$(NIX) bash scripts/test/cip26-cnt-reload-test.sh
	$(NIX) bash scripts/test/sundae-v3-backfill-load-test.sh
	$(NIX) bash scripts/test/wingriders-v2-backfill-load-test.sh
	$(NIX) bash scripts/test/dex-pair-label-audit-test.sh
	$(NIX) bash scripts/test/dex-cnt-operational-evidence-test.sh
	$(NIX) bash scripts/test/cnt-dex-gate-preflight-test.sh
	$(NIX) bash scripts/test/public-mempool-recheck-test.sh
	$(NIX) bash scripts/test/sentry-api-cf-deploy-test.sh
	$(NIX) bash scripts/test/bean-sentry-package-test.sh
	$(NIX) bash scripts/test/bean-sentry-module-test.sh
	$(NIX) bash scripts/test/pending-order-local-evidence-test.sh
	$(NIX) bash scripts/test/lode-index-check-test.sh
	$(NIX) bash scripts/test/forge-adoption-ledger-test.sh
	$(NIX) bash scripts/test/forge-adoption-ops-gate-test.sh
	$(NIX) bash scripts/test/forge-attribution-join-test.sh
	$(NIX) bash scripts/test/regen-forge-pdfs-skip-oracle-test.sh
	$(NIX) bash scripts/test/darwin-bean-node-launcher-test.sh
	$(NIX) bash scripts/test/leios-relay-topology-test.sh
	$(NIX) bash scripts/test/relay-fly-health-test.sh
	$(NIX) bash scripts/test/relay-fly-telemetry-test.sh
	$(NIX) bash scripts/test/relay-tip-wavefront-test.sh
	$(NIX) bash scripts/test/relay-wavefront-pdf-test.sh
	$(NIX) bash scripts/test/bean-index-preview-smoke-test.sh
	$(NIX) bash scripts/test/bean-index-backend-profile-test.sh

format: ## 🎨 Auto-format Java (google-java-format) + nix
	$(NIX) bash -c 'fs=$$(git ls-files "*.java"); if [ -n "$$fs" ]; then google-java-format --replace $$fs; else echo "no java files"; fi'
	$(NIX) nixpkgs-fmt flake.nix

prune-branches: ## 🧹 Delete dead local branches (merged/patch-redundant; never master/worktrees/unique work). Dry-run; FORCE=1 deletes
	@./scripts/prune-branches.sh $(if $(FORCE),--force)

#=== Run the node ==============================================================
run: ## 🚀 Run the node against $(NETWORK) (fetches genesis/topology if absent)
	$(NIX) ./scripts/fetch-network-config.sh $(NETWORK)
	$(GRADLE) :node-app:run --args="--network $(NETWORK)"

sentry: ## 🛰  Run the bean-sentry edge capture agent (SENTRY_PEERS=host:port,… NETWORK= COLLECTOR_URL=)
	$(GRADLE) :sentry-agent:run --args="$(strip $(SENTRY_CONF))" \
	  -Dsentry.network=$(strip $(NETWORK)) \
	  $(if $(strip $(SENTRY_PEERS)),-Dsentry.peers=$(strip $(SENTRY_PEERS)),) \
	  $(if $(strip $(COLLECTOR_URL)),-Dsentry.collector.url=$(strip $(COLLECTOR_URL)),)

sentry-ingest: ## 📥 Run the bean-sentry central ingest collector (INGEST_PORT= INGEST_DATA= INGEST_CONF=)
	$(GRADLE) :sentry-ingest:run --args="$(strip $(INGEST_CONF))" \
	  $(if $(strip $(INGEST_PORT)),-Dsentry.ingest.port=$(strip $(INGEST_PORT)),) \
	  $(if $(strip $(INGEST_DATA)),-Dsentry.ingest.data.dir=$(strip $(INGEST_DATA)),)

sentry-enricher: ## 🧪 Run the enricher (decode captured raw blocks→tx-ids; ENRICHER_DATA= ENRICHER_OUT= ENRICHER_INTERVAL=)
	$(GRADLE) :sentry-enricher:run --args="$(strip $(ENRICHER_CONF))" \
	  $(if $(strip $(ENRICHER_DATA)),-Dsentry.enricher.data.dir=$(strip $(ENRICHER_DATA)),) \
	  $(if $(strip $(ENRICHER_OUT)),-Dsentry.enricher.out.dir=$(strip $(ENRICHER_OUT)),) \
	  $(if $(strip $(ENRICHER_INTERVAL)),-Dsentry.enricher.interval.millis=$(strip $(ENRICHER_INTERVAL)),)

sentry-forktracker: ## 🌿 Run the fork tracker (block DAG → competing tips + rollbacks; FORK_DATA= FORK_OUT= FORK_INTERVAL=)
	$(GRADLE) :sentry-forktracker:run --args="$(strip $(FORK_CONF))" \
	  $(if $(strip $(FORK_DATA)),-Dsentry.forktracker.data.dir=$(strip $(FORK_DATA)),) \
	  $(if $(strip $(FORK_OUT)),-Dsentry.forktracker.out.dir=$(strip $(FORK_OUT)),) \
	  $(if $(strip $(FORK_INTERVAL)),-Dsentry.forktracker.interval.millis=$(strip $(FORK_INTERVAL)),)

COORD_CONF ?= config/sentry-coordinator.properties  # bean-sentry-coordinator config (see *.example)
COORD_DATA ?=                        # `make sentry-coordinator` body-store dir
COORD_PORT ?=                        # `make sentry-coordinator` HTTP port (default 8667)
sentry-coordinator: ## 🧭 Run the JDK body-dedup coordinator (bloom + claim + R2-sink-swappable store)
	$(GRADLE) :sentry-coordinator:run --args="$(strip $(COORD_CONF))" \
	  $(if $(strip $(COORD_DATA)),-Dsentry.coordinator.data.dir=$(strip $(COORD_DATA)),) \
	  $(if $(strip $(COORD_PORT)),-Dsentry.coordinator.port=$(strip $(COORD_PORT)),)

coordinator-cf-test: ## 🧪 Cross-check the CF Worker wire vs bean's JDK formats (no Cloudflare needed)
	$(NIX_CF) sh -c 'cd cloud/coordinator-cf && node --test --experimental-transform-types test/*.test.ts'

coordinator-cf-dev: ## 🌩  Run the CF coordinator Worker locally (miniflare R2 + KV)
	$(NIX_CF) sh -c 'cd cloud/coordinator-cf && wrangler dev'

coordinator-cf-smoke: ## 🌩  Live DO smoke test (wrangler dev: body PUT → bloom contains its id)
	$(NIX_CF) sh -c 'cd cloud/coordinator-cf && bash test/do-smoke.sh'

coordinator-cf-secret: ## 🔑 Set the coordinator AUTH_TOKEN secret (interactive; run before deploy)
	$(NIX_CF) sh -c 'cd cloud/coordinator-cf && wrangler secret put AUTH_TOKEN'

coordinator-cf-deploy: ## 🚀 Publish the CF coordinator Worker (needs wrangler login + wrangler.toml)
	@grep -q REPLACE_WITH cloud/coordinator-cf/wrangler.toml && { printf "$(C_B)✗ cloud/coordinator-cf/wrangler.toml still has REPLACE_WITH_KV_NAMESPACE_ID$(C_RST) — run 'wrangler kv namespace create BLOOM_KV' and paste the id.\n"; exit 1; } || true
	$(NIX_CF) sh -c 'cd cloud/coordinator-cf && wrangler deploy'

sentry-api-cf-test: ## 🧪 Test the observatory API/stream pure modules (chain-model, chain-sql; no Cloudflare needed)
	$(NIX_CF) sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types test/*.test.ts'

sentry-api-cf-dev: ## 🌩  Run the observatory Worker locally (miniflare; SSE stream + REST)
	$(NIX_CF) sh -c 'cd cloud/sentry-api-cf && wrangler dev'

observatory-dev: ## 🔭 Fast-iteration SPA dev server (real prod data, live-reload, zero Cloudflare deps)
	$(NIX_CF) node scripts/observatory-dev.mjs

observatory-dev-test: ## 🧪 Unit-test the comment overlay (latestComments + stableSelector; no Cloudflare deps)
	$(NIX_CF) node --test scripts/observatory-dev-test.mjs

sentry-api-cf-deploy: ## 🚀 Publish the observatory Worker (needs wrangler login + secrets)
	$(NIX_CF) bash scripts/sentry-api-cf-deploy.sh

sentry-api-cf-smoke: ## 🌩  Live smoke of the streaming hub (wrangler dev: SSE init + push→update + WS)
	$(NIX_CF) sh -c 'cd cloud/sentry-api-cf && bash test/stream-smoke.sh'

sentry-api-cf-live-smoke: ## 🔥 Live-CH smoke: HTTP 200 + JSON + no error envelope + latency budget against the deployed Worker (SMOKE_NET=mainnet)
	$(NIX) bash scripts/sentry-api-cf-smoke.sh

koios-parity: ## 🧭 Koios parity conformance — Worker + bean-index stack scorecards (offline)
	$(NIX_CF) sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types test/koios-parity*.test.ts'

koios-parity-live: ## 🌐 Smoke the served Koios-parity routes vs DEPLOYED kalxas Worker (KALXAS_BASE=, opt KOIOS_BASE=)
	$(NIX_CF) bash scripts/koios-parity-live.sh

verify-cf-workers: ## ☁  Post-deploy preflight: assert coordinator auth gates + API version metadata + SPA CSP header (EXPECTED_SHA=<sha> opt)
	$(NIX) bash scripts/cf-worker-preflight.sh $(strip $(EXPECTED_SHA))

koios-parity-bean-index-live: ## 🌐 Smoke the bean-index Koios-parity surfaces vs a RUNNING node (KUPO_BASE/RICH_BASE/OGMIOS_BASE/UTXORPC_BASE=)
	$(NIX) bash scripts/koios-parity-bean-index-live.sh

sentry-fly-deploy: ## ✈  Build the sentry image + deploy ONE agent to fly.io (256MB; cloud/sentry-fly)
	@grep -q YOUR-SUBDOMAIN cloud/sentry-fly/fly.toml && { printf "$(C_B)✗ cloud/sentry-fly/fly.toml SENTRY_COORDINATOR_URL still has YOUR-SUBDOMAIN$(C_RST) — set your Worker URL.\n"; exit 1; } || true
	$(MAKE) sentry-dist
	@rm -rf cloud/sentry-fly/sentry-agent
	@cp -r build/sentry-dist/sentry-agent cloud/sentry-fly/sentry-agent
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && fly deploy'

sentry-fly-logs: ## ✈  Tail the fly sentry's logs (watch for capture + any OOM restart)
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && fly logs'

sentry-fly-mem: ## ✈  Peak (VmHWM) + current (VmRSS) RSS of the sentry JVM — kB; ÷1024 = MB
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && fly ssh console -C /mem.sh'

sentry-fly-events: ## ✈  Tail the captured-event stream on the fly machine (/data/out/events.jsonl)
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && fly ssh console -C "tail -n 30 /data/out/events.jsonl"'

# A globe-spanning default spread (1 sentry per region, 6 continents). Override SENTRY_REGIONS=...
# (fly keeps deprecating regions — scl→gru, hkg→sin; scale.sh warns + skips any that fail).
SENTRY_REGIONS ?= ams,fra,lhr,ord,iad,sjc,gru,jnb,bom,sin,nrt,syd
sentry-fly-scale: ## ✈  One 256MB sentry per region — clones into any MISSING region (SENTRY_REGIONS=…)
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && bash scale.sh $(SENTRY_REGIONS)'

sentry-fly-status: ## ✈  Show the fleet's machines + regions
	$(NIX_FLY) sh -c 'cd cloud/sentry-fly && fly status'

relay-fly-deploy: ## ✈  Build the relay image + deploy the 256MB multi-network light relay to fly.io (cloud/relay-fly)
	@grep -q BEAN-UPSTREAM-HOST cloud/relay-fly/fly.toml && { printf "$(C_B)✗ cloud/relay-fly/fly.toml UPSTREAM still has the BEAN-UPSTREAM-HOST placeholder$(C_RST) — set the producer's reachable host:port.\n"; exit 1; } || true
	$(MAKE) dist-relay
	$(NIX_FLY) sh -c 'cd cloud/relay-fly && fly deploy --ha=false'
	@printf "$(C_B)⚠  DEPLOY ≠ SCALE:$(C_RST) 'fly deploy --ha=false' only touches the primary region (fra), ONE machine/group (--ha=false stops fly's default 2/group HA re-doubling). ALWAYS run $(C_B)make relay-fly-scale$(C_RST) after a deploy to re-spread ALL groups (relays+leios) 1-per-region — else it's fra-only (Δ>5 losses). NEVER 'fly scale count' post-spread (collapses to fra). See cloud/relay-fly/README.md.\n"

relay-fly-logs: ## ✈  Tail the fly relay's logs (watch for "📡 relay peer connected" + any OOM restart)
	$(NIX_FLY) sh -c 'cd cloud/relay-fly && fly logs'

relay-fly-mem: ## ✈  Peak (VmHWM) + current (VmRSS) RSS of the relay JVM — kB; ÷1024 = MB
	$(NIX_FLY) sh -c 'cd cloud/relay-fly && fly ssh console -C /mem.sh'

relay-fly-status: ## ✈  Show the relay fleet's machines + regions
	$(NIX_FLY) sh -c 'cd cloud/relay-fly && fly status'

relay-fly-health: ## ✈  Fleet-wide relay health: per-machine localhost probe → one-screen table (region|net|tip|lag)
	@$(NIX_FLY) sh -c 'cd cloud/relay-fly && bash "$(CURDIR)/scripts/relay-fly-health.sh"' \
	  | $(GRADLE) -q --console=plain :relay-app:relayFleetHealth -PfleetArgs="--aggregate"

relay-fork-check: ## ⑂  Fork check: same fleet probe + a ⑂ FORK section (same blockNo, different hash); exits 3 on a detected fork (#2)
	@$(NIX_FLY) sh -c 'cd cloud/relay-fly && bash "$(CURDIR)/scripts/relay-fly-health.sh"' \
	  | $(GRADLE) -q --console=plain :relay-app:relayFleetHealth -PfleetArgs="--aggregate"

net-fork-scan: ## ⑂  Scan arbitrary nodes for forks: NET_ARGS="preview:host1:3001:2 preview:host2:3001:2"
	$(GRADLE) -q --console=plain :node-ops-forge:networkFork -PnetArgs="fork-scan $(NET_ARGS)"

am-i-forked: ## ⑂  Is our producer on the network's branch? NET_ARGS="--producer leios:h:3003:164 leios:ref:3003:164"
	$(GRADLE) -q --console=plain :node-ops-forge:networkFork -PnetArgs="am-i-forked $(NET_ARGS)"

diverge: ## ⑂  Where + why two branches split (sentry /v1/chain DAG): NET_ARGS="--net leios [--a <hash> --b <hash>]"
	$(GRADLE) -q --console=plain :node-ops-forge:networkFork -PnetArgs="diverge $(NET_ARGS)"

relay-fly-telemetry: ## ✈  Per-net, per-machine relay telemetry from the log heartbeat + fly status (#157)
	@$(NIX_FLY) sh -c 'cd cloud/relay-fly && bash "$(CURDIR)/scripts/relay-fly-telemetry.sh"'

# How recent-N blocks to render; WAVEFRONT_INTERVAL=<sec> turns the one-shot into a periodic monitor-loop.
WAVEFRONT_RECENT   ?= 12
WAVEFRONT_INTERVAL ?=
relay-tip-wavefront: ## ✈  Tip-diffusion wavefront: how each block propagates through the swarm — per-machine arrival Δ + slowest hop (#173; WAVEFRONT_INTERVAL=<sec> loops)
	@while :; do \
	  $(NIX_FLY) sh -c 'cd cloud/relay-fly && bash "$(CURDIR)/scripts/relay-tip-wavefront.sh"' \
	    | $(GRADLE) -q --console=plain :relay-app:relayTipWavefront -PwavefrontArgs="--aggregate --recent $(WAVEFRONT_RECENT)"; \
	  [ -n "$(WAVEFRONT_INTERVAL)" ] || break; \
	  sleep "$(WAVEFRONT_INTERVAL)"; \
	done

relay-wavefront-pdf: ## ✈  VISUAL wavefront → reports/bean-relay-wavefront.pdf (collect → --csv → R render; #174). Run BARE (manages its own nix), like `make forge-graphs`
	@bash scripts/relay-wavefront-pdf.sh

# One machine PER PROCESS GROUP (relays+leios) per region; the anycast IP routes each peer to its nearest.
# Default = the deployed "lean global 6" (2026-07-03). MUST be re-run after any rebuild (deploy ≠ scale).
RELAY_REGIONS ?= fra,iad,sjc,sin,nrt,gru
relay-fly-scale: ## ✈  One relay+leios per region — clones EVERY group into any MISSING region×group (RELAY_REGIONS=…)
	$(NIX_FLY) sh -c 'cd cloud/relay-fly && bash scale.sh $(RELAY_REGIONS)'

# self-contained distributions (bin/ + lib/) for deployment — pure JDK, no native
SENTRY_APPS  := sentry-ingest sentry-enricher sentry-forktracker sentry-agent sentry-validator
SENTRY_DIST  ?= build/sentry-dist
sentry-dist: ## 📦 Build deployable distributions (installDist) for all sentry apps → $(SENTRY_DIST)
	$(GRADLE) $(foreach a,$(SENTRY_APPS),:$(a):installDist)
	@rm -rf "$(SENTRY_DIST)" && mkdir -p "$(SENTRY_DIST)"
	@for a in $(SENTRY_APPS); do cp -r "$$a/build/install/$$a" "$(SENTRY_DIST)/"; done
	@printf "$(C_B)✓ sentry distributions in $(SENTRY_DIST)/$(C_RST) — each <app>/bin/<app> (pure JDK, no native)\n"
	@ls -1 $(SENTRY_DIST)

SENTRY_VERSION ?= $(shell git rev-parse --short HEAD)
SENTRY_TARBALL ?= build/bean-sentry-dist-$(SENTRY_VERSION).tar.gz
sentry-release: sentry-dist ## 🚀 Tar the sentry bundle for a GitHub release + print its FOD hash
	@$(NIX) tar --numeric-owner --owner=0 --group=0 --sort=name --mtime='@0' \
	     -C "$(SENTRY_DIST)" -czf "$(SENTRY_TARBALL)" .
	@printf "$(C_B)✓ $(SENTRY_TARBALL)$(C_RST)\n  url:  releases/download/<tag>/$(notdir $(SENTRY_TARBALL))\n  hash: "
	@$(NIX) nix hash file --sri --type sha256 "$(SENTRY_TARBALL)"

forge-serve: ## ⛏  Forge as a pool over wall-clock slots + serve N2N (POOL_DIR, EPOCH_NONCE=<hex>)
	@test -n "$(strip $(EPOCH_NONCE))" || { printf "$(C_B)forge-serve needs EPOCH_NONCE$(C_RST) — the genesis epoch nonce (hex), e.g.\n  cardano-cli query protocol-state --testnet-magic $(strip $(FORGE_MAGIC)) | jq -r .csNonce\n"; exit 2; }
	$(GRADLE) :node-app:forgeServe -PforgeArgs="$(strip $(POOL_DIR) $(EPOCH_NONCE) $(FORGE_PORT) $(FORGE_MAGIC) $(FORGE_FDEN) $(TX_FILE))"

n2c-serve: ## 🔌 Serve the Node-to-Client socket so cardano-cli can submit (N2C_SOCKET=, N2C_MAGIC=)
	$(GRADLE) :node-app:localNode -PlocalNodeArgs="--socket $(strip $(N2C_SOCKET)) --magic $(strip $(N2C_MAGIC))"

node: ## 🌐 Run as a full node: follow $(NETWORK), diffuse the mempool over N2N, serve N2C
	$(NIX) ./scripts/fetch-network-config.sh $(NETWORK)
	# Invoke run-node.sh via the dev-shell `bash`, NOT its `#!/usr/bin/env bash` shebang:
	# on macOS, /usr/bin/env is a SIP-protected system binary, so exec'ing it strips DYLD_*
	# (incl. DYLD_FALLBACK_LIBRARY_PATH) before the script runs — the libsodium-path lookup
	# would then come up empty and the node would fail CRY-1. The nix-store `bash` is not
	# SIP-protected, so DYLD survives. (Verified on aarch64-darwin: shebang ⇒ DYLD empty;
	# `bash run-node.sh` ⇒ DYLD set, libsodium resolves, full Mithril verify + follow pass.)
	$(NIX) bash ./scripts/run-node.sh "$(strip $(NETWORK))" "$(strip $(SNAPSHOT))"

relay: ## 🛰  Run the light fan-out relay: follow RELAY_UPSTREAM, fan the $(NETWORK) chain out on :$(RELAY_LISTEN)
	@test -n "$(strip $(RELAY_UPSTREAM))" || { echo "set RELAY_UPSTREAM=<bean-host:port> (the producer to fan out)"; exit 1; }
	$(GRADLE) :relay-app:relay -PrelayArgs="--network $(strip $(NETWORK)) --upstream $(strip $(RELAY_UPSTREAM)) --listen $(strip $(RELAY_LISTEN))"

utxo-health: ## 🩺 Check the UTxO overlay point vs the durable chain-store tip (no-gap invariant #75; DB_DIR=<dir>)
	$(GRADLE) :node-ops-tools:utxoHealth -PutxoHealthArgs="--db-dir $(strip $(DB_DIR))"

node-record: ## 🎥 Run the full node with always-on JFR (PROFILE=live|forensic, OUT=<file>); analyse with `make perf-analyse REC=<file>`
	$(NIX) ./scripts/fetch-network-config.sh $(NETWORK)
	@P="$(strip $(PROFILE))"; P="$${P:-live}"; \
	 O="$(strip $(OUT))"; O="$${O:-bean-$$P.jfr}"; \
	 printf "$(C_B)🎥 recording JFR profile '%s' → %s$(C_RST)\n" "$$P" "$(CURDIR)/$$O" >&2; \
	 BEAN_JFR="$$P" BEAN_JFR_OUT="$(CURDIR)/$$O" $(NIX) bash ./scripts/run-node.sh "$(strip $(NETWORK))" "$(strip $(SNAPSHOT))"

genesis-replay: ## 🧬 Validate the chain from genesis (witnesses + value conservation) over IMMUTABLE=<dir> GENESIS=<byron-genesis.json> [CHUNKS=N]
	$(GRADLE) :node-app:genesisReplay -PgenesisArgs="--immutable $(strip $(IMMUTABLE)) --byron-genesis $(strip $(GENESIS)) $(if $(strip $(CHUNKS)),--chunks $(strip $(CHUNKS)),)"
leios-follow: ## 🧅 Follow the live Leios testnet (RB+EB; --listen PORT to relay, --vote-key DIR --voter-id N to vote; LEIOS_ARGS="--magic N --listen 3001")
	$(GRADLE) :node-app:leiosFollow -PleiosArgs="$(strip $(LEIOS_ARGS))"

genesis-ratify: ## ⚖️  From-genesis recurring-RATIFY cert: IMMUTABLE=<dir> NETWORK=<n> SHELLEY/GENESIS(byron)/ALONZO/CONWAY_GENESIS=<json> RATIFY_FROM=<epoch> [CONWAY_PV=<n> | PPARAMS=<hex>] [CHUNKS=N] [GENESIS_HEAP=18g]
	$(GRADLE) :node-app:genesisRatify $(if $(strip $(GENESIS_HEAP)),-PgenesisHeap=$(strip $(GENESIS_HEAP)),) -PratifyArgs="--immutable $(strip $(IMMUTABLE)) --shelley-genesis $(strip $(SHELLEY_GENESIS)) --byron-genesis $(strip $(GENESIS)) --network $(strip $(NETWORK)) $(if $(strip $(CONWAY_GENESIS)),--conway-genesis $(strip $(CONWAY_GENESIS)),) $(if $(strip $(ALONZO_GENESIS)),--alonzo-genesis $(strip $(ALONZO_GENESIS)),) $(if $(strip $(PPARAMS)),--pparams $(strip $(PPARAMS)),) $(if $(strip $(RATIFY_FROM)),--ratify-from $(strip $(RATIFY_FROM)),) $(if $(strip $(CONWAY_PV)),--conway-pv $(strip $(CONWAY_PV)),) $(if $(strip $(CHUNKS)),--chunks $(strip $(CHUNKS)),)"

genesis-ratify-compare: ## 🔬 Diff genesis-ratify candidates vs a node oracle: LOG=<genesis-ratify output> ORACLE_DIR=<dir of oracle-pparams-epoch<N>.json>
	$(GRADLE) :node-ops-tools:genesisRatifyCompare -PcompareArgs="--log $(strip $(LOG)) --oracle-dir $(strip $(ORACLE_DIR))"

genesis-phase2: ## 🧩 From-genesis phase-2 (Plutus) vs is_valid: IMMUTABLE=<dir> BYRON_GENESIS=<json> NETWORK=<n> [PER-EPOCH cost models: SHELLEY/ALONZO/CONWAY_GENESIS=<json> [CONWAY_PV=<n>]] [static: CONWAY_SNAPSHOT=<dir>] [CHUNKS=N] [GENESIS_HEAP=18g]
	$(GRADLE) :node-app:genesisReplay $(if $(strip $(GENESIS_HEAP)),-PgenesisHeap=$(strip $(GENESIS_HEAP)),) -PgenesisArgs="--immutable $(strip $(IMMUTABLE)) --byron-genesis $(strip $(BYRON_GENESIS)) --phase2 --network $(strip $(NETWORK)) $(if $(strip $(SHELLEY_GENESIS)),--shelley-genesis $(strip $(SHELLEY_GENESIS)),) $(if $(strip $(ALONZO_GENESIS)),--alonzo-genesis $(strip $(ALONZO_GENESIS)),) $(if $(strip $(CONWAY_GENESIS)),--conway-genesis $(strip $(CONWAY_GENESIS)),) $(if $(strip $(CONWAY_PV)),--conway-pv $(strip $(CONWAY_PV)),) $(if $(strip $(CONWAY_SNAPSHOT)),--conway-snapshot $(strip $(CONWAY_SNAPSHOT)),) $(if $(strip $(CHUNKS)),--chunks $(strip $(CHUNKS)),)"

turbo-sync: ## 🚀 Turbo bulk-chunk sync (no ChainSync): DIR=<immutable> or MIRROR=<url> CHUNKS=<n>, GENESIS=<byron-genesis.json>, DB=<file>
	$(GRADLE) :node-app:turboSync -PturboArgs="$(if $(strip $(DIR)),--dir $(strip $(DIR)),)$(if $(strip $(MIRROR)), --mirror $(strip $(MIRROR)) --chunks $(strip $(CHUNKS)),) --byron-genesis $(strip $(GENESIS)) --db $(strip $(DB))$(if $(strip $(FROM)), --from-chunk $(strip $(FROM)),)"

forge-graph: ## 📈 Plot the forge-metrics CSV (ggplot2 via nix R) → PDF+PNG; CSV=<file> OUT=<file.pdf>
	@C="$(strip $(CSV))"; C="$${C:-forge-metrics.csv}"; \
	 O="$(strip $(OUT))"; O="$${O:-reports/bean-real-forges.pdf}"; \
	 test -f "$$C" || { printf "$(C_B)forge-graph: no CSV at %s$(C_RST) — pass CSV=<file> (scp ~/bean/forge-metrics.csv from the producer)\n" "$$C"; exit 2; }; \
	 mkdir -p "$$(dirname "$$O")"; \
	 printf "$(C_B)📈 plotting %s → %s$(C_RST)\n" "$$C" "$$O"; \
	 if [ "$${OUTCOMES:-1}" = 1 ] && command -v jq >/dev/null 2>&1; then \
	   OUTC=$$(printf '%s' "$$C" | sed 's/forge-metrics/forge-outcomes/'); \
	   printf "$(C_B)⛓  classifying on-chain outcomes (incremental Koios; cache %s)$(C_RST)\n" "$$OUTC"; \
	   bash ./scripts/forge-outcomes.sh "$$C" "$$OUTC" || printf "  outcomes step skipped (Koios/jq) — plotting from existing cache\n"; \
	 fi; \
	 nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/forge-metrics.R "$$C" "$$O"

forge-graph-aggregate: ## 📊 One PDF across ALL networks (column per network) from reports/forge-csv/; OUT=<file.pdf> NETS="preview preprod" (empty ⇒ auto-discover)
	@O="$(strip $(OUT))"; O="$${O:-reports/bean-forge-aggregate.pdf}"; \
	 mkdir -p "$$(dirname "$$O")"; \
	 printf "$(C_B)📊 aggregating forge PDFs (per-network columns) → %s$(C_RST)\n" "$$O"; \
	 nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/forge-aggregate.R "$$O" $(strip $(NETS))

bean-index-query-profile-graph: ## Plot bean-index query profile TSVs (ggplot2 via nix R) -> PDF+PNG; DIR=<run-dir> OUT=<file.pdf>
	@D="$(strip $(DIR))"; \
	 if [ -z "$$D" ]; then D=$$(ls -dt lode/reports/bean-index-query-profile/* 2>/dev/null | head -1); fi; \
	 test -n "$$D" || { printf "$(C_B)bean-index-query-profile-graph: no profile run found$(C_RST) — pass DIR=<run-dir>\n"; exit 2; }; \
	 test -f "$$D/query-results.tsv" || { printf "$(C_B)bean-index-query-profile-graph: no query-results.tsv under %s$(C_RST)\n" "$$D"; exit 2; }; \
	 O="$(strip $(OUT))"; O="$${O:-$$D/bean-index-query-profile.pdf}"; \
	 mkdir -p "$$(dirname "$$O")"; \
	 printf "$(C_B)plotting query profile %s -> %s$(C_RST)\n" "$$D" "$$O"; \
	 nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/bean-index-query-profile.R "$$D" "$$O"

forge-graph-watch: ## 🔁 Auto-regenerate the forge PDF after every producer forge (pull+Koios+plot); Ctrl-C to stop
	@bash scripts/forge-graph-watch.sh $(if $(strip $(OUT)),$(strip $(OUT)),)

forge-graphs: ## 📊 Fetch producer CSVs + regenerate BOTH forge PDFs (preview+preprod) now; one-shot, always renders
	@FORCE=1 bash scripts/regen-forge-pdfs.sh

forge-winrate: ## 🏆 AUTHORITATIVE per-net on-chain win rate (all 3 nets, #161); WINDOW=<n> NETS=<net> FETCH=0
	@bash scripts/forge-winrate.sh

forge-pdf-timer: ## ⏱  Install/refresh the launchd timer that keeps both forge PDFs current per forge (ARGS=--uninstall to remove)
	@bash scripts/install-forge-pdf-timer.sh $(if $(strip $(ARGS)),$(strip $(ARGS)),)

forge-attribution-test: ## 🧪 Golden test: relay-vs-direct attribution in forge-metrics.R (synthetic CSVs → hand-computed share)
	@printf "$(C_B)🧪 forge-metrics.R relay attribution (Package D, #88)$(C_RST)\n"
	@nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/test/forge-outcome-attribution.R

forge-hardening-test: ## 🧪 Golden test: report hardening (WP1 provenance, WP3b body+KES split, WP5 old/new CSV fallbacks)
	@printf "$(C_B)🧪 forge report hardening (provenance + body+KES split + WP5)$(C_RST)\n"
	@nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/test/forge-report-hardening.R

forge-authoritative-test: ## 🧪 Golden test: authoritative on-chain win rate is the report HEADLINE (#152)
	@printf "$(C_B)🧪 forge authoritative win-rate wiring (#152)$(C_RST)\n"
	@nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/test/forge-authoritative-winrate.R

relay-wavefront-plot-test: ## 🧪 Golden smoke test: the relay wavefront renderer draws a valid non-empty PDF (fixture + empty + old-CSV; #174)
	@printf "$(C_B)🧪 relay wavefront renderer (TW-1b, #174)$(C_RST)\n"
	@nix shell --impure --expr 'let p = (builtins.getFlake "nixpkgs").legacyPackages.$${builtins.currentSystem}; in p.rWrapper.override { packages = with p.rPackages; [ ggplot2 dplyr tidyr scales patchwork ]; }' \
	   --command Rscript ./scripts/test/relay-wavefront-plot-test.R

ed25519-batch-lib: ## 🦀 Build the in-repo ed25519-dalek batch cdylib (settled-history replay witness fast path, #21)
	@printf "$(C_B)🦀 building libed25519batch (ed25519-dalek verify_batch)…$(C_RST)\n"
	cd crypto-ffi-sodium/native/ed25519-batch && nix shell nixpkgs#cargo nixpkgs#rustc -c cargo build --release
	@printf "$(C_B)✓ crypto-ffi-sodium/native/ed25519-batch/target/release/$(C_RST)\n"

leios-keygen: ## 🔑 Generate a Leios BLS committee voting key (no-clobber; LEIOS_KEYS=<dir>, default devnet/data/leios-keys)
	$(GRADLE) :node-ops-tools:leiosKeyGen -PleiosArgs="$(if $(strip $(LEIOS_KEYS)),--out $(strip $(LEIOS_KEYS)),)"

snapshot: ## 📦 Download + verify a bean-loadable Conway snapshot via Mithril, in-node (no mithril-client)
	# In-node download (ADR-0014): JDK HttpClient + commons-compress/zstd-jni, no external binary.
	# --db is ABSOLUTE ($(CURDIR)) because the JavaExec task's CWD is node-app/, but the snapshot must
	# land at repo-root db/$(NETWORK)/db where `make node` (run-node.sh) discovers it.
	$(GRADLE) :node-app:downloadSnapshot -PsnapshotArgs="--network $(strip $(NETWORK)) --db $(CURDIR)/db/$(strip $(NETWORK))/db"

snapshot-mithril-client: ## 📦 (fallback) Fetch the snapshot via the external mithril-client binary (START=<n> for a minimal fetch)
	NET=$(NETWORK) START=$(strip $(START)) $(NIX) ./scripts/fetch-snapshot.sh

oracle: ## 🔭 Run a stock cardano-node oracle on a FULL snapshot — cross-check bean's N2C queries
	NET=$(NETWORK) $(NIX) ./scripts/oracle.sh

soak: ## 🩺 Babysit bean vs the cardano-node oracle; gate on $(EPOCHS) epoch(s) zero-divergence (needs `make node` + `make oracle`)
	NET=$(NETWORK) EPOCHS=$(strip $(EPOCHS)) INTERVAL=$(strip $(INTERVAL)) $(NIX) ./scripts/soak-crosscheck.sh

verify-n2c-cli: ## 🤝 M4.5: a stock cardano-cli submits a tx through cardano-bean (pulls cardano-cli)
	$(NIX) ./scripts/n2c-cli-crosscheck.sh

staking-crosscheck-capture: ## 🪙 #98/I6: capture the 9 N2C staking-query reply goldens from a node socket (STK_SOCKET=, STK_OUT=, STK_CREDS=)
	$(GRADLE) :node-ops-tools:captureStakingQueries -PcaptureArgs="--socket $(strip $(STK_SOCKET)) --out $(strip $(STK_OUT)) --magic $(strip $(N2C_MAGIC))$(if $(strip $(STK_CREDS)), --creds $(strip $(STK_CREDS)),)"

wallet: ## 👛 Launch bean-wallet GUI. First run `make n2c-serve` or `make node` in another terminal.
	export WALLET_SOCKET="$(strip $(WALLET_SOCKET))"; $(GRADLE) :bean-wallet:walletGui

wallet-cli: ## 👛 Run bean-wallet CLI (headless). Args passed via WALLET_ARGS="..."
	$(GRADLE) :bean-wallet:walletCli $(if $(strip $(WALLET_ARGS)),-PwalletArgs="$(strip $(WALLET_ARGS))",)

wallet-test: ## 🧪 Run bean-wallet unit + integration tests
	$(GRADLE) :bean-wallet:test

index-test: ## 🗂  Run bean-index unit + property tests (ADR-0011 history/analytics indexer)
	$(GRADLE) :bean-index:check

index-serve: ## 🗂  Run bean-index: backfill + live-follow + serve Kupo/Ogmios(+WS)/UtxoRPC. INDEX_ARGS="--immutabledb=… --relay-host=… --n2c-socket=…"
	$(GRADLE) :bean-index:indexServe $(if $(strip $(INDEX_ARGS)),-PindexArgs="$(strip $(INDEX_ARGS))",)
	# Flags: --immutabledb=<path> (backfill + block store) --relay-host/--relay-port/--relay-magic (live N2N follow)
	#        --n2c-socket=<path>/--n2c-magic (submitTransaction → node) --kupo/ogmios/ogmios-ws/utxorpc/rich-port

index-soak: ## 🗂  Oracle cross-check: backfill an ImmutableDb + diff the index UTxO vs a node's query-utxo dump
	$(GRADLE) :bean-index:indexSoak -PsoakArgs="--immutabledb=$(strip $(IMMUTABLE)) --oracle-utxo=$(strip $(OUT))"
	# Oracle: cardano-cli query utxo --whole-utxo --output-json > <OUT>, dumped at the same tip the ImmutableDb ends.

#=== Benchmark (chain-validation harness — lode/plan/sync-measurement-harness.md) ===
corpus-export: ## 📼 Export a fixed block corpus from a local ImmutableDb (IMMUTABLE= COUNT= OUT= and either FROM_BLOCK= or FROM_SNAPSHOT=)
	@test -n "$(strip $(IMMUTABLE))" -a -n "$(strip $(OUT))" -a \( -n "$(strip $(FROM_BLOCK))" -o -n "$(strip $(FROM_SNAPSHOT))" \) || { printf "$(C_B)corpus-export needs IMMUTABLE= OUT= and FROM_BLOCK= or FROM_SNAPSHOT= [COUNT=$(COUNT)]$(C_RST)\n"; exit 2; }
	$(GRADLE) :node-app:corpusExport -PcorpusArgs="--immutable $(strip $(IMMUTABLE)) --out $(strip $(OUT)) $(if $(strip $(FROM_SNAPSHOT)),--from-snapshot $(strip $(FROM_SNAPSHOT)),--from-block $(strip $(FROM_BLOCK))) --count $(strip $(COUNT)) --network $(NETWORK)"

bench-replay: ## ⏱  Replay a corpus with NO network (CORPUS= SNAPSHOT_DIR= BENCH_VALIDATE=none|monitor|enforce); monitor/enforce verify phase-1 + GOV (DisallowedVoters + proposal deposit/network) and log ⚠ divergences vs the on-chain blocks
	@test -n "$(strip $(CORPUS))" -a -n "$(strip $(SNAPSHOT_DIR))" || { printf "$(C_B)bench-replay needs CORPUS= and SNAPSHOT_DIR=$(C_RST)\n"; exit 2; }
	$(GRADLE) :node-app:replayBench -PreplayArgs="--snapshot $(strip $(SNAPSHOT_DIR)) --corpus $(strip $(CORPUS)) --validate $(strip $(BENCH_VALIDATE)) --runs $(strip $(BENCH_RUNS)) --network $(NETWORK)$(if $(strip $(OUT)), --out $(strip $(OUT)),)"

bench: ## ⏱  Run JMH micro-benchmarks (scope/scale with BENCH_ARGS="-f 2 -wi 5 -i 10 WitnessVerify")
	$(GRADLE) :benchmark:jmh $(if $(strip $(BENCH_ARGS)),-PjmhArgs="$(strip $(BENCH_ARGS))",)

bench-compare: ## 📊 Gate a candidate replay vs a baseline, noise-aware (BASE=<baseline.json> CAND=<candidate.json>)
	@test -n "$(strip $(BASE))" -a -n "$(strip $(CAND))" || { printf "$(C_B)bench-compare needs BASE= and CAND= metrics JSON$(C_RST)\n"; exit 2; }
	$(NIX) ./scripts/bench-compare.sh "$(strip $(BASE))" "$(strip $(CAND))"

#=== Live performance framework (JFR) — lode/plan/live-performance-framework.md ===
perf-analyse: ## 🔬 Analyse a .jfr → CDFs (REC=<file> [MODE=blockprop|machperf|forge|all] [OUT=<json>])
	@test -n "$(strip $(REC))" || { printf "$(C_B)perf-analyse needs REC=<recording.jfr>$(C_RST)\n"; exit 2; }
	$(GRADLE) :node-ops-perf:perfAnalyse -Dbean.perf.rec="$(strip $(REC))" -Dbean.perf.mode="$(strip $(MODE))"$(if $(strip $(OUT)), -Dbean.perf.out="$(strip $(OUT))",) --console=plain

perf-serve: ## 📈 Run the full node with the live metrics surface on /metrics (PORT=9191); scrape it or watch the 10s summary
	$(NIX) ./scripts/fetch-network-config.sh $(NETWORK)
	@P="$(strip $(PORT))"; P="$${P:-9191}"; \
	 printf "$(C_B)📈 metrics will be on http://localhost:%s/metrics$(C_RST)\n" "$$P" >&2; \
	 NODE_EXTRA_ARGS="--metrics-port $$P $(NODE_EXTRA_ARGS)" $(NIX) bash ./scripts/run-node.sh "$(strip $(NETWORK))" "$(strip $(SNAPSHOT))"

perf-cluster: ## 🌐 Cross-host diffusion CDF from per-node .jfr recordings (RECS=<dir> [OUT=<json>])
	@test -n "$(strip $(RECS))" || { printf "$(C_B)perf-cluster needs RECS=<dir of per-node .jfr>$(C_RST)\n"; exit 2; }
	$(GRADLE) :node-ops-perf:perfCluster -Dbean.perf.recs="$(strip $(RECS))"$(if $(strip $(OUT)), -Dbean.perf.out="$(strip $(OUT))",) --console=plain

perf-diff: ## 🔀 Cross-check bean blockprop vs a cardano-node+locli reference (BEAN_JSON= REF_JSON=); devnet leg owner-gated
	@test -n "$(strip $(BEAN_JSON))" -a -n "$(strip $(REF_JSON))" || { printf "$(C_B)perf-diff needs BEAN_JSON= and REF_JSON= (see scripts/perf-diff.sh for the gated devnet procedure)$(C_RST)\n"; exit 2; }
	$(NIX) ./scripts/perf-diff.sh "$(strip $(BEAN_JSON))" "$(strip $(REF_JSON))"

perf-diff-devnet: ## 🔀 Parity gate end-to-end: bean recording (BEAN_JFR=) → blockprop → vs locli REF_JSON=; locli leg owner-gated (lode/runbooks/perf-diff-parity.md)
	@test -n "$(strip $(BEAN_JFR))" -a -n "$(strip $(REF_JSON))" || { printf "$(C_B)perf-diff-devnet needs BEAN_JFR= and REF_JSON= (see lode/runbooks/perf-diff-parity.md)$(C_RST)\n"; exit 2; }
	BEAN_JFR="$(strip $(BEAN_JFR))" REF_JSON="$(strip $(REF_JSON))" OUT="$(strip $(OUT))" $(NIX) ./scripts/perf-diff-devnet.sh

perf-cluster-harness: ## 🧪 Local K-follower diffusion run → perf-cluster (K= PRODUCER=host:port:magic RUN_SECS=); owner-gated, needs a running producer + dist (lode/plan/cluster-perf-harness.md)
	K="$(strip $(K))" PRODUCER="$(strip $(PRODUCER))" RUN_SECS="$(strip $(RUN_SECS))" OUTDIR="$(strip $(OUTDIR))" $(NIX) ./scripts/perf-cluster-harness.sh

perf-cluster-netem: ## 🧪 P2: run the harness under injected tc-netem latency (DELAY_MS=); Linux+root, owner-gated (lode/plan/cluster-perf-harness.md)
	DELAY_MS="$(strip $(DELAY_MS))" OUTDIR="$(strip $(OUTDIR))" $(NIX) ./scripts/perf-cluster-netem.sh

perf-cluster-parity: ## 🔀 P3: automated bean↔cardano-node+locli parity on a local devnet (PRODUCER= RUN_SECS= REF_JSON=); locli leg owner-gated (lode/runbooks/perf-diff-parity.md)
	PRODUCER="$(strip $(PRODUCER))" RUN_SECS="$(strip $(RUN_SECS))" REF_JSON="$(strip $(REF_JSON))" $(NIX) ./scripts/perf-cluster-parity.sh

#=== Living documentation (rule 2) =============================================
docs: ## 📚 Refresh lode/ indices (OKF frontmatter + per-dir index.md — ADR-0019)
	$(NIX) ./scripts/lode-frontmatter.sh
	$(NIX) ./scripts/lode-index.sh

docs-check: ## 📚 Verify lode/ links + ADR numbering + OKF conformance + generated index freshness
	$(NIX) ./scripts/lode-check.sh
	$(NIX) ./scripts/lode-index.sh --check

cddl-check: ## 📐 Validate bean's encoded wire messages against the vendored Cardano CDDL (cddl/specs/)
	$(GRADLE) :network-protocols:test :ledger-conway:test --tests "*CddlConformance*" --rerun-tasks

notebook: ## 📓 Open the runbooks as executable bash-kernel Jupyter notebooks (jupytext-paired)
	nix develop --accept-flake-config ./lode/runbooks -c \
	  bash -c 'jupytext --sync lode/runbooks/*.md && jupyter lab lode/runbooks'

#=== Repo & governance gates ===================================================
repo-init: ## 🧱 One-time: git init, hooks, gh repo create --private, push
	./scripts/repo-init.sh "$(REPO)" "$(MAIN_BRANCH)"

license-check: ## 📝 Verify every source file carries the Apache-2.0 header (rule 14)
	$(NIX) ./scripts/check-license-headers.sh

commit-check: ## 🧾 Verify commits carry no attribution/co-author trailers (rule 13)
	$(NIX) ./scripts/check-commit-trailers.sh

tech-debt-check: ## 🧹 Warn when a $(COMMIT_RITUAL)-commit tech-debt sweep is due (rule 7)
	$(NIX) ./scripts/tech-debt-check.sh $(COMMIT_RITUAL)

prune-worktrees: ## 🌿 Rule 17: report (dry-run) done/orphaned worktrees+branches; PRUNE_ARGS=--apply to prune
	@bash scripts/prune-worktrees.sh $(PRUNE_ARGS)

native-access-check: ## 🔒 ADR-0008: --enable-native-access confined to the allow-list (no buildSrc blanket)
	$(NIX) bash scripts/check-native-access.sh

dep-direction-check: ## 🔒 ADR-0009: module deps flow downward; ledger-conway stays native-free
	$(NIX) bash scripts/check-dependency-direction.sh

helidon-confined-check: ## 🔒 Helidon web dep stays confined to bean-index (Step 3 transport)
	$(NIX) bash scripts/check-helidon-confined.sh

nul-bytes-check: ## 🔒 RELAY-11: no raw NUL (0x00) byte in tracked text sources (*.java, Makefile, *.mk, *.kts, *.sh — grep/ripgrep skip a NUL-bearing file as binary)
	$(NIX) bash scripts/check-no-nul-bytes.sh

# RELAY-11: nul-bytes-check is a verify-rules prerequisite (below), now that the 4 pre-existing
# tracked files that carried a raw NUL inside a Java string/char literal (a delimiter in
# Cip26TokenRegistrySource / ProducerService, and NUL-handling tests in JsonTest /
# IndexSegmentProperties) — the exact RELAY-11 grep-invisibility class TipWavefront had (3d6db51bc).
# Escape those to `\0` / `\u0000` (byte-identical at runtime, keeps the file text/grep-visible), then
# and `nul-bytes-check` is wired into the verify-rules chain below, enforcing it fleet-wide.

relay-proxy-proto-check: ## 🔒 RELAY-9: relay fly.toml proxy_proto handlers ⇄ <NET>_PROXY_PROTO env stay in lock-step
	$(NIX) bash scripts/check-relay-proxy-proto.sh

verify-rules: license-check commit-check tech-debt-check docs-check native-access-check dep-direction-check helidon-confined-check relay-proxy-proto-check nul-bytes-check shellcheck-check ## 🛡  Run all policy gates
	@printf "$(C_B)✓ all governance gates passed$(C_RST)\n"

verify-rejects: ## 🚫 Reject-side corpus — bean rejects what the network rejects (gates every enforce flip; HE-D, lode/plan/honest-enforcing-node.md)
	$(GRADLE) --no-daemon \
		:consensus:test --tests "com.zw3rk.bean.consensus.HeaderRejectCorpusTest" \
		:ledger-conway:test --tests "com.zw3rk.bean.ledger.conway.Phase1RejectCorpusTest" \
		:plutus-uplc:test --tests "com.zw3rk.bean.plutus.uplc.Phase2RejectCorpusTest" \
		--rerun-tasks

reject-diff: ## 🚫🆚 Reject-side DIFFERENTIAL vs a stock cardano-node (HE-D6): submit manufactured-invalid txs, confirm the node rejects (REJECT_SOCKET= REJECT_MAGIC=). Run on the node's host.
	@test -n "$(strip $(REJECT_SOCKET))" || { printf "$(C_B)reject-diff needs REJECT_SOCKET= (the stock node's N2C socket) [REJECT_MAGIC=$(REJECT_MAGIC)]$(C_RST)\n"; exit 2; }
	$(GRADLE) :bean-wallet:rejectDiff -PrejectArgs="--socket $(strip $(REJECT_SOCKET)) --magic $(strip $(REJECT_MAGIC))"

ci-local: ## 🤖 Reproduce CI locally (verify-rules + full test suite)
	$(NIX) make verify-rules test

#=== Integrate to master (checkpoints) =========================================
sync-master: ## 🔀 Checkpoint: rebase this worktree onto master + fast-forward master (VERIFY="gradle build" full gate; VERIFY=true skips)
	$(if $(strip $(VERIFY)),VERIFY="$(strip $(VERIFY))",) $(NIX) ./scripts/sync-master.sh

#=== Housekeeping ==============================================================
offload-db: ## 💾 Move this worktree's Cardano chain/db data onto /Volumes/Cardano (symlinked; safe, idempotent, lsof-guarded)
	$(NIX) bash scripts/offload-db-to-cardano.sh

clean: ## 🧽 Remove build outputs and generated FFM sources
	$(GRADLE) clean || true
	rm -rf */build build .gradle
