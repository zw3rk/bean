---
type: Report
title: "P3 ledger-accounting provider exact R12 frontier"
date: 2026-07-27
---

# P3 ledger-accounting provider exact R12 frontier

## Status

This is a correction-work status ledger, not a supported-API refresh or a retirement claim.
The immutable R12 structural base remains `c7a7927b164d0a528a9dfe259f0b00406b9d8329`; its table and
observation stream remain immutable historical evidence and are intentionally structurally stale
after the provider source additions.

Exactly **135** R12 rows are in this package's candidate frontier. Exactly **zero are retired**.
A row can move only after its named consumer is migrated, direct imports disappear, the affected
consumer gates pass, and a later authoritative census records the new structure.

## Corrected provider acceptance

The correction RED is `01e4cf470` and the corresponding GREEN implementation is `4771bcb9b`.
Together they close the five exact-continuation gaps found in the first review:

1. Origin is distinct from a chain point and accepts canonical block number zero; block-zero
   redelivery, rejection of a skipped block one, origin rollback, and annotated snapshot block zero
   are covered.
2. Enacted governance-action deposits return in the ratification block, route to a registered
   reward account or treasury as appropriate, survive checkpoint/rollback/replay, and cannot return
   again through later expiry.
3. Pool deposit is seeded from exact protocol parameters, changes only when enforced parameters
   change, and remains exact across retirement, rollback, and checkpoint restore.
4. A rollback-aware all-output lovelace index now complements the stake-bearing index. It derives
   missing key-17 invalid-collateral fees from inputs minus collateral return, cross-checks explicit
   key 17, supports enterprise and within-block outputs, and is checkpointed.
5. Pending treasury donations seed from snapshot or explicit legacy conversion, accrue from valid
   transactions, transfer and reset at the boundary, and remain exact across checkpoint and
   rollback.

The public closure remains owner-neutral and immutable. This acceptance makes the provider a
consumer-migration candidate; it does **not** retire any R12 row.

Verification on the correction tip:

- Exact-file Nix `javac -proc:none -Xlint:all -Werror` for the three production classes: pass.
- Exact-file Nix `javac -proc:none -Xlint:all -Werror` for
  `LedgerAccountingProviderTest`: pass.
- Direct JUnit launcher: **25/25 tests passed**, zero failures.
- `git diff --check`: pass.
- The shared Gradle lane was intentionally not entered by this isolated worktree.

## Exact 135-row ledger

Each group enumerates every exact R12 id, its current status/reason, and its consumer migration
target.

