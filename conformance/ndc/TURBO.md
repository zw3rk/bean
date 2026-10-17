# uplc-turbo (NDC-12): measure only

Bean's `uplc-turbo` reports: the 10,000 benchmark ids of the reference report, each decoded and
evaluated 50 times with the best 30 averaged (`scenarios/uplc-turbo/README.md`). Nothing in
`plutus-uplc/src/main` is changed or optimised; owner question Q6 covers anything beyond measuring.

**Two named bases, no unqualified report.** The report format has no field saying how a figure was
taken, so each basis is its own file and there is no `uplc-turbo.json`:

| file | what it measures | meaning |
|---|---|---|
| `uplc-turbo.as-shipped.json` | the public entries (`UplcFlatDecoder.decode`, `CekMachine.evaluateWithinBudget`), each running on a `DeepStack` thread that is started per decode and per evaluation | what a validator pays for every script (`Phase2Validator.java:197/229`) |
| `uplc-turbo.current-thread.json` | the same decoder and evaluator on one thread the test controls, without that wrapper | a combination production never runs; a lower bound |

**Nothing is published before the owner picks the basis (Q6).** `turbo.sh` writes only the two named
files and `uplc-turbo.diagnostics.json` (which carries their shared `generated_at`), and removes a
stale unqualified `uplc-turbo.json`.

```
conformance/ndc/turbo.sh --extract-only        # subset -> .cache/ndc/turbo/subset (idempotent; ~90 s first time)
make ndc-turbo                                 # offline, opt-in, NDC_TURBO_TIMEOUT s (default 14400)
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.as-shipped.json      # score a basis the way the site does
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.current-thread.json
```

On a build host (the laptop is overloaded):

```
remote-gradle.sh aarch64-darwin-1 <worktree> 3600 --cache ndc/pragma --cache ndc/turbo/subset -- :plutus-uplc:ndcTurboReport
NDC_SKIP_GRADLE=1 conformance/ndc/turbo.sh build/reports/ndc
```

Development: `-Dndc.turbo.limit=N` measures the first N ids and writes `uplc-turbo.smoke.*.json`,
never the real file names. Both bases always cover every script of the run.

## Subset

`turbo_subset.py` reads the ids of `scenarios/uplc-turbo/preview/cardano-node.json.zst` and extracts only
those from the 242 MB tarball into `.cache/ndc/turbo/subset/<epoch>/<id>`, with `ids.tsv`
(`id<TAB>epoch`, reference order) and a `.key` (sha256 of tarball sha + id list). The corpus has no
licence: the subset is cache-only and never committed. A report with more than the 10,000 ids would
inflate every node's denominator; `turbo.sh` fails unless the report holds exactly the subset's ids.

## What each timed region contains

**Current-thread basis.** ONE dedicated 512 MiB-stack thread that the test controls calls the code the
public entries call, minus their `DeepStack` wrapper (a new 128 MiB-stack thread per decode and per
evaluation, `DeepStack.java:36-55`, which adds thread start-up to every timing and hides allocation
from a caller-thread counter). From test code in the production package:

| field | measured |
|---|---|
| `flat_us` | `UplcFlatDecoder.decodeProgram(flat, language, pv, LEGACY_1_68)` (private; reached by a `MethodHandle`): the body of `UplcFlatDecoder.decode`. CBOR unwrap and file read are outside. |
| `cpu_us` | `CostModel.chargeStartup()` + `CekMachine.evaluate(term, EMPTY, cost)` (package-private): the body of the restricting-mode `evaluateWithinBudget`, ceiling 10B cpu / 10M mem. The `CostModel` object is built before the clock starts; cost-model parts (`CostModelFromFlat` JSON folding, rebuilt per call in production, `CostModelFromFlat.java:506-518`) once per (language, pv). `MachineParameters` are not passed (they only change `case` on `Data`, absent from V1/V2). |
| `mem_bytes` | bytes ALLOCATED by the measuring thread over the `cpu_us` region (`com.sun.management.ThreadMXBean.getThreadAllocatedBytes`), mean over the same 30 kept iterations. Total allocation of JVM objects, not peak live memory and not the budget's abstract mem units. |
| `budget_cpu`, `budget_mem` | `CostModel.total()` after the first evaluation; every later one must be equal. |
| `size_bytes` | length of the flat program after the CBOR byte-string unwrap. |

