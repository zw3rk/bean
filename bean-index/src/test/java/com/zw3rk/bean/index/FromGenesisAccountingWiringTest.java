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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis fold feeds accounting (W1c): the serve path folds blocks through {@link
 * IndexIngestor} → {@link ChainEventBus} → the accounting-projection subscription (the same wiring
 * {@code BeanIndexMain.wireAccountingProjection} installs). With the genesis seed ({@link
 * GenesisAccounting}) the projection ticks at the epoch boundary and σ / pots become non-empty; an
 * <b>unseeded</b> projection on the same fold stays degenerate ({@code currentEpoch == -1}, empty
 * σ) — exactly the pre-W1a behaviour on the default from-genesis path.
 *
 * <p>Note (resume caveat): on a persistent backend the backfill resumes after {@code index.tip()},
 * so an unseeded/empty projection would only ever see the post-tip tail — which is why the settled
 * accounting checkpoint (plan W2) is required there. This test drives the fold from genesis (a
 * fresh in-memory index), so the whole boundary is replayed.
 */
final class FromGenesisAccountingWiringTest {

  private static final long EPOCH = 100; // synthetic epoch length (slots)
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);

  private static final String SHELLEY_JSON =
      """
      {
        "maxLovelaceSupply": 45000000000000000,
        "epochLength": 86400,
        "activeSlotsCoeff": 0.05,
        "protocolParams": {
          "rho": 0.003, "tau": 0.20, "a0": 0.3, "nOpt": 150, "decentralisationParam": 1
        }
      }
      """;
  private static final String BYRON_JSON =
      """
      { "nonAvvmBalances": { "FUNDED": "30000000000000000" }, "avvmDistr": {} }
      """;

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

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock blockWithIssuer(
      long slot, int hashByte, long blockNo, byte[] issuer, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(FromGenesisAccountingWiringTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, issuer);
  }

  /**
   * Register pool A and delegate stake keys D1/D2 to it (the live cert state, folded from certs).
   */
  private static void registerPoolAndDelegations(LedgerState ls) {
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x22)),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL_A,
                    filled(32, 0xBA),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x91), List.of(key(0x77))))),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A), new PoolDelegation(key(0x22), POOL_A)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
  }

  /** Subscribe an accounting projection to the bus exactly as {@code BeanIndexMain} does. */
  private static void subscribe(ChainEventBus bus, LedgerAccountingProjection accounting) {
    bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> accounting.apply(f.block());
            case ChainEvent.RollBackward b -> accounting.rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> {
              // below the seed — not exercised here
            }
          }
        });
  }

  /** The absolute σ bean freezes for {@code poolId} into the next-epoch mark (currentEpoch + 1). */
  private static long sigmaOf(LedgerAccountingProjection p, byte[] poolId) {
    return p.poolDistributionForEpoch(p.currentEpoch() + 1).orElseThrow().pools().stream()
        .filter(ps -> Arrays.equals(ps.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::totalStake)
        .findFirst()
        .orElse(0L);
  }

  @Test
  void genesisSeededFoldTicksAndProducesNonEmptySigmaAndPots() {
    // Seed the accounting ledger from genesis (W1a), with the live pool/delegation cert state.
    LedgerState ls = new LedgerState();
    registerPoolAndDelegations(ls);
    GenesisAccounting.seed(ls, GenesisAccounting.parseShelley(SHELLEY_JSON), byronTotal());
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
            ls, EPOCH_OF, MAX_SUPPLY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, 20L, EPOCH);

    // Fold from genesis through the real IndexIngestor → bus → projection pipeline.
    ChainEventBus bus = new ChainEventBus();
    subscribe(bus, accounting);
    IndexIngestor ingestor = new IndexIngestor(new InMemoryIndex(), bus);

    // Epoch 0: D1=100, D2=200 delegate to pool A (via base-address stake); a pool-A block.
    ingestor.ingestBackfill(
        blockWithIssuer(10, 0xA1, 1, POOL_A, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L)));
    assertEquals(0L, accounting.currentEpoch(), "seeded at epoch 0");
    // reserves = maxLovelaceSupply − byronTotal = 45e15 − 30e15 = 15e15 at the seed (pre-tick).
    long seedReserves = accounting.pots().orElseThrow().reserves();
    assertEquals(15_000_000_000_000_000L, seedReserves, "genesis seed reserves");

    // A block in epoch 1 crosses the boundary → tickEpoch freezes σ into the new mark and evolves
    // the pots (monetary expansion draws from reserves — proof the reward tick actually ran).
    ingestor.ingestBackfill(blockWithIssuer(120, 0xB1, 2, POOL_A));

    assertEquals(1L, accounting.currentEpoch(), "the boundary tick advanced the epoch");
    assertTrue(accounting.pots().isPresent(), "pots stay present through the tick");
    assertTrue(
        accounting.pots().orElseThrow().reserves() < seedReserves,
        "reward-evolution tick drew monetary expansion from reserves");
    assertEquals(300L, sigmaOf(accounting, POOL_A), "pool A σ = Σ delegators (D1 100 + D2 200)");
  }

  @Test
  void withoutTheGenesisSeedTheFoldStaysDegenerate() {
    // The pre-W1a default from-genesis behaviour: no seed ⇒ currentEpoch stays -1, no tick, no σ.
    LedgerState ls = new LedgerState();
    registerPoolAndDelegations(ls); // certs still fold, but there is no seeded snapshot to rotate
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
            ls, EPOCH_OF, MAX_SUPPLY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, 20L, EPOCH);
    ChainEventBus bus = new ChainEventBus();
    subscribe(bus, accounting);
    IndexIngestor ingestor = new IndexIngestor(new InMemoryIndex(), bus);

    ingestor.ingestBackfill(
        blockWithIssuer(10, 0xA1, 1, POOL_A, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L)));
    ingestor.ingestBackfill(blockWithIssuer(120, 0xB1, 2, POOL_A)); // would-be boundary

    assertEquals(-1L, accounting.currentEpoch(), "unseeded ledger never ticks");
    assertTrue(accounting.pots().isEmpty(), "no pots without a seed");
  }

  private static long byronTotal() {
    return GenesisAccounting.parseByronTotalLovelace(BYRON_JSON);
  }
}
