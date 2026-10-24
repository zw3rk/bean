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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: which semantics variant sizes a {@code Text} argument by bytes. plutus {@code 48e9bf08f4}
 * {@code Builtins.hs:1502-1582}: A, B, C take {@code Text}; D, E take {@code
 * TextCostedByByteLength}; F and G (plutus 1.71 {@code 261766ad} {@code Builtins.hs:1519-1605})
 * take it too.
 */
final class CostModelTemplateTextMeasureTest {

  @Test
  void aThroughCMeasureCharactersDThroughGMeasureBytes() {
    assertFalse(CostModelTemplate.VARIANT_A.textCostedByByteLength());
    assertFalse(CostModelTemplate.VARIANT_B.textCostedByByteLength());
    assertFalse(CostModelTemplate.VARIANT_C.textCostedByByteLength());
    assertTrue(CostModelTemplate.VARIANT_D.textCostedByByteLength());
    assertTrue(CostModelTemplate.VARIANT_E.textCostedByByteLength());
    assertTrue(CostModelTemplate.VARIANT_F.textCostedByByteLength());
    assertTrue(CostModelTemplate.VARIANT_G.textCostedByByteLength());
  }

  @Test
  void theProtocolVersionPicksTheMeasure() {
    // pre-vanRossem: characters.
    for (int pv : new int[] {5, 6, 7, 8, 9, 10}) {
      assertFalse(textByBytes(PlutusLanguage.PLUTUS_V1, pv), "V1 pv " + pv);
      assertFalse(textByBytes(PlutusLanguage.PLUTUS_V2, pv), "V2 pv " + pv);
    }
    assertFalse(textByBytes(PlutusLanguage.PLUTUS_V3, 9), "V3 pv 9");
    assertFalse(textByBytes(PlutusLanguage.PLUTUS_V3, 10), "V3 pv 10");
    // vanRossem and after: bytes quot 4.
    for (PlutusLanguage l : PlutusLanguage.values()) {
      assertTrue(textByBytes(l, 11), l + " pv 11");
      assertTrue(textByBytes(l, 12), l + " pv 12");
    }
    assertEquals(CostModelTemplate.VARIANT_C, tpl(PlutusLanguage.PLUTUS_V3, 10));
  }

  private static CostModelTemplate tpl(PlutusLanguage l, int pv) {
    return CostModelTemplate.forLanguageAndProtocol(l, pv);
  }

  private static boolean textByBytes(PlutusLanguage l, int pv) {
    return tpl(l, pv).textCostedByByteLength();
  }
}
