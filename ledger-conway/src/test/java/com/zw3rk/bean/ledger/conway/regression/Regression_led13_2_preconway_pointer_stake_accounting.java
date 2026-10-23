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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>LED13-2</b> — pre-Conway (Shelley–Babbage) accounting used Conway's
 * pointer-free stake model (inline base-address credentials only), ignoring pointer-address ({@code
 * 0100}/{@code 0101}) UTxO coin and the certificate registration pointers ({@code Ptr(slot, txIx,
 * certIx)}), against {@code resolveShelleyInstantStake} ({@code Stake.hs:134,158}) and {@code
 * SnapShots.hs:649}.
 *
 * <p>Driven through the production decode + apply path: {@link StakeDelegationCerts#fromTxBody}
 * (which stamps each registration's wire index) and {@link
 * LedgerState#applyStakeCerts(StakeDelegationCerts.TxStakeCerts, long, int)}, with the pointer
 * output folded by {@link LedgerState#applyTransaction} and frozen by the real σ pipeline ({@code
 * seedSnapshots} → {@code tickEpoch} → {@link LedgerState#poolDistributionForEpoch}).
 */
final class Regression_led13_2_preconway_pointer_stake_accounting {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 10_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** {@code credential = [0, addr_keyhash]} (type 0 = key). */
  private static void writeCred(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  /** {@code reg_cert = (7, stake_credential, coin)} — register with an explicit deposit. */
  private static byte[] regCert(Credential c, long deposit) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(7);
    writeCred(w, c);
    w.writeUInt(deposit);
    return w.toByteArray();
  }

  /** {@code unreg_cert = (8, stake_credential, coin)} — de-register (refund coin). */
  private static byte[] unregCert(Credential c, long refund) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(8);
    writeCred(w, c);
    w.writeUInt(refund);
    return w.toByteArray();
  }

  /** {@code stake_delegation = (2, stake_credential, pool_keyhash)}. */
  private static byte[] delegCert(Credential c, byte[] poolId) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(2);
    writeCred(w, c);
    w.writeBytes(poolId);
    return w.toByteArray();
  }

  /**
   * {@code pool_registration = (3, operator, vrf_keyhash, pledge, cost, margin, reward_account,
   * pool_owners, relays)} — the 9-element (no-metadata) form the decoder recognises.
   */
  private static byte[] poolRegCert(byte[] poolId, byte[] vrf, byte[] rewardAccount29) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(9)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(1_000L) // pledge
        .writeUInt(340L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(50) // margin 1/50
        .writeBytes(rewardAccount29)
        .writeArrayHeader(0) // pool_owners (empty)
        .writeArrayHeader(0); // relays (empty)
    return w.toByteArray();
  }

  /** A testnet stake-key reward account (CIP-19 type 14) for a pool's reward-account field. */
  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // type 14 (stake key), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  /** Wrap certificate CBOR blobs into a minimal tx body {@code {4: [certs…]}}. */
  private static StakeDelegationCerts.TxStakeCerts decodeInOrder(byte[]... certs) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(4).writeArrayHeader(certs.length);
    for (byte[] c : certs) {
      w.writeEncoded(c);
    }
    return StakeDelegationCerts.fromTxBody(w.toByteArray());
  }

  /**
   * A CIP-19 pointer address (type 4: key payment + pointer stake) naming {@code (slot, txIx,
   * certIx)} — all small, so each field is one word group.
   */
  private static byte[] pointerAddress(int payByte, long slot, int txIx, int certIx) {
    byte[] a = new byte[1 + 28 + 3];
    a[0] = 0x40; // type 4, network 0
    Arrays.fill(a, 1, 29, (byte) payByte);
    a[29] = (byte) slot;
    a[30] = (byte) txIx;
    a[31] = (byte) certIx;
    return a;
  }

  /** A tx producing {@code coin} at the pointer address naming {@code (slot, txIx, certIx)}. */
  private static Transaction producePointer(
      int txByte, int payByte, long slot, int txIx, int certIx, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(
            new Transaction.Output(
                pointerAddress(payByte, slot, txIx, certIx), Transaction.Value.ada(coin))),
        0L);
  }

  /** Freeze the live state into a fresh mark at {@code epoch}. */
  private static void freeze(LedgerState s, long epoch) {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, epoch);
    s.tickEpoch();
  }

  /** The frozen σ of the mark the last {@link #freeze} took (it leads {@code currentEpoch + 1}). */
  private static long sigma(LedgerState s, byte[] poolId) {
    return sigmaAtEpoch(s, s.currentEpoch() + 1, poolId);
  }

  /** The absolute frozen σ (numerator) assigned to {@code poolId} in the given epoch's snapshot. */
  private static long sigmaAtEpoch(LedgerState s, long epoch, byte[] poolId) {
    return s.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * A pre-Conway ledger: pool P registered, credential C registered at (slot 10, tx 0, cert 0) and
   * delegated to P, pointer accounting on.
   */
  private static LedgerState preConway(Credential c, byte[] pool) {
    LedgerState s = new LedgerState();
    s.setPointerStakeActive(true);
    s.applyStakeCerts(
        decodeInOrder(
            regCert(c, 500L),
            delegCert(c, pool),
            poolRegCert(pool, filled(32, 0xBA), rewardAccount(0x91))),
        10L,
        0);
    assertTrue(s.isRegistered(c), "precondition: C registered");
    assertEquals(Optional.of(HEX.formatHex(pool)), s.delegatedPool(c), "precondition: C delegated");
    return s;
  }

  @Test
  @DisplayName("(-) pointer-address coin freezes into its credential's and pool's active stake")
  void pointerCoinFreezesIntoActiveStake() {
    Credential c = key(0x11);
    byte[] pool = filled(28, 0xAA);
    LedgerState s = preConway(c, pool);

    // The pointer output names the registration's pointer: Ptr(10, 0, 0).
    assertEquals(
        new Addresses.StakePointer(10L, 0, 0),
        Addresses.stakePointerOf(pointerAddress(0x21, 10L, 0, 0)));
    s.applyTransaction(producePointer(0xA1, 0x21, 10L, 0, 0, COIN));

    assertEquals(
        0L,
        s.utxoStakeOf(c),
        "pointer coin is not inline-credential stake (byCredential is strict)");

    freeze(s, 5L);
    assertEquals(
        COIN, sigma(s, pool), "the pointer output's coin counts for the delegated pool's σ");
  }

  @Test
  @DisplayName("(-) spending the pointer output and deregistering drop the pointer stake")
  void consumeAndDeregisterDropPointerStake() {
    Credential c = key(0x22);
    byte[] pool = filled(28, 0xBB);
    LedgerState s = preConway(c, pool);
    byte[] produceTxId = filled(32, 0xA2);
    s.applyTransaction(
        new Transaction(
            produceTxId,
            List.of(),
            List.of(
                new Transaction.Output(
                    pointerAddress(0x23, 10L, 0, 0), Transaction.Value.ada(COIN))),
            0L));
    freeze(s, 5L);
    assertEquals(COIN, sigma(s, pool), "precondition: pointer stake frozen");

    // Spending the pointer output removes its coin from the next snapshot.
    s.applyTransaction(
        new Transaction(
            filled(32, 0xB2), List.of(new Transaction.Input(produceTxId, 0)), List.of(), 0L));
    freeze(s, 6L);
    assertEquals(0L, sigma(s, pool), "spent pointer coin leaves σ");

    // Re-produce, then deregister the credential: its pointer resolves no more.
    s.applyTransaction(producePointer(0xA3, 0x23, 10L, 0, 0, COIN));
    s.applyStakeCerts(decodeInOrder(unregCert(c, 500L)), 11L, 0);
    freeze(s, 7L);
    assertEquals(0L, sigma(s, pool), "deregistered credential's pointer coin leaves σ");
  }

  @Test
  @DisplayName("(-) rolling back the producing block restores the pre-pointer snapshot")
  void rollbackRestoresPointerStake() {
    Credential c = key(0x33);
    byte[] pool = filled(28, 0xCC);
    LedgerState s = preConway(c, pool);
    s.enableJournal(10);
    freeze(s, 5L);
    assertEquals(0L, sigma(s, pool), "precondition: no pointer stake yet");

    LedgerPoint before = new LedgerPoint(999L, filled(32, 0x10));
    s.beginBlock(new LedgerPoint(1_000L, filled(32, 0x11)));
    s.applyTransaction(producePointer(0xA4, 0x24, 10L, 0, 0, COIN));
    s.commitBlock();
    freeze(s, 6L);
    assertEquals(COIN, sigma(s, pool), "precondition: pointer stake frozen");

    s.rollbackTo(before);
    freeze(s, 7L);
    assertEquals(0L, sigma(s, pool), "rollback drops the pointer coin again");
  }

  @Test
  @DisplayName("(+) with pointer accounting off, pointer outputs contribute nothing")
  void inactivePointerAccountingIgnoresPointerOutputs() {
    Credential c = key(0x44);
    byte[] pool = filled(28, 0xDD);
    LedgerState s = new LedgerState();
    // Conway posture from the start: registrations record no resolving pointer either way.
    s.applyStakeCerts(
        decodeInOrder(
            regCert(c, 500L),
            delegCert(c, pool),
            poolRegCert(pool, filled(32, 0xBE), rewardAccount(0x92))),
        10L,
        0);
    s.applyTransaction(producePointer(0xA5, 0x25, 10L, 0, 0, COIN));
    freeze(s, 5L);
    assertEquals(0L, sigma(s, pool));

    // And switching off at the Conway boundary drops previously counted pointer stake.
    s.setPointerStakeActive(true);
    freeze(s, 6L);
    assertEquals(COIN, sigma(s, pool), "precondition: active counts it");
    s.setPointerStakeActive(false);
    freeze(s, 7L);
    assertEquals(0L, sigma(s, pool), "Conway transition stops counting pointer stake");
  }
}
