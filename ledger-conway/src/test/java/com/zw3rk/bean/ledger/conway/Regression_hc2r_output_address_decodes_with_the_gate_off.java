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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * HC2 residual: with the strict-wire switch off the mempool admitted a Conway output whose address
 * upstream's {@code fromCborBothAddr} cannot read: an empty one, a one-byte one, a Byron address
 * with a bad CRC, a non-canonical Byron network magic. The
 * decoder now refuses what that decoder refuses at every era (cardano-ledger {@code a8202cd7f3} and
 * {@code cardano-ledger-conway-1.22.1.0}, {@code Cardano/Ledger/Address.hs} {@code
 * decodeAddrStateLenientT}; {@code Byron/Chain/Common/AddrAttributes.hs} {@code
 * decodeWord32Canonical}), through the mempool and through a block.
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_hc2r_output_address_decodes_with_the_gate_off {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] byron(byte[] attributes) {
    return byron(attributes, new byte[] {0x00});
  }

  private static byte[] byron(byte[] attributes, byte[] type) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(new byte[28])
            .writeEncoded(attributes)
            .writeEncoded(type)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static byte[] magicAttributes(String magicHex) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(2)
        .writeBytes(HEX.parseHex(magicHex))
        .toByteArray();
  }

  private static byte[] body(byte[] address) {
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1)
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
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

  private static byte[] enterprise() {
    byte[] address = new byte[29];
    address[0] = 0x61;
    return address;
  }

  private static byte[] badCrc() {
    byte[] address = byron(new CborWriter().writeMapHeader(0).toByteArray());
    address[address.length - 1] ^= 1;
    return address;
  }

  private static byte[] unusedHeaderBit() {
    byte[] address = enterprise();
    address[0] = 0x69; // bit 3 is unused
    return address;
  }

  private static void assertRefused(String name, byte[] address) {
    assertFalse(StrictWireValidation.enforcementConfigured());
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class, mempool.admit(standalone(body(address))), name);
    assertTrue(rejected.reason().contains("does not decode"), name + ": " + rejected.reason());
    assertEquals(0, mempool.size(), name);
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(block(body(address))), name);
  }

  /** (-) An address upstream's decoder refuses fails the decode, gate off. */
  @Test
  void anAddressUpstreamCannotReadIsRefused() {
    assertRefused("empty", new byte[0]);
    assertRefused("one byte", new byte[] {0x61});
    assertRefused("one byte byron header", new byte[] {(byte) 0x82});
    assertRefused("bad crc", badCrc());
  }

  /** (-) The network magic is a canonical Word32: no wider head, no excess, no trailing byte. */
  @Test
  void aNonCanonicalByronNetworkMagicIsRefused() {
    assertRefused("magic head 1a for 5", byron(magicAttributes("1a00000005")));
    assertRefused("magic head 18 for 5", byron(magicAttributes("1805")));
    assertRefused("magic head 1b", byron(magicAttributes("1b0000000000000005")));
    assertRefused("magic beyond Word32", byron(magicAttributes("1b0000000100000000")));
    assertRefused("magic trailing byte", byron(magicAttributes("0500")));
    assertRefused("magic not a uint", byron(magicAttributes("20")));
  }

  /**
   * (-) F2: key 1 (the derivation path) read as an indefinite outer byte string, and an address
   * type that is not a canonical Word8 ({@code 18 00}), are refused by both pins (decodeBytes is
   * definite-only below v12; decodeWord8Canonical).
   */
  @Test
  void anIndefiniteDerivationPathAndANonCanonicalAddressTypeAreRefused() {
    assertRefused("indefinite key 1", byron(HEX.parseHex("a1015f4140ff")));
    assertRefused("type 18 00", byron(new byte[] {(byte) 0xa0}, new byte[] {0x18, 0x00}));
    assertRefused("type 18 02", byron(new byte[] {(byte) 0xa0}, new byte[] {0x18, 0x02}));
  }

  /** (+) The definite forms of the same key and type stay admitted. */
  @Test
  void aDefiniteDerivationPathAndTypeStayAdmitted() {
    for (byte[] address :
        List.of(
            byron(HEX.parseHex("a1014140")),
            byron(HEX.parseHex("a10142410a")),
            byron(new byte[] {(byte) 0xa0}, new byte[] {0x02}))) {
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standalone(body(address))));
    }
  }

  /**
   * (-) A header with an unused bit fails the decode, as upstream's {@code decodeAddrStateLenientT}
   * refuses it at every version. This pinned the opposite (left to the ledger rule, so the relaxed
   * mempool admitted it) until the owner's F4 decision (2026-11-16) moved the verdict into the
   * decoder; see {@code Regression_f4b_unused_header_bits_fail_the_output_decode}.
   */
  @Test
  void anUnusedHeaderBitIsRefusedAtDecode() {
    assertRefused("unused header bit 3", unusedHeaderBit());
    assertNotNull(Addresses.outputAddressViolation(unusedHeaderBit(), 9));
  }

  /** (+) Readable addresses are admitted, a canonical magic included. */
  @Test
  void readableAddressesStayAdmitted() {
    for (byte[] address :
        List.of(
            enterprise(),
            byron(new CborWriter().writeMapHeader(0).toByteArray()),
            byron(magicAttributes("1a2d964a09")), // mainnet-testnet 764824073
            byron(magicAttributes("1a0001ffff")),
            byron(magicAttributes("1818")),
            byron(magicAttributes("00")),
            byron(magicAttributes("17")))) {
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standalone(body(address))));
      ConwayBlockBody.decode(block(body(address)));
    }
  }
}
