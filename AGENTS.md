# AGENTS.md

Follow the BUILD/HARDEN policy in `~/.config/ai/AGENTS.md`: BUILD by default, HARDEN for requested
final qualification or release. Older goal process requirements do not impose full gates or formal
reviews on each BUILD edit; their technical outcome contracts and the safety boundaries below
remain binding.

This is the materialized zw3rk bean node repository described by ADR-0040. It holds one artifact
family: the Bean node application together with its CBOR codecs, cryptography, ledgers, consensus,
network protocols, chain storage, diagnostics, observability seam, and test fixtures. Keep every
change inside that family; work on any other subject belongs in the repository that owns it.

## Boundary

- Maintain the public node, protocol, ledger, storage, diagnostics, and fixture artifact family.
- Add a project only when it is part of that family; anything else belongs in its own repository.
- Use exact immutable publication coordinates only after their separate acceptance.
- Never commit keys, wallets, databases, captures, raw evidence, state, build output, or secrets.
- Preserve protocol, consensus, ledger, rollback and chain-sync/checkpoint integrity;
  never weaken their semantic checks to accept a candidate.
- Copyright is zw3rk pte. ltd. and Moritz Angermann <moritz@zw3rk.com>
  under Apache-2.0 (`NOTICE`).
- Do not run repository-wide formatters from feature worktrees. Format only edited files and verify
  that no unrelated path changed.

## Authority

The retained source boundary (readiness) is `READY_ZW3RK_NODE_ONLY`. Local development, build, test,
native verification, and distribution verification are authorized. Artifact publication, remote
creation, credential access, deployment, and live-system changes are not authorized by this
repository guidance and require separate authority.
Legal readiness is `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`.

## Leios / magic-164 operations

Before touching the Leios testnet producer, its wallets, or its pools, read
`lode/runbooks/leios-darwin2-operations.md`. Two points cost hours when rediscovered:
`cardano-cli` cannot query a Dijkstra ledger (it fails, and fails *silently* under `2>/dev/null`,
yielding zero balances) — use `bean-wallet` (`WalletCliMain`) instead; and the node log exceeds
5 GB, so always read a bounded tail, never the whole file.

## Verification

In BUILD, deliver a coherent behavior slice and run its affected smoke/regression checks.
Use `make policy-check` when changing the artifact boundary. Keep authors through fixes;
use separate worktrees for concurrent writers. Harmless fixture/mock/build repairs are
allowed when the semantic oracle is unchanged; early reviews are advisory.

In HARDEN, configure the exact immutable artifact environment and run the full integrated
`make check` gate, or `make cut-cold-check` when empty-cache qualification is required.
Independently review consequential consensus, ledger, persistence and security changes.
Rerun checks invalidated by later changes. Publication, release, deployment, and
materialization targets remain fail-closed and require the authority stated above.

## Next step

After the open NDC, ledger phase-2, and plutus-uplc work is committed and the other worktrees are quiet, run the naming and history remediation in `lode/plan/2026-10-29-iohk-iog-naming-and-history-remediation.md`. Do not start it while those branches are still committing. Do not force-push or publish.

When that work is verified, delete that plan file and delete this section. The finished tree must not name the plan.
