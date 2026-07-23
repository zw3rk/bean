---
type: Report
title: "PKG-07R3 proposed zw3rk API census at c3a432a6d"
date: 2026-07-23
---

# PKG-07R3 proposed zw3rk API census at `c3a432a6d`

## Result and authority boundary

PKG-07R3 refreshes the proposed zw3rk API census after the wallet and index N2C consumers delegated
their raw lifecycle work to `NodeToClientSession`. The immutable code-only base is
`c3a432a6d9665e097225efc276faf43e27dddd35`.

This is a proposal census under D-02A. It does not accept D-02B, define durable publication
coordinates, authorize a source cut, or grant publication, remote, deployment, or live-system
authority. The checker and this report retain:

    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

The machine table is
[`config/architecture/bean-supported-api.tsv`](../../config/architecture/bean-supported-api.tsv).
Every `proposed-supported` cell and every
`project::<project>@0.0.1-SNAPSHOT` cell remains a proposal-only monorepo description.

## Frozen production census

All 1,706 table data rows pin the exact base. The compiled production observation stream contains
2,545 data rows and has SHA-256
`c05f67f0e394d5f1735562fd5f90670651fe8b87c1962bae3ef8c4e0c44737f9`. Two independent
generations through disposable exact-one-manifest worktrees were byte-identical.

| Measure | R2 | R3 |
|---|---:|---:|
| All table data rows | 1,729 | 1,706 |
| Production type rows | 1,625 | 1,602 |
| Distinct provider symbols | 433 | 445 |
| Owner/provider-symbol pairs | 538 | 546 |
| Proposed exact API symbols | 81 | 81 |
| Proposed nested API symbols | 37 | 37 |
| Proposed-supported type rows | 457 | 492 |
| Adapter-needed type rows | 1,034 | 976 |
| Prohibited type rows | 134 | 134 |
| Non-`PROPOSED` type rows | 1,168 | 1,110 |
| All adapter-needed rows | 1,038 | 980 |
| All `PROPOSED` rows | 482 | 517 |
| Remediation/non-`PROPOSED` rows | 1,247 | 1,189 |
| Rows remediated through PKG-13A | 68 | 10 |

The R3 table SHA-256 is
`771a9db80f1b3ca7f88d07853c6bc4f395b6b4ef3152f3c213e2640d8755505f`. After replacing
field 3 with `<BASE>`, all data rows hash to
`eb4233f3718e8b679770491f6352728e0d30a138b2e7ec750bb938e40c7e0cc2`, production type rows hash
to `24e3e3bf2993da20849cb40d46aa21fc8ec7534e504b6d6ed8017644646d184a`, and the 1,189
non-`PROPOSED` rows hash to
`58b0b935a252c5e27e63d124e6085b4c9988c09059d3a62d6bec7c1999dd5a58`. Their sorted ID list has
the frozen SHA-256
`2b51c2c162791a7c66f44d9b4ec9fbb20e605a39c805535c28c3f181855357cd`.

## Exact key delta

The census key is
`consumer_owner, consumer_project, consumer_path, provider_project, provider_symbol,
provider_source`. Matching keys retain their R2 IDs. Stale keys are deleted. New keys are sorted
bytewise and receive monotonically allocated IDs `API-1626` through `API-1674`.

The exact `P-` set contains 72 keys: 58 non-`PROPOSED` PKG-13A rows and 14 stale `PROPOSED` rows.
Its sorted canonical-key SHA-256 is
`d2148adbf527cb986e5eb20d47a2dc7e46da4d1e5f9ac69d23a1d9c26616c43f`; its normalized full-row
SHA-256 is `8203ae1ed006f8d9a3ba90e934cefc64fcc8e55d00ba49271adc33a4aa41d657`; and its sorted ID-list
SHA-256 is `6e93355dcf5f18d0a29b311a70a30eb419a401925b6c75cb30efeaf13ca57582`.

The exact `P+` set contains 49 keys. Its sorted canonical-key SHA-256 is
`c884b555e376b2ef690e152c2d628a3f2fde734ae88cd72b33725a3fad8eb4f0`; its normalized full-row
SHA-256 is `1ba487b5cfa4688b2990cd26accb07cf79d0b2881f34404d9eb34c1cab16b81a`; and its sorted ID-list
SHA-256 is `74869081b157ed9504738d47996cbe3a8653316f878c2f09b354e732d0c8b081`.

### Complete `P-` inventory

The following groups enumerate every removed ID. Parentheses identify the prior status. Each ID
resolves to exactly one R2 canonical key, and the three hashes above bind the complete keys and
rows.

