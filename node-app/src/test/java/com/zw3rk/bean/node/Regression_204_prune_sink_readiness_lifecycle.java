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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for #204 — the forge's mempool-readiness point must track the prune sink's actual
 * reconciliation lifecycle, in every order {@code ReorgCoordinator} can drive it.
 *
 * <p>The point is withdrawn ({@code null}) whenever the held set is known to trail the chain, and
 * republished only once prune/revalidate has genuinely caught up. Two failure modes are pinned here
 * because both silently stop a producer forging <em>anything</em>:
 *
 * <ul>
 *   <li>never republishing after a bracket that applied no block — a pure-rollback reorg;
 *   <li>republishing a point the held set was never reconciled with.
 * </ul>
 */
final class Regression_204_prune_sink_readiness_lifecycle {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot, int hashByte) {
    return new LedgerPoint(slot, filled(32, hashByte));
  }

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_204_prune_sink_readiness_lifecycle.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  // -----------------------------------------------------------------------------------------
  // The real ReorgCoordinator order for a pure rollback: heal OUTSIDE the bracket, then an
  // empty bracket. This is the sequence that stranded the producer.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) outside-rollback then an EMPTY batch must leave the forge ready, not stranded")
  void outsideRollbackThenEmptyBatchKeepsReadiness() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    LedgerPoint tip = point(1_000, 0xAA);
    LedgerPoint ancestor = point(900, 0xA0);
    mempool.publishRevalidatedAt(tip);

    // ReorgCoordinator's heal path: the rollback runs OUTSIDE the bracket and reconciles the held
    // set at the common ancestor, publishing it.
    sink.rollbackTo(ancestor);
    assertEquals(ancestor, mempool.revalidatedAt(), "the outside rollback reconciled at ancestor");

    // Then the bracket opens and closes with no block applied (the losing fork had nothing to
    // re-apply). Withdrawing readiness for the bracket is correct; failing to restore it is not —
    // that leaves the producer unable to forge until some unrelated block arrives.
    sink.beginReorgBatch();
    assertNull(mempool.revalidatedAt(), "readiness is withheld for the duration of the bracket");
    sink.endReorgBatch();

    assertEquals(
        ancestor,
        mempool.revalidatedAt(),
        "an empty bracket must restore the point the rollback already reconciled");
  }

  @Test
  @DisplayName("(+) a rollback INSIDE the bracket is the point restored at close")
  void inBatchRollbackIsRestoredAtClose() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    LedgerPoint tip = point(2_000, 0xB1);
    LedgerPoint ancestor = point(1_900, 0xB0);
    mempool.publishRevalidatedAt(tip);

    sink.beginReorgBatch();
    assertNull(mempool.revalidatedAt(), "withheld on open");
    sink.rollbackTo(ancestor); // ReorgCoordinator's pre-loop rollback, inside the bracket
    assertNull(mempool.revalidatedAt(), "still withheld — the bracket is not finished");
    sink.endReorgBatch();

    assertEquals(
        ancestor, mempool.revalidatedAt(), "the in-bracket rollback point wins over the pre-open one");
  }

  // -----------------------------------------------------------------------------------------
  // Ordinary forward apply outside a bracket.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(+) a real applied block publishes its own point once its prune completes")
  void appliedBlockPublishesItsPoint() throws IOException {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    LedgerPoint applied = point(3_000, 0xC1);

    sink.applyBlock(applied, fixture("/block/preview-conway-block-txs.cbor"));

    assertEquals(
        applied,
        mempool.revalidatedAt(),
        "a decoded, pruned block leaves the held set reconciled at exactly that point");
  }

  @Test
  @DisplayName("(−) a block whose body cannot be folded leaves readiness withdrawn")
  void undecodableBlockLeavesReadinessWithdrawn() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(point(3_500, 0xC0));

    sink.applyBlock(point(3_501, 0xC1), new byte[] {(byte) 0xFF});

    assertNull(
        mempool.revalidatedAt(),
        "the sink skips a body it cannot decode, so it must not claim a reconciliation that never"
            + " happened — nor leave the previous point standing, which the block has invalidated");
  }

  @Test
  @DisplayName("(+) a NON-empty batch flush publishes the chunk's last block, not an earlier one")
  void nonEmptyBatchFlushPublishesTheLastBlockOfTheChunk() throws IOException {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    byte[] body = fixture("/block/preview-conway-block-txs.cbor");
    LedgerPoint first = point(6_000, 0xF4);
    LedgerPoint last = point(6_001, 0xF5);

    sink.beginReorgBatch();
    sink.applyBlock(first, body);
    assertNull(mempool.revalidatedAt(), "the prune is deferred, so nothing is reconciled mid-chunk");
    sink.applyBlock(last, body);
    assertNull(mempool.revalidatedAt(), "still deferred");
    sink.endReorgBatch();

    assertEquals(
        last,
        mempool.revalidatedAt(),
        "the single flush reconciles against the fully-folded chunk, so the point is its LAST"
            + " block — naming the first would claim less than was actually applied");
  }

  @Test
  @DisplayName("(−) readiness is withdrawn the moment a bracket opens, before any block is applied")
  void openingABracketWithdrawsReadinessImmediately() {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    mempool.publishRevalidatedAt(point(4_000, 0xD1));

    sink.beginReorgBatch();

    assertNull(
        mempool.revalidatedAt(),
        "during a reorg the held set trails the chain, so the forge must be held off from the"
            + " first instant — not only once the first block of the chunk lands");
  }

  @Test
  @DisplayName("the published point cannot be retargeted through the caller's array")
  void publishedPointIsNotALiveAliasOfTheCallers() {
    Mempool mempool = armed();
    LedgerPoint published = point(5_000, 0xE1);
    LedgerPoint expected = point(5_000, 0xE1);
    mempool.publishRevalidatedAt(published);
    assertNotNull(mempool.revalidatedAt());

    // LedgerPoint clones its hash at CONSTRUCTION, but hash() hands back the internal array — so a
    // caller that keeps its instance can still mutate it afterwards. If the mempool retained that
    // instance, this would silently repoint the forge's readiness signal at a different block and
    // release the forge onto a tip nothing was reconciled with.
    Arrays.fill(published.hash(), (byte) 0x00);
    assertEquals(
        expected,
        mempool.revalidatedAt(),
        "readiness must not be steerable through the array the caller still holds");

    // Symmetrically, the diagnostic getter must not hand out a lever either.
    Arrays.fill(mempool.revalidatedAt().hash(), (byte) 0x00);
    assertEquals(
        expected, mempool.revalidatedAt(), "the getter must return a copy, not the live signal");
  }
}
