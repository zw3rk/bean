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
- Initial simplification RED/GREEN:
  `5b9f36641345b1135475a89b349eb647f6d2cc61` /
  `cad32c0f00d6303d58634d338f7b78c28ff49c80`.
- Reviewed-owner-input RED/GREEN:
  `3468709c3d7e7db97d097357dc08b7caae610044` /
  `b5a6f04d199cdf4f8388366d4ebc0f85b13ef8ed`.
- Proof-copy/cold-check race RED/GREEN:
  `034a64f842f524f1757d87ebab3ce259a327a357` /
  `df55151d3eb44e5eadd06aed32ac30d2a30d9a1a`.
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
- explicit immutable, independently reviewed Kalxas and Bitgongjakso cold-proof bundles bound to
  the same owner, CUT, and derived version;
- absent, distinct, out-of-source Kalxas and Bitgongjakso output/evidence paths; and
- the exact clean protected Bitgongjakso `www` HEAD.

It then invokes the committed history filters, copies `LICENSE` and
`config/license-header.txt` byte-for-byte, verifies each owner-specific root-template `NOTICE`,
installs the exact reviewed project/buildSrc locks and verification metadata, creates deterministic
assembled-root commits, and runs owner policy plus separate absent-cache cold checks. Every
output/evidence path must also be outside the immutable artifact repository and both proof bundles.
Proof installation iterates only the hard-coded 8/14 owner payload inventories, binds every copied
byte to the initially verified manifest SHA, and cannot interpret a later manifest path as a
destination. After each cold check it rechecks clean status, no remotes, and every installed proof
byte before writing evidence. It creates no remote and does not alter zw3rk.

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
rejection, required and tamper-evident owner proof inputs, exact proof-byte installation,
byte-exact legal roots, separate cold caches, clean no-remote outputs, protected `www`, source and
artifact path confinement, dirty source rejection, and deterministic delete-and-rerun comparison
of all refs, the complete Git tree, and every evidence file. Deterministic barrier negatives also
prove that a proof manifest changed after initial verification cannot escape an owner output and
that a cold target which dirties its repository cannot reach PASS.

The real history filters, Gitleaks scan, full strict R12 closure, immutable artifact builds, and
owner Gradle builds remain later serialized gates. They are not claimed by the focused fixture.

## Next safe move

After this branch is integrated with the other approved pre-split work, regenerate the R12 census
at the new master tip. Do not materialize final owner repositories until the strict source gate and
immutable artifact tuple are both green.