| Consumer source | Removed IDs |
|---|---|
| `bean-wallet/.../App.java` | `API-0003`, `API-0005`, `API-0006`, `API-0007` (all `REMEDIATION-REQUIRED`) |
| `bean-wallet/.../cli/BeanNodeSession.java` | `API-0009`, `API-0012`, `API-0013`, `API-0014`, `API-0015` (`REMEDIATION-REQUIRED`); `API-0010` (`PROPOSED`) |
| `bean-wallet/.../engine/ChainFollower.java` | `API-0030` (`REMEDIATION-REQUIRED`); `API-0031`, `API-0032`, `API-0035`, `API-0036`, `API-0037`, `API-0038`, `API-0039`, `API-0040` (`PROPOSED`) |
| `bean-wallet/.../engine/SyncEngine.java` | `API-0056`, `API-0057`, `API-0058` (all `REMEDIATION-REQUIRED`) |
| deleted `bean-wallet/.../node/BeanConnection.java` | `API-0061`, `API-0062`, `API-0063`, `API-0064`, `API-0066`, `API-0067` (`REMEDIATION-REQUIRED`); `API-0065` (`PROPOSED`) |
| `bean-wallet/.../node/LocalStateQueryClient.java` | `API-0071`, `API-0074`, `API-0075`, `API-0076`, `API-0077`, `API-0078` (`REMEDIATION-REQUIRED`); `API-0068`, `API-0069` (`PROPOSED`) |
| `bean-wallet/.../node/WalletSubmitter.java` | `API-0080`, `API-0082`, `API-0083` (all `REMEDIATION-REQUIRED`) |
| `bean-wallet/.../reg/PoolRegMain.java` | `API-0086`, `API-0088`, `API-0089`, `API-0090`, `API-0091` (all `REMEDIATION-REQUIRED`) |
| `bean-wallet/.../reject/RejectDifferentialMain.java` | `API-0096`, `API-0097`, `API-0098`, `API-0099` (all `REMEDIATION-REQUIRED`) |
| `bean-wallet/.../ui/SendPanel.java` | `API-0104`, `API-0105`, `API-0106` (all `REMEDIATION-REQUIRED`) |
| `bean-wallet/.../ui/UtxoGraphView.java` | `API-0108`, `API-0109`, `API-0110` (all `REMEDIATION-REQUIRED`) |
| `bean-index/.../node/N2cClient.java` | `API-1363` through `API-1377` (`REMEDIATION-REQUIRED`); `API-1361`, `API-1362` (`PROPOSED`) |

The non-`PROPOSED` subset is exactly the 43 B01 wallet rows
`API-0003`, `API-0005`, `API-0006`, `API-0007`, `API-0009`, `API-0012`, `API-0013`,
`API-0014`, `API-0015`, `API-0030`, `API-0056`, `API-0057`, `API-0058`, `API-0061`,
`API-0062`, `API-0063`, `API-0064`, `API-0066`, `API-0067`, `API-0071`, `API-0074`,
`API-0075`, `API-0076`, `API-0077`, `API-0078`, `API-0080`, `API-0082`, `API-0083`,
`API-0086`, `API-0088`, `API-0089`, `API-0090`, `API-0091`, `API-0096`, `API-0097`,
`API-0098`, `API-0099`, `API-0104`, `API-0105`, `API-0106`, `API-0108`, `API-0109`,
`API-0110`, plus the 15 K01 index rows `API-1363` through `API-1377`. No other
non-`PROPOSED` row was removed.

### Complete `P+` inventory

Every new key uses provider source
`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java`,
`classification=proposed-supported`, `purpose=n2c-session-facade`, `remediation=-`, and
`status=PROPOSED`. The symbol suffixes below expand from
`com.zw3rk.bean.network.protocols.n2c.NodeToClientSession`. The first ID in each group uses
`explicit-import`; the remaining IDs use `jdeps-bytecode`.

| Consumer source | IDs and exact symbol suffixes |
|---|---|
| `bean-wallet/.../App.java` | `API-1626` `(top-level)`, `API-1627` `.SubmissionResult`, `API-1628` `.SubmissionResult.Accepted` |
| `bean-wallet/.../cli/BeanNodeSession.java` | `API-1629` `(top-level)`, `API-1630` `.SubmissionResult`, `API-1631` `.SubmissionResult.Accepted`, `API-1632` `.SubmissionResult.Rejected` |
| `bean-wallet/.../engine/ChainFollower.java` | `API-1633` `(top-level)`, `API-1634` `.ChainPoint`, `API-1635` `.ChainSync`, `API-1636` `.ChainTip`, `API-1637` `.ChainUpdate`, `API-1638` `.ChainUpdate.RollBackward`, `API-1639` `.ChainUpdate.RollForward`, `API-1640` `.Intersection`, `API-1641` `.Intersection.Found` |
| `bean-wallet/.../engine/SyncEngine.java` | `API-1642` `(top-level)`, `API-1643` `.MempoolSize`, `API-1644` `.MempoolSnapshot`, `API-1645` `.Monitor` |
| `bean-wallet/.../node/LocalStateQueryClient.java` | `API-1646` `(top-level)`, `API-1647` `.QueryResult`, `API-1648` `.QueryResult.Failure`, `API-1649` `.QueryResult.Success` |
| `bean-wallet/.../node/WalletSubmitter.java` | `API-1650` `(top-level)`, `API-1651` `.SubmissionResult` |
| `bean-wallet/.../reg/PoolRegMain.java` | `API-1652` `(top-level)`, `API-1653` `.SubmissionResult`, `API-1654` `.SubmissionResult.Accepted`, `API-1655` `.SubmissionResult.Rejected` |
| `bean-wallet/.../reject/RejectDifferentialMain.java` | `API-1656` `(top-level)`, `API-1657` `.SubmissionResult`, `API-1658` `.SubmissionResult.Rejected` |
| `bean-wallet/.../ui/SendPanel.java` | `API-1659` `(top-level)`, `API-1660` `.SubmissionResult`, `API-1661` `.SubmissionResult.Accepted`, `API-1662` `.SubmissionResult.Rejected` |
| `bean-wallet/.../ui/UtxoGraphView.java` | `API-1663` `(top-level)`, `API-1664` `.SubmissionResult`, `API-1665` `.SubmissionResult.Accepted`, `API-1666` `.SubmissionResult.Rejected` |
| `bean-index/.../node/N2cClient.java` | `API-1667` `(top-level)`, `API-1668` `.QueryResult`, `API-1669` `.QueryResult.Failure`, `API-1670` `.QueryResult.Success`, `API-1671` `.QueryStage`, `API-1672` `.SubmissionResult`, `API-1673` `.SubmissionResult.Accepted`, `API-1674` `.SubmissionResult.Rejected` |

