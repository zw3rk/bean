---
type: Report
title: "PKG-07R9 proposed zw3rk API census at 5272650c8"
date: 2026-07-26
---

# PKG-07R9 proposed zw3rk API census at `5272650c8`

## Result and authority

R9 refreshes the proposal-only supported-API census after the combined consensus-operator,
neutral N2N-follow, strict checkpoint, and secure Leios-key work. The immutable structural source
base is `5272650c8433a536c292f121025d187036027769`.

This is D-02A evidence only. It does not accept D-02B, authorize a source cut, name a final
repository, or grant remote, publication, deployment, or live-system authority:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Its 1,716 data rows have SHA-256
`2fad69e1ff4af236234f5cdff2113061059d70356f5ed63ca1af0024ee9b3371`.
The production observation stream contains 2,511 data rows and has SHA-256
`e5b76fc219743d9e7391c2354db4e24695b44345d4f8a8d2fe7d95c4c57a10e5`.

Two complete invocations of
[`scripts/refresh-bean-supported-api.sh`](../../scripts/refresh-bean-supported-api.sh), each pinned
to the exact committed R9 structural base and starting from its committed R8 table, produced
byte-identical tables and observation streams. Each invocation also performs two observation
extractions and requires byte identity before generating the proposal.

## Exact census

| Measure | R8 | R9 |
|---|---:|---:|
| All data rows | 1,710 | 1,716 |
| Production type rows | 1,576 | 1,580 |
| Proposed-supported type rows | 713 | 732 |
| Adapter-needed type rows | 799 | 798 |
| Prohibited type rows | 64 | 50 |
| Kalxas type rows | 1,101 | 1,101 |
| Bitgongjakso type rows | 475 | 479 |
| Distinct provider-project/symbol pairs | 439 | 441 |
| Proposed provider-project/symbol pairs | 141 | 154 |
| All `PROPOSED` rows | 749 | 770 |
| All non-`PROPOSED` rows | 961 | 946 |

The exact production-key delta, keyed by owner, consumer project/path, and provider
project/symbol/source, is 15 removed, 19 added, and 1,561 retained keys. Their sorted streams hash
to `4a4d1c16dfc1490f767f38c5ccdb961c5a30985c6a67f2e74503e97cf5edfc2a`,
`6b7ea0fc2c26e7765a67cb9a88b707b2aa64c017164faf00b5ef981bcebf5626`, and
`585a297822fa0cf10713c2538e9a1da68d763bab68470eeaa444b509a8d67089`,
respectively.

R9 contains 12 artifact rows, 80 named-configuration rows, 37 API/Gradle closure rows, three native
rows, one exact service row, two distribution rows, and one meta row. Statuses are exactly 770
`PROPOSED`, 849 `REMEDIATION-REQUIRED`, 83 `OVERAPPROXIMATION`, and 14 `BLOCKED-D06`.

## Boundary effects

The N2N-follow package moves the neutral session, factory, pipeline, peer-discovery, and peer
endpoint seams from prohibited `node-app` internals to retained `node-diffusion` APIs. The two
consumer-specific `N2nFollowSessions.1` and `PeerDiscovery.Query` signature dependencies are
recorded as exact current closures; policy permits them only through the declared supported API
edge. The legacy monolithic `MultiPeerFollower` agency surface is absent.

The consensus packages replace owner consumption of `BlockForge`, node-local nonce checkpoints,
node-local Leios key material, and a replay-only parameter record with narrow retained seams:
`LeadershipScheduleProbe`, `PraosNonceCheckpoint`, `LeiosVotingKey`, and `PParamsScalars`.
Checkpoint integrity is checksummed with BLAKE2b-256 and startup rejects corrupt or invalid
checkpoint state. Leios key generation uses native blst BLS12-381 IETF BLS KeyGen. Its persisted
bundle is versioned and validated; the secret file uses atomic `CREATE_NEW` with POSIX `0600`
permissions or fails closed without writing secret bytes.

Exactly 14 prohibited production keys and one adapter-needed key disappear; the 19 replacement
keys are proposed-supported. Kalxas production consumption is unchanged. The graph remains 36
projects, 96 direct production edges, 17 declared test/integration edges, zero live exceptions,
and 12 application distributions. The unresolved owner frontier remains exactly 23 paths.

## Post-base review hardening

Independent review found that `LeiosVotingKey` still extracted TextEnvelope fields with regular
expressions. The review fix replaces that private implementation with bounded strict JSON
root-object/schema parser methods. The change adds no public or nested symbol, Gradle dependency,
owner edge, or production observation key, so it does not change this frozen census and does not
warrant a new observation refresh.

The checker and refresh tool permit only the exact reviewed
`consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVotingKey.java` bytes, SHA-256
`4042031993ab12c7d0d56af2fea7dcb3436841945cecc020a974dca218c6ab47`. Any later byte
change or any additional census-relevant path remains a hard failure.

## Reproducibility and verification

The accepted local evidence is:

    nix develop -c bash scripts/refresh-bean-supported-api.sh \
      --base 5272650c8433a536c292f121025d187036027769 \
      --output /tmp/r9-1.tsv --observations /tmp/r9-observations-1.tsv
    # repeat independently as r9-2; cmp both table and observation outputs
    nix develop -c bash scripts/test/bean-supported-api-test.sh
    nix develop -c bash scripts/check-bean-supported-api.sh
    nix develop -c gradle \
      :crypto-ffi-sodium:check :consensus:check :node-diffusion:check :node-app:check \
      --max-workers=1 --console=plain

The exact structural-base cold Bitgongjakso consumer passed at version
`0.1.0-cut.5272650c8433`; its immutable artifact ledger has SHA-256
`25d2968b44d1c09e6b9a5709cd2f889e5d320234a8459ad7e10c803917a08227`.

The default checker permits the exact recorded remediation domain. The stricter
`--require-remediated` mode remains intentionally red with 946 remediation, blocked, or
overapproximation rows and therefore cannot be used to claim D-02B or a completed repository cut.
