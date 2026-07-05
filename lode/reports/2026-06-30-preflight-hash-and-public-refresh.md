---
type: Report
title: "Preflight hash guard and public refresh - 2026-06-30"
---

# Preflight hash guard and public refresh - 2026-06-30

Scope: harden the local Minswap V2 package preflight so the supplied SRI hash must match the supplied
release tarball, refresh no-secret public evidence, and reconcile the next parallel audits. This does
not claim production publish, Minswap V2 runtime readiness, new public DEX coverage, deterministic
mainnet mempool proof, source-authority closure, deploy/status evidence, or final landing.

Source refresh, 2026-07-05: current `scripts/cnt-dex-gate-preflight.sh` uses `--out-dir=<dir>` and a
single `minswap-v2` lane. The `--out` flag and `minswap-v2-package` lane below are preserved as the
historical artifact captured by this report, not current CLI syntax.

## Hash-Checked Package Preflight

At the time of this report, `scripts/cnt-dex-gate-preflight.sh` recomputed
`nix hash file --sri --type sha256 "$SENTRY_RELEASE_TARBALL"` when both package inputs are supplied.
The `minswap-v2-package` lane is ready only when the recomputed hash equals `SENTRY_RELEASE_HASH`;
mismatches fail closed as `sentry_release_hash_mismatch`.

Commands:

```sh
nix develop --accept-flake-config -c bash scripts/test/cnt-dex-gate-preflight-test.sh

SENTRY_RELEASE_TARBALL=build/bean-sentry-dist-fbb64de1d.tar.gz \
SENTRY_RELEASE_HASH='sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=' \
  scripts/cnt-dex-gate-preflight.sh \
    --require-lane=minswap-v2-package \
    --out=lode/reports/cnt-dex-gate-preflight-20260630T015500Z.properties
```

Current equivalent shape:

```sh
SENTRY_RELEASE_TARBALL=build/bean-sentry-dist-fbb64de1d.tar.gz \
SENTRY_RELEASE_HASH='sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=' \
  scripts/cnt-dex-gate-preflight.sh \
    --require-lane=minswap-v2 \
    --out-dir=lode/reports/cnt-dex-gate-preflight-current
```

Result:

- `cnt-dex-gate-preflight-test`: passed, including the mismatched-hash negative case.
- `sentry_release_hash_actual=sha256-FWY9Lb2oKfsrZ1+8JsEcdlDblUHHH4GAZ4r4+rTlW6M=`.
- `sentry_release_hash_matches=true`.
- `lane_minswap_v2_package_ready=true`.
- `lane_minswap_v2_runtime_ready=false`.
- Runtime blockers remain:
  `minswap_v2_pool_pairs_url controlled_topology cardano_node cardano_socket clickhouse worker_version`.

The package artifact is still an ignored local tarball built from the previous package-preflight commit
`fbb64de1d`; a production publish should regenerate a target-consistent tarball or explicitly choose
the intended release target before bumping `flake.nix`.

## Public Evidence Refresh

Run id: `20260630T014642Z`.

Commands:

```sh
scripts/public-dex-cnt-recheck.sh \
  --run-id=20260630T014642Z \
  --out-dir=lode/reports/public-dex-cnt-recheck-20260630T014642Z

scripts/public-mempool-recheck.sh \
  --run-id=20260630T014642Z \
  --out-dir=lode/reports/public-mempool-recheck-20260630T014642Z

scripts/source-authority-recheck.sh \
  --run-id=20260630T014642Z \
  --out-dir=lode/reports/source-authority-recheck-20260630T014642Z
```

Results:

- Public Worker remains `0.1.0+220462deb1f7` at git
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed `2026-06-29T13:12:20Z`.
- `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`.
- `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`; `WINGRIDERS_V2` remains implemented-only.
- Public DEX label audit passed: pools `200`, pairs `200`, volume `100`, orderbook fills `0`,
  trades `5754`, labels `30216`, shortened raw fallbacks `25`.
- Public CNT label audit passed: tokens `100`, detail rows `25`, registry rows `102`, shortened raw
  fallbacks `0`; the required HOSKY row still renders `HOSKY`.
- Public mempool route is reachable but empty: `rows=0`, `body_rows=0`, no freshest timestamp.
- Source-authority refresh archived current Splash/Spectrum and VyFinance public snapshots. Splash pool
  overview still reports `1217` rows with the same family counts; the overview hash changed to
  `5eed9dcbfc8708b360a7c08be0ac63a855a9dec66d6d58be73c6293e780e38c5`, but no primary
  source-to-deployed closure was found. VyFinance still exposes `307` app/API rows and app version
  `1.0.159`, with no public deployed-contract source/hash manifest.

## Parallel Audit Outcomes

- Todo coherence (`Socrates the 4th`, `019f1634-e2bb-79a0-bccd-95cc2e8faabd`): found stale wording
  in the analytics/UI plans that still read as if the Minswap V2 package lane was unready. The plans
  now qualify those as historical baseline-preflight statements.
- Source authority (`Godel the 4th`, `019f1634-b1ca-7e40-9b3e-557eb708ad9f`): confirmed
  Splash/Spectrum remains blocked on unresolved live-family source-to-deployed closure and
  consumed-order context; VyFinance remains blocked on primary deployed source/hash authority.
- Release/deploy (`Zeno the 4th`, `019f1634-cd3a-7af3-ad3f-0a3605db5959`): found the hash-match
  preflight gap fixed in this batch. Runtime/deploy/publish gates remain blocked on production inputs.
- Full-index protocols (`Harvey the 4th`, `019f1634-954e-7732-94b3-056ce0925e2e`): confirmed
  Muesli/GeniusYield/Splash full-index lanes remain blocked on a complete mainnet index. The plan now
  clarifies that Sundae `Record` order discovery has an audit command. A later same-day follow-up
  adds `sundaeV3PoolSpendAudit` for indexed non-swap pool-spend variant discovery, so the remaining
  Sundae blocker is complete-index execution plus real fixture evidence.

## Todo Reconciliation

- [x] Minswap V2 package preflight now validates the supplied SRI hash against the supplied tarball.
- [x] Fresh no-secret public DEX/CNT, mempool, and source-authority evidence is archived.
- [x] Stale todo wording about the package lane being unready is corrected.
- [x] Full-index command handoff now distinguishes Sundae `Record` order audit coverage and the later
  `sundaeV3PoolSpendAudit` tooling coverage from the remaining real fixture/full-index evidence gaps.
- [ ] Minswap V2 runtime deploy/freshness/live pending evidence remains open.
- [ ] WingRiders public coverage remains open.
- [ ] Recurring CNT/CIP-26 reload health remains open.
- [ ] Deterministic mainnet mempool and live pending/filled proof remain open.
- [ ] Splash/Spectrum and VyFinance public registration remain blocked on source authority.
- [ ] Final fast-forward-only landing remains open.
