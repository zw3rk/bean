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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Shared CONS-3 boundary check for a block body fetched after a ChainSync header.
 *
 * <p>A fetched block is not safe to store, cache, apply, or re-serve until its decoded header and
 * body are proven to match the ChainSync header that caused the fetch. This verifier accepts both
 * BlockFetch's tag-24 wrapped form and the already-bare {@code cardanoBlock} form, but always
 * returns bare block bytes for storage.
 */
public final class FetchedBlockVerifier {

  private FetchedBlockVerifier() {}

  /**
   * A verified fetched block.
   *
   * <p>Mutability warning: {@link #bareBlock()} returns this record's internal byte array. Do not
   * mutate it.
   */
  public record VerifiedBlock(BlockView view, byte[] bareBlock) {
    public VerifiedBlock {
      view = Objects.requireNonNull(view, "view");
      bareBlock = Objects.requireNonNull(bareBlock, "bareBlock").clone();
    }
  }

  /**
   * Verify {@code fetchedBlockBytes} against the already-decoded ChainSync {@code expectedHeader}
   * and request {@code point}. Throws {@link ProtocolException} on any mismatch.
   */
  public static VerifiedBlock verify(
      byte[] fetchedBlockBytes, BlockHeader expectedHeader, Point point) {
    return verify(fetchedBlockBytes, expectedHeader, point, 0);
  }

  /**
   * As {@link #verify(byte[], BlockHeader, Point)}, additionally enforcing the receive-side body
   * size ceiling (AR4-02): the header's DECLARED {@code block_body_size} must not exceed {@code
   * maxBlockBodySize}. This is upstream's Praos header rule ({@code bhviewBSize <= maxBodySize},
   * Shelley/Protocol/Praos.hs), on the exact same declared field — so it can never reject a
   * canonical followed block (the network already validated it), only an adversarial leader's
   * oversized header. {@code maxBlockBodySize <= 0} disables it (unwired/tool path), the same
   * posture the ledger deposit checks take. On a Leios ranking block the header declares {@code
   * block_body_size ≈ 0} (its txs live in EBs), so the ceiling is inert there and the real fetch
   * amplification stays bounded by the batch cap — matching upstream, which also bounds only the
   * declared field.
   */
  public static VerifiedBlock verify(
      byte[] fetchedBlockBytes, BlockHeader expectedHeader, Point point, long maxBlockBodySize) {
    Objects.requireNonNull(fetchedBlockBytes, "fetchedBlockBytes");
    Objects.requireNonNull(expectedHeader, "expectedHeader");
    Objects.requireNonNull(point, "point");

    if (maxBlockBodySize > 0 && expectedHeader.bodySize() > maxBlockBodySize) {
      throw new ProtocolException(
          "block-fetch header declares block_body_size "
              + expectedHeader.bodySize()
              + " > maxBlockBodySize "
              + maxBlockBodySize
              + " (BlockSizeTooLarge) at "
              + point);
    }

    if (!expectedHeader.isParsed()) {
      throw new ProtocolException(
          "block-fetch requested an unparsed-era header at "
              + point
              + " (era "
              + expectedHeader.eraIndex()
              + ")");
    }
    verifyPointMatchesHeader(point, expectedHeader);

    BlockView view;
    try {
      view = BlockView.decode(fetchedBlockBytes);
    } catch (RuntimeException decodeFailure) {
      throw new ProtocolException(
          "block-fetch returned an undecodable block at " + point, decodeFailure);
    }
    if (!view.isParsed()) {
      throw new ProtocolException(
          "block-fetch returned an unparsed-era block at "
              + point
              + " (arm "
              + view.eraIndex()
              + ")");
    }

    verifyEra(point, expectedHeader, view);
    verifyHeaderIdentity(point, expectedHeader, view);
    verifyHeaderFields(point, expectedHeader, view.header());
    verifyActualBodySizeCeiling(point, view, maxBlockBodySize);
    verifyBodyHash(point, expectedHeader, view);
    verifyLeiosEnvelope(point, view);

    return new VerifiedBlock(view, BlockView.unwrapFetchedBlock(fetchedBlockBytes));
  }

