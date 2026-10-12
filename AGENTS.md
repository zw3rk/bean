# AGENTS.md

Read `CLAUDE.md` before changing this repository. Follow the BUILD/HARDEN
policy in `~/.config/ai/AGENTS.md`: BUILD by default, HARDEN for requested
final qualification or release. Older goal process requirements do not impose
full gates or formal reviews on each BUILD edit; their technical outcome
contracts and the safety boundaries below remain binding.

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
