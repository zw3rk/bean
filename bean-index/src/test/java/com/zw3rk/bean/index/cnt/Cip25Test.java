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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CIP-25 metadata extraction across aux-data shapes + v1/v2 key encodings (ADR-0011; rules 4/8).
 */
final class Cip25Test {

  private static final byte[] POLICY =
      HexFormat.of().parseHex("7eae28af2208be856f7a119668ae52a49b73725e326dc16579dcc373");

  // ---- positive --------------------------------------------------------------------------------

  @Test
  void v2TaggedEnvelopeByteKeys() {
    byte[] assetName = "BEAN".getBytes(StandardCharsets.UTF_8);
    byte[] aux =
        new CborWriter()
            .writeTag(259) // Alonzo+ auxiliary_data
            .writeMapHeader(1)
            .writeUInt(0) // key 0 => transaction metadata
            .writeMapHeader(1)
            .writeUInt(721) // CIP-25 label
            .writeMapHeader(2)
            .writeBytes(POLICY) // v2: policy key is a byte string
            .writeMapHeader(1)
            .writeBytes(assetName) // v2: asset-name key is a byte string
            .writeMapHeader(2)
            .writeText("name")
            .writeText("BeanNFT #1")
            .writeText("image")
            .writeText("ipfs://QmHash")
            .writeText("version")
            .writeUInt(2)
            .toByteArray();

    Cip25Metadata md = Cip25.find(aux, POLICY, assetName).orElseThrow();
    assertEquals("BeanNFT #1", md.name());
    assertEquals("ipfs://QmHash", md.image());
    assertEquals(1, Cip25.extractAll(aux).size());
  }

  @Test
  void v1BareMapTextKeysWithChunkedDescription() {
    byte[] assetName = "MyToken".getBytes(StandardCharsets.UTF_8);
    byte[] aux =
        new CborWriter()
            .writeMapHeader(1) // Shelley: bare {label => metadatum}
            .writeUInt(721)
            .writeMapHeader(2)
            .writeText(HexFormat.of().formatHex(POLICY)) // v1: policy key is hex text
            .writeMapHeader(1)
            .writeText("MyToken") // v1: asset-name key is UTF-8 text
            .writeMapHeader(2)
            .writeText("name")
            .writeText("My Token")
            .writeText("description")
            .writeArrayHeader(2) // chunked (each <= 64 bytes on-chain)
            .writeText("part1 ")
            .writeText("part2")
            .writeText("version")
            .writeUInt(1)
            .toByteArray();

    Cip25Metadata md = Cip25.find(aux, POLICY, assetName).orElseThrow();
    assertEquals("My Token", md.name());
    assertEquals("part1 part2", md.description(), "chunked description joined");
  }

  @Test
  void exposesFilesArray() {
    byte[] assetName = "NFT".getBytes(StandardCharsets.UTF_8);
    byte[] aux =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeMapHeader(1)
            .writeUInt(721)
            .writeMapHeader(1)
            .writeBytes(POLICY)
            .writeMapHeader(1)
            .writeBytes(assetName)
            .writeMapHeader(2)
            .writeText("name")
            .writeText("My NFT")
            .writeText("files")
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeText("name")
            .writeText("img")
            .writeText("src")
            .writeText("ipfs://x")
            .toByteArray();
    Cip25Metadata md = Cip25.find(aux, POLICY, assetName).orElseThrow();
    assertEquals(1, md.files().size());
  }

  @Test
  void allegraArrayForm() {
    byte[] assetName = "Art".getBytes(StandardCharsets.UTF_8);
    byte[] aux =
        new CborWriter()
            .writeArrayHeader(2) // [ metadata, [native_scripts] ]
            .writeMapHeader(1)
            .writeUInt(721)
            .writeMapHeader(1)
            .writeBytes(POLICY)
            .writeMapHeader(1)
            .writeBytes(assetName)
            .writeMapHeader(1)
            .writeText("name")
            .writeText("ArrForm")
            .writeArrayHeader(0) // empty native-script list
            .toByteArray();

    assertEquals("ArrForm", Cip25.find(aux, POLICY, assetName).orElseThrow().name());
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void noLabel721YieldsEmpty() {
    byte[] aux =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(674) // a CIP-20 message, not CIP-25
            .writeMapHeader(0)
            .toByteArray();
    assertTrue(Cip25.extractAll(aux).isEmpty());
  }

  @Test
  void nullEmptyAndMalformedYieldEmpty() {
    assertTrue(Cip25.extractAll(null).isEmpty());
    assertTrue(Cip25.extractAll(new byte[0]).isEmpty());
    assertTrue(
        Cip25.extractAll(new byte[] {(byte) 0x9f, (byte) 0xff, 0x00, 0x42}).isEmpty(),
        "garbage: no crash");
    assertEquals(
        AssetId.class,
        new AssetId(POLICY, "x".getBytes(StandardCharsets.UTF_8)).getClass()); // sanity
  }
}
