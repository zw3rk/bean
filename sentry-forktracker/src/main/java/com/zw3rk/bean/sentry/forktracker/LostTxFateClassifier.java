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
package com.zw3rk.bean.sentry.forktracker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Classifies the fate of the transactions stranded on a <b>losing</b> (orphaned) fork branch
 * (design §C.3). When a fork resolves, the loser branch's blocks are abandoned; this asks, for each
 * transaction those blocks carried, what happened to it on the <b>winning</b> chain:
 *
 * <ul>
 *   <li>{@link Fate#REINCLUDED} — the same {@code tx_id} reappears in a later winning-chain block
 *       (the mempool simply re-mined it; the funds moved as intended).
 *   <li>{@link Fate#CONFLICTING} — a <em>different</em> winning-chain tx spent one of the lost tx's
 *       inputs, so it can <b>never</b> be re-included (a double-spend the loser branch lost).
 *   <li>{@link Fate#ORPHANED} — neither: the id never reappears and none of its inputs were
 *       contended on the winning chain (within the window the caller supplied).
 * </ul>
 *
 * <p>This is a <b>pure function</b> over synthetic tx-id / input sets — no I/O, no node, fully
 * unit-testable. The precedence is deliberate: <b>reinclusion wins over conflict</b>. If the same
 * id is on the winning chain, the tx made it (even if it appears to "self-spend" an input we also
 * see contended) — same-id evidence is unambiguous, so we never mislabel a re-included tx as a
 * conflict.
 *
 * <p><b>Live feed is infra-gated.</b> The per-block tx-id and input (outref) sets live in the block
 * <em>bodies</em> (R2 / the enricher's {@code block_contents}), not in the header feed this module
 * replays. So this classifier is the buildable, testable seam; wiring the real winning-chain
 * tx-set/input-set feed into it is a follow-on (design §C status note).
 */
public final class LostTxFateClassifier {

  private LostTxFateClassifier() {}

  /** The fate of a transaction that was on a losing fork branch. */
  public enum Fate {
    REINCLUDED,
    ORPHANED,
    CONFLICTING;

    /** The lower-case ClickHouse {@code fate} column value. */
    public String wire() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /**
   * One winning-chain block, as seen from the bodies: the transaction ids it contains and, per tx,
   * the set of input outrefs it spends (used only for the conflict test; may be empty when input
   * extraction is unavailable, in which case no tx is ever classified {@code CONFLICTING}).
   *
   * @param blockHash the winning block's hash (hex)
   * @param txIds the real Cardano tx-ids in this block
   * @param spentInputsByTx per-tx spent outrefs (e.g. {@code "<txid>#<ix>"}); may be empty
   */
  public record WinningBlock(
      String blockHash, Set<String> txIds, Map<String, Set<String>> spentInputsByTx) {
    public WinningBlock {
      txIds = Set.copyOf(txIds);
      spentInputsByTx = Map.copyOf(spentInputsByTx);
    }
  }

  /**
   * The classified fate of one lost transaction — one structured row per tx, ready to render to
   * {@code sentry.tx_lost_fate}.
   *
   * @param network the network tag
   * @param forkId the fork anchor (common ancestor) identifying the fork this loss belongs to
   * @param losingBlockHash the orphaned block that carried this tx
   * @param txId the lost transaction id
   * @param fate {@link Fate#REINCLUDED} / {@link Fate#ORPHANED} / {@link Fate#CONFLICTING}
   * @param winningBlockHash the winning block that re-included it (REINCLUDED) or contended its
   *     input (CONFLICTING); {@code ""} for ORPHANED
   */
  public record TxFate(
      String network,
      String forkId,
      String losingBlockHash,
      String txId,
      Fate fate,
      String winningBlockHash) {

    /** One JSON object on a line — matches the {@code sentry.tx_lost_fate} columns. */
    public String toJson() {
      StringBuilder b = new StringBuilder(160);
      b.append("{\"network\":\"").append(network).append('"');
      b.append(",\"fork_id\":\"").append(forkId).append('"');
      b.append(",\"losing_block_hash\":\"").append(losingBlockHash).append('"');
      b.append(",\"tx_id\":\"").append(txId).append('"');
      b.append(",\"fate\":\"").append(fate.wire()).append('"');
      b.append(",\"winning_block_hash\":\"").append(winningBlockHash).append('"');
      return b.append('}').toString();
    }
  }

  /**
   * Classify every tx of a losing block against the winning chain's subsequent blocks.
   *
   * @param network the network tag
   * @param forkId the fork anchor (common ancestor) hash
   * @param losingBlockHash the orphaned block whose txs we classify
   * @param lostTxIds the tx-ids carried by the losing block (in block order)
   * @param lostTxInputs per-lost-tx spent outrefs; supply an empty map when inputs are unknown
   *     (then no tx can be {@code CONFLICTING})
   * @param winningChain the winning chain's subsequent blocks, in chain order
   * @return one {@link TxFate} per lost tx, in input order
   */
  public static List<TxFate> classify(
      String network,
      String forkId,
      String losingBlockHash,
      List<String> lostTxIds,
      Map<String, Set<String>> lostTxInputs,
      List<WinningBlock> winningChain) {
    List<TxFate> out = new ArrayList<>(lostTxIds.size());
    for (String txId : lostTxIds) {
      out.add(
          classifyOne(
              network,
              forkId,
              losingBlockHash,
              txId,
              lostTxInputs.getOrDefault(txId, Set.of()),
              winningChain));
    }
    return out;
  }

  // Walk the winning chain once. Reinclusion (same id) is checked first and short-circuits — it is
  // the strongest signal. Only if the id never reappears do we look for a *different* tx spending
  // one of this tx's inputs (a conflict). Otherwise the tx is orphaned.
  private static TxFate classifyOne(
      String network,
      String forkId,
      String losingBlockHash,
      String txId,
      Set<String> myInputs,
      List<WinningBlock> winningChain) {
    String conflictBlock = "";
    for (WinningBlock wb : winningChain) {
      if (wb.txIds().contains(txId)) {
        return new TxFate(network, forkId, losingBlockHash, txId, Fate.REINCLUDED, wb.blockHash());
      }
      // Note the *first* conflict but keep scanning — a later block might still re-include the id,
      // which always wins. We record the earliest contended block as the conflict witness.
      if (conflictBlock.isEmpty() && !myInputs.isEmpty()) {
        for (var e : wb.spentInputsByTx().entrySet()) {
          // Skip a same-id spend: that is the lost tx itself, not a conflicting one.
          if (!e.getKey().equals(txId) && intersects(e.getValue(), myInputs)) {
            conflictBlock = wb.blockHash();
            break;
          }
        }
      }
    }
    return conflictBlock.isEmpty()
        ? new TxFate(network, forkId, losingBlockHash, txId, Fate.ORPHANED, "")
        : new TxFate(network, forkId, losingBlockHash, txId, Fate.CONFLICTING, conflictBlock);
  }

  private static boolean intersects(Set<String> a, Set<String> b) {
    // Iterate the smaller set for the membership probe.
    Set<String> small = a.size() <= b.size() ? a : b;
    Set<String> big = small == a ? b : a;
    for (String x : small) {
      if (big.contains(x)) {
        return true;
      }
    }
    return false;
  }
}
