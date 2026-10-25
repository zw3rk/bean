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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * T26: {@code readRelay} rejects a {@code uint64} relay tag outside {@code 0..2} instead of
 * narrowing it to {@code int} — a corrupt tag like {@code 1L << 32} must not alias {@code 0}.
 */
final class Regression_t26_relay_tag_not_narrowed {

  private static Object readRelay(byte[] cbor) throws Exception {
    Method m = LedgerStateCheckpointCodec.class.getDeclaredMethod("readRelay", CborReader.class);
    m.setAccessible(true);
    try {
      return m.invoke(null, new CborReader(MemorySegment.ofArray(cbor)));
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
  }

  @Test
  void tagOneShifted32DoesNotAliasSingleHost() {
    // relay = [tag = 1<<32]: array(1) then uint 0x0000000100000000.
    byte[] corrupt = {(byte) 0x81, (byte) 0x1B, 0, 0, 0, 1, 0, 0, 0, 0};
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> readRelay(corrupt));
    assertEquals("unknown relay tag: 4294967296", rejected.getMessage());
  }

  @Test
  void validTagsStillDecode() {
    // relay = [0, h'01020304', 8080]: single-host address.
    byte[] singleHost = {(byte) 0x83, 0x00, 0x44, 0x01, 0x02, 0x03, 0x04, 0x19, 0x1F, (byte) 0x90};
    Object relay = assertDoesNotThrow(() -> readRelay(singleHost));
    assertInstanceOf(Relay.Address.class, relay);
  }
}
