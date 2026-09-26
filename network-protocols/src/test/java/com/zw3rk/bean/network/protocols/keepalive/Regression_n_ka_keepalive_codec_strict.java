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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * N-KA (2026-09-18 review, Low): {@link KeepAlive#decodeResponse} checked neither the arity nor
 * the cookie range, and both decoders narrowed the tag with {@code (int)}. ouroboros-network's
 * {@code codecKeepAlive} matches {@code (listLen, key)} exactly — {@code (2, 1)} for
 * MsgKeepAliveResponse — and reads the cookie with {@code decodeWord16}; anything else fails the
 * decode, which closes the bearer.
 *
 * <p>The arity gap is a framing leak, not only a laxity: a short {@code [1]} made the decoder read
 * the cookie out of the NEXT message's bytes, and a long {@code [1, 42, x]} left {@code x} behind
 * to be read as the next message.
 */
final class Regression_n_ka_keepalive_codec_strict {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex.replace(" ", ""))));
  }

  /** (+) A canonical MsgKeepAliveResponse [1, 42] decodes. */
  @Test
  void aWellFormedResponseDecodes() {
    assertEquals(42, KeepAlive.decodeResponse(reader("82 01 18 2a")));
  }

  /** (+) The largest word16 cookie decodes. */
  @Test
  void theLargestWord16CookieDecodes() {
    assertEquals(0xFFFF, KeepAlive.decodeResponse(reader("82 01 19 ffff")));
  }

  /** (−) [1] followed by another item: the cookie must not be taken from the next message. */
  @Test
  void aShortResponseDoesNotReadIntoTheNextMessage() {
    assertThrows(ProtocolException.class, () -> KeepAlive.decodeResponse(reader("81 01 18 2a")));
  }

  /** (−) [1, 42, 7]: a trailing element must not be left behind as the next message. */
  @Test
  void aLongResponseIsRejected() {
    assertThrows(ProtocolException.class, () -> KeepAlive.decodeResponse(reader("83 01 18 2a 07")));
  }

  /** (−) A cookie of 0x10000 is outside word16. */
  @Test
  void aCookieAboveWord16IsRejected() {
    assertThrows(
        ProtocolException.class, () -> KeepAlive.decodeResponse(reader("82 01 1a 00010000")));
  }

  /** (−) A cookie of 2^32 + 42 must not narrow to 42 and match the probe. */
  @Test
  void aCookieThatNarrowsToTheProbeIsRejected() {
    assertThrows(
        ProtocolException.class,
        () -> KeepAlive.decodeResponse(reader("82 01 1b 000000010000002a")));
  }

  /** (−) A request tag of 2^32 must not narrow to MsgKeepAlive (0). */
  @Test
  void aRequestTagThatNarrowsToZeroIsRejected() {
    assertThrows(
        ProtocolException.class,
        () -> KeepAlive.decodeRequest(reader("82 1b 0000000100000000 18 2a")));
  }

  /** (−) A request tag of 2^32 + 2 must not narrow to MsgDone (2). */
  @Test
  void aRequestTagThatNarrowsToDoneIsRejected() {
    assertThrows(
        ProtocolException.class, () -> KeepAlive.decodeRequest(reader("81 1b 0000000100000002")));
  }

  /** (+) The request side still decodes a probe and done. */
  @Test
  void wellFormedRequestsDecode() {
    assertEquals(
        new KeepAlive.Request.Probe(42), KeepAlive.decodeRequest(reader("82 00 18 2a")));
    assertInstanceOf(KeepAlive.Request.Done.class, KeepAlive.decodeRequest(reader("81 02")));
  }
}
