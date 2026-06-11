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
package com.zw3rk.bean.wallet.engine;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The wallet's confirmed transaction history, built block-by-block as the chain is followed. Pure,
 * single-threaded state (the {@link ChainFollower} owns the only instance and feeds it on its
 * follow thread), so it is directly unit-testable without any I/O.
 *
 * <p>For each rolled-forward block it records the transactions that touch the wallet — an output to
 * one of our addresses (value in) or an input spending a UTxO we know is ours (value out) — keeping
 * a bounded window (~k) of per-block entries so a rollback can drop the affected blocks. It tracks
 * the value of our outputs as it sees them (seeded with the current UTxO set), so a transaction
 * spending a UTxO that itself appeared earlier in the followed history is recognised as ours.
 */
final class ChainHistory {

  private static final HexFormat HEX = HexFormat.of();

  private final int maxBlocks;
  private final Map<String, Integer> ourAddrToAccount; // our address (hex) -> account
  private final Map<String, Long> ourUtxoValues; // our UTxO key ("txid#ix") -> lovelace
  // Only blocks that touch the wallet are stored (newest last), so the bounded window measures
  // wallet activity rather than chain depth — a long quiet stretch never evicts real transactions.
  private final Deque<Block> blocks = new ArrayDeque<>();
  // History loaded from disk: settled transactions, older than anything this session follows, never
  // rolled back (a reorg only reaches this session's recent blocks). Shown beneath the live blocks.
  private final List<TxHistory.Tx> preloadedTxs;
  private long highestBlockNo; // highest block applied (any block), for idempotency
  private long tipBlockNo;

  private record Block(long blockNo, long slot, List<TxHistory.Tx> txs) {}

  ChainHistory(Map<String, Integer> ourAddrToAccount, Map<String, Long> seedUtxos, int maxBlocks) {
    this(ourAddrToAccount, seedUtxos, maxBlocks, TxHistory.EMPTY);
  }

  /** As above, but resuming from a persisted snapshot (its transactions + known UTxO values). */
  ChainHistory(
      Map<String, Integer> ourAddrToAccount,
      Map<String, Long> seedUtxos,
      int maxBlocks,
      TxHistory preloaded) {
    this.ourAddrToAccount = Map.copyOf(ourAddrToAccount);
    this.ourUtxoValues = new HashMap<>(seedUtxos);
    this.ourUtxoValues.putAll(preloaded.knownValues()); // restore values of UTxOs seen before
    this.maxBlocks = maxBlocks;
    this.preloadedTxs = List.copyOf(preloaded.txs());
    this.tipBlockNo = preloaded.tipBlockNo();
    this.highestBlockNo =
        preloaded.txs().stream().mapToLong(TxHistory.Tx::blockNo).max().orElse(0L);
  }

  /** Record the wallet-relevant transactions in a rolled-forward block. */
  void applyBlock(long blockNo, long slot, ConwayBlockBody body, long tipBlockNoNow) {
    // Idempotent per height: ignore a block at or below the highest we've applied (a re-fetch).
    if (blockNo <= highestBlockNo) {
      tipBlockNo = Math.max(tipBlockNo, tipBlockNoNow);
      return;
    }
    highestBlockNo = blockNo;
    List<TxHistory.Tx> relevant = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      Transaction tx = bt.tx();
      String txId = HEX.formatHex(ConwayTx.txId(bt.bodyBytes()));

      long myOut = 0;
      Set<Integer> accounts = new HashSet<>();
      List<MempoolView.Out> outputs = new ArrayList<>();
      List<Transaction.Output> txOuts = tx.outputs();
      for (int i = 0; i < txOuts.size(); i++) {
        Transaction.Output o = txOuts.get(i);
        String addr = HEX.formatHex(o.address());
        Integer account = ourAddrToAccount.get(addr);
        boolean ours = account != null;
        if (ours) {
          myOut += o.value().coin();
          accounts.add(account);
        }
        outputs.add(new MempoolView.Out(txId + "#" + i, addr, o.value().coin(), ours));
      }

      long myIn = 0;
      List<String> inputs = new ArrayList<>();
      for (Transaction.Input in : tx.inputs()) {
        String key = HEX.formatHex(in.txId()) + "#" + in.index();
        inputs.add(key);
        Long v = ourUtxoValues.get(key);
        if (v != null) {
          myIn += v;
        }
      }

      if (myOut > 0 || myIn > 0) {
        relevant.add(
            new TxHistory.Tx(txId, blockNo, tx.fee(), myOut - myIn, accounts, inputs, outputs));
        for (MempoolView.Out o : outputs) {
          if (o.ours()) {
            ourUtxoValues.put(o.key(), o.lovelace()); // a downstream tx spending it is now ours too
          }
        }
      }
    }
    // Only store blocks that touch the wallet (see the field comment).
    if (!relevant.isEmpty()) {
      blocks.addLast(new Block(blockNo, slot, relevant));
      while (blocks.size() > maxBlocks) {
        blocks.removeFirst(); // oldest activity beyond the window
      }
    }
    tipBlockNo = Math.max(tipBlockNo, tipBlockNoNow);
  }

  /** Drop blocks newer than {@code slot} on a chain rollback, reversing their effect. */
  void rollbackTo(long slot) {
    while (!blocks.isEmpty() && blocks.peekLast().slot() > slot) {
      Block dropped = blocks.removeLast();
      for (TxHistory.Tx tx : dropped.txs()) {
        for (MempoolView.Out o : tx.outputs()) {
          if (o.ours()) {
            ourUtxoValues.remove(o.key());
          }
        }
      }
    }
    // Allow the re-sent blocks of a reorg to be applied again (their height is no longer "seen").
    highestBlockNo = blocks.isEmpty() ? 0 : blocks.peekLast().blockNo();
  }

  /** The history as an immutable snapshot, newest transaction first. */
  TxHistory snapshot() {
    List<TxHistory.Tx> all = new ArrayList<>();
    for (var it = blocks.descendingIterator(); it.hasNext(); ) {
      all.addAll(it.next().txs());
    }
    all.addAll(preloadedTxs); // older, settled history loaded from disk (already newest-first)
    return new TxHistory(tipBlockNo, all, Map.copyOf(ourUtxoValues));
  }
}
