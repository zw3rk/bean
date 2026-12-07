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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

/** A {@link CborWriter#streaming} writer emits the bytes of the buffered one. */
final class CborWriterStreamingTest {

  private static void document(CborWriter w) {
    w.writeArrayHeader(4).writeText("magic").writeUInt(1L << 40);
    w.writeBytes(new byte[5_000]); // larger than the small buffers below: grows for one item
    w.writeMapHeader(300);
    for (int i = 0; i < 300; i++) {
      w.writeInt(-i).writeHexBytes("00ff").writeBool(i % 2 == 0);
    }
  }

  @Test
  void streamedBytesEqualBufferedBytesForEveryBufferSize() {
    CborWriter reference = new CborWriter();
    document(reference);
    for (int buffer : new int[] {1, 16, 100, 4_096, 1 << 20}) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      CborWriter w = CborWriter.streaming(out, buffer);
      document(w);
      w.flush();
      assertArrayEquals(reference.toByteArray(), out.toByteArray(), "buffer " + buffer);
    }
  }

  @Test
  void aStreamingWriterHasNoWholeDocument() {
    CborWriter w = CborWriter.streaming(new ByteArrayOutputStream(), 64);
    assertThrows(IllegalStateException.class, w::toByteArray);
  }
}
