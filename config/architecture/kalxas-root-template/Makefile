.DEFAULT_GOAL := help

.PHONY: help policy-check build check publish release deploy materialize

help:
	@printf '%s\n' \
	  'policy-check  Validate structural no-cut/no-publish root policy' \
	  'build/check/publish/release/deploy/materialize  Intentionally blocked'

policy-check:
	@test -f settings.gradle.kts
	@test -f build.gradle.kts
	@test -f flake.lock
	@test -f .github/workflows/ci.yml
	@! grep -R -E '(^|[[:space:]])(deploy|publish)([[:space:]]|:)' .github/workflows
	@! grep -R -E 'permissions:[[:space:]]*write-all|contents:[[:space:]]*write' .github/workflows
	@! grep -R -E 'SNAPSHOT|mavenLocal\(\)|includeBuild\(|flatDir|files\(|\.\./' \
	  settings.gradle.kts build.gradle.kts gradle.properties
	@printf '%s\n' 'BLOCKED_OWNER_SPECIFIC_NOTICE_ASSEMBLY'
	@printf '%s\n' 'NOT_D01B_NOT_CUT_AUTHORITY'

build check publish release deploy materialize:
	@printf '%s\n' 'BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK — NOT_D01B_NOT_CUT_AUTHORITY' >&2
	@exit 1
