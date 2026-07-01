---
type: Report
title: "bean-index Leios object-store profile - 2026-07-01"
---

# bean-index Leios object-store profile - 2026-07-01

Command:

```bash
RUN_ID=20260701Tleios-index-profile-local \
  nix develop --accept-flake-config -c scripts/bean-index-leios-profile.sh
```

Workload:

- EBs: 500
- votes per EB: 8
- tx refs per EB: 2
- duplicate factor: 3
- query samples: 500

Result counters:

- actual EB count: 500
- actual vote count: 4,000
- actual tx-ref count: 1,000
- actual decode-rate count: 500
- errors: 0

Operation summary:

| operation | samples | p50 ns | p95 ns | max ns |
|---|---:|---:|---:|---:|
| putDecodeRate | 1,500 | 14,584 | 30,875 | 1,094,000 |
| putEb | 1,500 | 10,167 | 42,791 | 1,563,167 |
| putEbTxs | 1,500 | 10,084 | 37,083 | 1,021,792 |
| putVotes | 1,500 | 35,125 | 137,167 | 3,380,833 |
| query.ebByHash | 500 | 6,917 | 26,250 | 2,201,166 |
| query.ebTxRefs | 500 | 7,750 | 25,208 | 2,447,500 |
| query.ebsInRange | 500 | 14,666 | 40,500 | 1,361,625 |
| query.voterParticipation | 500 | 286,875 | 778,292 | 14,339,791 |
| query.votesByEb | 500 | 23,750 | 79,125 | 1,708,083 |
| reopen | 1 | 41,579,291 | 41,579,291 | 41,579,291 |

Raw generated samples were intentionally not committed; rerun the command above to regenerate
`operation-samples.tsv` locally when needed.

Related remote canonical-disabled latency gate:
[2026-07-01-bean-index-leios-remote-query-profile.md](2026-07-01-bean-index-leios-remote-query-profile.md).
