---
type: Report
title: "D-02B immutable ledger value surface V1 at a6a16b388"
date: 2026-07-26
---

# D-02B immutable ledger value surface V1 at `a6a16b388`

## Result and authority

This bounded implementation wave reviewed the 227 exact R3 observations assigned to `B07`,
`K02E`, `K02F`, `K03C`, `K03D`, `K03G`, `K04B`, `K05C`, `K05F`, `K06B`, `K06D`, `K07A1`,
`K07A2`, `K07B`, `K07C`, `K09A`, `K09B`, `K09C`, `K09D`, and `K17`. It reclassifies exactly
173 observations as `proposed-supported` lockstep ledger values and deliberately leaves 54
observations under their existing remediation status.

This is a D-02A proposal update implementing the immutable-value policy accepted by
[ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md). The checker still emits
`STATUS PROPOSAL_ONLY` and `AUTHORITY PROPOSES_D02B_NOT_ACCEPTED`. This report does not accept the
literal final D-02B allowlist, publish an artifact, authorize a source cut, create a remote, or
authorize live/deployment work.

The inputs and outputs are pinned by:

- implementation base:
  `a6a16b3887c3206c4c6fcdadeb5ddf50e89889d4`;
- universal-manifest delta base:
  `b3acb8fae738d23c82a07e0f0378cab2031fe963`;
- historical census base carried by every row:
  `c3a432a6d9665e097225efc276faf43e27dddd35`;
- selected sorted row-ID SHA-256:
  `7d41cd494c2eab8d45d8c2a8a2276d40c0ea0cb40ae9cff99b9e5e1bf77eb013`;
- accepted sorted row-ID SHA-256:
  `9f07dba20f5bd180f4322af3c9e9c70e14c4d5d53e1853e5971e0c669e2ce352`;
- unresolved sorted row-ID SHA-256:
  `5f98a257fba96470cd4ec9a7a1754576aa64a0fa7d631810fa91ad6cb296c6b1`;
- selected, accepted, and unresolved sorted `(child_id, row_id)` SHA-256:
  `7cf4fa23e50f6ad17d8a9e523ed737f393c541bfc1d30fd8e90c88702b97f2d7`,
  `4bd4dcf8d1716655e3a454d1a1e20bb611480d4189c3fcc96126810b56ae8be1`, and
  `1f62e1bd7c84bd67830251cd0085196e7ebe721d0a7ea417ce3d8f9555e83ddf`;
- accepted and unresolved canonical 18-field row SHA-256:
  `973a48c07034bee3bf0bc22f46174b6c071a871dc47eaf3e5c8d3d7abf602f49` and
  `f765c0a0f39524f4b5f3e6f3499ce2889f57d9c4f5d8ab4654ef2dd67acfc2f5`; and
- updated complete table SHA-256:
  `90130eef66f4a6ee95ffa66a629bf7a9631ed82ab1c6a8680e3734c43b8d4700`.

Every hash input is sorted in `LC_ALL=C` byte order and has exactly one trailing LF per value.

## Declaration and ownership audit

Declaration kind was not treated as proof. The declaration and transitive public signature of
every observed provider symbol were inspected. The accepted values contain only scalars, immutable
JDK values, other accepted values, and collections/byte arrays with explicit ownership.

Narrow ownership defects were corrected in `AssetId`, `Credential`, `Nonce`, `Cert`,
`Certificates`, `PoolDistribution`, the supported nested transaction values, and
`WitnessSet.PlutusScript`. Arrays are now copied at construction and exposure; pool-owner byte
arrays are deep-copied; and the certificate and pool-distribution lists are copied at
construction. The pre-existing behavior and wire encodings are unchanged.

Five generated-class closure rows make the bytecode boundary explicit:

- `PoolDistribution.PoolStake`, `WitnessSet.PlutusScript`, and
  `WitnessSet.PlutusScript.Language` are transitive proposed signatures;
- unobserved `Cert.UpdateDRep` and `WitnessSet.VkeyWitness` remain classified internal nested
  closure, not new supported observations; and
- the canonical five-row closure block SHA-256 is
  `6b6db4f0a6fc16b5a4006793d7fd157b56363bba4833f64104172619abc48708`.

## Exact card delta

