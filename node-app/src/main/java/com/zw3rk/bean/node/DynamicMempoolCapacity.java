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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.function.LongSupplier;

/**
 * w45a: bean's mirror of upstream's dynamic mempool capacity ({@code Mempool/Capacity.hs:54-93},
 * {@code computeMempoolCapacity} with {@code NoMempoolCapacityBytesOverride}): {@code 2 × (block
 * capacity + endorser-block reservation)}, recomputed whenever the governing parameters change.
 *
 * <p>The block capacity is the governed {@code maxBlockBodySize − 1024}, under Leios too (the
 * Leios {@code sizeRb} only before any enactment). The EB reservation exists only under Leios and
 * only while a quorum is reachable
 * ({@code ebCapacityTxMeasure} is zero otherwise, {@code Shelley/Ledger/Mempool.hs:1010-1012},
 * {@code leiosQuorumPossible :888-899}): with no reachable quorum the sizing falls back to Praos.
 * Bytes only: upstream's ex-units and ref-script dimensions are not mirrored (C, deferred).
 *
 * <p>Installed on the {@link Mempool} only when no explicit override was given ({@code
 * --mempool-capacity-bytes}, {@code -Dcardano.bean.mempool.bytes}); an override is a fixed budget.
 */
final class DynamicMempoolCapacity implements Mempool.DynamicCapacity {

  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private final boolean leios;
  private final LongSupplier bootBlockBytes;
  private volatile LongSupplier rankingBlockBytes;
  private volatile LongSupplier ebReservation;
  private volatile long last = -1;

  /**
   * @param leios a {@code --leios} node on a Leios wire (Leios sizing) or a stock one
   * @param bootBlockBytes the stock block body size at boot, used until a parameter change is seen
   * @param bootRankingBlockBytes Leios {@code sizeRb} at boot (ignored when not {@code leios})
   * @param bootEbReservation Leios {@code sizeEbTx} at boot (ignored when not {@code leios})
   */
  DynamicMempoolCapacity(
      boolean leios,
      LongSupplier bootBlockBytes,
      long bootRankingBlockBytes,
      long bootEbReservation) {
    this.leios = leios;
    this.bootBlockBytes = bootBlockBytes;
    this.rankingBlockBytes = () -> bootRankingBlockBytes;
    this.ebReservation = () -> bootEbReservation;
  }

  /** Upstream's formula: two units of (block capacity + EB reservation). */
  static long capacity(long blockBytes, long ebReservationBytes) {
    return 2L * ((blockBytes - FullNodeMain.FIXED_BLOCK_BODY_OVERHEAD) + ebReservationBytes);
  }

  /**
   * Follow the producer's live Leios parameters and committee instead of the boot ones: {@code
   * rankingBlockBytes} is the governed {@code sizeRb}, {@code ebReservation} the quorum-gated EB
   * reservation (0 while no quorum is reachable).
   */
  void attachLeios(LongSupplier rankingBlockBytes, LongSupplier ebReservation) {
    this.rankingBlockBytes = rankingBlockBytes;
    this.ebReservation = ebReservation;
  }

  boolean isLeios() {
    return leios;
  }

  @Override
  public long capacityBytes(ProtocolParams enacted) {
    long bytes;
    String source;
    try {
      if (leios) {
        long eb = ebReservation.getAsLong();
        // The governed maxBlockBodySize wins over the fixed Shelley-genesis sizeRb (upstream's
        // Dijkstra block part is ppMaxBBSize − overhead); sizeRb only before any enactment.
        long rb =
            enacted != null && enacted.maxBlockBodySize() > 0
                ? enacted.maxBlockBodySize()
                : rankingBlockBytes.getAsLong();
        bytes = capacity(rb, eb);
        source = eb > 0 ? "Leios: 2 × (block + EB)" : "Praos fallback, no EB reservation";
      } else {
        long body = enacted != null ? enacted.maxBlockBodySize() : bootBlockBytes.getAsLong();
        bytes = FullNodeMain.stockMempoolCapacityBytes(body);
        source = "2 × (maxBlockBodySize " + body + " − 1024)";
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "mempool capacity not recomputed: " + e.getMessage());
      return last > 0 ? last : 0;
    }
    long was = last;
    last = bytes;
    if (was > 0 && was != bytes) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌿 mempool capacity recomputed: %d → %d bytes (%s; upstream dynamic sizing)",
              was, bytes, source));
    }
    return bytes;
  }
}
