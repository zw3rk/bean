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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.diagnostics.EtaDiagnostics;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class EtaContinueMainTest {

  @Test
  void foldsAContiguousHeaderThroughThePublishedDiagnosticsFacade() {
    EtaDiagnostics.NonceState seed = nonceState();
    byte[] previousHash = bytes(32, 0x31);
    byte[] headerHash = bytes(32, 0x42);
    byte[] vrfOutput = bytes(64, 0x53);
    EtaContinueMain.FoldProgress progress =
        new EtaContinueMain.FoldProgress(seed, previousHash, 10, 0);
    EtaContinueMain.HeaderContribution contribution =
        new EtaContinueMain.HeaderContribution(11, previousHash, headerHash, vrfOutput);

    EtaContinueMain.FoldProgress advanced =
        EtaContinueMain.applyContribution(progress, contribution, 100, 20);
    EtaDiagnostics.NonceState expected =
        EtaDiagnostics.applyBlock(seed, vrfOutput, previousHash, 11, 100, 20);

    assertArrayEquals(expected.candidate(), advanced.nonces().candidate());
    assertArrayEquals(expected.lastEpochBlock(), advanced.nonces().lastEpochBlock());
    assertArrayEquals(headerHash, advanced.lastHash());
    assertEquals(11, advanced.lastSlot());
    assertEquals(1, advanced.folded());
  }

  @Test
  void rejectsANonContiguousPeerSuffixBeforeFoldingIt() {
    EtaContinueMain.FoldProgress progress =
        new EtaContinueMain.FoldProgress(nonceState(), bytes(32, 0x11), 10, 0);
    EtaContinueMain.HeaderContribution contribution =
        new EtaContinueMain.HeaderContribution(
            11, bytes(32, 0x22), bytes(32, 0x33), bytes(64, 0x44));

    assertThrows(
        IllegalArgumentException.class,
        () -> EtaContinueMain.applyContribution(progress, contribution, 100, 20));
  }

  private static EtaDiagnostics.NonceState nonceState() {
    return new EtaDiagnostics.NonceState(
        bytes(32, 1), bytes(32, 2), bytes(32, 3), bytes(32, 4), bytes(32, 5));
  }

  private static byte[] bytes(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
