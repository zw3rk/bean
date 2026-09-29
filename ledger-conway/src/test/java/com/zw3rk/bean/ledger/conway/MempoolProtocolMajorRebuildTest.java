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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS23c. {@code setProtocolMajor} and {@code setDijkstraTip} change {@code
 * effectiveProtocolMajor()} — phase-2, {@code WdrlNotDelegatedToDRep}, and the lock-free forge view
 * — and must withhold and rebuild when that major changes. A key-hash withdrawal with no DRep
 * delegation is legal at major 9 and illegal for {@code 9 < major < 12}.
 */
final class MempoolProtocolMajorRebuildTest {

  private static final Credential STAKER = Credential.keyHash(filled(28, 0x44));
  private static final long COIN = 2_000_000L;

  @Test
  @DisplayName("(−) major 9→10 drops an undelegated key-hash withdrawal from the forgeable set")
  void majorTenDropsAnUndelegatedWithdrawalAdmittedAtMajorNine() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x21), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(9);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));

    Mempool.Tx tx = withdrawal(0x71, spent);
    assertTrue(
        mempool.add(tx),
        "major 9 (Conway bootstrap) admits a key-hash withdrawal with no DRep delegation");
    byte[] id = tx.transaction().txId();
    assertTrue(mempool.hasTx(id), "precondition: the withdrawal is held");

    mempool.setProtocolMajor(10);

    assertFalse(
        mempool.hasTx(id),
        "major 10 must drop the withdrawal; it stayed in the forgeable held set under the major-9"
            + " verdict");
    assertFalse(
        forgeSnapshotContains(mempool, id),
        "the withdrawal must not remain in the lock-free forge snapshot");
    assertFalse(mempool.forgeRebuildPending(), "the rebuild releases the withhold");
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "the released forge view names a parent state");
    assertEquals(
        10, state.protocolMajor(), "the forge view publishes major 10 with the rebuilt set");

    long passes = mempool.revalidationPasses();
    long epoch = mempool.forgeViewEpoch();
    mempool.setProtocolMajor(10);
    assertEquals(
        passes, mempool.revalidationPasses(), "same-value setProtocolMajor(10) must not rebuild");
    assertEquals(
        epoch,
        mempool.forgeViewEpoch(),
        "same-value setProtocolMajor(10) must not arm the withhold");
    assertFalse(mempool.forgeRebuildPending());
  }

  @Test
  @DisplayName("(−) clearing a Dijkstra tip back to major 10 drops the same withdrawal")
  void clearingADijkstraTipDropsAnUndelegatedWithdrawal() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x22), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setDijkstraTip(() -> true); // effective major 12: the rule is gone
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));

    Mempool.Tx tx = withdrawal(0x72, spent);
    assertTrue(mempool.add(tx), "major 12 admits a key-hash withdrawal with no DRep delegation");
    byte[] id = tx.transaction().txId();

    mempool.setDijkstraTip(() -> false); // seeded major 10 is in force again

    assertFalse(
        mempool.hasTx(id),
        "setDijkstraTip must drop the withdrawal once the effective major returns to 10");
    assertFalse(forgeSnapshotContains(mempool, id));
    assertFalse(mempool.forgeRebuildPending(), "the rebuild releases the withhold");
    assertEquals(10, mempool.protocolMajor());

    long passes = mempool.revalidationPasses();
    long epoch = mempool.forgeViewEpoch();
    mempool.setDijkstraTip(() -> false);
    assertEquals(
        passes, mempool.revalidationPasses(), "same-value setDijkstraTip must not rebuild");
    assertEquals(epoch, mempool.forgeViewEpoch());
    assertFalse(mempool.forgeRebuildPending());
  }

  private static boolean forgeSnapshotContains(Mempool mempool, byte[] id) {
    return mempool.forgeSnapshot().stream()
        .anyMatch(held -> Arrays.equals(held.transaction().txId(), id));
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
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(account, 0)));
    return new Mempool.Tx(tx, new WitnessSet(List.of()), 200);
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
