# Fresh adversarial review handoff — 2026-08-10

Review only. No remediation is authorized or implemented.

## Identity

- Branch: `fix/204-incomplete-withdrawal-drain`
- HEAD: `233c1f1ca1d487d37ea8d2d867b814b59fe1bd91`
- Full report: `lode/reports/2026-08-10-fresh-adversarial-defensive-code-review.md`
- Pre-existing dirty report/handoff were preserved and not overwritten.
- New review writes are only this handoff and the new fresh report.

## First remediation tranche recommended after approval

1. Add exact negative/positive tests for block-number succession, bootstrap witnesses, unrelated
   reference-script laundering, missing redeemers, false non-Plutus validity, and ExUnits overflow.
2. Fix those ledger/consensus gates with one contextual chain transition and one authoritative
   script-purpose plan.
3. Add snapshot selected-file/generation tests, then bind manifest-selected state/tables, raw cache,
   overlay, network, base point, and schema to one generation.
4. Route production LSM persistence through the existing secure-directory backend.

Do not change the existing synthetic checkpoint/fast-restart positive fixtures without separate
owner authorization. The fresh full offline check remains red for those deterministic fixture
incompatibilities; one mempool timing test was flaky and passed on focused rerun.

## Highest-risk findings

- `BEAN-ADR-20260810-01`: strict Mithril checks do not prove selected state/tables are signed.
- `BEAN-ADR-20260810-02`: snapshot cache/overlay identity is heuristic; overlapping base/overlay UTxO
  is enumerated twice and can double derived stake.
- `BEAN-ADR-20260810-03`: normal forward adoption omits `child.blockNo == parent.blockNo + 1`.
- `BEAN-ADR-20260810-04`: bootstrap witnesses are discarded and bootstrap inputs skip witnesses.
- `BEAN-ADR-20260810-05/06/07`: reference inputs, missing redeemers, and false validity tags leave
  script/phase-2 completeness fail-open.
- `BEAN-ADR-20260810-08`: aggregate ExUnits can overflow and bypass the pre-CEK mempool cap.
- `BEAN-ADR-20260810-10`: the production Path LSM crash protocol is weaker than the existing secure
  backend.

No Critical issue remained after independent challenge. The invalid blocks found here are rejected
by honest Cardano nodes; no canonical-chain theft was demonstrated.

## Safest simplifications

- One contextual chain-extension predicate.
- One ledger script-purpose/redeemer/datum plan.
- One content-addressed snapshot generation.
- One secure-directory LSM persistence path.
- One bounded durable atomic-blob helper for small sidecars.
- One bounded HTTP/redirect helper.

## Decisions needed

- Authorize regression tests and a remediation tranche.
- Decide separately whether the stale synthetic positive fixtures may change.
- Decide strict snapshot policy/custom roots for public followers.
- Approve cache rebuild/unknown-overlay discard during snapshot-generation migration.
- Confirm bootstrap-address and from-genesis Byron support posture.
- Define Leios retention and ChainDb forced-frontier policy.

No production systems, credentials, networks, pushes, publications, or deployments were touched.
