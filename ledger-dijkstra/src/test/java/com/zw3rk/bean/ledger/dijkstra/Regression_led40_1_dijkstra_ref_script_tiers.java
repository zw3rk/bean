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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * LED40-1 (Dijkstra): a Dijkstra PParams array carries the governed reference-script fee tiers at
 * indices 33 ({@code refScriptCostStride}, update key 36) and 34 ({@code refScriptCostMultiplier},
 * update key 37), and {@link ProtocolParams#minFeeExact} prices by them. The ({@code -}) test
 * governs non-default tiers; the ({@code +}) test pins the Conway defaults for a short Dijkstra
 * array.
 */
final class Regression_led40_1_dijkstra_ref_script_tiers {

  private static byte[] dijkstraArray(boolean withTiers) {
    CborWriter w = new CborWriter().writeArrayHeader(withTiers ? 35 : 33);
    for (int i = 0; i <= 14; i++) {
      w.writeUInt(0); // 0..14 skippable scalars
    }
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    for (int i = 19; i <= 29; i++) {
      w.writeUInt(0); // 19..29 skippable scalars
    }
    rational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    w.writeUInt(1_048_576); // 31 maxRefScriptSizePerBlock
    w.writeUInt(204_800); // 32 maxRefScriptSizePerTx
    if (withTiers) {
      w.writeUInt(12_800); // 33 refScriptCostStride
      rational(w, 2, 1); // 34 refScriptCostMultiplier
    }
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void governedTiersDecodeAndPrice() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(true));
    assertEquals(12_800L, pp.effectiveRefScriptCostStride());
    assertEquals(Ratio.of(2, 1), pp.effectiveRefScriptCostMultiplier());
    // Two 12_800-byte tiers at 15 lovelace/byte, the second doubled: 192_000 + 384_000.
    assertEquals(
        BigInteger.valueOf(576_000L), pp.minFeeExact(0, 25_600L, BigInteger.ZERO, BigInteger.ZERO));
  }

  @Test
  void shortDijkstraArrayKeepsConwayConstants() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(false));
    assertEquals(ProtocolParams.REF_SCRIPT_COST_STRIDE, pp.effectiveRefScriptCostStride());
    assertEquals(ProtocolParams.REF_SCRIPT_COST_MULTIPLIER, pp.effectiveRefScriptCostMultiplier());
    assertEquals(
        BigInteger.valueOf(384_000L), pp.minFeeExact(0, 25_600L, BigInteger.ZERO, BigInteger.ZERO));
  }
}
