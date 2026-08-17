.DEFAULT_GOAL := help

GRADLE ?= nix develop -c gradle
OWNER_PROJECTS := \
	bean-platform benchmark cbor consensus crypto crypto-ffi-sodium ledger-byron ledger-conway \
	ledger-dijkstra network-mux network-protocols node-app node-diagnostics node-diffusion \
	node-observability-api plutus-uplc storage testkit
COLD_PROOF_INPUTS := $(addsuffix /gradle.lockfile,$(OWNER_PROJECTS)) \
	buildSrc/gradle.lockfile \
	gradle/verification-metadata.xml

.PHONY: help boundary-check ops-supervisor-check policy-check cut-cold-preflight cut-cold-check \
  build check test-report test-report-selftest test-pairing-check tech-debt-check secret-scan \
  install-hooks publish release deploy materialize

help:
	@printf '%s\n' \
	  'boundary-check  Validate distribution closure and the diagnostics API boundary' \
	  'ops-supervisor-check  Execute the ops/darwin-2 supervisor guards (exit status, single-instance, reap)' \
	  'policy-check  Validate the retained zw3rk node boundary' \
	  'build/check  Build or test the retained node with exact artifact inputs' \
	  'check  Forces re-execution and fails unless the JUnit XML proves tests ran' \
	  'test-report  Count what the JUnit XML says actually EXECUTED (not the console)' \
	  'test-report-selftest  Prove that gate REJECTS unreadable/empty/failing evidence' \
	  'cut-cold-preflight/cut-cold-check  Strict empty-cache dependency and test proof' \
	  'test-pairing-check  Advisory: report production classes without a matching test (never fails)' \
	  'tech-debt-check  Fails when a tech-debt sweep is due; advisory only via the pre-push hook' \
	  'secret-scan  Run gitleaks over the tracked tree and verify the .gitleaksignore digest' \
	  'push-secret gate  Installed by install-hooks; refuses to push a range carrying the unrotated key (S-2)' \
	  'install-hooks  Symlink the committed governance hooks into .git/hooks' \
	  'publish/release/deploy/materialize  Intentionally blocked'

boundary-check:
	@scripts/test/node-boundary-check-test.sh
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

ops-supervisor-check:
	@scripts/test/leios-supervisor-guard-test.sh

# ops-supervisor-check is deliberately NOT a prerequisite here, for the same reason
# test-pairing-check and tech-debt-check are not: CLAUDE.md defines policy-check as the STATIC
# boundary policy, and that suite is not static — it spawns processes, sends SIGKILL, and asserts on
# load-sensitive elapsed times, so on a loaded or slower CI runner it can fail for reasons that have
# nothing to do with the publication boundary. Run it directly with `make ops-supervisor-check`.
policy-check: boundary-check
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
	@scripts/policy-check-forbidden-pattern.sh \
	  'permissions:[[:space:]]*write-all|contents:[[:space:]]*write' .github/workflows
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

# Runs gitleaks over the git-TRACKED tree only (never build output or untracked residue — see
# .gitignore) and verifies every .gitleaksignore row still points at the exact content its
# .gitleaksignore.sha256 digest was recorded against, so a stale allow-list entry can't silently
# keep masking a secret whose value has since changed underneath it. Also runs as a
# policy-check prerequisite (a secret is a boundary/legal problem, unlike test-pairing/tech-debt
# below); this target exists so it can be run standalone too.
secret-scan:
	@scripts/secret-scan.sh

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

publish release deploy materialize:
	@printf '%s\n' 'SEPARATE_AUTHORITY_REQUIRED' >&2
	@exit 1
