# AGENTS.md

Read `CLAUDE.md` before changing this repository.

This is the materialized zw3rk bean node repository. It holds one artifact family: the Bean node
application together with its CBOR codecs, cryptography, ledgers, consensus, network protocols,
chain storage, diagnostics, observability seam, and test fixtures. Keep every change inside that
family; work on any other subject belongs in the repository that owns it.

Local build and test work is authorized. Publication, deployment, remote creation, credential
access, and live-system work are not authorized by this repository guidance.

Readiness is `READY_ZW3RK_NODE_ONLY`.
Legal readiness is `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

Do not run repository-wide formatters from feature worktrees. Format only edited files and verify
that no unrelated path changed.
