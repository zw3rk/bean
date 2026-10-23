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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code NET9-1}: {@link Mux#readSdu} accepted inbound 0-length SDU headers,
 * whereas ouroboros-network rejects {@code mhLength == 0} as an {@code SDUDecodeError} ("short
 * SDU").
 */
final class Regression_net9_1_mux_rejects_zero_length_sdu {

  private static MuxBearer bearerOf(byte[] stream) {
    return new MuxBearer() {
      private int pos = 0;

      @Override
      public void readFully(byte[] dst, int off, int len) {
        if (len == 0) {
          return;
        }
        if (pos + len > stream.length) {
          throw new MuxException("test stream exhausted");
        }
        System.arraycopy(stream, pos, dst, off, len);
        pos += len;
      }

      @Override
      public void writeFully(byte[] src, int off, int len) {}

      @Override
      public void close() {}
    };
  }

  private static void readSdu(Mux mux, byte[] header) throws Exception {
    Method m = Mux.class.getDeclaredMethod("readSdu", byte[].class);
    m.setAccessible(true);
    try {
      m.invoke(mux, (Object) header);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      throw new AssertionError(cause);
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  @Test
  void zeroLengthSduIsRejectedAsShortSdu() throws Exception {
    // (-) pre-fix readSdu returned an empty payload SDU without complaint; (+) it throws.
    byte[] header = new SduHeader(0, MiniProtocolId.CHAIN_SYNC.number(), false, 0).encode();
    Mux mux = new Mux(bearerOf(header));
    MuxException e = assertThrows(MuxException.class, () -> readSdu(mux, new byte[8]));
    assertTrue(e.getMessage().contains("short SDU"), "message names the short SDU: " + e);
    mux.close();
  }

  @Test
  void nonEmptySduStillReads() throws Exception {
    // (+) valid behaviour on both sides of the fix: a 1-byte SDU is admitted.
    byte[] header = new SduHeader(0, MiniProtocolId.CHAIN_SYNC.number(), false, 1).encode();
    Mux mux = new Mux(bearerOf(concat(header, new byte[] {0x42})));
    readSdu(mux, new byte[8]);
    mux.close();
  }
}