The 49 keys use 19 of the exact 20 facade classes; their sorted symbol-list SHA-256 is
`1558f7707a65f424e78246d9fa4c8281965ddc1eee4aa5866ffe3154456cdb41`. The complete 20-class
facade identity remains `fc334fcf5afc047f305334a698be433507ea9845aeedcd9e7a6ff70232ba054f`.
`Intersection.NotFound` is the sole facade class not consumed by these new keys. There is no
non-facade `P+`, no replacement remediation, and no new closure row.

## Pinned evidence and checker behavior

`META-BASE` pins the immutable-base inputs:

| Input | SHA-256 |
|---|---|
| `config/architecture/kalxas-extraction.paths` | `7c4e03e7d8ab49745397b8470a0161ce904a081b1e6264cea023910cad9db4c8` |
| `config/architecture/bitgongjakso-extraction.paths` | `956c886ac7f2e41dc993b3e9cc6e3f1a7a2c4076fefc944bbd603fe99749f17d` |
| `config/architecture/zw3rk-bean-retained.paths` | `d941e915da816e079138daa97eb9a207e057a1090c085899e99d30946e6f5a9a` |
| `config/architecture/module-layers.tsv` | `9d6ced3d668e70c30717e63c2e0692f14a27a498bd358fe6a8c57c8a8621298d` |

`CLOSURE-CURRENT` retains settings hash
`282aa832d362a2271cf794983b16a5301218ab494a57d2b0a7f4d98a94497fc6` and recursive
`build.gradle.kts` tree hash
`f95e2989203c6b772e5b95551e75896664c4f1f30d833e82f76b1a69369acb66`.
Dependency direction remains 29 projects, 82 direct main edges, nine declared test/integration
edges, and seven live exceptions.

The universal-manifest base already contains the historical R2 census and fan-out rows. The checker
now accepts exactly one addition:

    classify	generated/shared-contract	literal	lode/reports/2026-07-23-pkg-07r3-supported-zw3rk-api-census-c3a432a6d.md	-	split-coordinator	-	-	-

The fixture rejects the missing addition, an extra row, a duplicate addition, a mutated addition,
mutated historical R1 and R2 rows, bare CR, CRLF, and missing-final-LF forms. Authority, exact-class
signature, hard-deny, closure, ID, key, ordering, and pinned-hash negative cases remain enforced.

The real manifest deliberately remains unchanged under the worker lease, so the real checker fails
closed with:

    ✗ config/architecture/kalxas-extraction.paths delta is not the exact one generated/shared row
    AUTHORITY PROPOSES_D02B_NOT_ACCEPTED

A disposable worktree at the immutable base with exactly the expected row passes twice with
byte-identical output SHA-256
`65620e6ee966f3d23bddfd36651dea318215776ba2b5f1a69c8f1925f661f368`.
`--require-remediated` fails at exactly 1,189 rows and prints
`NOT_D02B_NOT_PUBLICATION_AUTHORITY`.

## Verification and next safe move

The package verification is:

    nix develop --accept-flake-config -c gradle classes --offline \
      --console=plain --max-workers=1
    bash scripts/test/bean-supported-api-test.sh
    # checker twice in a disposable exact-one-manifest worktree
    bash scripts/test/check-dependency-direction-test.sh
    bash scripts/check-dependency-direction.sh
    bash -n scripts/check-bean-supported-api.sh \
      scripts/test/bean-supported-api-test.sh
    shellcheck scripts/check-bean-supported-api.sh \
      scripts/test/bean-supported-api-test.sh

The coordinator should independently audit this exact four-path package, add only the one manifest
row above, and regenerate the lode indexes. It should then freeze the integrated census tip before
leasing PKG-07B-R3 fan-out regeneration. None of those steps accepts D-02B.
