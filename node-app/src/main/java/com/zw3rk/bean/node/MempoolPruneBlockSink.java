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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link BlockSink} that keeps the shared mempool consistent with the adopted chain: on each
 * adopted block it drops the transactions that block confirmed and revalidates the rest against the
 * now-current live UTxO.
 *
 * <p><b>Why this exists.</b> {@code FullNodeMain}'s multi-peer follow path prunes the mempool
 * <em>only when bean itself forges</em> ({@code onForged}). It never pruned the mempool on adopting
 * <em>other</em> nodes' blocks — so between bean's (infrequent) leader slots the mempool
 * accumulated every transaction pulled over N2N {@code TxSubmission2}, including transactions that
 * other pools already confirmed on-chain. The forge then dumps the whole accumulated set into a
 * block (e.g. 177 txs where the network's blocks carried 2), and those already-spent inputs make
 * the block <b>invalid</b> — so the network rejects it and every bean block orphaned. This sink
 * closes that gap, mirroring {@code NodeFollower}'s single-peer prune (setCurrentSlot → remove →
 * revalidate).
 *
 * <p><b>Ordering.</b> Must run <em>after</em> the UTxO sink in the composite so {@code revalidate}
 * sees the block's spends (and, on rollback, the restored UTxO). Best-effort and defensive: a
 * decode failure is logged and skipped — it must never stall the follow loop (cf. {@code
 * LedgerStateTracker}).
 */
public final class MempoolPruneBlockSink implements BlockSink {

  private final Mempool mempool;

  public MempoolPruneBlockSink(Mempool mempool) {
    this.mempool = mempool;
  }

  /**
   * The transaction ids confirmed by a raw ranking block — Conway <em>or</em> Dijkstra (arm-8
   * Leios); empty for any other era or an undecodable block. Dijkstra is the magic-164 tip: gating
   * on {@code isConway()} alone returned no ids for every Dijkstra block, so the follow path never
   * pruned confirmed txs and the mempool grew unbounded to its byte budget and wedged admission
   * (#133).
   */
  static List<byte[]> blockTxIds(byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isParsed()) { // parsed == Conway or Dijkstra; other eras carry no Conway body here
      return List.of();
    }
    // Both eras carry the four Conway segwit body segments first; Dijkstra appends two Leios
    // StrictMaybe segments (announced EB + certificate) that hold no transactions. subList(0, 4) is
    // the whole list for a Conway block (exactly four segments) and the Conway body for a Dijkstra
    // one — matching NodeFollower's single-peer prune path.
    ConwayBlockBody body = ConwayBlockBody.decode(block.bodySegments().subList(0, 4));
    List<byte[]> ids = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      ids.add(bt.tx().txId());
    }
    return ids;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    try {
      List<byte[]> ids = blockTxIds(rawBlock);
      // Advance the mempool's validity-interval clock, drop the txs this block confirmed, then
      // revalidate the remainder against the now-current live UTxO (dropping any whose inputs this
      // block spent, so we stop re-diffusing — and re-forging — them).
      mempool.setCurrentSlot(point.slot());
      if (!ids.isEmpty()) {
        mempool.remove(ids);
      }
      mempool.revalidate();
    } catch (RuntimeException e) {
      System.err.println("mempool-prune: skipping block whose body failed to decode: " + e);
    }
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    // Inputs the rolled-back blocks spent are live again; re-check the mempool against the restored
    // UTxO so now-valid transactions are kept. The UTxO sink rolls back first (it precedes this
    // sink in the composite), so revalidate sees the restored state.
    try {
      mempool.revalidate();
    } catch (RuntimeException e) {
      System.err.println("mempool-prune: rollback revalidate skipped: " + e);
    }
  }
}
