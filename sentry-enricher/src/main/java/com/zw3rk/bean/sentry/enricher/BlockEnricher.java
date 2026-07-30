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
package com.zw3rk.bean.sentry.enricher;

import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Extracts a captured block's tx-ids — the enrichment the edge defers (§2): the lightweight edge
 * spools the raw block bytes but never links the ledger codec, so the central enricher decodes them
 * here with bean's own era-aware {@link BlockView} and the immutable {@link
 * LedgerTransactionProjection}. The projection computes each transaction id as {@code Blake2b-256}
 * of its body.
 *
 * <p>Decode-tolerant: a non-Conway or malformed block yields empty rather than throwing, so a
 * single bad object never stalls the scan.
 */
public final class BlockEnricher {

  private BlockEnricher() {}

  /**
   * Decode {@code rawBlock} (the same bytes block-fetch returns) into its {@link BlockContents}.
   */
  public static Optional<BlockContents> enrich(String blockCborSha256, byte[] rawBlock) {
    try {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isConway()) {
        return Optional.empty(); // only the Conway era is decodable here
      }
      List<LedgerTransactionProjection.TransactionView> transactions =
          LedgerTransactionProjection.fromBlockSegments(view.bodySegments());
      List<String> txIds =
          transactions.stream().map(tx -> HexFormat.of().formatHex(tx.txId())).toList();
      return Optional.of(
          new BlockContents(
              HexFormat.of().formatHex(view.headerHash()),
              blockCborSha256,
              view.header().slot(),
              view.header().blockNo(),
              txIds.size(),
              txIds));
    } catch (RuntimeException undecodable) {
      return Optional.empty();
    }
  }
}
