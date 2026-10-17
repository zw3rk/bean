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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborUnderflowException;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for {@code Z-MUXFRAME} ({@code IF-MUX-1}, {@code IF-MUX-3}):
 *
 * <ol>
 *   <li>{@link MuxChannel} fast-rejects oversized definite-length byte/text strings and arrays/maps
 *       on the header SDU without buffering up to {@code maxMessageBytes}, and marks the channel
 *       closed ({@code !isOpen()}) on any framing {@link MuxException}.
 *   <li>{@link MuxChannel} bounds the {@link CborReader} window in {@code attemptDecode} to {@code
 *       [readPos, frameEnd)}, rethrows internal underflow before {@code frameEnd}, and loops back
 *       to {@code advanceFrame} when {@code requireOneMoreFramedItem} extends the frame over bytes
 *       already buffered.
 * </ol>
 */
final class Regression_z_ingresscap_oversized_sdu_and_frame_slice {

  @Test
  void oversizedByteStringHeaderThrowsOnFirstNineByteSduWithoutBufferingFullCap() {
    int cap = 65_536; // 64 KiB
    // 9-byte CBOR header for a 10 MiB (0x00A00000 = 10_485_760) byte string (major 2, ai 27).
    byte[] sdu = {0x5B, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xA0, 0x00, 0x00};

    MuxChannel decodeChannel = new MuxChannel(null, 2, true, cap);
    decodeChannel.deliver(sdu, 0, sdu.length);
    assertThrows(
        MuxException.class,
        () -> decodeChannel.tryReceiveForTest(CborReader::readByteString),
        "oversized byte-string header must be rejected on the first 9-byte SDU");
    assertFalse(decodeChannel.isOpen(), "framing MuxException must mark channel closed");
    assertEquals(
        4096,
        decodeChannel.reassemblyCapacityForTest(),
        "backing buffer must not grow to 64 KiB before rejecting");

    MuxChannel itemChannel = new MuxChannel(null, 2, true, cap);
    itemChannel.deliver(sdu, 0, sdu.length);
    assertThrows(
        MuxException.class,
        itemChannel::tryReceiveItemForTest,
        "lenient item scan must also reject oversized byte-string header on the first 9-byte SDU");
    assertFalse(itemChannel.isOpen(), "lenient framing MuxException must mark channel closed");
  }

  @Test
  void framingErrorMarksChannelClosedOnFiveByteOverCapAndReservedAdditionalInfo() {
    // IF-MUX-1: 5-byte CBOR header `5a 00 10 00 00` (1 MiB byte string) on TxSubmission2 (cap
    // 721_424) must throw MuxException from timed receive() and leave !isOpen() so callers that
    // poll on MuxException while channel.isOpen() exit immediately instead of spinning.
    MuxChannel overCapChannel =
        new MuxChannel(
            null,
            MiniProtocolId.TX_SUBMISSION2.number(),
            true,
            MuxChannel.TX_SUBMISSION2_MAX_MESSAGE_BYTES);
    byte[] fiveByteOverCap = {0x5A, 0x00, 0x10, 0x00, 0x00};
    overCapChannel.deliver(fiveByteOverCap, 0, fiveByteOverCap.length);
    assertThrows(
        MuxException.class,
        () -> overCapChannel.receive(CborReader::readByteString, 1_000_000_000L));
    assertFalse(overCapChannel.isOpen(), "5-byte over-cap header must mark channel closed");

    // Reserved additional-info byte `0x1c` must also mark channel closed on framing failure.
    MuxChannel reservedAiChannel =
        new MuxChannel(
            null,
            MiniProtocolId.TX_SUBMISSION2.number(),
            true,
            MuxChannel.TX_SUBMISSION2_MAX_MESSAGE_BYTES);
    byte[] reservedAi = {0x1C};
    reservedAiChannel.deliver(reservedAi, 0, reservedAi.length);
    assertThrows(
        MuxException.class, () -> reservedAiChannel.receive(CborReader::readUInt, 1_000_000_000L));
    assertFalse(reservedAiChannel.isOpen(), "reserved additional-info 0x1c must close channel");
  }

