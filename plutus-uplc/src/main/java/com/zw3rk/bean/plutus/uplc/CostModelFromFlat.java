/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.plutus.uplc;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reconstructs a usable Plutus cost model from an on-chain <em>flat</em> {@code cost_models}
 * vector.
 *
 * <p>On-chain, the Conway {@code cost_models} field is a map {@code {language_id -> [Int64]}} whose
 * value is an <strong>ordered, unnamed</strong> list of cost-model parameter <em>values</em>. The
 * meaning of position {@code i} is fixed by {@link CostModelParamOrder#names(PlutusLanguage)} — the
 * vendored upstream {@code ParamName} order (A2). This class performs the A3 step: it pairs the
 * {@code i}-th name with the {@code i}-th value (the upstream {@code tagWithParamNames} zip), then
 * folds that flat-name → value map back into the <em>nested</em> cost-model shape that {@link
 * CostModel.CekMachineCosts#load} and {@link BuiltinCostModel#load} consume.
 *
 * <p><strong>Why a template is needed.</strong> The flat list carries only the numeric
 * <em>coefficients</em>; it does <em>not</em> carry the cost-function <em>shape</em> (the JSON
 * {@code type} tag — {@code max_size}, {@code above_and_below_diagonal}, …). The shape is fixed per
 * language version and is exactly what the vendored variant-E JSON encodes (variant-E <em>is</em>
 * the PV11 PlutusV3 model — see {@code cost-model-param-order.md}: PlutusV3's 350 names form an
 * exact bijection with the variant-E JSON leaves). So we use the vendored JSON as the structural
 * <em>template</em> and overwrite only its scalar leaves with the on-chain values, mirroring
 * exactly how upstream keeps the {@code BuiltinCostModelBase} shape fixed and threads the ledger
 * params in.
 *
 * <p>This is the inverse of {@code CostModelParamOrderTest}'s leaf decomposition: there, the
 * template is walked to <em>emit</em> flat names; here, the template is walked to <em>consume</em>
 * flat values keyed by those same names. Walking the one shared template in both directions
 * guarantees the name↔leaf correspondence is identical.
 *
 * <p><strong>Truncation / surplus (upstream {@code zip}).</strong> The on-chain vector may be
 * shorter than {@link CostModelParamOrder#count} (a deployed protocol version activating only a
 * prefix) or longer (a forward-compatible surplus). We pair to the shorter of the two: surplus
 * values are ignored, and any flat name with no value defaults to {@code maxBound} ({@link
 * Long#MAX_VALUE}) — matching upstream's {@code tagWithParamNames}, which left-pads missing params
 * with {@code maxBound}.
 */
public final class CostModelFromFlat {

  private CostModelFromFlat() {}

  /** {@code maxBound :: CostingInteger} — the upstream default for a missing flat param. */
  static final long MAX_BOUND = Long.MAX_VALUE;

  /**
   * The structural <em>shape</em> template a flat vector is folded onto — the vendored upstream
   * builtin-semantics-variant JSON ({@code IntersectMBO/plutus} @ {@code 252301c}; see {@code
   * resources/cost-model/README.md}). The flat vector carries only the numeric coefficients; the
   * cost-function <em>shape</em> (the JSON {@code type} tags + leaf structure) is fixed per
   * semantics variant and supplied entirely by these resources.
   *
   * <p><strong>Which variant a Plutus language version uses is protocol-version dependent</strong>
   * (upstream {@code PlutusLedgerApi.V{1,2,3}.EvaluationContext}'s {@code toSemVar}): for V1/V2,
   * {@code pv < changPV(9) → A}; {@code changPV ≤ pv < vanRossemPV(11) → B}; {@code pv ≥
   * vanRossemPV → D}. For V3, {@code pv < vanRossemPV → C}; {@code pv ≥ vanRossemPV → E} (the
   * conformance / default oracle shape). The variants differ only in a handful of cost-function
   * {@code type} tags (e.g. {@code multiplyInteger}, {@code verifyEd25519Signature} between A and
   * B; the legacy integer-division builtins {@code divideInteger}/{@code modInteger}/{@code
   * remainderInteger} between B and D, and between C and E) — the <em>leaf names</em>, hence the
   * on-chain wire order, are identical, so the same flat vector folds onto any of them and only the
   * applied cost <em>function</em> changes.
   *
   * <p>plutus 1.71.0.0 ({@code 261766ad}) adds a post-Dijkstra row ({@code pv ≥ dijkstraPV(12)}):
   * V1/V2 → {@link #VARIANT_F}, V3 (and V4, which the ledger runs as V3) → {@link #VARIANT_G}. They
   * cost as D and E and differ from them only in builtin semantics.
   */
  public enum CostModelTemplate {
    /** Pre-Chang (PV&lt;9): PlutusV1 (Alonzo+) / PlutusV2 (Babbage+) original shape. */
    VARIANT_A("/cost-model/builtinCostModelA.json", "/cost-model/cekMachineCostsA.json"),
    /** Chang→vanRossem (9≤PV&lt;11): the PlutusV1/V2 shape on Conway PV9/PV10. */
    VARIANT_B("/cost-model/builtinCostModelB.json", "/cost-model/cekMachineCostsE.json"),
    /**
     * PlutusV3 pre-vanRossem (9≤PV&lt;11): the deployed PlutusV3 shape on Conway PV9/PV10.
     * Identical to variant E (the same 350-leaf V3 ParamName bijection) EXCEPT the legacy
     * integer-division builtins use their original, cheaper cost-function shape: {@code
     * divideInteger}/{@code modInteger}'s cpu is {@code const_above_diagonal} (vs E's {@code
     * above_and_below_diagonal}), and the {@code c11} coefficient of {@code divideInteger}/{@code
     * modInteger}/{@code quotientInteger}/{@code remainderInteger} is 549 (vs E's 960); {@code
     * equalsByteString}'s cpu coefficients also differ. So a pre-vanRossem V3 script that divides
     * with dividend&lt;divisor is costed under the constant (85848 cpu), not E's quadratic — the
     * deployed behaviour. CEK machine costs are identical to B/D/E. (Upstream {@code
     * DefaultFunSemanticsVariantC}; the {@code latest*} alias differs from E only in these leaves —
     * see {@code resources/cost-model/README.md}.)
     */
    VARIANT_C("/cost-model/builtinCostModelC.json", "/cost-model/cekMachineCostsE.json"),
    /** vanRossem+ (PV≥11): the PlutusV1/V2 shape on Conway PV11. */
    VARIANT_D("/cost-model/builtinCostModelD.json", "/cost-model/cekMachineCostsE.json"),
    /** PlutusV3 vanRossem+ (PV≥11): the variant-E shape — bijection with the V3 ParamName order. */
    VARIANT_E("/cost-model/builtinCostModelE.json", "/cost-model/cekMachineCostsE.json"),
    /**
     * Post-Dijkstra (PV≥12) PlutusV1/V2 under plutus 1.71. Costed exactly as variant D: plutus
     * {@code 261766ad} {@code
     * plutus-core/plutus-core/src/PlutusCore/Evaluation/Machine/ExBudgetingDefaults.hs:158} ({@code
     * cekCostModelForVariant DefaultFunSemanticsVariantF = cekCostModelVariantD}); upstream's
     * {@code cekMachineCostsD.json} and {@code cekMachineCostsE.json} are byte-identical. Its
     * semantics are D's except that no integer argument is bounded ({@code ensurableInteger} is D/E
     * only) and every bytestring bound of {@code ensurableByteString} applies ({@link
     * #boundsByteStringArguments()}).
     */
    VARIANT_F("/cost-model/builtinCostModelD.json", "/cost-model/cekMachineCostsE.json"),
    /**
     * Post-Dijkstra (PV≥12) PlutusV3 — and PlutusV4, which the ledger evaluates as PlutusV3 — under
     * plutus 1.71. Costed exactly as variant E ({@code ExBudgetingDefaults.hs:159}, {@code
     * cekCostModelForVariant DefaultFunSemanticsVariantG = cekCostModelVariantE}), so {@code
     * divideInteger}/{@code modInteger} keep E's {@code above_and_below_diagonal} shape; semantics
     * as {@link #VARIANT_F} is to D.
     */
    VARIANT_G("/cost-model/builtinCostModelE.json", "/cost-model/cekMachineCostsE.json");

    private final String builtinsResource;
    private final String machineResource;

    /**
     * The parsed template objects, read + parsed once per template (see {@link
     * #parsedMachineTemplate} / {@link #parsedBuiltinsTemplate}). Only ever read — {@code
     * fillMachine}/{@code fillBuiltins}/{@code collect*Leaves} build fresh maps from them — so
     * sharing them across evaluations is safe.
     */
    private volatile Map<String, Object> machineTemplate;

    private volatile Map<String, Object> builtinsTemplate;

    CostModelTemplate(String builtinsResource, String machineResource) {
      this.builtinsResource = builtinsResource;
      this.machineResource = machineResource;
    }

    /** The classpath JSON holding this variant's per-builtin cost functions. */
    String builtinsResource() {
      return builtinsResource;
    }

    /**
     * This variant's parsed {@code cekMachineCosts} template object — the resource read and the
     * JSON parse each run once per template instead of on every redeemer evaluation.
     */
    synchronized Map<String, Object> parsedMachineTemplate() {
      Map<String, Object> parsed = machineTemplate;
      if (parsed == null) {
        parsed = MiniJson.parseObject(readResource(machineResource));
        machineTemplate = parsed;
      }
      return parsed;
    }

    /**
     * This variant's parsed per-builtin template object — read + parsed once per template (see
     * {@link #parsedMachineTemplate}).
     */
    synchronized Map<String, Object> parsedBuiltinsTemplate() {
      Map<String, Object> parsed = builtinsTemplate;
      if (parsed == null) {
        parsed = MiniJson.parseObject(readResource(builtinsResource));
        builtinsTemplate = parsed;
      }
      return parsed;
    }

    /**
     * Whether {@code consByteString}'s integer (byte) argument is reduced <b>modulo 256</b> (the
     * "V1-meaning" / wrapping denotation) rather than range-checked to {@code [0,255]} (the
     * "V2-meaning" / strict denotation).
     *
     * <p>This is a <em>semantics</em> property of the builtin, distinct from the cost-function
     * shape this enum primarily carries — but keyed to the very same {@code
     * BuiltinSemanticsVariant} upstream selects on. Verbatim from {@code IntersectMBO/plutus}
     * {@code PlutusCore.Default.Builtins} ({@code toBuiltinMeaning … ConsByteString}):
     *
     * <pre>
     *   DefaultFunSemanticsVariantA -> consByteStringMeaning_V1   -- BS.cons . fromIntegral (mod 256)
     *   DefaultFunSemanticsVariantB -> consByteStringMeaning_V1   -- (wrap)
     *   DefaultFunSemanticsVariantC -> consByteStringMeaning_V2   -- Word8 input, must be [0,255]
     *   DefaultFunSemanticsVariantD -> consByteStringMeaning_V1   -- (wrap)
     *   DefaultFunSemanticsVariantE -> consByteStringMeaning_V2   -- (strict)
     * </pre>
     *
     * <p>So PlutusV1/V2 (variants A/B/D — every protocol version) <b>wrap</b>, while PlutusV3
     * (variants C/E) is <b>strict</b>. A pre-Conway V2 script that passed {@code i &gt; 255} (or
     * {@code i &lt; 0}) succeeded on-chain under the wrapping denotation; enforcing the strict
     * check for it false-rejects an accepted tx (the from-genesis soak's 422 V2-SPEND
     * CONS_BYTESTRING safe-direction failures). See {@code
     * Regression_consbytestring_wrap_mod256_pre_variant_c}.
     *
     * <p>plutus 1.71 ({@code 261766ad} {@code Builtins.hs:1319-1320}) keeps the split after
     * Dijkstra: {@code DefaultFunSemanticsVariantF -> consByteStringMeaning_V1} (wrap), {@code
     * DefaultFunSemanticsVariantG -> consByteStringMeaning_V2} (strict).
     */
    public boolean consByteStringWrapsByte() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_D, VARIANT_F -> true; // consByteStringMeaning_V1
        case VARIANT_C, VARIANT_E, VARIANT_G -> false; // consByteStringMeaning_V2 (strict)
      };
    }

    /**
     * Whether {@code bls12_381_G{1,2}_scalarMul} enforces the 512-byte scalar bound (upstream
     * {@code msmScalarOutOfBounds}) rather than silently reducing the scalar modulo the group
     * order. Like {@link #consByteStringWrapsByte()} this is a <em>semantics</em> property keyed to
     * the same {@code BuiltinSemanticsVariant} upstream selects on — upstream {@code ensurable}.
     *
     * <p>Verbatim from {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1893-1909}:
     *
     * <pre>
     *   toBuiltinMeaning semvar Bls12_381_G1_scalarMul
     *     | ensurable semvar =
     *         let bls12_381_G1_scalarMulD
     *               :: Integer -&gt; BLS12_381.G1.Element -&gt; BuiltinResult BLS12_381.G1.Element
     *             bls12_381_G1_scalarMulD = BLS12_381.G1.scalarMulE
     *         ...
     *     | otherwise =
     *         let bls12_381_G1_scalarMulD :: Integer -&gt; BLS12_381.G1.Element -&gt; BLS12_381.G1.Element
     *             bls12_381_G1_scalarMulD = BLS12_381.G1.scalarMul
     * </pre>
     *
     * with ({@code Builtins.hs:2725-2730})
     *
     * <pre>
     *   ensurable :: BuiltinSemanticsVariant DefaultFun -&gt; Bool
     *   ensurable = \case
     *     DefaultFunSemanticsVariantD -&gt; True
     *     DefaultFunSemanticsVariantE -&gt; True
     *     _ -&gt; False
     * </pre>
     *
     * and ({@code PlutusCore/Crypto/BLS12_381/G1.hs:107-115})
     *
     * <pre>
     *   scalarMul :: Integer -&gt; Element -&gt; Element
     *   scalarMul = coerce $ flip (BlstBindings.blsMult @BlstBindings.Curve1)
     *
     *   scalarMulE :: Integer -&gt; Element -&gt; BuiltinResult Element
     *   scalarMulE x
     *     | msmScalarOutOfBounds x = const $ fail "Scalar exceeds 512-byte bound for G1.scalarMul"
     *     | otherwise = pure . (coerce . flip (BlstBindings.blsMult @BlstBindings.Curve1) $ x)
     * </pre>
     *
     * <p>So the bound is <b>van Rossem and later only</b> (variants D/E = PV≥11). Applying it
     * earlier would false-reject a script the deployed chain evaluates — the mirror-image error of
     * not applying it at all. (AR2-07.)
     *
     * <p>plutus 1.71 ({@code 261766ad} {@code Builtins.hs:1919-1925, 1992-1998}) keys the same
     * {@code scalarMulE} on {@code ensurableByteString}, which is true for D, E, F and G ({@code
     * :2813-2820}), so the post-Dijkstra variants keep the bound.
     */
    public boolean scalarMulEnforcesScalarBound() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // ensurable = False → BLS12_381.G*.scalarMul
        case VARIANT_D, VARIANT_E, VARIANT_F, VARIANT_G ->
            true; // ensurable = True → BLS12_381.G*.scalarMulE
      };
    }

    /**
     * Whether {@code constrData}'s constructor index is unlifted as a {@code Word64} (so a negative
     * or {@code >= 2^64} index fails evaluation) rather than as an unbounded {@code Integer}.
     *
     * <p>The same upstream {@code ensurable} switch quoted on {@link
     * #scalarMulEnforcesScalarBound()} — {@code
     * IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1737-1751}:
     *
     * <pre>
     *   toBuiltinMeaning semvar ConstrData
     *     | ensurable semvar =
     *         let constrDataD :: Word64 -&gt; [Data] -&gt; Data
     *             constrDataD = Constr . toInteger
     *          in makeBuiltinMeaning constrDataD (runCostingFunTwoArguments . paramConstrData)
     *     | otherwise =
     *         let constrDataD :: Integer -&gt; [Data] -&gt; Data
     *             constrDataD = Constr
     *          in makeBuiltinMeaning constrDataD (runCostingFunTwoArguments . paramConstrData)
     * </pre>
     *
     * <p>So before van Rossem a NEGATIVE constructor index is perfectly legal and yields {@code
     * Constr (-1) args}; bean rejected it unconditionally, which false-rejects a script the
     * deployed chain evaluates. From van Rossem on, the {@code Word64} unlifting refuses both a
     * negative index and one at or above {@code 2^64}, which bean accepted.
     *
     * <p>plutus 1.71 ({@code 261766ad} {@code Builtins.hs:1763-1769}) keys the {@code Word64} arm
     * on {@code ensurableByteString} (D, E, F, G), so the post-Dijkstra variants keep it.
     */
    public boolean constrDataIndexMustFitWord64() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // ensurable = False → Integer index
        case VARIANT_D, VARIANT_E, VARIANT_F, VARIANT_G -> true; // ensurable = True → Word64 index
      };
    }

    /**
     * Whether the bytestring bounds of plutus's {@code ensurableByteString} variants apply: every
     * bytestring argument a builtin unlifts as {@code CByteString} fails the evaluation when it is
     * longer than 65,536 bytes, and {@code writeBits} fails on an input longer than 4,096 bytes
     * ({@link Builtins#evaluateBuiltin(UplcAst.BuiltinFunction, List, CostModelTemplate)} lists the
     * arguments).
     *
     * <p>plutus 1.71.0.0 ({@code 261766ad}) {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2813-2820}:
     *
     * <pre>
     *   ensurableByteString = \case
     *     DefaultFunSemanticsVariantD -&gt; True
     *     DefaultFunSemanticsVariantE -&gt; True
     *     DefaultFunSemanticsVariantF -&gt; True
     *     DefaultFunSemanticsVariantG -&gt; True
     *     _ -&gt; False
     * </pre>
     *
     * with the bound in {@code Universe.hs:931-941} ({@code readKnown} of {@code CByteString}:
     * {@code B.length s > maxBoundByteString} is an operational unlifting error) and {@code
     * Universe/Cardano.hs:17-18} ({@code maxBoundByteString = 65536}). No builtin result is typed
     * {@code CByteString}, so results are not bounded.
     *
     * <p>D and E (protocol version 11) have the same bounds under the plutus both ledger trees
     * link: plutus 1.68.0.0 ({@code 0768946c}, the pin's {@code >=1.67}) {@code
     * Builtins.hs:2767-2772} ({@code ensurable} = D, E) with the same 33 {@code CByteString}
     * arguments and {@code writeBits} input, {@code Universe.hs:868-879}; plutus 1.63.0.0 ({@code
     * f92b7d7d}, linked by the relays' cardano-node 11.0.1) {@code Builtins.hs:2725-2730}, {@code
     * Universe.hs:848-859}. plutus 1.62 and earlier bound nothing; A, B and C never are.
     */
    public boolean boundsByteStringArguments() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // ensurableByteString = False
        case VARIANT_D, VARIANT_E, VARIANT_F, VARIANT_G -> true; // ensurableByteString = True
      };
    }

    /**
     * Whether the integer bound of plutus's {@code ensurableInteger} variants applies: every
     * integer argument a builtin unlifts as {@code CInteger} fails the evaluation outside {@code
     * [-2^262143, 2^262143 - 1]} ({@link Builtins#evaluateBuiltin(UplcAst.BuiltinFunction, List,
     * CostModelTemplate)} lists the arguments).
     *
     * <p>plutus 1.68.0.0 ({@code 0768946c}) {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2767-2772}:
     *
     * <pre>
     *   ensurable = \case
     *     DefaultFunSemanticsVariantD -&gt; True
     *     DefaultFunSemanticsVariantE -&gt; True
     *     _ -&gt; False
     * </pre>
     *
     * with the bound in {@code Universe.hs:842-853} ({@code readKnown} of {@code CInteger}: outside
     * {@code [minBoundInteger, maxBoundInteger]} is an operational unlifting error, "Integer out of
     * bounds") and {@code Universe/Cardano.hs:9-15}. plutus 1.63.0.0 ({@code f92b7d7d}, the relays)
     * has the same at {@code Builtins.hs:2725-2730}, {@code Universe.hs:822-833}. plutus 1.71.0.0
     * keeps it for D and E only ({@code 261766ad} {@code Builtins.hs:2806-2811}, {@code
     * ensurableInteger}), so F and G have no integer bound. No builtin result is typed {@code
     * CInteger}, so results are not bounded.
     */
    public boolean boundsIntegerArguments() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // ensurable = False
        case VARIANT_D, VARIANT_E -> true; // ensurable / ensurableInteger = True
        case VARIANT_F, VARIANT_G -> false; // ensurableInteger = False
      };
    }

    /**
     * Whether {@code shiftByteString}/{@code rotateByteString} unlift their amount as an {@code
     * Int} (a signed 64-bit integer: an amount outside it fails the evaluation) rather than as an
     * unbounded integer.
     *
     * <p>plutus 1.68.0.0 ({@code 0768946c}) {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2234-2263}:
     *
     * <pre>
     *   toBuiltinMeaning semvar ShiftByteString
     *     | ensurable semvar =
     *         let shiftByteStringD :: BS.ByteString -&gt; Int -&gt; BS.ByteString
     *     ...
     *     | otherwise =
     *         let shiftByteStringD :: BS.ByteString -&gt; IntegerCostedLiterally -&gt; BS.ByteString
     * </pre>
     *
     * (the same for {@code RotateByteString}) with {@code ensurable} = D, E ({@code :2767-2772}).
     * plutus 1.63.0.0 ({@code f92b7d7d}, linked by the relays' cardano-node 11.0.1) has the same
     * ({@code :2229-2258}, {@code :2725-2730}); plutus 1.62 and earlier took the unbounded amount
     * under every variant; plutus 1.71.0.0 ({@code 261766ad} {@code :2255-2284}) keys the {@code
     * Int} arm on {@code ensurableByteString}, which adds F and G. So A, B and C take any amount:
     * PlutusV3 has the two builtins from protocol version 10, where it evaluates under C.
     */
    public boolean shiftAndRotateAmountIsInt() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // IntegerCostedLiterally (unbounded)
        case VARIANT_D, VARIANT_E, VARIANT_F, VARIANT_G -> true; // Int
      };
    }

    /**
     * Whether {@code appendString}, {@code equalsString} and {@code encodeUtf8} size their {@code
     * Text} arguments by UTF-8 byte length {@code quot} 4 ({@code TextCostedByByteLength}) rather
     * than by character count.
     *
     * <p>plutus 1.67.0.0 ({@code 48e9bf08f4}) {@code
     * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1502-1582}: variants A, B and C
     * take {@code Text} ({@code _V1} meaning, sized by {@code instance ExMemoryUsage T.Text},
     * {@code ExMemoryUsage.hs:325-333}: the character count); D and E take {@code
     * TextCostedByByteLength} ({@code _V2}, {@code ExMemoryUsage.hs:335-340}). plutus master {@code
     * c3077e3665}: identical ({@code Builtins.hs:1505-1585}). F and G (plutus 1.71, {@code
     * 261766ad} {@code Builtins.hs:1519-1605}) take the {@code _V2} meaning for all three builtins,
     * read there: {@code DefaultFunSemanticsVariantF -> appendStringMeaning_V2} and the same for G,
     * {@code equalsString} and {@code encodeUtf8}. So a pre-vanRossem (protocol major below 11)
     * script is costed by characters, a later one by bytes {@code quot} 4.
     */
    public boolean textCostedByByteLength() {
      return switch (this) {
        case VARIANT_A, VARIANT_B, VARIANT_C -> false; // Text: the character count
        case VARIANT_D, VARIANT_E, VARIANT_F, VARIANT_G -> true; // TextCostedByByteLength
      };
    }

    /**
     * The builtin-semantics-variant template a {@code language} script uses at protocol-major
     * version {@code protocolMajor} — mirrors upstream {@code toSemVar}. PlutusV3 steps C→E and
     * V1/V2 step A→B→D at the Chang (9) and vanRossem (11) boundaries.
     *
     * <p>{@code protocolMajor} is the protocol version the plutus release reads its tables at
     * ({@link PlutusRules#protocolVersion}), not necessarily the ledger's: the phase-2 path maps
     * the ledger's through the release the generation runs, so a rule that only a later release has
     * at a protocol version is never selected by that protocol version alone.
     *
     * <p>The post-Dijkstra row ({@code protocolMajor ≥ 12}: V1/V2 → F, V3 → G) is plutus 1.71's
     * ({@code 261766ad} {@code
     * plutus-ledger-api/src/PlutusLedgerApi/V1/EvaluationContext.hs:58-63}, the same in {@code V2},
     * {@code V3/EvaluationContext.hs:51-57}, table {@code Common/ProtocolVersions.hs:127-148}).
     * plutus 1.68 has no such row, and {@link PlutusRules#LEGACY_1_68} reads its tables at no more
     * than 11, so only {@link PlutusRules#DIJKSTRA_1_71} (generation W41) reaches it.
     */
    public static CostModelTemplate forLanguageAndProtocol(
        CostModelParamOrder.PlutusLanguage language, int protocolMajor) {
      if (language == CostModelParamOrder.PlutusLanguage.PLUTUS_V3) {
        // PlutusV3 steps at the vanRossem (11) boundary — mirrors upstream
        // PlutusLedgerApi.V3.EvaluationContext.toSemVar, exactly analogous to the V1/V2 A→B→D
        // selection. Both V3 variants share the 350-leaf ParamName↔leaf bijection (the flat vector
        // folds onto either with no maxBound padding); they differ only on the legacy
        // integer-division + equalsByteString cost-function shapes. Pre-vanRossem (Conway PV9/PV10)
        // the deployed shape is variant C (divideInteger/modInteger below the diagonal cost the
        // constant); at PV11 it is variant E, and from dijkstraPV (12) variant G (E's costs).
        if (protocolMajor < VAN_ROSSEM_PV) {
          return VARIANT_C;
        }
        return protocolMajor < DIJKSTRA_PV ? VARIANT_E : VARIANT_G;
      }
      // V1/V2: upstream PlutusLedgerApi.V{1,2}.EvaluationContext toSemVar.
      if (protocolMajor < CHANG_PV) {
        return VARIANT_A;
      }
      if (protocolMajor < VAN_ROSSEM_PV) {
        return VARIANT_B;
      }
      return protocolMajor < DIJKSTRA_PV ? VARIANT_D : VARIANT_F;
    }
  }

  /** Chang HF major protocol version (Conway / PlutusV3 activation) — upstream {@code changPV}. */
  public static final int CHANG_PV = 9;

  /** vanRossem HF major protocol version (intra-Conway) — upstream {@code vanRossemPV}. */
  public static final int VAN_ROSSEM_PV = 11;

  /**
   * Dijkstra HF major protocol version — plutus {@code dijkstraPV} ({@code 261766ad} {@code
   * plutus-ledger-api/src/PlutusLedgerApi/Common/ProtocolVersions.hs:89-91}), from which plutus
   * 1.71 selects the post-Dijkstra semantics variants F and G.
   */
  public static final int DIJKSTRA_PV = 12;

  /**
   * The two reconstructed cost-model halves: the CEK machine step costs and the per-builtin cost
   * functions. Together they are everything {@link CostModel} needs to charge an evaluation; A4
   * wires them into the CEK machine in place of the static variant-E defaults.
   */
  public record CostModelParts(CostModel.CekMachineCosts machine, BuiltinCostModel builtins) {}

  /**
   * Build a cost model from an on-chain flat vector for {@code language}.
   *
   * <p>The {@code flatValues} array is the on-chain {@code cost_models[language_id]} list. It is
   * paired positionally with {@link CostModelParamOrder#names(PlutusLanguage)}; missing entries
   * default to {@link #MAX_BOUND}; surplus entries are ignored. The defensive copy of the (possibly
   * caller-owned) array is taken before use.
   *
   * @param language the on-chain Plutus language (selects the param order + the structural
   *     template)
   * @param flatValues the on-chain ordered parameter values (defensively copied)
   * @return the reconstructed CEK machine costs + per-builtin cost functions
   */
  public static CostModelParts fromFlatList(PlutusLanguage language, long[] flatValues) {
    // The variant-E default (PlutusV3 shape) — byte-identical to bean's pre-G4 behaviour, so
    // conformance + the V3 deployed path are unchanged. Callers that know the protocol-major
    // version (the consensus-correct V1/V2 path) use the overload below.
    return fromFlatList(language, flatValues, CostModelTemplate.VARIANT_E);
  }

  /**
   * Build a cost model from an on-chain flat vector, folding it onto the explicit {@code template}
   * shape (G4). For PlutusV1/V2 the structural shape is protocol-version dependent (variant A/B/D);
   * the caller selects the template via {@link CostModelTemplate#forLanguageAndProtocol}. The flat
   * vector supplies only coefficients — the {@code type} tags + leaf structure are the template's —
   * so the same vector folds correctly onto whichever variant the deployed protocol version uses.
   */
  public static CostModelParts fromFlatList(
      PlutusLanguage language, long[] flatValues, CostModelTemplate template) {
    // fromFlatList is a pure function of (language, template, flatValues): repeated redeemer
    // evaluations under one protocol version reuse the immutable parts instead of rebuilding them.
    FlatCacheKey probe =
        new FlatCacheKey(language, template, Arrays.hashCode(flatValues), flatValues);
    CostModelParts hit = FLAT_CACHE.get(probe);
    if (hit != null) {
      return hit;
    }
    long[] snapshot = flatValues.clone();
    CostModelParts parts = buildParts(language, snapshot, template);
    if (FLAT_CACHE.size() >= 64) {
      FLAT_CACHE.clear();
    }
    FLAT_CACHE.put(
        new FlatCacheKey(language, template, Arrays.hashCode(snapshot), snapshot), parts);
    return parts;
  }

  private static CostModelParts buildParts(
      PlutusLanguage language, long[] flatValues, CostModelTemplate template) {
    NestedModel nested = reconstructNested(language, flatValues, template);
    // Reuse the proven parse path — feed the reconstructed nested objects through the same
    // load/fromJson code the vendored JSON goes through, so there is no second cost-shape encoder.
    return new CostModelParts(
        CostModel.CekMachineCosts.fromObject(nested.machine()),
        BuiltinCostModel.fromObject(nested.builtins()));
  }

  /** Bounded cache of rebuilt models; cleared once it reaches 64 entries. */
  private static final ConcurrentHashMap<FlatCacheKey, CostModelParts> FLAT_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cache key over {@code (language, template, Arrays.hashCode(flatValues), flatValues.clone())}:
   * the stored vector is a caller-unreachable snapshot (probes only borrow the caller's array for
   * the lookup), compared by content.
   */
  private static final class FlatCacheKey {
    private final PlutusLanguage language;
    private final CostModelTemplate template;
    private final int hash;
    private final long[] values;

    FlatCacheKey(PlutusLanguage language, CostModelTemplate template, int hash, long[] values) {
      this.language = language;
      this.template = template;
      this.hash = hash;
      this.values = values;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof FlatCacheKey k)) {
        return false;
      }
      return language == k.language && template == k.template && Arrays.equals(values, k.values);
    }

    @Override
    public int hashCode() {
      int h = language.hashCode();
      h = 31 * h + template.hashCode();
      return 31 * h + hash;
    }
  }

  /**
   * The two reconstructed nested cost-model objects, in the same {@code Map}/{@code Long} shape
   * {@link MiniJson} produces from the vendored JSON. Exposed so the cross-check can assert
   * <em>byte-exact</em> structural equality against the parsed variant-E template (a {@code Map} of
   * {@code Long}/{@code String} has value-based {@code equals}, unlike the lambda-holding {@link
   * BuiltinCostModel}).
   */
  record NestedModel(Map<String, Object> machine, Map<String, Object> builtins) {}

  /**
   * Rebuild the nested {@code cekMachineCosts} + per-builtin objects from a flat vector, using the
   * variant-E (PlutusV3) shape — the default that preserves bean's pre-G4 behaviour.
   */
  static NestedModel reconstructNested(PlutusLanguage language, long[] flatValues) {
    return reconstructNested(language, flatValues, CostModelTemplate.VARIANT_E);
  }

  /**
   * Rebuild the nested cost-model objects from a flat vector, folding onto {@code template}'s
   * shape.
   *
   * <p>The {@code template} JSON supplies the structural shapes (the {@code type} tags + leaf
   * structure); the flat vector supplies the coefficients. For PlutusV3 BOTH the variant-C and
   * variant-E leaves form a total bijection with the V3 ParamName order (C and E carry the
   * identical 350 leaf names — they differ only in the division/{@code equalsByteString} type tags
   * + coefficients — byte-exact, asserted by {@code CostModelFromFlatTest}). For PlutusV1/V2 the
   * A/B/D templates have the legacy integer-division shape whose leaf names exactly match the V1/V2
   * ParamName order (verified: 0 missing / 0 surplus builtin leaves) — so the deployed V1/V2 vector
   * folds on with <em>no maxBound padding</em> for any cost-bearing leaf (the G4 fix; the variant-E
   * template lacked those 10 division leaves and padded them with {@code maxBound} → a false
   * "budget exhausted").
   */
  static NestedModel reconstructNested(
      PlutusLanguage language, long[] flatValues, CostModelTemplate template) {
    long[] values = flatValues.clone(); // never trust a caller-owned array (rule: defensive copy)
    Map<String, Long> byName = tagWithParamNames(language, values);

    Map<String, Object> machineTemplate = template.parsedMachineTemplate();
    Map<String, Object> builtinsTemplate = template.parsedBuiltinsTemplate();

    return new NestedModel(
        fillMachine(machineTemplate, byName), fillBuiltins(builtinsTemplate, byName));
  }

  /**
   * Flatten the vendored variant-E model into a vector in {@code language}'s canonical order — the
   * inverse of {@link #fromFlatList}. Reads each leaf value out of the variant-E template JSON
   * keyed by the flat name at each position; a name with no variant-E counterpart (the V1/V2 legacy
   * integer-division leaves) is emitted as {@link #MAX_BOUND}.
   *
   * <p>Primarily the round-trip cross-check's witness: {@code fromFlatList(L, flattenVariantE(L))}
   * must rebuild the variant-E model byte-exactly for the language whose order is a bijection with
   * the variant-E leaves (PlutusV3).
   *
   * @return a vector of length {@code CostModelParamOrder.count(language)}
   */
  public static long[] flattenVariantE(PlutusLanguage language) {
    return flatten(language, CostModelTemplate.VARIANT_E);
  }

  /**
   * Flatten a {@code template}'s leaves into a vector in {@code language}'s canonical order — the
   * inverse of {@link #fromFlatList}. The round-trip cross-check's witness for every (language,
   * template) pair whose param-order leaf names are a bijection with the template's leaves: {@code
   * fromFlatList(L, flatten(L, t), t)} must rebuild {@code t} byte-exactly. For the V1/V2 A/B/D
   * templates this bijection holds (0 missing / 0 surplus builtin leaves), so no leaf is lost to
   * {@link #MAX_BOUND}.
   *
   * @return a vector of length {@code CostModelParamOrder.count(language)}
   */
  public static long[] flatten(PlutusLanguage language, CostModelTemplate template) {
    Map<String, Long> leafValues = new LinkedHashMap<>();
    collectMachineLeaves(template.parsedMachineTemplate(), leafValues);
    collectBuiltinLeaves(template.parsedBuiltinsTemplate(), leafValues);

    List<String> names = CostModelParamOrder.names(language);
    long[] out = new long[names.size()];
    for (int i = 0; i < names.size(); i++) {
      out[i] = leafValues.getOrDefault(names.get(i), MAX_BOUND);
    }
    return out;
  }

  /** Collect {@code <key>-<field>} → value for every CEK machine-cost leaf. */
  private static void collectMachineLeaves(Map<String, Object> machine, Map<String, Long> out) {
    for (var entry : machine.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> pair = (Map<String, Object>) entry.getValue();
      for (var f : pair.entrySet()) {
        out.put(entry.getKey() + "-" + f.getKey(), ((Number) f.getValue()).longValue());
      }
    }
  }

  /** Collect {@code <builtin>-<cpu|memory>-arguments[…]} → value for every builtin leaf. */
  private static void collectBuiltinLeaves(Map<String, Object> builtins, Map<String, Long> out) {
    for (var entry : builtins.entrySet()) {
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) entry.getValue();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) spec.get(dim);
        collectArgLeaves(fn.get("arguments"), entry.getKey() + "-" + dim + "-arguments", out);
      }
    }
  }

  /** The value-collecting twin of {@link #fillArgs} (matches {@code addLeaves} in the A2 test). */
  private static void collectArgLeaves(Object args, String prefix, Map<String, Long> out) {
    if (!(args instanceof Map<?, ?> map)) {
      out.put(prefix, ((Number) args).longValue()); // scalar arguments (constant_cost)
      return;
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> obj = (Map<String, Object>) map;
    for (var e : obj.entrySet()) {
      String k = e.getKey();
      if ("type".equals(k)) {
        continue; // shape tag — not a parameter
      }
      if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) model;
        collectArgLeaves(m.get("arguments"), prefix + "-model-arguments", out);
      } else if (e.getValue() instanceof Map<?, ?>) {
        collectArgLeaves(e.getValue(), prefix + "-" + k, out);
      } else {
        out.put(prefix + "-" + k, ((Number) e.getValue()).longValue());
      }
    }
  }

  // ── the flat-list ↔ name zip (upstream tagWithParamNames) ───────────────────

  /**
   * Pair each name in {@code language}'s canonical order with the value at the same index,
   * defaulting to {@link #MAX_BOUND} where the vector is shorter (upstream's {@code maxBound} pad)
   * and ignoring any surplus values beyond the name list.
   */
  private static Map<String, Long> tagWithParamNames(PlutusLanguage language, long[] values) {
    List<String> names = CostModelParamOrder.names(language);
    Map<String, Long> out = new LinkedHashMap<>(names.size() * 2);
    for (int i = 0; i < names.size(); i++) {
      out.put(names.get(i), i < values.length ? values[i] : MAX_BOUND);
    }
    return out;
  }

  // ── nested-object reconstruction (the inverse of the A2 leaf decomposition) ──

  /**
   * Rebuild the CEK machine-cost object. Each top-level key (e.g. {@code cekStartupCost}) carries
   * an {@code exBudgetCPU} / {@code exBudgetMemory} pair; the flat name of each is {@code
   * <key>-<field>}.
   */
  private static Map<String, Object> fillMachine(
      Map<String, Object> template, Map<String, Long> byName) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (var entry : template.entrySet()) {
      String key = entry.getKey();
      @SuppressWarnings("unchecked")
      Map<String, Object> pair = (Map<String, Object>) entry.getValue();
      Map<String, Object> filled = new LinkedHashMap<>();
      for (String field : pair.keySet()) { // exBudgetCPU, exBudgetMemory
        filled.put(field, value(byName, key + "-" + field));
      }
      out.put(key, filled);
    }
    return out;
  }

  /**
   * Rebuild the per-builtin object. Each builtin has a {@code cpu} and a {@code memory} cost
   * function, whose scalar leaves carry flat names {@code <builtin>-<cpu|memory>-arguments[…]} —
   * walked from the template's {@code arguments} shape (recursing through a nested {@code model}),
   * preserving the {@code type} tag verbatim from the template.
   */
  private static Map<String, Object> fillBuiltins(
      Map<String, Object> template, Map<String, Long> byName) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (var entry : template.entrySet()) {
      String builtin = entry.getKey();
      @SuppressWarnings("unchecked")
      Map<String, Object> spec = (Map<String, Object>) entry.getValue();
      Map<String, Object> filled = new LinkedHashMap<>();
      for (String dim : List.of("cpu", "memory")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) spec.get(dim);
        filled.put(dim, fillFunction(fn, byName, builtin + "-" + dim + "-arguments"));
      }
      out.put(builtin, filled);
    }
    return out;
  }

  /**
   * Rebuild one {@code {type, arguments}} cost function. The {@code type} tag is copied verbatim
   * from the template (it is shape, not a parameter); {@code arguments} is rebuilt by {@link
   * #fillArgs}.
   */
  private static Map<String, Object> fillFunction(
      Map<String, Object> fn, Map<String, Long> byName, String argsPrefix) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", fn.get("type")); // structural — never a flat param
    out.put("arguments", fillArgs(fn.get("arguments"), byName, argsPrefix));
    return out;
  }

  /**
   * Walk a template {@code arguments} value, substituting scalar leaves with their on-chain values
   * keyed by the flat name built from {@code prefix}. This is the exact inverse of the A2 test's
   * {@code addLeaves} walk:
   *
   * <ul>
   *   <li>a scalar {@code arguments} (a {@code constant_cost}) is itself the leaf — flat name
   *       {@code prefix};
   *   <li>an object contributes one leaf per scalar field ({@code prefix-<field>}), and recurses
   *       through a nested {@code model} as {@code prefix-model-arguments-…}, keeping the nested
   *       {@code type} tag verbatim.
   * </ul>
   */
  private static Object fillArgs(Object args, Map<String, Long> byName, String prefix) {
    if (!(args instanceof Map<?, ?> map)) {
      return value(byName, prefix); // scalar arguments — the prefix itself is the leaf
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> obj = (Map<String, Object>) map;
    Map<String, Object> out = new LinkedHashMap<>();
    for (var e : obj.entrySet()) {
      String k = e.getKey();
      if ("type".equals(k)) {
        out.put(k, e.getValue()); // shape tag inside a nested model — verbatim
      } else if ("model".equals(k) && e.getValue() instanceof Map<?, ?> model) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) model;
        Map<String, Object> filledModel = new LinkedHashMap<>();
        filledModel.put("type", m.get("type"));
        filledModel.put(
            "arguments", fillArgs(m.get("arguments"), byName, prefix + "-model-arguments"));
        out.put(k, filledModel);
      } else if (e.getValue() instanceof Map<?, ?>) {
        out.put(k, fillArgs(e.getValue(), byName, prefix + "-" + k));
      } else {
        out.put(k, value(byName, prefix + "-" + k)); // scalar leaf
      }
    }
    return out;
  }

  /**
   * The on-chain value for a flat name, or {@link #MAX_BOUND} when the vector did not supply it.
   */
  private static Long value(Map<String, Long> byName, String flatName) {
    return byName.getOrDefault(flatName, MAX_BOUND);
  }

  private static String readResource(String resource) {
    return CostModelResources.read(resource);
  }
}
