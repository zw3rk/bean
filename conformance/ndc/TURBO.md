# uplc-turbo (NDC-12): measure only

Bean's `uplc-turbo` report: the 10,000 benchmark ids of the reference report, each decoded and
evaluated 50 times with the best 30 averaged (`scenarios/uplc-turbo/README.md`). Nothing in
`plutus-uplc/src/main` is changed or optimised; owner question Q6 covers anything beyond measuring.

```
conformance/ndc/turbo.sh --extract-only        # subset -> .cache/ndc/turbo/subset (idempotent; ~90 s first time)
make ndc-turbo                                 # offline, opt-in, NDC_TURBO_TIMEOUT s (default 14400)
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.json   # score it the way the site does
```

On a build host (the laptop is overloaded):

```
remote-gradle.sh aarch64-darwin-1 <worktree> 3600 --cache ndc/pragma --cache ndc/turbo/subset -- :plutus-uplc:ndcTurboReport
NDC_SKIP_GRADLE=1 conformance/ndc/turbo.sh build/reports/ndc
```

Development: `-Dndc.turbo.limit=N` measures the first N ids and writes `uplc-turbo.smoke.json`, never
`uplc-turbo.json`. `-Dndc.turbo.deepstackSample=10000` additionally re-measures every script through
the public entries and writes `uplc-turbo.public-entries.json` (diagnostic, not a report).

## Subset

`turbo_subset.py` reads the ids of `scenarios/uplc-turbo/preview/cardano-node.json.zst` and extracts only
those from the 242 MB tarball into `.cache/ndc/turbo/subset/<epoch>/<id>`, with `ids.tsv`
(`id<TAB>epoch`, reference order) and a `.key` (sha256 of tarball sha + id list). The corpus has no
licence: the subset is cache-only and never committed. A report with more than the 10,000 ids would
inflate every node's denominator; `turbo.sh` fails unless the report holds exactly the subset's ids.

## What each timed region contains

All runs execute on ONE dedicated 512 MiB-stack thread that the test controls, calling the same code
the public entries call, minus their `DeepStack` wrapper (a new 128 MiB-stack thread per decode and
per evaluation, `DeepStack.java:36-55`, which adds thread start-up to every timing and hides
allocation from a caller-thread counter). From test code in the production package:

| field | measured |
|---|---|
| `flat_us` | `UplcFlatDecoder.decodeProgram(flat, language, pv, LEGACY_1_68)` (private; reached by a `MethodHandle`): the body of `UplcFlatDecoder.decode`. CBOR unwrap and file read are outside. |
| `cpu_us` | `CostModel.chargeStartup()` + `CekMachine.evaluate(term, EMPTY, cost)` (package-private): the body of the restricting-mode `evaluateWithinBudget`, ceiling 10B cpu / 10M mem. The `CostModel` object is built before the clock starts; cost-model parts (`CostModelFromFlat` JSON folding, rebuilt per call in production, `CostModelFromFlat.java:506-518`) once per (language, pv). `MachineParameters` are not passed (they only change `case` on `Data`, absent from V1/V2). |
| `mem_bytes` | bytes ALLOCATED by the measuring thread over the `cpu_us` region (`com.sun.management.ThreadMXBean.getThreadAllocatedBytes`), mean over the same 30 kept iterations. Total allocation of JVM objects, not peak live memory and not the budget's abstract mem units. |
| `budget_cpu`, `budget_mem` | `CostModel.total()` after the first evaluation; every later one must be equal. |
| `size_bytes` | length of the flat program after the CBOR byte-string unwrap. |

Protocol version from the corpus epoch: `>= 644` 11, `>= 537` 10, `>= 507` 9, else 8 (the README table's
last row `< 537` overlaps the pv 9 row; the ordered reading is the consistent one). Cost model: the
plutus release's own default parameters for the template the pv selects (`forLanguageAndProtocol`: V1/V2
A below 9, B at 9-10, D at 11). JIT warm-up: 300 evenly spaced scripts, 2 passes, 3 decode+eval each.
A script that cannot be measured stays in the report with null measurements and an `error`.

## Scoring

`turbo_score.py` loads the pinned `scripts/build.py` and applies the site's own `turbo_budget_analysis`
(budgets must agree with the majority, Haskell wins without one), `turbo_benchmark_failed` (cpu+flat
`<= 1.5x budget_cpu/1e6 us` or within 100 us; `mem_bytes <= 1.5x budget_mem`) and `report_score`. It
then splits bean's failures (cpu time, memory, budget disagreement, error rows), groups budget
disagreements, and prints ratio quantiles and top offenders.

## Measured (2026-10-17, aarch64-darwin-1: Apple M1, 8 cores, 16 GB, OpenJDK 25.0.3+9, -Xmx6g)

Site scoring (`turbo_score.py`), 10,000 ids (all V1, protocol 8, epochs 290-317):

| node | pass |
|---|---|
| cardano-node (reference) | 5,360 |
| amaru (reference) | 8,339 |
| cardano-bean, current-thread regions (the report) | 9,935 (run 2), 9,929 (run 1) |
| cardano-bean, same scripts through the PUBLIC entries (diagnostic) | 5,149 |

- Budgets agree on all 10,000 ids with both references (0 disagreements).
- The 65 failures that appear in both runs are 61 cpu-time and 4 memory; no error rows.
  The cpu fails are scripts with small budgets and large flat programs: decode is about half of
  the budget in microseconds for them (flat decoding costs about 12.6 ns per flat byte).
- Through the public entries, `DeepStack` starts a thread per decode and per evaluation: median
  flat 136 us instead of 74 us, cpu 479 us instead of 422 us, and the caller thread sees 256
  allocated bytes instead of 1.9 MB. That one difference moves the pass count from 9,935 to 5,149.
- Run time: 330 s of measurement plus warm-up for 10,000 scripts; run-to-run, the median per-script
  `cpu_us` differs by 0.8% (p99 2.6%), `mem_bytes` by under 0.002%.
