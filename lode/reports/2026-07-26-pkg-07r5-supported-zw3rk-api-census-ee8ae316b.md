---
type: Report
title: "PKG-07R5 proposed zw3rk API census at ee8ae316b"
date: 2026-07-26
---

# PKG-07R5 proposed zw3rk API census at `ee8ae316b`

## Result and authority

R5 refreshes the proposal-only supported-API census after the accepted retirement of
`from-genesis-indexer` and `ledger-api`, the PKG-15 sentry-domain extraction, and the PKG-14
wire-neutral transaction-reference change. The immutable structural source base is
`ee8ae316b44307e29931a23ec492e372970efc9a`.

This is D-02A evidence only. It does not accept D-02B, publish an artifact, authorize a source cut,
or grant remote, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,684 data rows have SHA-256
`98023a9f592ba482958b19b86addd19687c63d5acd9727de8298b0cea9ddaddd`.
The production observation stream contains 2,470 data rows and has SHA-256
`3ce181fdb4501319c393f1e20ddee986d2e7a14eeee2244b39e775d171338588`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each starting
from the exact committed R5 structural base and its committed R4 table, produced byte-identical
tables and observation streams. Each invocation also performs two observation extractions per pass
and requires a fixed point after proposed-signature extraction.

## Exact census

| Measure | R4 | R5 |
|---|---:|---:|
| All data rows | 1,699 | 1,684 |
| Production type rows | 1,574 | 1,559 |
| Proposed-supported type rows | 696 | 696 |
| Adapter-needed type rows | 791 | 786 |
| Prohibited type rows | 87 | 77 |
| Kalxas type rows | 1,107 | 1,092 |
| Bitgongjakso type rows | 467 | 467 |
| Distinct provider-project/symbol pairs | 448 | 438 |
| Proposed provider-project/symbol pairs | 133 | 133 |
| All `PROPOSED` rows | 732 | 732 |
| All non-`PROPOSED` rows | 967 | 952 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 15 removed, zero added, and 1,559 retained keys. The sorted removed-key
stream hashes to `ee13a6b8cfcd48fc8197172c09a8a391d431b8a29043a41041c006512ae36321`;
the empty added-key stream hashes to
`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`; and the retained-key stream
hashes to `b0dc060cf0c46e5aba8a787fd8971db4b45b703d629ba15075adbfbd6f378ee6`.
All 15 removed keys were consumed by the retired
`from-genesis-indexer/src/main/java/com/zw3rk/bean/indexer/FromGenesisLiveMain.java`.

R5 contains 11 artifact rows, 72 exact named-configuration rows, 35 API/Gradle closure rows, three
native rows, one service row, two distribution rows, and one meta row. Statuses are exactly 732
`PROPOSED`, 864 `REMEDIATION-REQUIRED`, 75 `OVERAPPROXIMATION`, and 13 `BLOCKED-D06`.

## Corrected observation arithmetic

The pre-refresh handoff forecast of 2,480 observation rows was arithmetically wrong; it subtracted
15 unique type keys from the R4 observation count as though every key had one evidence row.
The committed R4 table proves that the 15 retired keys represented 25 observation rows:

- 10 keys each had both `explicit-import` and `jdeps-bytecode` evidence;
- five keys had only `jdeps-bytecode` evidence; therefore
- the exact derivation is `2,495 - (10 × 2 + 5 × 1) = 2,470`.

The R5 stream independently contains 855 explicit-import, 25 fully-qualified, 1,559 bytecode, and
31 same-package-lexical observations, totaling 2,470. Extraction semantics were not changed to
force the stale forecast.

## Audited supported surface

The proposed provider-project/symbol domain remains 133 exact pairs. The node-diffusion proposal
remains the R4 exact allowlist: 25 symbols observed directly by downstream production plus four
public nested signature classes. Its two generated non-public nested classes remain
`current-closure`. R5 does not promote a whole project, a new node-diffusion symbol, a raw N2C
lifecycle type, an unfrozen Leios wire/client type, or any `node-app` implementation type.

The R5 generator emits `API-R5-*` type IDs and `CLOSURE-R5-NODE-*` generated closure IDs. An
unmapped node-diffusion observation remains
`adapter-needed/new-unreviewed-node-seam/PKG-07B`; unexpected generated nested classes fail closed.
The checker and refresh entry points both pin the exact R5 structural base.

## Derived build and distribution closure

Configuration ownership is regenerated from the exact 31-project module graph plus observed
production owners. There are 72 rows: four named configurations for each of 18 downstream
projects. The retirement removes four `from-genesis-indexer` rows and PKG-15 adds four
`sentry-domain` rows.

Application distributions are independently derived from committed application-plugin
declarations:

- Bitgongjakso:
  `bean-wallet+node-app+relay-app+tx-fuzzer`, remediated through `LEAN-05,PKG-16D`.
- Kalxas:
  `bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+
  sentry-validator`, remediated through `PKG-16C`.

No `from-genesis-indexer` type, configuration, application, artifact, special-case policy, or
`BLOCKED-D04B` row remains.

## Verification

The accepted local evidence is:

    nix develop -c gradle classes --max-workers=1 --console=plain
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base ee8ae316b44307e29931a23ec492e372970efc9a \
      --output /tmp/r5-1.tsv --observations /tmp/r5-observations-1.tsv
    # repeat independently as r5-2; cmp both table and observation outputs
    bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains red with 952 remediation, blocked, or overapproximation rows
and therefore cannot be used to claim D-02B or a completed repository cut.
