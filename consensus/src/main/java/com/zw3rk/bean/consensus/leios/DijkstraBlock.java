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
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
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
 * <p>The two certificate segments are cert-or-{@code nil} slots (dijkstra.cddl {@code
 * leios_certificate / nil}, {@code peras_certificate / nil}): a no-cert block carries CBOR {@code
 * nil} ({@code 0xf6}) for both {@code leios_cert} and {@code peras_cert}, else the field's raw
 * bytes. The stock node encodes each with {@code encodeNullStrictMaybe}, so an absent certificate
 * is {@code nil} — the form every real magic-164 SPO emits and a chain explorer reads as {@code
 * has_leios_cert=false} (#158). (The earlier {@code leios_cert = []} empty-array placeholder,
 * {@code 0x80}, was the <em>superseded</em> {@code play.dev} prototype form of #125.) Their
 * <em>inner</em> shape is still a pre-freeze prototype field (the testnet Leios certificate is
 * {@code trustNoVerify}; see {@code lode/research/leios/testnet-wire.md}), so a present cert is
 * preserved as raw CBOR rather than parsed — what matters for following is presence and the
 * verified body-hash binding. {@link #strictMaybe} reads {@code nil} as "no cert" and any other
 * item, the empty array {@code []} included, as a present certificate, as upstream's {@code
 * decodeNullStrictMaybe} routes it to the certificate decoder (M7).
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
    // raw — robust to Dijkstra tx novelties; each body ends where the version-12 decoder ends it
    // (WS75, TxPartGrammar)
    List<byte[]> txBodies =
        TxPartGrammar.items(
            segs.get(0), TxPartGrammar.Part.BODY, TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION);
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
   * bytes — for a no-cert block, both are the canonical {@code / nil} ({@code 0xf6}) form ({@link
   * #absentLeiosCertSegment()} / {@link #absentPerasCertSegment()}); see those factories.
   * BlockFetch/disk wrap this in {@code #6.24(bstr)} separately.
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
   * The no-certificate {@code leios_cert} body segment — canonical CBOR {@code nil} ({@code 0xf6}),
   * the dijkstra.cddl {@code leios_certificate/ nil} absent arm.
   *
   * <p>On the live magic-164 net the stock node encodes this field with {@code
   * encodeNullStrictMaybe encodeLeiosCert}, so an absent certificate is {@code nil} — the form
   * every real SPO emits and an explorer reads as {@code has_leios_cert=false} (verified live:
   * real-SPO no-cert RB #134985 ⇒ false; a bean RB emitting {@code []} ⇒ true). A present cert is a
   * populated array. Emitting the empty array {@code []} ({@code 0x80}) instead is a wire
   * divergence (#158): explorers mis-flag it as a present cert, and a node decoding with {@code
   * decodeNullStrictMaybe decodeLeiosCert} routes the non-{@code nil} {@code []} to the cert
   * decoder, which rejects an empty array. ({@code []} was the {@code leios_cert = []} form of the
   * superseded {@code play.dev} prototype / golden {@code rb-81117}; #125.) {@link #strictMaybe}
   * reads such a {@code []} as a present certificate, as that decoder does (M7).
   */
  public static byte[] absentLeiosCertSegment() {
    return new byte[] {(byte) CBOR_NULL};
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
   * A body-segment certificate slot decoded to "absent vs present", as upstream's {@code
   * decodeNullStrictMaybe decCBOR} reads it (cardano-ledger {@code 9df9f98c} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:202-203}; the same at
   * {@code d93c6546} and {@code 505fa722}): CBOR {@code nil} ({@code 0xf6}) is "no certificate",
   * and any other item is a present certificate, returned as its raw bytes.
   *
   * <p>M7: the empty array {@code []} ({@code 0x80}), the {@code leios_cert = []} placeholder of
   * the superseded play.dev prototype (#125), used to read as "no certificate" too. Upstream hands
   * it to the {@code LeiosCert} decoder, a {@code decodeRecordNamed "LeiosCert" (const 2)} that
   * refuses an empty array ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:721-723} at {@code
   * 9df9f98c}), so a block carrying it does not decode there. Here it is a present certificate, and
   * the checks that judge one refuse it ({@code EbFoldingBlockSink}'s structural rules for {@code
   * leios_cert}, {@code PerasCertValidationFailed} for {@code peras_cert}).
   */
  public static Optional<byte[]> strictMaybe(byte[] seg) {
    if (seg == null || (seg.length == 1 && (seg[0] & 0xFF) == CBOR_NULL)) {
      return Optional.empty();
    }
    return Optional.of(seg);
  }

  /**
   * Extract the raw CBOR bytes of the Leios certificate carried by this block, if present.
   *
   * <ul>
   *   <li>For a <b>non-segregated</b> Dijkstra block (CIP-176, single body segment): decodes the
   *       {@link NonSegregatedBlockBody} and inspects {@link
   *       NonSegregatedBlockBody#leiosCertificate}.
   *   <li>For a <b>segregated</b> Dijkstra ranking block (≥6 body segments): inspects segment 4 via
   *       {@link #strictMaybe(byte[])}.
   * </ul>
   *
   * <p>Returns {@link Optional#empty()} if the block is not Dijkstra, or if the certificate slot is
   * absent (CBOR {@code nil} / 0xF6). Any other item, an empty array included, is returned.
   */
  public static Optional<byte[]> extractLeiosCert(BlockView view) {
    if (view == null || !view.isDijkstra()) {
      return Optional.empty();
    }
    if (view.isNonSegregatedDijkstra()) {
      try {
        return NonSegregatedBlockBody.leiosCertificate(view.bodySegments().get(0))
            .flatMap(DijkstraBlock::strictMaybe);
      } catch (RuntimeException e) {
        return Optional.empty();
      }
    }
    List<byte[]> segs = view.bodySegments();
    if (segs.size() >= LEIOS_SEGMENTS) {
      return strictMaybe(segs.get(4));
    }
    return Optional.empty();
  }

  /** Convenience overload: extract the Leios certificate from raw block bytes (bare or tag-24). */
  public static Optional<byte[]> extractLeiosCert(byte[] rawBlock) {
    if (rawBlock == null) {
      return Optional.empty();
    }
    try {
      BlockView view = BlockView.decode(rawBlock);
      return extractLeiosCert(view);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * Extract the raw Peras certificate slot bytes carried by {@code view}, if present — the mirror
   * of {@link #extractLeiosCert(BlockView)} for the sixth (segregated) / trailing non-segregated
   * body segment. The bytes are the verbatim slot item (the ledger's byte-string form); parse
   * them with {@link #decodedPerasCert()} on a decoded block, or judge them through {@code
   * BlockValidator}'s fail-closed {@code PerasCertValidationFailed} check, which this helper
   * never bypasses.
   */
  public static Optional<byte[]> extractPerasCert(BlockView view) {
    if (view == null || !view.isDijkstra()) {
      return Optional.empty();
    }
    if (view.isNonSegregatedDijkstra()) {
      try {
        return NonSegregatedBlockBody.perasCertificate(view.bodySegments().get(0));
      } catch (RuntimeException e) {
        return Optional.empty();
      }
    }
    List<byte[]> segs = view.bodySegments();
    if (segs.size() >= LEIOS_SEGMENTS) {
      return strictMaybe(segs.get(5));
    }
    return Optional.empty();
  }

  /** Convenience overload: extract the Peras certificate slot from raw block bytes (bare/tag-24). */
  public static Optional<byte[]> extractPerasCert(byte[] rawBlock) {
    if (rawBlock == null) {
      return Optional.empty();
    }
    try {
      BlockView view = BlockView.decode(rawBlock);
      return extractPerasCert(view);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * The Peras certificate this block carries, decoded as a consensus {@link
   * com.zw3rk.bean.consensus.peras.PerasCert} (Wave P0 codec; cryptographic quorum verification
   * is Wave P1). The ledger slot holds the certificate as a byte string, so a byte-string slot is
   * unwrapped first; an already-array slot is decoded as-is. Empty when the slot is absent. A
   * malformed present certificate throws — extraction never silently drops one.
   */
  public Optional<com.zw3rk.bean.consensus.peras.PerasCert> decodedPerasCert() {
    if (perasCert.isEmpty()) {
      return Optional.empty();
    }
    byte[] raw = perasCert.get();
    byte[] certCbor = raw;
    CborReader probe = new CborReader(MemorySegment.ofArray(raw));
    if (probe.peekMajorType() == 2) {
      certCbor = probe.readByteString().toArray(ValueLayout.JAVA_BYTE);
      if (probe.hasRemaining()) {
        throw new com.zw3rk.bean.cbor.CborException(
            "DijkstraBlock peras_cert slot: trailing bytes after the byte-string slot");
      }
    }
    return Optional.of(com.zw3rk.bean.consensus.peras.PerasCert.decode(certCbor));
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
