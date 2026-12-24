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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * cardano-node 12.0.0 ({@code #6817}, CIP-0203): block headers carry the node's CIP-0203 software
 * tag as the minor protocol version — {@code 0x000c0010} = 786448 for 12.0.0. Pins the tag
 * arithmetic against upstream's {@code SoftwareTag.hs} (11.3.0 = 733200 is its worked example)
 * and validates that a header forged with the 12.0.0 tag decodes and is well-formed: the minor
 * is consensus-irrelevant, so a 12.0.0 peer's headers must validate here byte-for-byte.
 */
final class Cip0203SoftwareTagTest {

  @Test
  void cardanoNode120TagIs0x000c0010() {
    assertEquals(786448, Cip0203SoftwareTag.CARDANO_NODE_12_0_0);
    assertEquals(0x000c0010, Cip0203SoftwareTag.CARDANO_NODE_12_0_0);
    assertEquals(16, Cip0203SoftwareTag.implementationId(Cip0203SoftwareTag.CARDANO_NODE_12_0_0));
    assertEquals(12, Cip0203SoftwareTag.releaseMajor(Cip0203SoftwareTag.CARDANO_NODE_12_0_0));
    assertEquals(0, Cip0203SoftwareTag.releaseMinor(Cip0203SoftwareTag.CARDANO_NODE_12_0_0));
    assertEquals(0, Cip0203SoftwareTag.releasePatch(Cip0203SoftwareTag.CARDANO_NODE_12_0_0));
  }

  @Test
  void upstreamWorkedExample1130() {
    int tag = Cip0203SoftwareTag.mkSoftwareTag(16, Cip0203SoftwareTag.versionPayload(11, 3, 0));
    assertEquals(733200, tag);
    assertEquals(0x000b3010, tag);
    assertEquals(11, Cip0203SoftwareTag.releaseMajor(tag));
    assertEquals(3, Cip0203SoftwareTag.releaseMinor(tag));
    assertEquals(0, Cip0203SoftwareTag.releasePatch(tag));
  }

  @Test
  void outOfRangeComponentsYieldTheZeroPayload() {
    assertEquals(0, Cip0203SoftwareTag.versionPayload(256, 0, 0));
    assertEquals(0, Cip0203SoftwareTag.versionPayload(12, 16, 0));
    assertEquals(0, Cip0203SoftwareTag.versionPayload(12, 0, -1));
  }

  @Test
  void aHeaderForgedWithThe120TagDecodesAndValidates() {
    byte[] headerBody =
        BlockForge.headerBody(
            42L,
            1000L,
            null,
            bytes(5, 32),
            bytes(6, 32),
            new BlockForge.VrfCert(bytes(1, 64), bytes(2, 80)),
            999L,
            bytes(7, 32),
            new OperationalCert(bytes(3, 32), 0L, 0L, bytes(4, 64)),
            12,
            Cip0203SoftwareTag.CARDANO_NODE_12_0_0);
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(bytes(9, 448))
            .toByteArray();

    BlockHeader decoded = BlockHeader.decodeConway(header);
    assertEquals(12, decoded.protocolMajor());
    assertEquals(786448, decoded.protocolMinor(), "the CIP-0203 minor survives the wire");
    assertTrue(HeaderValidator.isWellFormed(header), "a 12.0.0-tagged header is well-formed");
  }

  /** Upstream {@code SoftwareTag.hs} scheme-0 vectors, verbatim. */
  @Test
  void upstreamScheme0TestVectors() {
    assertEquals(67, Cip0203SoftwareTag.mkSoftwareTag(67, 0));
    assertEquals(315973, Cip0203SoftwareTag.mkSoftwareTag(69, 1234));
    assertEquals(1073741823, Cip0203SoftwareTag.mkSoftwareTag(255, 4194303));
  }

  /**
   * A 12-field W49/V12_0 Dijkstra header ({@code Leios.Header}) carrying the 12.0.0 tag decodes
   * under {@link PraosHeaderCodec.Rules#W49} with the minor intact — the released follower's
   * forged/peer headers are well-formed here byte-for-byte, not only the 10-field Conway form.
   */
  @Test
  void aTwelveFieldW49HeaderWithThe120TagDecodesUnderW49Rules() {
    CborWriter body = new CborWriter().writeArrayHeader(12);
    body.writeUInt(42L); // block_number
    body.writeUInt(1000L); // slot
    body.writeBytes(bytes(5, 32)); // prev_hash
    body.writeBytes(bytes(6, 32)); // issuer vkey
    body.writeBytes(bytes(7, 32)); // vrf vkey
    body.writeArrayHeader(2).writeBytes(bytes(1, 64)).writeBytes(bytes(2, 80)); // vrf result
    body.writeUInt(999L); // body size
    body.writeBytes(bytes(8, 32)); // body hash
    body.writeArrayHeader(4)
        .writeBytes(bytes(3, 32))
        .writeUInt(0L)
        .writeUInt(0L)
        .writeBytes(bytes(4, 64)); // operational cert
    body.writeArrayHeader(2)
        .writeUInt(12)
        .writeUInt(Cip0203SoftwareTag.CARDANO_NODE_12_0_0); // BlockHeaderVersionInfo
    body.writeBool(false); // block_body_contains_leios_cert
    body.writeArrayHeader(2).writeBytes(bytes(9, 32)).writeUInt(123L); // EB announcement
    byte[] header =
        new CborWriter().writeArrayHeader(2).writeEncoded(body.toByteArray()).writeBytes(bytes(10, 448)).toByteArray();

    PraosHeaderCodec.Header decoded =
        PraosHeaderCodec.read(
            new CborReader(MemorySegment.ofArray(header)),
            BlockHeader.DIJKSTRA_ERA,
            PraosHeaderCodec.Rules.W49);
    assertTrue(decoded.twelveFields(), "the Leios.Header 12-field form");
    assertEquals(12, decoded.protocolMajor());
    assertEquals(
        Cip0203SoftwareTag.CARDANO_NODE_12_0_0,
        decoded.protocolMinor(),
        "the CIP-0203 minor survives the W49 wire");
  }

  private static byte[] bytes(int fill, int len) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }
}
