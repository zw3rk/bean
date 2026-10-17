# uplc-turbo (NDC-12): measure only

Bean's `uplc-turbo` reports: the 10,000 benchmark ids of the reference report, each decoded and
evaluated 50 times with the best 30 averaged (`scenarios/uplc-turbo/README.md`). Nothing in
`plutus-uplc/src/main` is changed or optimised; owner question Q6 covers anything beyond measuring.

**Two named bases, no unqualified report.** The report format has no field saying how a figure was
taken, so each basis is its own file and there is no `uplc-turbo.json`:

| file | what it measures | meaning |
|---|---|---|
| `uplc-turbo.as-shipped.json` | the public entries (`UplcFlatDecoder.decode`, `CekMachine.evaluateWithinBudget`), each running on a `DeepStack` thread that is started per decode and per evaluation | the public entries a validator calls (`Phase2Validator.java:197/229`), WITHOUT the rest of a validator's per-script work (see "What the as-shipped row does and does not include") |
| `uplc-turbo.current-thread.json` | the same decoder and evaluator on one thread the test controls, without that wrapper | a combination production never runs; a lower bound |

**Nothing is published before the owner picks the basis (Q6).** `turbo.sh` copies the two named
reports to OUT_DIR (`build/reports/ndc` holds nothing else) and the run's
`uplc-turbo.diagnostics.json` to `OUT_DIR/../ndc-details/` (`build/reports/ndc-details/`): the
diagnostics are not a pragma report. It fails when the three files carry different `generated_at`
(the stamp the diagnostics share with the reports), and removes a stale unqualified
`uplc-turbo.json` and a stale diagnostics file from OUT_DIR.

```
conformance/ndc/turbo.sh --extract-only        # subset -> .cache/ndc/turbo/subset (idempotent; ~90 s first time)
make ndc-turbo                                 # offline, opt-in, NDC_TURBO_TIMEOUT s (default 14400)
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.as-shipped.json      # score a basis the way the site does
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.current-thread.json
```

On a build host (the laptop is overloaded):

```
remote-gradle.sh aarch64-darwin-1 <worktree> 5400 --cache ndc/pragma --cache ndc/turbo/subset -- :plutus-uplc:ndcTurboReport
# remote-gradle.sh copies back only */build/reports/ndc, not the diagnostics directory:
rsync -a aarch64-darwin-1.lan:bean-ndc/<worktree>/plutus-uplc/build/reports/ndc-details/ plutus-uplc/build/reports/ndc-details/
NDC_SKIP_GRADLE=1 conformance/ndc/turbo.sh build/reports/ndc
```

Development: `-Dndc.turbo.limit=N` measures the first N ids and writes
`uplc-turbo.smoke.{as-shipped,current-thread}.json` to `build/reports/ndc` and
`uplc-turbo.smoke.diagnostics.json` to `build/reports/ndc-details`, never the real file names. Both
bases always cover every script of the run.

Probe (not a report): `:plutus-uplc:ndcTurboprobeReport -Dndc.turbo.probeIds=<id prefixes>
[-Dndc.turbo.probeEvals=40000]` writes `build/reports/ndc-details/uplc-turbo.probe.json` (allocation
sites of the named scripts, and the per-call cost-model rebuild; see "Probe" below).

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

### What the as-shipped row does and does not include

The as-shipped row is the lower bound of what a validator spends per script on the real path, not
the whole of it. Precisely:

| | in the as-shipped timing? | where |
|---|---|---|
| `UplcFlatDecoder.decode(bytes, language, pv, rules)` with its `DeepStack` thread (new 128 MiB-stack thread per call, started and joined) | yes (`flat_us`) | `UplcFlatDecoder.java:99-113`, `DeepStack.java:36-55`; validator call `Phase2Validator.java:197` |
| `CekMachine.evaluateWithinBudget(term, cost)` (2 args) with its `DeepStack` thread; startup charge and CEK evaluation | yes (`cpu_us`) | `CekMachine.java:335`, `runWithinBudget` `:353-375` (`DeepStack.run` at `:368`) |
| building the `CostModel` per script: `costModelFor` calls `CostModel.fromFlatList(order, deployed.get(), template)` and `new CostModel(parts, limit, template)` for every redeemer | **no**: the harness folds each cost model once per (language, pv) (`NdcTurboMeasure.partsFor`) and builds the `CostModel` object before the clock starts | `Phase2Validator.java:722-756` (`:748-749`, `:755`), called at `:227`; `fromFlatList` re-reads and re-parses both JSON templates every call, `CostModelFromFlat.java:464-472`, `reconstructNested` `:506-518` |
| the 3-argument `evaluateWithinBudget(applied, cost, MachineParameters)` | **no**: the harness calls the 2-argument form (the results differ only for `case` on a `Data` constant, which V1/V2 scripts cannot hold) | validator call `Phase2Validator.java:229-232`, `CekMachine.java:353-356` |
| CBOR unwrap of the script (`scriptFlat`), `ScriptContextBuilder.apply` (building the context and applying the arguments), `requireValidResult` | **no**: the corpus holds bare scripts, evaluated unapplied | `Phase2Validator.java:198-217, 233` |
| the redeemer's declared ceiling | no: the harness uses the scenario's 10B cpu / 10M mem | `Phase2Validator.java:225-227` |

