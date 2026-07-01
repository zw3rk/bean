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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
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
 *                 leios_cert, peras_cert ] ] )
 * </pre>
 *
 * i.e. a <b>standard Praos header</b> + the <b>four Conway body segments</b> + <b>two certificate
 * body segments</b>: the Leios certificate and the Peras certificate this RB carries. (The EB
 * <em>announcement</em> is NOT a body segment — it rides in the Praos header; confirmed against
 * {@code cardano-ledger@leios-prototype} and the {@code rb-81117} golden — see {@code
 * lode/research/leios/testnet-wire.md}.) Each is an independent segregated-witness segment
 * committed to by the header's {@code block_body_hash} — bean's {@link
 * SegwitBlock#computedBodyHash()} over all six recomputes that hash, so {@link #bodyHashValid}
 * proves the whole structure is understood correctly.
 *
 * <p>The two certificate segments are cert-or-placeholder slots (dijkstra.cddl {@code leios_cert /
 * nil}, {@code peras_cert / nil}): a no-cert block carries the {@code leios_cert = []} empty-array
 * placeholder ({@code 0x80}) for {@code leios_cert} and {@code nil} ({@code 0xf6}) for {@code
 * peras_cert}, else the field's raw bytes. Their <em>inner</em> shape is still a mocked, pre-freeze
 * prototype field (the testnet Leios certificate is {@code trustNoVerify}; see {@code
 * lode/research/leios/testnet-wire.md}), so they are preserved as raw CBOR rather than parsed —
 * what matters for following is presence and the verified body-hash binding.
 */
public record DijkstraBlock(
    BlockHeader header,
    List<byte[]> transactionBodies,
    Optional<byte[]> leiosCert,
    Optional<byte[]> perasCert,
    boolean bodyHashValid) {

  /** The Dijkstra era's HFC block-union arm ({@code 8}; Conway is {@code 7}). */
  public static final int BLOCK_ARM = Era.DIJKSTRA.blockArm();

  /**
   * header + tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions, leios_cert,
   * peras_cert.
   */
  private static final int LEIOS_SEGMENTS = 6;

  /** CBOR {@code null} ({@code 0xf6}) — the {@code / nil} arm of a cert slot; an absent cert. */
  private static final int CBOR_NULL = 0xF6;

  /**
   * CBOR empty array {@code []} ({@code 0x80}) — the dijkstra.cddl {@code leios_cert = []}
   * placeholder for a ranking block that carries no Leios certificate.
   */
  private static final int CBOR_EMPTY_ARRAY = 0x80;

  public DijkstraBlock {
    transactionBodies = transactionBodies.stream().map(byte[]::clone).toList();
    leiosCert = leiosCert.map(byte[]::clone);
    perasCert = perasCert.map(byte[]::clone);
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
    Optional<byte[]> leiosCert = strictMaybe(segs.get(4));
    Optional<byte[]> perasCert = strictMaybe(segs.get(5));
    boolean valid = Arrays.equals(sb.computedBodyHash(), header.bodyHash());
    return new DijkstraBlock(header, txBodies, leiosCert, perasCert, valid);
  }

  /**
   * The Dijkstra block body hash — {@code Blake2b256( ‖ Blake2b256(segmentᵢ) )} over the body
   * segments in order, the same construction {@link SegwitBlock#computedBodyHash} verifies. For a
   * Dijkstra ranking block the six segments are, in order: {@code tx_bodies}, {@code
   * tx_witness_sets}, {@code auxiliary_data_set}, {@code invalid_transactions}, {@code leios_cert},
   * {@code peras_cert}. This is the value the forged header's {@code block_body_hash} must commit
   * to.
   */
  public static byte[] bodyHash(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    int offset = 0;
    for (byte[] segment : segments) {
      System.arraycopy(Blake2b.hash256(segment), 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }

  /**
   * Assemble a Dijkstra ranking block — the bare (non-tag-24) form {@code [8, [praos_header,
   * tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions, leios_cert, peras_cert]]}
   * at block arm {@link #BLOCK_ARM}. The inverse of {@link #decode}: each segment is spliced in
   * verbatim (no re-encoding), so the caller's {@code praos_header} must already commit to {@link
   * #bodyHash} over the six segments. {@code leiosCert}/{@code perasCert} are the raw cert-slot
   * bytes — for a no-cert block, the {@code leios_cert} placeholder is the dijkstra.cddl {@code
   * leios_cert = []} empty array ({@link #emptyLeiosCertSegment()}) and {@code peras_cert} is
   * {@code nil} ({@link #absentPerasCertSegment()}); see those factories for why the leios slot
   * must NOT be a bare {@code null} (#125). BlockFetch/disk wrap this in {@code #6.24(bstr)}
   * separately.
   */
  public static byte[] encode(
      byte[] header,
      byte[] txBodies,
      byte[] txWitnessSets,
      byte[] auxiliaryData,
      byte[] invalidTransactions,
      byte[] leiosCert,
      byte[] perasCert) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BLOCK_ARM)
        .writeArrayHeader(1 + LEIOS_SEGMENTS)
        .writeEncoded(header)
        .writeEncoded(txBodies)
        .writeEncoded(txWitnessSets)
        .writeEncoded(auxiliaryData)
        .writeEncoded(invalidTransactions)
        .writeEncoded(leiosCert)
        .writeEncoded(perasCert)
        .toByteArray();
  }

  /**
   * The no-certificate {@code leios_cert} body segment — the dijkstra.cddl placeholder {@code
   * leios_cert = []}, i.e. an empty CBOR array ({@code 0x80}).
   *
   * <p>A stock leios-node decodes this field with {@code decodeListLen} (the CDDL {@code leios_cert
   * = []} arm), so on the wire it MUST be a <b>definite CBOR array</b>. Emitting CBOR {@code null}
   * ({@code 0xf6}) here makes that decoder fail with {@code DeserialiseFailure "expected list len"}
   * inside {@code decodeBlock} and {@code ShutdownPeer} the connection — so a stock node cannot
   * block-fetch (sync) from bean (#125). The value byte-matches the {@code leios_cert} segment of
   * the real testnet golden {@code rb-81117} (and the {@code / nil}-aware decoders accept {@code
   * []} too, so it is strictly more compatible than {@code null}).
   */
  public static byte[] emptyLeiosCertSegment() {
    return new byte[] {(byte) CBOR_EMPTY_ARRAY};
  }

  /**
   * The absent {@code peras_cert} body segment — CBOR {@code null} ({@code 0xf6}). Every observed
   * magic-164 ranking block (including the golden {@code rb-81117}) carries {@code peras_cert} as
   * {@code nil}, decoded as the {@code peras_cert / nil} arm; bean leaves it {@code nil}.
   */
  public static byte[] absentPerasCertSegment() {
    return new byte[] {(byte) CBOR_NULL};
  }

  /**
   * A body-segment certificate slot decoded to "absent vs present". Per dijkstra.cddl the field is
   * {@code leios_cert / nil} (resp. {@code peras_cert / nil}) where the placeholder {@code
   * leios_cert = []} is an empty CBOR array: both the empty-array placeholder ({@code 0x80}) and
   * CBOR {@code null} ({@code 0xf6}) mean "no certificate". A real certificate is a populated
   * (non-empty) structure, returned as its raw bytes.
   */
  private static Optional<byte[]> strictMaybe(byte[] seg) {
    if (seg.length == 1 && ((seg[0] & 0xFF) == CBOR_NULL || (seg[0] & 0xFF) == CBOR_EMPTY_ARRAY)) {
      return Optional.empty();
    }
    return Optional.of(seg);
  }

  /** Number of transactions in this ranking block. */
  public int transactionCount() {
    return transactionBodies.size();
  }

  /** Whether this RB carries a Leios certificate (the {@code leios_cert} segment is non-null). */
  public boolean carriesLeiosCert() {
    return leiosCert.isPresent();
  }

  /** Whether this RB carries a Peras certificate (the {@code peras_cert} segment is non-null). */
  public boolean carriesPerasCert() {
    return perasCert.isPresent();
  }

  /** WARNING: the present arrays are returned by reference; do not mutate. */
  @Override
  public List<byte[]> transactionBodies() {
    return transactionBodies;
  }

  /** WARNING: the present array is returned by reference; do not mutate. */
  @Override
  public Optional<byte[]> leiosCert() {
    return leiosCert;
  }

  /** WARNING: the present array is returned by reference; do not mutate. */
  @Override
  public Optional<byte[]> perasCert() {
    return perasCert;
  }
}
