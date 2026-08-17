.DEFAULT_GOAL := help

GRADLE ?= nix develop -c gradle
OWNER_PROJECTS := \
	bean-platform benchmark cbor consensus crypto crypto-ffi-sodium ledger-byron ledger-conway \
	ledger-dijkstra network-mux network-protocols node-app node-diagnostics node-diffusion \
	node-observability-api plutus-uplc storage testkit
COLD_PROOF_INPUTS := $(addsuffix /gradle.lockfile,$(OWNER_PROJECTS)) \
	buildSrc/gradle.lockfile \
	gradle/verification-metadata.xml

.PHONY: help boundary-check policy-check cut-cold-preflight cut-cold-check build check test-report test-report-selftest publish release deploy materialize

help:
	@printf '%s\n' \
	  'boundary-check  Validate distribution closure and the diagnostics API boundary' \
	  'policy-check  Validate the retained zw3rk node boundary' \
	  'build/check  Build or test the retained node with exact artifact inputs' \
	  'check  Forces re-execution and fails unless the JUnit XML proves tests ran' \
	  'test-report  Count what the JUnit XML says actually EXECUTED (not the console)' \
	  'test-report-selftest  Prove that gate REJECTS unreadable/empty/failing evidence' \
	  'cut-cold-preflight/cut-cold-check  Strict empty-cache dependency and test proof' \
	  'publish/release/deploy/materialize  Intentionally blocked'

boundary-check:
	@scripts/test/node-boundary-check-test.sh

policy-check: boundary-check
	@test -f settings.gradle.kts
	@test -f build.gradle.kts
	@test -f flake.lock
	@test -f .github/workflows/ci.yml
	@test -f buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
	@test -f gradle/zw3rk-cut-repository.settings.gradle.kts
	@test -f gradle/verification-metadata.xml
	@! grep -R -E '(^|[[:space:]])(deploy|publish)([[:space:]]|:)' .github/workflows
	@! grep -R -E 'permissions:[[:space:]]*write-all|contents:[[:space:]]*write' .github/workflows
	@! grep -R -E 'SNAPSHOT|mavenLocal\(\)|includeBuild\(|sourceControl|flatDir|files\(|useTarget|substitute[[:space:]]*\(|\.\./' \
	  settings.gradle.kts build.gradle.kts gradle.properties \
	  buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
	  gradle/zw3rk-cut-repository.settings.gradle.kts
	@grep -Fq 'ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER' \
	  gradle/verification-metadata.xml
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
	@# Prune .claude: an agent worktree's build/ results are not this run's evidence,
	@# and deleting them would destroy someone else's proof (BEAN-ADR-20260817-24).
	@find . -name .claude -prune -o \
	  -path '*/build/test-results/*' -name 'TEST-*.xml' -delete 2>/dev/null || true
	$(GRADLE) --no-daemon --max-workers=1 --dependency-verification strict \
	  check --rerun-tasks --no-build-cache
	@$(MAKE) --no-print-directory test-report

test-report-selftest:
	@scripts/test/junit-evidence-check-test.sh

test-report: test-report-selftest
	@scripts/test/junit-evidence-check.sh

publish release deploy materialize:
	@printf '%s\n' 'SEPARATE_AUTHORITY_REQUIRED' >&2
	@exit 1
