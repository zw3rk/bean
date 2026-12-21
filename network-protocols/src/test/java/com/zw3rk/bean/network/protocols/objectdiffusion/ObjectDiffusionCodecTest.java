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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Golden wire vectors for ObjectDiffusion, taken from upstream {@code Codec.hs} (tags 0–5
 * only, H-3; indefinite lists, Word16 ack/req). Ids and objects are bare unsigned ints here.
 */
final class ObjectDiffusionCodecTest {

  private static final ObjectDiffusion.Codec<Long, Long> CODEC =
      new ObjectDiffusion.Codec<>((w, id) -> w.writeUInt(id), CborReader::readUInt, (w, o) -> w.writeUInt(o), CborReader::readUInt);

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = (byte) values[i];
    }
    return out;
  }

  private static ObjectDiffusion<Long, Long> decode(byte[] encoded) {
    return CODEC.decode(new CborReader(MemorySegment.ofArray(encoded)));
  }

  @Test
  void goldenEncodings() {
    assertArrayEquals(bytes(0x81, 0x00), CODEC.encode(new ObjectDiffusion.Init<>()));
    // [1, true, 3, 10]
    assertArrayEquals(
        bytes(0x84, 0x01, 0xF5, 0x03, 0x0A),
        CODEC.encode(new ObjectDiffusion.RequestObjectIds<>(true, 3, 10)));
    // [1, false, 0, 50]
    assertArrayEquals(
        bytes(0x84, 0x01, 0xF4, 0x00, 0x18, 0x32),
        CODEC.encode(new ObjectDiffusion.RequestObjectIds<>(false, 0, 50)));
    // [2, *7, *8] indefinite
    assertArrayEquals(
        bytes(0x82, 0x02, 0x9F, 0x07, 0x08, 0xFF),
        CODEC.encode(new ObjectDiffusion.ReplyObjectIds<>(List.of(7L, 8L))));
    // [3, *7]
    assertArrayEquals(
        bytes(0x82, 0x03, 0x9F, 0x07, 0xFF),
        CODEC.encode(new ObjectDiffusion.RequestObjects<>(List.of(7L))));
    // [4, *42]
    assertArrayEquals(
        bytes(0x82, 0x04, 0x9F, 0x18, 0x2A, 0xFF),
        CODEC.encode(new ObjectDiffusion.ReplyObjects<>(List.of(42L))));
    assertArrayEquals(bytes(0x81, 0x05), CODEC.encode(new ObjectDiffusion.Done<>()));
  }

  @Test
  void goldenDecodings() {
    assertTrue(decode(bytes(0x81, 0x00)) instanceof ObjectDiffusion.Init);
    assertEquals(
        new ObjectDiffusion.RequestObjectIds<>(true, 3, 10), decode(bytes(0x84, 0x01, 0xF5, 0x03, 0x0A)));
    assertEquals(
        new ObjectDiffusion.ReplyObjectIds<>(List.of(7L, 8L)),
        decode(bytes(0x82, 0x02, 0x9F, 0x07, 0x08, 0xFF)));
    // Empty non-blocking reply: indefinite list with only the break.
    assertEquals(
        new ObjectDiffusion.ReplyObjectIds<>(List.of()), decode(bytes(0x82, 0x02, 0x9F, 0xFF)));
    assertEquals(
        new ObjectDiffusion.RequestObjects<>(List.of(7L)), decode(bytes(0x82, 0x03, 0x9F, 0x07, 0xFF)));
    assertEquals(
        new ObjectDiffusion.ReplyObjects<>(List.of(42L)), decode(bytes(0x82, 0x04, 0x9F, 0x18, 0x2A, 0xFF)));
    assertTrue(decode(bytes(0x81, 0x05)) instanceof ObjectDiffusion.Done);
  }

  @Test
  void definiteListDecodesToo() {
    // Bean's lenient reader accepts a definite list where upstream only emits indefinite.
    assertEquals(
        new ObjectDiffusion.ReplyObjectIds<>(List.of(7L, 8L)),
        decode(bytes(0x82, 0x02, 0x82, 0x07, 0x08)));
  }

  @Test
  void malformedEncodingsRejected() {
    // Unknown tag 8.
    assertThrows(ProtocolException.class, () -> decode(bytes(0x81, 0x08)));
    // H-3: fabricated upstream-absent tags 6 (MsgServerIdle) and 7 (MsgAwaitReply) rejected.
    assertThrows(ProtocolException.class, () -> decode(bytes(0x81, 0x06)));
    assertThrows(ProtocolException.class, () -> decode(bytes(0x81, 0x07)));
    // MsgRequestObjectIds with wrong arity (3 instead of 4).
    assertThrows(ProtocolException.class, () -> decode(bytes(0x83, 0x01, 0xF5, 0x03)));
    // MsgInit with wrong arity.
    assertThrows(ProtocolException.class, () -> decode(bytes(0x82, 0x00, 0x00)));
    // ack out of Word16 range (70000 as uint32: 0x1A 0x00 0x01 0x11 0x70) — L-1 fixed vector.
    CborException word16 =
        assertThrows(
            CborException.class,
            () -> decode(bytes(0x84, 0x01, 0xF5, 0x1A, 0x00, 0x01, 0x11, 0x70, 0x0A)));
    assertTrue(
        word16.getMessage().contains("Word16"),
        "overflow must name Word16, got: " + word16.getMessage());
    // Truncated indefinite list (no break): reader underflows.
    assertThrows(RuntimeException.class, () -> decode(bytes(0x82, 0x02, 0x9F, 0x07)));
  }

  @Test
  void roundTripsAllMessages() {
    List<ObjectDiffusion<Long, Long>> messages =
        List.of(
            new ObjectDiffusion.Init<>(),
            new ObjectDiffusion.RequestObjectIds<>(false, 9, 50),
            new ObjectDiffusion.ReplyObjectIds<>(List.of()),
            new ObjectDiffusion.ReplyObjectIds<>(List.of(1L, 2L, 3L)),
            new ObjectDiffusion.RequestObjects<>(List.of()),
            new ObjectDiffusion.ReplyObjects<>(List.of(100L, 200L)),
            new ObjectDiffusion.Done<>());
    for (ObjectDiffusion<Long, Long> message : messages) {
      assertEquals(message, decode(CODEC.encode(message)), "round-trip failed for " + message);
    }
  }
}
