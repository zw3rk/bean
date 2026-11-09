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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import org.junit.jupiter.api.Test;

/**
 * ZD184: the 0600 BLS secret-key envelope write discarded the transfer count of {@code
 * channel.write}: a short write left a truncated key, a zero write was silently accepted.
 */
final class Regression_zd184_bls_key_write_is_full {

  /** A channel that transfers at most {@code chunk} bytes per call. */
  private static final class Trickle implements WritableByteChannel {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final int chunk;

    Trickle(int chunk) {
      this.chunk = chunk;
    }

    @Override
    public int write(ByteBuffer src) {
      int n = Math.min(chunk, src.remaining());
      byte[] b = new byte[n];
      src.get(b);
      out.write(b, 0, n);
      return n;
    }

    @Override
    public boolean isOpen() {
      return true;
    }

    @Override
    public void close() {}
  }

  /** (+) a channel that takes one byte at a time still receives the whole envelope. */
  @Test
  void aShortWritingChannelIsDrained() throws IOException {
    byte[] envelope = "{\"type\":\"LeiosBlsKey\",\"cborHex\":\"5830aabbcc\"}".getBytes();
    Trickle ch = new Trickle(1);
    LeiosOperatorBlsKey.writeFully(ch, ByteBuffer.wrap(envelope));
    assertArrayEquals(envelope, ch.out.toByteArray());
  }

  /** (-) a channel that makes no progress is refused instead of accepted as written. */
  @Test
  void aZeroWriteIsRefused() {
    Trickle ch = new Trickle(0);
    assertThrows(
        IOException.class,
        () -> LeiosOperatorBlsKey.writeFully(ch, ByteBuffer.wrap(new byte[] {1, 2, 3})));
  }
}