So as-shipped is **still an under-estimate of a validator's per-script cost**. Two things are
measured about the missing cost-model rebuild (probe, V1 at pv 8, 4 scripts; "Probe" below): one
rebuild takes 192-227 us (best 30 of 50) and allocates about 510 KB, against the 421 us median
evaluation in the same report. As arithmetic on the report rows with the site's rule, not as a
measurement of the full path, adding 190 us (227 us) to every row's `cpu_us` would give 3,844
(3,754) passes on the as-shipped basis and 4,581 (4,356) on the current-thread basis, from 5,137
and 9,933.

Two more caveats that apply to both bases: the harness JVM is Gradle's test JVM, which runs with
`-ea` (assertions on; production does not) and `-Xmx6g`, and the effect of `-ea` is not quantified;
and each script is timed as best 30 of 50 in a hot loop after JIT warm-up, where a validator meets a
script once.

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

## Measured (2026-10-17, aarch64-darwin-1: Apple M1, 8 cores, 16 GB, macOS 26.5, OpenJDK 25.0.3+9, -Xmx6g, -ea)

Run on the integrated head 31c9ef164 plus this stream's changes (diagnostics path only; the
measurement code is unchanged). One full run of `:plutus-uplc:ndcTurboReport`, both bases, all 10,000
ids, `generated_at` 2026-10-17T10:43:32Z (the stamp the two reports and the diagnostics share). The
host was otherwise idle (one unrelated idle JVM of another user, about 2% of one core). Site scoring
(`turbo_score.py`), all ids V1 at protocol 8 (epochs 290-317). The as-shipped figure comes first.

| node / basis | pass |
|---|---|
| cardano-node (reference) | 5,360 |
| amaru (reference) | 8,339 |
| **cardano-bean, AS-SHIPPED (public entries, `DeepStack` thread per decode and per evaluation; excludes the per-script cost-model rebuild, see above)** | **5,137** (4,859 cpu fails, 4 cpu+mem fails) |
| cardano-bean, CURRENT-THREAD (no `DeepStack`; production never runs this) | 9,933 (63 cpu fails, 4 mem fails) |

- Budgets agree on all 10,000 ids with both references (0 disagreements), on both bases; the
  as-shipped budget is the public evaluation's own and equals the current-thread one on every id.
- 0 error rows on both bases.
- Wall time: `total_seconds` 725.1 (warm-up 600 scripts; current-thread pass 330.9; the as-shipped
  pass over all 10,000 the rest); `BUILD SUCCESSFUL in 12m 10s`.
- The same four ids fail on memory as in every earlier run (7E6CFCB363A1, 8EE9E38AB9A4,
  8FD441FEB090, A3FC711C2231), with identical `mem_bytes` ratios 1.503 / 1.534 / 1.507 / 1.524.

**Run-to-run variance.** The full runs of this harness recorded so far, all on this host: as-shipped
5,149, 5,144 and 5,137 (three runs, a spread of 12); current-thread 9,935, 9,929, 9,932 and 9,933
(four runs, a spread of 6). The spread is
scripts sitting at the threshold: in this run 473 (as-shipped) and 700 (current-thread) rows have
`(cpu+flat)/budget` within 5% of the 1.5 limit. Against the previous run (5,144 / 9,932) 13
as-shipped and 7 current-thread cpu verdicts flipped. Memory verdicts do not flip between runs (the
four ids above), but see the JIT note under the memory table.

Neither file is published until the owner picks the basis (Q6). Quoting 9,933 alone would overstate
bean by about 4,800 passes; quoting 5,137 alone leaves out that the whole gap is thread start-up,
and still leaves out the cost-model rebuild (above).

## Class (a) groups, with bean path:line

Both groups are bean-side timing or allocation, not vector problems. They stay failures; nothing is
matched or tuned (owner question Q6 covers anything beyond measuring).