| Consumer migration target | Exact R12 ids | Count | Current status and reason |
|---|---|---:|---|
| `LedgerAccountingProjection` → provider fold plus Kalxas-owned history, pre-Conway, and committee adapters | `API-R12-0598`, `API-R12-0599`, `API-R12-0600`, `API-R12-0601`, `API-R12-0602`, `API-R12-0603`, `API-R12-0604`, `API-R12-0605`, `API-R12-0606`, `API-R12-0607`, `API-R12-0608`, `API-R12-0609`, `API-R12-0610`, `API-R12-0611`, `API-R12-0612`, `API-R12-0613`, `API-R12-0614`, `API-R12-0615`, `API-R12-0616`, `API-R12-0617`, `API-R12-0618`, `API-R12-0619`, `API-R12-0620`, `API-R12-0621`, `API-R12-0622`, `API-R12-0623`, `API-R12-0624`, `API-R12-0625`, `API-R12-0626`, `API-R12-0627`, `API-R12-0628`, `API-R12-0629`, `API-R12-0630` | 33 | **Partial/candidate, not retired.** The corrected provider can own the Conway fold; history, pre-Conway updating, served committee detail, and consumer migration remain owner-local work. |
| `LedgerAccountingSeed` → exact provider snapshot seed with streamed live UTxO | `API-R12-0631`, `API-R12-0632`, `API-R12-0633`, `API-R12-0634`, `API-R12-0635`, `API-R12-0636`, `API-R12-0637`, `API-R12-0638`, `API-R12-0639`, `API-R12-0640`, `API-R12-0641` | 11 | **Candidate, not retired.** Exact snapshot and explicit legacy seeds now carry all continuable state; consumer migration and parity gates remain. |
| `AccountingCheckpointWriter` → opaque provider checkpoint | `API-R12-0425`, `API-R12-0426` | 2 | **Candidate, not retired.** Requires consumer migration and restart/rollback verification. |
| `AccountingCheckpointStore` → opaque provider checkpoint plus explicit legacy conversion | `API-R12-0797`, `API-R12-0798`, `API-R12-0799`, `API-R12-0800`, `API-R12-0801`, `API-R12-0802`, `API-R12-0803`, `API-R12-0804` | 8 | **Candidate, not retired.** The old split ledger/incremental format still needs a lossless conversion path. |
| `BeanRatifyInputs` → provider-owned governance fold and owner-neutral boundary values | `API-R12-0454`, `API-R12-0455`, `API-R12-0456`, `API-R12-0457`, `API-R12-0458`, `API-R12-0459`, `API-R12-0460`, `API-R12-0461`, `API-R12-0462`, `API-R12-0463`, `API-R12-0464`, `API-R12-0465`, `API-R12-0466`, `API-R12-0467`, `API-R12-0468`, `API-R12-0469`, `API-R12-0470`, `API-R12-0471`, `API-R12-0472`, `API-R12-0473`, `API-R12-0474`, `API-R12-0475`, `API-R12-0476`, `API-R12-0477`, `API-R12-0478` | 25 | **Candidate, not retired.** The provider now owns private governance continuation behind owner-neutral boundary values; the consumer still has to migrate and prove parity. |
| `RatifyEnactment` → provider boundary evaluation/outcome | `API-R12-0725`, `API-R12-0726`, `API-R12-0727`, `API-R12-0728`, `API-R12-0729`, `API-R12-0730`, `API-R12-0731`, `API-R12-0732`, `API-R12-0733` | 9 | **Partial/candidate, not retired.** Provider-owned governance state is complete for this closure; consumer outcome migration remains required. |
| `ScanAccountApi` → `AccountView` | `API-R12-1092`, `API-R12-1093` | 2 | **Candidate, not retired.** Requires consumer migration and parity gates. |
| `ScanNetworkApi` → `ProtocolView` | `API-R12-1137` | 1 | **Candidate adapter row, not retired.** `API-R12-1136` and `API-R12-1138` are already proposed-supported and are not counted in this frontier. |
| `BeanIndexMain` → provider construction/wiring after genesis and hard-fork seams | `API-R12-0434`, `API-R12-0435`, `API-R12-0436`, `API-R12-0437`, `API-R12-0438`, `API-R12-0439`, `API-R12-0440`, `API-R12-0441`, `API-R12-0442`, `API-R12-0443`, `API-R12-0444`, `API-R12-0445`, `API-R12-0446`, `API-R12-0447`, `API-R12-0448`, `API-R12-0449`, `API-R12-0450`, `API-R12-0451`, `API-R12-0452` | 19 | **Partial/deferred.** Main wiring also depends on genesis, hard-fork, and snapshot seams outside this single facade. |
| `ScanGovApi` → later owner-neutral governance-detail API or Kalxas-owned model | `API-R12-1109`, `API-R12-1110`, `API-R12-1111`, `API-R12-1112`, `API-R12-1113`, `API-R12-1114`, `API-R12-1115`, `API-R12-1116`, `API-R12-1117`, `API-R12-1118`, `API-R12-1119`, `API-R12-1120`, `API-R12-1121`, `API-R12-1122`, `API-R12-1123`, `API-R12-1124`, `API-R12-1125`, `API-R12-1126`, `API-R12-1127`, `API-R12-1128`, `API-R12-1129`, `API-R12-1130`, `API-R12-1131`, `API-R12-1132`, `API-R12-1133` | 25 | **Deferred.** Accounting boundary results do not replace the full governance query model. |
| **Total** |  | **135** | **Zero retired.** |

## Explicitly out of scope

The 13 `SnapshotBootstrap` rows `API-R12-0746` through `API-R12-0758` are outside this provider
package. They remain a separate snapshot/transaction-projection remediation and are neither counted
in the 135-row frontier nor retired here.
