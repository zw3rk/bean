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

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): the live cert/stake/pool state folds a
 * transaction's stake-side certificates into the delegation map, the registered-stake set, and the
 * registered-pool set. The stake-weighted per-epoch {@link PoolDistribution} is a later increment
 * (incremental stake from the UTxO + snapshot rotation), so {@link
 * LedgerState#poolDistributionForEpoch} is asserted empty here on purpose.
 */
final class LedgerStateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction tx(
      byte[] txId, List<Transaction.Input> inputs, byte[] addr, long coin) {
    return new Transaction(
        txId, inputs, List.of(new Transaction.Output(addr, Transaction.Value.ada(coin))), 0L);
  }

  @Test
  void registersDelegatesAndRegistersPool() {
    Credential staker = key(0x11);
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(new PoolRegistration(poolId, vrf)),
            List.of()));

    assertTrue(s.isRegistered(staker));
    assertEquals(Optional.of(hex(poolId)), s.delegatedPool(staker));
    assertEquals(1, s.delegationCount());
    assertTrue(s.isPoolRegistered(hex(poolId)));
    assertEquals(1, s.registeredPoolCount());
  }

  @Test
  void deregistrationRemovesRegistrationAndDelegation() {
    Credential staker = key(0x11);
    byte[] poolId = filled(28, 0xAA);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(),
            List.of()));
    // a later transaction deregisters the credential
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));

    assertFalse(s.isRegistered(staker));
    assertEquals(Optional.empty(), s.delegatedPool(staker));
    assertEquals(0, s.delegationCount());
  }

  @Test
  void redelegationOverwritesPreviousPool() {
    Credential staker = key(0x11);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xCC);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolA)),
            List.of(staker),
            List.of(),
            List.of(),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolB)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));

    assertEquals(Optional.of(hex(poolB)), s.delegatedPool(staker));
    assertEquals(1, s.delegationCount());
  }

  @Test
  void applyTransactionAddsOutputStakeToTheStakingCredential() {
    LedgerState s = new LedgerState();
    s.applyTransaction(tx(filled(32, 0xA0), List.of(), baseAddress(0x55), 100L));
    assertEquals(100L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
    assertEquals(1, s.stakeCredentialCount());
  }

  @Test
  void applyTransactionConsumesSpentInputStake() {
    LedgerState s = new LedgerState();
    byte[] producingTx = filled(32, 0xA0);
    s.applyTransaction(tx(producingTx, List.of(), baseAddress(0x55), 100L));
    // a later transaction spends that output (txId of the producer, index 0)
    s.applyTransaction(
        tx(
            filled(32, 0xB0),
            List.of(new Transaction.Input(producingTx, 0)),
            baseAddress(0x66),
            40L));
    assertEquals(0L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55)))); // spent
    assertEquals(40L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x66)))); // new output
  }

  @Test
  void seedUtxoSeedsStake() {
    LedgerState s = new LedgerState();
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 200L);
    assertEquals(200L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
  }

  @Test
  void poolDistributionEmptyUntilStakeWeightingLands() {
    // The seam exists (PoolDistributionSource), but the stake-weighted distribution needs the
    // incremental-stake + snapshot-rotation increments — empty here so the header validator falls
    // back to its current behaviour with no change.
    assertTrue(new LedgerState().poolDistributionForEpoch(300L).isEmpty());
  }
}
