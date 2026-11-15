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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * ZD M1: a Byron output address is read as a CRC-valid Byron address, as the node's {@code TxOut}
 * decoder reads it ({@code decodeCrcProtected}, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:216-219}). An address that is no Byron
 * address maps to no credential in the import fold, so a later spend of it asks for no signature.
 * The refusal is on by default (flipped 2026-11-15 after a zero count on mainnet and preprod
 * Byron history); {@value ByronTx#ADDRESS_ENFORCE_PROPERTY}{@code =false} is the escape hatch back
 * to count and log. The count runs either way.
 */
final class Regression_zd_m1_byron_output_address_is_decoded {

  @AfterEach
  void clearSwitch() {
    System.clearProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY);
  }

  private static byte[] mainnetBlock() throws IOException {
    try (InputStream in =
        Regression_zd_m1_byron_output_address_is_decoded.class.getResourceAsStream(
            "/byron/mainnet-byron-block-multitx.cbor")) {
      return in.readAllBytes();
    }
  }

  /** A main block of one transaction paying {@code address} 7 lovelace. */
  private static byte[] blockPaying(byte[] address) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(address)
            .writeUInt(7)
            .writeMapHeader(0)
            .toByteArray();
    byte[] txPayload =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeEncoded(tx)
            .writeArrayHeader(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeEncoded(txPayload)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] validAddress() {
    return ByronAddress.encode(new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);
  }

  /** A well-formed address whose CRC is off by one. */
  private static byte[] badCrcAddress() {
    byte[] address = validAddress();
    address[address.length - 1] ^= 1;
    return address;
  }

  @Test
  void aCrcValidAddressIsAcceptedUnderEnforce() {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "true");
    long before = ByronTx.malformedAddressCount();
    List<ByronTx> txs = ByronTx.decodeBlockTxs(blockPaying(validAddress()));
    assertEquals(1, txs.size());
    assertEquals(before, ByronTx.malformedAddressCount());
  }

  @Test
  void realMainnetByronOutputsAreAcceptedUnderEnforce() throws IOException {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "true");
    long before = ByronTx.malformedAddressCount();
    assertEquals(3, ByronTx.decodeBlockTxs(mainnetBlock()).size());
    assertEquals(before, ByronTx.malformedAddressCount());
  }

  @Test
  void anAddressWithABadCrcOrNoAddressAtAllIsRefusedUnderEnforce() {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "true");
    assertThrows(
        CborException.class, () -> ByronTx.decodeBlockTxs(blockPaying(badCrcAddress())));
    byte[] standIn = new CborWriter().writeBytes(new byte[] {0x01}).toByteArray();
    assertThrows(CborException.class, () -> ByronTx.decodeBlockTxs(blockPaying(standIn)));
  }

  /** A CRC-valid address whose network magic is the non-canonical Word32 {@code 18 01} (HC49). */
  private static byte[] nonCanonicalMagicAddress() {
    byte[] attributes =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeBytes(new byte[] {0x18, 0x01})
            .toByteArray();
    return ByronAddress.encode(new byte[28], attributes, 0);
  }

  @Test
  void byDefaultAMalformedAddressIsRefusedAndCounted() {
    long before = ByronTx.malformedAddressCount();
    assertThrows(
        CborException.class, () -> ByronTx.decodeBlockTxs(blockPaying(badCrcAddress())));
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockPaying(nonCanonicalMagicAddress())));
    assertEquals(before + 2, ByronTx.malformedAddressCount());
  }

  @Test
  void byDefaultACrcValidAddressAndRealMainnetOutputsAreAccepted() throws IOException {
    long before = ByronTx.malformedAddressCount();
    assertEquals(1, ByronTx.decodeBlockTxs(blockPaying(validAddress())).size());
    assertEquals(3, ByronTx.decodeBlockTxs(mainnetBlock()).size());
    assertEquals(before, ByronTx.malformedAddressCount());
  }

  @Test
  void theEscapeHatchCountsAMalformedAddressAndStillAcceptsIt() {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, " FALSE ");
    long before = ByronTx.malformedAddressCount();
    assertEquals(1, ByronTx.decodeBlockTxs(blockPaying(badCrcAddress())).size());
    assertEquals(before + 1, ByronTx.malformedAddressCount());
  }

  @Test
  void anyOtherValueKeepsTheRefusal() {
    System.setProperty(ByronTx.ADDRESS_ENFORCE_PROPERTY, "no");
    assertThrows(
        CborException.class, () -> ByronTx.decodeBlockTxs(blockPaying(badCrcAddress())));
  }
}
