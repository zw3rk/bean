---
type: Report
title: "CNT/DEX ops - Splash/Spectrum bounded consumed-order audit"
---

# CNT/DEX ops - Splash/Spectrum bounded consumed-order audit

Original run ID: `20260701T094025Z`

Host: `idx`

Index: `/srv/bean-index/fg/mainnet-lsm-idx`

## Result

The read-only bounded Splash/Spectrum consumed-order audit passed with status `0`.
The scan intentionally stopped after satisfying the positive evidence requirements,
so this is not an exhaustive Splash/Spectrum full-index audit.

Artifact:

- `operator-bundle/full-index-audits/splash-spectrum-consumed-order-bounded.json`
- `operator-bundle/full-index-audits/splash-spectrum-consumed-order-bounded.status`
- `operator-bundle/full-index-audits/splash-spectrum-consumed-order-bounded.command.txt`
- `operator-bundle/full-index-audits/splash-spectrum-consumed-order-bounded.stdout.txt`
- `operator-bundle/full-index-audits/splash-spectrum-consumed-order-bounded.stderr.txt`
- `operator-bundle/full-index-audits/run-info.properties`

Key fields:

- `scan.complete=false`
- `scan.stop_reason=requirements_satisfied`
- `scan.max_credential_matches=50000`
- `credential_matches=1`
- `operation_candidates=1`
- `spend_status.spent_order_refs=1`
- `consumed_transactions.count=1`
- `pool_context.before=1`
- `pool_context.after=1`
- `public_coverage_claim=false`

The matched order is a Splash/Spectrum `spotOrder` created by
`00019dae35f8a346e0fd1bb8018e294a6b72d105333bd5e36dfd89138229b479#2` and consumed by
`288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`. The before/after pool
context is on the currently unresolved `cfmm:v4` family, so this evidence is useful for the next
fixture/decoder pass but must not claim public coverage by itself.

## Acceptance Note

Accepted for bounded positive chain evidence:

- spent Splash/Spectrum order ref exists;
- consuming transaction exists in the mainnet index;
- before-pool context exists;
- after-pool context exists.

Not accepted for public coverage:

- the scan is bounded, not exhaustive;
- unresolved-family source or accepted inferred deployed-script policy is still needed;
- broader golden vectors, decoder registration, backfill/load, route evidence, label audits, and UI
  evidence are still open.
