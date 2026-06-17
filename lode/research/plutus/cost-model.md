---
type: Research
title: "Plutus UPLC cost model (execution budget)"
---

# Plutus UPLC cost model (execution budget)

How cardano-bean computes the **execution budget** (CPU + memory ex-units) of a
UPLC program, byte-exact against the upstream conformance budget goldens
(`*.uplc.budget.expected`, 999/999). Verified against `IntersectMBO/plutus`
commit `252301cbb76fab8b764f26338e9c0682275b05a4` (the corpus pin).

## What the budget is

`budget = startup + Σ machine-step costs + Σ builtin costs`, CPU and memory
accumulated independently in **saturating Int64** (`CostingInteger = SatInt`,
bound ±(2⁶³−1)). This is Plutus's *counting* mode (no ceiling); the conformance
goldens are the total spend. (On-chain *restricting* mode — abort on a
tx-supplied budget — layers on top in the phase-2 validator.)

Implementation: `CostModel` (accumulator + machine costs), `BuiltinCostModel`
(per-builtin functions), `CostingFun` (the shapes), `ExMemory` (argument sizes).
Parameters are the **vendored variant-E JSON**
(`plutus-uplc/src/main/resources/cost-model/`, see its README for why E).

## Machine step costs (`cekMachineCostsE.json`)

`cekStartupCost = 100/100` charged once; every other step (`var`, `const`,
`lam`, `delay`, `force`, `apply`, `builtin`, `constr`, `case`) = **16000 CPU /
100 mem**. Charged once per term node in the *compute* direction (our CEK's
`Computing` state → `CostModel.addTermCost`). `Error` spends **nothing** (the
reference machine throws without charging). Identical across variants B–E.

## Builtin cost functions (`builtinCostModelE.json`)

Each builtin has a `cpu` and a `memory` `CostingFun`, charged when it saturates,
computed from the argument **sizes** (`x = arg0, y = arg1, z = arg2, u = arg3`).
The shapes and exact arithmetic (`CostingFun.fromJson`), from
`PlutusCore.Evaluation.Machine.CostingFun.Core`:

- `constant_cost c` → `c`
- `linear_in_{x,y,z,u}` → `i + s·sᵢ`
- `quadratic_in_{x,y,z}` → `c0 + c1·s + c2·s²`
- `added_sizes` `i + s·(x+y)`; `multiplied_sizes` `i + s·(x·y)`;
  `min_size`/`max_size` `i + s·min|max(x,y)`
- `subtracted_sizes` `i + s·max(minimum, x−y)`
- `linear_in_x_and_y` `i + s1·x + s2·y`; `linear_in_y_and_z` `i + s1·y + s2·z`;
  `linear_in_max_yz` `i + s·max(y,z)`
- `with_interaction_in_x_and_y` `c00 + c10·x + c01·y + c11·x·y`
- `quadratic_in_x_and_y` `max(minimum, c00 + c10·x + c01·y + c20·x² + c11·x·y + c02·y²)`
- `linear_on_diagonal` `(x==y) ? i + s·x : constant`
- `const_above_diagonal` `(x<y) ? constant : sub(x,y)`;
  `const_below_diagonal` `(x>y) ? constant : sub(x,y)`
- `above_and_below_diagonal` → `sub(max(x,y), min(x,y))` — **the stored constant
  is ignored**; no region split (the trap for divide/modInteger in variant E).
- `literal_in_y_or_linear_in_z` `(y==0) ? i + s·z : y` — else-branch returns `y`
  verbatim (`integerToByteString`'s width-as-words).
- `exp_mod_cost` `cost0 = c00 + c11·y·z + c12·y·z²`; `(x ≤ z) ? cost0 : cost0 + cost0/2`
  (the base>modulus +50% penalty is inside the costing function).

## Argument sizes (`ExMemory`, the `ExMemoryUsage` rules)

Default per constant: integer = `0→1` else `floor(log2|i|)/64 + 1` words;
bytestring = `((n−1) quot 8) + 1` (empty→1); **string =
`floor(utf8ByteLength / 4)`** (`TextCostedByByteLength` — the measure
`equalsString`/`appendString`/`encodeUtf8` use, *not* char count); bool/unit = 1;
BLS G1/G2/ML = 18/36/72; list/array = element count; `Data` = 4 per node + each
`I`/`B` leaf's word size.

Per-builtin overrides (the size measure differs from the default):

| builtin | arg | measure |
|---|---|---|
| `integerToByteString` | width (arg1) | `NumBytesCostedAsNumWords` `((|n|−1) div 8)+1`, **floor** (so width 0 → 0) |
| `replicateByte` | count (arg0) | `NumBytesCostedAsNumWords` |
| `dropList` | count (arg0) | `IntegerCostedLiterally` `|n|` (saturating — huge counts overflow CPU) |
| `lookupCoin` | value (arg2) | `ValueMaxDepth` |
| `insertCoin` | value (arg3) | `ValueMaxDepth` |
| `unValueData` | data (arg0) | `DataNodeCount` (1 per node) |
| `unionValue`/`valueContains`/`valueData`/`scaleValue` | value | `ValueTotalSize` (= default) |

`NumBytesCostedAsNumWords` uses **floor** division: `|n|==0 → 0` (BigInteger's
truncating `divide` gives the wrong `1` — the single bug that cost the last 3 of
999 cases). `ValueMaxDepth = bitlen(#policies) + bitlen(max #tokens)`.

## Pitfalls (each cost a conformance failure)

1. Machine steps must match the reference CEK exactly (16000 each) — our value
   conformance already guarantees the same reduction graph, so the step set
   agrees; only `Error` (no charge) and the one-time startup needed care.
2. `above_and_below_diagonal` ≠ `const_above_diagonal` — no constant branch.
3. Strings cost by `utf8Bytes/4`, not character count.
4. `dropList`'s count is the literal value, not its word size (→ saturation).
5. `NumBytesCostedAsNumWords(0) = 0` (floor), feeding `literal_in_y_or_linear_in_z`.

## Differential testing vs PluC (`make pluc-diff`)

Beyond the goldens, the evaluator is differenced against **PluC** (the C
reference CEK machine) as an independent oracle:

- `PluCDifferentialTest` (src/test) runs every corpus program through bean and
  PluC and requires identical results, plus identical budgets on the cases that
  use neither a variant-C≠E builtin nor a builtin PluC's (older) snapshot costs
  differently. PluC's snapshot is older than the current corpus, so on a few
  result cases (string escaping, shift/rotate, case-on-constants) it lags — there
  bean is the golden-validated side, so we defer rather than fail. Its **budget**
  is a clean oracle only outside the divergent set: the five variant-C≠E
  builtins, the string builtins (char-count → utf8/4 logic change), and the
  batch6/PV11 builtins (Array, Value, `expModInteger`, `dropList`, MSM).
- `UplcDifferentialProperties` (src/propertyTest, jqwik) generates random closed
  total integer programs over a **safe subset** (lambda/apply, force/delay,
  add/subtract/multiplyInteger, the integer comparisons, `ifThenElse`) — builtins
  whose cost model is identical in PluC and variant E — and asserts bean and PluC
  agree on **both result and budget to the ex-unit**. This is the fresh-input
  oracle for the next stale-snapshot class of divergence.

Both are gated on the PluC binary (`PLUC_BIN`, else a conventional checkout) and
skip cleanly when absent.
