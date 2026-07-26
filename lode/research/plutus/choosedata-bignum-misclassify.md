---
type: Research
title: "RCA — V3 SPEND unConstrData (tag 2) is a chooseData bignum misclassification"
---

# RCA — V3 SPEND `unConstrData (tag 2)` is a `chooseData` bignum misclassification (NOT a ScriptContext bug)

**Status:** root-caused, not fixed (reported for the senior engineer to direct the fix).
**Branch:** `work/v3ctx-rca` (off `work/classA-rca`). **Class:** the new from-genesis
preprod phase-2 soak's dominant safe-direction class — *V3 SPEND failing
`Builtin UN_CONSTR_DATA: unConstrData: not a constructor (tag 2)`* (498 occurrences).

## TL;DR

The ScriptContext bean builds is **correct** — byte-equivalent to cardano-ledger's
own, and the canonical `uplc` evaluator validates the failing tx against it. The bug
is in bean's **CEK evaluator**: the `CHOOSE_DATA` builtin's *inline* Data classifier
treats **any CBOR major-type-6 value as a `Constr`**, so a **bignum integer**
(`Data` `I` encoded as CBOR tag 2 / tag 3, major type 6) is misclassified as a Constr.
The script then dispatches into the Constr branch and applies `unConstrData` to what
is really a (large) integer → `unConstrData: not a constructor (tag 2)`.

- **Wrong code (NOT the ScriptContext builder):**
  `plutus-uplc/.../uplc/CekMachine.java`, the `case CHOOSE_DATA` special-builtin path
  (lines ~740–749):

  ```java
  int mt = (dv.cbor().length > 0) ? (dv.cbor()[0] & 0xFF) >> 5 : -1;
  if ((dv.cbor().length > 0
      && ((dv.cbor()[0] & 0xFF) == 0xD8 || (dv.cbor()[0] & 0xFF) == 0xD9 || mt == 6)))
    return args.get(1); // Constr   <-- bignum 0xC2/0xC3 (major type 6) wrongly lands here
  if (mt == 5) return args.get(2); // Map
  if (mt == 4) return args.get(3); // List
  if (mt == 0 || mt == 1) return args.get(4); // Integer
  if (mt == 2) return args.get(5); // ByteString
  return args.get(1); // default
  ```

  `0xC2 = positive-bignum tag` and `0xC3 = negative-bignum tag` are both **major type 6**
  (`0xC2 >> 5 == 6`), so `mt == 6` matches and the **Constr** branch (`args.get(1)`) is
  returned — but a bignum is a Plutus `Data` **Integer**, which must select `args.get(4)`.

- **The correct classifier already exists** in the same module —
  `Builtins.classifyData` (`Builtins.java` ~line 1792) explicitly maps CBOR tag 2/3 →
  integer (`yield 4`) and tags 121–127 / 1280–1400 / 102 → Constr. `equalsData`,
  `serialiseData`, and the (dead, shadowed) `Builtins.chooseData` all route through it.
  Only the `CHOOSE_DATA` special-builtin path in `CekMachine` re-implements the
  classification **inline and incorrectly** — a duplicated-logic-drifted bug. The
  obvious fix direction is to delegate that path to `Builtins.classifyData` (do **not**
  apply here per task scope).

## Primary target

`e391b06711847cf4e9b138381a395b851279ab7218eb6e1f1381a4fd3b4be4da`, redeemer 0
(V3 SPEND), preprod ImmutableDB chunk 4381. Input #0 is script-locked with an inline
datum (a Mithril/header-oracle `OracleState`: `validate_header` / `block_info` /
MerkleTree / `neighbor.nibble`); input #1 is key-locked. Producers
`a9b0dd6c…deb0f2`, `06016ee8…658093`.

The inline-datum `block_info` carries two ~216-bit integers (VRF/leader values), e.g.
`077824000000000000000000000000000000000000000000000000` = `I 3072691516285663…695168`,
which the on-chain CBOR encodes as a **bignum** (`c2 581b …`). The script logs a
diagnostic of the recomputed state (`trace`), folding over `block_info` field-by-field
with `chooseData`; on the bignum field bean takes the wrong branch.

## Evidence chain (all reproducible, files under `/tmp/v3rca`)

1. **bean's V3 ScriptContext** (production builder, `ScriptContextBuilder`):
   `gradle :node-ops-tools:v2CtxRca -Pv2Heap=4g -Pv2Args="lean <immutableDir> <txid> /tmp/v3rca"`
   → `scriptContext=` line in `v2ctx-rca-<txid>.txt` → `bean-ctx.hex` (2558 bytes).
2. **bean reproduces the failure** single-tx / sequential / immutable-resolved:
   `evalV3 script.flat bean-ctx.hex` → `EVAL ERROR — Builtin UN_CONSTR_DATA failed:
   unConstrData: not a constructor (tag 2)` (budget cpu=453853047, mem=1518448).
