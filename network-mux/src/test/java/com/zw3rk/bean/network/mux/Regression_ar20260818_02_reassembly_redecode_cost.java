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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-02 (2026-08-18 full-codebase adversarial review) — <b>inbound reassembly must
 * cost O(buffered bytes), not O(buffered bytes²).</b>
 *
 * <p>Every delivered SDU wakes the channel consumer. Before this fix the consumer re-ran the whole
 * CBOR decode ({@code receive}) or the whole recursive item scan ({@code receiveItem}) over the
 * <em>entire</em> buffered prefix and threw all of that progress away on {@code
 * CborUnderflowException} — there was no incremental decode state. So a peer trickling one
 * well-formed-but-incomplete message paid us O(prefix) CPU per SDU: total O(B²) for B buffered
 * bytes, with B up to 462 kB (ChainSync), 23 MB (BlockFetch) or 16 MiB (Leios / N2C). The ingress
 * cap bounds the memory, not the CPU. It is entirely unauthenticated — a peer needs only a mux
 * connection — and the wide-definite-array shape below keeps CBOR nesting at depth 1, so the
 * scanner's depth guard never applies.
 *
 * <p>These tests assert the BOUND, never a duration: reassembly is driven one SDU at a time through
 * the non-blocking step {@code receive} runs on each wakeup, and we count how much decode/scan work
 * that step performs. Timings would be meaningless on a loaded machine; invocation counts are exact.
 */
final class Regression_ar20260818_02_reassembly_redecode_cost {

  /** Items in the trickled message. Small enough to stay fast, large enough that n² ≫ n. */
  private static final int ITEMS = 400;

