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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@code clearAccepted} must leave no index behind: an emptied held set has empty indices by
 * definition. Before the fix the wholesale clear (a tip change that drops every survivor, a
 * rebuild, {@code setFullValidation}) kept the {@code startBuckets} entries and the {@code
 * accountRelevantHeld} count of the dropped transactions, so removing the final account-relevant
 * transaction afterwards drove the count stale (never back to zero) and left phantom start
 * buckets behind — and the R1 fast path stayed disabled past an empty pool.
 */
final class MempoolClearAcceptedRegressionTest {

  private static final Credential STAKER = Credential.keyHash(MempoolTxs.keyHash(0x44));

  private static final long COIN = 2_000_000L;

  private static final long START = 100L;

  @Test
  void clearThenRemoveFinalAccountRelevantTxLeavesNoStaleIndices() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x21), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(9);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));
    mempool.setCurrentSlot(200);

    Mempool.Tx tx = withdrawal(0x71, spent);
    assertTrue(mempool.add(tx), "precondition: the withdrawal is held");
    assertEquals(1, mempool.accountRelevantHeldForTest());
    assertFalse(mempool.startBucketsEmptyForTest());

    // A tip change that drops every survivor runs the wholesale clear with nothing re-indexed.
    mempool.revalidate(new HashMap<>());
    assertEquals(0, mempool.size(), "the missing input drops the survivor");
    assertEquals(
        0, mempool.accountRelevantHeldForTest(), "the clear must reset the account-relevant count");
    assertTrue(mempool.startBucketsEmptyForTest(), "the clear must drop the start buckets");

    // Rebuild: admit again on a fresh tip, then remove the final account-relevant transaction.
    Transaction.Input spent2 = new Transaction.Input(filled(32, 0x22), 0);
    Map<Transaction.Input, UtxoEntry> tip2 = new HashMap<>();
    tip2.put(spent2, UtxoEntry.ofCoin(COIN));
    mempool.revalidate(tip2);
    Mempool.Tx tx2 = withdrawal(0x72, spent2);
    assertTrue(mempool.add(tx2), "precondition: the withdrawal is held again");
    assertEquals(1, mempool.accountRelevantHeldForTest());
    mempool.remove(List.of(tx2.transaction().txId()));
    assertEquals(0, mempool.size());
    assertEquals(
        0,
        mempool.accountRelevantHeldForTest(),
        "removing the final account-relevant tx must return the count to zero");
    assertTrue(
        mempool.startBucketsEmptyForTest(), "removing the final bounded tx must empty the buckets");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Mempool.Tx withdrawal(int idByte, Transaction.Input spent) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKER.hash(), 0, account, 1, 28);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Transaction tx =
        new Transaction(
            filled(32, idByte),
            List.of(spent),
            List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.of(START), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(account, 0)));
    return MempoolTxs.signedOf(tx);
  }

  private static RewardAccountView zero(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered.contains(c)) {
            resolved.put(c, 0L);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }
}
