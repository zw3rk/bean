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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * NET23-3: {@code LocalStateQuery.decode} validates the message tag as an unsigned 64-bit value (a
 * tag like {@code 1L << 32} truncated to {@code 0} under the old {@code (int) tag} cast and decoded
 * as the wrong message) and rejects out-of-range {@code Failure} reasons.
 */
final class Regression_net23_3_local_state_query_unsigned_tag_and_failure_bounds {

  private static LocalStateQueryMessage decode(byte[] bytes) {
    return LocalStateQuery.decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  private static byte[] pointFixture() {
    return new CborWriter().writeUInt(7).toByteArray();
  }

  /**
   * HC21: an acquire's point must be a well-formed point ({@code [slot, 32-byte hash]}); the codec
   * rejects anything else as upstream's {@code decodePoint} does, so the opaque fixture above no
   * longer serves for tags 0 and 6.
   */
  private static byte[] acquirePointFixture() {
    return new CborWriter().writeArrayHeader(2).writeUInt(7).writeBytes(new byte[32]).toByteArray();
  }

  @Test
  void upper32BitTagDoesNotTruncateToZero() {
    // 1L << 32 truncated to int 0 (Acquire) before the fix.
    byte[] tag = new CborWriter().writeArrayHeader(2).writeUInt(1L << 32).toByteArray();
    assertThrows(ProtocolException.class, () -> decode(tag));
  }

  @Test
  void outOfRangeFailureReasonsAreRejected() {
    byte[] reason2 = new CborWriter().writeArrayHeader(2).writeUInt(2).writeUInt(2).toByteArray();
    assertThrows(ProtocolException.class, () -> decode(reason2));
    // 1L << 32 truncated to int 0 (a valid reason) before the fix.
    byte[] reasonBig =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeUInt(1L << 32).toByteArray();
    assertThrows(ProtocolException.class, () -> decode(reasonBig));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11})
  void everyValidTagDecodes(long tag) {
    byte[] bytes =
        switch ((int) tag) {
          case 0 -> LocalStateQuery.acquire(acquirePointFixture());
          case 1 -> LocalStateQuery.acquired();
          case 2 -> LocalStateQuery.failure(0);
          case 3 -> LocalStateQuery.query(pointFixture());
          case 4 -> LocalStateQuery.result(pointFixture());
          case 5 -> LocalStateQuery.release();
          case 6 -> LocalStateQuery.reAcquire(acquirePointFixture());
          case 7 -> LocalStateQuery.done();
          case 8 -> LocalStateQuery.acquireVolatileTip();
          case 9 -> LocalStateQuery.reAcquireVolatileTip();
          case 10 -> LocalStateQuery.acquireImmutableTip();
          case 11 -> LocalStateQuery.reAcquireImmutableTip();
          default -> throw new AssertionError(tag);
        };
    LocalStateQueryMessage back = decode(bytes);
    Class<? extends LocalStateQueryMessage> expected =
        switch ((int) tag) {
          case 0 -> LocalStateQueryMessage.Acquire.class;
          case 1 -> LocalStateQueryMessage.Acquired.class;
          case 2 -> LocalStateQueryMessage.Failure.class;
          case 3 -> LocalStateQueryMessage.Query.class;
          case 4 -> LocalStateQueryMessage.Result.class;
          case 5 -> LocalStateQueryMessage.Release.class;
          case 6 -> LocalStateQueryMessage.ReAcquire.class;
          case 7 -> LocalStateQueryMessage.Done.class;
          case 8 -> LocalStateQueryMessage.Acquire.class;
          case 9 -> LocalStateQueryMessage.ReAcquire.class;
          case 10 -> LocalStateQueryMessage.Acquire.class;
          case 11 -> LocalStateQueryMessage.ReAcquire.class;
          default -> throw new AssertionError(tag);
        };
    assertInstanceOf(expected, back);
  }

  @Test
  void bothValidFailureReasonsDecode() {
    assertInstanceOf(LocalStateQueryMessage.Failure.class, decode(LocalStateQuery.failure(0)));
    assertInstanceOf(LocalStateQueryMessage.Failure.class, decode(LocalStateQuery.failure(1)));
  }

  @Test
  void tagsAbove11AreRejected() {
    byte[] tag12 = new CborWriter().writeArrayHeader(1).writeUInt(12).toByteArray();
    assertThrows(ProtocolException.class, () -> decode(tag12));
  }
}