  /**
   * A well-formed CBOR message the attack shape produces: a definite-length array of {@code n}
   * one-byte unsigned integers. Depth 1 throughout — the nesting guard is irrelevant — and every
   * additional byte extends a valid-but-incomplete prefix, which is precisely what made each wakeup
   * rescan everything buffered so far.
   */
  private static byte[] wideArray(int n) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x99); // array(uint16 length)
    out.write((n >>> 8) & 0xFF);
    out.write(n & 0xFF);
    for (int i = 0; i < n; i++) {
      out.write(i % 24); // a one-byte uint (major 0, ai < 24)
    }
    return out.toByteArray();
  }

  /** A channel with no bearer: these tests only exercise {@link MuxChannel#deliver} + reassembly. */
  private static MuxChannel channel() {
    return new MuxChannel(null, 2, true, MuxChannel.MAX_MESSAGE_BYTES); // 2 = ChainSync
  }

  /**
   * The {@code receive} path: the CBOR decoder must be invoked once for the message, not once per
   * arriving SDU. With one item per SDU the old behaviour was {@code ITEMS + 1} full decodes of an
   * ever-longer prefix — the quadratic.
   */
  @Test
  void trickledMessageDecodesOnceNotOncePerSdu() {
    byte[] message = wideArray(ITEMS);
    MuxChannel channel = channel();
    int[] decodeCalls = {0};

    // Count decoder entries, and read the array faithfully so a successful decode is a real one.
    var decoder =
        (com.zw3rk.bean.cbor.CborDecoder<Integer>)
            reader -> {
              decodeCalls[0]++;
              long n = reader.readArrayHeader();
              int sum = 0;
              for (long i = 0; i < n; i++) {
                sum += (int) reader.readUInt();
              }
              return sum;
            };

    // Deliver one byte at a time — the trickle — attempting the reassembly step after each, exactly
    // as the ingress signal makes receive() do.
    for (int i = 0; i < message.length - 1; i++) {
      channel.deliver(message, i, 1);
      assertFalse(
          channel.tryReceiveForTest(decoder),
          "byte " + i + " of " + message.length + " cannot complete the message");
    }
    channel.deliver(message, message.length - 1, 1);
    assertTrue(channel.tryReceiveForTest(decoder), "the final byte completes the message");

    assertEquals(
        1,
        decodeCalls[0],
        "the CBOR decoder must run once for the message, not once per delivered SDU"
            + " (O(n) reassembly, not O(n²))");
  }

  /**
   * The lenient {@code receiveItem} path (Leios EB fetch, up to 16 MiB per item) has the same shape:
   * {@code cborItemLength} rescanned the whole prefix on every wakeup. Counting item heads parsed
   * measures that work directly — it must stay linear in the message, not quadratic.
   */
  @Test
  void trickledItemIsFramedInLinearWork() {
    byte[] message = wideArray(ITEMS);
    MuxChannel channel = channel();

    for (int i = 0; i < message.length - 1; i++) {
      channel.deliver(message, i, 1);
      assertFalse(channel.tryReceiveItemForTest(), "byte " + i + " cannot complete the item");
    }
    channel.deliver(message, message.length - 1, 1);
    assertTrue(channel.tryReceiveItemForTest(), "the final byte completes the item");

    // The message has ITEMS + 1 heads (the array plus its elements). Framing keeps its progress, so
    // each head is parsed once, plus at most one re-parse of the head the scan is currently parked
    // on per arrival. 4x that is generous headroom; the quadratic is ~n²/2 ≈ 80 000 for n = 400.
    long heads = channel.cborHeadsScannedForTest();
    assertTrue(
        heads <= 4L * (message.length + 1),
        "framing must be linear in the message: parsed "
            + heads
            + " item heads for "
            + message.length
            + " bytes (bound "
            + 4L * (message.length + 1)
            + "); a full rescan per SDU is ~n²/2");
  }

  /**
   * The framing gate must not narrow what a decoder may read: a decoder whose message spans MORE
   * than one top-level CBOR item still gets all of it. Framing extends by one further item on the
   * decoder's underflow, keeping its progress, so this stays linear too.
   */
  @Test
  void aDecoderSpanningTwoTopLevelItemsStillGetsBoth() {
    byte[] first = wideArray(4);
    byte[] second = wideArray(6);
    byte[] wire = new byte[first.length + second.length];
    System.arraycopy(first, 0, wire, 0, first.length);
    System.arraycopy(second, 0, wire, first.length, second.length);

    MuxChannel channel = channel();
    int[] decodeCalls = {0};
    var twoArrays =
        (com.zw3rk.bean.cbor.CborDecoder<Long>)
            reader -> {
              decodeCalls[0]++;
              long total = 0;
              for (int item = 0; item < 2; item++) {
                long n = reader.readArrayHeader();
                total += n;
                for (long i = 0; i < n; i++) {
                  reader.readUInt();
                }
              }
              return total;
            };

    for (int i = 0; i < wire.length - 1; i++) {
      channel.deliver(wire, i, 1);
      assertFalse(channel.tryReceiveForTest(twoArrays), "byte " + i + " cannot complete both items");
    }
    channel.deliver(wire, wire.length - 1, 1);
    assertTrue(channel.tryReceiveForTest(twoArrays), "the final byte completes the second item");

    // Two decode entries at most: one when the first item completed (underflow → extend the frame),
    // one when the second did. NOT one per delivered SDU.
    assertTrue(
        decodeCalls[0] <= 2,
        "a two-item message costs at most one decode per item, not one per SDU (was "
            + decodeCalls[0]
            + ")");
  }

  /**
   * The framer replaced a recursive scanner, so it must accept exactly the same lenient grammar —
   * indefinite arrays / maps / chunked strings, tags, nesting, empty containers, non-canonical
   * integer widths — and must find the same item boundary when the bytes arrive one at a time.
   */
  @Test
  void framesEveryShapeTheRecursiveScannerAccepted() {
    byte[][] shapes = {
      {(byte) 0x9F, 0x01, 0x02, (byte) 0xFF}, // indefinite array [1, 2]
      {(byte) 0xBF, 0x01, 0x02, (byte) 0xFF}, // indefinite map {1: 2}
      {(byte) 0xBF, 0x01, (byte) 0x82, 0x02, 0x03, 0x04, 0x05, (byte) 0xFF}, // indef map, 2 pairs
      {(byte) 0x5F, 0x42, (byte) 0xAA, (byte) 0xBB, 0x41, (byte) 0xCC, (byte) 0xFF}, // chunked bytes
      {(byte) 0xC1, 0x1A, 0x12, 0x34, 0x56, 0x78}, // tag 1 over a uint32
      {(byte) 0xA1, 0x01, (byte) 0x82, 0x02, 0x03}, // {1: [2, 3]}
      {(byte) 0x80}, // []
      {(byte) 0xA0}, // {}
      {0x19, 0x00, 0x07}, // non-canonical uint16 for 7
      {0x43, 0x01, 0x02, 0x03}, // bytes(3)
    };

    for (byte[] shape : shapes) {
      MuxChannel channel = channel();
      for (int i = 0; i < shape.length - 1; i++) {
        channel.deliver(shape, i, 1);
        assertFalse(
            channel.tryReceiveItemForTest(),
            "byte " + i + " of " + java.util.HexFormat.of().formatHex(shape) + " is incomplete");
      }
      channel.deliver(shape, shape.length - 1, 1);
      assertTrue(
          channel.tryReceiveItemForTest(),
          java.util.HexFormat.of().formatHex(shape) + " must frame on its last byte");
      assertFalse(
          channel.tryReceiveItemForTest(),
          java.util.HexFormat.of().formatHex(shape) + " must leave no trailing bytes");
    }
  }

  /** …and it must still reject exactly what the recursive scanner rejected. */
  @Test
  void stillRejectsTheShapesTheRecursiveScannerRefused() {
    byte[][] refused = {
      {0x1C}, // reserved additional-info 28
      {(byte) 0xFF}, // a bare break
      {0x5B, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0}, // byte string of 2^63 — unsatisfiable
      {(byte) 0x9B, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0}, // array of 2^63 items — unsatisfiable
    };
    for (byte[] bytes : refused) {
      MuxChannel channel = channel();
      channel.deliver(bytes, 0, bytes.length);
      org.junit.jupiter.api.Assertions.assertThrows(
          MuxException.class,
          channel::tryReceiveItemForTest,
          java.util.HexFormat.of().formatHex(bytes) + " must be refused, not parked");
    }
  }

  /** Reassembly must stay correct when several complete messages arrive inside one SDU. */
  @Test
  void severalMessagesInOneSduAreEachDecoded() {
    byte[] a = wideArray(3);
    byte[] b = wideArray(5);
    byte[] both = new byte[a.length + b.length];
    System.arraycopy(a, 0, both, 0, a.length);
    System.arraycopy(b, 0, both, a.length, b.length);

    MuxChannel channel = channel();
    channel.deliver(both, 0, both.length);

    var lengths =
        (com.zw3rk.bean.cbor.CborDecoder<Long>)
            reader -> {
              long n = reader.readArrayHeader();
              for (long i = 0; i < n; i++) {
                reader.readUInt();
              }
              return n;
            };
    assertEquals(3L, channel.receive(lengths), "first message");
    assertEquals(5L, channel.receive(lengths), "second message, from the same SDU");
  }
}
