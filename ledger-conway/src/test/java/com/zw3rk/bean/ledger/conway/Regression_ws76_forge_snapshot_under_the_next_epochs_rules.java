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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS76 F5 (owner decision 2026-10-01: "re-check under new rules"): {@link
 * Mempool#forgeSnapshotUnder} is bean's {@code getSnapshotFor}. Upstream the forge ticks the ledger
 * to the forging slot and asks the mempool for a snapshot valid against THAT ticked state, which
 * re-applies every held transaction and does not change the mempool (ouroboros-consensus {@code
 * release-ouroboros-consensus-4.2.0.0}, {@code
 * ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:
 * 675-701}; {@code ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:
 * 184-198}; {@code Mempool/Query.hs:29-50} → {@code Mempool/Impl/Common.hs:470-478} {@code
 * reapplyTxs}). Across an epoch boundary that changes the rules, the first block of the new epoch
 * may carry only what the new rules accept.
 *
 * <p>The observable: a key-hash withdrawal with no DRep delegation is legal at protocol 9 and
 * illegal for {@code 9 < major < 12} (the {@code MempoolProtocolMajorRebuildTest} shape).
 */
final class Regression_ws76_forge_snapshot_under_the_next_epochs_rules {

  /** A test-ring key, so the withdrawal it authorises carries a real witness (HC29). */
  private static final Credential STAKER = Credential.keyHash(MempoolTxs.keyHash(0x44));

  private static final long COIN = 2_000_000L;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  private static Mempool heldAtNine(Mempool.Tx tx, Transaction.Input spent) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, PARAMS, 0, 1 << 20);
    mempool.setProtocolMajor(9);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));
    assertTrue(mempool.add(tx), "fixture: major 9 admits the undelegated withdrawal");
    return mempool;
  }

  /**
   * (−) Under the next epoch's major 10 the withdrawal is not forgeable; the mempool is unchanged.
   */
  @Test
  void underTheNextEpochsMajorTheWithdrawalIsNotForgeable() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x21), 0);
    Mempool.Tx tx = withdrawal(0x71, spent);
    Mempool mempool = heldAtNine(tx, spent);

    List<Mempool.Tx> forgeable = mempool.forgeSnapshotUnder(500L, PARAMS, 10);

    assertFalse(contains(forgeable, tx), "a tx the new rules reject must not be signed");
    assertTrue(mempool.hasTx(tx.transaction().txId()), "the mempool still holds it");
    assertEquals(9, mempool.protocolMajor(), "the mempool's own rules are untouched");
    assertTrue(contains(mempool.forgeSnapshot(), tx), "and so is its forge view");
  }

  /** (+) Under the same rules the re-judge keeps exactly the held set. */
  @Test
  void underTheSameRulesTheHeldSetIsKept() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x22), 0);
    Mempool.Tx tx = withdrawal(0x72, spent);
    Mempool mempool = heldAtNine(tx, spent);

    assertTrue(contains(mempool.forgeSnapshotUnder(500L, PARAMS, 9), tx));
  }

  /** (+) A transaction the new rules accept stays, beside one they reject. */
  @Test
  void onlyTheRejectedTransactionIsDropped() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x23), 0);
    Transaction.Input other = new Transaction.Input(filled(32, 0x24), 0);
    Mempool.Tx withdrawal = withdrawal(0x73, spent);
    Mempool.Tx plain = plain(0x74, other);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    tip.put(other, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, PARAMS, 0, 1 << 20);
    mempool.setProtocolMajor(9);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));
    assertTrue(mempool.add(withdrawal));
    assertTrue(mempool.add(plain));

    List<Mempool.Tx> forgeable = mempool.forgeSnapshotUnder(500L, PARAMS, 10);

    assertFalse(contains(forgeable, withdrawal));
    assertTrue(contains(forgeable, plain));
  }

  /** (−) A relaxed mempool has no ledger to re-judge against: nothing is forgeable. */
  @Test
  void aRelaxedMempoolHasNoForgeableSnapshotUnderNewRules() {
    assertNull(Mempool.witnessesValid(1 << 20).forgeSnapshotUnder(500L, PARAMS, 10));
  }

  private static boolean contains(List<Mempool.Tx> txs, Mempool.Tx tx) {
    return txs != null
        && txs.stream()
            .anyMatch(held -> Arrays.equals(held.transaction().txId(), tx.transaction().txId()));
  }

  private static Mempool.Tx withdrawal(int idByte, Transaction.Input spent) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(STAKER.hash(), 0, account, 1, 28);
    return tx(idByte, spent, List.of(new Transaction.Withdrawal(account, 0)));
  }

  private static Mempool.Tx plain(int idByte, Transaction.Input spent) {
    return tx(idByte, spent, List.of());
  }

  private static Mempool.Tx tx(
      int idByte, Transaction.Input spent, List<Transaction.Withdrawal> withdrawals) {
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
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            withdrawals);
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
