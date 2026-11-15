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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Contract tests for the owner-neutral value view of structured transaction rejections. */
final class LedgerApplyTxErrorProjectionTest {

  private static final byte[] POLICY_A = filled(28, 0x11);
  private static final byte[] POLICY_B = filled(28, 0x22);
  private static final byte[] NAME_A = new byte[] {0x01};
  private static final byte[] NAME_B = new byte[] {0x02};

  @Test
  void projectsMismatchAndCollateralValuesWithStableOrderingAndSignedQuantities() {
    MultiAsset assets =
        new MultiAsset(
            Map.of(
                new AssetId(POLICY_B, NAME_B), BigInteger.valueOf(-9),
                new AssetId(POLICY_A, NAME_A), BigInteger.ONE.shiftLeft(70)));
    ConwayApplyTxErr.ValueNotConserved mismatch =
        new ConwayApplyTxErr.ValueNotConserved(5, assets, 4, MultiAsset.EMPTY);

    LedgerTransactionProjection.Value consumed = LedgerApplyTxErrorProjection.consumed(mismatch);
    LedgerTransactionProjection.Value produced = LedgerApplyTxErrorProjection.produced(mismatch);
    LedgerTransactionProjection.Value collateral =
        LedgerApplyTxErrorProjection.collateral(new ConwayApplyTxErr.NonAdaCollateral(3, assets));

    assertEquals(5, consumed.lovelace());
    assertEquals(4, produced.lovelace());
    assertEquals(3, collateral.lovelace());
    assertEquals(2, consumed.assets().size());
    assertArrayEquals(POLICY_A, consumed.assets().getFirst().policyId());
    assertEquals(BigInteger.ONE.shiftLeft(70), consumed.assets().getFirst().quantity());
    assertArrayEquals(POLICY_B, consumed.assets().get(1).policyId());
    assertEquals(BigInteger.valueOf(-9), consumed.assets().get(1).quantity());
    assertEquals(consumed.assets(), collateral.assets());
  }

  @Test
  void projectsOffendingOutputsAndDefensivelyCopiesEveryArrayAndCollection() {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x33);
    MultiAsset assets =
        new MultiAsset(Map.of(new AssetId(POLICY_A, NAME_A), BigInteger.valueOf(7)));
    ConwayApplyTxErr.OutputTooBig.Output privateOutput =
        new ConwayApplyTxErr.OutputTooBig.Output(address, 2_000_000, assets);

    LedgerApplyTxErrorProjection.Output output = LedgerApplyTxErrorProjection.output(privateOutput);
    address[0] ^= 1;
    mutate(output.address());
    mutate(output.value().assets().getFirst().policyId());
    mutate(output.value().assets().getFirst().assetName());

    assertArrayEquals(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x33), output.address());
    assertArrayEquals(POLICY_A, output.value().assets().getFirst().policyId());
    assertEquals(2_000_000, output.value().lovelace());
    assertThrows(UnsupportedOperationException.class, () -> output.value().assets().clear());
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static void mutate(byte[] bytes) {
    bytes[0] ^= 1;
  }
}
