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
 * WS23c + WS43. {@code setProtocolMajor} and {@code setDijkstraTip} change {@code
 * effectiveProtocolMajor()} — phase-2, {@code WdrlNotDelegatedToDRep}, and the lock-free forge view
 * — and must withhold and rebuild when that major changes. A key-hash withdrawal with no DRep
 * delegation is legal at major 9 and illegal for {@code 9 < major < 12}.
 *
 * <p>WS23c only caught a major change made BY a setter call. WS43 (below) covers the one it cannot:
 * {@code setDijkstraTip} installs a supplier that tracks the followed chain tip's era, so {@code
 * effectiveProtocolMajor()} can flip the instant that tip crosses the Conway→Dijkstra fork — with
 * no further call into the mempool at all.
 */
final class MempoolProtocolMajorRebuildTest {

  /** A test-ring key, so the withdrawal it authorises carries a real witness (HC29). */
  private static final Credential STAKER = Credential.keyHash(MempoolTxs.keyHash(0x44));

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

  @Test
  @DisplayName(
      "(−) WS43: a dijkstraTip supplier that drifts with NO setter call is still caught and"
          + " published")
  void dijkstraTipSupplierDriftWithNoSetterCallMustStillRebuild() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x23), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(spent, UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    // Installed ONCE, exactly as the node wires it (see setDijkstraTip's javadoc): a supplier
    // that tracks the chain tip's era. Its return value is mutated directly below — NOT via
    // another setDijkstraTip call — which is the one change setProtocolMajor/setDijkstraTip
    // cannot see coming, because nothing calls them.
    java.util.concurrent.atomic.AtomicBoolean tipIsDijkstra =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    mempool.setDijkstraTip(tipIsDijkstra::get); // effective major 12: the rule is gone
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));

    Mempool.Tx tx = withdrawal(0x73, spent);
    assertTrue(mempool.add(tx), "major 12 admits a key-hash withdrawal with no DRep delegation");
    byte[] id = tx.transaction().txId();

    // The chain tip falls back below Dijkstra with NO setter call: only the installed supplier's
    // own return value moves, exactly what a real chain-tip-tracking supplier does when the
    // followed chain crosses a fork boundary between two revalidate() calls (i.e. between two
    // adopted blocks).
    tipIsDijkstra.set(false);

    // Between two blocks: nothing has rebuilt yet. The published forge view must still name the
    // major the CURRENT held set was actually judged under (12) — never the live, already-
    // drifted effectiveProtocolMajor() (10) — else a forge read right here pairs a "major 10"
    // verdict with a held set that is still the major-12 one (a stale verdict forged).
    Mempool.ForgeValidationState stale = mempool.forgeValidationState();
    assertNotNull(stale, "no rebuild is owed yet, so the forge view must not be withheld");
    assertEquals(
        12,
        stale.protocolMajor(),
        "the forge view must report the major the CURRENT held set was judged under, not the"
            + " live (already-drifted) effectiveProtocolMajor()");
    assertTrue(mempool.hasTx(id), "precondition: nothing has rebuilt the held set yet");

    // The per-block reconcile path (NodeFollower / MempoolPruneBlockSink call the no-arg
    // revalidate() after every adopted block) must notice the drift and force a full rebuild —
    // never the PERF-8 incremental path, which neither re-runs phase-2 verdicts nor republishes
    // the forge sources.
    mempool.revalidate();

    assertFalse(
        mempool.hasTx(id),
        "major 10 reactivated the DRep-delegation rule with no setter call; the withdrawal must"
            + " be dropped");
    assertFalse(
        forgeSnapshotContains(mempool, id),
        "the withdrawal must not remain in the lock-free forge snapshot");
    assertFalse(mempool.forgeRebuildPending(), "the rebuild releases the withhold");
    Mempool.ForgeValidationState fresh = mempool.forgeValidationState();
    assertNotNull(fresh, "the released forge view names a parent state");
    assertEquals(
        10,
        fresh.protocolMajor(),
        "the forge view must catch up to major 10 once the drift is rebuilt — a bare"
            + " incremental pass would never republish it, leaving it stuck at 12 forever");

    long epoch = mempool.forgeViewEpoch();
    mempool.revalidate();
    assertEquals(
        epoch,
        mempool.forgeViewEpoch(),
        "no further drift; a second revalidate() must not re-arm the withhold");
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
