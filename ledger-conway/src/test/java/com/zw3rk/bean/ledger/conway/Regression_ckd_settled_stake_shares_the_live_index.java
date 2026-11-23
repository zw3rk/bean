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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CKD (owner decision 2026-11-23, "Dedupe the checkpointer index"). With the ledger checkpoint on,
 * the settled checkpointer's tracker re-derived its own incremental stake from the UTxO, so a
 * mainnet node held two copies of the 9.5 M-entry per-output index (rel-mithril heap-b2: 10.5 GB
 * live heap against 5.0 GB without the checkpoint). The settled state now starts as a copy of the
 * live state's index that shares its entries, and reuses the live entries for the outputs it
 * produces later. Only instance identity may change: the folded state, and its checkpoint encoding,
 * must equal a state that scanned the UTxO itself.
 */
final class Regression_ckd_settled_stake_shares_the_live_index {

  private static final int SEEDED = 240;

  private static byte[] txid(int n) {
    byte[] h = new byte[32];
    h[0] = (byte) 0x5e;
    h[30] = (byte) (n >> 8);
    h[31] = (byte) n;
    return h;
  }

  /** Base address (stake-bearing) for {@code stake} >= 0; enterprise (no stake) otherwise. */
  private static byte[] address(int pay, int stake) {
    if (stake < 0) {
      byte[] a = new byte[29];
      a[0] = 0x60;
      Arrays.fill(a, 1, 29, (byte) pay);
      return a;
    }
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) pay);
    Arrays.fill(a, 29, 57, (byte) stake);
    return a;
  }

  /** The same UTxO for every state: 240 outputs over 17 credentials, every third enterprise. */
  private static void seed(LedgerState ls) {
    for (int i = 0; i < SEEDED; i++) {
      ls.seedUtxo(
          new Transaction.Input(txid(i / 4), i % 4),
          address(0x10 + i % 7, i % 3 == 2 ? -1 : 0x40 + i % 17),
          1_000_000L + 1_000L * i);
    }
  }

  /** Transactions spending seeded outputs and producing new ones, some spent again later. */
  private static List<Transaction> chain() {
    List<Transaction> txs = new ArrayList<>();
    for (int t = 0; t < 30; t++) {
      List<Transaction.Input> ins = new ArrayList<>();
      ins.add(new Transaction.Input(txid((2 * t) / 4), (2 * t) % 4));
      ins.add(new Transaction.Input(txid((2 * t + 1) / 4), (2 * t + 1) % 4));
      if (t >= 10) {
        ins.add(new Transaction.Input(txid(1000 + t - 10), 0)); // an output of an earlier tx
      }
      List<Transaction.Output> outs =
          List.of(
              new Transaction.Output(
                  address(0x21, 0x40 + t % 5), Transaction.Value.ada(3_000_000L + t)),
              new Transaction.Output(address(0x22, -1), Transaction.Value.ada(500_000L)));
      txs.add(new Transaction(txid(1000 + t), ins, outs, 170_000L));
    }
    return txs;
  }

  @Test
  void aSharingSeedFoldsToTheStateAndCheckpointOfAnOwnScan() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live);
    seed(control);
    live.makeIncrementalStakeIndexConcurrent();
    LedgerState settled = new LedgerState();
    settled.shareIncrementalStakeFrom(live);
    settled.internIncrementalStakeAgainst(live);

    assertEquals(control.incrementalStakeByCredential(), settled.incrementalStakeByCredential());
    assertEquals(control.incrementalStakeIndex(), settled.incrementalStakeIndex());
    assertEquals(
        settled.incrementalStakeIndexedOutputs(),
        settled.incrementalStakeEntriesSharedWith(live),
        "every seeded entry is the live state's instance");

    List<Transaction> txs = chain();
    // The live state runs ahead (the settled one folds k blocks later): half the chain first.
    for (int t = 0; t < 15; t++) {
      live.applyTransaction(txs.get(t));
    }
    for (int t = 0; t < 10; t++) {
      settled.applyTransaction(txs.get(t));
      control.applyTransaction(txs.get(t));
    }
    for (int t = 15; t < txs.size(); t++) {
      live.applyTransaction(txs.get(t));
    }
    for (int t = 10; t < txs.size(); t++) {
      settled.applyTransaction(txs.get(t));
      control.applyTransaction(txs.get(t));
    }

    assertEquals(control.incrementalStakeByCredential(), settled.incrementalStakeByCredential());
    assertEquals(control.incrementalStakeIndex(), settled.incrementalStakeIndex());
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(settled.snapshot()),
        "the checkpoint the settled state writes is byte for byte the one of an own scan");
    assertEquals(
        settled.incrementalStakeIndexedOutputs(),
        settled.incrementalStakeEntriesSharedWith(live),
        "outputs produced after boot reuse the live entries too");
  }

  @Test
  void anOutputTheLiveStateAlreadySpentGetsAnEntryOfItsOwn() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live);
    seed(control);
    live.makeIncrementalStakeIndexConcurrent();
    LedgerState settled = new LedgerState();
    settled.shareIncrementalStakeFrom(live);
    settled.internIncrementalStakeAgainst(live);
    List<Transaction> txs = chain();
    for (Transaction tx : txs) {
      live.applyTransaction(tx); // the live state spends tx 1000's output before the settled one
    }
    settled.applyTransaction(txs.get(0));
    control.applyTransaction(txs.get(0));
    assertEquals(control.incrementalStakeIndex(), settled.incrementalStakeIndex());
    assertEquals(control.incrementalStakeByCredential(), settled.incrementalStakeByCredential());
  }
}
