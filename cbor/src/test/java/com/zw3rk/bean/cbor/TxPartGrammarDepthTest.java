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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * WS77 (WS75-REVIEW F1) — the walker reads sub-transactions only in a top-level body, as upstream
 * does, and no input can overflow the stack.
 *
 * <p>Upstream decodes {@code sub_transactions} (body key 23) only at the top level: cardano-ledger
 * {@code d93c6546} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:438-440} ({@code
 * 23 | STopTx <- sTxLevel}; {@code a8202cd7f3} {@code :430-432}). In a {@code sub_transaction_body}
 * the key falls through to {@code _ -> Nothing} ({@code d93c6546} {@code :471}), which {@code
 * decodeSparseKeyed} refuses with "Unknown field key" ({@code Decoding/Decoder.hs:1272-1273}). So
 * sub-transactions nest one level at most.
 *
 * <p>The walker used to follow key 23 at every level. A body nested 100 000 levels deep, {@code (a1
 * 17 81 81)ⁿ a1 00 9f ff} (400 KB, the WS75-REVIEW input), threw {@link StackOverflowError}: an
 * {@link Error}, past every {@code catch (RuntimeException)} on the follow and ingest paths. Each
 * case below runs on a platform thread with a 1 MiB stack, the Linux x86_64 default {@code
 * ThreadStackSize}, so the outcome does not depend on how warm the JIT is.
 */
final class TxPartGrammarDepthTest {

  private static final HexFormat HEX = HexFormat.of();

  /** The WS75-REVIEW depth: 400 KB of body, a warmed JVM's overflow on a 2 MiB stack. */
  private static final int DEPTH = 100_000;

  /** The platform-thread stack every case runs on: Linux x86_64's default, 1 MiB. */
  private static final long STACK_BYTES = 1L << 20;

  private static final String ADDR = "4401020304";
  private static final String COIN = "1a000f4240";
  private static final String MA = "a1581c" + "00".repeat(28) + "a1416101";
  private static final String INPUTS = "d9010281825820" + "11".repeat(32) + "00";
  private static final String FEE = "021a00030d40";