**1. cpu-time fails, decode-dominated (current-thread: 63).**
`UplcFlatDecoder.decodeProgram` (`UplcFlatDecoder.java:143`; term recursion `decodeTerm`
`:407`, `decodeTermBody` `:416`). Measured on the 63: every one passes on evaluation time alone
(`cpu_us` <= 1.5 x budget) and fails only after the site adds `flat_us` (the site's cpu check is
`cpu_us + flat_us`); `flat_us` is a median 0.516 of the script's budget in microseconds (0.159 over
all 10,000), at 14.8 ns per flat byte (13.0 over all); sizes 7,071-7,596 flat bytes, budgets
195-236 M cpu units (the largest-size and smallest-budget corner). By the site rule their
`(cpu_us + flat_us) / budget_us` runs from 1.501 to a maximum of 1.605. (The highest cpu ratio in
the whole current-thread report, 1.77 on 7E6CFCB363A1, is not one of the 63: that row passes cpu only
because the site accepts an elapsed time within 100 us of the budget, and it is one of the 4 memory
fails.) No profile below
function level was taken, so no line inside the decoder is named. As arithmetic on the rows, not a
measurement: with `flat_us` 20% lower on every row the site rule gives 9,996 (all 63 cpu fails
pass; only the 4 memory fails remain).
As-shipped (4,863 cpu fails): add the `DeepStack` thread started per decode
(`UplcFlatDecoder.java:112`, `DeepStack.java:36-55`) and per evaluation (`CekMachine.java:368`):
median `flat_us` 136.1 against 76.6 and `cpu_us` 479.4 against 421.5 (per-row median differences +59.7 us and +57.5 us), all
2,981 scripts of the smallest-budget quartile fail.

