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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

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
    Objects.requireNonNull(fetchedBlockBytes, "fetchedBlockBytes");
    Objects.requireNonNull(expectedHeader, "expectedHeader");
    Objects.requireNonNull(point, "point");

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
    verifyBodyHash(point, expectedHeader, view);

    return new VerifiedBlock(view, BlockView.unwrapFetchedBlock(fetchedBlockBytes));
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
