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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** {@link CborReader#skipValue()} over every shape it must walk past. */
final class CborSkipTest {

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** Skip one item, then read a trailing sentinel uint to confirm the position. */
  private static void skipThenExpectSentinel(byte[] payload) {
    byte[] sentinel = new CborWriter().writeUInt(0xABCD).toByteArray();
    byte[] combined = new byte[payload.length + sentinel.length];
    System.arraycopy(payload, 0, combined, 0, payload.length);
    System.arraycopy(sentinel, 0, combined, payload.length, sentinel.length);
    CborReader r = reader(combined);
    r.skipValue();
    assertEquals(0xABCDL, r.readUInt(), "skipValue left the cursor in the wrong place");
  }

  @Test
  void skipsScalars() {
    skipThenExpectSentinel(new CborWriter().writeUInt(1_000_000).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeInt(-1000).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeBytes(new byte[40]).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeText("hello").toByteArray());
    skipThenExpectSentinel(new CborWriter().writeBool(true).toByteArray());
    skipThenExpectSentinel(new CborWriter().writeNull().toByteArray());
  }

  @Test
  void skipsNestedContainers() {
    // [1, "x", {2: [3, 4]}]
    byte[] nested =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeText("x")
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeUInt(4)
            .toByteArray();
    skipThenExpectSentinel(nested);
  }

  @Test
  void skipsIndefiniteArrayAndTaggedItem() {
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(1)
            .writeUInt(2)
            .writeBreak()
            .toByteArray();
    skipThenExpectSentinel(indefinite);

    byte[] tagged = new CborWriter().writeCborInCbor(new byte[] {0x01}).toByteArray();
    skipThenExpectSentinel(tagged);
  }

  @Test
  void skipOnTruncatedItemThrows() {
    // Array claims 3 elements but only one follows.
    byte[] truncated = new CborWriter().writeArrayHeader(3).writeUInt(1).toByteArray();
    assertThrows(CborUnderflowException.class, () -> reader(truncated).skipValue());
  }

  @Test
  void skipsIndefiniteLengthMap() {
    byte[] indefMap =
        new CborWriter()
            .beginIndefiniteMap()
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .writeUInt(4)
            .writeBreak()
            .toByteArray();
    skipThenExpectSentinel(indefMap);
  }

  @Test
  void skipsTagWrappedContainers() {
    // tag(42) [1, 2, 3]
    byte[] tagged =
        new CborWriter()
            .writeTag(42)
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeUInt(2)
            .writeUInt(3)
            .toByteArray();
    skipThenExpectSentinel(tagged);

    // tag(1) "hello"
    byte[] taggedText = new CborWriter().writeTag(1).writeText("hello").toByteArray();
    skipThenExpectSentinel(taggedText);
  }

  @Test
  void skipsFloatValues() {
    // f16 1.0
    byte[] f16 = new byte[] {(byte) 0xF9, 0x3C, 0x00};
    skipThenExpectSentinel(f16);

    // f32 1.0
    byte[] f32 = new byte[] {(byte) 0xFA, 0x3F, (byte) 0x80, 0x00, 0x00};
    skipThenExpectSentinel(f32);

    // f64 1.0
    byte[] f64 = new byte[] {(byte) 0xFB, 0x3F, (byte) 0xF0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    skipThenExpectSentinel(f64);
  }

  @Test
  void skipsDeeplyNestedArray() {
    // 100 levels deep: [[[...[1]...]]]
    CborWriter w = new CborWriter();
    for (int i = 0; i < 100; i++) {
      w.writeArrayHeader(1);
    }
    w.writeUInt(1);
    skipThenExpectSentinel(w.toByteArray());
  }

  @Test
  void allowsDeepButBoundedNesting() {
    // 1000 levels — deeper than any real Cardano structure, but under the guard — still skips.
    CborWriter w = new CborWriter();
    for (int i = 0; i < 1000; i++) {
      w.writeArrayHeader(1);
    }
    w.writeUInt(1);
    skipThenExpectSentinel(w.toByteArray());
  }

  @Test
  void skipsIndefiniteLengthString() {
    // CBOR-5 reversed: indefinite-length strings ARE emitted on-chain (Preview slot 114401367),
    // so skipValue must accept and skip them — not reject a form a chain-following node must decode
    // (see Regression_cbor_indefinite_length_strings). 0x5F = indefinite byte string with one chunk
    // [0x01], 0xFF break; followed by a uint-1 sentinel that skipValue must land on.
    byte[] indefStr = new byte[] {(byte) 0x5F, 0x41, 0x01, (byte) 0xFF, 0x01};
    CborReader r = reader(indefStr);
    r.skipValue();
    assertEquals(1, r.readUInt(), "skipValue consumes exactly the indefinite string");
  }

  @Test
  void rejectsDefiniteCountWithHighBitSet() {
    // CBOR-2: a definite array count of 2^64-1 (0x9B FF*8) collides with the indefinite sentinel
    // and is absurd — readArrayHeader must reject it, not return -1 (indefinite).
    byte[] huge =
        new byte[] {
          (byte) 0x9B,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF,
          (byte) 0xFF
        };
    assertThrows(CborException.class, () -> reader(huge).readArrayHeader());
  }

  @Test
  void skipsDeeplyNestedWellFormedStructureWithoutRejecting() {
    // CBOR-DEPTH: a well-formed structure nested far deeper than the old recursive guard's 1024
    // cap — but well within a transaction — must skip cleanly, not be rejected. cardano-ledger
    // imposes no nesting limit (only maxTxSize bounds it), so rejecting deep-but-valid CBOR was a
    // reject-divergence that would wedge the node on a block carrying such a structure. 5 000 deep
    // (~5 KiB) is above the old 1024 cap and below the iterative skip's anti-runaway backstop.
    int depth = 5_000;
    byte[] payload = new byte[depth + 1];
    java.util.Arrays.fill(payload, 0, depth, (byte) 0x81); // array(1), repeated
    payload[depth] = 0x00; // innermost element: the integer 0
    skipThenExpectSentinel(payload); // skips all depth+1 bytes; no CborException, no StackOverflow
  }

  @Test
  void rejectsPathologicallyDeepNestingWithoutStackOverflow() {
    // ~200k single-element array headers (0x81): a few hundred KB — well under the mux's 16 MiB
    // message cap — that a naive recursive skip would StackOverflowError on. The depth guard must
    // throw a clean CborException (a protocol error → teardown), never an Error that escapes the
    // follower/server catch(RuntimeException) and kills the node (CBOR-1).
    byte[] bomb = new byte[200_000];
    java.util.Arrays.fill(bomb, (byte) 0x81); // array(1), repeated
    CborException ex = assertThrows(CborException.class, () -> reader(bomb).skipValue());
    assertTrue(ex.getMessage().contains("end of CBOR input"), ex.getMessage());
  }

  /** {@code depth} single-element arrays closed by the integer 0. Length is {@code depth + 1}. */
  private static byte[] nestedArray(int depth) {
    byte[] payload = new byte[depth + 1];
    java.util.Arrays.fill(payload, 0, depth, (byte) 0x81);
    payload[depth] = 0x00;
    return payload;
  }

  @Test
  void skipsWellFormedDeepNestingWithinTheInputLength() {
    // (a) 10_000 containers, one byte each, closed by a one-byte integer. The real preprod
    // script is 10_773 containers; this class must skip. The retired ~5_400 premise was wrong.
    skipThenExpectSentinel(nestedArray(10_000));

    // Deeper than the retired MAX_NESTING_DEPTH (90_112 + 1_100 + 3 + 2) and still one frame
    // per byte, so the item fits in its own bytes. A fixed cap rejects a well-formed item.
    assertDoesNotThrow(() -> skipThenExpectSentinel(nestedArray(100_000)));

    // (b) A truncated 0x81 chain has no closing byte. End of input, not a depth error, and not
    // an Error (OOM / StackOverflowError would fail this test as an uncaught Error).
    byte[] truncated = new byte[10_000];
    java.util.Arrays.fill(truncated, (byte) 0x81);
    CborReader truncReader = reader(truncated);
    CborException ex = assertThrows(CborException.class, () -> truncReader.skipValue());
    assertTrue(ex.getMessage().contains("end of CBOR input"), ex.getMessage());

    // (c) S-MED-01: the work stack gains at most one frame per input byte, so neither the depth
    // reached nor the slots allocated may pass the input length. Checked on the deep well-formed
    // item (the case the retired constant rejected) and on the truncated chain.
    byte[] deep = nestedArray(100_000);
    CborReader deepReader = reader(deep);
    deepReader.skipValue();
    assertTrue(
        deepReader.skipStackHighWaterForTest() <= deep.length,
        "high water " + deepReader.skipStackHighWaterForTest() + " exceeds " + deep.length);
    assertTrue(
        deepReader.skipStackCapacityForTest() <= deep.length,
        "allocated " + deepReader.skipStackCapacityForTest() + " exceeds " + deep.length);
    assertTrue(
        truncReader.skipStackHighWaterForTest() <= truncated.length,
        "high water " + truncReader.skipStackHighWaterForTest() + " exceeds " + truncated.length);
    assertTrue(
        truncReader.skipStackCapacityForTest() <= truncated.length,
        "allocated " + truncReader.skipStackCapacityForTest() + " exceeds " + truncated.length);
  }

  /**
   * A map pushes the value frame before it reads the key byte. Key-nested maps put the next map in
   * that key, so the pending value frame sits under the key's own children. Each chain is one item
   * that fills its buffer. Depth 50_000 is past the old recursive cap. The walk must skip, and the
   * stack high water must stay within the input length.
   */
  @Test
  void skipsMapChainsThatExactlyFillTheBuffer() {
    int depth = 50_000;
    assertArrayEquals(
        new byte[] {(byte) 0xA1, (byte) 0xA1, 0x00, 0x00, 0x00}, keyNestedDefiniteMaps(2));
    assertArrayEquals(
        new byte[] {(byte) 0xA1, 0x00, (byte) 0xA1, 0x00, 0x00}, valueNestedDefiniteMaps(2));
    assertArrayEquals(
        new byte[] {(byte) 0xBF, 0x00, (byte) 0xBF, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF},
        valueNestedIndefiniteMaps(2));

    assertExactFillSkips(keyNestedDefiniteMaps(depth));
    assertExactFillSkips(valueNestedDefiniteMaps(depth));
    assertExactFillSkips(valueNestedIndefiniteMaps(depth));
  }

  /** The payload is the whole buffer. Skipping it must consume every byte and stay in budget. */
  private static void assertExactFillSkips(byte[] payload) {
    CborReader exact = reader(payload);
    assertDoesNotThrow(exact::skipValue);
    assertEquals(payload.length, exact.position(), "skip stopped short of a one-item buffer");
    assertTrue(
        exact.skipStackHighWaterForTest() <= payload.length,
        "high water " + exact.skipStackHighWaterForTest() + " exceeds " + payload.length);
    assertTrue(
        exact.skipStackCapacityForTest() <= payload.length,
        "allocated " + exact.skipStackCapacityForTest() + " exceeds " + payload.length);
    skipThenExpectSentinel(payload);
  }

  /**
   * Key-nested one-pair maps: {@code A1} repeated {@code depth} times, then uint 0 repeated {@code
   * depth + 1} times. Length {@code 2 * depth + 1}.
   */
  private static byte[] keyNestedDefiniteMaps(int depth) {
    byte[] payload = new byte[2 * depth + 1];
    java.util.Arrays.fill(payload, 0, depth, (byte) 0xA1);
    return payload;
  }

  /**
   * Value-nested one-pair maps: {@code A1 00} repeated {@code depth} times, then a closing uint 0.
   * Length {@code 2 * depth + 1}.
   */
  private static byte[] valueNestedDefiniteMaps(int depth) {
    byte[] payload = new byte[2 * depth + 1];
    for (int i = 0; i < depth; i++) {
      payload[2 * i] = (byte) 0xA1;
    }
    return payload;
  }

  /**
   * Value-nested indefinite maps: {@code BF 00} repeated {@code depth} times, a closing uint 0,
   * then one {@code FF} per map. Length {@code 3 * depth + 1}.
   */
  private static byte[] valueNestedIndefiniteMaps(int depth) {
    byte[] payload = new byte[3 * depth + 1];
    for (int i = 0; i < depth; i++) {
      payload[2 * i] = (byte) 0xBF;
    }
    java.util.Arrays.fill(payload, 2 * depth + 1, payload.length, (byte) 0xFF);
    return payload;
  }
}
