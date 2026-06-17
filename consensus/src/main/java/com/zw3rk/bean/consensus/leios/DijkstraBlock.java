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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * A decoded <b>Ranking Block</b> of the Ouroboros Leios testnet — a Dijkstra-era block (HFC block
 * arm {@code 8}). Verified against the live prototype ({@code leios-node.play.dev.cardano.org}):
 * the block is the segregated-witness form
 *
 * <pre>
 *   #6.24( [ 8, [ praos_header,
 *                 tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions,
 *                 announced_eb, certificate ] ] )
 * </pre>
 *
 * i.e. a <b>standard Praos header</b> + the <b>four Conway body segments</b> + <b>two Leios body
 * segments</b>: the EB this RB announces and the certificate it carries. Each is an independent
 * segregated-witness segment committed to by the header's {@code block_body_hash} — bean's {@link
 * SegwitBlock#computedBodyHash()} over all six recomputes that hash, so {@link #bodyHashValid}
 * proves the whole structure is understood correctly. The follower learns from the RB chain which
 * EB (if any) each block announces/certifies — the on-chain link back to the off-chain EB layer.
 *
 * <p>The two Leios segments are {@code StrictMaybe}: CBOR {@code null} ({@code 0xf6}) when absent,
 * else the field's raw bytes. Their <em>inner</em> shape is still a mocked, pre-freeze prototype
 * field (the testnet certificate is {@code trustNoVerify}; see {@code
 * lode/research/leios/testnet-wire.md}), so they are preserved as raw CBOR rather than parsed —
 * what matters for following is presence and the verified body-hash binding.
 */
public record DijkstraBlock(
    BlockHeader header,
    List<byte[]> transactionBodies,
    Optional<byte[]> announcedEb,
    Optional<byte[]> certificate,
    boolean bodyHashValid) {

  /** The Dijkstra era's HFC block-union arm ({@code 8}; Conway is {@code 7}). */
  public static final int BLOCK_ARM = Era.DIJKSTRA.blockArm();

  /**
   * header + tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions, announced_eb,
   * certificate.
   */
  private static final int LEIOS_SEGMENTS = 6;

  /** CBOR {@code null} — a {@code StrictMaybe} that is {@code Nothing}. */
  private static final int CBOR_NULL = 0xF6;

  public DijkstraBlock {
    transactionBodies = transactionBodies.stream().map(byte[]::clone).toList();
    announcedEb = announcedEb.map(byte[]::clone);
    certificate = certificate.map(byte[]::clone);
  }

  /**
   * Decode a block as fetched over BlockFetch — either bare or CBOR-in-CBOR ({@code #6.24}) wrapped
   * (the wire form). Fails loudly if it is not a Dijkstra-arm 6-segment block.
   */
  public static DijkstraBlock decode(byte[] fetchedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(fetchedBlock));
    byte[] inner =
        r.peekMajorType() == 6 // optional tag-24 wrapper (Serialised form)
            ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE)
            : fetchedBlock;

    SegwitBlock sb = SegwitBlock.decode(inner);
    if (sb.blockArm() != BLOCK_ARM) {
      throw new IllegalArgumentException(
          "not a Dijkstra ranking block: block arm "
              + sb.blockArm()
              + " (expected "
              + BLOCK_ARM
              + ")");
    }
    List<byte[]> segs = sb.segments();
    if (segs.size() < LEIOS_SEGMENTS) {
      throw new IllegalArgumentException(
          "Dijkstra block needs " + LEIOS_SEGMENTS + " body segments, found " + segs.size());
    }

    BlockHeader header = BlockHeader.decodeDijkstra(sb.header());
    List<byte[]> txBodies = ConwayTx.rawItems(segs.get(0)); // raw — robust to Dijkstra tx novelties
    Optional<byte[]> announced = strictMaybe(segs.get(4));
    Optional<byte[]> cert = strictMaybe(segs.get(5));
    boolean valid = Arrays.equals(sb.computedBodyHash(), header.bodyHash());
    return new DijkstraBlock(header, txBodies, announced, cert, valid);
  }

  /** A {@code StrictMaybe} body segment: CBOR {@code null} ⇒ absent; otherwise the raw segment. */
  private static Optional<byte[]> strictMaybe(byte[] seg) {
    if (seg.length == 1 && (seg[0] & 0xFF) == CBOR_NULL) {
      return Optional.empty();
    }
    return Optional.of(seg);
  }

  /** Number of transactions in this ranking block. */
  public int transactionCount() {
    return transactionBodies.size();
  }

  /** Whether this RB announces an Endorser Block (the {@code announced_eb} segment is non-null). */
  public boolean announcesEb() {
    return announcedEb.isPresent();
  }

  /** Whether this RB carries an EB certificate (the {@code certificate} segment is non-null). */
  public boolean carriesCertificate() {
    return certificate.isPresent();
  }

  /** WARNING: the present arrays are returned by reference; do not mutate. */
  @Override
  public List<byte[]> transactionBodies() {
    return transactionBodies;
  }

  /** WARNING: the present array is returned by reference; do not mutate. */
  @Override
  public Optional<byte[]> announcedEb() {
    return announcedEb;
  }

  /** WARNING: the present array is returned by reference; do not mutate. */
  @Override
  public Optional<byte[]> certificate() {
    return certificate;
  }
}