  /**
   * D-BSIZE (partial): apply the AR4-02 ceiling to the ACTUAL body length, not only to the declared
   * one.
   *
   * <p>The ceiling above compares {@code maxBlockBodySize} against {@code
   * expectedHeader.bodySize()} — a number the block's own author chose. A leader declaring {@code
   * block_body_size = 1} while shipping a megabyte-sized body passes it, and passes the body-hash
   * check too, because the hash commits to the body's bytes and not to the declared length. The
   * receive-side bound was therefore bypassable by under-declaring, which is the half of D-BSIZE
   * this closes: the bound now also binds the bytes actually delivered.
   *
   * <p><b>Why this bounds the received bytes and not the declared-size equality.</b> The received
   * length is not upstream's comparand: `rb-67555-dijkstra-nonseg-330tx.cbor` declares 66 007, the
   * definite framing its header committed, and arrives indefinite in 66 006 bytes. The equality is
   * {@link #verifyDeclaredBodySize}, over {@link BlockView#committedBodySize()}; the caller judges
   * it count-only by default ({@code MonitoredRule.BLOCK_BODY_SIZE}).
   *
   * <p>Inert when {@code maxBlockBodySize <= 0} (unwired / tool path), matching the declared-side
   * ceiling. It can only reject a body that genuinely exceeds the protocol bound, so it cannot
   * false-reject a canonical block.
   */
  private static void verifyActualBodySizeCeiling(
      Point point, BlockView view, long maxBlockBodySize) {
    if (maxBlockBodySize <= 0) {
      return;
    }
    long actual = 0;
    for (byte[] segment : view.bodySegments()) {
      actual += segment.length;
    }
    if (actual > maxBlockBodySize) {
      throw new ProtocolException(
          "block-fetch body is "
              + actual
              + " bytes > maxBlockBodySize "
              + maxBlockBodySize
              + " (declared "
              + view.header().bodySize()
              + ", BlockSizeTooLarge) at "
              + point);
    }
  }

  /**
   * D-BSIZE: upstream BBODY's {@code WrongBlockBodySizeBBODY} — the header's declared {@code
   * block_body_size} must equal {@link BlockView#committedBodySize()}. Throws {@link
   * ProtocolException} naming both values when they differ.
   *
   * <p>Deliberately <b>not</b> part of {@link #verify}: the caller decides whether a violation
   * rejects or is only counted ({@code MonitoredRule.BLOCK_BODY_SIZE}, count-only by default), and
   * it runs once per received block, not on every re-read of a stored one. Call it on a view that
   * {@link #verify} accepted, so the body is known to hash to its header.
   */
  public static void verifyDeclaredBodySize(Point point, BlockView view) {
    long declared = view.header().bodySize();
    long actual = view.committedBodySize();
    if (declared != actual) {
      throw new ProtocolException(
          "block_body_size mismatch at "
              + point
              + ": declared "
              + declared
              + ", actual "
              + actual
              + " ("
              + (view.isNonSegregatedDijkstra()
                  ? "non-segregated body, " + view.bodySegments().get(0).length + " bytes received"
                  : view.bodySegments().size() + " segments")
              + ", WrongBlockBodySizeBBODY)");
    }
  }

  private static void verifyPointMatchesHeader(Point point, BlockHeader expectedHeader) {
    if (point.isOrigin()) {
      return;
    }
    if (point.slotNo() != expectedHeader.slot()) {
      throw new ProtocolException(
          "block-fetch request point slot does not match ChainSync header at " + point);
    }
    if (!Arrays.equals(point.hash(), expectedHeader.headerHash())) {
      throw new ProtocolException(
          "block-fetch request point hash does not match ChainSync header at " + point);
    }
  }

  private static void verifyEra(Point point, BlockHeader expectedHeader, BlockView view) {
    Era headerEra =
        expectedHeader
            .era()
            .orElseThrow(() -> new ProtocolException("unknown ChainSync header era at " + point));
    Era blockEra =
        view.era()
            .orElseThrow(() -> new ProtocolException("unknown fetched block era at " + point));
    if (headerEra != blockEra) {
      throw new ProtocolException(
          "block-fetch era mismatch at "
              + point
              + ": ChainSync="
              + headerEra.displayName()
              + " BlockFetch="
              + blockEra.displayName());
    }
  }

  private static void verifyHeaderIdentity(
      Point point, BlockHeader expectedHeader, BlockView view) {
    if (!Arrays.equals(view.headerHash(), expectedHeader.headerHash())) {
      throw new ProtocolException("block-fetch returned the wrong block at " + point);
    }
  }

