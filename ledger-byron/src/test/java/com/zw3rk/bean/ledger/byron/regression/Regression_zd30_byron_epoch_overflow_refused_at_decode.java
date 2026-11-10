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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import org.junit.jupiter.api.Test;

/**
 * ZD30: an epoch whose flattened slot overflows a long used to decode and then throw an unchecked
 * {@code ArithmeticException} from {@code absoluteSlot}, wedging a whole parallel batch decode.
 * Decode now refuses it as an {@link IllegalArgumentException} (a decode error refuses the block).
 * The real chain ends at epoch 207. DECODER change.
 */
final class Regression_zd30_byron_epoch_overflow_refused_at_decode {

  private static byte[] main(long epoch) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(3);
    w.writeArrayHeader(5).writeUInt(1).writeBytes(new byte[32]).writeBytes(new byte[32]);
    w.writeArrayHeader(4);
    w.writeArrayHeader(2).writeUInt(epoch).writeUInt(5);
    w.writeBytes(new byte[64]);
    w.writeArrayHeader(1).writeUInt(1);
    w.writeBytes(new byte[64]);
    w.writeArrayHeader(4);
    w.writeArrayHeader(3).writeUInt(0).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(2).writeText("x").writeUInt(0);
    w.writeMapHeader(0).writeBytes(new byte[32]);
    w.writeArrayHeader(0).writeArrayHeader(0);
    return w.toByteArray();
  }

  /** (+) A realistic and the largest accepted epoch decode and flatten without overflow. */
  @Test
  void realisticAndMaximalEpochsDecode() {
    assertEquals(43_205L, ByronBlock.decode(main(2)).absoluteSlot(21_600));
    ByronBlock top = ByronBlock.decode(main(ByronBlock.MAX_EPOCH));
    top.absoluteSlot(21_600); // must not throw
  }

  /** (-) A hostile epoch is refused at decode, not at the later flattening. */
  @Test
  void aHostileEpochIsRefusedAtDecode() {
    for (long epoch : new long[] {1L << 62, ByronBlock.MAX_EPOCH + 1, Long.MAX_VALUE}) {
      assertThrows(
          IllegalArgumentException.class, () -> ByronBlock.decode(main(epoch)), "" + epoch);
    }
  }

  /** (-) One hostile block does not take its batch down: the others decode, it alone fails. */
  @Test
  void aMixedBatchDecodesTheGoodBlocksAndFailsOnlyTheBadOne() {
    var blocks = java.util.List.of(main(1), main(1L << 62), main(2));
    long failed =
        blocks.parallelStream()
            .filter(
                b -> {
                  try {
                    ByronBlock.decode(b);
                    return false;
                  } catch (IllegalArgumentException e) {
                    return true;
                  }
                })
            .count();
    assertEquals(1, failed);
  }
}
