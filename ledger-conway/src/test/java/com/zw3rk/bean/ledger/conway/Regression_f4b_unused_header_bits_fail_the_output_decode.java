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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.testkit.TestAddresses;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * F4 (owner decision 2026-11-16), unused header bits: upstream's {@code decodeAddrStateLenientT}
 * refuses a Shelley header with any bit of {@code headerNonShelleyBits = 0b1000_1110} set, unless
 * the header is {@code 0x82} (a Byron address), in all three of {@code fromCborBothAddr}'s modes,
 * so at every decoder version (cardano-ledger {@code a8202cd7f3} {@code Address.hs:554-555,
 * :663-666}; {@code 226b002d5} {@code :547-548, :656-659}). bean's output decoder skipped such an
 * address (an early return), leaving it to the ledger rule; with no rule run (the relaxed mempool,
 * no configured network) a decoded output carried it.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_f4b_unused_header_bits_fail_the_output_decode {

  private static final HexFormat HEX = HexFormat.of();

  /** An address of {@code length} bytes: {@code header}, then {@code 0xAA}. */
  private static byte[] address(int header, int length) {
    byte[] address = new byte[length];
    Arrays.fill(address, (byte) 0xAA);
    address[0] = (byte) header;
    return address;
  }

  /** A pointer address: {@code header}, a 28-byte credential, pointer 0/0/0. */
  private static byte[] pointer(int header) {
    byte[] address = address(header, 32);
    address[29] = 0;
    address[30] = 0;
    address[31] = 0;
    return address;
  }

  /**
   * Each unused bit on an otherwise well-sized address, and the non-Shelley types 8..15 other than
   * the Byron header: the old fixtures' {@code 0x80} "no credential" header, a reward-account
   * header (an account address is not an output address), and a type-9 header.
   */
  private static List<byte[]> unusedBits() {
    return List.of(
        address(0x62, 29), // enterprise, bit 1
        address(0x64, 29), // enterprise, bit 2
        address(0x68, 29), // enterprise, bit 3
        address(0x69, 29), // enterprise, bit 3, mainnet
        address(0x02, 57), // base, bit 1
        pointer(0x4c), // pointer, bits 2 and 3
        address(0x80, 29),
        address(0xe0, 29),
        address(0xf1, 29),
        address(0x90, 29));
  }

  private static byte[] mapOutput(byte[] address) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  private static byte[] legacyOutput(byte[] address) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(address)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  private static byte[] body(byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static List<byte[]> block(byte[] body) {
    return List.of(
        new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(),
        new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray());
  }

  /** (-) The mempool refuses an unused header bit at decode, map and legacy output forms. */
  @Test
  void theMempoolRefusesAnUnusedHeaderBit() {
    for (byte[] address : unusedBits()) {
      for (byte[] output : List.of(mapOutput(address), legacyOutput(address))) {
        Mempool mempool = Mempool.witnessesValid(1 << 20);
        Mempool.Rejected rejected =
            assertInstanceOf(
                Mempool.Rejected.class,
                mempool.admit(standalone(body(output))),
                HEX.formatHex(address));
        assertTrue(rejected.reason().contains("unused bits"), rejected.reason());
        assertEquals(0, mempool.size());
      }
    }
  }

  /** (-) Every era's block refuses it: pre-Conway (5, 7), Conway (9), Dijkstra version (12). */
  @Test
  void everyEraRefusesAnUnusedHeaderBitInABlock() {
    for (byte[] address : unusedBits()) {
      for (boolean preConway : new boolean[] {true, false}) {
        for (int version : preConway ? new int[] {5, 7} : new int[] {9, 12}) {
          assertThrows(
              RuntimeException.class,
              () -> ConwayBlockBody.decode(block(body(mapOutput(address))), preConway, version),
              HEX.formatHex(address) + " at " + version);
        }
      }
      assertThrows(
          RuntimeException.class, () -> ConwayTx.decodeBody(body(legacyOutput(address)), true));
    }
  }

  /** (+) A stored output is read as it stands. */
  @Test
  void aStoredOutputIsReadAsItStands() {
    for (byte[] address : unusedBits()) {
      assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(mapOutput(address)));
    }
  }

  /** (+) The Byron header and every used header combination decode in every era. */
  @Test
  void usedHeaderBitsAndByronStayDecodable() {
    for (byte[] address :
        List.of(
            TestAddresses.byron(0x80, false),
            TestAddresses.byron(0x11, true),
            TestAddresses.noCredential(),
            address(0x61, 29),
            address(0x71, 29),
            address(0x01, 57),
            address(0x31, 57),
            pointer(0x41),
            pointer(0x51))) {
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(standalone(body(mapOutput(address)))),
          HEX.formatHex(address));
      for (boolean preConway : new boolean[] {true, false}) {
        assertDoesNotThrow(
            () -> ConwayBlockBody.decode(block(body(mapOutput(address))), preConway, 9));
      }
    }
  }
}