3. **node's V3 ScriptContext** (cardano-ledger `toPlutusArgs SPlutusV3` →
   `PV3.ScriptContext` → `toData`): `ctxdump <tx.hex> <producers.txt> bean-ctx.hex`.
   - TxInfo field-by-field diff: **MATCH (whole TxInfo)** (all 16 fields ok).
   - full node ScriptContext → `node-ctx.hex` (2588 bytes).
4. **structural diff** (bignum + definite/indefinite normalized, `structdiff.py`):
   **STRUCTURALLY IDENTICAL** — bean's and the node's V3 ScriptContext are the same
   Plutus `Data` (same Constr tags/arities, same integers incl. the bignums, same bytes).
   The only byte-level difference is array-length encoding (`9f…ff` indefinite vs `83`
   definite), which is Data-equal.
5. **bean's CEK fails on the *node's* context too** — same error, same budget. So the
   context is not the cause.
6. **canonical `uplc` validates** the same script + node context:
   `ctxdump eval script.flat node-ctx.hex` → `SUCCESS — ExBudget cpu=1240288254
   mem=3790822` (≈ the redeemer's declared exUnits steps=1243843950, mem=3796940),
   logging `new_state`/`continuing_output_datum` with the bignums rendered as integers.
7. **bean CEK trace** (`-PcekTrace=true`, `cardano.bean.cek.trace`), last builtin before
   the error:
   ```
   [cek] CHOOSE_DATA(Data[5] 1a6852b9eb, …) = Delayed   →  UN_I_DATA = Int 1750252011   (normal uint: integer branch OK)
   [cek] CHOOSE_DATA(Data[5] 1a6852d76a, …) = Delayed   →  UN_I_DATA = Int 1750259562   (OK)
   [cek] CHOOSE_DATA(Data[30] c2581b077824…, …) = Delayed   ← bignum: Constr branch taken (WRONG) → next op unConstrData → ERROR
   ```
   Native-width integers (major type 0) select the integer branch correctly; only the
   bignum (major type 6) is misrouted.

## Does the same root cause explain the other new classes?

The bug is in a **purpose-independent CEK builtin** (`CHOOSE_DATA`), not in any
ScriptContext purpose/shape. So it fires for **any** script — V3 SPEND / MINT / REWARD
or V2 MINT — that case-dispatches (`chooseData`, or an implicit `unConstrData`/`unIData`
selector) over a `Data` value that is a **bignum** integer (any integer field outside
`[-2^64, 2^64-1]` — VRF outputs, leader values, hashes-as-integers, large token
quantities). That is the expected profile of:

- **V3 MINT `error term` (50)** and **V3 REWARD `unConstrData` (9)** — same class,
  different purpose; the error surface differs only because the script's branch on the
  misclassified bignum differs (a Constr-expecting branch → `unConstrData`; a branch
  that then forces/evaluates an ill-typed term → generic `error term`).
- **residual V2 MINT `unConstrData` (7)** — *likely* the same `CHOOSE_DATA` bug
  (it is era/version-agnostic). It is **distinct** from the V2 dcert fix on
  `work/classA-rca`. NOT yet confirmed on a captured V2 MINT tx — recommend grabbing one
  from the soak log and repeating steps 1–7; if its trace ends on `CHOOSE_DATA(<bignum>)`
  it is the same root cause.
- **V2 SPEND `VERIFY_ECDSA_SECP256K1_SIGNATURE failed` (61)** is a **different kind** —
  a crypto-builtin verify failure, not Data deconstruction. Hypothesis: a context field
  fed to the verify builtin (message / pubkey / signature) is wrong, OR a low-S /
  pre-hash / 32-byte-message-length convention mismatch. Needs its own RCA on a captured
  V2 SPEND ECDSA tx (not done here).

## Why conformance (999/999) + the on-chain differential missed it

`chooseData` is exercised heavily in the corpora, but apparently never on a **bignum**
`Data` value — the textual conformance constants and the ~90-script on-chain corpus use
Constr / list / native-width-int data. The from-genesis soak is the first path to feed a
real validator a bignum-bearing datum through `chooseData`. A regression should add a
`chooseData`-on-bignum case (both tag-2 positive and tag-3 negative) asserting the
integer branch.

## Repro artifacts

`/tmp/v3rca/`: `bean-ctx.hex`, `node-ctx.hex`, `script.flat` (peeled witness flat),
`target-tx.hex`, `producers.txt`, `diff.out`, `nodeargs.out`, `cektrace.txt`,
`dumpdata.py` (Plutus-Data pretty printer), `structdiff.py` (normalized structural diff).
ctxdump `v3info`/`v3infou` mode added (commit on the ctxdump repo) as the node's V3
TxInfo field-diff oracle, complementing `nodeargs` (full V3 ScriptContext per input).
