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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * F4 (owner decision 2026-11-16): a Conway or Dijkstra output decodes its address at decoder
 * version 9 or above, as upstream does ({@code eraDecoder} = {@code eraProtVerLow}, Conway 9 and
 * Dijkstra 12; cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-265}, {@code
 * Internal/Definition/Era.hs:132,140}). {@code fromCborBothAddr} there is {@code
 * fromCborRigorousBothAddr False} ({@code Address.hs:459-476} at {@code a8202cd7f3}, {@code
 * :459-469} at {@code 226b002d5}): bytes after the address fail the decode (from v7, {@code
 * ensureBufIsConsumed}) and so does a pointer wider than 32/16/16 bits (from v9, {@code
 * decodePtr}).
 * bean judged every non-stored output at the lenient major 6, so with the strict-wire switch off it
 * admitted such a transaction to the mempool and decoded such a block, leaving the verdict to the
 * monitored, count-only {@code OUTPUT_ADDRESS} rule on the block path.
 *
 * <p>A pre-Conway output keeps the lenient reading: real Mary and Alonzo history carries over-wide
 * pointers ({@code Regression_l_net_pointer_address_decode}). A stored output is read as it stands.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_f4_post_conway_output_address_decodes_at_version_9 {

  private static final HexFormat HEX = HexFormat.of();

  /** CIP-19 {@code addr_test1gz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer5pnz75xxcrzqf96k}. */
  private static final byte[] CIP19_POINTER =
      HEX.parseHex("409493315cd92eb5d8c4304e67b7e16ae36d61d34502694657811a2c8e8198bd431b03");

  /** Mainnet tx 8205754272baa439…#0 (Mary, epoch 264): tx index 526450 does not fit 16 bits. */
  private static final byte[] MARY_WIDE_POINTER =
      HEX.parseHex("412813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8e710a09072c78ccf01");

  private static byte[] varWord(long value) {
    ByteArrayOutputStream groups = new ByteArrayOutputStream();
    do {
      groups.write((int) (value & 0x7f));
      value >>>= 7;
    } while (value != 0);
    byte[] le = groups.toByteArray();
    byte[] out = new byte[le.length];
    for (int i = 0; i < le.length; i++) {
      out[i] = (byte) (le[le.length - 1 - i] | (i == le.length - 1 ? 0 : 0x80));
    }
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  private static byte[] pointer(long slot, long txIx, long certIx) {
    byte[] prefix = new byte[29];
    prefix[0] = 0x40; // pointer, key payment, testnet
    Arrays.fill(prefix, 1, 29, (byte) 0xAA);
    return concat(prefix, varWord(slot), varWord(txIx), varWord(certIx));
  }

  private static byte[] enterprise() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0xAA);
    return address;
  }

  private static byte[] base() {
    byte[] address = new byte[57];
    Arrays.fill(address, 1, 57, (byte) 0xBB);
    return address;
  }

  private static byte[] plusOne(byte[] address) {
    return concat(address, new byte[] {0});
  }

  /** The tightenings of version 9 over the lenient reading, each a decode failure upstream. */
  private static List<byte[]> refusedFromConway() {
    return List.of(
        pointer(1L << 32, 0, 0), // slot wider than 32 bits
        pointer(0, 1 << 16, 0), // tx index wider than 16 bits
        pointer(0, 0, 1 << 16), // cert index wider than 16 bits
        MARY_WIDE_POINTER,
        plusOne(CIP19_POINTER), // trailing byte after a pointer
        plusOne(base()), // trailing byte after a base address
        plusOne(enterprise())); // trailing byte after an enterprise address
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

  /** {inputs: [], outputs: [output], fee: 0}; an untagged set, legal in every era. */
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

  private static String hex(byte[] address) {
    return HEX.formatHex(address);
  }

  /** (-) The mempool (gate off, no ledger rule) refuses each tightening at decode. */
  @Test
  void theMempoolRefusesTheVersion9TighteningsAtDecode() {
    assertFalse(StrictWireValidation.enforcementConfigured());
    for (byte[] address : refusedFromConway()) {
      for (byte[] output : List.of(mapOutput(address), legacyOutput(address))) {
        Mempool mempool = Mempool.witnessesValid(1 << 20);
        Mempool.Rejected rejected =
            assertInstanceOf(
                Mempool.Rejected.class, mempool.admit(standalone(body(output))), hex(address));
        assertTrue(
            rejected.reason().contains("does not decode"), hex(address) + ": " + rejected.reason());
        assertEquals(0, mempool.size(), hex(address));
      }
    }
  }

  /** (-) A Conway block (version 9) and a Dijkstra-version block (12) refuse them too. */
  @Test
  void conwayAndDijkstraBlocksRefuseTheVersion9Tightenings() {
    for (byte[] address : refusedFromConway()) {
      for (int version : new int[] {9, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayBlockBody.decode(block(body(mapOutput(address))), false, version),
            hex(address) + " at " + version);
      }
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body(mapOutput(address)), false),
          hex(address));
    }
  }

  /**
   * (+) Pins bean's CURRENT pre-Conway behaviour: a pre-Conway output's address is judged at the
   * lenient reading (6) whatever the block's decoder version, which only frames the parts. That is
   * upstream's verdict below version 7 (Alonzo, 5). At version 7 (Babbage) upstream refuses the
   * trailing-byte vectors ({@code fromCborRigorousBothAddr True}, {@code ensureBufIsConsumed};
   * {@code Address.hs:459-476, :672} at {@code a8202cd7f3}, {@code ProtVerLow BabbageEra = 7} in
   * {@code Internal/Definition/Era.hs:124}), so the v7 case is the documented Babbage residual, not
   * upstream's behaviour. Owner option open: pass the block's version through to the output decode;
   * then this case must flip for the trailing-byte vectors.
   */
  @Test
  void aPreConwayBlockKeepsTheLenientReading() {
    for (byte[] address : refusedFromConway()) {
      for (int version : new int[] {5, 7}) {
        ConwayBlockBody decoded =
            assertDoesNotThrow(
                () -> ConwayBlockBody.decode(block(body(mapOutput(address))), true, version),
                hex(address) + " at " + version);
        assertEquals(1, decoded.transactions().size());
        assertTrue(decoded.transactions().get(0).decoded(), hex(address));
      }
      assertDoesNotThrow(() -> ConwayTx.decodeBody(body(legacyOutput(address)), true));
    }
  }

  /** (+) A stored output is read as it stands, whatever its address. */
  @Test
  void aStoredOutputIsReadAsItStands() {
    for (byte[] address : refusedFromConway()) {
      assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(mapOutput(address)), hex(address));
    }
  }

  /** (+) Well-formed addresses, the widest bounded pointer included, decode at 9 and 12. */
  @Test
  void wellFormedAddressesStayAdmitted() {
    for (byte[] address :
        List.of(
            CIP19_POINTER,
            pointer(0xFFFF_FFFFL, 0xFFFF, 0xFFFF),
            pointer(0, 0, 0),
            enterprise(),
            base())) {
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(standalone(body(mapOutput(address)))),
          hex(address));
      for (int version : new int[] {9, 12}) {
        assertDoesNotThrow(
            () -> ConwayBlockBody.decode(block(body(mapOutput(address))), false, version),
            hex(address) + " at " + version);
      }
    }
  }
}