**As-shipped basis.** `flat_us` and `cpu_us` are the same two regions timed around the PUBLIC calls
`UplcFlatDecoder.decode(...)` and `CekMachine.evaluateWithinBudget(term, cost)` (best 30 of 50 each),
so each includes the `DeepStack` thread start and join. `budget_*` come from the public evaluation's
own result and must equal the current-thread budget, otherwise the row is an error row. `mem_bytes`
cannot be read there: the work allocates on a thread the caller never sees (the caller thread sees
about 256 bytes), so the as-shipped file carries the current-thread `mem_bytes`, taken from the
identical code (the wrapper adds one `Thread` and two small atomics per call). Treat that column as
the current-thread figure in both files.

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

Site scoring (`turbo_score.py`), 10,000 ids (all V1, protocol 8, epochs 290-317), the run that wrote
the two files (diagnostics `generated_at` ties them together). The as-shipped figure comes first: it
is what a validator pays.

| node / basis | pass |
|---|---|
| cardano-node (reference) | 5,360 |
| amaru (reference) | 8,339 |
| **cardano-bean, AS-SHIPPED (public entries, `DeepStack` thread per decode and per evaluation)** | **5,144** (4,856 cpu fails, 4 of them also mem fails) |
| cardano-bean, CURRENT-THREAD (no `DeepStack`; production never runs this) | 9,932 (64 cpu fails, 4 mem fails) |

Earlier runs of the same harness (previous commit): 5,149 as-shipped, 9,935 and 9,929 current-thread;
the spread between runs is threshold-borderline scripts (about 950 sit at a cpu ratio of 1.4-1.5).

Neither file is published until the owner picks the basis (Q6). Quoting 9,932 alone would overstate
bean by about 4,800 passes; quoting 5,144 alone leaves out that the whole gap is thread start-up.

- Budgets agree on all 10,000 ids with both references (0 disagreements), on both bases; the
  as-shipped budget is the public evaluation's own and equals the current-thread one on every id.
- 0 error rows on both bases.
- Current-thread failures: 64 cpu-time and 4 memory. The cpu fails are scripts with small budgets and
  large flat programs: decode is about half of the budget in microseconds for them (flat decoding
  costs about 12.6 ns per flat byte).
- `DeepStack` starts a thread per decode and per evaluation: median flat 134.7 us instead of 77.1 us,
  cpu 478.9 us instead of 421.1 us, and the caller thread sees 256 allocated bytes instead of 1.9 MB.
  That one difference moves the pass count from 9,932 to 5,144.
- Run time: 721 s of test time for both bases (329 s of current-thread measurement plus warm-up and
  the as-shipped pass over all 10,000); `BUILD SUCCESSFUL in 12m 10s`.

## The 4 memory fails are a real allocation gap (class a)

`mem_bytes` is bytes ALLOCATED by the measuring thread. Amaru's reference measures the same kind of
quantity: its harness (`crates/amaru-uplc/benches/turbo/main.rs`, feature `alloc_profiler`) installs
divan's `AllocProfiler` as the global allocator, i.e. allocation bytes. Only cardano-node's memory
column is a different metric (its median ratio to the budget is 0.16). On bean's four failing ids:

| id (prefix) | bean mem_bytes / budget_mem | amaru |
|---|---|---|
| 7E6CFCB363A1 | 1.503 | 1.417 |
| 8EE9E38AB9A4 | 1.534 | 1.413 |
| 8FD441FEB090 | 1.507 | 1.417 |
| A3FC711C2231 | 1.524 | 1.417 |

Amaru fails 1,661 ids, all of them on memory (0 on cpu), with a maximum ratio of 1.522. Bean
allocates about 6% more than amaru on these four scripts, which is what puts them over 1.5. They stay
failures; nothing is matched or tuned. (This corrects an earlier note that called the comparison one
of unlike quantities.)

Comparability: amaru's reference ran every script at protocol version 10 with divan
`sample_size = 3`, not the scenario's 50 runs and best 30 at the corpus protocol version, so its
`cpu_us` and `flat_us` are only roughly comparable with bean's.
