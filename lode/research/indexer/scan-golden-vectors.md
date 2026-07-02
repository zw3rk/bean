---
type: Research
title: "cardanoscan golden vectors — deterministic value-level validation of the compat surface"
---

# cardanoscan golden vectors — value-level validation of the compat surface

**What / why (task #61).** The cardanoscan-compat surface had two checks: the
[cardanoscan-parity](cardanoscan-parity.md) unit test asserts routes are *wired* (SHAPE — every
route resolves, never the catch-all 404, and the stub registry documents the null-stubbed fields),
and `make scan-diff` (`scripts/scan-diff.sh`) compares a hand-picked *live* entity against
cardanoscan.io (an online, apiKey-gated oracle). Neither pins the **values** a reshaper produces in
CI. This adds a deterministic, network-free **golden corpus** that does.

Source: `ScanGoldenVectorsTest`, `ScanGoldenScenario`, `MiniJson`
(`bean-index/src/test/java/com/zw3rk/bean/index/http/scan/`); fixtures under
`bean-index/src/test/resources/scan-golden/`; recorder `scripts/scan-capture.sh` (`make
scan-capture`).

## Synthetic ground truth, not an oracle

Following the CLAUDE.md *synthetic-ground-truth* pattern: each fixture's `expected` values are
**hand-computed from its own synthetic `input`** — no cardanoscan, no node, no network. The test
runs the *production* reshaper (`ScanBlockApi` / `ScanTxApi` / `ScanPoolApi` / `ScanAssetApi` /
`ScanAccountApi` / `ScanGovApi` / `ScanNetworkApi` / `ScanEpochApi`) over the *same* input via
`ScanGoldenScenario` and asserts field-equality against the golden. Because the inputs are
controlled, every expected number/hex/boolean is derivable by inspection (a divergence surfaces as a
local assertion failure, not a 0.01 % delta against an oracle to bisect).

Hashes/credentials in a fixture use the `<name>Fill` byte-fill convention
(`Fixtures.hash28(0x0b)` ⇒ the 28-byte `0b0b…0b`), so the expected hex is trivial to write and read.
`ScanGoldenScenario` builds the exact synthetic records / index projections the reshapers consume
(mirroring the hand-built `Scan*Test`s); it supports only the fields the corpus exercises and throws
on anything unrecognised.

## Partial + stub-masked, by design

A golden lists **only the fields it pins** (a *partial* golden), and any field currently registered
in `ScanStubs.registeredKeys()` is **skipped** (never scored as a mismatch). Two consequences the
task requires:

- a fixture never breaks when another agent starts serving a *newly-derived* field (the parity
  contract: partial goldens must survive the surface growing), and
- **un-stubbing** a field — removing its key from `ScanStubs` *and* serving it for real —
  automatically re-enables that field's golden check with no test edit.

The mask key is `<stubPrefix>.<leafFieldName>`, where `stubPrefix` is the resource the entity's
fields live under (`block`, `transaction`, `pool`, `asset`, `rewardAccount`, `governance`,
`network`, `network.protocolParams`, `epoch` — `ScanGoldenScenario.stubPrefix`). This maps every
registered `ScanStubs` key exactly (e.g. a served `priceMem` under the protocol-params response →
`network.protocolParams.priceMem`, which is registered → skipped). `ScanStubs.registeredKeys()` is
the single live source of truth read at test time (the mirror of the `/api/v1/_meta/stubs` set the
live `scan-diff` reads).

## The corpus (entities × eras × features)

| Fixture | Entity / reshaper | What it pins |
|---|---|---|
| `block-byron-ebb` | block / ScanBlockApi | a Byron **EBB** (no txs, protocol major 1, no VRF); genesis-prev / null crypto shape |
| `block-shelley-ada` | block | a **Shelley** block (major 2), one ada-only tx; totals + txids |
| `block-conway-mint-transfer` | block | a **Conway** block (major 9); `assetTxCount` counts a **transfer** *and* a **mint** (2) |
| `tx-features` | transaction / ScanTxApi | mint + withdrawal + stake&pool certs + spend redeemer + gov proposal/vote + validity + treasury; `scriptDataHash`/`timestamp`/`metadata` masked |
| `tx-plain-ada` | transaction | the minimal tx — stable empty mint/withdrawal/redeemer arrays + zero cert/gov counts |
| `pool-registered` | pool / ScanPoolApi | registry (pledge/cost/margin/owners/relays/metadata/vrf) + delegator count; live/active stake masked |
| `pool-retiring` | pool | a scheduled retirement (`status`/`retiringEpoch`); **ground truth: a `pool_retirement` cert drops the VRF + metadata** from the registry view |
| `asset-native-token` | asset / ScanAssetApi | supply / holders / txCount / fingerprint id / first-mint slot; `metadata` masked |
| `account-delegated` / `account-undelegated` | account / ScanAccountApi | stake credential + `isScript`; `delegatedPool` (null when undelegated); status/stake/rewards masked |
| `gov-action-info` | govAction / ScanGovApi | an `InfoAction` proposal + raw NO/YES/ABSTAIN tally + anchor; `votingPower` masked |
| `gov-drep` | drep / ScanGovApi | a registered DRep + anchor + its cast vote; `votingPower` masked |
| `network-params-complete` / `network-params-partial` | networkParams / ScanNetworkApi | the Shelley-era pparams (both modes); the later-era + price fields are registered stubs (masked) |
| `network-state` | networkState / ScanNetworkApi | the schema-stable staleness marker (`stale`/`asOf`); pots masked |
| `epoch-basic` / `epoch-active-stake` | epoch / ScanEpochApi | the epoch number + `isCurrent`; and (with a real accounting projection) the frozen **mark** active stake + pool count + `asOf` |

`ScanGoldenVectorsTest.everyReshaperIsCovered` asserts all eight reshapers appear. The comparator
itself is unit-tested (`stubbedFieldsAreSkippedButServedFieldsAreCompared`,
`numbersCompareNumerically`).

## Recording real-oracle vectors (deferred)

`scripts/scan-capture.sh` (`make scan-capture ENTITY= SELECTOR=`) records a **real** cardanoscan
response (with `SCAN_ORACLE_KEY`, else bean's own live response) into a fixture under
`scan-golden/oracle/`. That subdirectory is **deliberately ignored** by the CI loader (which lists
only `*.json` directly in `scan-golden/`, and rebuilds each input through `ScanGoldenScenario` —
which a real capture cannot be replayed by). The captures share the fixture schema
(name/entity/provenance/`expected` + the `/_meta/stubs` snapshot) so a future live-comparison harness
can consume them uniformly. Real-oracle goldens are deferred here (no apiKey in this environment);
the synthetic corpus is the deterministic floor.

## Run

```
nix develop -c gradle :bean-index:test \
  --tests "com.zw3rk.bean.index.http.scan.ScanGoldenVectorsTest" --console=plain
```
