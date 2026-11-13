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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
/**
 * The indexer folds Dijkstra (protocol major 12). A Dijkstra block must state the closure of the
 * Endorser Block it certifies; that closure folds onto the parent state before the epoch tick
 * (WS92, as {@code LedgerStateTracker.apply}); a Dijkstra boundary takes Dijkstra's EPOCH order
 * (POOLREAP before SNAP) on a W42 network, and Conway's on any other.
 */
final class Regression_indexer_dijkstra_era_and_certified_closure {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long BASE_STAKE = 100L;
  private static final long SEED_EPOCH = 42L;
  private static final long RETIRE_EPOCH = 43L;
  private static final long FEE = 10L;

  private static final byte[] RETIRING = filled(28, 0xD0);
  private static final byte[] KEEPER = filled(28, 0xD1);
  private static final byte[] FUNDING_TX = bytes(32, 0x19);

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /** + Major 12 maps to the Dijkstra era, and the table still ends there. */
  @Test
  @DisplayName("major 12 is DIJKSTRA; 13 and above still fail closed")
  void majorTwelveIsDijkstra() {
    assertEquals("DIJKSTRA", LedgerAccountingProvider.eraForProtocol(12));
    assertEquals("CONWAY", LedgerAccountingProvider.eraForProtocol(11));
    assertThrows(IllegalArgumentException.class, () -> LedgerAccountingProvider.eraForProtocol(13));
  }

  /** + W42: a Dijkstra boundary freezes the mark AFTER the reaped pool's refund. */
  @Test
  @DisplayName("W42 Dijkstra block: POOLREAP before SNAP, the refund is in the mark")
  void dijkstraBoundaryTakesDijkstrasOrder() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    LedgerAccountingProvider.ApplyResult applied =
        applyDijkstra(provider, RETIRE_EPOCH, List.of(), List.of());

    assertEquals("DIJKSTRA", applied.state().era());
    assertEquals(
        BASE_STAKE + POOL_DEPOSIT,
        sigmaOf(provider.poolDistribution(RETIRE_EPOCH + 1).orElseThrow(), KEEPER),
        "Dijkstra EPOCH reaps the pool first, so its refund is in the frozen mark");
  }

  /** - Without W42 a Dijkstra block is refused, state untouched (it used to fold Conway's order). */
  @Test
  @DisplayName("not W42: a Dijkstra block is refused and the state is untouched")
  void withoutW42TheBlockIsRefused() {
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    LedgerAccountingProvider.StateView before = provider.state();

    assertThrows(
        IllegalStateException.class,
        () -> applyDijkstra(provider, RETIRE_EPOCH, List.of(), List.of()));

    assertEquals(before, provider.state());
  }

  /** - A Dijkstra block that does not state its closure is refused, state untouched. */
  @Test
  @DisplayName("a Dijkstra block must state its closure")
  void unstatedClosureIsRefused() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    LedgerAccountingProvider.StateView before = provider.state();

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> applyDijkstra(provider, RETIRE_EPOCH, List.of(), null));

    assertTrue(refused.getMessage().contains("certified closure"), refused.getMessage());
    assertEquals(before, provider.state());
  }

  /** - A pre-Dijkstra block cannot carry a closure. */
  @Test
  @DisplayName("a Conway block cannot carry a certified closure")
  void conwayBlockWithAClosureIsRefused() {
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    LedgerAccountingProvider.StateView before = provider.state();

    LedgerAccountingProvider.Block conway =
        new LedgerAccountingProvider.Block(
            chain(),
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x35)),
            SEED_EPOCH,
            9,
            0,
            bytes(28, 0x7A),
            List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> provider.apply(conway, List.of(), List.of(spendFunding(FEE))));
    assertEquals(before, provider.state());
  }

  /**
   * + The closure folds BEFORE the tick: its fee is in the pots the completed epoch ends with. The
   * same transaction as the block's own folds after the tick, so the completed epoch has no fee.
   */
  @Test
  @DisplayName("a certified closure belongs to the epoch it is applied onto")
  void closureFoldsBeforeTheTick() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider asClosure = providerAtSeedEpoch();
    LedgerAccountingProvider asBodyTx = providerAtSeedEpoch();

    LedgerAccountingProvider.ApplyResult withClosure =
        applyDijkstra(asClosure, RETIRE_EPOCH, List.of(), List.of(spendFunding(FEE)));
    LedgerAccountingProvider.ApplyResult inBody =
        applyDijkstra(asBodyTx, RETIRE_EPOCH, List.of(spendFunding(FEE)), List.of());

    assertEquals(
        FEE,
        withClosure.boundaries().getLast().completedEpoch().pots().fees(),
        "the closure's fee is paid in the epoch being closed");
    assertEquals(
        0L,
        inBody.boundaries().getLast().completedEpoch().pots().fees(),
        "the block's own transaction is folded after the tick");
    assertEquals(
        1,
        withClosure.transactions().size(),
        "the closure's transaction is reported with the block that carries its certificate");
  }

  /** The fingerprint covers the closure: another closure is not a redelivery. */
  @Test
  @DisplayName("a redelivery with a different closure is refused")
  void redeliveryMustCarryTheSameClosure() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    applyDijkstra(provider, SEED_EPOCH, List.of(), List.of());

    assertThrows(
        IllegalArgumentException.class,
        () -> applyDijkstra(provider, SEED_EPOCH, List.of(), List.of(spendFunding(FEE))));
  }

  private static LedgerAccountingProvider.BlockTransaction spendFunding(long fee) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(FUNDING_TX)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseAddress(0x96))
            .writeUInt(BASE_STAKE - fee)
            .writeUInt(2)
            .writeUInt(fee)
            .toByteArray();
    return new LedgerAccountingProvider.BodyTransaction(
        body, true, LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  private static LedgerAccountingProvider.ChainIdentity chain() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  /** Applies a Dijkstra block that states {@code closure} ({@code null}: not stated). */
  private static LedgerAccountingProvider.ApplyResult applyDijkstra(
      LedgerAccountingProvider provider,
      long epoch,
      List<LedgerAccountingProvider.BlockTransaction> transactions,
      List<LedgerAccountingProvider.BlockTransaction> closure) {
    return provider.apply(dijkstraBlock(epoch, transactions), List.of(), closure);
  }

  private static LedgerAccountingProvider.Block dijkstraBlock(
      long epoch, List<LedgerAccountingProvider.BlockTransaction> transactions) {
    return new LedgerAccountingProvider.Block(
        chain(),
        0L,
        Optional.empty(),
        new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x35)),
        epoch,
        12,
        0,
        bytes(28, 0x7A),
        transactions);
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
    byte[] fundingTx = FUNDING_TX;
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