The table below is the complete V1 fan-out delta. “Accepted” means reclassified
`proposed-supported` under D-02A; it does not mean final D-02B acceptance.

| R3 child | Selected | Accepted | Still unresolved |
| --- | ---: | ---: | ---: |
| `B07-FUZZER-LEDGER` | 2 | 0 | 2 |
| `K02E-INDEX-LEDGER-PROJECTION-CERTS` | 14 | 14 | 0 |
| `K02F-INDEX-LEDGER-PROJECTION-CORE` | 4 | 1 | 3 |
| `K03C-INDEX-GOV-EPOCH-SCHEDULE` | 3 | 3 | 0 |
| `K03D-INDEX-GOV-TRACKER` | 15 | 12 | 3 |
| `K03G-INDEX-GOV-WITHDRAWALS` | 5 | 2 | 3 |
| `K04B-INDEX-LEDGER-ASSET` | 24 | 15 | 9 |
| `K05C-INDEX-HTTP-DEX-RICH` | 4 | 4 | 0 |
| `K05F-INDEX-HTTP-OGMIOS-VALUE-TX` | 4 | 3 | 1 |
| `K06B-INDEX-SCAN-BLOCK-NETWORK` | 10 | 8 | 2 |
| `K06D-INDEX-SCAN-JSON` | 2 | 2 | 0 |
| `K07A1-INDEX-DEX-CORE-TRADE` | 15 | 10 | 5 |
| `K07A2-INDEX-DEX-PENDING-POOL` | 17 | 12 | 5 |
| `K07B-INDEX-LEDGER-DEX-MIN-MUESLI` | 33 | 31 | 2 |
| `K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE` | 35 | 29 | 6 |
| `K09A-INDEX-CNT` | 12 | 12 | 0 |
| `K09B-INDEX-POOL` | 6 | 6 | 0 |
| `K09C-INDEX-DEFI` | 7 | 7 | 0 |
| `K09D-INDEX-UTXORPC` | 5 | 2 | 3 |
| `K17-LEIOS-WIRE` | 10 | 0 | 10 |
| **Total** | **227** | **173** | **54** |

The exact accepted map is:

```text
K02E-INDEX-LEDGER-PROJECTION-CERTS	14	API-0728..API-0741
K02F-INDEX-LEDGER-PROJECTION-CORE	1	API-0744
K03C-INDEX-GOV-EPOCH-SCHEDULE	3	API-0624..API-0626
K03D-INDEX-GOV-TRACKER	12	API-0638..API-0648,API-0651
K03G-INDEX-GOV-WITHDRAWALS	2	API-0860,API-0862
K04B-INDEX-LEDGER-ASSET	15	API-0513..API-0515,API-0518,API-0595..API-0598,API-0653,API-0656,API-0658..API-0661,API-0782
K05C-INDEX-HTTP-DEX-RICH	4	API-1074,API-1103,API-1188..API-1189
K05F-INDEX-HTTP-OGMIOS-VALUE-TX	3	API-1106,API-1185,API-1187
K06B-INDEX-SCAN-BLOCK-NETWORK	8	API-1202..API-1204,API-1206..API-1207,API-1209,API-1237,API-1239
K06D-INDEX-SCAN-JSON	2	API-1235..API-1236
K07A1-INDEX-DEX-CORE-TRADE	10	API-0948,API-0952..API-0960
K07A2-INDEX-DEX-PENDING-POOL	12	API-1000..API-1001,API-1003..API-1006,API-1008..API-1009,API-1013,API-1015..API-1017
K07B-INDEX-LEDGER-DEX-MIN-MUESLI	31	API-0963..API-0967,API-0969..API-0970,API-0972..API-0980,API-0982..API-0985,API-0987..API-0992,API-0994..API-0995,API-0997..API-0999
K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE	29	API-1018..API-1022,API-1024..API-1031,API-1033,API-1035..API-1036,API-1038..API-1040,API-1042..API-1046,API-1048,API-1051,API-1053..API-1055
K09A-INDEX-CNT	12	API-0919,API-0921,API-0923,API-0928..API-0935,API-0940
K09B-INDEX-POOL	6	API-0937..API-0939,API-1379..API-1381
K09C-INDEX-DEFI	7	API-0941..API-0947
K09D-INDEX-UTXORPC	2	API-1422..API-1423
```

