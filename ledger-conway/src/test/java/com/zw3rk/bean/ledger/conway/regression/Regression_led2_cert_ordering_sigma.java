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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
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
import org.junit.jupiter.api.Test;

/**
 * Regression for the deep review's <b>LED-2</b> (Workstream A / A3): {@code
 * LedgerState.applyStakeCerts} used to fold a transaction's stake certificates <em>grouped by
 * kind</em> (all registrations, then delegations, then pool registers, pool retires, and
 * de-registrations <em>last</em>) rather than in <b>transaction (wire) order</b>. cardano-ledger
 * applies DELEG/POOL certs strictly in tx order, so two valid intra-tx orderings diverged and
 * silently under-counted leadership σ — the #158/#159 marginal-leadership class:
 *
 * <ul>
 *   <li>{@code [dereg C, reg C]} — legal (dereg needs C registered, then reg needs it unregistered).
 *       On-chain C ends <b>registered</b> (with its new deposit); the grouped fold ran the
 *       registration first (a no-op on the already-registered C) and the de-registration last,
 *       leaving C <b>unregistered</b> and its deposit/delegation dropped.
 *   <li>{@code [dereg C, reg_deleg C→P]} — same shape but the re-register also re-delegates. On-chain
 *       C stays delegated to P so its stake counts in σ(P); the grouped fold dropped C entirely, so
 *       P under-counts by C's whole stake.
 *   <li>{@code [pool_retirement P, pool_registration P]} — the re-registration cancels the pending
 *       retirement, so P stays electable. The grouped fold cancelled first (nothing pending yet) and
 *       scheduled the retirement afterwards, so P was reaped at the next boundary → σ(P) = 0.
 * </ul>
 *
 * <p>This is a <b>synthetic ground-truth</b> test (per {@code CLAUDE.md} "Synthetic ground truth"):
 * every credential's registration / delegation / deposit / stake is defined by construction, so the
 * expected post-state and per-pool σ are hand-computable. Each case is driven through the
 * <b>production</b> decode + apply path — {@link StakeDelegationCerts#fromTxBody} (which preserves
 * wire order) and {@link LedgerState#applyStakeCerts} — and the real σ pipeline ({@code
 * seedSnapshots} → {@code tickEpoch} → {@link LedgerState#poolDistributionForEpoch}). Against the
 * grouped-by-kind fold these assertions FAIL (RED); the in-order fold makes them pass.
 */
final class Regression_led2_cert_ordering_sigma {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  // ---- CBOR certificate builders (Conway conway.cddl, tx-body key 4) --------------------------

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

