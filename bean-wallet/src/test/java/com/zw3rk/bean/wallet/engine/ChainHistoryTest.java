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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Input;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Output;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.TransactionView;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Value;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The chain-history core: relevance (incoming/outgoing), confirmations, and rollback. */
final class ChainHistoryTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 29-byte enterprise testnet address filled with {@code b}. */
  private static byte[] addr(int b) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static List<TransactionView> block(TransactionView... txs) {
    return List.of(txs);
  }

  private static Input input(int transactionIdByte, long index) {
    return new Input(filled(32, transactionIdByte), index);
  }

  private static Output output(byte[] address, long lovelace) {
    return new Output(address, new Value(lovelace, List.of()));
  }

  private static TransactionView transaction(
      int transactionIdByte, List<Input> inputs, List<Output> outputs, long fee) {
    return new TransactionView(
        filled(32, transactionIdByte),
        inputs,
        outputs,
        fee,
        true,
        new LedgerTransactionProjection.Components(new byte[] {1}, new byte[] {2}, null),
        new byte[] {3});
  }

  @Test
  void recordsIncomingAndOutgoingTransactionsWithConfirmations() {
    byte[] mine = addr(0x11);
    Map<String, Integer> ourAddrs = Map.of(HEX.formatHex(mine), 0);
    String spentKey = HEX.formatHex(filled(32, 0xAA)) + "#0"; // a UTxO we own, worth 10 ADA
    Map<String, Long> seed = Map.of(spentKey, 10_000_000L);
    ChainHistory history = new ChainHistory(ourAddrs, seed, 100);

    // Incoming: pays 5 ADA to one of our addresses.
    TransactionView incoming =
        transaction(1, List.of(input(0xBB, 0)), List.of(output(mine, 5_000_000)), 200_000);
    // Outgoing: spends our 10-ADA UTxO into a foreign address.
    TransactionView outgoing =
        transaction(2, List.of(input(0xAA, 0)), List.of(output(addr(0x77), 9_800_000)), 200_000);
    // A third, unrelated transaction (neither input nor output is ours) — must be ignored.
    TransactionView other =
        transaction(3, List.of(input(0xCC, 0)), List.of(output(addr(0x99), 1_000_000)), 200_000);

    history.applyBlock(100, 1000, block(incoming, outgoing, other), 105);
    TxHistory snap = history.snapshot();

    assertEquals(2, snap.txs().size(), "only the two wallet-relevant txs are recorded");
    long incomingNet =
        snap.txs().stream()
            .filter(t -> t.netLovelace() > 0)
            .findFirst()
            .orElseThrow()
            .netLovelace();
    long outgoingNet =
        snap.txs().stream()
            .filter(t -> t.netLovelace() < 0)
            .findFirst()
            .orElseThrow()
            .netLovelace();
    assertEquals(5_000_000, incomingNet, "incoming: +5 ADA");
    assertEquals(-10_000_000, outgoingNet, "outgoing: -10 ADA (the spent UTxO)");
    assertEquals(105, snap.tipBlockNo());
    assertEquals(
        6, snap.confirmations(snap.txs().get(0)), "tip 105 − block 100 + 1 = 6 confirmations");
  }

  @Test
  void quietChainDoesNotEvictOldWalletTransactions() {
    // The bounded window counts wallet-active blocks, not chain depth: a long run of empty blocks
    // between two of our transactions must not push the first one out.
    byte[] mine = addr(0x11);
    ChainHistory history = new ChainHistory(Map.of(HEX.formatHex(mine), 0), Map.of(), 8);

    TransactionView first =
        transaction(1, List.of(input(0xBB, 0)), List.of(output(mine, 5_000_000)), 0);
    history.applyBlock(1, 10, block(first), 1000);
    for (int b = 2; b <= 500; b++) {
      history.applyBlock(b, b * 10L, block(), 1000); // empty blocks advance the chain far
    }
    TransactionView last =
        transaction(2, List.of(input(0xCC, 0)), List.of(output(mine, 7_000_000)), 0);
    history.applyBlock(501, 5010, block(last), 1000);

    assertEquals(
        2, history.snapshot().txs().size(), "empty chain blocks must not evict real transactions");
  }

  @Test
  void resumesFromAPreloadedSnapshotAndKeepsItAcrossRollback() {
    byte[] mine = addr(0x11);
    Map<String, Integer> ourAddrs = Map.of(HEX.formatHex(mine), 0);
    // A persisted history: one settled tx at block 50, plus the value of the UTxO it produced.
    TxHistory persisted =
        new TxHistory(
            50,
            List.of(
                new TxHistory.Tx(
                    "old",
                    50,
                    150_000,
                    3_000_000,
                    Set.of(0),
                    List.of(),
                    List.of(new MempoolView.Out("old#0", HEX.formatHex(mine), 3_000_000, true)))),
            Map.of("old#0", 3_000_000L));
    ChainHistory history = new ChainHistory(ourAddrs, Map.of(), 100, persisted);

    // The preloaded transaction is visible immediately.
    assertEquals(1, history.snapshot().txs().size(), "resumed history shows at once");

    // A new tx arrives this session in a later block; both are now shown (newest first).
    TransactionView fresh =
        transaction(9, List.of(input(0xEE, 0)), List.of(output(mine, 4_000_000)), 0);
    history.applyBlock(100, 1000, block(fresh), 100);
    assertEquals(2, history.snapshot().txs().size());

    // A rollback past this session's block drops the fresh tx but never the settled, preloaded one.
    history.rollbackTo(900);
    TxHistory snap = history.snapshot();
    assertEquals(1, snap.txs().size(), "preloaded history is settled and survives a reorg");
    assertEquals("old", snap.txs().get(0).txId());
  }

  @Test
  void rollbackDropsBlocksNewerThanThePoint() {
    byte[] mine = addr(0x11);
    ChainHistory history = new ChainHistory(Map.of(HEX.formatHex(mine), 0), Map.of(), 100);

    TransactionView t1 =
        transaction(1, List.of(input(0xBB, 0)), List.of(output(mine, 5_000_000)), 0);
    TransactionView t2 =
        transaction(2, List.of(input(0xCC, 0)), List.of(output(mine, 7_000_000)), 0);
    history.applyBlock(100, 1000, block(t1), 100);
    history.applyBlock(101, 1010, block(t2), 101);
    assertEquals(2, history.snapshot().txs().size());

    // A rollback to slot 1000 drops block 101 (slot 1010) and its transaction.
    history.rollbackTo(1000);
    TxHistory snap = history.snapshot();
    assertEquals(1, snap.txs().size(), "the rolled-back block's tx is dropped");
    assertTrue(snap.txs().get(0).netLovelace() == 5_000_000, "the surviving tx is from block 100");
  }
}
