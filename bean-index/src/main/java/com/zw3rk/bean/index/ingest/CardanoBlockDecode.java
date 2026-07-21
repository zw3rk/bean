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

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.leios.RbLeios;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Shared canonical ranking-block decode for Conway and the staged Dijkstra/Leios prototype shape.
 */
final class CardanoBlockDecode {

  private static final byte[] CBOR_NULL = new byte[] {(byte) 0xf6};
  private static final byte[] CBOR_EMPTY_ARRAY = new byte[] {(byte) 0x80};

  private CardanoBlockDecode() {}

  static Optional<IngestBlock> decode(byte[] blockBytes, IndexPoint point, long blockNo) {
    try {
      return decode(BlockView.decode(blockBytes), point, blockNo);
    } catch (RuntimeException badBlock) {
      return Optional.empty();
    }
  }

  static Optional<IngestBlock> decode(BlockView view, IndexPoint point, long blockNo) {
    try {
      if (!view.isParsed() || view.header() == null) {
        return Optional.empty();
      }
      // ACCEPT-EITHER (#199): a non-segregated Dijkstra body verifies under verbatim OR
      // definite-rewrite framing, so the indexer does not silently drop the indefinite-committed
      // half of the mixed magic-164 chain. Conway/segregated fall back to the merkle equality.
      if (!view.bodyHashMatches(view.header().bodyHash())) {
        return Optional.empty();
      }
      if (view.isConway()) {
        ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
        return Optional.of(
            new IngestBlock(
                point,
                blockNo,
                body.transactions(),
                (int) view.header().protocolMajor(),
                (int) view.header().protocolMinor()));
      }
      return decodeDijkstra(view, point, blockNo);
    } catch (RuntimeException badBlock) {
      return Optional.empty();
    }
  }

  static Optional<List<BlockTransaction>> dijkstraTransactions(BlockView view) {
    try {
      if (!view.isDijkstra()
          || view.header() == null
          || view.bodySegments().size() != 6
          || !view.bodyHashMatches(view.header().bodyHash())) {
        return Optional.empty();
      }
      return Optional.of(ConwayBlockBody.decode(view.bodySegments().subList(0, 4)).transactions());
    } catch (RuntimeException badBlock) {
      return Optional.empty();
    }
  }

  private static Optional<IngestBlock> decodeDijkstra(
      BlockView view, IndexPoint point, long blockNo) {
    if (view.bodySegments().size() != 6) {
      return Optional.empty();
    }
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments().subList(0, 4));
    RbLeios rbLeios =
        new RbLeios(
            strictMaybe(view.bodySegments().get(4)), strictMaybe(view.bodySegments().get(5)));
    return Optional.of(
        new IngestBlock(
            point,
            blockNo,
            body.transactions(),
            (int) view.header().protocolMajor(),
            (int) view.header().protocolMinor(),
            Optional.of(rbLeios)));
  }

  static Optional<byte[]> strictMaybe(byte[] cbor) {
    if (Arrays.equals(cbor, CBOR_NULL) || Arrays.equals(cbor, CBOR_EMPTY_ARRAY)) {
      return Optional.empty();
    }
    return Optional.of(cbor.clone());
  }
}
