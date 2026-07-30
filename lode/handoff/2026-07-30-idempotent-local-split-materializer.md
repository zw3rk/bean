---
type: Report
title: "Idempotent local split materializer handoff"
date: 2026-07-30
---

# Idempotent local split materializer handoff

## Landing state

- Base: `99d99a660041eda10af3d9e8b054301dece53dcf`.
- Branch: `split/idempotent-materializer-99d99`.
- Worktree:
  `/Users/angerman/Projects/iohk/cardano-bean-idempotent-materializer`.
- RED contract: `5b9f36641345b1135475a89b349eb647f6d2cc61`.
- No downstream repository, remote, push, deployment, or zw3rk source removal was performed.

## Decision

The local cut is reversible until CUT-08. Kalxas and Bitgongjakso outputs must be absent before
materialization, and zw3rk remains the unchanged source repository. A failed attempt is recovered
by inspecting the error, deleting the four explicit output/evidence paths, and rerunning the same
command.

The previous journal, archive-authority, prepare/publish/recover phases, sealed acceptance bundle,
in-place zw3rk directory swap, and no-replace rename broker have been removed. Their complexity did
not protect an irreversible operation in the approved local-only workflow.

## Retained contract

`scripts/architecture/run-local-three-owner-split.sh materialize` requires:

- one exact clean committed source at `CUT_SHA`;
- strict final manifests, shared placement, source boundary, and zero-remediation R12 gates;
- one immutable artifact repository and its exact tuple;
- absent, distinct, out-of-source Kalxas and Bitgongjakso output/evidence paths; and
- the exact clean protected Bitgongjakso `www` HEAD.

It then invokes the committed history filters, copies `LICENSE` and
`config/license-header.txt` byte-for-byte, verifies each owner-specific root-template `NOTICE`,
creates deterministic legal-root commits, and runs owner policy plus separate absent-cache cold
checks. It creates no remote and does not alter zw3rk.

The supported-API checker no longer accepts proof inputs that remove remediation rows.
`--require-remediated` means exactly zero adapter, prohibited, blocked, or overapproximation rows.

## Execution order

1. Land the approved pre-split branches and freeze the resulting source tip.
2. Resume CUT-03K and CUT-03B until strict R12 source closure reaches zero.
3. Complete CUT-04 immutable artifact production and its independent lower-level proofs.
4. Run the fresh-output materializer for CUT-07K and CUT-07B, then validate both repositories
   independently.
5. Perform CUT-08 as an ordinary reviewed zw3rk source-removal commit and fast-forward only.
6. Capture post-cut evidence and clean integrated refs/worktrees.

Evidence does not waive or precede source closure.

## Verification and remaining gates

The focused fixture covers waiver-free R12 invocation, all source gates, immutable artifact tuple
rejection, byte-exact legal roots, separate cold caches, clean no-remote outputs, protected `www`,
unsafe path rejection, dirty source rejection, and deterministic delete-and-rerun results.

The real history filters, Gitleaks scan, full strict R12 closure, immutable artifact builds, and
owner Gradle builds remain later serialized gates. They are not claimed by the focused fixture.

## Next safe move

After this branch is integrated with the other approved pre-split work, regenerate the R12 census
at the new master tip. Do not materialize final owner repositories until the strict source gate and
immutable artifact tuple are both green.
