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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * AD109 (COUNT_FIRST): a closure reply whose tx count differs from the selected-index count used
 * to skip the byte-size check silently and be accepted by hash on its common prefix. Default-off:
 * admitted and counted. With {@code -Dcardano.bean.leios.closure-count.enforce} the reply is
 * convicted ({@code LeiosDemoLogic.hs:847-848}).
 */
final class Regression_w2in_ad109_closure_count_gate {

  private static final byte[] TX_A = filled(100, 0x11);
  private static final byte[] TX_B = filled(300, 0x22);
  private static final List<DemoLeiosFetch.TxRef> REFS =
      List.of(
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
          new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), TX_B.length));
  private static final DemoPoint POINT =
      new DemoPoint(7, new DemoLeiosFetch.Block(REFS).computeEbHash());

  @AfterEach
  void clearGate() {
    System.clearProperty(LeiosEbFollower.CLOSURE_COUNT_ENFORCE_PROPERTY);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void exactCountIsNeverCountedOrRefused() {
    // (+) in both modes
    long before = LeiosEbFollower.closureCountDisagreements();
    System.setProperty(LeiosEbFollower.CLOSURE_COUNT_ENFORCE_PROPERTY, "true");
    assertDoesNotThrow(
        () ->
            LeiosEbFollower.verifyBatchByteSize(
                POINT, new int[] {0, 1}, List.of(TX_A, TX_B), REFS));
    assertEquals(before, LeiosEbFollower.closureCountDisagreements());
  }

  @Test
  void gateOffAdmitsAnExtraTrailingTxAndCountsIt() {
    // AD109 default-off: unchanged admission, counter moves.
    long before = LeiosEbFollower.closureCountDisagreements();
    assertDoesNotThrow(
        () ->
            LeiosEbFollower.verifyBatchByteSize(
                POINT, new int[] {0, 1}, List.of(TX_A, TX_B, TX_B), REFS));
    assertEquals(before + 1, LeiosEbFollower.closureCountDisagreements());
  }

  @Test
  void gateOnConvictsAnExtraTrailingTx() {
    // AD109 (-) enabled: rejected with the reference's error; also counted.
    System.setProperty(LeiosEbFollower.CLOSURE_COUNT_ENFORCE_PROPERTY, "true");
    long before = LeiosEbFollower.closureCountDisagreements();
    LeiosEbFollower.EbBodyRejected refused =
        assertThrows(
            LeiosEbFollower.EbBodyRejected.class,
            () ->
                LeiosEbFollower.verifyBatchByteSize(
                    POINT, new int[] {0, 1}, List.of(TX_A, TX_B, TX_B), REFS));
    assertTrue(refused.getMessage().contains("length mismatch"), refused.getMessage());
    assertEquals(before + 1, LeiosEbFollower.closureCountDisagreements());
  }
}
