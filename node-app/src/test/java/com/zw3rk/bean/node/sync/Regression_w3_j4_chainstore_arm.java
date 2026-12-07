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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** AD74: {@code headerHashOf} refuses an era arm of 2^63 or more, which reads as a negative long. */
final class Regression_w3_j4_chainstore_arm {

  private static byte[] withArm(byte... armCbor) {
    byte[] out = new byte[1 + armCbor.length + 1];
    out[0] = (byte) 0x82; // [arm, eraBlock]
    System.arraycopy(armCbor, 0, out, 1, armCbor.length);
    out[out.length - 1] = (byte) 0x80;
    return out;
  }

  // AD74 (-): 2^63 and 2^64-1 and 9 are refused with the arity message.
  @Test
  void armsOutsideZeroToEightAreRefused() {
    byte[] two63 = {0x1b, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0};
    byte[] max64 = {0x1b, -1, -1, -1, -1, -1, -1, -1, -1};
    for (byte[] arm : new byte[][] {two63, max64, {0x09}}) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> ChainStore.headerHashOf(withArm(arm)));
      assertTrue(e.getMessage().contains("unexpected cardanoBlock era arm"), e.getMessage());
    }
  }

  // AD74 (+): arm 8 is within range, so the arity refusal is NOT what stops this stub block.
  @Test
  void anInRangeArmIsNotRefusedAsAnArityError() {
    try {
      ChainStore.headerHashOf(withArm((byte) 0x08));
    } catch (RuntimeException e) {
      assertFalse(String.valueOf(e.getMessage()).contains("unexpected cardanoBlock era arm"));
    }
  }
}
