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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC34: {@code ScriptDataBuilderBridge.evalV1V2Deployed} folded a V1/V2 vector onto the
 * requested template but then built the model with the two-argument {@code CostModel(parts,
 * ceiling)} constructor, which forced variant-E <em>semantics</em>. Under the PlutusV1/V2 variants
 * A/B/D {@code consByteString} wraps its integer modulo 256 ({@code consByteStringMeaning_V1});
 * under E it fails on an out-of-byte integer, so the diagnostic reported an error the chain never
 * saw.
 *
 * <p>(-) fails before the fix ("EVAL ERROR"); (+) holds on both.
 */
final class Regression_hc34_bridge_v1v2_deployed_variant {

  private static byte[] flat(String program) {
    return UplcFlatEncoder.encode(UplcParser.parse(program));
  }

  private static String evalV1(String program, CostModelTemplate template) {
    return ScriptDataBuilderBridge.evalV1V2Deployed(
        flat(program),
        0,
        CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, template),
        template.name(),
        List.of());
  }

  /** (-) Variant A wraps 256 to the byte 0, so the application succeeds. */
  @Test
  void variantAConsByteStringWrapsAsTheChainDoes() {
    String out =
        evalV1(
            "(program 1.0.0 [(builtin consByteString) (con integer 256) (con bytestring #)])",
            CostModelTemplate.VARIANT_A);
    assertTrue(out.startsWith("EVAL SUCCESS"), out);
  }

  /** (+) A plain in-range application succeeds under the same template. */
  @Test
  void variantAInRangeConsByteStringSucceeds() {
    String out =
        evalV1(
            "(program 1.0.0 [(builtin consByteString) (con integer 1) (con bytestring #)])",
            CostModelTemplate.VARIANT_A);
    assertTrue(out.startsWith("EVAL SUCCESS"), out);
  }
}