  /** {@code stake_reg_deleg_cert = (11, stake_credential, pool_keyhash, coin)}. */
  private static byte[] regDelegCert(Credential c, byte[] poolId, long deposit) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4).writeUInt(11);
    writeCred(w, c);
    w.writeBytes(poolId).writeUInt(deposit);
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

  /** {@code pool_retirement = (4, pool_keyhash, epoch_no)}. */
  private static byte[] poolRetireCert(byte[] poolId, long epoch) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(4).writeBytes(poolId).writeUInt(epoch);
    return w.toByteArray();
  }

  /** A testnet stake-key reward account (CIP-19 type 14) for a pool's reward-account field. */
  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // type 14 (stake key), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  /** Wrap a list of certificate CBOR blobs into a minimal tx body {@code {4: [certs…]}}. */
  private static StakeDelegationCerts.TxStakeCerts decodeInOrder(byte[]... certs) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(4).writeArrayHeader(certs.length);
    for (byte[] c : certs) {
      w.writeEncoded(c);
    }
    return StakeDelegationCerts.fromTxBody(w.toByteArray());
  }

  // ---- stake / σ scaffolding (mirrors SyntheticSigmaExactnessTest) ----------------------------

  /** A CIP-19 base address whose staking credential is {@code key(stakeByte)}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11); // payment (irrelevant to stake)
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** A tx that produces {@code coin} at the base address staked by {@code key(stakeByte)}. */
  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  /** Freeze the live state into a fresh mark at {@code epoch}. */
  private static void freeze(LedgerState s, long epoch) {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, epoch);
    s.tickEpoch();
  }

  /** The absolute frozen σ (numerator) bean assigns {@code poolId} in the given epoch's snapshot. */
  private static long sigmaAtEpoch(LedgerState s, long epoch, byte[] poolId) {
    return s.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  // ---- the three intra-tx orderings ----------------------------------------------------------

  /**
   * {@code [dereg C, reg C]}: on-chain C ends registered with the new deposit (the plain reg does
   * not re-delegate, so C is undelegated afterwards). The grouped fold left C unregistered with no
   * deposit.
   */
  @Test
  void deregThenReRegisterKeepsCredentialRegisteredWithNewDeposit() {
    Credential c = key(0x11);
    byte[] pool = filled(28, 0xAA);
    LedgerState s = new LedgerState();

    // Establish: C registered (deposit 500) + delegated to a (registered) pool P.
    s.applyStakeCerts(
        decodeInOrder(
            poolRegCert(pool, filled(32, 0xBA), rewardAccount(0x91)),
            regCert(c, 500L),
            delegCert(c, pool)));
    assertTrue(s.isRegistered(c), "precondition: C registered");
    assertEquals(Optional.of(HEX.formatHex(pool)), s.delegatedPool(c), "precondition: C delegated");

    // The adversarial tx, in wire order: de-register C, then re-register it with a new deposit.
    s.applyStakeCerts(decodeInOrder(unregCert(c, 500L), regCert(c, 750L)));

    assertTrue(s.isRegistered(c), "on-chain: [dereg, reg] leaves C registered");
    assertEquals(
        Optional.of(750L), s.stakeDepositOf(c), "the re-registration's deposit is recorded");
    assertEquals(
        Optional.empty(),
        s.delegatedPool(c),
        "the plain reg does not re-delegate (dereg dropped it)");
  }

  /**
   * {@code [dereg C, reg_deleg C→P]}: on-chain C stays registered and delegated to P, so its stake
   * counts in σ(P). The grouped fold ran the de-registration last and dropped C entirely → σ(P)
   * under-counts by C's whole stake.
   */
  @Test
  void deregThenRegDelegateKeepsDelegatorInSigma() {
    Credential c = key(0x22);
    byte[] pool = filled(28, 0xBB);
    LedgerState s = new LedgerState();

    // Establish: pool P registered, C registered + delegated to P, C holds 100 of UTxO stake.
    s.applyStakeCerts(
        decodeInOrder(
            poolRegCert(pool, filled(32, 0xBC), rewardAccount(0x92)),
            regCert(c, 500L),
            delegCert(c, pool)));
    s.applyTransaction(produce(0xA2, 0x22, 100L));

    // Wire order: de-register C, then re-register AND re-delegate it to P.
    s.applyStakeCerts(decodeInOrder(unregCert(c, 500L), regDelegCert(c, pool, 600L)));

    assertTrue(s.isRegistered(c), "on-chain: C stays registered");
    assertEquals(
        Optional.of(HEX.formatHex(pool)), s.delegatedPool(c), "on-chain: C stays delegated");

    freeze(s, 300L);
    // The mark frozen at the boundary (leads currentEpoch()+1) carries C's 100 of UTxO stake;
    // the grouped fold dropped C entirely → 0.
    assertEquals(
        100L,
        sigmaAtEpoch(s, s.currentEpoch() + 1, pool),
        "delegator stays in σ under in-order application");
  }

  /**
   * {@code [pool_retirement P, pool_registration P]}: the re-registration cancels the pending
   * retirement, so P is not reaped and stays electable with its delegators' σ. The grouped fold
   * cancelled first (nothing pending yet) and scheduled the retirement afterwards, so P was reaped
   * at the boundary → σ(P) = 0.
   */
  @Test
  void poolRetireThenReRegisterKeepsPoolElectable() {
    Credential d = key(0x33);
    byte[] pool = filled(28, 0xCC);
    byte[] vrf = filled(32, 0xCD);
    LedgerState s = new LedgerState();

    // Establish: P registered, delegator D registered + delegated to P with 500 of UTxO stake.
    s.applyStakeCerts(
        decodeInOrder(
            poolRegCert(pool, vrf, rewardAccount(0x93)), regCert(d, 500L), delegCert(d, pool)));
    s.applyTransaction(produce(0xA3, 0x33, 500L));
    assertTrue(s.isPoolRegistered(HEX.formatHex(pool)), "precondition: P registered");

    // Wire order: retire P at epoch 301, then re-register P (cancels the pending retirement).
    s.applyStakeCerts(
        decodeInOrder(
            poolRetireCert(pool, 301L), poolRegCert(pool, vrf, rewardAccount(0x93))));
    assertFalse(
        s.pendingRetirements().containsKey(HEX.formatHex(pool)),
        "on-chain: the re-registration cancels the retirement");

    // Freeze at epoch 300 → tick to 301; POOLREAP at 301 would reap a still-pending P.
    freeze(s, 300L);
    // The mark frozen at the 300→301 boundary (leads currentEpoch()+1) must still carry P's stake.
    assertEquals(
        500L,
        sigmaAtEpoch(s, s.currentEpoch() + 1, pool),
        "re-registered pool stays electable (grouped fold reaped it → 0)");
    assertTrue(s.isPoolRegistered(HEX.formatHex(pool)), "P remains registered after the boundary");
  }
}