  private static void verifyHeaderFields(
      Point point, BlockHeader expectedHeader, BlockHeader fetchedHeader) {
    if (fetchedHeader.blockNo() != expectedHeader.blockNo()) {
      throw new ProtocolException("block-fetch block number mismatch at " + point);
    }
    if (fetchedHeader.slot() != expectedHeader.slot()) {
      throw new ProtocolException("block-fetch slot mismatch at " + point);
    }
    if (!Arrays.equals(fetchedHeader.prevHash(), expectedHeader.prevHash())) {
      throw new ProtocolException("block-fetch prev hash mismatch at " + point);
    }
    if (fetchedHeader.bodySize() != expectedHeader.bodySize()) {
      throw new ProtocolException("block-fetch body size mismatch at " + point);
    }
    if (!Arrays.equals(fetchedHeader.bodyHash(), expectedHeader.bodyHash())) {
      throw new ProtocolException("block-fetch header body hash mismatch at " + point);
    }
  }

  /**
   * The half of upstream {@code blockMatchesHeader} that the body hash does not cover
   * (ouroboros-consensus {@code 840e789b} {@code Shelley/Ledger/Block.hs:224-236}): the header cert
   * bit equals the body's certificate, and a body does not carry both a certificate and
   * transactions. A CertRB's wire body is empty, which is why folding its transactions before the
   * closure agrees with upstream. A body that carries both is structurally invalid, so the fold
   * never sees it.
   *
   * <p>The fold sink observes the same shape and rejects it only when {@code
   * cardano.bean.leios.cert.structural.enforce} is set. This gate refuses it on every peer fetch. A
   * header the active header rules cannot re-read skips the bit comparison; the certificate-XOR
   * transactions check does not need that re-read.
   */
  private static void verifyLeiosEnvelope(Point point, BlockView view) {
    Optional<DijkstraNonSegregatedBody.LeiosEnvelope> envelope = view.leiosEnvelope();
    if (envelope.isEmpty()) {
      return;
    }
    DijkstraNonSegregatedBody.LeiosEnvelope facts = envelope.get();
    if (facts.certificate() && facts.transactions()) {
      throw new ProtocolException(
          "block-fetch CertRB carries both a leios certificate and transactions at "
              + point
              + " (blockMatchesHeader: a certificate instead of transactions, never both)");
    }
    Boolean headerCert = headerContainsLeiosCert(view);
    if (headerCert != null && headerCert != facts.certificate()) {
      throw new ProtocolException(
          "block-fetch leios certificate bit does not match the body at "
              + point
              + ": header "
              + headerCert
              + ", body "
              + facts.certificate()
              + " (blockMatchesHeader)");
    }
  }

  /**
   * The header's {@code leios_certified} bit, or {@code null} when the active header rules cannot
   * re-read this header. A 10-field header has no bit and answers {@code false}.
   */
  private static Boolean headerContainsLeiosCert(BlockView view) {
    try {
      return PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(view.headerCbor())), view.eraIndex())
          .leiosCertified();
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  private static void verifyBodyHash(Point point, BlockHeader expectedHeader, BlockView view) {
    // ACCEPT-EITHER (#199): a non-segregated Dijkstra body verifies if it hashes to the header
    // under
    // EITHER the verbatim (indefinite-committed, block 66035's class) or the definite-rewritten
    // (definite-committed, block 67555's class) framing — the live magic-164 chain carries both. A
    // definite-only check rejected the indefinite-committed half and re-stranded the leios
    // producer.
    if (!view.bodyHashMatches(expectedHeader.bodyHash())) {
      // Instrumentation (#184): dump the declared vs computed hash and the full body structure so a
      // live divergence pins WHICH construction/segment differs (e.g. a codec that missed the
      // Conway→Dijkstra non-segregated body reshaping) instead of just "mismatch".
      throw new ProtocolException(
          "block-fetch body hash mismatch at "
              + point
              + " — computed="
              + HexFormat.of().formatHex(view.computedBodyHash())
              + " declared="
              + HexFormat.of().formatHex(expectedHeader.bodyHash())
              + "\n"
              + view.bodyHashDiagnostics());
    }
  }
}
