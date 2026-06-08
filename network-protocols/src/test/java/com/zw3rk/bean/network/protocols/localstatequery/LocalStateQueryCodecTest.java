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
package com.zw3rk.bean.network.protocols.localstatequery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Golden wire bytes for the LocalStateQuery codec, pinning the message framing to
 * local-state-query.cddl (the {@code query}/{@code result} payloads are opaque here — exercised by
 * the per-query tests). State-machine tags: acquire 0 / acquired 1 / failure 2 / query 3 / result 4
 * / release 5 / reAcquire 6 / done 7, plus the tip variants acquire 8 / reAcquire 9.
 */
final class LocalStateQueryCodecTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void messageBytes() {
    assertArrayEquals(hex("81 08"), LocalStateQuery.acquireVolatileTip()); // [8]
    assertArrayEquals(hex("82 00 80"), LocalStateQuery.acquire(hex("80"))); // [0, []] (origin point)
    assertArrayEquals(hex("81 01"), LocalStateQuery.acquired()); // [1]
    assertArrayEquals(hex("82 02 01"), LocalStateQuery.failure(1)); // [2, 1] (pointNotOnChain)
    assertArrayEquals(hex("82 03 f6"), LocalStateQuery.query(hex("f6"))); // [3, null]
    assertArrayEquals(hex("82 04 80"), LocalStateQuery.result(hex("80"))); // [4, []]
    assertArrayEquals(hex("81 05"), LocalStateQuery.release()); // [5]
    assertArrayEquals(hex("82 06 80"), LocalStateQuery.reAcquire(hex("80"))); // [6, []]
    assertArrayEquals(hex("81 09"), LocalStateQuery.reAcquireVolatileTip()); // [9]
    assertArrayEquals(hex("81 07"), LocalStateQuery.done()); // [7]
  }

  @Test
  void decodesTipAndPointVariants() {
    // [8] -> Acquire(volatile tip): a null point.
    LocalStateQueryMessage tip = decode("81 08");
    assertInstanceOf(LocalStateQueryMessage.Acquire.class, tip);
    assertNull(((LocalStateQueryMessage.Acquire) tip).pointCbor());

    // [0, []] -> Acquire(origin point): the point bytes preserved.
    LocalStateQueryMessage at = decode("82 00 80");
    assertInstanceOf(LocalStateQueryMessage.Acquire.class, at);
    assertArrayEquals(hex("80"), ((LocalStateQueryMessage.Acquire) at).pointCbor());

    // [9] -> ReAcquire(volatile tip).
    assertNull(((LocalStateQueryMessage.ReAcquire) decode("81 09")).pointCbor());
  }

  @Test
  void decodesQueryReleaseDone() {
    assertArrayEquals(
        hex("f6"), ((LocalStateQueryMessage.Query) decode("82 03 f6")).queryCbor()); // [3, null]
    assertInstanceOf(LocalStateQueryMessage.Release.class, decode("81 05"));
    assertInstanceOf(LocalStateQueryMessage.Done.class, decode("81 07"));
    assertEquals(0, ((LocalStateQueryMessage.Failure) decode("82 02 00")).code()); // pointTooOld
  }

  private static LocalStateQueryMessage decode(String h) {
    return LocalStateQuery.decode(new CborReader(MemorySegment.ofArray(hex(h))));
  }
}
