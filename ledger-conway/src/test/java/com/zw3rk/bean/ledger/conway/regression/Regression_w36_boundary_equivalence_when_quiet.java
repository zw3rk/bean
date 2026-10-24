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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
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
 * Finding 1, test 5 — the observational-equivalence pin. At a QUIET boundary (no pool retiring, no
 * gov action expiring or enacted, no pending treasury donation) the two EPOCH orders must produce
 * the identical state, because the only steps whose position changed did nothing.
 *
 * <p>This is the guard against an accidental behaviour change riding the reorder. Three things in
 * particular must NOT move and are compared here: the credited reward update ({@code
 * applyRewardUpdate}, NEWEPOCH-level under both revisions — {@code
 * Conway/Rules/NewEpoch.hs:168-174} runs it BEFORE EPOCH), the block-count rotation ({@code
 * nesBprev ← nesBcur}, {@code NewEpoch.hs:183-184}), and the {@code ssFee} freeze (order-invariant:
 * POOLREAP touches only {@code utxosDeposited}, and the EPOCH body only the donation/deposit pots,
 * so the fee residue is the same either way — {@code Shelley/Rules/PoolReap.hs:217}).
 *
 * <p>The comparison is deliberately wide: the frozen mark's per-credential stake, its per-pool
 * aggregation, its frozen pool set, both governing distributions, the pots, the fee snapshot, the
 * epoch, and both block-count maps.
 */
final class Regression_w36_boundary_equivalence_when_quiet {

  private static final long SEED_EPOCH = 300L;

  private static final byte[] POOL_A = filled(28, 0xA0);
  private static final byte[] POOL_B = filled(28, 0xB0);
  private static final String POOL_A_HEX = HexFormat.of().formatHex(POOL_A);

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

  /**
   * Two pools, two delegators with UTxO and reward balances, seeded pots with a non-zero fee
   * residue, and a block count to rotate. Nothing retires, nothing expires, nothing is donated.
   */
  private static LedgerState quiet(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x12)),
            List.of(),
            List.of(
                new PoolRegistration(POOL_A, filled(32, 0xFA), pp(0x91)),
                new PoolRegistration(POOL_B, filled(32, 0xFB), pp(0x92))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A), new PoolDelegation(key(0x12), POOL_B)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x01, 0x11, 700L));
    s.applyTransaction(produce(0x02, 0x12, 300L));
    s.seedRewards(Map.of(key(0x11), 11L, key(0x12), 12L));
    s.seedPots(new Pots(5_000L, 9_000L, 777L));
    s.seedPoolDeposit(500L); // seeded but never refunded — nothing retires
    s.seedBlocksThisEpoch(Map.of(POOL_A_HEX, 3L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    return s;
  }

  /** A comparable, order-insensitive rendering of one frozen snapshot. */
  private static String render(StakeSnapshot snapshot) {
    String stake =
        snapshot.stake().entrySet().stream()
            .map(e -> HexFormat.of().formatHex(e.getKey().hash()) + "=" + e.getValue())
            .sorted()
            .collect(Collectors.joining(","));
    String byPool = new TreeMap<>(snapshot.stakeByPool()).toString();
    String poolSet =
        snapshot.poolVrfs() == null
            ? "<legacy>"
            : snapshot.poolVrfs().entrySet().stream()
                .map(e -> e.getKey() + "=" + HexFormat.of().formatHex(e.getValue()))
                .sorted()
                .collect(Collectors.joining(","));
    return "stake[" + stake + "] byPool" + byPool + " poolSet[" + poolSet + "]";
  }

  private static String render(PoolDistribution pd) {
    return pd.totalActiveStake()
        + "|"
        + pd.pools().stream()
            .map(
                p ->
                    HexFormat.of().formatHex(p.poolId())
                        + ":"
                        + p.stakeNumerator()
                        + "/"
                        + p.stakeDenominator())
            .sorted()
            .collect(Collectors.joining(","));
  }

  @Test
  void aQuietBoundaryIsIdenticalUnderBothGenerations() {
    LedgerState w35 = quiet(LeiosPrototype.NONE);
    LedgerState w36 = quiet(LeiosPrototype.W42);

    w35.tickEpoch();
    w36.tickEpoch();

    assertEquals(w35.currentEpoch(), w36.currentEpoch(), "the epoch advanced by one either way");
    assertEquals(
        render(w35.stakeSnapshots().orElseThrow().mark()),
        render(w36.stakeSnapshots().orElseThrow().mark()),
        "the frozen mark — per-credential stake, per-pool aggregation and frozen pool set — is"
            + " identical when no boundary effect fires");
    assertEquals(
        render(w35.stakeSnapshots().orElseThrow().set()),
        render(w36.stakeSnapshots().orElseThrow().set()),
        "so is the rotated set");
    assertEquals(
        render(w35.poolDistributionForEpoch(SEED_EPOCH + 1).orElseThrow()),
        render(w36.poolDistributionForEpoch(SEED_EPOCH + 1).orElseThrow()),
        "and the distribution governing the epoch just entered");
    assertEquals(
        render(w35.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow()),
        render(w36.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow()),
        "and the one the fresh mark governs");
    assertEquals(
        w35.rewardFeeSnapshot(),
        w36.rewardFeeSnapshot(),
        "ssFee is order-invariant — the fee freeze must not move with the reorder");
    assertEquals(w35.pots().orElseThrow(), w36.pots().orElseThrow(), "the pots are untouched");
    assertEquals(
        w35.blocksThisEpochOf(POOL_A_HEX),
        w36.blocksThisEpochOf(POOL_A_HEX),
        "nesBcur was reset either way");
    assertEquals(
        w35.blocksPrevEpochOf(POOL_A_HEX),
        w36.blocksPrevEpochOf(POOL_A_HEX),
        "rotateBlocks is NEWEPOCH-level — it must not move with the reorder");
    assertEquals(3L, w36.blocksPrevEpochOf(POOL_A_HEX), "and it really did rotate");
    assertEquals(
        new TreeMap<>(
            w35.registeredPoolIds().stream().collect(Collectors.toMap(p -> p, p -> true))),
        new TreeMap<>(
            w36.registeredPoolIds().stream().collect(Collectors.toMap(p -> p, p -> true))),
        "no pool was reaped under either order");
    assertEquals(
        w35.rewardBalanceOf(key(0x11)),
        w36.rewardBalanceOf(key(0x11)),
        "no deposit was refunded or returned under either order");
  }
}
