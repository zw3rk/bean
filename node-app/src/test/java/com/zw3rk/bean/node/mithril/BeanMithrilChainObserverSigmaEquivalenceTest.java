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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The σ-equivalence gate design phase S3 requires (CLAUDE.md "Synthetic ground truth" +
 * {@code lode/plan/bean-native-mithril.md} §3's OQ-8): a <b>synthetic</b> ledger scenario where
 * every credential's stake is known by construction, driven through bean's real σ pipeline
 * ({@code applyStakeCerts}/{@code applyTransaction}/{@code tickEpoch}, the exact mechanism {@link
 * SyntheticSigmaExactnessTest} in {@code ledger-conway} already pins), then asserting {@link
 * BeanMithrilChainObserver#stakeDistribution} returns <b>the same numbers</b> as {@link
 * com.zw3rk.bean.ledger.conway.PoolDistributionSource#poolDistributionForEpoch} — the exact
 * σ source Praos leader election / the header validator consume ({@code
 * com.zw3rk.bean.consensus.runtime.LedgerStateTracker}, which {@link
 * com.zw3rk.bean.node.PeerHeaderValidator} reads).
 *
 * <p>This is deliberately <b>not</b> a live differential against {@code cardano-cli query
 * stake-distribution} (that remains a real, separate, later gate — {@code
 * lode/research/mithril/bean-native-signer.md} OQ-8, which needs a live preprod node). What this
 * test proves offline, deterministically, in CI, with zero external infra: the observer's
 * conversion (byte-array pool id → lowercase hex, {@code PoolStake -> total-stake-in-Lovelace})
 * loses/changes <b>no</b> number and forks <b>no</b> second stake computation — the two things a
 * parallel/forked pipeline (the owner's reuse directive explicitly forbids) or a lossy conversion
 * would break. Both failure modes would show up here as a local assertion failure, never needing a
 * live oracle to bisect.
 */
final class BeanMithrilChainObserverSigmaEquivalenceTest {

  @TempDir Path tempDir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction fund(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolRegistration poolReg(byte[] poolId, int vrfByte, int rewardAcctByte) {
    return new PoolRegistration(
        poolId,
        filled(32, vrfByte),
        new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, rewardAcctByte)), List.of()));
  }

  private static final byte[] POOL_A = filled(28, 0xA1);
  private static final byte[] POOL_B = filled(28, 0xB2);

  /**
   * Register pools A/B, register + delegate three stake keys (D1,D2 -> A, D3 -> B), fund their
   * UTxO with known amounts (D1=300, D2=200, D3=100), freeze one epoch boundary. Known-by-
   * construction truth: {@code A = 300 + 200 = 500}, {@code B = 100}, total {@code = 600}.
   */
  private static LedgerState syntheticScenario() {
    LedgerState s = new LedgerState();
    Credential d1 = Credential.keyHash(filled(28, 0x11));
    Credential d2 = Credential.keyHash(filled(28, 0x22));
    Credential d3 = Credential.keyHash(filled(28, 0x33));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(d1, d2, d3),
            List.of(),
            List.of(poolReg(POOL_A, 0xA9, 0x91), poolReg(POOL_B, 0xB9, 0x92)),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(d1, POOL_A), new PoolDelegation(d2, POOL_A), new PoolDelegation(d3, POOL_B)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(fund(0xC1, 0x11, 300L));
    s.applyTransaction(fund(0xC2, 0x22, 200L));
    s.applyTransaction(fund(0xC3, 0x33, 100L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 500L); // currentEpoch = 500
    s.tickEpoch(); // 500 -> 501; live state freezes into the mark, which governs epoch 502
    return s;
  }

  @Test
  void stakeDistributionMatchesTheHandComputedTruthAndTheInternalSigmaSource() {
    LedgerState ledger = syntheticScenario();
    LedgerStateTracker sigmaSource = new LedgerStateTracker(ledger); // the SAME class PeerHeaderValidator reads
    long epoch = sigmaSource.currentEpoch() + 1; // 502 — the frozen mark

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0, 1L, filled(32, 0x01), filled(90, 0x02), filled(10, 0x03));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(sigmaSource, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);

      Map<String, Long> observed = observer.stakeDistribution(epoch);
      HexFormat hex = HexFormat.of();

      // (1) Known-by-construction ground truth (CLAUDE.md "Synthetic ground truth"): the numbers
      // are hand-computable from the scenario above, independent of any pipeline internals.
      assertEquals(2, observed.size());
      assertEquals(500L, observed.get(hex.formatHex(POOL_A)), "pool A = D1(300) + D2(200)");
      assertEquals(100L, observed.get(hex.formatHex(POOL_B)), "pool B = D3(100)");

      // (2) σ-EQUIVALENCE (the required gate): the observer's output must be the identical numbers
      // the internal PoolDistributionSource — bean's own leader-election σ — reports for the same
      // epoch. Built independently here (not by calling the observer again) so this assertion can
      // only pass if both paths agree, never by construction.
      PoolDistribution truth = sigmaSource.poolDistributionForEpoch(epoch).orElseThrow();
      Map<String, Long> fromSigmaSource = new LinkedHashMap<>();
      for (PoolDistribution.PoolStake pool : truth.pools()) {
        fromSigmaSource.put(hex.formatHex(pool.poolId()), pool.totalStake());
      }
      assertEquals(
          fromSigmaSource,
          observed,
          "MithrilChainObserver must report EXACTLY the leader-election sigma source's numbers —"
              + " no forked/second stake computation");
      // And the total matches too (denominator sanity — no pool silently dropped or double-counted).
      assertEquals(
          600L,
          observed.values().stream().mapToLong(Long::longValue).sum(),
          "500 + 100 = 600, matching totalActiveStake");
      assertEquals(600L, truth.totalActiveStake());
    }
  }
}
