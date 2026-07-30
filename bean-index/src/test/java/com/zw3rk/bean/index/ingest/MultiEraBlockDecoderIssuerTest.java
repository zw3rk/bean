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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis block-producer id (W1b): {@link MultiEraBlockDecoder#issuerPoolId} extracts
 * {@code Blake2b-224(issuer cold vkey)} era-dispatched by the block arm — the Praos header for
 * Babbage/Conway, the TPraos header for Shelley→Alonzo — and {@link MultiEraBlockDecoder#allEras}
 * now carries it into the {@link IngestBlock} (it was previously dropped). Byron / Dijkstra carry
 * no pool issuer. Blocks are hand-built so the expected pool id is known by construction.
 */
final class MultiEraBlockDecoderIssuerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ISSUER_VKEY = filled(32, 0x5A);
  private static final byte[] EXPECTED_POOL_ID = Blake2b.hash224(ISSUER_VKEY);

  /** A Praos (Babbage/Conway) header {@code [[blockNo, slot, prevHash, issuerVkey, …], sig]}. */
  private static byte[] praosHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(4) // header_body prefix (issuerPoolId reads only the first four fields)
        .writeUInt(1) // block_number
        .writeUInt(100) // slot
        .writeNull() // prev_hash (null at the genesis successor)
        .writeBytes(ISSUER_VKEY) // issuer cold vkey
        .writeBytes(new byte[64]) // body signature (KES)
        .toByteArray();
  }

  /** A structurally-complete TPraos (Shelley→Alonzo) header with a 15-field header_body. */
  private static byte[] tpraosHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(15) // header_body
        .writeUInt(1) // 0 block_number
        .writeUInt(100) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(ISSUER_VKEY) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x11)) // 4 vrf vkey
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80]) // 5 nonce vrf cert
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80]) // 6 leader vrf cert
        .writeUInt(0) // 7 block body size
        .writeBytes(new byte[32]) // 8 block body hash
        .writeBytes(new byte[32]) // 9 ocert hot vkey
        .writeUInt(0) // 10 ocert n
        .writeUInt(0) // 11 ocert kes period
        .writeBytes(new byte[64]) // 12 ocert sigma
        .writeUInt(2) // 13 protocol major
        .writeUInt(0) // 14 protocol minor
        .writeBytes(new byte[448]) // outer kes_signature
        .toByteArray();
  }

  /** An era-tagged block {@code [arm, [header, seg…]]}. */
  private static byte[] block(int arm, byte[] header, byte[]... segments) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(arm);
    w.writeArrayHeader(1 + segments.length).writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  @Test
  void praosBlocksYieldTheColdVkeyHash() {
    // Conway (arm 7) and Babbage (arm 6) both use the Praos header path.
    assertArrayEquals(
        EXPECTED_POOL_ID, MultiEraBlockDecoder.issuerPoolId(block(7, praosHeader(), emptyBytes())));
    assertArrayEquals(
        EXPECTED_POOL_ID, MultiEraBlockDecoder.issuerPoolId(block(6, praosHeader(), emptyBytes())));
  }

  @Test
  void tpraosBlocksHashTheDecodedIssuerVkey() {
    // Shelley (arm 2) … Alonzo (arm 5) all use the TPraos header path.
    assertArrayEquals(
        EXPECTED_POOL_ID,
        MultiEraBlockDecoder.issuerPoolId(block(2, tpraosHeader(), emptyBytes())));
    assertArrayEquals(
        EXPECTED_POOL_ID,
        MultiEraBlockDecoder.issuerPoolId(block(5, tpraosHeader(), emptyBytes())));
  }

  @Test
  void toleratesTheTag24SerialisedWrapper() {
    byte[] wrapped =
        new CborWriter().writeCborInCbor(block(7, praosHeader(), emptyBytes())).toByteArray();
    assertArrayEquals(EXPECTED_POOL_ID, MultiEraBlockDecoder.issuerPoolId(wrapped));
  }

  @Test
  void byronAndDijkstraCarryNoIssuer() {
    // Byron EBB (arm 0), Byron main (arm 1): no stake. Dijkstra (arm 8): not decodable yet.
    assertEquals(0, MultiEraBlockDecoder.issuerPoolId(block(0, new byte[] {0})).length);
    assertEquals(0, MultiEraBlockDecoder.issuerPoolId(block(1, new byte[] {0})).length);
    assertEquals(0, MultiEraBlockDecoder.issuerPoolId(block(8, new byte[] {0})).length);
  }

  @Test
  void allErasCarriesTheIssuerIntoTheIngestBlock() {
    // Regression: allEras() previously dropped the header, so from-genesis IngestBlocks had no
    // issuer and the reward tally was empty. A Shelley block (arm 2) with three empty body segments
    // decodes to zero transactions but must now expose the block producer's pool id.
    byte[] blockBytes =
        block(
            2,
            tpraosHeader(),
            new CborWriter().writeArrayHeader(0).toByteArray(), // tx_bodies
            new CborWriter().writeArrayHeader(0).toByteArray(), // tx_witness_sets
            new CborWriter().writeMapHeader(0).toByteArray()); // auxiliary_data_set
    SettledBlockReader.Block stored =
        new SettledBlockReader.Block(
            1L, new SettledBlockReader.Point(100L, filled(32, 0x01)), tpraosHeader(), blockBytes);

    Optional<IngestBlock> decoded = MultiEraBlockDecoder.allEras().decode(stored);

    assertTrue(decoded.isPresent(), "the Shelley block decodes");
    IngestBlock ib = decoded.orElseThrow();
    assertTrue(ib.transactions().isEmpty(), "no transactions in the empty block");
    assertTrue(ib.hasIssuer(), "the block producer's pool id is captured");
    assertArrayEquals(EXPECTED_POOL_ID, ib.issuerPoolId());
  }

  @Test
  void allErasLeavesByronBlocksWithoutAnIssuer() {
    // A Byron main block (arm 1) has no stake — the issuer stays empty even though it may carry
    // txs.
    // Build a minimal Byron main block the decoder can read; here we assert the issuer dispatch
    // only
    // via issuerPoolId (allEras's Byron tx decode is covered elsewhere).
    assertFalse(
        MultiEraBlockDecoder.issuerPoolId(block(1, new byte[] {0})).length > 0,
        "Byron blocks carry no pool issuer");
  }

  private static byte[] emptyBytes() {
    return new CborWriter().writeBytes(new byte[0]).toByteArray();
  }
}
