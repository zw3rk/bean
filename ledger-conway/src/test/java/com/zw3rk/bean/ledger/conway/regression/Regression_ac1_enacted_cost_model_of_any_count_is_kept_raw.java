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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.lang.foreign.MemorySegment;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * AC1 (refuted): a Conway/Dijkstra cost model of a parameter count other than its language's is
 * a value every pinned Haskell node decodes, enacts, hashes and runs, so this node must too.
 *
 * <p>Upstream, from decoder version 9: {@code decodeCostModels} is {@code decodeCostModelsLenient}
 * (cardano-ledger {@code a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
 * CostModels.hs:302-317}), which fails only when {@code mkCostModel} does ({@code :426-440}), and
 * {@code mkCostModel} fails only when Plutus's {@code mkEvaluationContext} does ({@code
 * :278-291}). Plutus's {@code tagWithParamNames} makes a count mismatch a warning: too many are
 * truncated by the zip, too few are padded with {@code maxBound} ({@code plutus-ledger-api/src/
 * PlutusLedgerApi/Common/ParamName.hs:96-112} at plutus {@code de88d284d3}, {@code 252301cbb7} and
 * {@code cd50b6dff1}; the error became a warning in plutus {@code b97e8be504} "Change
 * CMTooFewParamsError to a warning (#5912)", release 1.27, and cardano-ledger {@code e173cf221e}
 * removed the collected errors map in cardano-ledger-core 1.12, both before the Conway hard fork).
 * The model keeps its original values ({@code cmValues}, {@code :105-115}), and the
 * script-integrity view encodes exactly those ({@code getLanguageView}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:560-574}, {@code encodeCostModel} of {@code
 * getCostModelParams}). The count is checked only for JSON genesis files ({@code
 * guardNumberOfParameters}, {@code :194-203}) and by the pre-version-9 legacy decoder ({@code
 * :319-337}); neither applies to a Conway or Dijkstra governance update. Execution pads and
 * truncates the same way ({@code CostModelFromFlatTest#shortVectorFillsTheTailWithMaxBound…}).
 */
final class Regression_ac1_enacted_cost_model_of_any_count_is_kept_raw {

  private static final long[] SHORT_V3 = {100788L, 420L, 1L};

  private static byte[] update(int language, long[] params) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(18).writeMapHeader(1);
    w.writeUInt(language).writeArrayHeader(params.length);
    for (long p : params) {
      w.writeInt(p);
    }
    return w.toByteArray();
  }

  private static byte[] costModelsOf(byte[] parameterUpdate) {
    // The update minus its one-entry outer map head and key: the cost_models map itself.
    return java.util.Arrays.copyOfRange(parameterUpdate, 2, parameterUpdate.length);
  }

  /** (+) The proposal decoder accepts a short and a long vector at both decoder versions. */
  @Test
  void theUpdateDecoderAcceptsAnyCount() {
    long[] longV3 = new long[400];
    for (PParamUpdateGrammar.Rules rules :
        new PParamUpdateGrammar.Rules[] {
          PParamUpdateGrammar.Rules.CONWAY, PParamUpdateGrammar.Rules.DIJKSTRA
        }) {
      for (long[] params : new long[][] {SHORT_V3, longV3}) {
        byte[] u = update(CostModels.PLUTUS_V3, params);
        assertDoesNotThrow(
            () ->
                PParamUpdateGrammar.read(
                    new CborReader(MemorySegment.ofArray(u)),
                    rules,
                    new PParamUpdateGrammar.Sink() {}));
      }
    }
  }

  /** (+) Enactment keeps the update's vector as it arrived, and the view hashes exactly it. */
  @Test
  void enactmentKeepsTheVectorRawAndTheViewHashesIt() {
    byte[] held = costModelsOf(update(CostModels.PLUTUS_V2, new long[] {7L, 8L}));
    byte[] enacted =
        CostModels.updateEncoded(held, costModelsOf(update(CostModels.PLUTUS_V3, SHORT_V3)));
    CostModels models = CostModels.decode(new CborReader(MemorySegment.ofArray(enacted)));
    assertArrayEquals(SHORT_V3, models.forLanguage(CostModels.PLUTUS_V3).orElseThrow());
    assertArrayEquals(new long[] {7L, 8L}, models.forLanguage(CostModels.PLUTUS_V2).orElseThrow());

    Map<Language, long[]> views = new EnumMap<>(Language.class);
    views.put(Language.V3, models.forLanguage(CostModels.PLUTUS_V3).orElseThrow());
    // {2: [100788, 420, 1]}: the raw three values, not a padded vector and not the null view.
    byte[] expected =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(3)
            .writeInt(100788L)
            .writeInt(420L)
            .writeInt(1L)
            .toByteArray();
    assertArrayEquals(expected, ScriptIntegrity.languageViews(views));
  }
}