  @Test
  void cumulativeStringOffsetExceedingCapThrowsOnHeaderBeforeBufferingPayload() {
    int cap = 65_536; // 64 KiB
    MuxChannel channel = new MuxChannel(null, 2, true, cap);
    // 2-element array: first element is a 40 KiB byte string (40_960 bytes), second element header
    // declares a 30 KiB byte string (30_720 bytes). Each element alone is <= 64 KiB, but together
    // they exceed the 64 KiB message limit.
    byte[] first = new byte[1 + 3 + 40_960];
    first[0] = (byte) 0x82; // array(2)
    first[1] = 0x59; // bytes(uint16)
    first[2] = (byte) (40_960 >>> 8);
    first[3] = (byte) (40_960 & 0xFF);
    channel.deliver(first, 0, first.length);
    assertFalse(channel.tryReceiveItemForTest());

    // Now deliver only the 3-byte header of the second 30 KiB byte string (0x59 0x78 0x00).
    byte[] secondHeader = {0x59, (byte) (30_720 >>> 8), (byte) (30_720 & 0xFF)};
    channel.deliver(secondHeader, 0, secondHeader.length);
    assertThrows(
        MuxException.class,
        channel::tryReceiveItemForTest,
        "second string header pushing total message past cap must throw immediately");
    assertFalse(channel.isOpen());
  }

  @Test
  void oversizedArrayAndMapHeadersThrowOnFirstNineByteSduWithoutBufferingFullCap() {
    int cap = 65_536; // 64 KiB
    // 9-byte CBOR header for a 10_485_760-element array (major 4, ai 27).
    byte[] arraySdu = {(byte) 0x9B, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xA0, 0x00, 0x00};
    MuxChannel arrayChannel = new MuxChannel(null, 2, true, cap);
    arrayChannel.deliver(arraySdu, 0, arraySdu.length);
    assertThrows(
        MuxException.class,
        arrayChannel::tryReceiveItemForTest,
        "oversized array header must be rejected on the first 9-byte SDU");
    assertFalse(arrayChannel.isOpen());

    // 5-byte CBOR header for a 40_000-pair map (major 5, ai 26 -> min 80_000 bytes > 64 KiB).
    byte[] mapSdu = {(byte) 0xBA, 0x00, 0x00, (byte) 0x9C, 0x40};
    MuxChannel mapChannel = new MuxChannel(null, 2, true, cap);
    mapChannel.deliver(mapSdu, 0, mapSdu.length);
    assertThrows(
        MuxException.class,
        mapChannel::tryReceiveItemForTest,
        "oversized map header must be rejected on the first SDU");
    assertFalse(mapChannel.isOpen());
  }

  @Test
  void attemptDecodeBoundsReaderToFrameEndRethrowsInternalUnderflowAndExtendsBufferedItems() {
    MuxChannel channel = new MuxChannel(null, 2, true, 65_536);
    // Message 1: [h'8201', 99] -> 82 42 82 01 18 63 (6 bytes; first element is a truncated inner
    // CBOR array [1, <missing>], followed by uint 99 so outer reader.position() < frameEnd).
    // Message 2: [1, 2] -> 82 01 02 (3 bytes).
    byte[] pipelined = {(byte) 0x82, 0x42, (byte) 0x82, 0x01, 0x18, 0x63, (byte) 0x82, 0x01, 0x02};
    channel.deliver(pipelined, 0, pipelined.length);

    assertThrows(
        CborUnderflowException.class,
        () ->
            channel.tryReceiveForTest(
                reader -> {
                  reader.readArrayHeader();
                  CborReader inner = new CborReader(reader.readByteString());
                  long len = inner.readArrayHeader();
                  for (long i = 0; i < len; i++) {
                    inner.readUInt();
                  }
                  return reader.readUInt();
                }),
        "underflow before frameEnd must be rethrown, not masked by extending into pipelined SDU");

    // IF-MUX-3: when a multi-top-level-item decoder consumes the first item (reaching frameEnd)
    // and reads a second top-level item that is ALREADY buffered in the same SDU, attemptDecode
    // must extend the frame and loop back to advanceFrame immediately without parking.
    MuxChannel multiItemChannel = new MuxChannel(null, 2, true, 65_536);
    byte[] twoTopLevelUints = {0x0A, 0x14}; // uint 10 followed by uint 20 in one SDU
    multiItemChannel.deliver(twoTopLevelUints, 0, twoTopLevelUints.length);
    long sum =
        multiItemChannel.receive(reader -> reader.readUInt() + reader.readUInt(), 1_000_000_000L);
    assertEquals(30L, sum, "second top-level item already in buf must decode without blocking");
  }
}