  /** {@code {23: [[ {23: [[ … {0: 9f ff} … ]] } ]]}}, {@code depth} levels of key 23. */
  static byte[] nestedBody(int depth) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(4 * depth + 4);
    for (int i = 0; i < depth; i++) {
      o.write(0xa1); // map(1)
      o.write(0x17); // key 23
      o.write(0x81); // [ sub_transaction ]
      o.write(0x81); // sub_transaction = [ body ]
    }
    o.writeBytes(HEX.parseHex("a1009fff")); // {0: 9f ff}: a 0x9f byte, so normalize walks it
    return o.toByteArray();
  }

  /** {@code [blockArm, [header {}, [body], [{}], {}, []]]}: the split runs before the header. */
  static byte[] block(int blockArm, byte[] body) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(body.length + 16);
    o.writeBytes(HEX.parseHex(String.format("82%02x85a081", blockArm)));
    o.writeBytes(body);
    o.writeBytes(HEX.parseHex("81a0a080"));
    return o.toByteArray();
  }

  private static byte[] hex(String... parts) {
    return HEX.parseHex(String.join("", parts));
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** What {@code call} threw on a 1 MiB platform-thread stack, or {@code null}. */
  private static Throwable onSmallStack(Runnable call) {
    Throwable[] thrown = {null};
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                call.run();
              } catch (Throwable e) {
                thrown[0] = e;
              }
            },
            "ws77-small-stack",
            STACK_BYTES);
    t.start();
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    return thrown[0];
  }

  /** Never an {@link Error}: a refusal is a {@link RuntimeException} the callers' guards catch. */
  private static Throwable noError(String entry, Runnable call) {
    Throwable thrown = onSmallStack(call);
    if (thrown instanceof Error error) {
      throw new AssertionError(entry + " threw " + error.getClass().getName(), error);
    }
    return thrown;
  }

  private static final byte[] DEEP = nestedBody(DEPTH);

  static Stream<Arguments> entryPoints() {
    byte[] armedDijkstra = block(8, DEEP);
    byte[] armedConway = block(7, DEEP);
    byte[] bodiesSegment = new byte[DEEP.length + 1];
    bodiesSegment[0] = (byte) 0x81;
    System.arraycopy(DEEP, 0, bodiesSegment, 1, DEEP.length);
    return Stream.of(
        Arguments.of(
            "read at 12", true, (Runnable) () -> TxPartGrammar.read(reader(DEEP), Part.BODY, 12)),
        Arguments.of(
            "check at 12", true, (Runnable) () -> TxPartGrammar.check(DEEP, Part.BODY, 12)),
        Arguments.of(
            "items at 12",
            true,
            (Runnable) () -> TxPartGrammar.items(bodiesSegment, Part.BODY, 12)),
        Arguments.of(
            "skipBodySegment at 12",
            true,
            (Runnable) () -> TxPartGrammar.skipBodySegment(reader(bodiesSegment), 0, 12)),
        Arguments.of(
            "skipEraBlock, Dijkstra arm",
            true,
            (Runnable) () -> TxPartGrammar.skipEraBlock(reader(armedDijkstra))),
        // Below 12 the walker does not read key 23 (Conway's decoder refuses the key itself).
        Arguments.of(
            "read at 9", false, (Runnable) () -> TxPartGrammar.read(reader(DEEP), Part.BODY, 9)),
        Arguments.of(
            "skipEraBlock, Conway arm",
            false,
            (Runnable) () -> TxPartGrammar.skipEraBlock(reader(armedConway))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("entryPoints")
  void theReviewersDeepBodyNeverOverflowsTheStack(String entry, boolean refused, Runnable call) {
    Throwable thrown = noError(entry, call);
    if (refused) {
      assertInstanceOf(TxPartGrammar.Refused.class, thrown, entry);
    } else {
      assertNull(thrown, entry);
    }
  }

  @Test
  void normalizeOfTheReviewersDeepBodyNeverOverflowsTheStack() {
    byte[][] out = {null};
    assertNull(noError("normalize", () -> out[0] = TxPartGrammar.normalize(DEEP, Part.BODY)));
    assertSame(DEEP, out[0], "no record to rewrite: the part itself");
  }

  @Test
  void aSubTransactionBodyMayNotCarrySubTransactions() {
    // {23: [[ {23: [[ {0: 9f ff} ]]} ]]}: key 23 inside a sub_transaction_body. Upstream: "Unknown
    // field key 23" (TxBody.hs:438-440, :471; Decoder.hs:1273).
    byte[] twoLevels = nestedBody(2);
    TxPartGrammar.Refused refused =
        assertThrows(
            TxPartGrammar.Refused.class, () -> TxPartGrammar.check(twoLevels, Part.BODY, 12));
    assertTrue(refused.getMessage().contains("key 23"), refused.getMessage());
    // One level is the most upstream allows, and it is read.
    assertDoesNotThrow(() -> TxPartGrammar.check(nestedBody(1), Part.BODY, 12));
  }

  /** A top-level Dijkstra body with one sub-transaction whose output value is {@code value}. */
  private static byte[] withSubTransaction(String value) {
    String subBody = "a2" + "00" + INPUTS + "01" + "81" + "82" + ADDR + value;
    String subTransaction = "83" + subBody + "a0" + "f6";
    return hex("a4", "00", INPUTS, "01", "81", "82", ADDR, COIN, FEE, "17", "81", subTransaction);
  }

  @Test
  void aTopLevelBodyStillReadsTheRecordsInItsSubTransactions() {
    byte[] ordinary = withSubTransaction("9f" + COIN + MA + "ff");
    byte[] headerFirst = withSubTransaction("9fff" + COIN + MA);
    assertDoesNotThrow(() -> TxPartGrammar.check(ordinary, Part.BODY, 12));
    assertThrows(
        TxPartGrammar.Refused.class, () -> TxPartGrammar.check(headerFirst, Part.BODY, 12));
    // normalize rewrites the record inside the sub-transaction, same length (98 02 for 9f … ff).
    byte[] normalized = TxPartGrammar.normalize(ordinary, Part.BODY);
    assertEquals(ordinary.length, normalized.length);
    assertArrayEquals(withSubTransaction("9802" + COIN + MA), normalized);
  }

  /**
   * Every other place the walker descends hands what lies below the record to {@link
   * CborReader#skipValue}, which is iterative (CBOR-DEPTH, {@code CborReader.java:417-421}). A
   * million-deep array in each such place is read without overflowing the stack.
   */
  static Stream<Arguments> deepUnderARecord() {
    // ends in an empty indefinite array: a 0x9f byte, so normalize walks instead of returning early
    String deep = "81".repeat(1_000_000) + "9fff";
    String anchor = "82" + deep + "5820" + "22".repeat(32);
    return Stream.of(
        Arguments.of(
            "output value coin", Part.BODY, "a1" + "01" + "81" + "82" + ADDR + "82" + deep + MA),
        Arguments.of(
            "certificate 18 anchor url",
            Part.BODY,
            "a1" + "04" + "81" + "8312" + "8200581c" + "33".repeat(28) + anchor),
        Arguments.of(
            "proposal gov action body",
            Part.BODY,
            // [2, withdrawals, null]: the deep item where a treasury action holds its withdrawals
            "a1" + "14" + "81" + "84" + COIN + ADDR + "8302" + deep + "f6" + anchor),
        Arguments.of(
            "redeemer data",
            Part.WITNESS_SET,
            "a1" + "05" + "81" + "84" + "00" + "00" + deep + "82" + "00" + "00"),
        Arguments.of("aux list metadata", Part.AUXILIARY_DATA, "82" + deep + "80"));
  }

  @Test
  void wireUint64ArmsDoNotAliasShelleyFamilyVersions() {
    // A uint64 arm narrows to int before the switch; arms >= 2^32 whose low 32 bits land in
    // 2..7 (or a negative long, i.e. >= 2^63) must decode as Dijkstra (12), not Shelley-family.
    assertEquals(
        12,
        TxPartGrammar.decoderVersionOfBlockArm((1L << 32) + 2L),
        "arm 2^32+2 must not alias Shelley version 2");
    assertEquals(
        12,
        TxPartGrammar.decoderVersionOfBlockArm((1L << 32) + 7L),
        "arm 2^32+7 must not alias Conway version 9");
    assertEquals(
        12, TxPartGrammar.decoderVersionOfBlockArm(-1L), "arm 2^64-1 must not alias version 2");
    assertEquals(2, TxPartGrammar.decoderVersionOfBlockArm(2L), "Shelley stays at version 2");
    assertEquals(9, TxPartGrammar.decoderVersionOfBlockArm(7L), "Conway stays at version 9");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("deepUnderARecord")
  void deepNestingUnderARecordIsSkippedIteratively(String where, Part part, String hexPart) {
    byte[] bytes = HEX.parseHex(hexPart);
    for (int version : List.of(9, 12)) {
      assertNull(
          noError(where + " at " + version, () -> TxPartGrammar.check(bytes, part, version)),
          where + " at " + version);
    }
    assertNull(noError(where + " normalize", () -> TxPartGrammar.normalize(bytes, part)), where);
  }
}
