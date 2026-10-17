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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * W42-2: {@code MsgLeiosBlockTxs} is {@code [4, [* #6.24(bytes)]]}.
 *
 * <p>Oracle: ouroboros-consensus {@code 840e789b1cd112e161820a20d30d4546f30e6209}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestFetch.hs:319-323} (definite {@code
 * [4, list]}) and {@code :364-380} (definite or indefinite, count checked before any tx), and
 * {@code LeiosDemoTypes.hs} {@code encodeLeiosTx} ({@code #6.24(bytes)}). The decoder cases are the
 * port of {@code test/consensus-test/Test/LeiosDemoTypes.hs} {@code
 * prop_decodeBlockTxsChecksCount}. Blueprint {@code 0460c5a6} {@code messages.cddl} names the same
 * shape: {@code msgLeiosBlockTxs = [4, tx_list]}, {@code leios_tx = #6.24(bytes)}.
 */
final class DemoLeiosFetchW42BlockTxsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final int MAX = 17_142;

  @Test
  void oneTransactionMatchesTheConsensusEncoder() {
    assertEquals(MAX, WireGeneration.W42.maxTxsPerEb());
    byte[] empty =
        new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(new byte[0]))
            .encode(WireGeneration.W42);
    assertEquals("820481d81840", HEX.formatHex(empty));
    byte[] one =
        new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(new byte[] {0x01}))
            .encode(WireGeneration.W42);
    assertEquals("820481d8184101", HEX.formatHex(one));
    DemoLeiosFetch.BlockTxs decoded =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(one, WireGeneration.W42);
    assertNull(decoded.point());
    assertTrue(decoded.bitmaps().isEmpty());
    assertArrayEquals(new byte[] {0x01}, decoded.txs().get(0));
  }

  @Test
  void anIndefiniteListRoundTripsTheInnerBytes() {
    byte[] msg = message(true, -1, List.of(new byte[] {9, 8}, new byte[] {7}));
    DemoLeiosFetch.BlockTxs decoded =
        (DemoLeiosFetch.BlockTxs) DemoLeiosFetch.decode(msg, WireGeneration.W42);
    assertArrayEquals(new byte[] {9, 8}, decoded.txs().get(0));
    assertArrayEquals(new byte[] {7}, decoded.txs().get(1));
  }

  @Test
  void theCountCheckMatchesThePortedProperty() {
    assertNull(failure(message(true, 1, List.of(new byte[0]))));
    assertNull(failure(message(true, MAX, emptyTxs(MAX))));
    assertNull(failure(message(true, -1, emptyTxs(MAX))));
    assertTrue(failure(headerOnly(1L << 40)).contains("1099511627776"));
    assertTrue(failure(headerOnly(1L << 40)).contains("exceeds"));
    assertTrue(failure(message(true, MAX + 1, List.of())).contains("exceeds"));
    assertTrue(failure(message(true, -1, emptyTxs(MAX + 1))).contains("exceeds"));
  }

  @Test
  void aPlainByteStringIsNotALeiosTx() {
    byte[] msg = message(false, 1, List.of(new byte[] {1}));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(msg, WireGeneration.W42));
    assertTrue(e.getMessage().contains("tag"), e.getMessage());
  }

  @Test
  void aW41ReplyIsRefusedUnderW42AndTheLogNamesThePeer() {
    DemoLeiosFetch.BlockTxs w41 =
        new DemoLeiosFetch.BlockTxs(
            new DemoPoint(9, new byte[32]),
            List.of(new DemoLeiosFetch.ChunkBitmap(0, 0x8000_0000_0000_0000L)),
            List.of(new byte[] {1, 2}));
    byte[] asW41 = w41.encode(WireGeneration.W41);
    byte[] asW42 = w41.encode(WireGeneration.W42);
    assertTrue(asW41[0] == (byte) 0x84);
    assertTrue(asW42[0] == (byte) 0x82);
    IllegalStateException onW42 =
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(asW41, WireGeneration.W42));
    assertTrue(onW42.getMessage().contains("apparent generation is W41"), onW42.getMessage());
    IllegalStateException onW41 =
        assertThrows(
            IllegalStateException.class, () -> DemoLeiosFetch.decode(asW42, WireGeneration.W41));
    assertTrue(onW41.getMessage().contains("apparent generation is W42"), onW41.getMessage());

    List<ProtocolViolation> seen = new ArrayList<>();
    Responders.endOnViolation(
        ProtocolViolationLog.counting(seen::add), "in /203.0.113.5:3001", "leios-fetch", onW42);
    assertEquals(1, seen.size());
    assertEquals("in /203.0.113.5:3001", seen.get(0).peer());
    assertTrue(seen.get(0).detail().contains("apparent generation is W41"), seen.get(0).detail());
    assertTrue(seen.get(0).detail().contains("leios-fetch"), seen.get(0).detail());
  }

  @Test
  void theClientPairsTheReplyWithTheHeadRequest() {
    byte[] a = new byte[] {1, 2, 3};
    byte[] b = new byte[] {4};
    List<DemoLeiosFetch.TxRef> refs =
        List.of(
            new DemoLeiosFetch.TxRef(Blake2b.hash256(a), a.length),
            new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length));
    byte[][] bodies = new byte[2][];
    assertEquals(2, LeiosEbFollower.acceptW42Closure(List.of(0, 1), List.of(a, b), refs, bodies));
    assertArrayEquals(a, bodies[0]);
    assertArrayEquals(b, bodies[1]);

    byte[][] untouched = new byte[2][];
    assertEquals(-1, LeiosEbFollower.acceptW42Closure(List.of(0, 1), List.of(a), refs, untouched));
    assertNull(untouched[0]);
    assertEquals(
        0, LeiosEbFollower.acceptW42Closure(List.of(0), List.of(new byte[] {9}), refs, untouched));
    assertNull(untouched[0]);
  }

  private static String failure(byte[] msg) {
    try {
      DemoLeiosFetch.decode(msg, WireGeneration.W42);
      return null;
    } catch (IllegalStateException e) {
      return e.getMessage();
    }
  }

  /** A {@code [4, list]} whose list declares {@code declared} items and carries none. */
  private static byte[] headerOnly(long declared) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(4).writeArrayHeader(declared);
    return w.toByteArray();
  }

  /**
   * @param declared {@code -1} for an indefinite list; otherwise the declared count, which may
   *     differ from {@code txs.size()}
   */
  private static byte[] message(boolean tag24, int declared, List<byte[]> txs) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(4);
    if (declared < 0) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(declared);
    }
    for (byte[] tx : txs) {
      if (tag24) {
        w.writeCborInCbor(tx);
      } else {
        w.writeBytes(tx);
      }
    }
    if (declared < 0) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static List<byte[]> emptyTxs(int n) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(new byte[0]);
    }
    return txs;
  }
}