The exact unresolved map is:

```text
B07-FUZZER-LEDGER	2	API-0494..API-0495
K02F-INDEX-LEDGER-PROJECTION-CORE	3	API-0742..API-0743,API-0765
K03D-INDEX-GOV-TRACKER	3	API-0649..API-0650,API-0652
K03G-INDEX-GOV-WITHDRAWALS	3	API-0858..API-0859,API-0861
K04B-INDEX-LEDGER-ASSET	9	API-0516..API-0517,API-0519,API-0654..API-0655,API-0657,API-0855..API-0857
K05F-INDEX-HTTP-OGMIOS-VALUE-TX	1	API-1186
K06B-INDEX-SCAN-BLOCK-NETWORK	2	API-1205,API-1238
K07A1-INDEX-DEX-CORE-TRADE	5	API-0949..API-0951,API-0961..API-0962
K07A2-INDEX-DEX-PENDING-POOL	5	API-1002,API-1007,API-1011..API-1012,API-1014
K07B-INDEX-LEDGER-DEX-MIN-MUESLI	2	API-0971,API-0996
K07C-INDEX-LEDGER-DEX-SPLASH-SUNDAE	6	API-1032,API-1041,API-1049..API-1050,API-1052,API-1056
K09D-INDEX-UTXORPC	3	API-1424..API-1426
K17-LEIOS-WIRE	10	API-1347..API-1356
```

## Fail-closed frontier

The 54 rows remain visible for exact reasons:

- 22 `ConwayBlockBody` / `BlockTransaction` observations: collection and raw-byte ownership is
  incomplete and the signature reaches mutable transaction/witness state;
- 20 top-level `Transaction` observations: multiple byte-array collections and governance values
  are not owned at construction/exposure, so repairing it is not a narrow local defect;
- one `WitnessSet` observation (`API-1056`): its lists are not copied and `plutusDatums` exposes
  mutable byte-array elements;
- one `ProtocolParams` observation (`API-1238`): its transitive `CostModels.byLanguage()` map
  exposes mutable `long[]` values; and
- all ten K17 observations (`API-1347..API-1356`): the Leios wire is explicitly pre-freeze and
  remains adapter work even if a declaration happens to be a record.

The global remediation frontier falls from 1,189 to 1,016 rows. No unresolved row was omitted,
renumbered, or assigned a replacement classification.

## Verification contract

The implementation is accepted for integration only when all of the following pass from the
feature tip with `--max-workers=1`:

```sh
nix develop -c gradle :ledger-conway:test \
  --tests com.zw3rk.bean.ledger.conway.ByteArrayDefensiveCopyTest \
  --max-workers=1 --console=plain
nix develop -c gradle classes --max-workers=1 --console=plain
bash scripts/test/bean-supported-api-test.sh
nix develop -c bash scripts/check-bean-supported-api.sh
nix develop -c gradle :ledger-conway:check :bean-index:check :tx-fuzzer:check \
  --max-workers=1 --console=plain
```

The focused test was demonstrated red before the provider fixes (six failing ownership tests) and
green after them (ten tests). The complete checker must retain `STATUS PROPOSAL_ONLY`, report the
five new generated-class closure rows in its bytecode totals, and report exactly 1,016 remaining
remediation/blocked/overapproximation rows.

Post-rebase execution on the final feature tree produced:

- focused ownership test: green, 10 tests;
- checker fixtures: green;
- full API bytecode checker: green, 114 proposed symbols, 129 source classes, 154 source API
  edges, and 1,016 remediation rows;
- Lode index and document gates: green;
- `:ledger-conway:check` and `:bean-index:check`: green; and
- `:tx-fuzzer:propertyTest`: green, but `:tx-fuzzer:test` is not green because
  `N2nConsumerFuzzTest.adversarialTxsDeliveredInWindowAreNeverAdmitted` closes mux channel 4 after
  the intentionally undecodable body.

The N2N failure reproduced twice on this feature worktree and once unchanged in a disposable clean
worktree at coordinator master `266f6c2e3b90d40895a1ccfb0a5f0d3ed8a2eec2`. This wave changes no
N2N, mux, or tx-fuzzer source. The aggregate three-module command therefore remains accurately
reported as failed by a pre-existing deterministic test failure; it is not represented as a green
gate here.
