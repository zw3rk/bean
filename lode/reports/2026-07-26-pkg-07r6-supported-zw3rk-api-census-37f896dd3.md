---
type: Report
title: "PKG-07R6 proposed zw3rk API census at 37f896dd3"
date: 2026-07-26
---

# PKG-07R6 proposed zw3rk API census at `37f896dd3`

## Result and authority

R6 refreshes the proposal-only supported-API census after the integrated LEAN-05
observability/performance and forge/PoolTool extraction. The immutable structural source base is
`37f896dd3028466dca428a83cbb04fa2dab93c3b`.

This is D-02A evidence only. It does not accept D-02B, authorize a source cut, name a final
repository, or grant remote, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,693 data rows have SHA-256
`37c309b1a65d983df0c02ce082132e56d358d629b8b1bd3563fdf684b14f56d4`.
The production observation stream contains 2,477 data rows and has SHA-256
`342d936b3799fb0e92fb0b10f362a4aa3ae15436e826be99d7f36fd05ea4c3d0`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R6 structural base and starting from its committed R5 table, produced
byte-identical tables and observation streams. Each invocation also performs two observation
extractions per pass and requires a fixed point after proposed-signature extraction.

## Exact census

| Measure | R5 | R6 |
|---|---:|---:|
| All data rows | 1,684 | 1,693 |
| Production type rows | 1,559 | 1,563 |
| Proposed-supported type rows | 696 | 710 |
| Adapter-needed type rows | 786 | 786 |
| Prohibited type rows | 77 | 67 |
| Kalxas type rows | 1,092 | 1,092 |
| Bitgongjakso type rows | 467 | 471 |
| Distinct provider-project/symbol pairs | 438 | 440 |
| Proposed provider-project/symbol pairs | 133 | 139 |
| All `PROPOSED` rows | 732 | 746 |
| All non-`PROPOSED` rows | 952 | 947 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 17 removed, 21 added, and 1,542 retained keys. Their sorted streams hash
to `184c4ce310794381eae946b5f5d48ae5b71b16f8ce902eb539edac8adece9ba1`,
`95de54e2aa7f67b7746b66b311cadcbc7bf2f4313e40735e943f031b19be2343`, and
`79afe191f7bfb60cc3c6856b501c4069807ebd83a9f2744e7b00d7653a3faf12`,
respectively.

The removed domain is eight performance-tool keys formerly consumed from `benchmark`, plus nine
forge/PoolTool keys formerly consumed from `node-app`. The added domain is eight equivalent
`node-ops-perf` keys, seven relocated forge-adoption keys in `node-ops-forge`, and six
`node-ops-forge` observations of the new versioned tip API. This is a four-key net increase caused
by the explicit service-provider seam and its classpath smoke executable, not silent scanner drift.

R6 contains 12 artifact rows, 76 named-configuration rows, 35 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Statuses are exactly 746
`PROPOSED`, 854 `REMEDIATION-REQUIRED`, 79 `OVERAPPROXIMATION`, and 14 `BLOCKED-D06`.

## Audited observability and service surface

The proposed provider-project/symbol domain grows to 139 exact pairs. The only newly approved
`node-observability-api` symbols are:

- `Cdf`;
- `BeanEventNames`;
- `TipEventSinkContextV1`;
- `TipEventSinkProviderV1`;
- `TipEventSinkV1`; and
- `TipEventV1`.

An unknown symbol from that project remains
`adapter-needed/new-unreviewed-observability-seam/PKG-07B`; the generator does not promote the
project wholesale. The existing exact `node-diffusion` allowlist and fail-closed nested-class
rules remain unchanged.

`SERVICE-TIP.EVENT.V1` records the exact
`TipEventSinkProviderV1` `META-INF/services`/`ServiceLoader` closure between `node-app` and the
optional `node-ops-forge` provider. Its evidence includes the provider-classpath smoke that starts
the dedicated discovery executable on the retained-node `installDist` library classpath plus
exactly the optional current provider JAR. It does not start `FullNodeMain`.
`node-observability-api` has exact artifact metadata and is proposed-supported but remains
`BLOCKED-D06`. `node-app` remains prohibited and coordinate-free.

## Derived build and distribution closure

The committed graph is 35 projects, 93 direct production edges, and 17 declared test/integration
edges. There are 76 configuration rows: four named configurations for each of 19 downstream or
provisionally downstream projects.

Application distributions are derived from committed application-plugin declarations and declared
module ownership, not from provisional source-row ownership:

- Bitgongjakso:
  `bean-wallet+node-ops-forge+relay-app+tx-fuzzer`, remediated through `PKG-16D`.
- Kalxas:
  `bean-index+sentry-agent+sentry-coordinator+sentry-enricher+sentry-forktracker+sentry-ingest+
  sentry-validator`, remediated through `PKG-16C`.

The retained zw3rk `node-app` distribution is deliberately absent from Bitgongjakso's distribution
row even though remaining conditional operator-tool sources still produce Bitgongjakso census
rows.

## Verification

The accepted local evidence is:

    nix develop -c gradle classes --max-workers=1 --console=plain
    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 37f896dd3028466dca428a83cbb04fa2dab93c3b \
      --output /tmp/r6-1.tsv --observations /tmp/r6-observations-1.tsv
    # repeat independently as r6-2; cmp both table and observation outputs
    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains red with 947 remediation, blocked, or overapproximation rows
and therefore cannot be used to claim D-02B or a completed repository cut.
