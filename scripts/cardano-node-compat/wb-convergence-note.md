# WB substitution convergence (f-converge, 2026-10-30)

ONE translator: `wb-translate-lib.sh` (sourced, never executed). Both
`cardano-node.sh` and `bean-bwrap.sh` source it and delegate to it for
topology peers, pool-dir discovery, the kes/vrf/opcert triple check, the
conway warning, and comma joining; neither carries an inline copy of those
rules. The topology merge is ALWAYS on for both entry points (Producers
plus P2P localRoots/publicRoots accessPoints, dedup, order kept) under ONE
malformed-entry policy: any entry lacking its host/port (or any mistyped
container) fails closed with exit 2, never a silent drop. Input-side
staging stays per caller (bulk/single key files vs. per-node key dirs).
`bean-bwrap.sh` keeps its CLI; the launcher path is unchanged.

Deleted (superseded, no production caller — verified by repo-wide grep):
`node-app/.../bench/wbcompat/{WbGenesis,WbKeys,WbTopology}.java` and their
three unit tests (deleted too: they only exercised the deleted classes).
Reason: the translators duplicated the shell translator with no caller;
the executed translation is the shell library plus `WbBootDryRun`.

`WbBootDryRun.Report#bootable` renamed to `argvPlausible`: the dry run
never binds ports or checks reachability, so it cannot promise a boot.
`NetworkTarget.resolve`-style validation was rejected instead: it covers
only public named networks, while this launcher targets local devnets
with arbitrary `--network` labels.

Tests (all point at the executed path): `selftest.sh` (cardano-node.sh
dry-run), launcher `selftest` (bean-bwrap delegation),
`wb-boot-contract-test.sh` (`WbBootDryRunMain` CLI contract).

Note (resolved — kept for the trail): `lode/runbooks/wb-boot-smoke.md`
(moved out of the Java tree by f-docs) used the old `bootable` term, and
`run-bean-local-cluster.sh` (untracked in this worktree, like the rest of
the wb-substitution spike) carried the old DUPLICATED comment pointing at
`bean-bwrap.sh`. Both are gone: the runbook uses `argv-plausible` and no
DUPLICATED block remains (see the f-deadcode follow-up below).

Follow-up (f-deadcode, 2026-10-30): the DUPLICATED block is gone — the
launcher header and `run-bean-local-cluster.md` now point at `bean-bwrap.sh`
/ `wb-translate-lib.sh` as the ONE translator instead of repeating the rules
(spike-only placement per the boundary doc recorded in both). The
`Report` javadoc dispute is settled to heuristic `argvPlausible` scope, and
the resolve-semantics refusal case moved from `wb-boot-contract-test.sh`
section F to this selftest (`selftest.sh` section 23). `wb-boot-smoke.md`
now uses the `argv-plausible` term. Node 0 peerless boot (launcher task 2):
fixed on the w-peerless track — unseeded bwrap now emits
`--target peerless:<magic>`, pinned by the launcher `selftest` node 0 shape
assertion, instead of the KNOWN-FAILING no-`--target` shape.
