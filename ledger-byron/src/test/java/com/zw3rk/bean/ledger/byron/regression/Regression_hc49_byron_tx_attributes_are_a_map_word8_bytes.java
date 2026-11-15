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
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC49: {@code ByronTx.decodeTx} skipped a transaction's {@code attributes} as any CBOR item.
 * Upstream reads them as {@code Attributes ()} ({@code DecCBOR Tx}: {@code enforceSize "Tx" 3},
 * then {@code decCBOR} for the attributes, cardano-ledger {@code a8202cd7f3} {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:110-113}), which is {@code
 * decCBORAttributes}: {@code decCBOR @(Map Word8 LBS.ByteString)} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Common/Attributes.hs:129-130, :213-219}). A Byron block
 * is decoded at {@code byronProtVer = 1} ({@code libs/cardano-ledger-binary/.../Version.hs:163}),
 * below 2, so the map is {@code decodeMapSkel} ({@code Decoding/Decoder.hs:726-756, :800-813}): a
 * definite length ({@code decodeMapLen}), keys strictly increasing (a repeat or a descent is {@code
 * DecoderErrorCanonicityViolation}), each key a {@code decodeWord8} (an unsigned integer of any
 * width up to 255) and each value a {@code decodeBytes} (a definite byte string; cborg 0.2.10.0
 * {@code tryConsumeBytes} knows 0x40-0x5b only). The same at {@code cardano-ledger-conway-1.22.1.0}
 * (identical Attributes.hs, Tx.hs, and {@code Decoder.hs:701-731, :775-788}). Unknown keys are kept
 * unparsed, not refused. Every other shape fails the block, so no real chain history carries one.
 */
final class Regression_hc49_byron_tx_attributes_are_a_map_word8_bytes {

  private static final HexFormat HEX = HexFormat.of();

  /** A main block of one transaction whose attributes are the given item. */
  private static byte[] blockWithAttributes(String attributesHex) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0).toByteArray();
    byte[] address =
        ByronAddress.encode(new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);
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
            .writeEncoded(HEX.parseHex(attributesHex))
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

  private static void assertRefused(String attributesHex, String why) {
    assertThrows(
        CborException.class,
        () -> ByronTx.decodeBlockTxs(blockWithAttributes(attributesHex)),
        attributesHex + ": " + why);
  }

  private static void assertDecodes(String attributesHex) {
    assertEquals(
        1, ByronTx.decodeBlockTxs(blockWithAttributes(attributesHex)).size(), attributesHex);
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** (−) The register's case: an integer is not a map. */
  @Test
  void anIntegerAttributesFieldFailsTheBlock() {
    assertRefused("00", "an integer");
    assertRefused("80", "an array");
    assertRefused("40", "a byte string");
  }

  /** (−) {@code decodeMapLen}: the indefinite form is refused. */
  @Test
  void anIndefiniteMapIsRefused() {
    assertRefused("bfff", "an empty indefinite map");
    assertRefused("bf0040ff", "an indefinite map of one pair");
  }

  /** (−) A key that is not a {@code Word8}. */
  @Test
  void aKeyThatIsNotAWord8IsRefused() {
    assertRefused("a119010040", "key 256");
    assertRefused("a12040", "key -1");
    assertRefused("a14040", "a byte-string key");
  }

  /** (−) A value that is not a definite byte string. */
  @Test
  void aValueThatIsNotADefiniteByteStringIsRefused() {
    assertRefused("a10000", "an integer value");
    assertRefused("a1005f4100ff", "an indefinite byte-string value");
    assertRefused("a10060", "a text-string value");
  }

  /** (−) {@code decodeMapSkel}: keys strictly increasing. */
  @Test
  void keysOutOfOrderOrRepeatedAreRefused() {
    assertRefused("a201400040", "1 then 0");
    assertRefused("a200400040", "0 twice");
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** (+) The empty map, the shape every real Byron transaction carries, decodes. */
  @Test
  void theEmptyMapDecodes() {
    assertDecodes("a0");
  }

  /** (+) Unknown keys in increasing order, any {@code Word8} width, decode (kept unparsed). */
  @Test
  void increasingWord8KeysOverByteStringsDecode() {
    assertDecodes("a2004101054100"); // {0: h'01', 5: h'00'}
    assertDecodes("a118ff40"); // {255: h''}, the 2-byte head
    assertDecodes("a1190005" + "40"); // {5: h''}, a non-canonical 3-byte head (decodeWord8)
    assertDecodes("a100" + "5801" + "07"); // a 2-byte byte-string head
  }

  /** (+) Real Byron blocks still decode. */
  @Test
  void realByronBlocksStillDecode() throws IOException {
    for (String name :
        new String[] {
          "mainnet-byron-block-1tx.cbor",
          "mainnet-byron-block-multitx.cbor",
          "preprod-byron-block-0.cbor",
          "preprod-byron-block-1.cbor",
          "preprod-byron-block-2.cbor",
          "preprod-byron-block-3.cbor",
          "preprod-byron-block-4.cbor"
        }) {
      try (InputStream in =
          Regression_hc49_byron_tx_attributes_are_a_map_word8_bytes.class.getResourceAsStream(
              "/byron/" + name)) {
        byte[] block = in.readAllBytes();
        ByronTx.decodeBlockTxs(block);
      }
    }
  }
}
