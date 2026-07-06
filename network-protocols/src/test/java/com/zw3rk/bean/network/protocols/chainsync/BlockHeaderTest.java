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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Decoding a Conway block header from the era-tagged ns8 bytes, built to match conway.cddl {@code
 * header_body}. Confirms we pull blockNo/slot/bodySize/bodyHash out of the right fields before we
 * trust a real relay's headers.
 */
final class BlockHeaderTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Build a Conway header_body / header with the given salient fields (protocol major 9). */
  private static byte[] conwayHeader(long blockNo, long slot, long bodySize, byte[] bodyHash) {
    return conwayHeader(blockNo, slot, bodySize, bodyHash, 9);
  }

  /** Build a Conway header_body / header with an explicit protocol major version. */
  private static byte[] conwayHeader(
      long blockNo, long slot, long bodySize, byte[] bodyHash, long protocolMajor) {
    return conwayHeader(
        blockNo, slot, bodySize, bodyHash, protocolMajor, filled(32, 0x11), filled(64, 0x33), 0L);
  }

  /**
   * Build a Conway header_body / header with the consensus-salient fields explicit: the issuer cold
   * vkey (field 3), the certified VRF output (field 5, element 0 — the chain-select tiebreak
   * value), and the operational-cert counter (field 8, element 1 — the {@code issueNo}).
   */
  private static byte[] conwayHeader(
      long blockNo,
      long slot,
      long bodySize,
      byte[] bodyHash,
      long protocolMajor,
      byte[] issuerVkey,
      byte[] vrfOutput,
      long opcertCounter) {
    return new CborWriter()
        .writeArrayHeader(2) // header = [header_body, body_signature]
        .writeArrayHeader(10) // header_body
        .writeUInt(blockNo) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash (null at genesis-of-era)
        .writeBytes(issuerVkey) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output, proof] — element 0 is the output
        .writeBytes(filled(80, 0x44))
        .writeUInt(bodySize) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(opcertCounter) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0) // 9 protocol_version = [major, minor]
        .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
        .toByteArray();
  }

  private static byte[] ns8(int eraIndex, byte[] innerHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeCborInCbor(innerHeader)
        .toByteArray();
  }

  @Test
  void decodesConwayHeaderFields() {
    byte[] bodyHash = filled(32, 0xEE);
    byte[] header = ns8(BlockHeader.CONWAY_ERA, conwayHeader(123_456L, 987_654L, 4096L, bodyHash));

    BlockHeader decoded = BlockHeader.decode(header);
    assertTrue(decoded.isConway());
    assertEquals(BlockHeader.CONWAY_ERA, decoded.eraIndex());
    assertEquals(123_456L, decoded.blockNo());
    assertEquals(987_654L, decoded.slot());
    assertEquals(4096L, decoded.bodySize());
    assertArrayEquals(bodyHash, decoded.bodyHash());
    assertEquals(9L, decoded.protocolMajor()); // header_body idx 9 protocol_version = [9, 0]
    assertEquals(0L, decoded.protocolMinor());
  }

  @Test
  void decodesProtocolVersionAcrossAFork() {
    // The protocol version a block was minted under — idx 9 of header_body. Reading it from
    // followed headers is how the served pparams learn the enacted protocol version across a fork
    // (e.g. van Rossem PV10 → PV11), exactly, without re-running the vote tally.
    BlockHeader pv10 =
        BlockHeader.decode(ns8(BlockHeader.CONWAY_ERA, conwayHeader(1, 1, 1, filled(32, 1), 10)));
    BlockHeader pv11 =
        BlockHeader.decode(ns8(BlockHeader.CONWAY_ERA, conwayHeader(2, 2, 1, filled(32, 2), 11)));
    assertEquals(10L, pv10.protocolMajor());
    assertEquals(11L, pv11.protocolMajor());
  }

  @Test
  void recognisesNonConwayEraWithoutParsing() {
    // Byron (era 0) at origin: recognised by index, body fields left unparsed.
    byte[] header = ns8(0, new CborWriter().writeUInt(0).toByteArray());
    BlockHeader decoded = BlockHeader.decode(header);
    assertFalse(decoded.isConway());
    assertEquals(0, decoded.eraIndex());
    assertEquals(-1, decoded.blockNo());
    // ...but Conway-only operations on it must fail loudly, not hash the era-tagged outer bytes.
    assertThrows(IllegalStateException.class, decoded::requireConway);
    assertThrows(IllegalStateException.class, decoded::headerHash);
  }

  @Test
  void parsesDijkstraHeaderAsPraos() {
    // Dijkstra (ns8 index 7) Leios RB header is Praos-shaped, so bean now PARSES it with the same
    // reader to follow the network (M9.1 — supersedes the earlier fail-soft sentinel; the block
    // body + Leios header extensions are still not validated). It stays named Dijkstra, and
    // Conway-only operations still fail loudly with the era name.
    byte[] bodyHash = filled(32, 0xCD);
    byte[] header = ns8(Era.DIJKSTRA.telescopeIndex(), conwayHeader(555L, 777L, 2048L, bodyHash));
    BlockHeader decoded = BlockHeader.decode(header);
    assertFalse(decoded.isConway());
    assertEquals(7, decoded.eraIndex());
    assertEquals(555L, decoded.blockNo()); // now parsed (was a sentinel -1)
    assertEquals(777L, decoded.slot());
    assertArrayEquals(bodyHash, decoded.bodyHash());
    assertEquals(Optional.of(Era.DIJKSTRA), decoded.era());
    assertEquals(32, decoded.headerHash().length); // hashable now (Praos header bytes)
    // #168: a 10-field Dijkstra header_body carries no Leios extension (the auto-detector input).
    assertFalse(decoded.hasLeiosHeaderExtension());
    IllegalStateException ex = assertThrows(IllegalStateException.class, decoded::requireConway);
    assertTrue(ex.getMessage().contains("Dijkstra"), ex.getMessage());
  }

  @Test
  void issuerPoolIdIsHash224OfTheColdVkey() {
    // The block producer's pool id used to count its blocks (nesBcur) — Blake2b-224 of the issuer
    // cold vkey (header_body field 3, which conwayHeader() fills with 0x11).
    byte[] header = conwayHeader(1L, 1L, 1L, filled(32, 0xEE));
    assertArrayEquals(Blake2b.hash224(filled(32, 0x11)), BlockHeader.issuerPoolId(header));
  }

  @Test
  void decodesConsensusTiebreakFields() {
    // The Praos chain-select tiebreak inputs (Stage A2): the issuer identity (Blake2b-224 of the
    // cold vkey, field 3), the raw certified VRF output (field 5, element 0 — NOT the proof, NOT a
    // hash), and the operational-cert counter / issueNo (field 8, element 1).
    byte[] issuerVkey = filled(32, 0xAB);
    byte[] vrfOutput = filled(64, 0xCD);
    byte[] header =
        ns8(
            BlockHeader.CONWAY_ERA,
            conwayHeader(10L, 20L, 30L, filled(32, 0xEE), 9, issuerVkey, vrfOutput, 42L));

    BlockHeader decoded = BlockHeader.decode(header);
    assertArrayEquals(Blake2b.hash224(issuerVkey), decoded.issuerVkeyHash());
    assertArrayEquals(vrfOutput, decoded.vrfOutput());
    assertEquals(42L, decoded.opcertCounter());
  }

  @Test
  void decodesConwayHeaderFromBareArrayForm() {
    // Regression: a live Preview relay sends the chain-sync header as a *bare*
    // array [eraIdx, header], not the tag-24-wrapped "Serialised" form. decode()
    // must handle both. (Discovered running PreviewChainSyncIT.)
    byte[] bodyHash = filled(32, 0x99);
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeEncoded(conwayHeader(7L, 42L, 256L, bodyHash)) // header array, not #6.24
            .toByteArray();
    BlockHeader decoded = BlockHeader.decode(bare);
    assertTrue(decoded.isConway());
    assertEquals(7L, decoded.blockNo());
    assertEquals(42L, decoded.slot());
    assertEquals(256L, decoded.bodySize());
    assertArrayEquals(bodyHash, decoded.bodyHash());
  }
}