**2. memory fails (4, both bases).** `mem_bytes` is the bytes allocated by the evaluating thread (JVM
objects, not the budget's abstract memory units). The probe (below) sampled where those four scripts
allocate (JFR TLAB-refill events, 40,000 evaluations each, two recordings each; the shares agree
across all eight recordings, spread in brackets). Share of allocated bytes:

| allocation site | what | share |
|---|---|---|
| `ExBudget.add:34` | one new immutable `ExBudget` per charge | 22.9% (22.0-24.0) |
| `UplcAst.java:164` (`DataValue` constructor `cbor.clone()`) and `BuiltinCbor.decodeCborArrayElements:682` (`Arrays.copyOfRange` per list element, then the constructor clones it again) | two copies of every `Data` list element's CBOR | 9.4% (8.3-10.7) + 7.4% (6.3-8.6) |
| `CekMachine.step:463` (`Returning` + `Delayed` closure of a lambda), `:466` (`ApplyFun` frame), `:467` and `handleReturn:537` (`Computing`), `handleReturn:536` (`ApplyArg` frame) | the state and frame objects of each machine step | 4.6-4.9% each (by class: `Computing` 16.1%, `Returning` 7.7%, `ApplyArg` 4.8%, `ApplyFun` 4.7%) |
| `CekValue.BuiltinApp.withArg:75` (`new ArrayList<>(args)` per argument), `CekEnvironment.extend:107`, `CekMachine.applyFunToArg:720` (`Computing`) | partial builtin applications, environments, lambda bodies | 2.8-3.3% each |

By class, `byte[]` is 18.9% (17.1-21.3) and `ExBudget` 22.9%. The four scripts exceed 1.5 x
`budget_mem` by 0.2-2.3% (about 1-7 KB of about 450-476 KB), so any one of these sites moving by that
amount would change the verdict; the probe does not say which change is right.

JIT note: the same script allocates different amounts depending on JIT state. 7E6CFCB363A1 allocated
449,864 bytes in the report run and 471,551-475,626 bytes in four probe runs (+4.8% to +5.7%), most
likely escape analysis removing allocations in the fully warmed run; the other three ids agreed
within 0.1%. Allocated bytes are therefore not a stable quantity to 2%, and the four verdicts
(ratios 1.50-1.53) are inside that uncertainty.

### Comparison with amaru's memory column: what is and is not verified

- **Verified** (`../amaru` at 03acfc018): `crates/amaru-uplc/benches/turbo/main.rs:37-39` installs
  divan's `AllocProfiler` as the global allocator, but only when the cargo feature `alloc_profiler`
  is enabled (`Cargo.toml:60`). The bench decodes and evaluates into a bump arena that is reset per
  sample (`main.rs:193-209`).
- **Not verified**: that amaru's reference report was produced with that feature on; which divan
  statistic became `mem_bytes` (the scenario README says "Mean max memory allocation for the program
  evaluation", wording that fits a peak statistic rather than a total, `scenarios/uplc-turbo/README.md:19`);
  and therefore whether amaru's column and bean's (total bytes allocated by the evaluating thread)
  are the same quantity. The two ratios below are shown as data, not as a like-for-like comparison.
  An earlier version of this file said they were the same kind of quantity; that is not established.

| id (prefix) | bean mem_bytes / budget_mem | amaru |
|---|---|---|
| 7E6CFCB363A1 | 1.503 | 1.417 |
| 8EE9E38AB9A4 | 1.534 | 1.413 |
| 8FD441FEB090 | 1.507 | 1.417 |
| A3FC711C2231 | 1.524 | 1.417 |

Amaru fails 1,661 ids, all on memory (0 on cpu), with a maximum ratio of 1.522. Only cardano-node's
memory column is clearly a different metric (median ratio 0.16). Whether the 4 are class (a) (bean
allocates more than the reference quantity) or a metric mismatch (if the reference is a peak, bean's
total-allocated figure over-reads it) depends on that open point; the label stays (a) until the owner
decides.

Comparability of the other columns: amaru's reference ran every script at protocol version 10 with
divan `sample_size = 3`, not the scenario's 50 runs and best 30 at the corpus protocol version, so its
`cpu_us` and `flat_us` are only roughly comparable with bean's.

## Probe (not a report)

`NdcTurboProbeTest` (tag `ndc-turboprobe`, task `ndcTurboprobeReport`, never part of
`ndcTurboReport`) writes `build/reports/ndc-details/uplc-turbo.probe.json` for scripts named by id
prefix. It reads the evaluator and changes nothing. Two measurements:

- **Allocation sites**: the script is evaluated 40,000 times on one thread after 10,000 unrecorded
  warm-up evaluations, under JFR `jdk.ObjectAllocationInNewTLAB` / `OutsideTLAB` with stack traces; a
  new-TLAB event counts as its `tlabSize` (the chance that a site triggers a refill is proportional
  to the bytes it allocates), grouped by allocated class and by the first `com.zw3rk.bean` frame
  (`Class.method:line`). A random 0-32 KiB `dither` allocation per evaluation (its events skipped)
  breaks the aliasing of identical evaluations: without it the shares were quantised to multiples of
  1/25, and JFR's `ObjectAllocationSample` weights were unusable (their total grew with every
  recording). Two recordings per script; the file also holds the exact thread-allocated bytes per
  evaluation for comparison (466-492 KB including the dither's mean 16 KB, against sampled
  450-475 KB without it).
- **Cost-model rebuild**: `CostModelTemplate.forLanguageAndProtocol` + `CostModel.fromFlatList` +
  `new CostModel(...)`, the steps of `Phase2Validator.costModelFor` (`:741-755`) with the default
  parameters of the template, best 30 of 50 after 300 warm-up rebuilds: 227.3, 194.6, 198.7 and
  191.8 us, and 518.7, 510.5, 509.8 and 509.7 KB allocated per rebuild, for the four scripts. (The
  first script ran first in the JVM; a separate earlier probe run gave 226-227, 190-208, 189-204,
  189-193 us.)

## Reproduce

`lib.sh` refuses an `NDC_SKIP_GRADLE=1` collection whose report is older than ANY file under
`conformance/ndc` (and the module sources and build files). The committed tree satisfies that only if
the Gradle run happens after the last checkout or edit of those files, so the order below matters:
check out (or finish editing) first, then run Gradle, then collect. A checkout, `git pull`, or edit of
this directory after the run makes `turbo.sh` stop with "report predates the source"; rerun the task.
The build host must have the same commit as the collecting worktree (the sidecar records the local
HEAD at collection as `inferred-at-collection`).

```
# 1. the tree is final (committed, clean); then run on the build host
remote-gradle.sh aarch64-darwin-1 <worktree> 5400 --cache ndc/pragma --cache ndc/turbo/subset -- :plutus-uplc:ndcTurboReport
# 2. the wrapper copies back plutus-uplc/build/reports/ndc and the JUnit results; the diagnostics
#    (build/reports/ndc-details) it does not, so rsync them
rsync -a aarch64-darwin-1.lan:bean-ndc/<worktree>/plutus-uplc/build/reports/ndc-details/ plutus-uplc/build/reports/ndc-details/
# 3. collect: writes build/reports/ndc/uplc-turbo.{as-shipped,current-thread}.json and build/reports/ndc-details/ (diagnostics
#    and one provenance sidecar per basis)
NDC_SKIP_GRADLE=1 conformance/ndc/turbo.sh build/reports/ndc
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.as-shipped.json
conformance/ndc/turbo_score.py build/reports/ndc/uplc-turbo.current-thread.json
# 4. optional: the allocation / rebuild probe (writes ndc-details/uplc-turbo.probe.json; a later
#    turbo.sh run keeps it)
remote-gradle.sh aarch64-darwin-1 <worktree> 1500 --cache ndc/pragma --cache ndc/turbo/subset -- \
  :plutus-uplc:ndcTurboprobeReport -Dndc.turbo.probeEvals=40000 \
  -Dndc.turbo.probeIds=7E6CFCB363A1,8EE9E38AB9A4,8FD441FEB090,A3FC711C2231
```
