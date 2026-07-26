---
type: Report
title: "PKG-07R4 proposed zw3rk API census at 1df6d5fb0"
date: 2026-07-26
---

# PKG-07R4 proposed zw3rk API census at `1df6d5fb0`

## Result and authority

R4 refreshes the proposal-only supported-API census after LEAN-01 separated the neutral relay
transport seams into `node-diffusion`, the Bitgongjakso relay runtime into `relay-runtime`, and the
relay entry points into `relay-app`. The immutable source base is
`1df6d5fb0fe0da7cabc1ea87496d75a2dece153a`.

This is D-02A evidence only. It does not accept D-02B, publish an artifact, authorize a source cut,
or grant remote, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,699 data rows have SHA-256
`f0278a7d8062a90a2ec171c8c0dc6c3b9eb5bce0330a0e20ae99a64913dc332f`.
The compiled production observation stream contains 2,495 data rows and has SHA-256
`2a8558e9e61354a9f89d1b3976f2472895570a271105a4db5b8d0b50edb0d98d`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each starting
from the exact committed base and its committed R3 table, produced byte-identical tables and
observation streams. The refresh extracts twice per pass, carries unchanged classification policy
through exact keys and Git rename mappings, deletes stale rows, regenerates metadata from the
committed tree, and requires a fixed point after proposed-signature extraction.

## Exact census

| Measure | R3 | R4 |
|---|---:|---:|
| All data rows | 1,706 | 1,699 |
| Production type rows | 1,602 | 1,574 |
| Proposed-supported type rows | 492 | 696 |
| Adapter-needed type rows | 976 | 791 |
| Prohibited type rows | 134 | 87 |
| Kalxas type rows | — | 1,107 |
| Bitgongjakso type rows | — | 467 |
| Distinct provider-project/symbol pairs | 445 | 448 |
| Proposed provider-project/symbol pairs | 81 | 133 |
| All `PROPOSED` rows | 517 | 732 |
| All non-`PROPOSED` rows | 1,189 | 967 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 195 removed, 167 added, and 1,407 retained keys. The sorted removed-key
stream hashes to `7b5bb4c82cd03ece1904472e4134d156745ef4a892367f58531c8175d6097864`;
the sorted added-key stream hashes to
`f70311589e83237b62a297c233e46c344a16d15df35ccaf379fcbe8174dce8cb`.

R4 contains 11 artifact rows, 72 exact named-configuration rows, 35 API/Gradle closure rows, three
native rows, one service row, two distribution rows, and one meta row. The extra native row records
the approved `ProcessMemory` seam's macOS `libproc`/FFM closure; it does not imply D-06 acceptance.

## Audited node-diffusion surface

There is no module-wide promotion. Exactly 25 symbols observed directly in downstream production
bytecode/source and four public nested signature classes may be proposed. The complete allowlist is:

- `com.zw3rk.bean.node.DiffusionObserver`
- `com.zw3rk.bean.node.DiffusionPath`
- `com.zw3rk.bean.node.MetricsCsvPath`
- `com.zw3rk.bean.node.NetworkTarget`
- `com.zw3rk.bean.node.ProcessMemory`
- `com.zw3rk.bean.node.relay.LoggingChainReader`
- `com.zw3rk.bean.node.relay.N2nPeerHealth`
- `com.zw3rk.bean.node.relay.N2nPeerHealth.Fork`
- `com.zw3rk.bean.node.relay.N2nPeerHealth.HealthRow`
- `com.zw3rk.bean.node.relay.N2nPeerHealth.Target`
- `com.zw3rk.bean.node.relay.N2nResponders`
- `com.zw3rk.bean.node.relay.RelayAuth`
- `com.zw3rk.bean.node.relay.RelayAuth.Challenge`
- `com.zw3rk.bean.node.relay.RelayAuth.Policy`
- `com.zw3rk.bean.node.relay.RelayAuth.Response`
- `com.zw3rk.bean.node.relay.RelayAuthCert`
- `com.zw3rk.bean.node.relay.RelayAuthCert.Credential`
- `com.zw3rk.bean.node.relay.RelayBackoff`
- `com.zw3rk.bean.node.relay.RelayBlockPush`
- `com.zw3rk.bean.node.relay.RelayBlockPush.Request`
- `com.zw3rk.bean.node.relay.RelayBlockPush.Request.Done`
- `com.zw3rk.bean.node.relay.RelayBlockPush.Request.Push`
- `com.zw3rk.bean.node.relay.RelayHealthCheck`
- `com.zw3rk.bean.node.relay.RelayHealthCheck.Address`
- `com.zw3rk.bean.node.relay.RelayHealthCheck.Endpoint`
- `com.zw3rk.bean.node.relay.RelayHealthCheck.Host`
- `com.zw3rk.bean.node.relay.RelayHealthCheck.Result`
- `com.zw3rk.bean.node.relay.RelayHealthCheck.Srv`
- `com.zw3rk.bean.node.relay.RelayUpstreamProtocols`

`RelayUpstreamProtocols` is the immutable value-only protocol-set seam consumed by the relay
runtime. `RelayUpstreamClient` remains node-side implementation and is not observed or proposed;
its `N2nDuplex.TxSide`, `RelayBlockPushClient.BlockSource`, and `RelayEgressStatus` signatures
therefore do not cross the supported boundary.

The generated non-public closure is also exact:
`com.zw3rk.bean.node.DiffusionObserver.1` and
`com.zw3rk.bean.node.relay.N2nPeerHealth.Aggregation`. These remain `current-closure`, not
supported API.

The generator classifies any new directly observed node-diffusion symbol as
`adapter-needed/new-unreviewed-node-seam/PKG-07B`; an unexpected public or private nested class under
an approved source fails generation. The independent checker rejects any manually proposed
node-diffusion type or public nested closure outside the same allowlist. The fixture exercises both
the unknown-symbol path and deletion of stale removed-project/application metadata.

## Derived build and distribution closure

Configuration ownership is regenerated from the exact module layers plus production-observation
owners. Application distributions are independently derived from exact committed
`build.gradle.kts` application-plugin declarations:

- Bitgongjakso:
  `bean-wallet+node-app+relay-app+tx-fuzzer`, remediated through `LEAN-05,PKG-16D`.
  `node-app` remains because 17 current operator-tool sources inside it are classified
  Bitgongjakso; removing that residue is LEAN-05. `benchmark` is absent because it is not an
  application plugin project.
- Kalxas:
  `bean-index+from-genesis-indexer+sentry-agent+sentry-coordinator+sentry-enricher+
  sentry-forktracker+sentry-ingest+sentry-validator`, remediated through `PKG-10B,PKG-16C`.

No stale application, configuration, distribution, or artifact row is carried from R3. All old
`LEAN-01` remediation values are translated to `LEAN-05`; LEAN-01 is closed.

## Verification

The accepted local evidence is:

    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 1df6d5fb0fe0da7cabc1ea87496d75a2dece153a \
      --output /tmp/r4-1.tsv --observations /tmp/r4-observations-1.tsv
    # repeat independently as r4-2, then byte-compare both outputs
    bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh
    bash scripts/test/check-dependency-direction-test.sh
    bash scripts/check-dependency-direction.sh

The dependency baseline is 32 projects, 91 direct production edges, and 16 declared
test/integration edges. The default checker permits the exact recorded remediation domain; the
stricter `--require-remediated` mode remains red and therefore cannot be used to claim D-02B or a
completed repository cut.
