# AGENTS.md

Read `CLAUDE.md` before changing this repository.

This is the materialized zw3rk bean node repository. Keep Bean node, protocol, ledger, storage,
diagnostics, and test-fixture changes inside the supported public boundary. Wallet, relay/swarm,
control-plane, sentry, ClickHouse, indexer, analytics, and owner-operations source belongs in its
downstream owner repository and must not be reintroduced here.

Local build and test work is authorized. Publication, deployment, remote creation, credential
access, and live-system work are not authorized by this repository guidance.

Readiness is `READY_ZW3RK_NODE_ONLY`.
Legal readiness is `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

Do not run repository-wide formatters from feature worktrees. Format only edited files and verify
that no unrelated path changed.
