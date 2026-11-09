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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * ZD135: {@code decodePParamsArray} read the array length with {@code readArrayHeader}, which is
 * {@code -1} for an indefinite array, so every positional gate ({@code fieldCount > 30}, ...) was
 * false and an indefinite 31-entry PParams silently decoded as a 15-entry one: no caps, no
 * deposits, no execution-unit limits. Upstream decodes the list with {@code decodeListLenOrIndef}
 * (cardano-ledger {@code 9df9f98c}, {@code Binary/Decoding/Decoder.hs:691-699}), so the
 * indefinite spelling is legal and must decode to the same parameters as the definite one.
 */
final class Regression_zd135_indefinite_pparams_array {

  private static byte[] pparams31(boolean indefinite) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.writeEncoded(new byte[] {(byte) 0x9f});
    } else {
      w.writeArrayHeader(31);
    }
    w.writeUInt(44); // 0  minFeeA
    w.writeUInt(155_381); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(16_384); // 3  maxTxSize
    w.writeUInt(1_100); // 4  maxBlockHeaderSize
    w.writeUInt(2_000_000); // 5  keyDeposit
    w.writeUInt(500_000_000); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax
    w.writeUInt(500); // 8  nOpt
    rational(w, 3, 10); // 9  a0
    rational(w, 3, 1000); // 10 rho
    rational(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(4_310); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 577, 10_000);
    rational(w, 721, 10_000_000);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime
    }
    w.writeUInt(100_000_000_000L); // 27 govActionDeposit
    w.writeUInt(500_000_000); // 28 dRepDeposit
    w.writeUInt(20); // 29 dRepActivity
    rational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    if (indefinite) {
      w.writeEncoded(new byte[] {(byte) 0xff});
    }
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void theDefiniteSpellingDecodesAllGovernedFields() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(pparams31(false));
    assertEquals(16_384, pp.maxTxSize());
    assertEquals(5_000, pp.maxValSize());
    assertEquals(500_000_000L, pp.poolDeposit());
    assertTrue(pp.maxTxSizePresent());
  }

  @Test
  void theIndefiniteSpellingDecodesTheSameParameters() {
    ProtocolParams definite = SnapshotLoader.protocolParamsFromArray(pparams31(false));
    ProtocolParams indefinite = SnapshotLoader.protocolParamsFromArray(pparams31(true));
    assertEquals(definite.maxTxSize(), indefinite.maxTxSize(), "maxTxSize");
    assertEquals(definite.maxValSize(), indefinite.maxValSize(), "maxValSize");
    assertEquals(definite.keyDeposit(), indefinite.keyDeposit(), "keyDeposit");
    assertEquals(definite.poolDeposit(), indefinite.poolDeposit(), "poolDeposit");
    assertEquals(definite.maxTxSizePresent(), indefinite.maxTxSizePresent(), "presence");
    assertEquals(definite.maxValSizePresent(), indefinite.maxValSizePresent(), "presence");
    assertEquals(definite.priceMem(), indefinite.priceMem(), "priceMem");
    assertEquals(definite.maxTxExUnitsMem(), indefinite.maxTxExUnitsMem(), "maxTxExUnits");
    assertEquals(definite.govActionDeposit(), indefinite.govActionDeposit(), "govActionDeposit");
  }
}
