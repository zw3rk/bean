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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** {@link CborReader#skipValue()} over every shape it must walk past. */
final class CborSkipTest {

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** Skip one item, then read a trailing sentinel uint to confirm the position. */
  private static void skipThenExpectSentinel(byte[] payload) {
    byte[] sentinel = new CborWriter().writeUInt(0xABCD).toByteArray();
    byte[] combined = new byte[payload.length + sentinel.length];
    System.arraycopy(payload, 0, combined, 0, payload.length);
    System.arraycopy(sentinel, 0, combined, payload.length, sentinel.length);
    CborReader r = reader(combined);
    r.skipValue();
    assertEquals(0xABCDL, r.readUInt(), "skipValue left the cursor in the wrong place");
  }

  @Test
  void skipsScalars() {
    skipThenExpectSentinel(new CborWriter().writeUInt(1_000_000).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeInt(-1000).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeBytes(new byte[40]).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeText("hello").toByteArray());
    skipThenExpectSentinel(new CborWriter().writeBool(true).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeNull().toByteArray());
  }

  @Test
  void skipsNestedContainers() {
    // [1, "x", {2: [3, 4]}]
    byte[] nested =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeText("x")
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    skipThenExpectSentinel(nested);
  }

  @Test
  void skipsIndefiniteArrayAndTaggedItem() {
    byte[] indefinite =
        new CborWriter().beginIndefiniteArray().writeUInt(1).writeUInt(2).writeBreak().toByteArray();
    skipThenExpectSentinel(indefinite);

    byte[] tagged = new CborWriter().writeCborInCbor(new byte[] {0x01}).toByteArray();
    skipThenExpectSentinel(tagged);
  }

  @Test
  void skipOnTruncatedItemThrows() {
    // Array claims 3 elements but only one follows.
    byte[] truncated = new CborWriter().writeArrayHeader(3).writeUInt(1).toByteArray();
    assertThrows(CborUnderflowException.class, () -> reader(truncated).skipValue());
  }
}
