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

/**
 * Header-derived block size locli records as {@code AdoptedBlock.blockSize} and {@code
 * CompletedBlockFetch.size}.
 *
 * <p>Shelley {@code estimateBlockSize} is {@code 7} (CBOR-in-CBOR tag, enough for a block up to
 * 2<sup>32</sup>-1 bytes) plus {@code 1} ({@code encodeListLen}) plus the serialised header size
 * plus the body size declared in the header
 * (ouroboros-consensus {@code Shelley/Node/Serialisation.hs}). Conway and Dijkstra go through the
 * hard-fork combinator, which adds {@code 2}
 * (ouroboros-consensus {@code Cardano/Node.hs} {@code estimateHfcBlockSize}). Bean benchmark
 * blocks are Conway or Dijkstra, so this is that sum. {@link BlockHeader#rawHeader()} for those
 * eras is the era-resolved header, the same bytes whose length is {@code pHeaderSize}; {@link
 * BlockHeader#bodySize()} is the declared body size.
 */
public final class BlockSizeEstimate {

  private BlockSizeEstimate() {}

  /**
   * Conway or Dijkstra block size. {@code headerSize} is {@code rawHeader.length}. {@code
   * declaredBodySize} is the header's body-size field, not the received body length.
   */
  public static long conwayOrDijkstra(int headerSize, long declaredBodySize) {
    if (headerSize < 0 || declaredBodySize < 0) {
      throw new IllegalArgumentException(
          "negative size header=" + headerSize + " body=" + declaredBodySize);
    }
    return 7L + 1L + headerSize + declaredBodySize + 2L;
  }

  /** {@link #conwayOrDijkstra(int, long)} for a parsed Conway or Dijkstra header. */
  public static long conwayOrDijkstra(BlockHeader header) {
    if (header.eraIndex() != BlockHeader.CONWAY_ERA
        && header.eraIndex() != BlockHeader.DIJKSTRA_ERA) {
      throw new IllegalArgumentException("block size estimate is Conway/Dijkstra only");
    }
    return conwayOrDijkstra(header.rawHeader().length, header.bodySize());
  }
}
