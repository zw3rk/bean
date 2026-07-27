# Kalxas Cardano data — structural root overlay

This CUT-05B overlay defines the complete Kalxas project root: `bean-index`, `dex-pending`,
`kalxas-chain-adapter`, `kalxas-chain-model`, `sentry-agent`, `sentry-coordinator`,
`sentry-domain`, `sentry-enricher`, `sentry-event`, `sentry-forktracker`, `sentry-ingest`,
`sentry-protocol`, `sentry-spool`, and `sentry-validator`. The list is exact and unconditional.

This is a root-policy overlay, not a materialized repository or build-ready consumer. Project build
files still contain monorepo project relationships. They must be converted to exact immutable zw3rk
coordinates, and those coordinates must be locked to accepted artifacts, before any downstream
build readiness claim. Readiness: `BLOCKED_COORDINATE_CONVERSION_AND_ARTIFACT_LOCK`.

The shared `LICENSE` and license header remain byte-exact materializer inputs. This overlay
carries the owner-specific `NOTICE` granted by all three owners; downstream notices retain the
upstream zw3rk pte. ltd. attribution required by Apache-2.0 section 4(d).
Legal readiness: `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

The manual CI workflow is read-only and policy-only. All build, check, publish, release, deploy,
and materialize Make targets fail closed. Nothing here permits publication, deployment, remote
creation, credential access, or live-system changes.

Marker: `NOT_D01B_NOT_CUT_AUTHORITY`.
