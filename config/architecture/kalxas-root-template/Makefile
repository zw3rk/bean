.DEFAULT_GOAL := help

.PHONY: help policy-check cut-cold-check build check publish release deploy materialize

help:
	@printf '%s\n' \
	  'policy-check  Validate structural no-cut/no-publish root policy' \
	  'cut-cold-check  Fail-closed cold dependency proof (currently metadata-blocked)' \
	  'build/check/publish/release/deploy/materialize  Intentionally blocked'

policy-check:
	@test -f settings.gradle.kts
	@test -f build.gradle.kts
	@test -f flake.lock
	@test -f .github/workflows/ci.yml
	@test -f buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt
	@test -f gradle/zw3rk-cut-repository.settings.gradle.kts
	@test -f gradle/verification-metadata.xml
	@! grep -R -E '(^|[[:space:]])(deploy|publish)([[:space:]]|:)' .github/workflows
	@! grep -R -E 'permissions:[[:space:]]*write-all|contents:[[:space:]]*write' .github/workflows
	@! grep -R -E 'SNAPSHOT|mavenLocal\(\)|includeBuild\(|sourceControl|flatDir|files\(|dependencySubstitution|\.\./' \
	  settings.gradle.kts build.gradle.kts gradle.properties \
	  buildSrc/src/main/kotlin/com/zw3rk/bean/build/OwnerDependencies.kt \
	  gradle/zw3rk-cut-repository.settings.gradle.kts
	@grep -Fq 'ZW3RK_CUT_ARTIFACTS_VERIFIED_BY_SETTINGS_LEDGER' \
	  gradle/verification-metadata.xml
	@printf '%s\n' 'READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY'
	@printf '%s\n' 'NOT_D01B_NOT_CUT_AUTHORITY'

cut-cold-check: policy-check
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
	nix develop -c gradle --no-daemon --max-workers=1 --refresh-dependencies \
	  --dependency-verification strict clean check

build check publish release deploy materialize:
	@printf '%s\n' 'BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK — NOT_D01B_NOT_CUT_AUTHORITY' >&2
	@exit 1
