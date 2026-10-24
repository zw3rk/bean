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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 7 — the undo journal under the NEW order.
 *
 * <p>Every closure the boundary records restores an ABSOLUTE prior value captured at its own
 * execution ({@code mergeReward}, {@code setPots}, {@code recordedRotate}, and {@code
 * reapRetiredPools}' per-map puts), and the journal replays in reverse recording order — so
 * permuting the forward steps cannot corrupt a rollback. That is an argument, not evidence; this is
 * the evidence. A reorg across the boundary must restore the pre-tick state exactly, or the σ
 * denominator becomes a function of the node's reorg history instead of the chain (the #156
 * kill-switch hazard, now re-armed on a different order).
 *
 * <p>The boundary under test fires BOTH moved effects at once: a pool is reaped (deposit refund,
 * pool + params + Leios key removal, delegation clear) and a gov-action deposit is returned.
 */
final class Regression_w36_boundary_reorg_restores_bitforbit {

  private static final long SEED_EPOCH = 300L;
  private static final long POOL_DEPOSIT = 500L;
  private static final long GOV_DEPOSIT = 1_000L;

  private static final byte[] LIVE = filled(28, 0xC1);
  private static final byte[] DYING = filled(28, 0xC2);
  private static final String LIVE_HEX = HexFormat.of().formatHex(LIVE);
  private static final String DYING_HEX = HexFormat.of().formatHex(DYING);
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /**
   * Both moved effects due at the boundary into {@code SEED_EPOCH + 1}: DYING retires (its reward
   * account 0x96 is registered and delegates to LIVE, so the refund is a σ credit, not a treasury
   * one), and the tracked gov deposit expires (return credential 0xA1, also delegating to LIVE).
   */
  private static LedgerState scenario() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W42);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1), key(0xA2), key(0x96)),
            List.of(),
            List.of(
                new PoolRegistration(LIVE, filled(32, 0xCA), pp(0x95)),
                new PoolRegistration(DYING, filled(32, 0xCB), pp(0x96))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(key(0xA1), LIVE),
                new PoolDelegation(key(0xA2), DYING),
                new PoolDelegation(key(0x96), LIVE)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x21, 0xA1, 700L));
    s.applyTransaction(produce(0x22, 0xA2, 300L));
    s.applyTransaction(produce(0x23, 0x96, 100L));
    s.seedRewards(Map.of(key(0xA1), 7L));
    s.seedPots(new Pots(5_000L, 9_000L, 777L));
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.seedPoolLeiosKeys(
        Map.of(DYING_HEX, new LedgerState.LeiosKeyState(filled(96, 0x33), filled(48, 0x44), 299L)));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                GOV_DEPOSIT, rewardAccount(0xA1), new Governance.GovAction.InfoAction())),
        Map.of(ID, SEED_EPOCH - 1)); // completed epoch 300 > 299 ⇒ returns at this very boundary
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(DYING, SEED_EPOCH + 1))));
    return s;
  }

  /** Everything the boundary can touch, rendered as one comparable string. */
  private static String fingerprint(LedgerState s) {
    StringBuilder sb = new StringBuilder();
    sb.append("epoch=").append(s.currentEpoch());
    sb.append(" pools=")
        .append(
            new TreeMap<>(
                s.registeredPoolIds().stream()
                    .collect(
                        Collectors.toMap(
                            p -> p,
                            p ->
                                s.poolParametersOf(p)
                                    .map(Regression_w36_boundary_reorg_restores_bitforbit::render)
                                    .orElse("-")))));
    sb.append(" currentParams=")
        .append(
            new TreeMap<>(
                s.registeredPoolIds().stream()
                    .collect(
                        Collectors.toMap(
                            p -> p,
                            p ->
                                s.currentPoolParametersOf(p)
                                    .map(Regression_w36_boundary_reorg_restores_bitforbit::render)
                                    .orElse("-")))));
    sb.append(" leiosKeys=")
        .append(
            new TreeMap<>(
                s.poolLeiosKeys().entrySet().stream()
                    .collect(
                        Collectors.toMap(
                            Map.Entry::getKey,
                            e ->
                                HexFormat.of().formatHex(e.getValue().blsPubKey())
                                    + "@"
                                    + e.getValue().registeredEpoch()))));
    sb.append(" delegations=")
        .append(
            List.of(key(0xA1), key(0xA2), key(0x96)).stream()
                .map(
                    c -> HexFormat.of().formatHex(c.hash()) + "->" + s.delegatedPool(c).orElse("-"))
                .sorted()
                .collect(Collectors.joining(",")));
    sb.append(" rewards=")
        .append(
            List.of(key(0xA1), key(0xA2), key(0x96)).stream()
                .map(c -> HexFormat.of().formatHex(c.hash()) + "=" + s.rewardBalanceOf(c))
                .sorted()
                .collect(Collectors.joining(",")));
    sb.append(" pots=").append(s.pots().orElseThrow());
    sb.append(" fees=").append(s.rewardFeeSnapshot());
    sb.append(" proposals=")
        .append(
            new TreeMap<>(
                s.proposalDeposits().entrySet().stream()
                    .collect(
                        Collectors.toMap(
                            e ->
                                HexFormat.of().formatHex(e.getKey().txId())
                                    + "#"
                                    + e.getKey().index(),
                            e ->
                                e.getValue().deposit()
                                    + "->"
                                    + HexFormat.of()
                                        .formatHex(e.getValue().returnCredential().hash())
                                    + "@"
                                    + e.getValue().expiresAfter()))));
    sb.append(" mark=").append(render(s.stakeSnapshots().orElseThrow().mark()));
    sb.append(" set=").append(render(s.stakeSnapshots().orElseThrow().set()));
    sb.append(" go=").append(render(s.stakeSnapshots().orElseThrow().go()));
    return sb.toString();
  }

  /** Pool parameters by value — a record toString would compare byte-array identities. */
  private static String render(PoolParameters params) {
    return params.pledge()
        + "/"
        + params.cost()
        + "/"
        + params.margin()
        + "/"
        + HexFormat.of().formatHex(params.rewardAccount().hash());
  }

  private static String render(StakeSnapshot snapshot) {
    String stake =
        snapshot.stake().entrySet().stream()
            .map(e -> HexFormat.of().formatHex(e.getKey().hash()) + "=" + e.getValue())
            .sorted()
            .collect(Collectors.joining(","));
    String poolSet =
        snapshot.poolVrfs() == null
            ? "<legacy>"
            : snapshot.poolVrfs().keySet().stream().sorted().collect(Collectors.joining(","));
    return "[" + stake + "|" + new TreeMap<>(snapshot.stakeByPool()) + "|" + poolSet + "]";
  }

  @Test
  void aReorgAcrossAW36BoundaryRestoresEveryTouchedField() {
    LedgerState s = scenario();
    s.enableJournal(10);
    String before = fingerprint(s);

    s.beginBlock(pt(100));
    s.tickEpoch(); // POOLREAP + returns, THEN SNAP — all inside this block's undo frame
    s.commitBlock();

    assertFalse(s.isPoolRegistered(DYING_HEX), "the boundary really did reap the pool");
    assertFalse(s.poolLeiosKeys().containsKey(DYING_HEX), "and dropped its Leios voting key");
    assertFalse(s.proposalDeposits().containsKey(ID), "and returned the gov deposit");
    PoolDistribution governing = s.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow();
    assertEquals(
        700L + 7L + GOV_DEPOSIT + 100L + POOL_DEPOSIT,
        governing.totalActiveStake(),
        "and froze a mark that already reflects all of it");

    s.rollbackTo(pt(0));

    assertEquals(
        before,
        fingerprint(s),
        "a reorg across a w36 boundary restores every field the reordered steps touched —"
            + " pools, params, Leios keys, delegations, rewards, pots, the fee snapshot, the"
            + " tracked deposits and all three stake snapshots");
    assertTrue(s.isPoolRegistered(DYING_HEX), "including the reaped pool itself");
    assertEquals(SEED_EPOCH, s.currentEpoch(), "and the pre-tick epoch");
  }

  /** Re-applying the identical boundary after the rollback re-freezes the identical mark. */
  @Test
  void aReappliedW36BoundaryRefreezesTheIdenticalMark() {
    LedgerState s = scenario();
    s.enableJournal(10);

    s.beginBlock(pt(100));
    s.tickEpoch();
    s.commitBlock();
    String first = fingerprint(s);

    s.rollbackTo(pt(0));
    s.beginBlock(pt(100));
    s.tickEpoch();
    s.commitBlock();

    assertEquals(
        first,
        fingerprint(s),
        "the boundary is a function of the chain, not of the node's reorg history");
  }
}
