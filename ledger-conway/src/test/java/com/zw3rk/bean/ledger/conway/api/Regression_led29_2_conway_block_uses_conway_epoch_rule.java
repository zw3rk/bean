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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LED29-2 — the epoch-boundary rule follows the block's era, not the prototype alone.
 *
 * <p>{@code LedgerAccountingProvider.apply} called the 1-arg {@code ledger.tickEpoch(rewards)},
 * which selects the Dijkstra EPOCH order (POOLREAP before SNAP) whenever {@code
 * leiosPrototype().atLeast(W36)} — even for a Conway block, whose rule runs SNAP first and returns
 * expired-proposal deposits only after it. The fix passes the era-derived flag: {@code atLeast(W36)
 * && "DIJKSTRA".equals(blockEra)}.
 *
 * <p>The scenario retires pool {@code RETIRING} at the boundary the test crosses: under Conway's
 * order the frozen mark predates the 500 ADA deposit refund (the keeper's sigma is just the
 * delegation); under Dijkstra's it already contains the refund. The W36 test below discriminates:
 * it fails while the provider ticks the prototype's rule unconditionally.
 */
final class Regression_led29_2_conway_block_uses_conway_epoch_rule {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long BASE_STAKE = 100L;
  private static final long SEED_EPOCH = 42L;
  private static final long RETIRE_EPOCH = 43L;

  private static final byte[] RETIRING = filled(28, 0xD0);
  private static final byte[] KEEPER = filled(28, 0xD1);

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  @DisplayName("W36-armed: a Conway boundary freezes the mark before POOLREAP")
  void w36ConwayBoundaryKeepsConwayOrder() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    provider.apply(block(RETIRE_EPOCH));

    assertEquals(RETIRE_EPOCH, provider.state().currentEpoch());
    LedgerAccountingProvider.PoolDistributionView distribution =
        provider.poolDistribution(RETIRE_EPOCH + 1).orElseThrow();
    assertEquals(
        BASE_STAKE,
        sigmaOf(distribution, KEEPER),
        "Conway EPOCH (SNAP first): the mark frozen at the reap boundary predates the refund");
    assertEquals(BASE_STAKE, distribution.totalActiveStake(), "and the sigma denominator does too");
  }

  @Test
  @DisplayName("unarmed: the same Conway boundary keeps Conway order (control)")
  void unarmedConwayBoundaryKeepsConwayOrder() {
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    provider.apply(block(RETIRE_EPOCH));

    LedgerAccountingProvider.PoolDistributionView distribution =
        provider.poolDistribution(RETIRE_EPOCH + 1).orElseThrow();
    assertEquals(BASE_STAKE, sigmaOf(distribution, KEEPER));
    assertEquals(BASE_STAKE, distribution.totalActiveStake());
  }

  @Test
  @DisplayName("a Dijkstra-era block never reaches the boundary fold")
  void dijkstraEraBlockIsRefusedBeforeAnyBoundary() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    assertThrows(
        IllegalArgumentException.class,
        () -> provider.apply(blockWithMajor(RETIRE_EPOCH, 12)),
        "protocol major 12 names no era the accounting provider folds");
    assertEquals(SEED_EPOCH, provider.state().currentEpoch(), "nothing was folded");
  }

  private static long sigmaOf(
      LedgerAccountingProvider.PoolDistributionView distribution, byte[] poolId) {
    return distribution.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(LedgerAccountingProvider.PoolStakeView::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * A provider restored from a checkpoint of a fold at {@code SEED_EPOCH} where {@code RETIRING}
   * (reward account 0x96) retires at {@code RETIRE_EPOCH} and 0x96's {@code BASE_STAKE} delegates
   * to {@code KEEPER}.
   */
  private static LedgerAccountingProvider providerAtSeedEpoch() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    Credential delegator = Credential.keyHash(filled(28, 0x96));
    PoolParameters retiringParams =
        new PoolParameters(
            1_000L,
            340L,
            Ratio.of(1, 50),
            delegator,
            List.of(Credential.keyHash(filled(28, 0x77))));
    PoolParameters keeperParams =
        new PoolParameters(
            1_000L,
            340L,
            Ratio.of(1, 50),
            Credential.keyHash(filled(28, 0x95)),
            List.of(Credential.keyHash(filled(28, 0x77))));
    byte[] vrfRetiring = bytes(32, 0xDA);
    byte[] vrfKeeper = bytes(32, 0xDB);
    // The live registration set (pool id to VRF) must be seeded before the parameters: it gates
    // seedPoolParams and becomes the frozen pool set the mark's distribution filters by.
    ledger.seedPoolVrfKeys(Map.of(bytesHex(RETIRING), vrfRetiring, bytesHex(KEEPER), vrfKeeper));
    Map<String, PoolParameters> params =
        Map.of(bytesHex(RETIRING), retiringParams, bytesHex(KEEPER), keeperParams);
    ledger.seedPoolParams(params);
    ledger.seedCurrentPoolParams(params);
    ledger.seedPendingRetirements(Map.of(bytesHex(RETIRING), RETIRE_EPOCH));
    ledger.seedDelegations(Map.of(delegator, KEEPER));
    ledger.seedRegisteredStake(List.of(delegator));
    // The delegator's stake is live UTxO (as in a followed chain), not rewards.
    byte[] fundingTx = bytes(32, 0x19);
    ledger.seedUtxo(new Transaction.Input(fundingTx, 0), baseAddress(0x96), BASE_STAKE);
    ledger.seedPoolDeposit(POOL_DEPOSIT);
    LedgerAccountingProvider.UtxoSeed liveFunding =
        new LedgerAccountingProvider.UtxoSeed(
            new LedgerDryRun.InputRef(fundingTx, 0),
            new LedgerTransactionProjection.Output(
                baseAddress(0x96), new LedgerTransactionProjection.Value(BASE_STAKE, List.of())));
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8),
        LedgerStateCheckpointCodec.encode(ledger.snapshot()),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(liveFunding),
        0L);
  }

  private static LedgerAccountingProvider.Block block(long epoch) {
    return blockWithMajor(epoch, 9);
  }

  private static LedgerAccountingProvider.Block blockWithMajor(long epoch, int protocolMajor) {
    return new LedgerAccountingProvider.Block(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
        0L,
        Optional.empty(),
        new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x35)),
        epoch,
        protocolMajor,
        0,
        bytes(28, 0x7A),
        List.of());
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(POOL_DEPOSIT);
      } else if (i == 9 || i == 10 || i == 11 || i == 30) {
        writer.writeTag(30).writeArrayHeader(2).writeUInt(i == 10 ? 3 : 0).writeUInt(1000);
      } else if (i == 12) {
        writer.writeArrayHeader(2).writeUInt(9).writeUInt(0);
      } else if (i == 15) {
        writer.writeMapHeader(0);
      } else if (i == 16) {
        writer.writeArrayHeader(2);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
      } else if (i == 17 || i == 18) {
        writer.writeArrayHeader(2).writeUInt(1).writeUInt(1);
      } else if (i == 22) {
        writer.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        writer.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        writer.writeUInt(i);
      }
    }
    return writer.toByteArray();
  }

  /** A CIP-19 base address whose staking credential is {@code stakeByte}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) stakeByte);
    return address;
  }

  private static String bytesHex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] filled(int n, int b) {
    return bytes(n, b);
  }
}
